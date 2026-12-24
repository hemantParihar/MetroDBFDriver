package com.dbf.jdbc.engine.operator;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

import com.dbf.jdbc.engine.expr.FilterEngine;
import com.dbf.jdbc.result.RowProjector;
import com.dbf.jdbc.sql.ast.ColumnNode;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.ast.SelectNode;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;

/**
 * Streams projected (and WHERE-filtered) rows from a DbfReader one at a
 * time. Deleted records are skipped and RECNO() values are filled in.
 * Memory: O(1) rows.
 */
public class ProjectedReaderStream implements RowStream, FieldAwareStream {
    private final DbfReader reader;
    private final RowProjector projector;
    private final FilterEngine filter;
    private final String[] columnNames;
    private final int[] columnTypes;
    private final List<DbfField> projectedFields;
    // Column pruning: decode only the output + WHERE columns; null = decode all.
    private final boolean[] neededColumns;
    private final boolean[] whereColumns;

    public ProjectedReaderStream(DbfReader reader, SelectNode selectNode) throws SQLException {
        this.reader = reader;
        List<DbfField> fields = reader.getHeader().getFields();
        this.projector = new RowProjector(fields, selectNode);
        this.filter = (selectNode != null && selectNode.getWhere() != null)
            ? new FilterEngine(selectNode.getWhere().getCondition(), fields)
            : null;
        this.neededColumns = computeNeeded(fields, selectNode, projector);
        this.whereColumns = filter == null ? null
            : columnsOf(fields, selectNode.getWhere().getCondition());

        List<String> labels = projector.getColumnLabels();
        this.columnNames = labels.toArray(new String[0]);
        this.columnTypes = new int[labels.size()];
        for (int i = 0; i < columnTypes.length; i++) {
            columnTypes[i] = Types.OTHER;
        }

        // One DbfField per output column so metadata keeps real types.
        // RECNO (marker index -1) gets a synthetic integer field.
        this.projectedFields = new java.util.ArrayList<>();
        List<Integer> selected = projector.getSelectedColumnIndexes();
        for (int i = 0; i < selected.size(); i++) {
            int idx = selected.get(i);
            if (idx >= 0 && idx < fields.size()) {
                projectedFields.add(fields.get(idx));
            } else {
                DbfField recno = new DbfField();
                recno.setName("RECNO");
                recno.setType('I');
                recno.setLength(10);
                projectedFields.add(recno);
            }
        }
        reader.beforeFirst();
    }

    @Override
    public List<DbfField> getFields() {
        return projectedFields;
    }

    @Override
    public Object[] next() throws IOException, SQLException {
        while (reader.next()) {
            if (reader.isDeleted()) continue;

            Object[] fullRow = filter == null
                ? reader.getCurrentRowPruned(neededColumns)
                : reader.getCurrentRowIf(filter::matches, whereColumns, neededColumns);
            if (fullRow == null) continue;

            return projector.projectRow(fullRow, reader.getCurrentRecord() + 1);
        }
        return null;
    }

    /**
     * Builds the decode mask: the projected output columns plus any column the
     * WHERE references. Returns null (decode everything) for {@code SELECT *} or
     * if a WHERE column can't be resolved -- so pruning never drops a needed value.
     * Public so DBFResultSet's plain reader path can prune with the same rules.
     */
    public static boolean[] computeNeeded(List<DbfField> fields, SelectNode selectNode,
            RowProjector projector) {
        if (selectNode == null) {
            return null;
        }
        for (ColumnNode col : selectNode.getColumns()) {
            if (col.isStar()) {
                return null; // SELECT * needs every column
            }
        }
        boolean[] needed = new boolean[fields.size()];
        // Output columns (already resolved to absolute indexes by the projector).
        for (int idx : projector.getSelectedColumnIndexes()) {
            if (idx >= 0 && idx < needed.length) {
                needed[idx] = true;
            }
        }
        // WHERE columns.
        if (selectNode.getWhere() != null) {
            java.util.Set<String> names = new java.util.HashSet<>();
            collectColumnNames(selectNode.getWhere().getCondition(), names);
            for (String n : names) {
                int idx = indexOfField(fields, n);
                if (idx < 0) {
                    return null; // unknown WHERE column -> be safe, decode all
                }
                needed[idx] = true;
            }
        }
        return needed;
    }

    /** Mask of the columns {@code condition} reads; null if one of them is not in the table. */
    public static boolean[] columnsOf(List<DbfField> fields, ExpressionNode condition) {
        java.util.Set<String> names = new java.util.HashSet<>();
        collectColumnNames(condition, names);
        boolean[] mask = new boolean[fields.size()];
        for (String name : names) {
            int idx = indexOfField(fields, name);
            if (idx < 0) {
                return null;
            }
            mask[idx] = true;
        }
        return mask;
    }

    private static int indexOfField(List<DbfField> fields, String name) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).getName().equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    /** Collects column names referenced in an expression tree (excludes RECNO). */
    private static void collectColumnNames(ExpressionNode n,
            java.util.Set<String> out) {
        if (n == null) {
            return;
        }
        if (n.isColumn()) {
            if (!n.isRecno() && n.getColumnName() != null) {
                out.add(n.getColumnName().toUpperCase(java.util.Locale.ROOT));
            }
            return;
        }
        if (n.isAggregate()) {
            collectColumnNames(n.getAggregateArg(), out);
        }
        collectColumnNames(n.getLeft(), out);
        collectColumnNames(n.getRight(), out);
        if (n.getArguments() != null) {
            for (ExpressionNode a : n.getArguments()) {
                collectColumnNames(a, out);
            }
        }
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
    public void reset() {
        reader.beforeFirst();
    }

    @Override
    public boolean supportsReset() {
        return true;
    }

    @Override
    public long estimateRowCount() {
        return reader.getHeader().getRecordCount();
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
