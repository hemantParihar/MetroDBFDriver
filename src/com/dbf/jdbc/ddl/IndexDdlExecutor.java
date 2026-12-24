package com.dbf.jdbc.ddl;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.util.List;
import java.util.Locale;

import com.dbf.jdbc.DBFConnection;
import com.dbf.jdbc.StatementComponent;
import com.dbf.jdbc.StatementContext;
import com.dbf.jdbc.index.ntx.NtxMaintainer;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;

import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Runs the statements for Clipper .NTX index files:
 * <pre>
 *   CREATE INDEX [IF NOT EXISTS] name ON table (item [, item ...])
 *   DROP INDEX [IF EXISTS] name [ON table]
 *   REINDEX [TABLE] table
 *   REINDEX INDEX name ON table
 * </pre>
 * An item is a column, or a Clipper key expression such as {@code UPPER(NAME)+STR(RECNO(),9)},
 * which is stored in the file as written. Columns become the usual Clipper key terms:
 * {@code NAME}, {@code STR(ID,6)}, {@code DTOS(D_DATE)}.
 */
public class IndexDdlExecutor extends StatementComponent {

    public IndexDdlExecutor(StatementContext context) {
        super(context);
    }

    public int executeCreateIndex(String sql) throws SQLException {
        connection.beginDdl();
        String s = stripSemicolon(sql);
        int i = expectKeyword(s, 0, "CREATE");
        i = skipWhitespace(s, i);
        if (startsWithWord(s, i, "UNIQUE")) {
            throw new SQLFeatureNotSupportedException("UNIQUE indexes are not supported", "0A000");
        }
        i = skipWhitespace(s, expectKeyword(s, i, "INDEX"));
        boolean ifNotExists = startsWithWord(s, i, "IF");
        if (ifNotExists) {
            i = skipWhitespace(s, expectKeyword(s, i, "IF"));
            i = skipWhitespace(s, expectKeyword(s, i, "NOT"));
            i = skipWhitespace(s, expectKeyword(s, i, "EXISTS"));
        }
        int nameEnd = nameEnd(s, i);
        String name = indexName(s.substring(i, nameEnd));
        i = skipWhitespace(s, expectKeyword(s, skipWhitespace(s, nameEnd), "ON"));
        int tableEnd = nameEnd(s, i);
        String table = DBFConnection.normalizeTableName(s.substring(i, tableEnd));
        int open = skipWhitespace(s, tableEnd);
        if (table.isEmpty() || open >= s.length() || s.charAt(open) != '('
                || matchingParen(s, open) != s.length() - 1) {
            throw new SQLException("Expected: CREATE INDEX name ON table (column, ...): " + sql, "42000");
        }
        String items = s.substring(open + 1, s.length() - 1);

        File dbf = tableFile(table);
        File ntx = NtxMaintainer.findIndex(connection.getPath(), name);
        if (ntx != null) {
            if (ifNotExists) {
                return 0;
            }
            throw new SQLException("Index already exists: " + ntx.getName(), "42S11");
        }
        WriteLock lock = connection.lockForDdl(table);
        try {
            NtxMaintainer.create(new File(connection.getPath(), name + ".ntx"), dbf, keyExpression(items, dbf));
        } catch (IOException e) {
            throw new SQLException("Index " + name + " was not created: " + e.getMessage(), "58030", e);
        } finally {
            connection.endWrite(lock);
        }
        return 0;
    }

    public int executeDropIndex(String sql) throws SQLException {
        connection.beginDdl();
        String s = stripSemicolon(sql);
        int i = skipWhitespace(s, expectKeyword(s, 0, "DROP"));
        i = skipWhitespace(s, expectKeyword(s, i, "INDEX"));
        boolean ifExists = startsWithWord(s, i, "IF");
        if (ifExists) {
            i = skipWhitespace(s, expectKeyword(s, i, "IF"));
            i = skipWhitespace(s, expectKeyword(s, i, "EXISTS"));
        }
        int nameEnd = nameEnd(s, i);
        String name = indexName(s.substring(i, nameEnd));
        String table = null;
        i = skipWhitespace(s, nameEnd);
        if (i < s.length()) {
            table = DBFConnection.normalizeTableName(s.substring(skipWhitespace(s, expectKeyword(s, i, "ON"))));
        }
        File ntx = NtxMaintainer.findIndex(connection.getPath(), name);
        if (ntx == null) {
            if (ifExists) {
                return 0;
            }
            throw new SQLException("Index not found: " + name, "42S12");
        }
        if (table != null) {
            requireIndexOf(ntx, table);
        }
        try {
            java.nio.file.Files.delete(ntx.toPath());
        } catch (IOException e) {
            throw new SQLException("Index " + ntx.getName()
                + " could not be deleted; another program may have it open", "58030", e);
        }
        return 0;
    }

    public int executeReindex(String sql) throws SQLException {
        connection.beginDdl();
        String s = stripSemicolon(sql);
        int i = skipWhitespace(s, expectKeyword(s, 0, "REINDEX"));
        File only = null;
        String table;
        // "INDEX name ON table"; a table may itself be called INDEX or TABLE
        int second = skipWhitespace(s, nameEnd(s, i));
        if (startsWithWord(s, i, "INDEX") && second < s.length()) {
            int nameEnd = nameEnd(s, second);
            String name = indexName(s.substring(second, nameEnd));
            table = s.substring(skipWhitespace(s, expectKeyword(s, skipWhitespace(s, nameEnd), "ON")));
            only = NtxMaintainer.findIndex(connection.getPath(), name);
            if (only == null) {
                throw new SQLException("Index not found: " + name, "42S12");
            }
        } else {
            table = startsWithWord(s, i, "TABLE") && second < s.length() ? s.substring(second) : s.substring(i);
        }
        if (table.trim().isEmpty() || nameEnd(table, 0) != table.length()) {
            throw new SQLException("Expected: REINDEX table, or REINDEX INDEX name ON table: " + sql, "42000");
        }
        table = DBFConnection.normalizeTableName(table);
        tableFile(table);
        if (only != null) {
            requireIndexOf(only, table);
        }
        WriteLock lock = connection.lockForDdl(table);
        NtxMaintainer.Report report;
        try {
            report = NtxMaintainer.reindex(connection.getPath(), table, only);
        } finally {
            connection.endWrite(lock);
        }
        if (!report.failed.isEmpty() || (only != null && !report.skipped.isEmpty())) {
            throw new SQLException("Not rebuilt: "
                + String.join("; ", report.failed.isEmpty() ? report.skipped : report.failed), "58030");
        }
        for (String skipped : report.skipped) {
            addWarning(new SQLWarning("Index not rebuilt: " + skipped, "01000"));
        }
        if (report.updated.isEmpty() && report.skipped.isEmpty()) {
            addWarning(new SQLWarning("Table " + table + " has no .NTX index", "01000"));
        }
        return 0;
    }

    // ==================== helpers ====================

    /** The Clipper key expression for the items in the parentheses. */
    private static String keyExpression(String items, File dbf) throws SQLException, IOException {
        StringBuilder key = new StringBuilder();
        try (DbfReader reader = new DbfReader(dbf.getPath(), java.nio.charset.StandardCharsets.ISO_8859_1)) {
            List<DbfField> fields = reader.getHeader().getFields();
            for (String part : splitTopLevel(items)) {
                String item = part.trim();
                String upper = item.toUpperCase(Locale.ROOT);
                if (upper.endsWith(" DESC")) {
                    throw new SQLFeatureNotSupportedException("DESC indexes are not supported", "0A000");
                }
                if (upper.endsWith(" ASC")) {
                    item = item.substring(0, item.length() - 4).trim();
                }
                if (item.isEmpty()) {
                    throw new SQLException("Missing column in CREATE INDEX", "42000");
                }
                if (key.length() > 0) {
                    key.append('+');
                }
                key.append(keyTerm(item, fields));
            }
        }
        return key.toString();
    }

    private static String keyTerm(String item, List<DbfField> fields) throws SQLException {
        String name = unquoteIdentifier(item);
        for (DbfField f : fields) {
            if (!f.getName().equalsIgnoreCase(name)) {
                continue;
            }
            switch (Character.toUpperCase(f.getType())) {
                case 'C':
                    return f.getName();
                case 'N':
                case 'F':
                    return "STR(" + f.getName() + "," + f.getLength()
                        + (f.getDecimalCount() > 0 ? "," + f.getDecimalCount() : "") + ")";
                case 'D':
                    return "DTOS(" + f.getName() + ")";
                default:
                    throw new SQLException("Column " + f.getName() + " cannot be indexed (type "
                        + f.getType() + ")", "42000");
            }
        }
        if (name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new SQLException("Column not found: " + name, "42S22");
        }
        return item;
    }

    private File tableFile(String table) throws SQLException {
        File dbf = NtxMaintainer.resolveDbf(connection.getPath(), table);
        if (dbf == null) {
            throw new SQLException("Table not found: " + table, "42S02");
        }
        return dbf;
    }

    private void requireIndexOf(File ntx, String table) throws SQLException {
        try {
            if (NtxMaintainer.canIndex(ntx, tableFile(table))) {
                return;
            }
        } catch (IOException e) {
            throw new SQLException("Index " + ntx.getName() + " cannot be read: " + e.getMessage(), "58030", e);
        }
        throw new SQLException("The key of index " + ntx.getName() + " does not fit table " + table, "42S12");
    }

    /** Index name without quotes and ".ntx"; it becomes a file name, so no path or wildcard. */
    private static String indexName(String text) throws SQLException {
        String name = unquoteIdentifier(text);
        if (name.toLowerCase(Locale.ROOT).endsWith(".ntx")) {
            name = name.substring(0, name.length() - 4);
        }
        if (!name.matches("[\\p{L}\\p{N}_$#~-]+")) {
            throw new SQLException("Invalid index name: '" + name + "'", "42000");
        }
        return name;
    }

    private static boolean startsWithWord(String s, int i, String word) {
        int end = i + word.length();
        return s.regionMatches(true, i, word, 0, word.length())
            && (end == s.length() || !isWordChar(s.charAt(end)));
    }

    /** End of the plain or quoted name starting at {@code i}. */
    private static int nameEnd(String s, int i) {
        if (i < s.length() && "`\"[".indexOf(s.charAt(i)) >= 0) {
            int close = s.indexOf(s.charAt(i) == '[' ? ']' : s.charAt(i), i + 1);
            return close < 0 ? s.length() : close + 1;
        }
        int end = i;
        while (end < s.length() && !Character.isWhitespace(s.charAt(end)) && s.charAt(end) != '(') {
            end++;
        }
        return end;
    }
}
