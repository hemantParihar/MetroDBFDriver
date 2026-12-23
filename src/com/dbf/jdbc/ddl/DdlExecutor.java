package com.dbf.jdbc.ddl;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementComponent;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;
import com.dbf.jdbc.storage.DbfVersion;
import com.dbf.jdbc.storage.DbfWriter;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Runs CREATE TABLE, DROP TABLE and ALTER TABLE (ADD / DROP / RENAME COLUMN, RENAME TO).
 * ALTER rebuilds the table file with the new structure, keeping every record (including
 * deleted ones) at its original RECNO.
 */
public class DdlExecutor extends StatementComponent {

    public DdlExecutor(StatementContext context) {
        super(context);
    }

    /**
     * CREATE TABLE name (col TYPE[(p[,s])], ...). The file is created in
     * dBASE III PLUS format (0x03), or 0x83 with a .DBT memo file when a
     * MEMO column is declared.
     */
    public int executeCreateTable(String sql) throws SQLException {
        connection.beginDdl();
        sql = stripSemicolon(sql);
        int tablePos = findTopLevelKeyword(sql, 0, "TABLE");
        if (tablePos < 0) {
            throw new SQLException("Only CREATE TABLE is supported: " + sql);
        }
        int parenPos = sql.indexOf('(', tablePos);
        if (parenPos < 0 || !sql.trim().endsWith(")")) {
            throw new SQLException("CREATE TABLE requires a column list: " + sql);
        }

        String tableName = sql.substring(tablePos + 5, parenPos).trim();
        boolean ifNotExists = false;
        if (tableName.toUpperCase(java.util.Locale.ROOT).startsWith("IF NOT EXISTS")) {
            ifNotExists = true;
            tableName = tableName.substring("IF NOT EXISTS".length()).trim();
        }
        if (tableName.isEmpty()) {
            throw new SQLException("Missing table name in CREATE TABLE", "42000");
        }
        tableName = DBFConnection.normalizeTableName(tableName);

        String filePath = connection.getPath() + "/" + tableName + ".dbf";
        if (new java.io.File(filePath).exists()) {
            if (ifNotExists) return 0;
            throw new SQLException("Table already exists: " + tableName);
        }

        String columnsPart = sql.substring(parenPos + 1, sql.lastIndexOf(')'));
        List<DbfField> fields = new ArrayList<>();
        for (String def : splitTopLevel(columnsPart)) {
            fields.add(parseColumnDefinition(def.trim()));
        }
        if (fields.isEmpty()) {
            throw new SQLException("CREATE TABLE requires at least one column");
        }

        try {
            DbfWriter.createTable(filePath, fields, getCharset());
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("Create table", e);
        }
        return 0;
    }

    /** Maps a SQL column definition to a dBASE III field. */
    private DbfField parseColumnDefinition(String def) throws SQLException {
        // name TYPE[(p[,s])]
        int space = def.indexOf(' ');
        if (space < 0) {
            throw new SQLException("Malformed column definition: " + def);
        }
        String name = def.substring(0, space).trim();
        String typePart = def.substring(space + 1).trim();

        validateColumnName(name);

        String typeName = typePart;
        int precision = -1;
        int scale = 0;
        int p = typePart.indexOf('(');
        if (p >= 0) {
            typeName = typePart.substring(0, p).trim();
            int close = typePart.indexOf(')', p);
            if (close < 0) {
                throw new SQLException("Malformed type in column definition: " + def);
            }
            String[] args = typePart.substring(p + 1, close).split(",");
            try {
                precision = Integer.parseInt(args[0].trim());
                if (args.length > 1) {
                    scale = Integer.parseInt(args[1].trim());
                }
            } catch (NumberFormatException e) {
                throw new SQLException("Invalid precision/scale in: " + def);
            }
        }

        // The driver writes dBASE III files; validate against its real
        // format limits, sourced from the central version table.
        final DbfVersion version = DbfVersion.DBASE_3;

        char dbfType;
        int length;
        int decimals = 0;
        switch (typeName.toUpperCase(java.util.Locale.ROOT)) {
            case "CHAR":
            case "CHARACTER":
            case "VARCHAR":
                int maxChar = version.maxCharLength();
                if (precision == 0 || precision > maxChar) {
                    throw new SQLException("Invalid length for " + name + " " + typeName
                        + "(" + precision + "): must be 1.." + maxChar + " in "
                        + version.displayName(), "42000");
                }
                dbfType = 'C';
                length = precision > 0 ? precision : 30;
                break;
            case "NUMERIC":
            case "DECIMAL":
            case "NUMBER":
                int maxNum = version.maxNumberLength();
                if (precision == 0 || precision > maxNum) {
                    throw new SQLException("Invalid precision for " + name + " " + typeName
                        + "(" + precision + "): must be 1.." + maxNum + " in "
                        + version.displayName(), "42000");
                }
                if (scale < 0 || (scale > 0 && precision > 0 && scale > precision - 2)) {
                    throw new SQLException("Invalid scale for " + name + " " + typeName
                        + "(" + precision + "," + scale + "): scale must leave room "
                        + "for the integer part and decimal point", "42000");
                }
                dbfType = 'N';
                length = precision > 0 ? precision : 10;
                decimals = scale;
                break;
            case "INT":
            case "INTEGER":
                dbfType = 'N';
                length = 10;
                break;
            case "SMALLINT":
                dbfType = 'N';
                length = 6;
                break;
            case "BIGINT":
                dbfType = 'N';
                length = 18;
                break;
            case "DOUBLE":
            case "FLOAT":
            case "REAL":
                dbfType = 'N';
                length = 18;
                decimals = 5;
                break;
            case "DATE":
                dbfType = 'D';
                length = 8;
                break;
            case "BOOLEAN":
            case "LOGICAL":
            case "BIT":
                dbfType = 'L';
                length = 1;
                break;
            case "MEMO":
            case "TEXT":
            case "CLOB":
            case "LONGVARCHAR":
                dbfType = 'M';
                length = 10;
                break;
            default:
                throw new SQLException("Unsupported column type: " + typeName);
        }

        if (!version.supportsType(dbfType)) {
            throw new SQLException("Field type '" + dbfType + "' is not supported by "
                + version.displayName(), "42000");
        }

        DbfField field = new DbfField();
        field.setName(name.toUpperCase(java.util.Locale.ROOT));
        field.setType(dbfType);
        field.setLength(length);
        field.setDecimalCount(decimals);
        return field;
    }

    /** dBASE column name rules: max 10 chars, letter first, then letters/digits/underscore. */
    private static void validateColumnName(String name) throws SQLException {
        if (name.length() > 10) {
            throw new SQLException("Column name '" + name
                + "' exceeds the dBASE III limit of 10 characters");
        }
        if (!name.matches("[A-Za-z][A-Za-z0-9_]*")) {
            throw new SQLException("Invalid column name '" + name
                + "': must start with a letter and contain only letters, digits and underscore");
        }
    }

    /**
     * Supported forms:
     *   ALTER TABLE t ADD [COLUMN] col TYPE[(p[,s])]
     *   ALTER TABLE t DROP [COLUMN] col
     *   ALTER TABLE t RENAME COLUMN old TO new
     *   ALTER TABLE t RENAME TO newname
     *
     * ADD and DROP rebuild the file (DBF records are fixed-width), keeping
     * record numbers - deleted rows are copied through still flagged deleted.
     * Renames touch only the header / file names.
     */
    public int executeAlterTable(String sql) throws SQLException {
        connection.beginDdl();
        String trimmed = sql.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        int tablePos = findTopLevelKeyword(trimmed, 0, "TABLE");
        if (tablePos < 0) {
            throw new SQLException("Only ALTER TABLE is supported: " + sql);
        }

        String rest = trimmed.substring(tablePos + 5).trim();
        int space = indexOfWhitespace(rest);
        if (space < 0) {
            throw new SQLException("Missing action in ALTER TABLE: " + sql);
        }
        String tableName = DBFConnection.normalizeTableName(rest.substring(0, space));
        String action = rest.substring(space).trim();
        String actionUpper = action.toUpperCase(java.util.Locale.ROOT);

        if (actionUpper.startsWith("ADD")) {
            String def = action.substring(3).trim();
            if (def.toUpperCase(java.util.Locale.ROOT).startsWith("COLUMN")) {
                def = def.substring(6).trim();
            }
            return alterAddColumn(tableName, parseColumnDefinition(def));
        }
        if (actionUpper.startsWith("RENAME COLUMN")) {
            String[] parts = action.substring("RENAME COLUMN".length()).trim().split("\\s+");
            if (parts.length != 3 || !"TO".equalsIgnoreCase(parts[1])) {
                throw new SQLException("Expected: ALTER TABLE t RENAME COLUMN old TO new");
            }
            return alterRenameColumn(tableName, parts[0], parts[2]);
        }
        if (actionUpper.startsWith("RENAME TO")) {
            String newName = action.substring("RENAME TO".length()).trim();
            if (newName.isEmpty()) {
                throw new SQLException("Missing new table name in ALTER TABLE RENAME TO");
            }
            return alterRenameTable(tableName, DBFConnection.normalizeTableName(newName));
        }
        if (actionUpper.startsWith("DROP")) {
            String col = action.substring(4).trim();
            if (col.toUpperCase(java.util.Locale.ROOT).startsWith("COLUMN")) {
                col = col.substring(6).trim();
            }
            if (col.isEmpty()) {
                throw new SQLException("Missing column name in ALTER TABLE DROP");
            }
            return alterDropColumn(tableName, col);
        }

        throw new SQLException("Unsupported ALTER TABLE action: " + action);
    }

    private int alterAddColumn(String tableName, DbfField newField)
            throws SQLException {
        List<DbfField> oldFields = readTableFields(tableName);
        for (DbfField f : oldFields) {
            if (f.getName().equalsIgnoreCase(newField.getName())) {
                throw new SQLException("Column already exists: " + newField.getName());
            }
        }

        List<DbfField> newFields = new ArrayList<>();
        int[] sourceIdx = new int[oldFields.size() + 1];
        for (int i = 0; i < oldFields.size(); i++) {
            newFields.add(copyField(oldFields.get(i)));
            sourceIdx[i] = i;
        }
        newFields.add(newField);
        sourceIdx[oldFields.size()] = -1; // new column starts out null

        rebuildTable(tableName, newFields, sourceIdx);
        return 0;
    }

    private int alterDropColumn(String tableName, String columnName) throws SQLException {
        List<DbfField> oldFields = readTableFields(tableName);

        List<DbfField> newFields = new ArrayList<>();
        List<Integer> sources = new ArrayList<>();
        boolean found = false;
        for (int i = 0; i < oldFields.size(); i++) {
            if (oldFields.get(i).getName().equalsIgnoreCase(columnName)) {
                found = true;
                continue;
            }
            newFields.add(copyField(oldFields.get(i)));
            sources.add(i);
        }
        if (!found) {
            throw new SQLException("Column not found: " + columnName);
        }
        if (newFields.isEmpty()) {
            throw new SQLException("Cannot drop the last remaining column of " + tableName);
        }

        int[] sourceIdx = new int[sources.size()];
        for (int i = 0; i < sources.size(); i++) {
            sourceIdx[i] = sources.get(i);
        }
        rebuildTable(tableName, newFields, sourceIdx);
        return 0;
    }

    /** Renaming a column only changes the field descriptor - done in place. */
    private int alterRenameColumn(String tableName, String oldName, String newName)
            throws SQLException {
        validateColumnName(newName);
        String filePath = connection.getPath() + "/" + tableName + ".dbf";
        WriteLock lock = connection.lockForDdl(tableName);
        try (DbfWriter writer = new DbfWriter(filePath, getCharset())) {
            List<DbfField> fields = writer.getHeader().getFields();
            DbfField target = null;
            for (DbfField f : fields) {
                if (f.getName().equalsIgnoreCase(newName)) {
                    throw new SQLException("Column already exists: " + newName);
                }
                if (f.getName().equalsIgnoreCase(oldName)) {
                    target = f;
                }
            }
            if (target == null) {
                throw new SQLException("Column not found: " + oldName);
            }
            target.setName(newName.toUpperCase(java.util.Locale.ROOT));
            writer.flushHeader();
        } catch (IOException e) {
            throw new SQLException("Rename column failed: " + e.getMessage(), e);
        } finally {
            connection.endWrite(lock);
        }
        return 0;
    }

    private int alterRenameTable(String tableName, String newName) throws SQLException {
        String basePath = connection.getPath() + "/";
        java.io.File source = new java.io.File(basePath + tableName + ".dbf");
        java.io.File target = new java.io.File(basePath + newName + ".dbf");
        if (!source.exists()) {
            throw new SQLException("Table not found: " + tableName);
        }
        if (target.exists()) {
            throw new SQLException("Table already exists: " + newName);
        }
        // fails if another program holds a record or table lock
        connection.endWrite(connection.lockForDdl(tableName));
        if (!source.renameTo(target)) {
            throw new SQLException("Could not rename table file: " + source);
        }
        for (String ext : new String[] { ".dbt", ".fpt", ".ndx", ".mdx" }) {
            java.io.File companion = new java.io.File(basePath + tableName + ext);
            if (companion.exists()
                    && !companion.renameTo(new java.io.File(basePath + newName + ext))
                    && (ext.equals(".dbt") || ext.equals(".fpt"))) {
                target.renameTo(source); // keep the table together with its memo file
                throw new SQLException("Could not rename memo file: " + companion);
            }
        }
        return 0;
    }

    private List<DbfField> readTableFields(String tableName) throws SQLException {
        String filePath = connection.getPath() + "/" + tableName + ".dbf";
        try (DbfReader reader = new DbfReader(filePath, getCharset())) {
            return new ArrayList<>(reader.getHeader().getFields());
        } catch (IOException e) {
            throw new SQLException("Cannot open table " + tableName + ": " + e.getMessage(), e);
        }
    }

    private static DbfField copyField(DbfField source) {
        DbfField copy = new DbfField();
        copy.setName(source.getName());
        copy.setType(source.getType());
        copy.setLength(source.getLength());
        copy.setDecimalCount(source.getDecimalCount());
        return copy;
    }

    /**
     * Rewrites the table with a new structure. Every new column takes its
     * value from {@code sourceIdx[i]} in the old row (-1 = null). Rows are
     * copied in chunks, deleted rows stay deleted, so RECNOs are unchanged.
     */
    private void rebuildTable(String tableName, List<DbfField> newFields,
            int[] sourceIdx) throws SQLException {
        String basePath = connection.getPath() + "/";
        String filePath = basePath + tableName + ".dbf";
        String tempName = tableName + "_alt";
        String tempPath = basePath + tempName + ".dbf";

        java.io.File tempDbf = new java.io.File(tempPath);
        java.io.File tempDbt = new java.io.File(basePath + tempName + ".dbt");
        if (tempDbf.exists() || tempDbt.exists()) {
            throw new SQLException("Temporary file already exists: " + tempPath);
        }

        // Held while the rows are copied, so no other program's write is lost; released just
        // before the files are swapped (Windows cannot rename a file that is open).
        WriteLock lock = connection.lockForDdl(tableName);
        try {
            DbfWriter.createTable(tempPath, newFields, getCharset());

            try (DbfReader reader = new DbfReader(filePath, getCharset());
                 DbfWriter writer = new DbfWriter(tempPath, getCharset())) {

                int oldFieldCount = reader.getHeader().getFieldCount();
                final int chunkSize = 4096;
                List<Object[]> chunk = new ArrayList<>(chunkSize);
                List<Boolean> chunkDeleted = new ArrayList<>(chunkSize);

                reader.beforeFirst();
                while (reader.next()) {
                    Object[] oldRow = readFullRow(reader, oldFieldCount);
                    Object[] newRow = new Object[newFields.size()];
                    for (int i = 0; i < sourceIdx.length; i++) {
                        newRow[i] = sourceIdx[i] >= 0 ? oldRow[sourceIdx[i]] : null;
                    }
                    chunk.add(newRow);
                    chunkDeleted.add(reader.isDeleted());

                    if (chunk.size() >= chunkSize) {
                        copyChunk(writer, chunk, chunkDeleted);
                    }
                }
                if (!chunk.isEmpty()) {
                    copyChunk(writer, chunk, chunkDeleted);
                }
            }

            connection.endWrite(lock);
            lock = null;

            // Swap with a backup so the original survives a failed rename.
            // Memo text was re-resolved into the new file, so old memo
            // files are replaced wholesale.
            java.io.File original = new java.io.File(filePath);
            java.io.File backupDbf = new java.io.File(basePath + tempName + "_bak.dbf");
            if (!original.renameTo(backupDbf)) {
                throw new SQLException("Could not replace table file: " + filePath);
            }
            java.io.File backupDbt = null;
            for (String ext : new String[] { ".dbt", ".fpt" }) {
                java.io.File memo = new java.io.File(basePath + tableName + ext);
                if (memo.exists()) {
                    backupDbt = new java.io.File(basePath + tempName + "_bak" + ext);
                    if (!memo.renameTo(backupDbt)) {
                        backupDbf.renameTo(original);
                        throw new SQLException("Could not replace memo file: " + memo);
                    }
                }
            }

            if (!tempDbf.renameTo(original)) {
                // Restore the original before failing
                backupDbf.renameTo(original);
                if (backupDbt != null) {
                    String ext = backupDbt.getName().endsWith(".fpt") ? ".fpt" : ".dbt";
                    backupDbt.renameTo(new java.io.File(basePath + tableName + ext));
                }
                throw new SQLException("Could not move rebuilt table into place: " + tempPath);
            }
            if (tempDbt.exists()
                    && !tempDbt.renameTo(new java.io.File(basePath + tableName + ".dbt"))) {
                // without its memo file the new table is useless: put the old pair back
                original.delete();
                backupDbf.renameTo(original);
                if (backupDbt != null) {
                    String ext = backupDbt.getName().endsWith(".fpt") ? ".fpt" : ".dbt";
                    backupDbt.renameTo(new java.io.File(basePath + tableName + ext));
                }
                throw new SQLException("Could not move rebuilt memo file into place: " + tempDbt);
            }

            backupDbf.delete();
            if (backupDbt != null) {
                backupDbt.delete();
            }
        } catch (IOException e) {
            throw SQLExceptionFactory.writeError("ALTER TABLE", e);
        } finally {
            connection.endWrite(lock);
            // Clean up leftovers from a failed rebuild
            if (tempDbf.exists()) tempDbf.delete();
            if (tempDbt.exists()) tempDbt.delete();
        }
    }

    private void copyChunk(DbfWriter writer, List<Object[]> chunk, List<Boolean> deleted)
            throws IOException {
        int[] recordNumbers = writer.insertRecords(chunk);
        for (int i = 0; i < recordNumbers.length; i++) {
            if (deleted.get(i)) {
                writer.deleteRecord(recordNumbers[i]);
            }
        }
        chunk.clear();
        deleted.clear();
    }

    /** DROP TABLE [IF EXISTS] name - removes the .dbf and companion files. */
    public int executeDropTable(String sql) throws SQLException {
        connection.beginDdl();
        int tablePos = findTopLevelKeyword(sql, 0, "TABLE");
        if (tablePos < 0) {
            throw new SQLException("Only DROP TABLE is supported: " + sql);
        }
        String tableName = sql.substring(tablePos + 5).trim();
        boolean ifExists = false;
        if (tableName.toUpperCase(java.util.Locale.ROOT).startsWith("IF EXISTS")) {
            ifExists = true;
            tableName = tableName.substring("IF EXISTS".length()).trim();
        }
        if (tableName.endsWith(";")) {
            tableName = tableName.substring(0, tableName.length() - 1).trim();
        }
        tableName = DBFConnection.normalizeTableName(tableName);

        String basePath = connection.getPath() + "/" + tableName;
        java.io.File dbf = new java.io.File(basePath + ".dbf");
        if (!dbf.exists()) {
            if (ifExists) return 0;
            throw new SQLException("Table not found: " + tableName);
        }
        // fails if another program holds a record or table lock
        connection.endWrite(connection.lockForDdl(tableName));
        if (!dbf.delete()) {
            throw new SQLException("Could not delete table file: " + dbf);
        }
        // Companion files are best-effort
        for (String ext : new String[] { ".dbt", ".fpt", ".ndx", ".mdx" }) {
            java.io.File companion = new java.io.File(basePath + ext);
            if (companion.exists()) {
                companion.delete();
            }
        }
        return 0;
    }
}
