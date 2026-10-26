package com.dbf.jdbc.lock;

import java.io.IOException;

/**
 * Thrown when a table/record lock cannot be obtained within the connection's
 * lock timeout because another program (e.g. a Clipper application editing the
 * record) or another connection holds a conflicting lock. The connection maps
 * it to a {@link java.sql.SQLTimeoutException} with SQLState {@code HYT00}.
 */
public class LockTimeoutException extends IOException {
    private static final long serialVersionUID = 1L;

    public LockTimeoutException(String message) {
        super(message);
    }
}
