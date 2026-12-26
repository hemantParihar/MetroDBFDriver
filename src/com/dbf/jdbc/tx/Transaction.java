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
import com.dbf.jdbc.storage.DbfWriter;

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
 *
 * <p>New rows are held in memory until {@link #writeHeldRows} so that many small INSERTs need
 * only one journal entry and one write. Whoever reads a table must call that first.
 *
 * <p>The same information goes to a {@link Journal} file before each change, so that
 * {@link Recovery} can undo the transaction if the program dies.
 */
public final class Transaction {

    private final String folder;
    private final Charset charset;
    private final boolean maintainIndexes;
    private final LockScheme lockScheme;
    private final long lockTimeoutMs;
    private final JournalMode journalMode;
    private final Map<String, TableTxn> tables = new LinkedHashMap<>();
    private Journal journal; // set by the first change
    private Journal spare;

    /** Most rows held in memory, in bytes, for all tables together. */
    private static final int MAX_HELD_BYTES = 4 << 20;
    private int heldBytes;

    /**
     * @param lockTimeoutMs max wait for each table lock (negative = forever)
     * @param spare the journal of the connection's previous transaction, or null
     */
    public Transaction(String folder, Charset charset, boolean maintainIndexes,
            LockScheme lockScheme, long lockTimeoutMs, JournalMode journalMode, Journal spare) {
        this.folder = folder;
        this.charset = charset;
        this.maintainIndexes = maintainIndexes;
        this.lockScheme = lockScheme;
        this.lockTimeoutMs = lockTimeoutMs;
        this.journalMode = journalMode;
        this.spare = spare;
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

    /**
     * Announces that record {@code recno} will change from {@code before} to {@code after}. The
     * record may be written only after {@link #flushJournal()}.
     */
    public void recordChange(String tableName, int recno, byte[] before, byte[] after) throws IOException {
        TableTxn t = tables.get(tableName.toUpperCase(java.util.Locale.ROOT));
        if (t == null) {
            return;
        }
        t.changed = true;
        // Appended rows are removed by truncation; for the others the first capture is the original
        boolean appended = recno > t.originalCount;
        if (!appended && !t.oldRecords.containsKey(recno)) {
            t.oldRecords.put(recno, before.clone());
        }
        if (openJournal(t)) {
            if (appended) {
                journal.append(t.name, recno, after, 1, t.recordSize);
            } else {
                journal.change(t.name, recno, before, after);
            }
        }
    }

    /** Announces {@code count} new records; same rule as for {@link #recordChange}. */
    public void recordAppend(String tableName, int firstRecno, byte[] records, int count) throws IOException {
        TableTxn t = tables.get(tableName.toUpperCase(java.util.Locale.ROOT));
        if (t == null) {
            return;
        }
        t.changed = true;
        if (openJournal(t)) {
            journal.append(t.name, firstRecno, records, count, t.recordSize);
        }
    }

    /** True if new records of this size may be given to {@link #holdRows}. */
    public boolean canHold(long bytes) throws IOException {
        if (bytes > MAX_HELD_BYTES) {
            return false;
        }
        if (heldBytes + bytes > MAX_HELD_BYTES) {
            writeHeldRows(null);
        }
        return true;
    }

    /**
     * Keeps new records in memory for now.
     *
     * @param count the number of records in the file
     * @return the RECNO the first of them will get
     */
    public int holdRows(String tableName, byte[] records, int count) {
        TableTxn t = tables.get(tableName.toUpperCase(java.util.Locale.ROOT));
        int first = count + t.held.size() / t.recordSize + 1;
        t.held.write(records, 0, records.length);
        heldBytes += records.length;
        return first;
    }

    /**
     * Writes the held rows to their tables.
     *
     * @param sql only for tables whose name occurs in this text; null = for all
     */
    public void writeHeldRows(String sql) throws IOException {
        if (heldBytes == 0) {
            return;
        }
        String text = sql == null ? null : sql.toUpperCase(java.util.Locale.ROOT);
        java.util.List<TableTxn> due = new java.util.ArrayList<>();
        java.util.List<DbfWriter> writers = new java.util.ArrayList<>();
        try {
            for (Map.Entry<String, TableTxn> e : tables.entrySet()) {
                TableTxn t = e.getValue();
                if (t.held.size() > 0 && (text == null || text.contains(e.getKey()))) {
                    DbfWriter writer = new DbfWriter(t.path, charset);
                    due.add(t);
                    writers.add(writer);
                    recordAppend(t.name, writer.getRecordCount() + 1, t.held.toByteArray(),
                        t.held.size() / t.recordSize);
                }
            }
            flushJournal(); // once for all tables
            for (int i = 0; i < due.size(); i++) {
                TableTxn t = due.get(i);
                writers.get(i).appendRecords(t.held.toByteArray());
                heldBytes -= t.held.size();
                t.held = new java.io.ByteArrayOutputStream();
            }
        } finally {
            for (DbfWriter writer : writers) {
                writer.close();
            }
        }
    }

    /** Puts the announced changes into the journal file; from then on they may be made. */
    public void flushJournal() throws IOException {
        if (journal != null) {
            journal.flush();
        }
    }

    private boolean openJournal(TableTxn t) throws IOException {
        if (journalMode == JournalMode.OFF) {
            return false;
        }
        if (journal == null) {
            Journal file = spare != null ? spare : Journal.create(folder);
            spare = null;
            journal = file; // first, so that releaseAll closes it if this fails
            file.start(journalMode == JournalMode.ON, maintainIndexes);
        }
        if (!journal.hasTable(t.name)) {
            journal.table(t.name, t.originalCount, t.headerSize, t.recordSize);
        }
        return true;
    }

    /**
     * Forces the data to the disk, brings the touched tables' indexes up to date (incrementally,
     * under each index's lock -- keys for the rows this transaction appended and re-keyed rows it
     * updated), then releases the table locks, always.
     *
     * @param problems receives one message per index that could not be updated
     * @throws IOException if the data could not be saved; the transaction is then rolled back, or
     *         if that is impossible too, left for {@link Recovery}
     */
    public void commit(java.util.List<String> problems) throws IOException {
        try {
            try {
                writeHeldRows(null);
                for (TableTxn t : tables.values()) {
                    if (t.changed) {
                        sync(t.path);
                    }
                }
                if (journal != null) {
                    journal.commit(); // the moment that decides
                }
            } catch (IOException e) {
                throw new IOException(e.getMessage() + "; " + undoFailedCommit(e), e);
            }
            if (maintainIndexes) {
                for (TableTxn t : tables.values()) {
                    if (t.changed) {
                        updateIndexes(t, problems);
                    }
                }
            }
            finishJournal();
        } finally {
            releaseAll();
        }
    }

    private String undoFailedCommit(IOException failure) {
        try {
            undoAll();
            return "the transaction was rolled back";
        } catch (IOException e) {
            failure.addSuppressed(e);
            return journal != null ? "the changes will be undone at the next connection"
                : "the changes may be saved in part";
        }
    }

    private void updateIndexes(TableTxn t, java.util.List<String> problems) {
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

    /**
     * Undoes every change, then releases locks. Every table is attempted even if one fails.
     *
     * @throws IOException if a table could not be restored; {@link Recovery} will try again
     */
    public void rollback() throws IOException {
        try {
            undoAll();
        } finally {
            releaseAll();
        }
    }

    /** Restores every table and ends the journal; if one fails the journal stays for recovery. */
    private void undoAll() throws IOException {
        IOException failure = null;
        for (TableTxn t : tables.values()) {
            if (!t.changed) {
                continue; // at most held rows, which are simply dropped
            }
            try {
                t.undo(journal != null);
            } catch (IOException e) {
                if (failure == null) {
                    failure = new IOException("Rollback of table " + t.name + " failed: "
                        + e.getMessage(), e);
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        if (journal != null) {
            try {
                journal.undone();
            } catch (IOException e) {
                // the tables are restored; undoing them again would do no harm
            }
        }
        finishJournal();
    }

    private void finishJournal() {
        if (journal != null) {
            journal.finish();
            spare = journal;
            journal = null;
        }
    }

    /** After the end of the transaction: the journal for the connection's next one, or null. */
    public Journal takeJournal() {
        Journal j = spare;
        spare = null;
        return j;
    }

    /** Forces a table's data (and memo) to the disk, so a committed change survives a power cut. */
    private static void sync(String dbfPath) throws IOException {
        if (!new java.io.File(dbfPath).isFile()) {
            throw new java.io.FileNotFoundException(dbfPath + " is no longer there");
        }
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
        if (journal != null) {
            journal.abandon(); // could not be undone: for Recovery
            journal = null;
        }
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
        java.io.ByteArrayOutputStream held = new java.io.ByteArrayOutputStream(); // new rows not in the file yet
        boolean changed; // something was, or is about to be, written to the file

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

        void undo(boolean sync) throws IOException {
            try (TableFile table = new TableFile(path)) {
                for (Map.Entry<Integer, byte[]> e : oldRecords.entrySet()) {
                    table.write(e.getKey(), e.getValue());
                }
                table.truncate(originalCount);
                if (sync) {
                    table.sync(); // before the journal goes
                }
            }
        }

        private static int u16(byte[] b, int o) {
            return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
        }
    }
}
