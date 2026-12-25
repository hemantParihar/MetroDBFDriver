package com.dbf.jdbc.dml;

import java.io.IOException;
import java.io.StringReader;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.engine.expr.FilterEngine;
import com.dbf.jdbc.engine.expr.RowExpressionEvaluator;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.parser.Parser;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfFormat;
import com.dbf.jdbc.storage.DbfReader;
import com.dbf.jdbc.storage.DbfWriter;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Runs UPDATE ... SET ... [WHERE ...]. SET values may be expressions over the row's original
 * values. Only the SET fields' bytes are rewritten; records are locked individually and
 * re-checked under the lock. Access-style UPDATE ... JOIN is passed to
 * {@link UpdateJoinExecutor}.
 */
public class UpdateExecutor extends DmlSupport {

    public UpdateExecutor(StatementContext context) {
        super(context);
    }

    /** Result of splitting an UPDATE statement into its top-level clauses. */
    private static final class UpdateClauses {
        final String table;
        final String setClause;
        final String whereClause; // null when no WHERE is present

        UpdateClauses(String table, String setClause, String whereClause) {
            this.table = table;
            this.setClause = setClause;
            this.whereClause = whereClause;
        }
    }

    /**
     * Splits {@code UPDATE <table> SET <assignments> [WHERE <condition>]} into
     * its three top-level parts. This is a small hand-written scanner rather
     * than a substring/regex hack: it skips leading whitespace, reads the
     * UPDATE and SET keywords as whole words, and locates the WHERE keyword
     * only when it occurs at the top level (outside string literals and
     * parentheses) and as a complete word -- so a column or value that merely
     * contains the letters "where"/"set" is never mistaken for a keyword. The
     * SET and WHERE clauses are returned as the original substrings so the
     * downstream value parser and {@link Parser} see the text verbatim.
     */
    private static UpdateClauses parseUpdateClauses(String sql) throws SQLException {
        int n = sql.length();
        int i = skipWhitespace(sql, 0);

        i = expectKeyword(sql, i, "UPDATE");
        i = skipWhitespace(sql, i);

        // Table name: a single whitespace-delimited token.
        int tableStart = i;
        while (i < n && !Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        String table = sql.substring(tableStart, i).trim();
        if (table.isEmpty()) {
            throw new SQLException("Missing table name in UPDATE statement: " + sql);
        }

        i = skipWhitespace(sql, i);
        i = expectKeyword(sql, i, "SET");

        int setStart = i;
        int whereStart = findTopLevelWhere(sql, i);

        String setClause;
        String whereClause;
        if (whereStart >= 0) {
            setClause = sql.substring(setStart, whereStart).trim();
            whereClause = sql.substring(whereStart + "WHERE".length()).trim();
        } else {
            setClause = sql.substring(setStart).trim();
            whereClause = null;
        }
        if (setClause.isEmpty()) {
            throw new SQLException("Missing SET assignments in UPDATE statement: " + sql);
        }
        return new UpdateClauses(table, setClause, whereClause);
    }

    /**
     * Parses an UPDATE SET right-hand side into an expression. It may be a
     * literal ({@code 0}, {@code 'x'}, {@code null}), a column ({@code O_BAL}),
     * or arithmetic and functions over columns ({@code O_BAL + DD_DEBIT - DD_CREDIT}).
     */
    static ExpressionNode parseSetExpression(String rhs, boolean matchJet)
            throws SQLException {
        try {
            return new Parser(new StringReader(rhs), matchJet).parseCompleteExpression();
        } catch (IOException | Parser.ParseException e) {
            // storing the unparsed text as a value would corrupt the row silently
            throw new SQLException("Invalid SET value: " + rhs + " (" + e.getMessage() + ")", "42000", e);
        }
    }

    /**
     * SET target column, accepting a qualifier naming the updated table
     * ({@code UPDATE SALES SET SALES.V_TYPE='LC'}), as MS Jet does. A qualifier
     * naming any other table is left in place so it is reported as unknown.
     */
    static String stripTableQualifier(String target, String tableName) {
        String t = target.trim();
        int dot = t.lastIndexOf('.');
        if (dot > 0) {
            String qualifier = DBFConnection.normalizeTableName(t.substring(0, dot).trim());
            if (qualifier.equalsIgnoreCase(tableName)) {
                return unquoteIdentifier(t.substring(dot + 1).trim());
            }
        }
        return unquoteIdentifier(t);
    }

    public int executeUpdateStatement(String sql) throws SQLException {
        if (UpdateJoinExecutor.isJoinUpdate(sql)) {
            return new UpdateJoinExecutor(context).executeUpdateJoin(sql);
        }
        try {
            UpdateClauses parsed = parseUpdateClauses(sql);
            String tableName = DBFConnection.normalizeTableName(parsed.table);
            String setClause = parsed.setClause;
            String whereClause = parsed.whereClause;

            // Parse SET assignments. Each right-hand side is a full expression
            // so a column can be set from other columns, e.g.
            // SET P_OB = O_BAL, P_CL = O_BAL + DD_DEBIT - DD_CREDIT.
            List<String> assignments = splitTopLevel(setClause);
            String[] setColumns = new String[assignments.size()];
            ExpressionNode[] setExprs =
                new ExpressionNode[assignments.size()];

            for (int i = 0; i < assignments.size(); i++) {
                int eq = assignments.get(i).indexOf('=');
                if (eq < 0) {
                    throw new SQLException("Malformed SET assignment: " + assignments.get(i));
                }
                setColumns[i] = stripTableQualifier(
                    assignments.get(i).substring(0, eq).trim(), tableName);
                setExprs[i] = parseSetExpression(
                    assignments.get(i).substring(eq + 1).trim(), connection.isMatchJet());
            }

            String filePath = connection.getPath() + "/" + tableName + ".dbf";
            ExpressionNode whereExpr = parseDmlWhere(whereClause);
            try (DbfReader reader = openReader(filePath)) {
                List<DbfField> fields = reader.getHeader().getFields();
                int[] setIdx = new int[setColumns.length];
                for (int i = 0; i < setColumns.length; i++) {
                    setIdx[i] = findFieldIndex(fields, setColumns[i]);
                    if (setIdx[i] < 0) {
                        throw new SQLException("Unknown column in SET: " + setColumns[i], "42S22");
                    }
                }

                String[] fieldNames = new String[fields.size()];
                for (int i = 0; i < fields.size(); i++) {
                    fieldNames[i] = fields.get(i).getName();
                }
                RowExpressionEvaluator setEval =
                    new RowExpressionEvaluator(fieldNames);
                FilterEngine filter = whereExpr == null ? null : new FilterEngine(whereExpr, fields);

                // Phase 1 (no locks): find the records the WHERE selects,
                // decoding only the columns it references.
                List<Integer> candidates = new ArrayList<>();
                boolean[] whereMask = dmlDecodeMask(fields, whereExpr);
                reader.beforeFirst();
                while (reader.next()) {
                    if (reader.isDeleted()) continue;
                    int recno = reader.getCurrentRecord() + 1;
                    if (filter == null
                            || filter.matches(reader.getCurrentRowPruned(whereMask), recno)) {
                        candidates.add(recno);
                    }
                }
                if (candidates.isEmpty()) {
                    return 0; // nothing to change -> no lock taken at all
                }

                // Phase 2: lock exactly those records (Clipper RLOCK); a METRO user
                // editing some OTHER record does not block this statement.
                ExpressionNode[] maskExprs =
                    java.util.Arrays.copyOf(setExprs, setExprs.length + 1);
                maskExprs[setExprs.length] = whereExpr;
                boolean[] rowMask = dmlDecodeMask(fields, maskExprs);
                int affected = 0;
                List<Long> changedRecnos = new ArrayList<>();
                WriteLock lock =
                    connection.beginRecordWrite(tableName, toIntArray(candidates));
                try {
                    try (DbfWriter writer = new DbfWriter(filePath, getCharset())) {
                        // All or nothing: evaluate every row and check that each new value
                        // fits before the first byte is written. The records are locked,
                        // so the second pass sees the same data.
                        for (int recno : candidates.size() > 1 ? candidates
                                : java.util.Collections.<Integer>emptyList()) {
                            byte[] original = writer.readRecord(recno);
                            if (original == null || original[0] == DbfFormat.RECORD_DELETED) {
                                continue;
                            }
                            Object[] row = reader.decodeRecord(original, rowMask);
                            if (filter != null && !filter.matches(row, recno)) {
                                continue;
                            }
                            for (int i = 0; i < setIdx.length; i++) {
                                writer.checkValue(setIdx[i], setEval.evaluate(setExprs[i], row));
                            }
                        }
                        RecordChanges changes = new RecordChanges(tableName, writer);
                        for (int recno : candidates) {
                            // Phase 3: re-read under the lock (it may have changed
                            // since phase 1) and re-check the WHERE.
                            byte[] original = writer.readRecord(recno);
                            if (original == null || original[0] == DbfFormat.RECORD_DELETED) {
                                continue;
                            }
                            Object[] row = reader.decodeRecord(original, rowMask);
                            if (filter != null && !filter.matches(row, recno)) {
                                continue;
                            }
                            // Evaluate every SET expression against the ORIGINAL
                            // row (assignments don't see each other's new values),
                            // then patch ONLY those fields into the original bytes.
                            Object[] newVals = new Object[setIdx.length];
                            for (int i = 0; i < setIdx.length; i++) {
                                newVals[i] = setEval.evaluate(setExprs[i], row);
                            }
                            byte[] updated = writer.encodeFields(original, setIdx, newVals);
                            affected++;
                            if (!java.util.Arrays.equals(updated, original)) {
                                changes.add(recno, original, updated);
                                changedRecnos.add((long) recno);
                            }
                        }
                        changes.write();
                        reportLossyValues(writer);
                    }
                    maintainIndexesAfterUpdate(tableName, changedRecnos);
                    return affected;
                } finally {
                    connection.endWrite(lock);
                }
            }
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Update", e);
        }
    }
}
