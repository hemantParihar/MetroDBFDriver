package com.dbf.jdbc.engine.operator;

import java.io.Closeable;
import java.io.IOException;
import java.sql.SQLException;

/**
 * Streaming row iterator - NEVER materializes all rows
 */
public interface RowStream extends Closeable, AutoCloseable {
    /**
     * Get next row, or null if no more rows
     * Implementations should NOT cache rows
     */
    Object[] next() throws IOException, SQLException;
    
    /**
     * Record number (1-based) of the row last returned by {@link #next()}, or -1 when the rows
     * do not come straight from one table (joins, sorted or grouped rows).
     */
    default int currentRecno() {
        return -1;
    }

    /**
     * Get column names for this stream
     */
    String[] getColumnNames();
    
    /**
     * Get column types for this stream
     */
    int[] getColumnTypes();
    
    /**
     * Reset the stream to beginning (if supported)
     */
    void reset() throws IOException, SQLException;
    
    /**
     * Estimate total rows (may be approximate)
     */
    long estimateRowCount();
    
    /**
     * Check if this stream supports reset
     */
    boolean supportsReset();
    
    @Override
    void close() throws IOException;
}