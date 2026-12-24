package com.dbf.jdbc.engine.function;

import java.sql.SQLException;
import java.util.List;

/** Argument checks and value conversions shared by the SQL function implementations. */
final class FunctionArgs {

    private FunctionArgs() {
    }

    static void requireArgs(String name, List<Object> args, int n) throws SQLException {
        if (args.size() < n) {
            throw new SQLException(name + " requires " + n + " arguments, got " + args.size());
        }
    }

    static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    /** Thrown for a NULL argument where a value is needed; the function's result is then NULL. */
    static final class NullArgumentException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private NullArgumentException() {
            super("NULL argument", null, false, false); // no stack trace: used per row
        }
    }

    private static final NullArgumentException NULL_ARGUMENT = new NullArgumentException();

    /** Longest text SPACE, REPEAT, LPAD and RPAD may build. */
    private static final int MAX_LENGTH = 1 << 20;

    /** A requested text length: negative counts as 0, absurd sizes are an error, not a memory failure. */
    static int length(long n) throws SQLException {
        if (n > MAX_LENGTH) {
            throw new SQLException("Text length " + n + " is too large (max " + MAX_LENGTH + ")", "22001");
        }
        return (int) Math.max(0, n);
    }

    /** xBase-style truth: Boolean, non-zero number, or the text Y/T/TRUE/1. */
    static boolean toBoolean(Object o) {
        if (o == null) return false;
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).doubleValue() != 0;
        String s = o.toString().trim();
        return s.equalsIgnoreCase("Y") || s.equalsIgnoreCase("T")
            || s.equalsIgnoreCase("TRUE") || s.equals("1");
    }

    static long toLong(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        return (long) toDouble(o);
    }

    /** Like {@link #toLong} but limited to the int range, so 99999999999 cannot wrap around. */
    static int toInt(Object o) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, toLong(o)));
    }

    /** Numeric value of a number or numeric text; non-numeric text counts as 0. */
    static double toDouble(Object o) {
        if (o == null) throw NULL_ARGUMENT;
        if (o instanceof Number) return ((Number) o).doubleValue();
        try {
            return Double.parseDouble(o.toString().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** A date value as LocalDate: java.sql/java.util dates, ISO yyyy-MM-dd or DBF yyyyMMdd text. */
    static java.time.LocalDate toDate(Object o) throws SQLException {
        if (o == null) throw NULL_ARGUMENT;
        if (o instanceof java.sql.Date) {
            return ((java.sql.Date) o).toLocalDate();
        }
        if (o instanceof java.util.Date) {
            return new java.sql.Date(((java.util.Date) o).getTime()).toLocalDate();
        }
        String s = o.toString().trim();
        try {
            if (s.matches("\\d{8}")) {
                return java.time.LocalDate.of(Integer.parseInt(s.substring(0, 4)),
                    Integer.parseInt(s.substring(4, 6)), Integer.parseInt(s.substring(6, 8)));
            }
            return java.time.LocalDate.parse(s);
        } catch (RuntimeException e) {
            throw new SQLException("Not a date: '" + s + "'");
        }
    }

    /** A value as Timestamp; date-only values are taken at midnight. */
    static java.sql.Timestamp toTimestamp(Object o) throws SQLException {
        if (o == null) throw NULL_ARGUMENT;
        if (o instanceof java.sql.Timestamp) return (java.sql.Timestamp) o;
        if (o instanceof java.util.Date) return new java.sql.Timestamp(((java.util.Date) o).getTime());
        String s = o.toString().trim();
        try {
            return java.sql.Timestamp.valueOf(s);
        } catch (RuntimeException e) {
            return java.sql.Timestamp.valueOf(toDate(o).atStartOfDay());
        }
    }

    static double round(double value, int decimals) {
        double factor = Math.pow(10, decimals);
        return Math.round(value * factor) / factor;
    }

    /** Equality for NULLIF/DECODE: numeric when both numeric, else trimmed string. */
    static boolean valuesEqual(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (isNumeric(a) && isNumeric(b)) return toDouble(a) == toDouble(b);
        return a.toString().trim().equals(b.toString().trim());
    }

    /** Ordering for GREATEST/LEAST: numeric when both numeric, else case-insensitive string. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static int compareValues(Object a, Object b) {
        if (isNumeric(a) && isNumeric(b)) {
            return Double.compare(toDouble(a), toDouble(b));
        }
        if (a instanceof Comparable && b != null && a.getClass() == b.getClass()) {
            return ((Comparable) a).compareTo(b);
        }
        return a.toString().trim().compareToIgnoreCase(b.toString().trim());
    }

    static boolean isNumeric(Object o) {
        if (o instanceof Number) return true;
        if (o == null) return false;
        try {
            Double.parseDouble(o.toString().trim());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Pads {@code s} to {@code len} with {@code pad} on the left or right; truncates if longer. */
    static String pad(String s, int len, String pad, boolean left) {
        if (len <= 0) return "";
        if (s.length() >= len) return s.substring(0, len);
        if (pad == null || pad.isEmpty()) pad = " ";
        StringBuilder fill = new StringBuilder();
        while (fill.length() < len - s.length()) fill.append(pad);
        fill.setLength(len - s.length());
        return left ? fill + s : s + fill;
    }

    /** Without leading spaces (spaces only, not Tab or Enter). */
    static String stripLeading(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        return s.substring(i);
    }

    /** Without trailing spaces (spaces only, not Tab or Enter). */
    static String stripTrailing(String s) {
        int i = s.length();
        while (i > 0 && s.charAt(i - 1) == ' ') i--;
        return s.substring(0, i);
    }
}
