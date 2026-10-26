package com.dbf.jdbc.sql;

import com.dbf.jdbc.sql.parser.ParameterBinding;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlText.*;

/**
 * Parses literal values written in INSERT / UPDATE statement text: quoted strings ('' escape),
 * #date# literals in the common Access formats, numbers, NULL, and PreparedStatement markers.
 */
public final class SqlLiterals {

    private SqlLiterals() {
    }

    public static Object parseValue(String value) {
        value = value.trim();
        // PreparedStatement parameter: the bound Java value itself, never re-parsed text
        if (ParameterBinding.isMarker(value)) {
            return ParameterBinding.forStorage(
                ParameterBinding.valueOfMarker(value));
        }
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            // SQL/Jet escape: '' inside the literal is one quote character
            return value.substring(1, value.length() - 1).replace("''", "'");
        }
        // MS Access / xBase date literal: #2025-10-10#, #10/10/2025#, etc. The
        // SELECT path handles these in the lexer; INSERT/UPDATE values go through
        // here, so strip the # delimiters and normalize to yyyy-MM-dd (the form
        // the DBF date-field encoder accepts).
        if (value.length() >= 2 && value.charAt(0) == '#'
                && value.charAt(value.length() - 1) == '#') {
            return parseDateLiteral(value.substring(1, value.length() - 1).trim());
        }
        if (value.equalsIgnoreCase("NULL")) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e1) {
            try {
                return Double.parseDouble(value);
            } catch (NumberFormatException e2) {
                return value;
            }
        }
    }

    /**
     * Normalizes the inside of a {@code #...#} date literal to {@code yyyy-MM-dd}.
     * Accepts ISO ({@code yyyy-MM-dd}), compact ({@code yyyyMMdd}) and the common
     * Access slash forms; an optional trailing time is dropped. Anything else is
     * passed through unchanged so the field validator reports it.
     */
    public static String parseDateLiteral(String s) {
        if (s.isEmpty()) {
            return null;
        }
        int sp = s.indexOf(' ');
        if (sp > 0) {
            s = s.substring(0, sp); // drop any time component
        }
        if (s.matches("\\d{4}-\\d{2}-\\d{2}") || s.matches("\\d{8}")) {
            return s;
        }
        String[] patterns = { "yyyy/MM/dd", "M/d/yyyy", "MM/dd/yyyy", "M-d-yyyy", "dd-MM-yyyy" };
        for (String p : patterns) {
            try {
                return java.time.LocalDate.parse(s,
                    java.time.format.DateTimeFormatter.ofPattern(p)).toString();
            } catch (RuntimeException ignore) {
                // try the next pattern
            }
        }
        return s;
    }
}
