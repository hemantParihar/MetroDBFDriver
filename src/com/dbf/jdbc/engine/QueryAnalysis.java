package com.dbf.jdbc.engine;

import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.sql.ast.ASTNode;
import com.dbf.jdbc.sql.ast.AggregateNode;
import com.dbf.jdbc.sql.ast.ColumnNode;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.ast.JoinNode;
import com.dbf.jdbc.sql.ast.OrderByNode;
import com.dbf.jdbc.sql.ast.SelectNode;
import com.dbf.jdbc.sql.parser.Token;
import com.dbf.jdbc.sql.parser.TokenType;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;

import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Static helpers that inspect a parsed query: AND-conjunct splitting, column references,
 * column pruning masks, predicate pushdown checks and field lookup by name.
 */
public final class QueryAnalysis {

    private QueryAnalysis() {
    }

    /** Flattens an AND-tree of join equalities into a list of equality nodes. */
    public static void collectAndConjuncts(ExpressionNode n,
            List<ExpressionNode> out) {
        if (n == null) {
            return;
        }
        if (n.getType() == TokenType.AND) {
            collectAndConjuncts(n.getLeft(), out);
            collectAndConjuncts(n.getRight(), out);
        } else {
            out.add(n);
        }
    }

    /**
     * True if {@code n} references at least one column and every column it
     * references is explicitly qualified to {@code table} (or {@code alias}).
     * Used to decide a WHERE conjunct can be safely pushed onto the base scan.
     * Unqualified references return false (conservative: they might belong to a
     * joined table), so only fully base-qualified predicates are pushed.
     */
    public static boolean referencesOnlyTable(ExpressionNode n,
            String table, String alias) {
        List<ExpressionNode> cols = new ArrayList<>();
        collectColumns(n, cols);
        if (cols.isEmpty()) {
            return false;
        }
        for (ExpressionNode c : cols) {
            String t = c.getTableName();
            if (t == null) {
                return false;
            }
            if (!t.equalsIgnoreCase(table) && (alias == null || !t.equalsIgnoreCase(alias))) {
                return false;
            }
        }
        return true;
    }

    /** Collects every column reference (excluding RECNO) in an expression tree. */
    public static void collectColumns(ExpressionNode n,
            List<ExpressionNode> out) {
        if (n == null) {
            return;
        }
        if (n.isColumn()) {
            if (!n.isRecno()) {
                out.add(n);
            }
            return;
        }
        if (n.isAggregate()) {
            collectColumns(n.getAggregateArg(), out);
        }
        collectColumns(n.getLeft(), out);
        collectColumns(n.getRight(), out);
        if (n.getArguments() != null) {
            for (ExpressionNode a : n.getArguments()) {
                collectColumns(a, out);
            }
        }
    }

    /**
     * The set of column NAMES (upper-cased, unqualified) referenced anywhere in
     * the query -- select list, WHERE, every JOIN ON, GROUP BY, HAVING and ORDER
     * BY -- so a scan can decode only those fields. Returns {@code null} when a
     * {@code *} select item is present (then every column must be decoded).
     *
     * <p>Intentionally ignores table qualifiers: a name needed for one table is
     * also decoded on any other table that happens to share it. That over-decodes
     * a little but is always correct, and avoids fragile per-table attribution.
     */
    public static java.util.Set<String> collectNeededColumnNames(SelectNode sel) {
        java.util.Set<String> names = new java.util.HashSet<>();
        List<ExpressionNode> refs = new ArrayList<>();

        if (sel.getSelectItems() != null) {
            for (ASTNode item : sel.getSelectItems()) {
                if (item instanceof ColumnNode) {
                    ColumnNode col = (ColumnNode) item;
                    if (col.isStar()) return null;
                    if (col.isExpression()) collectColumns(col.getExpression(), refs);
                    else if (col.getColumnName() != null) names.add(col.getColumnName().toUpperCase(java.util.Locale.ROOT));
                } else if (item instanceof AggregateNode) {
                    collectColumns(((AggregateNode) item).getArgument(), refs);
                }
            }
        }
        if (sel.getColumns() != null) {
            for (ColumnNode col : sel.getColumns()) {
                if (col.isStar()) return null;
                if (col.isExpression()) collectColumns(col.getExpression(), refs);
                else if (col.getColumnName() != null) names.add(col.getColumnName().toUpperCase(java.util.Locale.ROOT));
            }
        }
        if (sel.getWhere() != null) collectColumns(sel.getWhere().getCondition(), refs);
        if (sel.getJoins() != null) {
            for (JoinNode j : sel.getJoins()) collectColumns(j.getCondition(), refs);
        }
        if (sel.getGroupBy() != null) {
            for (ExpressionNode k : sel.getGroupBy().getKeys()) {
                collectColumns(k, refs);
            }
        }
        if (sel.getHaving() != null) collectColumns(sel.getHaving().getCondition(), refs);
        if (sel.getOrderBy() != null) {
            for (OrderByNode.OrderItem oi : sel.getOrderBy().getItems()) {
                if (oi.isAggregate()) collectColumns(oi.getAggregate().getArgument(), refs);
                else if (oi.isExpression()) collectColumns(oi.getExpression(), refs);
                else if (oi.getColumnName() != null) names.add(oi.getColumnName().toUpperCase(java.util.Locale.ROOT));
            }
        }

        for (ExpressionNode c : refs) {
            if (c.getColumnName() != null) names.add(c.getColumnName().toUpperCase(java.util.Locale.ROOT));
        }
        return names;
    }

    /**
     * Field decode mask for a single-table query: true for every field whose
     * name the query references anywhere ({@link #collectNeededColumnNames}),
     * or null (decode all) when a {@code *} is selected.
     */
    public static boolean[] decodeMask(DbfReader reader, SelectNode sel) {
        java.util.Set<String> names = collectNeededColumnNames(sel);
        if (names == null) {
            return null;
        }
        List<DbfField> fields = reader.getHeader().getFields();
        boolean[] mask = new boolean[fields.size()];
        for (int i = 0; i < mask.length; i++) {
            mask[i] = names.contains(fields.get(i).getName().toUpperCase(java.util.Locale.ROOT));
        }
        return mask;
    }

    /** Combines conjuncts with AND into a single expression (left-associative). */
    public static ExpressionNode andAll(
            List<ExpressionNode> list) {
        ExpressionNode acc = list.get(0);
        for (int i = 1; i < list.size(); i++) {
            ExpressionNode and =
                new ExpressionNode(
                    new Token(TokenType.AND, "AND", 0, 0));
            and.setLeft(acc);
            and.setRight(list.get(i));
            acc = and;
        }
        return acc;
    }

    public static String matchColumn(ExpressionNode ref,
            String[] columns) {
        if (ref == null || !ref.isColumn()) return null;
        String table = ref.getTableName();
        String col = ref.getColumnName();
        // Exact qualified match first
        if (table != null) {
            String want = (table + "." + col).toUpperCase(java.util.Locale.ROOT);
            for (String c : columns) {
                if (c.equalsIgnoreCase(want)) return c;
            }
            return null;
        }
        // Unqualified: match by column-name suffix
        for (String c : columns) {
            int dot = c.lastIndexOf('.');
            String suffix = dot >= 0 ? c.substring(dot + 1) : c;
            if (suffix.equalsIgnoreCase(col)) return c;
        }
        return null;
    }

    public static String describeRef(ExpressionNode ref) {
        if (ref == null) return "?";
        return (ref.getTableName() != null ? ref.getTableName() + "." : "")
            + (ref.getColumnName() != null ? ref.getColumnName() : ref.getValue());
    }

    public static int findFieldIndex(List<DbfField> fields, String name) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).getName().equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    public static int[] toIntArray(List<Integer> list) {
        int[] a = new int[list.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = list.get(i);
        }
        return a;
    }
}
