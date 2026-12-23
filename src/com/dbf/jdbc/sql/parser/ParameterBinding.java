package com.dbf.jdbc.sql.parser;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;

/**
 * Carries the values of a {@link java.sql.PreparedStatement} to the SQL lexer and the
 * INSERT/UPDATE value parser while that statement executes.
 *
 * <p>{@code DBFPreparedStatement} rewrites the k-th {@code ?} of the SQL text as the marker
 * {@code ?k} (1-based) and runs the statement inside {@link #bind(Object[])} /
 * {@link #restore(Object[])}. The {@link Lexer} turns each marker directly into a typed token
 * built from the bound Java value, and DML value parsing returns the bound object itself. The
 * value is therefore never written into SQL text and never re-parsed, so quotes, backslashes,
 * exponents, dates and booleans arrive exactly as the application passed them.
 *
 * <p>The binding is per thread: a statement executes synchronously in the caller's thread, and
 * every parse of its SQL (including subqueries and the separate WHERE/SET clauses of DML)
 * happens before {@code execute*} returns.
 */
public final class ParameterBinding {

    private static final ThreadLocal<Object[]> CURRENT = new ThreadLocal<>();

    private ParameterBinding() {
    }

    /**
     * Makes {@code values} (index 0 = parameter 1) visible to parsing in this thread.
     *
     * @return the previous binding, to be passed to {@link #restore(Object[])}
     */
    public static Object[] bind(Object[] values) {
        Object[] previous = CURRENT.get();
        CURRENT.set(values);
        return previous;
    }

    /** Ends the current binding and reinstates {@code previous} (may be {@code null}). */
    public static void restore(Object[] previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    /** The parameter marker that replaces the k-th {@code ?} (1-based). */
    public static String marker(int index) {
        return "?" + index;
    }

    /** A parameter marker in SQL that was not prepared with that many parameters. */
    public static final class UnboundParameterException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        UnboundParameterException(String message) {
            super(message);
        }
    }

    /** Whether {@code text} is exactly a marker such as {@code ?3}. */
    public static boolean isMarker(String text) {
        if (text.length() < 2 || text.charAt(0) != '?') {
            return false;
        }
        for (int i = 1; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The value bound to parameter {@code index} (1-based) in this thread.
     *
     * @throws IllegalStateException if no PreparedStatement is executing in this thread or the
     *         index is out of range; reached only when SQL text contains a {@code ?n} marker
     *         that did not come from a PreparedStatement
     */
    public static Object value(int index) {
        Object[] values = CURRENT.get();
        if (values == null) {
            throw new UnboundParameterException(
                "Parameter ?" + index + " used outside a PreparedStatement");
        }
        if (index < 1 || index > values.length) {
            throw new UnboundParameterException("Parameter index out of range: ?" + index
                + " (statement has " + values.length + " parameters)");
        }
        return values[index - 1];
    }

    /** {@link #value(int)} for a marker text such as {@code ?3}. */
    public static Object valueOfMarker(String marker) {
        return value(Integer.parseInt(marker.substring(1)));
    }

    /**
     * The value converted to what the DBF write path stores: dates become
     * {@link java.sql.Date} (DBF date fields hold no time), binary becomes a byte-preserving
     * string, everything else is returned unchanged.
     */
    public static Object forStorage(Object value) {
        if (value instanceof java.util.Date && !(value instanceof java.sql.Date)) {
            if (value instanceof java.sql.Time) {
                return value.toString();
            }
            return java.sql.Date.valueOf(dateText((java.util.Date) value));
        }
        if (value instanceof byte[]) {
            return new String((byte[]) value, StandardCharsets.ISO_8859_1);
        }
        return value;
    }

    /** yyyy-MM-dd of a date/timestamp in the default time zone (the form #date# literals use). */
    static String dateText(java.util.Date date) {
        if (date instanceof java.sql.Date) {
            return date.toString();
        }
        return new SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(date);
    }

    /**
     * Plain decimal text of a number, never in exponent form: {@code 1.2345678E7} would not lex
     * as one number. A whole double keeps its ".0" so it stays a decimal value.
     */
    static String numberText(Number n) {
        if (n instanceof Double || n instanceof Float) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("Cannot bind " + d + " to a DBF value");
            }
            String text = BigDecimal.valueOf(d).toPlainString();
            // 1.2345678E7 prints as "12345678": keep it a decimal literal
            return text.indexOf('.') >= 0 ? text : text + ".0";
        }
        if (n instanceof BigDecimal) {
            return ((BigDecimal) n).toPlainString();
        }
        return n.toString();
    }
}
