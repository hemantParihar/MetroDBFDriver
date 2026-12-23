package com.dbf.jdbc;

import java.nio.charset.Charset;
import java.sql.SQLWarning;

import com.dbf.jdbc.storage.DbfReader;

/**
 * Base class of the parts a statement delegates to (query planner, DML and DDL executors):
 * gives them the owning statement's {@link StatementContext} and its connection.
 * One instance serves one statement execution.
 */
public abstract class StatementComponent {

    protected final StatementContext context;
    protected final DBFConnection connection;

    protected StatementComponent(StatementContext context) {
        this.context = context;
        this.connection = context.dbfConnection();
    }

    /** Character set of the table files. */
    protected Charset getCharset() {
        return context.charset();
    }

    /** Opens a table for querying, with the connection's {@code matchJet} setting applied. */
    protected DbfReader openReader(String filePath) throws java.io.IOException {
        DbfReader reader = new DbfReader(filePath, getCharset());
        reader.setMatchJet(connection.isMatchJet());
        reader.setGuard(context.scanGuard());
        return reader;
    }

    /** Appends a warning to the owning statement. */
    protected void addWarning(SQLWarning warning) {
        context.addWarning(warning);
    }

    /** Decodes every field of the reader's current record. */
    protected static Object[] readFullRow(DbfReader reader, int fieldCount)
            throws java.io.IOException, java.sql.SQLException {
        Object[] row = new Object[fieldCount];
        for (int i = 0; i < fieldCount; i++) {
            row[i] = reader.getValue(i);
        }
        return row;
    }
}
