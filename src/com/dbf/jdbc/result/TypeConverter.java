package com.dbf.jdbc.result;

import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.Ref;
import java.sql.RowId;
import java.sql.SQLDataException;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.Calendar;

/**
 * Converts DBF field values to Java/ JDBC types
 */
public class TypeConverter {
    
    public static String toString(Object value) {
        return value != null ? value.toString() : null;
    }
    
    public static boolean toBoolean(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).doubleValue() != 0;
        String s = value.toString().trim();
        return s.equalsIgnoreCase("Y") || s.equalsIgnoreCase("T") || s.equalsIgnoreCase("TRUE")
            || s.equals("1");
    }

    /**
     * Exact decimal value; NULL for NULL and blank text, 1/0 for a logical value.
     *
     * @throws SQLDataException SQLState 22018 if the value is not a number
     */
    public static BigDecimal toBigDecimal(Object value) throws SQLDataException {
        if (value == null) return null;
        if (value instanceof BigDecimal) return (BigDecimal) value;
        if (value instanceof Boolean) return (Boolean) value ? BigDecimal.ONE : BigDecimal.ZERO;
        String s = value.toString().trim();
        if (s.isEmpty()) return null;
        try {
            BigDecimal n = new BigDecimal(s);
            // a double prints as 5.0 or 1.0E10: no fraction means no decimals
            return value instanceof Double && n.stripTrailingZeros().scale() <= 0
                ? n.setScale(0) : n;
        } catch (NumberFormatException e) {
            throw new SQLDataException("Not a number: '" + s + "'", "22018", e);
        }
    }

    /**
     * NULL for NULL and blank text.
     *
     * @throws SQLDataException SQLState 22007 if text is not a yyyy-mm-dd date or timestamp
     */
    public static Timestamp toTimestamp(Object value) throws SQLDataException {
        if (value == null) return null;
        if (value instanceof Timestamp) return (Timestamp) value;
        if (value instanceof java.util.Date) return new Timestamp(((java.util.Date) value).getTime());
        String s = value.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return s.length() <= 10 ? new Timestamp(Date.valueOf(s).getTime()) : Timestamp.valueOf(s);
        } catch (IllegalArgumentException e) {
            throw new SQLDataException("Not a date: '" + s + "'", "22007", e);
        }
    }

    public static Date toDate(Object value) throws SQLDataException {
        if (value instanceof Date) return (Date) value;
        Timestamp t = toTimestamp(value);
        return t == null ? null : new Date(t.getTime());
    }

    /** The instant at which {@code calendar}'s time zone shows the date and time {@code value} shows locally. */
    public static long fromLocal(java.util.Date value, Calendar calendar) {
        return shift(value, Calendar.getInstance(), (Calendar) calendar.clone());
    }

    /** The local instant showing the date and time {@code value} has in {@code calendar}'s time zone. */
    public static long toLocal(java.util.Date value, Calendar calendar) {
        return shift(value, (Calendar) calendar.clone(), Calendar.getInstance());
    }

    private static long shift(java.util.Date value, Calendar from, Calendar to) {
        from.setTimeInMillis(value.getTime());
        to.clear();
        for (int field : new int[] { Calendar.ERA, Calendar.YEAR, Calendar.MONTH, Calendar.DAY_OF_MONTH,
                Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND, Calendar.MILLISECOND }) {
            to.set(field, from.get(field));
        }
        return to.getTimeInMillis();
    }

    public static int guessSqlType(Object value) {
        if (value == null) return Types.NULL;
        if (value instanceof String) return Types.VARCHAR;
        if (value instanceof Integer) return Types.INTEGER;
        if (value instanceof Long) return Types.BIGINT;
        if (value instanceof Double) return Types.DOUBLE;
        if (value instanceof Float) return Types.FLOAT;
        if (value instanceof Boolean) return Types.BOOLEAN;
        if (value instanceof Date) return Types.DATE;
        if (value instanceof Timestamp) return Types.TIMESTAMP;
        if (value instanceof Time) return Types.TIME;
        if (value instanceof BigDecimal) return Types.DECIMAL;
        if (value instanceof byte[]) return Types.VARBINARY;
        if (value instanceof Blob) return Types.BLOB;
        if (value instanceof Clob) return Types.CLOB;
        if (value instanceof Array) return Types.ARRAY;
        if (value instanceof Ref) return Types.REF;
        if (value instanceof RowId) return Types.ROWID;
        if (value instanceof NClob) return Types.NCLOB;
        if (value instanceof SQLXML) return Types.SQLXML;
        if (value instanceof URL) return Types.DATALINK;
        return Types.JAVA_OBJECT;
    }

    public static String getClassNameForType(int sqlType) {
        switch (sqlType) {
            case Types.INTEGER: return "java.lang.Integer";
            case Types.BIGINT: return "java.lang.Long";
            case Types.SMALLINT: return "java.lang.Short";
            case Types.TINYINT: return "java.lang.Byte";
            case Types.FLOAT:
            case Types.DOUBLE: return "java.lang.Double";
            case Types.DECIMAL:
            case Types.NUMERIC: return "java.math.BigDecimal";
            case Types.VARCHAR:
            case Types.CHAR:
            case Types.LONGVARCHAR: return "java.lang.String";
            case Types.DATE: return "java.sql.Date";
            case Types.TIME: return "java.sql.Time";
            case Types.TIMESTAMP: return "java.sql.Timestamp";
            case Types.BOOLEAN: return "java.lang.Boolean";
            case Types.BLOB: return "java.sql.Blob";
            case Types.CLOB: return "java.sql.Clob";
            case Types.ARRAY: return "java.sql.Array";
            case Types.REF: return "java.sql.Ref";
            case Types.ROWID: return "java.sql.RowId";
            case Types.NCLOB: return "java.sql.NClob";
            case Types.SQLXML: return "java.sql.SQLXML";
            case Types.DATALINK: return "java.net.URL";
            default: return "java.lang.Object";
        }
    }
}