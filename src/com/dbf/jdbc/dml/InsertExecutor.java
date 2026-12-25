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
import com.dbf.jdbc.sql.parser.ParameterBinding;
import com.dbf.jdbc.sql.parser.Parser;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfWriter;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Runs INSERT, and batched INSERTs from {@link com.dbf.jdbc.DBFPreparedStatement}: rows are
 * appended under the Clipper APPEND lock in one bulk write, their RECNOs become the generated
 * keys, and writable .NTX indexes get the new keys (indexWrite=on).
 */
public class InsertExecutor extends DmlSupport {

    public InsertExecutor(StatementContext context) {
        super(context);
    }

    /** The parts of INSERT INTO table [(col, ...)] VALUES (value, ...). */
    private static final class ParsedInsert {
        String table;
        String[] columns; // null = every column, in file order
        List<String> values;
    }

    private static ParsedInsert parse(String sql) throws SQLException {
        ParsedInsert p = new ParsedInsert();
        int intoPos = expectKeyword(sql, skipWhitespace(sql, 0), "INSERT");
        intoPos = expectKeyword(sql, skipWhitespace(sql, intoPos), "INTO");
        int valuesPos = findTopLevelKeyword(sql, intoPos, "VALUES");
        if (valuesPos < 0) {
            throw new SQLException("INSERT requires a VALUES clause: " + sql, "42000");
        }

        String target = sql.substring(intoPos, valuesPos).trim();
        int colParen = target.indexOf('(');
        p.table = DBFConnection.normalizeTableName(colParen < 0 ? target : target.substring(0, colParen));
        if (p.table.isEmpty()) {
            throw new SQLException("Missing table name in INSERT: " + sql, "42000");
        }
        if (colParen >= 0) {
            if (!target.endsWith(")")) {
                throw new SQLException("Malformed column list in INSERT: " + sql, "42000");
            }
            p.columns = target.substring(colParen + 1, target.length() - 1).split(",");
            for (int i = 0; i < p.columns.length; i++) {
                p.columns[i] = unquoteIdentifier(p.columns[i]);
            }
        }

        int open = skipWhitespace(sql, valuesPos + "VALUES".length());
        int close = open < sql.length() && sql.charAt(open) == '(' ? matchingParen(sql, open) : -1;
        if (close < 0) {
            throw new SQLException("Malformed VALUES clause: " + sql, "42000");
        }
        String rest = stripSemicolon(sql.substring(close + 1));
        if (!rest.isEmpty()) {
            throw new SQLException(rest.startsWith(",")
                ? "Only one row per INSERT is supported (use addBatch for more)"
                : "Unexpected text after the VALUES list: " + rest, "42000");
        }
        p.values = splitTopLevel(sql.substring(open + 1, close));
        return p;
    }

    /**
     * One VALUES item: a literal, a bound parameter, or an expression without columns such as
     * {@code DATE()} or {@code 5 * 2}. Anything else is an error; it used to be stored as text.
     */
    private Object value(String item) throws SQLException {
        String text = item.trim();
        if (text.isEmpty()) {
            throw new SQLException("Empty value in the VALUES list", "42000");
        }
        char first = text.charAt(0);
        if (first == '?' || first == '#' || text.equalsIgnoreCase("NULL")
                || text.matches("[+-]?\\d{1,9}") || text.matches("(?i)\\.[TFYN]\\.")) {
            return parseValue(text);
        }
        if (text.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")) {
            return new java.math.BigDecimal(text); // keeps every digit
        }
        try {
            ExpressionNode expression =
                new Parser(new StringReader(text), connection.isMatchJet()).parseCompleteExpression();
            return new RowExpressionEvaluator(new String[0]).evaluate(expression, new Object[0]);
        } catch (IOException | Parser.ParseException e) {
            throw new SQLException("Invalid value in INSERT: " + text + " (" + e.getMessage() + ")",
                "42000", e);
        }
    }

    private Object[] rowOf(ParsedInsert insert) throws SQLException {
        Object[] row = new Object[insert.values.size()];
        for (int i = 0; i < row.length; i++) {
            row[i] = value(insert.values.get(i));
        }
        return row;
    }

    public int executeInsert(String sql) throws SQLException {
        ParsedInsert insert = parse(sql);
        List<Object[]> rows = new ArrayList<>();
        rows.add(rowOf(insert));
        try {
            return executeMappedInsert(insert.table, insert.columns, rows).length;
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Insert", e);
        }
    }

    /** Runs one INSERT for many parameter sets: parsed once, all rows written by one writer. */
    public int[] executeBatch(String markedSql, List<Object[]> parameterSets) throws SQLException {
        ParsedInsert insert = parse(markedSql);
        List<Object[]> rows = new ArrayList<>(parameterSets.size());
        for (Object[] parameters : parameterSets) {
            Object[] previous = ParameterBinding.bind(parameters);
            try {
                rows.add(rowOf(insert));
            } finally {
                ParameterBinding.restore(previous);
            }
        }
        try {
            return executeMappedInsert(insert.table, insert.columns, rows);
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Batch insert", e);
        }
    }

    /**
     * Inserts rows whose values are positionally aligned with {@code columns}
     * (or with the table's fields when columns is null), through a single
     * writer. Captures each new row's RECNO for getGeneratedKeys().
     */
    public int[] executeMappedInsert(String tableName, String[] columns,
            List<Object[]> rows) throws SQLException, IOException {
        String filePath = connection.getPath() + "/" + tableName + ".dbf";
        // Clipper-style APPEND lock (header + new record slots): users editing
        // existing records in another program are not blocked by an insert.
        WriteLock lock = connection.beginAppend(tableName, rows.size());
        try (DbfWriter writer = new DbfWriter(filePath, getCharset())) {
            List<DbfField> fields = writer.getHeader().getFields();

            int[] columnIdx = null;
            if (columns != null) {
                columnIdx = new int[columns.length];
                for (int i = 0; i < columns.length; i++) {
                    columnIdx[i] = findFieldIndex(fields, columns[i]);
                    if (columnIdx[i] < 0) {
                        throw new SQLException("Unknown column in INSERT: " + columns[i], "42S22");
                    }
                }
            }

            List<Object[]> mapped = new ArrayList<>(rows.size());
            for (Object[] row : rows) {
                int expected = columnIdx != null ? columnIdx.length : fields.size();
                if (row.length != expected) {
                    throw new SQLException((row.length > expected ? "Too many" : "Not enough")
                        + " values: expected " + expected + ", got " + row.length, "21S01");
                }
                Object[] values = new Object[fields.size()];
                for (int i = 0; i < row.length; i++) {
                    values[columnIdx != null ? columnIdx[i] : i] = row[i];
                }
                mapped.add(values);
            }

            int[] recordNumbers = writer.insertRecords(mapped, (first, records, count) -> {
                connection.recordAppend(tableName, first, records, count);
                connection.flushJournal();
            });
            reportLossyValues(writer);
            int[] results = new int[recordNumbers.length];
            for (int i = 0; i < recordNumbers.length; i++) {
                context.generatedKeys().add(recordNumbers[i]);
                results[i] = 1;
            }
            writer.close(); // data on disk before the index keys point at it
            // Keys are added while the new records are still locked -- as
            // Clipper/Harbour do -- so no other program can touch these
            // records before their keys exist.
            maintainIndexesAfterInsert(tableName, recordNumbers);
            return results;
        } finally {
            connection.endWrite(lock);
        }
    }
}
