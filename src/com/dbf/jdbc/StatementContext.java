package com.dbf.jdbc;

import java.nio.charset.Charset;
import java.sql.SQLWarning;
import java.util.List;

import com.dbf.jdbc.storage.ScanGuard;

/**
 * What the query planner and the DML/DDL executors need from the statement that runs them.
 * Implemented by {@link DBFStatement}; internal to the driver.
 */
public interface StatementContext {

    /** The connection the statement belongs to (data folder, options, locks, transaction). */
    DBFConnection dbfConnection();

    /** Character set of the table files ({@code charset=} connection option). */
    Charset charset();

    /** {@link java.sql.Statement#setMaxRows(int)} limit; 0 = unlimited. */
    int maxRows();

    /** Receives the RECNOs of rows inserted by the current statement (generated keys). */
    List<Integer> generatedKeys();

    /** Cancel / query-timeout check for the statement's table scans. */
    ScanGuard scanGuard();

    /** Appends a warning to the statement's warning chain. */
    void addWarning(SQLWarning warning);
}
