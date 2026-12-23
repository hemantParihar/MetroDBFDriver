package com.dbf.jdbc.storage;

import com.dbf.jdbc.error.StatementInterruptedException;

/**
 * Lets a statement stop its table scans: {@link #cancel()} may be called from any thread, and a
 * deadline implements {@link java.sql.Statement#setQueryTimeout(int)}. Checked for every record
 * read. Writing is never interrupted, so an UPDATE or DELETE that has started changing records
 * always finishes.
 */
public final class ScanGuard {
    private volatile boolean cancelled = false;
    private int timeoutSeconds = 0;
    private long deadline = 0;
    private int calls = 0;

    /** Starts an execution: forgets an earlier cancel and starts the clock (0 = no limit). */
    public void start(int seconds) {
        cancelled = false;
        restartClock(seconds);
    }

    /** Restarts the clock only; a cancel stays in effect. */
    public void restartClock(int seconds) {
        timeoutSeconds = seconds;
        if (seconds > 0) {
            deadline = System.nanoTime() + seconds * 1_000_000_000L;
        }
    }

    public void cancel() {
        cancelled = true;
    }

    public void check() throws StatementInterruptedException {
        if (cancelled) {
            throw new StatementInterruptedException(false, "Statement was cancelled");
        }
        if (timeoutSeconds > 0 && (++calls & 63) == 0 && System.nanoTime() - deadline > 0) {
            throw new StatementInterruptedException(true,
                "Query timeout of " + timeoutSeconds + " s exceeded");
        }
    }
}
