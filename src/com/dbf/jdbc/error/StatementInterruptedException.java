package com.dbf.jdbc.error;

import java.io.IOException;

/** Raised inside a scan when the statement was cancelled or its query timeout passed. */
public class StatementInterruptedException extends IOException {
    private static final long serialVersionUID = 1L;

    private final boolean timeout;

    public StatementInterruptedException(boolean timeout, String message) {
        super(message);
        this.timeout = timeout;
    }

    /** True for a query timeout, false for {@link java.sql.Statement#cancel()}. */
    public boolean isTimeout() {
        return timeout;
    }
}
