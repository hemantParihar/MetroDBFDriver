package com.dbf.jdbc.dml;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.lock.WriteLock;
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

    public int executeInsert(String sql) throws SQLException {
        try {
            // Parse INSERT INTO table [(col1, col2)] VALUES (val1, val2)
            String upper = sql.toUpperCase();
            int intoPos = upper.indexOf("INTO") + 4;
            int valuesPos = upper.indexOf("VALUES");
            if (valuesPos < 0) {
                throw new SQLException("INSERT requires a VALUES clause: " + sql);
            }

            String beforeValues = sql.substring(intoPos, valuesPos).trim();
            String tableName;
            String[] columns = null;
            int colParen = beforeValues.indexOf('(');
            if (colParen >= 0) {
                tableName = DBFConnection.normalizeTableName(beforeValues.substring(0, colParen).trim());
                int colClose = beforeValues.lastIndexOf(')');
                String columnsStr = beforeValues.substring(colParen + 1, colClose);
                columns = columnsStr.split(",");
                for (int i = 0; i < columns.length; i++) {
                    columns[i] = unquoteIdentifier(columns[i].trim());
                }
            } else {
                tableName = DBFConnection.normalizeTableName(beforeValues);
            }

            int valuesStart = sql.indexOf("(", valuesPos);
            int valuesEnd = sql.lastIndexOf(")");
            if (valuesStart < 0 || valuesEnd <= valuesStart) {
                throw new SQLException("Malformed VALUES clause: " + sql);
            }
            List<String> valueList = splitCsvRespectingQuotes(
                sql.substring(valuesStart + 1, valuesEnd));

            Object[] values = new Object[valueList.size()];
            for (int i = 0; i < valueList.size(); i++) {
                values[i] = parseValue(valueList.get(i));
            }

            List<Object[]> rows = new ArrayList<>();
            rows.add(values);
            int[] results = executeMappedInsert(tableName, columns, rows);
            return results.length;
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Insert", e);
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
                        throw new SQLException("Unknown column in INSERT: " + columns[i]);
                    }
                }
            }

            List<Object[]> mapped = new ArrayList<>(rows.size());
            for (Object[] row : rows) {
                int expected = columnIdx != null ? columnIdx.length : fields.size();
                if (row.length > expected) {
                    throw new SQLException("Too many values: expected " + expected
                        + ", got " + row.length);
                }
                Object[] values = new Object[fields.size()];
                for (int i = 0; i < row.length; i++) {
                    values[columnIdx != null ? columnIdx[i] : i] = row[i];
                }
                mapped.add(values);
            }

            int[] recordNumbers = writer.insertRecords(mapped);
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
