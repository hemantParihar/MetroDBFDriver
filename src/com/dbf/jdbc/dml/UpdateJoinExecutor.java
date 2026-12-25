package com.dbf.jdbc.dml;

import java.io.IOException;
import java.io.StringReader;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.engine.expr.RowExpressionEvaluator;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.parser.Parser;
import com.dbf.jdbc.sql.parser.TokenType;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfFormat;
import com.dbf.jdbc.storage.DbfReader;
import com.dbf.jdbc.storage.DbfWriter;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Runs the MS Access / Jet form UPDATE target [AS t] [INNER] JOIN other [AS o] ON equi-join
 * SET ... [WHERE ...]: the join table is read into a hash map keyed on the (composite) join
 * key and every matching target record is updated. Unmatched target records are unchanged.
 */
public class UpdateJoinExecutor extends DmlSupport {

    public UpdateJoinExecutor(StatementContext context) {
        super(context);
    }

    /** True for an Access/Jet UPDATE with a JOIN: {@code UPDATE t1 [JOIN t2 ON ..] SET ..}. */
    static boolean isJoinUpdate(String sql) {
        int i = skipWhitespace(sql, 0);
        int end = i;
        while (end < sql.length() && isWordChar(sql.charAt(end))) end++;
        if (!sql.substring(i, end).equalsIgnoreCase("UPDATE")) return false;
        int setPos = findTopLevelKeyword(sql, end, "SET");
        if (setPos < 0) return false;
        int joinPos = findTopLevelKeyword(sql, end, "JOIN");
        return joinPos >= 0 && joinPos < setPos;
    }

    /**
     * Executes a correlated multi-table UPDATE (MS Access / Jet syntax):
     * {@code UPDATE target [AS a] [INNER] JOIN other [AS b] ON a.k=b.k [AND ..]
     * SET a.col = <expr over a and b> [, ..] [WHERE <expr over a and b>]}.
     *
     * <p>The join table is read into memory and indexed by the composite equi-join
     * key; each target row that has a match is updated by evaluating the SET (and
     * optional WHERE) expressions against the alias-qualified combined row. Only
     * the target table is written, locked and re-indexed.
     */
    int executeUpdateJoin(String sql) throws SQLException {
        try {
            int i = skipWhitespace(sql, 0);
            i = expectKeyword(sql, i, "UPDATE");
            int setPos = findTopLevelKeyword(sql, i, "SET");
            if (setPos < 0) {
                throw new SQLException("Missing SET in UPDATE statement: " + sql);
            }
            int wherePos = findTopLevelKeyword(sql, setPos + 3, "WHERE");

            String header = sql.substring(i, setPos).trim();
            String setClause = (wherePos >= 0 ? sql.substring(setPos + 3, wherePos)
                                              : sql.substring(setPos + 3)).trim();
            String whereClause = wherePos >= 0 ? sql.substring(wherePos + 5).trim() : null;

            int joinPos = findTopLevelKeyword(header, 0, "JOIN");
            int onPos = findTopLevelKeyword(header, joinPos + 4, "ON");
            if (onPos < 0) {
                throw new SQLException("UPDATE ... JOIN requires an ON clause: " + sql);
            }
            String[] tgt = parseTableAndAlias(header.substring(0, joinPos).trim());
            String[] oth = parseTableAndAlias(header.substring(joinPos + 4, onPos).trim());
            String onCond = header.substring(onPos + 2).trim();

            String targetTable = DBFConnection.normalizeTableName(tgt[0]);
            String targetAlias = tgt[1] != null ? tgt[1] : targetTable;
            String joinTable = DBFConnection.normalizeTableName(oth[0]);
            String joinAlias = oth[1] != null ? oth[1] : joinTable;

            ExpressionNode onExpr =
                new Parser(new StringReader(onCond)).parseCompleteExpression();
            List<ExpressionNode> eqs = new ArrayList<>();
            collectAndConjuncts(onExpr, eqs);
            if (eqs.isEmpty()) {
                throw new SQLException("UPDATE ... JOIN ON must be an equi-join: " + onCond);
            }

            String targetPath = connection.getPath() + "/" + targetTable + ".dbf";
            String joinPath = connection.getPath() + "/" + joinTable + ".dbf";

            // 1. Read the join table fully into memory.
            List<DbfField> joinFields;
            List<Object[]> joinRows = new ArrayList<>();
            try (DbfReader jr = openReader(joinPath)) {
                joinFields = jr.getHeader().getFields();
                jr.beforeFirst();
                while (jr.next()) {
                    if (jr.isDeleted()) continue;
                    joinRows.add(readFullRow(jr, joinFields.size()));
                }
            }

            int affected = 0;
            List<Long> changedRecnos = new ArrayList<>();
            {
                try (DbfReader reader = openReader(targetPath)) {

                    List<DbfField> targetFields = reader.getHeader().getFields();

                    // Resolve the equi-join key columns to indexes on each side.
                    int[] tgtKeyIdx = new int[eqs.size()];
                    int[] joinKeyIdx = new int[eqs.size()];
                    for (int k = 0; k < eqs.size(); k++) {
                        ExpressionNode eq = eqs.get(k);
                        if (eq.getType() != TokenType.EQ) {
                            throw new SQLException("UPDATE ... JOIN ON supports only "
                                + "equi-join conditions (col = col, AND-combined): " + onCond);
                        }
                        String[] a = classifyRef(eq.getLeft(), targetAlias, targetTable, joinAlias, joinTable);
                        String[] b = classifyRef(eq.getRight(), targetAlias, targetTable, joinAlias, joinTable);
                        String tgtCol, joinCol;
                        if ("T".equals(side(a)) && "J".equals(side(b))) {
                            tgtCol = a[1]; joinCol = b[1];
                        } else if ("J".equals(side(a)) && "T".equals(side(b))) {
                            tgtCol = b[1]; joinCol = a[1];
                        } else {
                            throw new SQLException("ON condition must reference both the target "
                                + "and the joined table: " + onCond);
                        }
                        tgtKeyIdx[k] = findFieldIndex(targetFields, tgtCol);
                        joinKeyIdx[k] = findFieldIndex(joinFields, joinCol);
                        if (tgtKeyIdx[k] < 0) throw new SQLException("Unknown join column: " + tgtCol);
                        if (joinKeyIdx[k] < 0) throw new SQLException("Unknown join column: " + joinCol);
                    }

                    // Index the join rows by composite key (first match wins).
                    java.util.Map<List<Object>, Object[]> joinByKey = new java.util.HashMap<>();
                    for (Object[] jrow : joinRows) {
                        List<Object> key = new ArrayList<>(joinKeyIdx.length);
                        for (int idx : joinKeyIdx) key.add(normalizeJoinKey(jrow[idx]));
                        joinByKey.putIfAbsent(key, jrow);
                    }

                    // Combined, alias-qualified column names: target fields then join fields.
                    String[] combinedNames = new String[targetFields.size() + joinFields.size()];
                    for (int c = 0; c < targetFields.size(); c++) {
                        combinedNames[c] = targetAlias + "." + targetFields.get(c).getName();
                    }
                    for (int c = 0; c < joinFields.size(); c++) {
                        combinedNames[targetFields.size() + c] =
                            joinAlias + "." + joinFields.get(c).getName();
                    }
                    RowExpressionEvaluator eval =
                        new RowExpressionEvaluator(combinedNames);

                    // Parse SET: LHS -> target column (alias stripped), RHS -> expression.
                    List<String> assignments = splitTopLevel(setClause);
                    int[] setIdx = new int[assignments.size()];
                    ExpressionNode[] setExprs =
                        new ExpressionNode[assignments.size()];
                    for (int a = 0; a < assignments.size(); a++) {
                        int eq = assignments.get(a).indexOf('=');
                        if (eq < 0) throw new SQLException("Malformed SET assignment: " + assignments.get(a));
                        String col = stripAliasPrefix(assignments.get(a).substring(0, eq), targetAlias, targetTable);
                        setIdx[a] = findFieldIndex(targetFields, col);
                        if (setIdx[a] < 0) throw new SQLException("Unknown column in SET: " + col);
                        setExprs[a] = UpdateExecutor.parseSetExpression(
                            assignments.get(a).substring(eq + 1).trim(), connection.isMatchJet());
                    }

                    ExpressionNode whereExpr = whereClause == null ? null
                        : new Parser(new StringReader(whereClause), connection.isMatchJet()).parseCompleteExpression();

                    int tcount = targetFields.size();

                    // Phase 1 (no locks): target records with a join match that pass WHERE.
                    List<Integer> candidates = new ArrayList<>();
                    reader.beforeFirst();
                    while (reader.next()) {
                        if (reader.isDeleted()) continue;
                        int recno = reader.getCurrentRecord() + 1;
                        Object[] combined = joinCombined(readFullRow(reader, tcount),
                            tgtKeyIdx, joinByKey, joinFields.size());
                        if (combined == null) continue; // INNER JOIN: no match -> not updated
                        if (whereExpr != null && !eval.matches(whereExpr, combined, recno)) continue;
                        candidates.add(recno);
                    }
                    if (candidates.isEmpty()) {
                        return 0;
                    }

                    // Phase 2: lock only those target records; phase 3: re-read and
                    // re-evaluate under the lock, patching only the SET fields.
                    WriteLock lock =
                        connection.beginRecordWrite(targetTable, toIntArray(candidates));
                    try {
                        try (DbfWriter writer = new DbfWriter(targetPath, getCharset())) {
                            // All or nothing: see UpdateExecutor
                            for (int recno : candidates) {
                                byte[] original = writer.readRecord(recno);
                                if (original == null || original[0] == DbfFormat.RECORD_DELETED) {
                                    continue;
                                }
                                Object[] combined = joinCombined(reader.decodeRecord(original, null),
                                    tgtKeyIdx, joinByKey, joinFields.size());
                                if (combined == null) continue;
                                if (whereExpr != null && !eval.matches(whereExpr, combined, recno)) continue;
                                for (int s = 0; s < setIdx.length; s++) {
                                    writer.checkValue(setIdx[s], eval.evaluate(setExprs[s], combined));
                                }
                            }
                            RecordChanges changes = new RecordChanges(targetTable, writer);
                            for (int recno : candidates) {
                                byte[] original = writer.readRecord(recno);
                                if (original == null || original[0] == DbfFormat.RECORD_DELETED) {
                                    continue;
                                }
                                Object[] combined = joinCombined(reader.decodeRecord(original, null),
                                    tgtKeyIdx, joinByKey, joinFields.size());
                                if (combined == null) continue;
                                if (whereExpr != null && !eval.matches(whereExpr, combined, recno)) continue;

                                Object[] newVals = new Object[setIdx.length];
                                for (int s = 0; s < setIdx.length; s++) {
                                    newVals[s] = eval.evaluate(setExprs[s], combined);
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
                        maintainIndexesAfterUpdate(targetTable, changedRecnos);
                        return affected;
                    } finally {
                        connection.endWrite(lock);
                    }
                }
            }
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Update", e);
        } catch (Parser.ParseException e) {
            throw new SQLException("Could not parse UPDATE ... JOIN: " + e.getMessage(), e);
        }
    }

    /**
     * For UPDATE ... JOIN: looks up the join row matching {@code row}'s key and
     * returns target columns followed by join columns, or null when unmatched.
     */
    private static Object[] joinCombined(Object[] row, int[] tgtKeyIdx,
            java.util.Map<List<Object>, Object[]> joinByKey, int joinWidth) {
        List<Object> key = new ArrayList<>(tgtKeyIdx.length);
        for (int idx : tgtKeyIdx) key.add(normalizeJoinKey(row[idx]));
        Object[] jrow = joinByKey.get(key);
        if (jrow == null) {
            return null;
        }
        Object[] combined = new Object[row.length + joinWidth];
        System.arraycopy(row, 0, combined, 0, row.length);
        System.arraycopy(jrow, 0, combined, row.length, joinWidth);
        return combined;
    }

    /** Classifies a column ref as target ("T") or join ("J") side; {side, column} or null. */
    private static String[] classifyRef(ExpressionNode ref,
            String tAlias, String tTable, String jAlias, String jTable) {
        if (ref == null || !ref.isColumn()) return null;
        String tbl = ref.getTableName();
        String col = ref.getColumnName();
        if (tbl == null) return new String[] { "?", col };
        if (tbl.equalsIgnoreCase(tAlias) || tbl.equalsIgnoreCase(tTable)) return new String[] { "T", col };
        if (tbl.equalsIgnoreCase(jAlias) || tbl.equalsIgnoreCase(jTable)) return new String[] { "J", col };
        return new String[] { "?", col };
    }

    private static String side(String[] classified) {
        return classified == null ? null : classified[0];
    }

    /** Strips a leading {@code alias.}/{@code table.} qualifier from a SET left-hand side. */
    private static String stripAliasPrefix(String lhs, String alias, String table) {
        String s = lhs.trim();
        int dot = s.indexOf('.');
        if (dot > 0) {
            String pre = s.substring(0, dot).trim();
            if (pre.equalsIgnoreCase(alias) || pre.equalsIgnoreCase(table)) {
                return unquoteIdentifier(s.substring(dot + 1).trim());
            }
        }
        return unquoteIdentifier(s);
    }

    /** Join keys compare case/space like char values; trim strings, leave others. */
    private static Object normalizeJoinKey(Object v) {
        return v instanceof String ? ((String) v).trim() : v;
    }
}
