package com.dbf.jdbc.sql;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static com.dbf.jdbc.engine.QueryAnalysis.*;
import static com.dbf.jdbc.sql.SqlLiterals.*;

/**
 * Lexical helpers for the hand-parsed parts of DML/DDL statements: splitting on top-level
 * commas, finding keywords outside quotes and parentheses, and unquoting identifiers
 * written as `name`, [name] or "name".
 */
public final class SqlText {

    private SqlText() {
    }

    /** Splits on commas that are outside quotes and parentheses. */
    public static List<String> splitTopLevel(String s) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        char quote = 0; // the quote character we are inside of, or 0
        for (char c : s.toCharArray()) {
            boolean inQuote = quote != 0;
            if (inQuote ? c == quote : c == '\'' || c == '"') {
                quote = inQuote ? 0 : c;
                current.append(c);
            } else if (!inQuote && c == '(') {
                depth++;
                current.append(c);
            } else if (!inQuote && c == ')') {
                depth--;
                current.append(c);
            } else if (!inQuote && depth == 0 && c == ',') {
                parts.add(current.toString());
                current = new StringBuilder();
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            parts.add(current.toString());
        }
        return parts;
    }

    public static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    /** Index of the {@code )} matching the {@code (} at {@code open}, or -1; skips quoted text. */
    public static int matchingParen(String sql, int open) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Strips identifier quotes from a table/column name in hand-parsed DML:
     * backtick ({@code `name`}), bracket ({@code [name]}) or double-quote
     * ({@code "name"}). Leaves unquoted names unchanged.
     */
    public static String unquoteIdentifier(String name) {
        if (name == null) {
            return null;
        }
        String n = name.trim();
        if (n.length() >= 2) {
            char a = n.charAt(0);
            char b = n.charAt(n.length() - 1);
            if ((a == '`' && b == '`') || (a == '"' && b == '"') || (a == '[' && b == ']')) {
                return n.substring(1, n.length() - 1).trim();
            }
        }
        return n;
    }

    public static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    public static int skipWhitespace(String sql, int i) {
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    /** The text without surrounding blanks and trailing semicolons. */
    public static String stripSemicolon(String s) {
        String t = s.trim();
        while (t.endsWith(";")) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t;
    }

    /** Consumes the given keyword (case-insensitive) at {@code i}, returning the index after it. */
    public static int expectKeyword(String sql, int i, String keyword) throws SQLException {
        int end = i;
        while (end < sql.length() && isWordChar(sql.charAt(end))) {
            end++;
        }
        if (!sql.substring(i, end).equalsIgnoreCase(keyword)) {
            throw new SQLException("Expected '" + keyword + "' at position " + (i + 1) + " in: " + sql, "42000");
        }
        return end;
    }

    /**
     * Returns the index of the top-level WHERE keyword at or after {@code from},
     * or -1 if there is none. Skips over single/double quoted string literals
     * and parenthesised groups, and only matches WHERE as a whole word.
     */
    public static int findTopLevelWhere(String sql, int from) {
        return findTopLevelKeyword(sql, from, "WHERE");
    }

    /**
     * Returns the index of the given keyword (whole word, case-insensitive) at
     * or after {@code from} that appears at the top level -- outside string
     * literals and parenthesised groups -- or -1 if none.
     */
    public static int findTopLevelKeyword(String sql, int from, String keyword) {
        int n = sql.length();
        int klen = keyword.length();
        int depth = 0;
        int i = from;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipQuoted(sql, i);
                continue;
            }
            if (c == '(') {
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                if (depth > 0) depth--;
                i++;
                continue;
            }
            if (depth == 0 && isWordChar(c)) {
                int wordStart = i;
                while (i < n && isWordChar(sql.charAt(i))) {
                    i++;
                }
                if ((i - wordStart) == klen
                        && sql.regionMatches(true, wordStart, keyword, 0, klen)) {
                    return wordStart;
                }
                continue;
            }
            i++;
        }
        return -1;
    }

    /** Skips a quoted literal starting at the opening quote; returns index past the close. */
    public static int skipQuoted(String sql, int i) {
        char quote = sql.charAt(i);
        int n = sql.length();
        i++; // opening quote
        while (i < n) {
            char c = sql.charAt(i);
            i++;
            if (c == quote) {
                break;
            }
        }
        return i;
    }

    /** Splits a "table [AS] alias" spec, ignoring join-type keywords; returns {table, alias|null}. */
    public static String[] parseTableAndAlias(String spec) {
        String table = null;
        String alias = null;
        for (String t : spec.trim().split("\\s+")) {
            if (t.isEmpty()) continue;
            String u = t.toUpperCase(java.util.Locale.ROOT);
            if (u.equals("AS") || u.equals("INNER") || u.equals("LEFT") || u.equals("RIGHT")
                || u.equals("OUTER") || u.equals("FULL") || u.equals("CROSS") || u.equals("JOIN")) {
                continue;
            }
            if (table == null) table = t;
            else if (alias == null) alias = t;
        }
        return new String[] { unquoteIdentifier(table),
            alias == null ? null : unquoteIdentifier(alias) };
    }
}
