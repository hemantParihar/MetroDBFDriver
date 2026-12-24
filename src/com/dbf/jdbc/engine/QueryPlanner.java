package com.dbf.jdbc.engine;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFResultSet;
import com.dbf.jdbc.StatementComponent;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.engine.operator.AliasQualifierStream;
import com.dbf.jdbc.engine.operator.ExpressionFilterOperator;
import com.dbf.jdbc.engine.operator.ExpressionProjectionOperator;
import com.dbf.jdbc.engine.operator.ExternalMergeSortOperator;
import com.dbf.jdbc.engine.operator.FieldAwareStream;
import com.dbf.jdbc.engine.operator.GraceHashJoinOperator;
import com.dbf.jdbc.engine.operator.HashJoinOperator;
import com.dbf.jdbc.engine.operator.LimitOperator;
import com.dbf.jdbc.engine.operator.ProjectedReaderStream;
import com.dbf.jdbc.engine.operator.RecnoListScanOperator;
import com.dbf.jdbc.engine.operator.RowStream;
import com.dbf.jdbc.engine.operator.StreamingTableScanOperator;
import com.dbf.jdbc.engine.expr.RowExpressionEvaluator;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.index.ntx.NtxPlanner;
import com.dbf.jdbc.sql.ast.ColumnNode;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.ast.JoinNode;
import com.dbf.jdbc.sql.ast.OrderByNode;
import com.dbf.jdbc.sql.ast.SelectNode;
import com.dbf.jdbc.sql.parser.Token;
import com.dbf.jdbc.sql.parser.TokenType;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Turns a parsed SELECT into an executable row pipeline and wraps it in a {@link DBFResultSet}.
 * Chooses between: aggregation ({@link AggregateQueryExecutor}); a Clipper .NTX index seek
 * (indexRead=on); the general pipeline of table scans, left-deep hash joins, WHERE filter,
 * ORDER BY (external merge sort or Top-N heap) and projection; or a plain streaming scan.
 * Only referenced columns are decoded, and WHERE terms on the driving table are applied
 * before the joins.
 */
public class QueryPlanner extends StatementComponent {

    public QueryPlanner(StatementContext context) {
        super(context);
    }

    public DBFResultSet buildResultSet(DbfReader reader, SelectNode selectNode)
            throws IOException, SQLException {
        boolean hasJoin = !selectNode.getJoins().isEmpty();
        boolean hasAggregation = selectNode.hasAggregates() || selectNode.getGroupBy() != null;
        boolean hasComputed = hasComputedSelectItems(selectNode);
        boolean hasExprOrderBy = hasExpressionOrderBy(selectNode);

        // A derived-table FROM (subquery) always uses the general pipeline: its
        // base source is a materialized/streamed subquery, not a table scan, so
        // the fast single-table paths (index seek, plain scan) don't apply.
        if (selectNode.getFrom().isSubquery()) {
            if (hasAggregation) {
                return buildJoinedAggregate(reader, selectNode);
            }
            return buildExpressionPipeline(reader, selectNode);
        }

        if (hasAggregation) {
            if (hasJoin) {
                // Aggregate over the joined row stream: scans -> joins feed the
                // aggregator, which applies WHERE/GROUP BY/HAVING/ORDER BY.
                return buildJoinedAggregate(reader, selectNode);
            }
            // Aggregates are computed in one pass; the result is tiny
            // (one row per group), so the reader can be closed right away.
            RowStream aggregateStream = AggregateQueryExecutor.execute(reader, selectNode,
                decodeMask(reader, selectNode));
            reader.close();
            return new DBFResultSet(aggregateStream, null);
        }

        // Fast path: a single-table WHERE that a Clipper .NTX index can seek.
        // Falls through to a full scan when no usable index/predicate exists.
        if (!hasJoin && connection.isIndexReadEnabled() && selectNode.getWhere() != null) {
            DBFResultSet indexed = tryIndexSeek(reader, selectNode);
            if (indexed != null) {
                return indexed;
            }
        }

        if (hasJoin || hasComputed || hasExprOrderBy || sortsByUnselectedColumn(selectNode)) {
            // General pipeline: scan(s) -> joins -> WHERE -> ORDER BY -> project
            return buildExpressionPipeline(reader, selectNode);
        }

        if (selectNode.getOrderBy() != null) {
            // ORDER BY uses an external merge sort: bounded memory,
            // spills sorted runs to disk for large inputs
            ProjectedReaderStream scan = new ProjectedReaderStream(reader, selectNode);
            RowStream sortedStream = new ExternalMergeSortOperator(
                scan, selectNode.getOrderBy(), scan.getColumnNames(), effectiveLimit(selectNode));
            return new DBFResultSet(sortedStream, null);
        }

        // Regular streaming query with possible WHERE
        return new DBFResultSet(reader, selectNode);
    }

    private static boolean hasComputedSelectItems(SelectNode selectNode) {
        for (ColumnNode col : selectNode.getColumns()) {
            if (col.isExpression()) {
                return true;
            }
        }
        return false;
    }

    /** scan(s) -> joins -> WHERE -> ORDER BY -> projection, for a query or a derived table. */
    private RowStream selectStream(DbfReader reader, SelectNode selectNode,
            List<DbfReader> openedReaders, List<DbfField> combinedFields, int limit)
            throws IOException, SQLException {
        RowStream stream = buildScanJoinStream(reader, selectNode, openedReaders, combinedFields);
        if (selectNode.getWhere() != null) {
            stream = new ExpressionFilterOperator(stream, selectNode.getWhere().getCondition());
        }
        if (selectNode.getOrderBy() != null) {
            stream = applyOrderBy(stream, selectNode, combinedFields, limit);
        }
        List<ColumnNode> items = selectNode.getColumns();
        if (!items.isEmpty()) {
            stream = new ExpressionProjectionOperator(stream, items, combinedFields);
        }
        return stream;
    }

    /** ORDER BY a column that is not in the select list: the rows must be sorted before projection. */
    private static boolean sortsByUnselectedColumn(SelectNode selectNode) {
        if (selectNode.getOrderBy() == null || selectNode.getColumns().isEmpty()) {
            return false;
        }
        for (OrderByNode.OrderItem item : selectNode.getOrderBy().getItems()) {
            boolean selected = false;
            for (ColumnNode col : selectNode.getColumns()) {
                String label = col.getAlias() != null ? col.getAlias() : col.getColumnName();
                selected |= col.isStar() || label.equalsIgnoreCase(item.getColumnName());
            }
            if (!selected) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasExpressionOrderBy(SelectNode selectNode) {
        if (selectNode.getOrderBy() == null) {
            return false;
        }
        for (OrderByNode.OrderItem item
                : selectNode.getOrderBy().getItems()) {
            if (item.isExpression()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the general query pipeline for queries with joins and/or
     * computed columns: qualified table scans, a left-deep chain of Grace
     * hash joins, a WHERE filter, an optional ORDER BY (external sort over
     * computed keys), and a final expression projection for the SELECT list.
     */
    private DBFResultSet buildExpressionPipeline(DbfReader reader, SelectNode selectNode)
            throws IOException, SQLException {
        List<DbfReader> openedReaders = new ArrayList<>();
        if (reader != null) {
            openedReaders.add(reader);
        }
        List<DbfField> combinedFields = new ArrayList<>();
        try {
            RowStream stream = selectStream(reader, selectNode, openedReaders, combinedFields,
                effectiveLimit(selectNode));
            return new DBFResultSet(stream, null);
        } catch (SQLException | RuntimeException e) {
            closeQuietly(openedReaders);
            throw e;
        }
    }

    /**
     * Tries to answer a single-table query by seeking a Clipper .NTX index
     * instead of scanning. Returns null (and leaves {@code reader} untouched)
     * whenever no usable index/predicate is found, or the seek is not selective
     * enough to be worth the random I/O -- the caller then scans as usual.
     *
     * <p>On the index path the seek hits feed the same WHERE filter / ORDER BY /
     * projection pipeline as a scan, so results are identical. Re-applying the
     * full WHERE also discards any false positives from an out-of-date index.
     */
    private DBFResultSet tryIndexSeek(DbfReader reader, SelectNode selectNode)
            throws SQLException {
        NtxPlanner.Match match;
        try {
            java.util.List<DbfField> fields = reader.getHeader().getFields();
            String table = selectNode.getFrom().getTableName();
            // Random-access of a large fraction of the file is slower than a
            // sequential scan, so only seek when the index is selective.
            long recordCount = reader.getHeader().getRecordCount();
            int maxHits = (int) Math.max(1, recordCount / 4);
            // TOP/LIMIT, honouring any tighter Statement.setMaxRows() cap, lets the
            // planner stop after N rows when the index order matches ORDER BY.
            int limit = selectNode.getLimit();
            if (context.maxRows() > 0) {
                limit = limit < 0 ? context.maxRows() : Math.min(limit, context.maxRows());
            }
            if (selectNode.isDistinct()) {
                limit = -1; // counts distinct rows, which only the result set knows
            }
            match = NtxPlanner.plan(connection.getPath(), table,
                fields, selectNode.getWhere().getCondition(),
                selectNode.getOrderBy(), limit, maxHits, connection.getLockTimeout(),
                reader.getCharset());
            if (System.getProperty("dbf.indexDebug") != null) {
                System.err.println("[indexDebug] table=" + table + " match="
                    + (match == null ? "none"
                        : match.indexFile + " recnos=" + match.recnos.size()
                            + " ordered=" + match.ordered));
            }
            if (match == null || match.recnos.isEmpty()) {
                return null;
            }
        } catch (RuntimeException e) {
            return null;
        }

        // Committed to the index path: the reader is now owned by the stream.
        try {
            String table = selectNode.getFrom().getTableName();
            String alias = selectNode.getFrom().getAlias();
            List<DbfField> combinedFields =
                new ArrayList<>(reader.getHeader().getFields());

            RowStream stream = new RecnoListScanOperator(
                reader, table, alias, match.recnos);

            if (selectNode.getWhere() != null) {
                stream = new ExpressionFilterOperator(stream,
                    selectNode.getWhere().getCondition());
            }
            // When the index already returns rows in the requested order, skip
            // the sort entirely (the seek even stopped after TOP n rows).
            if (selectNode.getOrderBy() != null && !match.ordered) {
                stream = applyOrderBy(stream, selectNode, combinedFields,
                    effectiveLimit(selectNode));
            }
            List<ColumnNode> items = selectNode.getColumns();
            if (!items.isEmpty()) {
                stream = new ExpressionProjectionOperator(stream, items, combinedFields);
            }
            return new DBFResultSet(stream, null);
        } catch (SQLException | RuntimeException e) {
            try {
                reader.close();
            } catch (IOException suppressed) {
                // original failure is more informative
            }
            throw SQLExceptionFactory.internal(e);
        }
    }

    /**
     * Aggregate query whose FROM has one or more joins. Builds the scan/join
     * stream and hands it to {@link AggregateQueryExecutor}, which applies the
     * WHERE, GROUP BY, HAVING and ORDER BY over the joined (alias-qualified)
     * rows. The executor consumes and closes the stream (and thus every reader
     * in the chain); we only close manually if building the stream fails first.
     */
    private DBFResultSet buildJoinedAggregate(DbfReader reader, SelectNode selectNode)
            throws IOException, SQLException {
        List<DbfReader> openedReaders = new ArrayList<>();
        if (reader != null) {
            openedReaders.add(reader);
        }
        List<DbfField> combinedFields = new ArrayList<>();
        RowStream stream;
        try {
            stream = buildScanJoinStream(reader, selectNode, openedReaders, combinedFields);
        } catch (SQLException | RuntimeException e) {
            closeQuietly(openedReaders);
            throw e;
        }
        RowStream aggregated =
            AggregateQueryExecutor.execute(stream, combinedFields, selectNode);
        return new DBFResultSet(aggregated, null);
    }

    /**
     * Builds the left-deep scan/join stream for a multi-table FROM: a qualified
     * base scan followed by a chain of Grace hash joins. Appends each opened
     * reader to {@code openedReaders} and each source's fields to
     * {@code combinedFields} (aligned to the joined column order).
     */
    private RowStream buildScanJoinStream(DbfReader reader, SelectNode selectNode,
            List<DbfReader> openedReaders,
            List<DbfField> combinedFields)
            throws IOException, SQLException {
        String baseTable = selectNode.getFrom().getTableName();
        String baseAlias = selectNode.getFrom().getAlias();

        // Column pruning: decode only the fields the query references. null means
        // a "*" select item is present -> decode every column (no pruning).
        java.util.Set<String> neededColumns = collectNeededColumnNames(selectNode);

        RowStream stream;
        StreamingTableScanOperator baseScan = null;
        boolean baseIsSubquery = selectNode.getFrom().isSubquery();
        if (baseIsSubquery) {
            // Derived table as the FROM source: build its pipeline and expose its
            // columns qualified by the alias (LOT.CNT, ...). No predicate pushdown
            // applies to a subquery base.
            RowStream sub = buildSubqueryStream(selectNode.getFrom().getSubquery(), openedReaders);
            stream = new AliasQualifierStream(sub, baseAlias);
            appendStreamFields(stream, combinedFields);
        } else {
            baseScan = new StreamingTableScanOperator(reader, baseTable, baseAlias, neededColumns);
            stream = baseScan;
            combinedFields.addAll(baseScan.getSourceFields());
        }

        // Predicate pushdown: apply WHERE conjuncts that reference ONLY the base
        // (driving) table at the scan, before any join. The base table is the
        // preserved side of the left-deep join tree, so filtering it early never
        // changes the result -- but it can collapse a multi-million-row join down
        // to the handful of rows that match (e.g. SALES.V_NO=1129 AND
        // SALES.TYPE='A'). The full WHERE is still applied above the join, so
        // pushed conjuncts are merely a (large) speed-up, not a semantic change.
        if (!baseIsSubquery && !selectNode.getJoins().isEmpty() && selectNode.getWhere() != null) {
            List<ExpressionNode> conjuncts = new ArrayList<>();
            collectAndConjuncts(selectNode.getWhere().getCondition(), conjuncts);
            List<ExpressionNode> pushable = new ArrayList<>();
            for (ExpressionNode c : conjuncts) {
                if (referencesOnlyTable(c, baseTable, baseAlias)) {
                    pushable.add(c);
                }
            }
            if (!pushable.isEmpty()) {
                baseScan.setFilter(andAll(pushable));
            }
        } else if (baseScan != null && selectNode.getWhere() != null) {
            baseScan.setFilter(selectNode.getWhere().getCondition());
        }

        for (JoinNode join : selectNode.getJoins()) {
            String rightAlias = join.getRightTableAlias();
            RowStream rightScan;
            if (join.isSubquery()) {
                // JOIN (SELECT ...) alias ON ...: build the derived table and
                // expose its columns qualified by the alias.
                RowStream sub = buildSubqueryStream(join.getRightSubquery(), openedReaders);
                rightScan = new AliasQualifierStream(sub, rightAlias);
                appendStreamFields(rightScan, combinedFields);
            } else {
                String rightTable = join.getRightTable();
                String rightPath = connection.getPath() + "/" + rightTable + ".dbf";
                DbfReader rightReader = openReader(rightPath);
                openedReaders.add(rightReader);

                StreamingTableScanOperator scan =
                    new StreamingTableScanOperator(rightReader, rightTable, rightAlias, neededColumns);
                rightScan = scan;
                combinedFields.addAll(scan.getSourceFields());
            }

            String[][] keys = resolveJoinKeys(join.getCondition(),
                stream.getColumnNames(), rightScan.getColumnNames());

            stream = new GraceHashJoinOperator(stream, rightScan, keys[0], keys[1],
                HashJoinOperator.JoinType.valueOf(join.getJoinType().name()));
        }
        return stream;
    }

    /**
     * Builds a RowStream for a derived table (a subquery used in FROM or JOIN).
     * Supports an uncorrelated single-table subquery: either an aggregate /
     * GROUP BY select (COUNT/SUM/MAX/... producing one row per group) or a plain
     * projected scan, each with an optional WHERE and ORDER BY. The caller
     * re-qualifies the output columns with the derived table's alias. Any readers
     * opened here are appended to {@code openedReaders} for cleanup on failure.
     */
    private RowStream buildSubqueryStream(SelectNode sub, List<DbfReader> openedReaders)
            throws IOException, SQLException {
        if (sub.getFrom() == null || sub.getFrom().isSubquery()
                || !sub.getJoins().isEmpty() || sub.isDistinct()) {
            throw new SQLException(
                "Only uncorrelated single-table subqueries without DISTINCT are supported in FROM/JOIN");
        }
        String subTable = sub.getFrom().getTableName();
        DbfReader subReader =
            openReader(connection.getPath() + "/" + subTable + ".dbf");
        openedReaders.add(subReader);

        boolean subAgg = sub.hasAggregates() || sub.getGroupBy() != null;
        if (subAgg) {
            // One pass; the result (one row per group) is fully materialized, so
            // the file handle can be released immediately.
            RowStream aggregated = AggregateQueryExecutor.execute(subReader, sub,
                decodeMask(subReader, sub));
            subReader.close();
            openedReaders.remove(subReader);
            return limited(aggregated, sub);
        }

        // The reader stays owned by the returned stream (closed via the outer close cascade).
        return limited(selectStream(subReader, sub, openedReaders, new ArrayList<>(), sub.getLimit()), sub);
    }

    /** Applies a derived table's own TOP n / LIMIT n. */
    private static RowStream limited(RowStream stream, SelectNode sub) {
        return sub.getLimit() >= 0 ? new LimitOperator(stream, sub.getLimit()) : stream;
    }

    /**
     * Appends one DbfField per output column of {@code stream} to
     * {@code combinedFields}, keeping them aligned with the joined column order.
     * Uses the stream's own field definitions when available; otherwise
     * synthesizes generic CHAR placeholders so the alignment (and hence type
     * lookups by index) is never broken.
     */
    private static void appendStreamFields(RowStream stream,
            List<DbfField> combinedFields) {
        String[] names = stream.getColumnNames();
        List<DbfField> fields =
            (stream instanceof FieldAwareStream)
                ? ((FieldAwareStream) stream).getFields()
                : null;
        if (fields != null && fields.size() == names.length) {
            combinedFields.addAll(fields);
            return;
        }
        for (String name : names) {
            int dot = name.lastIndexOf('.');
            DbfField placeholder = new DbfField();
            placeholder.setName(dot >= 0 ? name.substring(dot + 1) : name);
            placeholder.setType('C');
            placeholder.setLength(254);
            placeholder.setDecimalCount(0);
            combinedFields.add(placeholder);
        }
    }

    private static void closeQuietly(List<DbfReader> readers) {
        for (DbfReader r : readers) {
            try {
                r.close();
            } catch (IOException suppressed) {
                // The original failure is more informative
            }
        }
    }

    /**
     * Resolves an equi-join ON condition to the (qualified) key column names on
     * each side. Supports a single equality or several equalities combined with
     * AND ({@code a.x=b.x AND a.y=b.y}); either operand of each equality may
     * name either side. Returns {@code {leftKeys[], rightKeys[]}}, aligned.
     */
    private String[][] resolveJoinKeys(ExpressionNode condition,
            String[] leftColumns, String[] rightColumns) throws SQLException {
        List<ExpressionNode> equalities = new ArrayList<>();
        collectAndConjuncts(condition, equalities);
        if (equalities.isEmpty()) {
            throw new SQLException("Missing join condition in ON");
        }

        List<String> lefts = new ArrayList<>();
        List<String> rights = new ArrayList<>();
        for (ExpressionNode eq : equalities) {
            if (eq.getType() != TokenType.EQ) {
                throw new SQLException("Only equi-join conditions (col = col, "
                    + "optionally AND-combined) are supported in ON");
            }
            ExpressionNode a = eq.getLeft();
            ExpressionNode b = eq.getRight();

            String aLeft = matchColumn(a, leftColumns);
            String bRight = matchColumn(b, rightColumns);
            if (aLeft != null && bRight != null) {
                lefts.add(aLeft);
                rights.add(bRight);
                continue;
            }
            String bLeft = matchColumn(b, leftColumns);
            String aRight = matchColumn(a, rightColumns);
            if (bLeft != null && aRight != null) {
                lefts.add(bLeft);
                rights.add(aRight);
                continue;
            }
            throw new SQLException("Join condition does not reference both tables: "
                + describeRef(a) + " = " + describeRef(b));
        }
        return new String[][] {
            lefts.toArray(new String[0]), rights.toArray(new String[0])
        };
    }

    /**
     * Attaches ORDER BY sort keys as extra columns, sorts with the external
     * merge sort, and leaves the original columns in place for the final
     * projection.
     */
    private RowStream applyOrderBy(RowStream stream,
            SelectNode selectNode,
            List<DbfField> combinedFields, int limit) throws SQLException {
        OrderByNode orderBy = selectNode.getOrderBy();
        RowExpressionEvaluator columns = new RowExpressionEvaluator(stream.getColumnNames());
        List<ExpressionNode> keyExprs = new ArrayList<>();
        List<String> keyNames = new ArrayList<>();
        OrderByNode keyOrder =
            new OrderByNode();

        int i = 0;
        for (OrderByNode.OrderItem item : orderBy.getItems()) {
            String keyName = "__ORDERKEY" + i++;
            ExpressionNode expr;
            if (item.isExpression()) {
                expr = item.getExpression();
            } else {
                // Plain column: build a column reference expression
                expr = new ExpressionNode(
                    new Token(TokenType.IDENTIFIER,
                        item.getColumnName(), 0, 0));
                expr.setColumnName(item.getColumnName());
                expr.setTableName(item.getTableName());
                if (columns.columnIndex(item.getTableName(), item.getColumnName()) < 0
                        && !"RECNO".equalsIgnoreCase(item.getColumnName())) {
                    expr = aliasedItem(selectNode, item);
                }
            }
            keyExprs.add(expr);
            keyNames.add(keyName);
            keyOrder.addItem(new OrderByNode.OrderItem(
                keyName, item.isAscending()));
        }

        if (selectNode.getJoins().isEmpty() && !selectNode.getFrom().isSubquery()
                && columns.columnIndex(null, "RECNO") < 0) {
            // keep the record number, so RECNO() can still be selected after the sort
            ExpressionNode recno = new ExpressionNode(new Token(TokenType.IDENTIFIER, "RECNO", 0, 0));
            recno.setColumnName("RECNO");
            recno.setRecno(true);
            keyExprs.add(recno);
            keyNames.add("RECNO");
        }

        ExpressionProjectionOperator augmented =
            new ExpressionProjectionOperator(stream, combinedFields, keyExprs, keyNames);
        return new ExternalMergeSortOperator(augmented, keyOrder, augmented.getColumnNames(), limit);
    }

    /** The select item whose alias ORDER BY names, as an expression over the input columns. */
    private static ExpressionNode aliasedItem(SelectNode selectNode, OrderByNode.OrderItem item)
            throws SQLException {
        for (ColumnNode col : selectNode.getColumns()) {
            if (item.getTableName() == null && item.getColumnName().equalsIgnoreCase(col.getAlias())) {
                if (col.isExpression()) {
                    return col.getExpression();
                }
                ExpressionNode ref = new ExpressionNode(
                    new Token(TokenType.IDENTIFIER, col.getColumnName(), 0, 0));
                ref.setColumnName(col.getColumnName());
                ref.setTableName(col.getTableName());
                ref.setRecno("RECNO".equalsIgnoreCase(col.getColumnName()));
                return ref;
            }
        }
        throw new SQLException("Unknown column in ORDER BY: " + item.getColumnName(), "42S22");
    }

    /**
     * Effective row cap for a query: the SQL TOP n / LIMIT n, tightened by any
     * {@link #setMaxRows(int)}. Returns &lt;= 0 when there is no cap. Lets the
     * sort use a bounded Top-N heap instead of a full sort.
     */
    private int effectiveLimit(SelectNode selectNode) {
        if (selectNode.isDistinct()) {
            return -1; // the limit counts distinct rows: DBFResultSet applies it
        }
        int lim = selectNode.getLimit();
        if (context.maxRows() > 0) {
            lim = lim < 0 ? context.maxRows() : Math.min(lim, context.maxRows());
        }
        return lim;
    }
}
