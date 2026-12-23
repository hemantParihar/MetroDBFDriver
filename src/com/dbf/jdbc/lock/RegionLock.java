package com.dbf.jdbc.lock;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.ArrayList;
import java.util.List;

/**
 * Clipper/DBFNTX-compatible byte-range locks on a table's {@code .dbf}, taken
 * at the exact offsets Harbour's {@code hb_dbfRawLock()} uses for the
 * {@code DB_DBFLOCK_CLIPPER*} schemes (base = {@link LockScheme#base()}):
 * <ul>
 *   <li><b>header / append lock</b> - 1 byte at {@code base};</li>
 *   <li><b>record lock</b> (RLOCK) - 1 byte at {@code base + recno};</li>
 *   <li><b>file lock</b> (FLOCK) - {@code flockSize} bytes at {@code base + 1}.</li>
 * </ul>
 * A whole-table lock here is the header byte plus the FLOCK region, so it
 * excludes every lock a Clipper program can hold on that table.
 *
 * <p>Unlike the old blocking {@code FileChannel.lock()}, every acquisition
 * polls {@code tryLock} until a deadline, so a record held by a user sitting
 * on a METRO edit screen produces a {@link LockTimeoutException} instead of
 * hanging the calling thread forever. A conflicting lock held by another
 * connection in this JVM surfaces as {@link OverlappingFileLockException},
 * which is treated the same as "busy".
 *
 * <p>All regions are acquired in ascending offset order; on any failure the
 * locks already taken are released (all-or-nothing).
 */
public final class RegionLock implements WriteLock {

    /** Beyond this many disjoint record runs a statement escalates to a table lock. */
    static final int MAX_RECORD_RUNS = 256;

    private final RandomAccessFile file;
    private final List<FileLock> locks;
    private final long firstAppendRecno;

    private RegionLock(RandomAccessFile file, List<FileLock> locks, long firstAppendRecno) {
        this.file = file;
        this.locks = locks;
        this.firstAppendRecno = firstAppendRecno;
    }

    /** For an append lock: the record number the first appended row will get (1-based). */
    public long firstAppendRecno() {
        return firstAppendRecno;
    }

    // ==================== factories ====================

    /** Whole-table lock: header byte + FLOCK region. */
    static RegionLock table(String dbfPath, LockScheme scheme, long timeoutMs) throws IOException {
        RandomAccessFile raf = open(dbfPath);
        List<FileLock> held = new ArrayList<>(1);
        try {
            take(raf.getChannel(), scheme.base(), 1 + scheme.flockSize(), timeoutMs, held,
                tableName(dbfPath) + " (whole table)");
            return new RegionLock(raf, held, 0);
        } catch (IOException | RuntimeException e) {
            releaseAll(raf, held);
            throw e;
        }
    }

    /**
     * Append lock, exactly as Clipper's APPEND: take the header lock, read the
     * current record count under it, then lock the {@code rows} new record slots
     * (so a program holding FLOCK still excludes us). The header lock is held
     * until {@link #close()}, so no other program can append concurrently.
     */
    static RegionLock append(String dbfPath, LockScheme scheme, int rows, long timeoutMs)
            throws IOException {
        RandomAccessFile raf = open(dbfPath);
        List<FileLock> held = new ArrayList<>(2);
        try {
            FileChannel ch = raf.getChannel();
            take(ch, scheme.base(), 1, timeoutMs, held, tableName(dbfPath) + " (append/header)");
            long count = authoritativeRecordCount(raf);
            if (rows > 0) {
                take(ch, scheme.base() + count + 1, rows, timeoutMs, held,
                    tableName(dbfPath) + " new record(s) " + (count + 1)
                        + (rows > 1 ? ".." + (count + rows) : ""));
            }
            return new RegionLock(raf, held, count + 1);
        } catch (IOException | RuntimeException e) {
            releaseAll(raf, held);
            throw e;
        }
    }

    /**
     * Record locks (RLOCK) for the given 1-based record numbers, merged into
     * runs of consecutive records (one OS lock per run). Escalates to a table
     * lock when there are too many disjoint runs.
     */
    static RegionLock records(String dbfPath, LockScheme scheme, int[] recnos, long timeoutMs)
            throws IOException {
        int[] sorted = recnos.clone();
        java.util.Arrays.sort(sorted);
        List<long[]> runs = new ArrayList<>();
        for (int i = 0; i < sorted.length; ) {
            int start = sorted[i];
            int end = start;
            i++;
            while (i < sorted.length && sorted[i] <= end + 1) {
                end = Math.max(end, sorted[i]);
                i++;
            }
            runs.add(new long[] { start, end - start + 1L });
        }
        if (runs.size() > MAX_RECORD_RUNS) {
            return table(dbfPath, scheme, timeoutMs);
        }
        RandomAccessFile raf = open(dbfPath);
        List<FileLock> held = new ArrayList<>(runs.size());
        try {
            FileChannel ch = raf.getChannel();
            for (long[] run : runs) {
                take(ch, scheme.base() + run[0], run[1], timeoutMs, held,
                    tableName(dbfPath) + " record " + run[0]
                        + (run[1] > 1 ? ".." + (run[0] + run[1] - 1) : ""));
            }
            return new RegionLock(raf, held, 0);
        } catch (IOException | RuntimeException e) {
            releaseAll(raf, held);
            throw e;
        }
    }

    /**
     * Tells whether another program (or connection) currently holds a lock
     * covering a record -- its RLOCK, or an FLOCK. Clipper/Harbour write a
     * record's data while holding its RLOCK and update the index keys before
     * releasing it, so a record whose data and index entry disagree while it is
     * locked is an update in flight, not a stale index. Opens the .dbf lazily;
     * close it when done.
     */
    public static final class RecordProbe implements java.util.function.LongPredicate, AutoCloseable {
        private final String dbfPath;
        private final LockScheme scheme;
        private RandomAccessFile raf;

        RecordProbe(String dbfPath, LockScheme scheme) {
            this.dbfPath = dbfPath;
            this.scheme = scheme;
        }

        /** True if record {@code recno} is locked by someone right now. */
        @Override
        public boolean test(long recno) {
            try {
                if (raf == null) {
                    raf = new RandomAccessFile(dbfPath, "rw");
                }
                FileLock probe;
                try {
                    probe = raf.getChannel().tryLock(scheme.base() + recno, 1, false);
                } catch (OverlappingFileLockException inThisJvm) {
                    return true;
                }
                if (probe == null) {
                    return true;
                }
                probe.release();
                return false;
            } catch (IOException e) {
                return false; // can't tell: treat as not locked (strict checking)
            }
        }

        @Override
        public void close() {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignore) {
                    // nothing more to do
                }
                raf = null;
            }
        }
    }

    // ==================== mechanics ====================

    /** Polls tryLock until granted or the deadline passes. timeoutMs &lt; 0 waits forever. */
    private static void take(FileChannel ch, long pos, long len, long timeoutMs,
            List<FileLock> held, String what) throws IOException {
        long deadline = timeoutMs < 0 ? Long.MAX_VALUE
            : System.nanoTime() + timeoutMs * 1_000_000L;
        long sleepMs = 2;
        while (true) {
            FileLock lock;
            try {
                lock = ch.tryLock(pos, len, false);
            } catch (OverlappingFileLockException busyInThisJvm) {
                lock = null;
            }
            if (lock != null) {
                held.add(lock);
                return;
            }
            long remainingNs = deadline - System.nanoTime();
            if (timeoutMs == 0 || remainingNs <= 0) {
                throw new LockTimeoutException("Lock timeout after " + timeoutMs + " ms on "
                    + what + ": it is locked by another user or program "
                    + "(e.g. a record open for editing in a Clipper/xBase application)");
            }
            try {
                Thread.sleep(Math.max(1, Math.min(sleepMs, remainingNs / 1_000_000L)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while waiting for lock on " + what);
            }
            sleepMs = Math.min(sleepMs * 2, 50);
        }
    }

    /**
     * The record count readers and appenders agree on: the header count clamped
     * to the records physically present (a header that over-states the file, e.g.
     * after a crash, must never make us read or append past real data).
     */
    public static long authoritativeRecordCount(RandomAccessFile raf) throws IOException {
        byte[] h = new byte[12];
        raf.seek(0);
        raf.readFully(h);
        long headerCount = (h[4] & 0xFFL) | ((h[5] & 0xFFL) << 8)
            | ((h[6] & 0xFFL) << 16) | ((h[7] & 0xFFL) << 24);
        int headerSize = (h[8] & 0xFF) | ((h[9] & 0xFF) << 8);
        int recordSize = (h[10] & 0xFF) | ((h[11] & 0xFF) << 8);
        if (recordSize <= 0) {
            return headerCount;
        }
        long physical = Math.max(0, (raf.length() - headerSize) / recordSize);
        return Math.min(headerCount, physical);
    }

    private static RandomAccessFile open(String dbfPath) throws IOException {
        File file = new File(dbfPath);
        if (!file.exists()) {
            // Never create the .dbf here (that would leave a stray empty table).
            throw new FileNotFoundException("Cannot lock missing table file: " + dbfPath);
        }
        return new RandomAccessFile(file, "rw");
    }

    private static String tableName(String dbfPath) {
        String name = new File(dbfPath).getName();
        int dot = name.lastIndexOf('.');
        return (dot > 0 ? name.substring(0, dot) : name).toUpperCase(java.util.Locale.ROOT);
    }

    private static void releaseAll(RandomAccessFile raf, List<FileLock> held) {
        for (int i = held.size() - 1; i >= 0; i--) {
            try {
                held.get(i).release();
            } catch (IOException ignore) {
                // best-effort; closing the file releases any remaining lock
            }
        }
        held.clear();
        try {
            raf.close();
        } catch (IOException ignore) {
            // nothing more to do
        }
    }

    @Override
    public void close() {
        releaseAll(file, locks);
    }
}
