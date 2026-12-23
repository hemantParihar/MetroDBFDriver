package com.dbf.jdbc.engine.operator;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;

import com.dbf.jdbc.storage.DbfField;

/** Passes on the first {@code limit} rows: TOP n / LIMIT n of a derived table. */
public class LimitOperator implements RowStream, FieldAwareStream {
    private final RowStream input;
    private final int limit;
    private int returned = 0;

    public LimitOperator(RowStream input, int limit) {
        this.input = input;
        this.limit = limit;
    }

    @Override
    public Object[] next() throws IOException, SQLException {
        if (returned >= limit) {
            return null;
        }
        returned++;
        return input.next();
    }

    @Override
    public String[] getColumnNames() {
        return input.getColumnNames();
    }

    @Override
    public int[] getColumnTypes() {
        return input.getColumnTypes();
    }

    @Override
    public List<DbfField> getFields() {
        return input instanceof FieldAwareStream ? ((FieldAwareStream) input).getFields() : null;
    }

    @Override
    public void reset() throws IOException, SQLException {
        input.reset();
        returned = 0;
    }

    @Override
    public boolean supportsReset() {
        return input.supportsReset();
    }

    @Override
    public long estimateRowCount() {
        return Math.min(limit, input.estimateRowCount());
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
