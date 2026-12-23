package com.dbf.jdbc.tx;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

import com.dbf.jdbc.index.ntx.NtxMaintainer;
import com.dbf.jdbc.lock.LockScheme;
import com.dbf.jdbc.lock.RegionLock;
import com.dbf.jdbc.lock.WriteLock;

/**
 * A manual transaction (used when {@code autoCommit} is off): records enough to
 * undo every change so {@link #rollback()} can restore the prior state, and
 * holds an exclusive table lock ({@link LockScheme}) on each touched table.
 *
 * <p>Undo strategy (no whole-file copy): at the first write to a table we note
 * its original record count; for every record an UPDATE/DELETE overwrites we
 * keep its original bytes. {@link #rollback()} rewrites those bytes and
 * truncates the file back to the original count (which drops any appended
 * INSERTs), then fixes the header count and EOF marker.
 *
 * <p>Indexes are left untouched during the transaction: {@link #commit()}
 * rebuilds the touched tables' indexes from the final data, and after a
 * rollback the indexes still match the restored (original) data, so no
 * index-specific undo is needed.
 */
public final class Transaction {

    private final String folder;
    private final Charset charset;
    private final boolean maintainIndexes;
    private final LockScheme lockScheme;
    private final long lockTimeoutMs;
    private final Map<String, TableTxn> tables = new LinkedHashMap<>();

    public Transaction(String folder, Charset charset, boolean maintainIndexes, LockScheme lockScheme) {
        this(folder, charset, maintainIndexes, lockScheme, -1);
    }

    /** @param lockTimeoutMs max wait for each table lock (negative = forever) */
    public Transaction(String folder, Charset charset, boolean maintainIndexes,
            LockScheme lockScheme, long lockTimeoutMs) {
        this.folder = folder;
        this.charset = charset;
        this.maintainIndexes = maintainIndexes;
        this.lockScheme = lockScheme;
        this.lockTimeoutMs = lockTimeoutMs;
    }

    /**
     * Locks {@code tableName} and records its baseline (record count, geometry).
     * Idempotent: a no-op if already begun. Must be called before any write.
     */
    public void beginTable(String tableName) throws IOException {
        String key = tableName.toUpperCase(java.util.Locale.ROOT);
        if (tables.containsKey(key)) {
            return;
        }
        String path = folder + "/" + tableName + ".dbf";
        WriteLock lock = lockScheme.lockTable(path, lockTimeoutMs);
        try {
            TableTxn t = new TableTxn(tableName, path, lock);
            t.readBaseline();
            tables.put(key, t);
        } catch (IOException | RuntimeException e) {
            lock.close();
            throw e;
        }
    }

    /** True if this transaction has locked (and possibly changed) the table. */
    public boolean hasTable(String tableName) {
        return tables.containsKey(tableName.toUpperCase(java.util.Locale.ROOT));
    }

    /** Saves a record's original bytes before an UPDATE/DELETE overwrites it. */
    public void captureOriginal(String tableName, int recno, byte[] originalBytes) {
        TableTxn t = tables.get(tableName.toUpperCase(java.util.Locale.ROOT));
        if (t == null) {
            return;
        }
        // Only records that existed at baseline need byte-restoration; appended
        // rows are removed by truncation. First capture wins (original state).
        if (recno <= t.originalCount && !t.oldRecords.containsKey(recno)) {
            t.oldRecords.put(recno, originalBytes.clone());
        }
    }

    /**
     * Finalizes: brings the touched tables' indexes up to date (incrementally,
     * under each index's lock -- keys for the rows this transaction appended and
     * re-keyed rows it updated), then releases the table locks. Returns one
     * message per index that could not be updated (empty when all is well).
     */
    public java.util.List<String> commit() {
        java.util.List<String> problems = new java.util.ArrayList<>();
        try {
            for (TableTxn t : tables.values()) {
                try {
                    sync(t.path);
                } catch (IOException e) {
                    problems.add(t.name + ": data written but not confirmed on disk (" + e.getMessage() + ")");
                }
            }
            if (maintainIndexes) {
                for (TableTxn t : tables.values()) {
                    try {
                        long current;
                        try (RandomAccessFile raf = new RandomAccessFile(t.path, "r")) {
                            current = RegionLock.authoritativeRecordCount(raf);
                        }
                        long[] appended = new long[(int) Math.max(0, current - t.originalCount)];
                        for (int i = 0; i < appended.length; i++) {
                            appended[i] = t.originalCount + 1 + i;
                        }
                        long[] changed = new long[t.oldRecords.size()];
                        int i = 0;
                        for (Integer recno : t.oldRecords.keySet()) {
                            changed[i++] = recno;
                        }
                        long timeout = lockTimeoutMs < 0 ? NtxMaintainer.DEFAULT_LOCK_TIMEOUT_MS : lockTimeoutMs;
                        try (RegionLock.RecordProbe probe = lockScheme.recordProbe(t.path)) {
                            problems.addAll(NtxMaintainer.insertKeys(folder, t.name, charset, appended, timeout, probe).failed);
                            problems.addAll(NtxMaintainer.updateKeys(folder, t.name, charset, changed, timeout, probe).failed);
                        }
                    } catch (IOException | RuntimeException e) {
                        problems.add(t.name + ": indexes not updated at commit (" + e.getMessage() + ")");
                    }
                }
            }
        } finally {
            releaseAll();
        }
        return problems;
    }

    /**
     * Undoes every change, then releases locks. Every table is attempted even if one fails.
     *
     * @throws IOException if a table could not be restored; its data may be partly changed
     */
    public void rollback() throws IOException {
        IOException failure = null;
        try {
            for (TableTxn t : tables.values()) {
                try {
                    t.undo();
                } catch (IOException e) {
                    if (failure == null) {
                        failure = new IOException("Rollback of table " + t.name + " failed: "
                            + e.getMessage(), e);
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
        } finally {
            releaseAll();
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** Forces a table's data (and memo) to the disk, so a committed change survives a power cut. */
    private static void sync(String dbfPath) throws IOException {
        String base = dbfPath.substring(0, dbfPath.length() - 4);
        for (String path : new String[] { base + ".dbt", base + ".fpt", dbfPath }) {
            if (new java.io.File(path).isFile()) {
                try (RandomAccessFile raf = new RandomAccessFile(path, "rw")) {
                    raf.getFD().sync();
                }
            }
        }
    }

    private void releaseAll() {
        for (TableTxn t : tables.values()) {
            t.lock.close();
        }
        tables.clear();
    }

    // ==================== per-table state ====================

    private static final class TableTxn {
        final String name;
        final String path;
        final WriteLock lock;
        int headerSize;
        int recordSize;
        long originalCount;
        final Map<Integer, byte[]> oldRecords = new LinkedHashMap<>();

        TableTxn(String name, String path, WriteLock lock) {
            this.name = name;
            this.path = path;
            this.lock = lock;
        }

        void readBaseline() throws IOException {
            try (RandomAccessFile raf = new RandomAccessFile(path, "r")) {
                byte[] h = new byte[32];
                raf.readFully(h);
                this.headerSize = u16(h, 8);
                this.recordSize = u16(h, 10);
                // Same clamped count readers and appenders use (header vs. physical size).
                this.originalCount = RegionLock.authoritativeRecordCount(raf);
            }
        }

        void undo() throws IOException {
            try (RandomAccessFile raf = new RandomAccessFile(path, "rw")) {
                // 1. Restore overwritten records.
                for (Map.Entry<Integer, byte[]> e : oldRecords.entrySet()) {
                    long offset = headerSize + (long) (e.getKey() - 1) * recordSize;
                    raf.seek(offset);
                    raf.write(e.getValue());
                }
                // 2. Drop appended rows: truncate to the original record count.
                long dataEnd = headerSize + originalCount * recordSize;
                raf.setLength(dataEnd + 1);
                raf.seek(dataEnd);
                raf.write(0x1A); // EOF marker
                // 3. Restore the header record count (little-endian uint32 @ offset 4).
                raf.seek(4);
                raf.write((int) (originalCount & 0xFF));
                raf.write((int) ((originalCount >>> 8) & 0xFF));
                raf.write((int) ((originalCount >>> 16) & 0xFF));
                raf.write((int) ((originalCount >>> 24) & 0xFF));
            }
        }

        private static int u16(byte[] b, int o) {
            return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
        }
    }
}
