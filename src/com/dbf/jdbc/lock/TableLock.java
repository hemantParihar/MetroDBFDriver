package com.dbf.jdbc.lock;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exclusive write lock for one DBF table, safe both across threads in this JVM
 * and across separate OS processes (e.g. several users running the app).
 *
 * <p>Two layers: a per-path {@link ReentrantLock} serializes threads inside this
 * JVM (an OS file lock is held per-JVM, so two threads can't both take it), and
 * a {@link java.nio.channels.FileLock} on a side-car {@code <table>.lck} file
 * serializes across processes. The lock file is used (rather than the .dbf
 * itself) so the exclusive lock never conflicts with the driver's own read/write
 * handles on the data file.
 *
 * <p>Acquire with {@link #acquire(String, long)} and release with {@link #close()}.
 */
public final class TableLock implements WriteLock {

    private static final ConcurrentHashMap<String, ReentrantLock> JVM_LOCKS =
        new ConcurrentHashMap<>();

    private final ReentrantLock jvmLock;
    private final RandomAccessFile lockFile;
    private final java.nio.channels.FileLock osLock;

    private TableLock(ReentrantLock jvmLock, RandomAccessFile lockFile,
            java.nio.channels.FileLock osLock) {
        this.jvmLock = jvmLock;
        this.lockFile = lockFile;
        this.osLock = osLock;
    }

    /** Acquires the exclusive write lock for {@code dbfPath} (blocks until granted). */
    public static TableLock acquire(String dbfPath) throws IOException {
        return acquire(dbfPath, -1);
    }

    /**
     * Acquires the exclusive write lock for {@code dbfPath}, waiting at most
     * {@code timeoutMs} (negative = forever, 0 = fail immediately).
     */
    public static TableLock acquire(String dbfPath, long timeoutMs) throws IOException {
        String key = keyFor(dbfPath);
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        long deadline = timeoutMs < 0 ? Long.MAX_VALUE
            : System.nanoTime() + timeoutMs * 1_000_000L;
        try {
            if (timeoutMs < 0) {
                jvmLock.lockInterruptibly();
            } else if (!jvmLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw timeout(dbfPath, timeoutMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for lock on " + dbfPath);
        }
        RandomAccessFile lockFile = null;
        try {
            lockFile = new RandomAccessFile(dbfPath + ".lck", "rw");
            FileChannel channel = lockFile.getChannel();
            long sleepMs = 2;
            while (true) {
                java.nio.channels.FileLock osLock;
                try {
                    osLock = channel.tryLock(); // exclusive, cross-process
                } catch (OverlappingFileLockException e) {
                    osLock = null;
                }
                if (osLock != null) {
                    return new TableLock(jvmLock, lockFile, osLock);
                }
                long remainingNs = deadline - System.nanoTime();
                if (timeoutMs == 0 || remainingNs <= 0) {
                    throw timeout(dbfPath, timeoutMs);
                }
                try {
                    Thread.sleep(Math.max(1, Math.min(sleepMs, remainingNs / 1_000_000L)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while waiting for lock on " + dbfPath);
                }
                sleepMs = Math.min(sleepMs * 2, 50);
            }
        } catch (IOException | RuntimeException e) {
            if (lockFile != null) {
                try { lockFile.close(); } catch (IOException ignore) { }
            }
            jvmLock.unlock();
            throw e;
        }
    }

    private static LockTimeoutException timeout(String dbfPath, long timeoutMs) {
        return new LockTimeoutException("Lock timeout after " + timeoutMs + " ms on "
            + new File(dbfPath).getName() + ": it is locked by another connection");
    }

    @Override
    public void close() {
        try {
            osLock.release();
        } catch (IOException ignore) {
            // releasing best-effort
        } finally {
            try { lockFile.close(); } catch (IOException ignore) { }
            jvmLock.unlock();
        }
    }

    private static String keyFor(String dbfPath) {
        try {
            return new File(dbfPath).getCanonicalPath();
        } catch (IOException e) {
            return new File(dbfPath).getAbsolutePath();
        }
    }
}
