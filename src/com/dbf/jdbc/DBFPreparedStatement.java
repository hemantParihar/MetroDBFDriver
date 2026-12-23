package com.dbf.jdbc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.BatchUpdateException;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.JDBCType;
import java.sql.NClob;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

import com.dbf.jdbc.dml.InsertExecutor;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.result.TypeConverter;
import com.dbf.jdbc.sql.JdbcEscapes;
import com.dbf.jdbc.sql.parser.ParameterBinding;

/**
 * {@link PreparedStatement} with real value binding.
 *
 * <p>At prepare time the SQL is scanned once (string literals, quoted identifiers and
 * {@code #date#} literals are skipped) and the k-th {@code ?} is rewritten as the marker
 * {@code ?k}. At execute time the bound values are attached to the executing thread with
 * {@link ParameterBinding}; the SQL lexer turns each marker into a literal token built directly
 * from the Java value, and INSERT/UPDATE value parsing takes the Java object itself. Values are
 * never formatted into SQL text, so a string containing quotes or backslashes, a double such as
 * {@code 1.2345678E7}, a date or a boolean reaches the engine unchanged and cannot alter the
 * statement (no SQL injection).
 *
 * <p>Batched INSERTs are written through one writer (one file open, one header update).
 * Other batched statements run once per parameter set.
 */
public class DBFPreparedStatement extends DBFStatement implements PreparedStatement {

    private final String originalSql;
    /** SQL with the k-th {@code ?} replaced by the marker {@code ?k}. */
    private final String markedSql;
    private final boolean isSelect;
    private final boolean isInsert;
    private final Object[] parameterValues;
    private final boolean[] parameterSet;
    private final int[] parameterTypes;
    private final List<Object[]> batchParameters = new ArrayList<>();

    public DBFPreparedStatement(DBFConnection connection, String sql) throws SQLException {
        super(connection);
        if (sql == null) {
            throw new SQLException("SQL must not be null", "HY009");
        }
        this.originalSql = sql;
        sql = JdbcEscapes.translate(sql);
        List<Integer> positions = findPlaceholders(sql);
        this.markedSql = markPlaceholders(sql, positions);
        int count = positions.size();
        this.parameterValues = new Object[count];
        this.parameterSet = new boolean[count];
        this.parameterTypes = new int[count];
        Arrays.fill(parameterTypes, Types.VARCHAR);
        String head = sql.trim().toUpperCase(Locale.ROOT);
        this.isSelect = head.startsWith("SELECT");
        this.isInsert = head.startsWith("INSERT");
    }

    // ==================== SQL scanning ====================

    /**
     * Offsets of the {@code ?} placeholders, skipping everything the lexer reads as one
     * token: '...' and "..." strings (a doubled quote is an escaped quote), `name` and
     * [name] identifiers and #date# literals.
     */
    static List<Integer> findPlaceholders(String sql) {
        List<Integer> out = new ArrayList<>();
        int n = sql.length();
        for (int i = 0; i < n; i++) {
            char c = sql.charAt(i);
            switch (c) {
                case '\'':
                case '"':
                    i = skipString(sql, i, c);
                    break;
                case '`':
                    i = skipTo(sql, i, '`');
                    break;
                case '[':
                    i = skipTo(sql, i, ']');
                    break;
                case '#':
                    // only a date literal when another # follows on the same line
                    int close = sql.indexOf('#', i + 1);
                    int eol = sql.indexOf('\n', i + 1);
                    if (close > 0 && (eol < 0 || close < eol)) {
                        i = close;
                    }
                    break;
                case '?':
                    out.add(i);
                    break;
                default:
                    break;
            }
        }
        return out;
    }

    private static int skipString(String sql, int start, char quote) {
        int i = start + 1;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == quote) {
                if (i + 1 < n && sql.charAt(i + 1) == quote) {
                    i += 2; // doubled quote = escaped quote
                    continue;
                }
                return i;
            }
            i++;
        }
        return n;
    }

    private static int skipTo(String sql, int start, char close) {
        int end = sql.indexOf(close, start + 1);
        return end < 0 ? sql.length() : end;
    }

    private static String markPlaceholders(String sql, List<Integer> positions) {
        StringBuilder sb = new StringBuilder(sql.length() + positions.size() * 3);
        int last = 0;
        for (int k = 0; k < positions.size(); k++) {
            int p = positions.get(k);
            sb.append(sql, last, p).append(ParameterBinding.marker(k + 1)).append(' ');
            last = p + 1;
        }
        sb.append(sql, last, sql.length());
        return sb.toString();
    }

    // ==================== Parameter setters ====================

    private void setParameter(int index, Object value, int sqlType) throws SQLException {
        checkClosed();
        if (index < 1 || index > parameterValues.length) {
            throw new SQLException("Invalid parameter index " + index + " (statement has "
                + parameterValues.length + " parameters)", "07009");
        }
        parameterValues[index - 1] = value;
        parameterSet[index - 1] = true;
        parameterTypes[index - 1] = sqlType;
    }

    @Override
    public void setNull(int parameterIndex, int sqlType) throws SQLException {
        setParameter(parameterIndex, null, sqlType);
    }

    @Override
    public void setNull(int parameterIndex, int sqlType, String typeName) throws SQLException {
        setNull(parameterIndex, sqlType);
    }

    @Override
    public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        setParameter(parameterIndex, x, Types.BOOLEAN);
    }

    @Override
    public void setByte(int parameterIndex, byte x) throws SQLException {
        setParameter(parameterIndex, (long) x, Types.TINYINT);
    }

    @Override
    public void setShort(int parameterIndex, short x) throws SQLException {
        setParameter(parameterIndex, (long) x, Types.SMALLINT);
    }

    @Override
    public void setInt(int parameterIndex, int x) throws SQLException {
        setParameter(parameterIndex, (long) x, Types.INTEGER);
    }

    @Override
    public void setLong(int parameterIndex, long x) throws SQLException {
        setParameter(parameterIndex, x, Types.BIGINT);
    }

    @Override
    public void setFloat(int parameterIndex, float x) throws SQLException {
        setParameter(parameterIndex, (double) x, Types.FLOAT);
    }

    @Override
    public void setDouble(int parameterIndex, double x) throws SQLException {
        setParameter(parameterIndex, x, Types.DOUBLE);
    }

    @Override
    public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        setParameter(parameterIndex, x, Types.DECIMAL);
    }

    @Override
    public void setString(int parameterIndex, String x) throws SQLException {
        setParameter(parameterIndex, x, Types.VARCHAR);
    }

    @Override
    public void setNString(int parameterIndex, String value) throws SQLException {
        setString(parameterIndex, value);
    }

    /** DBF has no binary column type: bytes are stored as a byte-preserving (ISO-8859-1) string. */
    @Override
    public void setBytes(int parameterIndex, byte[] x) throws SQLException {
        setParameter(parameterIndex, x, Types.VARBINARY);
    }

    @Override
    public void setDate(int parameterIndex, Date x) throws SQLException {
        setParameter(parameterIndex, x, Types.DATE);
    }

    @Override
    public void setDate(int parameterIndex, Date x, Calendar cal) throws SQLException {
        setDate(parameterIndex, x == null || cal == null ? x : new Date(TypeConverter.toLocal(x, cal)));
    }

    @Override
    public void setTime(int parameterIndex, Time x) throws SQLException {
        setParameter(parameterIndex, x, Types.TIME);
    }

    @Override
    public void setTime(int parameterIndex, Time x, Calendar cal) throws SQLException {
        setTime(parameterIndex, x == null || cal == null ? x : new Time(TypeConverter.toLocal(x, cal)));
    }

    /** DBF date fields hold no time: a timestamp binds as its date. */
    @Override
    public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        setParameter(parameterIndex, x, Types.TIMESTAMP);
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x, Calendar cal) throws SQLException {
        setTimestamp(parameterIndex, x == null || cal == null ? x : new Timestamp(TypeConverter.toLocal(x, cal)));
    }

    @Override
    public void setURL(int parameterIndex, URL x) throws SQLException {
        setParameter(parameterIndex, x == null ? null : x.toString(), Types.VARCHAR);
    }

    @Override
    public void setObject(int parameterIndex, Object x) throws SQLException {
        setParameter(parameterIndex, normalize(x),
            x == null ? Types.NULL : TypeConverter.guessSqlType(x));
    }

    /** Converts {@code x} to the requested JDBC type before binding (e.g. "12" as INTEGER). */
    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        setParameter(parameterIndex, convert(normalize(x), targetSqlType), targetSqlType);
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType, int scaleOrLength)
            throws SQLException {
        Object v = convert(normalize(x), targetSqlType);
        if (v instanceof BigDecimal
                && (targetSqlType == Types.DECIMAL || targetSqlType == Types.NUMERIC)) {
            v = ((BigDecimal) v).setScale(scaleOrLength, java.math.RoundingMode.HALF_UP);
        }
        setParameter(parameterIndex, v, targetSqlType);
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setAsciiStream(parameterIndex, x, (long) length);
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException {
        setString(parameterIndex, x == null ? null
            : new String(readBytes(x, length), StandardCharsets.US_ASCII));
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException {
        setAsciiStream(parameterIndex, x, -1L);
    }

    @Override
    @Deprecated
    public void setUnicodeStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setString(parameterIndex, x == null ? null
            : readChars(new InputStreamReader(x, StandardCharsets.UTF_16), -1L));
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException {
        setBinaryStream(parameterIndex, x, (long) length);
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, long length) throws SQLException {
        setBytes(parameterIndex, x == null ? null : readBytes(x, length));
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException {
        setBinaryStream(parameterIndex, x, -1L);
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader x, int length) throws SQLException {
        setCharacterStream(parameterIndex, x, (long) length);
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader x, long length) throws SQLException {
        setString(parameterIndex, x == null ? null : readChars(x, length));
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader x) throws SQLException {
        setCharacterStream(parameterIndex, x, -1L);
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value, long length) throws SQLException {
        setCharacterStream(parameterIndex, value, length);
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value) throws SQLException {
        setCharacterStream(parameterIndex, value, -1L);
    }

    @Override
    public void setClob(int parameterIndex, Clob x) throws SQLException {
        setString(parameterIndex, x == null ? null : x.getSubString(1, toIntLength(x.length())));
    }

    @Override
    public void setClob(int parameterIndex, Reader reader, long length) throws SQLException {
        setCharacterStream(parameterIndex, reader, length);
    }

    @Override
    public void setClob(int parameterIndex, Reader reader) throws SQLException {
        setCharacterStream(parameterIndex, reader, -1L);
    }

    @Override
    public void setNClob(int parameterIndex, NClob value) throws SQLException {
        setClob(parameterIndex, value);
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader, long length) throws SQLException {
        setCharacterStream(parameterIndex, reader, length);
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader) throws SQLException {
        setCharacterStream(parameterIndex, reader, -1L);
    }

    @Override
    public void setBlob(int parameterIndex, Blob x) throws SQLException {
        setBytes(parameterIndex, x == null ? null : x.getBytes(1, toIntLength(x.length())));
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream, long length) throws SQLException {
        setBinaryStream(parameterIndex, inputStream, length);
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream) throws SQLException {
        setBinaryStream(parameterIndex, inputStream, -1L);
    }

    @Override
    public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException {
        setString(parameterIndex, xmlObject == null ? null : xmlObject.getString());
    }

    @Override
    public void setArray(int parameterIndex, Array x) throws SQLException {
        throw new SQLFeatureNotSupportedException("DBF has no ARRAY type");
    }

    @Override
    public void setRef(int parameterIndex, Ref x) throws SQLException {
        throw new SQLFeatureNotSupportedException("DBF has no REF type");
    }

    @Override
    public void setRowId(int parameterIndex, RowId x) throws SQLException {
        throw new SQLFeatureNotSupportedException("DBF has no ROWID type (use RECNO())");
    }

    // ==================== value helpers ====================

    /** Character, small integers, Calendar and java.time values become engine types. */
    private static Object normalize(Object x) {
        if (x instanceof Character) {
            return x.toString();
        }
        if (x instanceof Integer || x instanceof Short || x instanceof Byte) {
            return ((Number) x).longValue();
        }
        if (x instanceof Float) {
            return ((Float) x).doubleValue();
        }
        if (x instanceof Calendar) {
            return new Timestamp(((Calendar) x).getTimeInMillis());
        }
        if (x instanceof java.time.LocalDate) {
            return Date.valueOf((java.time.LocalDate) x);
        }
        if (x instanceof java.time.LocalDateTime) {
            return Timestamp.valueOf((java.time.LocalDateTime) x);
        }
        return x;
    }

    /** setObject(x, targetSqlType): converts between text, number, boolean and date. */
    private static Object convert(Object x, int target) throws SQLException {
        if (x == null) {
            return null;
        }
        try {
            switch (target) {
                case Types.CHAR: case Types.VARCHAR: case Types.LONGVARCHAR:
                case Types.NCHAR: case Types.NVARCHAR: case Types.LONGNVARCHAR: case Types.CLOB:
                    return x instanceof byte[] ? x : x.toString();
                case Types.TINYINT: case Types.SMALLINT: case Types.INTEGER: case Types.BIGINT:
                    if (x instanceof Number) return ((Number) x).longValue();
                    if (x instanceof Boolean) return ((Boolean) x) ? 1L : 0L;
                    return new BigDecimal(x.toString().trim()).longValueExact();
                case Types.FLOAT: case Types.REAL: case Types.DOUBLE:
                    if (x instanceof Number) return ((Number) x).doubleValue();
                    return Double.parseDouble(x.toString().trim());
                case Types.DECIMAL: case Types.NUMERIC:
                    if (x instanceof BigDecimal) return x;
                    return new BigDecimal(x.toString().trim());
                case Types.BIT: case Types.BOOLEAN:
                    if (x instanceof Boolean) return x;
                    if (x instanceof Number) return ((Number) x).doubleValue() != 0;
                    String s = x.toString().trim();
                    return s.equalsIgnoreCase("true") || s.equalsIgnoreCase("T")
                        || s.equalsIgnoreCase("Y") || s.equals("1");
                case Types.DATE:
                    if (x instanceof java.util.Date) return x;
                    return Date.valueOf(x.toString().trim());
                case Types.TIMESTAMP:
                    if (x instanceof java.util.Date) return x;
                    return Timestamp.valueOf(x.toString().trim());
                default:
                    return x;
            }
        } catch (RuntimeException e) {
            throw new SQLException("Cannot convert " + x.getClass().getSimpleName() + " '" + x
                + "' to JDBC type " + target, "22018", e);
        }
    }

    private static int toIntLength(long length) throws SQLException {
        if (length > Integer.MAX_VALUE) {
            throw new SQLException("Value too large: " + length + " bytes", "22001");
        }
        return (int) length;
    }

    /** Reads up to {@code length} bytes (the whole stream when {@code length < 0}). */
    private static byte[] readBytes(InputStream in, long length) throws SQLException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long remaining = length < 0 ? Long.MAX_VALUE : length;
        try {
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) break;
                out.write(buffer, 0, read);
                remaining -= read;
            }
        } catch (IOException e) {
            throw new SQLException("Failed to read stream parameter", e);
        }
        return out.toByteArray();
    }

    /** Reads up to {@code length} characters (the whole reader when {@code length < 0}). */
    private static String readChars(Reader in, long length) throws SQLException {
        StringBuilder sb = new StringBuilder();
        char[] buffer = new char[8192];
        long remaining = length < 0 ? Long.MAX_VALUE : length;
        try {
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) break;
                sb.append(buffer, 0, read);
                remaining -= read;
            }
        } catch (IOException e) {
            throw new SQLException("Failed to read character stream parameter", e);
        }
        return sb.toString();
    }

    // ==================== execution ====================

    private void requireAllSet() throws SQLException {
        for (int i = 0; i < parameterSet.length; i++) {
            if (!parameterSet[i]) {
                throw new SQLException("Parameter at index " + (i + 1) + " is not set", "07001");
            }
        }
    }

    @Override
    public ResultSet executeQuery() throws SQLException {
        checkClosed();
        clearWarnings();
        requireAllSet();
        Object[] previous = ParameterBinding.bind(parameterValues.clone());
        try {
            return super.executeQuery(markedSql);
        } finally {
            ParameterBinding.restore(previous);
        }
    }

    @Override
    public int executeUpdate() throws SQLException {
        checkClosed();
        requireAllSet();
        return executeUpdateWith(parameterValues.clone());
    }

    private int executeUpdateWith(Object[] values) throws SQLException {
        Object[] previous = ParameterBinding.bind(values);
        try {
            return super.executeUpdate(markedSql);
        } finally {
            ParameterBinding.restore(previous);
        }
    }

    @Override
    public long executeLargeUpdate() throws SQLException {
        return executeUpdate();
    }

    // JDBC: the methods that take SQL text belong to Statement and must fail here.

    private static SQLException sqlTextNotAllowed() {
        return new SQLException("A PreparedStatement runs its own SQL; use the method without a String", "HY010");
    }

    @Override
    public ResultSet executeQuery(String sql) throws SQLException {
        throw sqlTextNotAllowed();
    }

    @Override
    public int executeUpdate(String sql) throws SQLException {
        throw sqlTextNotAllowed();
    }

    @Override
    public boolean execute(String sql) throws SQLException {
        throw sqlTextNotAllowed();
    }

    @Override
    public void addBatch(String sql) throws SQLException {
        throw sqlTextNotAllowed();
    }

    @Override
    public boolean execute() throws SQLException {
        checkClosed();
        requireAllSet();
        Object[] previous = ParameterBinding.bind(parameterValues.clone());
        try {
            if (isSelect) {
                super.executeQuery(markedSql);
                return true;
            }
            super.executeUpdate(markedSql);
            return false;
        } finally {
            ParameterBinding.restore(previous);
        }
    }

    // ==================== batch ====================

    @Override
    public void addBatch() throws SQLException {
        checkClosed();
        requireAllSet();
        batchParameters.add(parameterValues.clone());
    }

    @Override
    public int[] executeBatch() throws SQLException {
        checkClosed();
        if (batchParameters.isEmpty()) {
            return new int[0];
        }
        try {
            // INSERT batches go through a single writer (one file open, one header
            // update, indexes maintained once) instead of executing row by row
            if (isInsert) {
                return executeInsertBatch();
            }
            if (isSelect) {
                throw new BatchUpdateException("A SELECT cannot run in a batch", "07005", new int[0]);
            }
            int[] results = new int[batchParameters.size()];
            for (int i = 0; i < batchParameters.size(); i++) {
                try {
                    results[i] = executeUpdateWith(batchParameters.get(i));
                } catch (SQLException e) {
                    // the counts tell the caller which commands were already applied
                    throw new BatchUpdateException("Batch command " + (i + 1) + " failed: " + e.getMessage(),
                        e.getSQLState(), e.getErrorCode(), Arrays.copyOf(results, i), e);
                }
            }
            return results;
        } finally {
            batchParameters.clear();
        }
    }

    /**
     * Fast path for batched INSERTs: the table, column list and VALUES template are parsed
     * once, then every parameter set is bound and all rows are written by one writer.
     */
    private int[] executeInsertBatch() throws SQLException {
        clearWarnings();
        lastGeneratedKeys.clear();
        try {
            return new InsertExecutor(this).executeBatch(markedSql, batchParameters);
        } catch (SQLException e) {
            // all rows are written together, so a failure means none was added
            throw new BatchUpdateException("Batch insert failed: " + e.getMessage(),
                e.getSQLState(), e.getErrorCode(), new int[0], e);
        } catch (RuntimeException e) {
            throw SQLExceptionFactory.internal(e);
        }
    }

    @Override
    public void clearBatch() throws SQLException {
        checkClosed();
        batchParameters.clear();
    }

    @Override
    public void clearParameters() throws SQLException {
        checkClosed();
        Arrays.fill(parameterValues, null);
        Arrays.fill(parameterSet, false);
        Arrays.fill(parameterTypes, Types.VARCHAR);
    }

    // ==================== metadata ====================

    /**
     * Column metadata of a SELECT, obtained by running it with every parameter NULL: a NULL
     * makes each comparison false, so no rows qualify (the table is still scanned once).
     * Returns {@code null} for statements that produce no result set.
     */
    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        checkClosed();
        if (!isSelect) {
            return null;
        }
        Object[] previous = ParameterBinding.bind(new Object[parameterValues.length]);
        try (DBFStatement probe = new DBFStatement((DBFConnection) getConnection())) {
            probe.setMaxRows(1);
            ResultSet rs = probe.executeQuery(markedSql);
            return rs.getMetaData();
        } finally {
            ParameterBinding.restore(previous);
        }
    }

    @Override
    public ParameterMetaData getParameterMetaData() throws SQLException {
        checkClosed();
        return new BoundParameterMetaData(parameterTypes.clone());
    }

    /**
     * Parameter metadata: the count is exact; a parameter's type is the JDBC type of the value
     * last bound to it (VARCHAR before any value is set), since DBF SQL has no declared
     * parameter types.
     */
    private static final class BoundParameterMetaData implements ParameterMetaData {
        private final int[] types;

        BoundParameterMetaData(int[] types) {
            this.types = types;
        }

        private int type(int param) throws SQLException {
            if (param < 1 || param > types.length) {
                throw new SQLException("Invalid parameter index " + param, "07009");
            }
            return types[param - 1];
        }

        @Override
        public int getParameterCount() {
            return types.length;
        }

        @Override
        public int isNullable(int param) throws SQLException {
            type(param);
            return ParameterMetaData.parameterNullableUnknown;
        }

        @Override
        public boolean isSigned(int param) throws SQLException {
            switch (type(param)) {
                case Types.TINYINT: case Types.SMALLINT: case Types.INTEGER: case Types.BIGINT:
                case Types.FLOAT: case Types.REAL: case Types.DOUBLE:
                case Types.DECIMAL: case Types.NUMERIC:
                    return true;
                default:
                    return false;
            }
        }

        @Override
        public int getPrecision(int param) throws SQLException {
            type(param);
            return 0;
        }

        @Override
        public int getScale(int param) throws SQLException {
            type(param);
            return 0;
        }

        @Override
        public int getParameterType(int param) throws SQLException {
            return type(param);
        }

        @Override
        public String getParameterTypeName(int param) throws SQLException {
            try {
                return JDBCType.valueOf(type(param)).getName();
            } catch (IllegalArgumentException e) {
                return "OTHER";
            }
        }

        @Override
        public String getParameterClassName(int param) throws SQLException {
            return TypeConverter.getClassNameForType(type(param));
        }

        @Override
        public int getParameterMode(int param) throws SQLException {
            type(param);
            return ParameterMetaData.parameterModeIn;
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            throw new SQLException("Cannot unwrap to " + iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return iface.isInstance(this);
        }
    }
}
