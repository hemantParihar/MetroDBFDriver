package com.dbf.jdbc.index.ntx;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.dbf.jdbc.lock.LockTimeoutException;

/**
 * Clipper/Harbour DBFNTX index lock: one byte at offset 1,000,000,000 of the
 * {@code .ntx} file ({@code IDX_LOCKPOS_CLIPPER}, pool size 0), taken
 * <b>shared</b> while reading the B-tree and <b>exclusive</b> while changing it
 * -- exactly what Harbour's {@code hb_ntxIndexLockRead()} /
 * {@code hb_ntxIndexLockWrite()} do. While a Clipper/Harbour program (e.g.
 * METRO) is updating an index, our readers wait instead of walking a half
 * written tree, and our writers wait instead of interleaving page writes.
 *
 * <p>Java refuses two overlapping locks on one file inside the same JVM (even
 * two shared ones), so in-JVM coordination is a per-file
 * {@link ReentrantReadWriteLock}: concurrent readers here share a single OS
 * shared lock (reference counted), a writer here holds the OS exclusive lock.
 *
 * <p>Every wait is bounded by a timeout ({@link LockTimeoutException});
 * index locks are only held for milliseconds by well-behaved programs.
 */
public final class NtxIndexLock implements AutoCloseable {

    /** Clipper / Clipper2 / Harbour default index lock offset. */
    public static final long LOCK_POS = 1_000_000_000L;

    private static final ConcurrentHashMap<String, PathState> STATES = new ConcurrentHashMap<>();

    private static final class PathState {
        final ReentrantReadWriteLock rw = new ReentrantReadWriteLock(true);
        int readers;                // in-JVM holders of the shared OS lock
        RandomAccessFile readFile;  // channel carrying the shared OS lock
        FileLock readLock;
    }

    private final PathState state;
    private final boolean exclusive;
    private final RandomAccessFile writeFile; // exclusive mode only
    private final FileLock writeLock;
    private boolean closed;

    private NtxIndexLock(PathState state, boolean exclusive, RandomAccessFile writeFile,
            FileLock writeLock) {
        this.state = state;
        this.exclusive = exclusive;
        this.writeFile = writeFile;
        this.writeLock = writeLock;
    }

    /** Shared (read) lock: waits for any writer, coexists with other readers. */
    public static NtxIndexLock shared(String ntxPath, long timeoutMs) throws IOException {
        PathState st = state(ntxPath);
        long deadline = deadline(timeoutMs);
        acquire(st.rw.readLock(), timeoutMs, ntxPath);
        try {
            synchronized (st) {
                if (st.readers == 0) {
                    RandomAccessFile raf = new RandomAccessFile(ntxPath, "r");
                    try {
                        st.readLock = poll(raf, true, deadline, timeoutMs, ntxPath);
                        st.readFile = raf;
                    } catch (IOException | RuntimeException e) {
                        raf.close();
                        throw e;
                    }
                }
                st.readers++;
            }
            return new NtxIndexLock(st, false, null, null);
        } catch (IOException | RuntimeException e) {
            st.rw.readLock().unlock();
            throw e;
        }
    }

    /**
     * Exclusive (write) lock. The returned lock owns a read-write handle on the
     * index ({@link #file()}) which the caller uses for its page writes.
     */
    public static NtxIndexLock exclusive(String ntxPath, long timeoutMs) throws IOException {
        PathState st = state(ntxPath);
        long deadline = deadline(timeoutMs);
        acquire(st.rw.writeLock(), timeoutMs, ntxPath);
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(ntxPath, "rw");
            FileLock lock = poll(raf, false, deadline, timeoutMs, ntxPath);
            return new NtxIndexLock(st, true, raf, lock);
        } catch (IOException | RuntimeException e) {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignore) {
                    // nothing more to do
                }
            }
            st.rw.writeLock().unlock();
            throw e;
        }
    }

    /** Read-write handle on the index (exclusive locks only). */
    public RandomAccessFile file() {
        if (!exclusive) {
            throw new IllegalStateException("shared index lock has no write handle");
        }
        return writeFile;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (exclusive) {
            try {
                // Harbour flushes the index before dropping the write lock so the
                // next reader (in any process) sees the complete change.
                writeFile.getChannel().force(true);
            } catch (IOException ignore) {
                // best effort; the data was written through the same handle
            }
            try {
                writeLock.release();
            } catch (IOException ignore) {
                // closing the file releases it as well
            }
            try {
                writeFile.close();
            } catch (IOException ignore) {
                // nothing more to do
            }
            state.rw.writeLock().unlock();
        } else {
            synchronized (state) {
                if (--state.readers == 0) {
                    try {
                        state.readLock.release();
                    } catch (IOException ignore) {
                        // closing the file releases it as well
                    }
                    try {
                        state.readFile.close();
                    } catch (IOException ignore) {
                        // nothing more to do
                    }
                    state.readLock = null;
                    state.readFile = null;
                }
            }
            state.rw.readLock().unlock();
        }
    }

    // ==================== mechanics ====================

    private static PathState state(String ntxPath) {
        String key;
        try {
            key = new File(ntxPath).getCanonicalPath();
        } catch (IOException e) {
            key = new File(ntxPath).getAbsolutePath();
        }
        return STATES.computeIfAbsent(key.toUpperCase(java.util.Locale.ROOT), k -> new PathState());
    }

    private static long deadline(long timeoutMs) {
        return timeoutMs < 0 ? Long.MAX_VALUE : System.nanoTime() + timeoutMs * 1_000_000L;
    }

    private static void acquire(java.util.concurrent.locks.Lock lock, long timeoutMs, String path)
            throws IOException {
        try {
            if (timeoutMs < 0) {
                lock.lockInterruptibly();
            } else if (!lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw timeout(path, timeoutMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting for index lock on " + path);
        }
    }

    private static FileLock poll(RandomAccessFile raf, boolean shared, long deadline,
            long timeoutMs, String path) throws IOException {
        long sleepMs = 1;
        while (true) {
            FileLock lock;
            try {
                lock = raf.getChannel().tryLock(LOCK_POS, 1, shared);
            } catch (OverlappingFileLockException e) {
                lock = null; // another lock object in this JVM; treat as busy
            }
            if (lock != null) {
                return lock;
            }
            long remainingNs = deadline - System.nanoTime();
            if (timeoutMs == 0 || remainingNs <= 0) {
                throw timeout(path, timeoutMs);
            }
            try {
                Thread.sleep(Math.max(1, Math.min(sleepMs, remainingNs / 1_000_000L)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted waiting for index lock on " + path);
            }
            sleepMs = Math.min(sleepMs * 2, 20);
        }
    }

    private static LockTimeoutException timeout(String path, long timeoutMs) {
        return new LockTimeoutException("Index lock timeout after " + timeoutMs + " ms on "
            + new File(path).getName() + " (another program is updating this index)");
    }
}
