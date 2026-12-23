package com.dbf.jdbc.engine.operator;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;

import com.dbf.jdbc.storage.DbfField;

/**
 * Re-labels the columns of a derived-table (subquery) stream so they are
 * qualified by the subquery's alias, e.g. a subquery emitting {@code CNT, GC}
 * aliased {@code Lot} exposes {@code LOT.CNT, LOT.GC}. This lets the outer
 * query's join keys, WHERE and projection resolve the derived columns exactly
 * as they would for a real joined table (whose scan emits {@code ALIAS.COL}).
 *
 * <p>Rows pass through unchanged; only the column-name metadata is rewritten.
 * The underlying field definitions (for JDBC types) are forwarded as-is.
 */
public class AliasQualifierStream implements RowStream, FieldAwareStream {
    private final RowStream inner;
    private final String[] columnNames;
    private final int[] columnTypes;
    private final List<DbfField> fields;

    public AliasQualifierStream(RowStream inner, String alias) {
        this.inner = inner;
        String[] in = inner.getColumnNames();
        this.columnNames = new String[in.length];
        String prefix = (alias != null && !alias.isEmpty()) ? alias.toUpperCase(java.util.Locale.ROOT) + "." : null;
        for (int i = 0; i < in.length; i++) {
            String name = in[i];
            int dot = name.lastIndexOf('.');
            String bare = dot >= 0 ? name.substring(dot + 1) : name;
            columnNames[i] = prefix != null ? prefix + bare : bare;
        }
        this.columnTypes = inner.getColumnTypes();
        this.fields = (inner instanceof FieldAwareStream)
            ? ((FieldAwareStream) inner).getFields() : null;
    }

    @Override
    public Object[] next() throws IOException, SQLException {
        return inner.next();
    }

    @Override
    public String[] getColumnNames() {
        return columnNames;
    }

    @Override
    public int[] getColumnTypes() {
        return columnTypes;
    }

    @Override
    public List<DbfField> getFields() {
        return fields;
    }

    @Override
    public void reset() throws IOException, SQLException {
        inner.reset();
    }

    @Override
    public boolean supportsReset() {
        return inner.supportsReset();
    }

    @Override
    public long estimateRowCount() {
        return inner.estimateRowCount();
    }

    @Override
    public void close() throws IOException {
        inner.close();
    }
}
