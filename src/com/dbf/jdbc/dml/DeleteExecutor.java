package com.dbf.jdbc.dml;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.engine.expr.FilterEngine;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfFormat;
import com.dbf.jdbc.storage.DbfReader;
import com.dbf.jdbc.storage.DbfWriter;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Runs DELETE: finds candidate records without locks, then locks just those records (Clipper
 * RLOCK offsets), re-reads and re-checks each under the lock and marks it deleted (xBase soft
 * delete; PACK is not performed).
 */
public class DeleteExecutor extends DmlSupport {

    public DeleteExecutor(StatementContext context) {
        super(context);
    }

    public int executeDelete(String sql) throws SQLException {
        try {
            // DELETE FROM table [WHERE condition]
            int fromPos = expectKeyword(sql, skipWhitespace(sql, 0), "DELETE");
            fromPos = expectKeyword(sql, skipWhitespace(sql, fromPos), "FROM");
            int wherePos = findTopLevelWhere(sql, fromPos);
            String whereClause = wherePos < 0 ? null : sql.substring(wherePos + 5);
            String tableName = DBFConnection.normalizeTableName(
                stripSemicolon(sql.substring(fromPos, wherePos < 0 ? sql.length() : wherePos)));

            String filePath = connection.getPath() + "/" + tableName + ".dbf";
            ExpressionNode whereExpr = parseDmlWhere(whereClause);
            try (DbfReader reader = openReader(filePath)) {
                List<DbfField> fields = reader.getHeader().getFields();
                FilterEngine filter = whereExpr == null ? null : new FilterEngine(whereExpr, fields);
                boolean[] whereMask = dmlDecodeMask(fields, whereExpr);

                // Phase 1 (no locks): records the WHERE selects.
                List<Integer> candidates = new ArrayList<>();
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
                    return 0;
                }

                // Phase 2: lock just those records; phase 3: re-read + re-check under lock.
                int affected = 0;
                WriteLock lock =
                    connection.beginRecordWrite(tableName, toIntArray(candidates));
                try {
                    try (DbfWriter writer = new DbfWriter(filePath, getCharset())) {
                        RecordChanges changes = new RecordChanges(tableName, writer);
                        for (int recno : candidates) {
                            byte[] original = writer.readRecord(recno);
                            if (original == null || original[0] == DbfFormat.RECORD_DELETED) {
                                continue;
                            }
                            if (filter != null && !filter.matches(
                                    reader.decodeRecord(original, whereMask), recno)) {
                                continue;
                            }
                            byte[] deleted = original.clone();
                            deleted[0] = DbfFormat.RECORD_DELETED;
                            changes.add(recno, original, deleted);
                            affected++;
                        }
                        changes.write();
                    }
                    // xBase DELETE only sets the deleted flag: index keys don't
                    // change (Clipper keeps deleted records in its indexes), so
                    // there is nothing to maintain.
                    return affected;
                } finally {
                    connection.endWrite(lock);
                }
            }
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Delete", e);
        }
    }
}
