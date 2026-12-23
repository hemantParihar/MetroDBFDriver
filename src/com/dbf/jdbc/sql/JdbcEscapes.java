package com.dbf.jdbc.sql;

import java.sql.SQLException;

/**
 * Translates JDBC escape syntax to the driver's SQL: <code>{d '2025-01-31'}</code>,
 * <code>{ts '2025-01-31 10:00:00'}</code> (DBF dates hold no time), <code>{t '10:00:00'}</code>,
 * <code>{fn UCASE(x)}</code> and <code>{oj a LEFT JOIN b ON ...}</code>. Text inside string
 * literals and quoted names is left alone.
 */
public final class JdbcEscapes {

    private JdbcEscapes() {
    }

    public static String translate(String sql) throws SQLException {
        if (sql.indexOf('{') < 0) {
            return sql;
        }
        StringBuilder out = new StringBuilder(sql.length());
        int end = copy(sql, 0, out, false);
        if (end < sql.length()) {
            throw new SQLException("Unexpected '}' in: " + sql, "42000");
        }
        return out.toString();
    }

    /** Copies from {@code i} to the end, or to the closing brace; returns where it stopped. */
    private static int copy(String sql, int i, StringBuilder out, boolean nested) throws SQLException {
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`' || c == '[') {
                int close = sql.indexOf(c == '[' ? ']' : c, i + 1);
                int stop = close < 0 ? n : close + 1;
                out.append(sql, i, stop);
                i = stop;
            } else if (c == '{') {
                i = escape(sql, i, out);
            } else if (c == '}') {
                return i;
            } else {
                out.append(c);
                i++;
            }
        }
        if (nested) {
            throw new SQLException("Missing '}' in: " + sql, "42000");
        }
        return n;
    }

    private static int escape(String sql, int open, StringBuilder out) throws SQLException {
        int i = SqlText.skipWhitespace(sql, open + 1);
        int start = i;
        while (i < sql.length() && Character.isLetter(sql.charAt(i))) {
            i++;
        }
        String keyword = sql.substring(start, i).toLowerCase(java.util.Locale.ROOT);
        StringBuilder body = new StringBuilder();
        int close = copy(sql, i, body, true);
        String text = body.toString().trim();
        switch (keyword) {
            case "fn":
            case "oj":
                out.append(text);
                break;
            case "d":
            case "ts":
                if (text.matches("\\?\\d*")) { // bound parameter
                    out.append(text);
                    break;
                }
                if (!text.matches("d".equals(keyword) ? "'\\d{4}-\\d{1,2}-\\d{1,2}'"
                        : "'\\d{4}-\\d{1,2}-\\d{1,2}( [\\d:.]+)?'")) {
                    throw new SQLException("Invalid date escape {" + keyword + " " + text + "}", "22007");
                }
                out.append('#').append(text.substring(1, text.length() - 1).split(" ")[0]).append('#');
                break;
            case "t":
                out.append(text);
                break;
            default:
                throw new SQLException("Unsupported JDBC escape {" + keyword + " ...}", "0A000");
        }
        return close + 1;
    }
}
