package com.dbf.jdbc.dml;

import java.io.IOException;
import java.io.StringReader;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementComponent;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.index.ntx.NtxMaintainer;
import com.dbf.jdbc.lock.RegionLock;
import com.dbf.jdbc.sql.ast.ExpressionNode;
import com.dbf.jdbc.sql.parser.Parser;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfWriter;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Common ground of the INSERT, UPDATE, UPDATE ... JOIN and DELETE executors: WHERE parsing,
 * column pruning for DML scans and Clipper .NTX index upkeep after a write.
 */
public abstract class DmlSupport extends StatementComponent {

    public DmlSupport(StatementContext context) {
        super(context);
    }

    /**
     * Index upkeep after INSERT (indexWrite=on): adds just the new records'
     * keys, in place under each index's exclusive lock -- the same protocol a
     * Clipper/Harbour program uses, so it is safe while METRO has the indexes
     * open. Called while the new records are still locked. Never throws; an
     * index that could not be updated is reported as a statement warning.
     * (No-op inside a transaction: keys are added at commit.)
     */
    protected void maintainIndexesAfterInsert(String tableName, int[] newRecnos) {
        if (!connection.isIndexWriteEnabled() || connection.inTransaction()
                || newRecnos.length == 0) {
            return;
        }
        long[] recnos = new long[newRecnos.length];
        for (int i = 0; i < recnos.length; i++) {
            recnos[i] = newRecnos[i];
        }
        try (RegionLock.RecordProbe probe = recordProbe(tableName)) {
            reportIndexMaintenance(NtxMaintainer.insertKeys(connection.getPath(),
                tableName, getCharset(), recnos, connection.getLockTimeout(), probe));
        }
    }

    /**
     * The changed records of one statement. They are written in groups: first a whole group goes
     * to the transaction's journal, then to the table, so the journal is flushed once per group.
     */
    protected final class RecordChanges {
        private static final int GROUP_BYTES = 4 << 20;

        private final String table;
        private final DbfWriter writer;
        private final List<Integer> recnos = new ArrayList<>();
        private final List<byte[]> originals = new ArrayList<>();
        private final List<byte[]> updates = new ArrayList<>();
        private long bytes;

        RecordChanges(String table, DbfWriter writer) {
            this.table = table;
            this.writer = writer;
        }

        /** Each record may be added once per statement. */
        void add(int recno, byte[] original, byte[] updated) throws IOException {
            recnos.add(recno);
            originals.add(original);
            updates.add(updated);
            bytes += original.length + updated.length;
            if (bytes >= GROUP_BYTES) {
                write();
            }
        }

        /** Writes what is left; call it after the last {@link #add}. */
        void write() throws IOException {
            for (int i = 0; i < recnos.size(); i++) {
                connection.recordChange(table, recnos.get(i), originals.get(i), updates.get(i));
            }
            connection.flushJournal();
            for (int i = 0; i < recnos.size(); i++) {
                writer.writeRecord(recnos.get(i), updates.get(i));
            }
            recnos.clear();
            originals.clear();
            updates.clear();
            bytes = 0;
        }
    }

    /** One warning (SQLState 01004) per column in which text was cut or could not be encoded. */
    protected void reportLossyValues(DbfWriter writer) {
        for (String problem : writer.getLossyColumns()) {
            addWarning(new SQLWarning(problem, "01004"));
        }
    }

    /** Probe for records another program holds locked (null for the sidecar scheme). */
    protected RegionLock.RecordProbe recordProbe(String tableName) {
        return connection.getLockScheme().recordProbe(
            connection.getPath() + "/" + DBFConnection.normalizeTableName(tableName) + ".dbf");
    }

    /** Turns index maintenance failures into SQLWarnings on this statement. */
    protected void reportIndexMaintenance(NtxMaintainer.Report report) {
        for (String failure : report.failed) {
            addWarning(new SQLWarning("Index not updated: " + failure, "01000"));
        }
    }

    /**
     * Index upkeep after UPDATE (indexWrite=on): re-keys just the changed
     * records (delete old key, insert new) in place under each index's
     * exclusive lock, while the records are still locked. Never throws; an index
     * that could not be updated is reported as a statement warning.
     */
    protected void maintainIndexesAfterUpdate(String tableName, List<Long> changedRecnos) {
        if (!connection.isIndexWriteEnabled() || connection.inTransaction()
                || changedRecnos.isEmpty()) {
            return;
        }
        long[] recnos = new long[changedRecnos.size()];
        for (int i = 0; i < recnos.length; i++) {
            recnos[i] = changedRecnos.get(i);
        }
        try (RegionLock.RecordProbe probe = recordProbe(tableName)) {
            reportIndexMaintenance(NtxMaintainer.updateKeys(connection.getPath(),
                tableName, getCharset(), recnos, connection.getLockTimeout(), probe));
        }
    }

    /** Parses a DML WHERE clause into an expression, or null when there is none. */
    protected ExpressionNode parseDmlWhere(String whereClause)
            throws SQLException {
        if (whereClause == null) {
            return null;
        }
        if (whereClause.trim().isEmpty()) {
            // never treat "WHERE <nothing>" as "every row"
            throw new SQLException("WHERE has no condition", "42000");
        }
        try {
            return new Parser(new StringReader(whereClause), connection.isMatchJet()).parseCompleteExpression();
        } catch (IOException | Parser.ParseException e) {
            throw new SQLException("Invalid WHERE clause: " + e.getMessage(), "42000", e);
        }
    }

    /**
     * Decode mask for a DML scan: only the fields the given expressions
     * reference (by name, qualifier ignored), so e.g. an UPDATE of SALES does
     * not decode 100 columns -- or resolve every row's memo -- just to test
     * {@code V_NO=1129}. A name that is not a column of the table is an error: treating
     * it as NULL let a misspelt {@code WHERE ISNULL(NMAE)} match every row.
     */
    protected static boolean[] dmlDecodeMask(List<DbfField> fields,
            ExpressionNode... exprs) throws SQLException {
        boolean[] needed = new boolean[fields.size()];
        List<ExpressionNode> refs = new ArrayList<>();
        for (ExpressionNode e : exprs) {
            collectColumns(e, refs);
        }
        for (ExpressionNode ref : refs) {
            int idx = findFieldIndex(fields, ref.getColumnName());
            if (idx < 0) {
                throw new SQLException("Unknown column: " + ref.getColumnName(), "42S22");
            }
            needed[idx] = true;
        }
        return needed;
    }
}
