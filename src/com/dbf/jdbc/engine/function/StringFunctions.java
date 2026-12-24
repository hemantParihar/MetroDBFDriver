package com.dbf.jdbc.engine.function;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

import static com.dbf.jdbc.engine.function.FunctionArgs.length;
import static com.dbf.jdbc.engine.function.FunctionArgs.pad;
import static com.dbf.jdbc.engine.function.FunctionArgs.requireArgs;
import static com.dbf.jdbc.engine.function.FunctionArgs.str;
import static com.dbf.jdbc.engine.function.FunctionArgs.stripLeading;
import static com.dbf.jdbc.engine.function.FunctionArgs.stripTrailing;
import static com.dbf.jdbc.engine.function.FunctionArgs.toInt;
import static com.dbf.jdbc.engine.function.FunctionArgs.toLong;

/**
 * String functions. Positions are 1-based like xBase and Jet: UPPER/UCASE, LOWER/LCASE,
 * TRIM/ALLTRIM, LTRIM, RTRIM, LEN/LENGTH, CHAR_LENGTH, OCTET_LENGTH, LEFT, RIGHT,
 * SUBSTR/SUBSTRING/MID, CONCAT, REPLACE, LPAD, RPAD, REPEAT, SPACE, REVERSE, ASCII, CHR/CHAR,
 * INITCAP, LOCATE, POSITION, INSTR.
 */
final class StringFunctions {

    private StringFunctions() {
    }

    static void register(Map<String, SqlFunction> r) {
        SqlFunction upper = (name, args) -> args.get(0) == null ? null : str(args.get(0)).toUpperCase(java.util.Locale.ROOT);
        r.put("UPPER", upper);
        r.put("UCASE", upper);
        SqlFunction lower = (name, args) -> args.get(0) == null ? null : str(args.get(0)).toLowerCase(java.util.Locale.ROOT);
        r.put("LOWER", lower);
        r.put("LCASE", lower);
        // As in Jet, only spaces are removed; a Tab or Enter is data and stays
        SqlFunction trim = (name, args) -> args.get(0) == null ? null
            : stripLeading(stripTrailing(str(args.get(0))));
        r.put("TRIM", trim);
        r.put("ALLTRIM", trim);
        r.put("LTRIM", (name, args) -> args.get(0) == null ? null : stripLeading(str(args.get(0))));
        r.put("RTRIM", (name, args) -> args.get(0) == null ? null : stripTrailing(str(args.get(0))));

        SqlFunction len = (name, args) -> args.get(0) == null ? 0L : (long) str(args.get(0)).length();
        r.put("LEN", len);
        r.put("LENGTH", len);
        SqlFunction charLength = (name, args) -> args.get(0) == null ? null : (long) str(args.get(0)).length();
        r.put("CHAR_LENGTH", charLength);
        r.put("CHARACTER_LENGTH", charLength);
        r.put("OCTET_LENGTH", (name, args) -> args.get(0) == null ? null
            : (long) str(args.get(0)).getBytes(StandardCharsets.UTF_8).length);

        r.put("LEFT", (name, args) -> {
            requireArgs(name, args, 2);
            if (args.get(0) == null) return null;
            String s = str(args.get(0));
            int n = toInt(args.get(1));
            return s.substring(0, Math.max(0, Math.min(n, s.length())));
        });
        r.put("RIGHT", (name, args) -> {
            requireArgs(name, args, 2);
            if (args.get(0) == null) return null;
            String s = str(args.get(0));
            int n = toInt(args.get(1));
            n = Math.max(0, Math.min(n, s.length()));
            return s.substring(s.length() - n);
        });
        SqlFunction substr = (name, args) -> {
            if (args.get(0) == null) return null;
            String s = str(args.get(0));
            int start = toInt(args.get(1)); // 1-based
            int from = Math.max(0, start - 1);
            if (from >= s.length()) return "";
            int length = args.size() >= 3 ? toInt(args.get(2)) : s.length() - from;
            int to = Math.max(from, Math.min(s.length(), from + length));
            return s.substring(from, to);
        };
        r.put("SUBSTR", substr);
        r.put("SUBSTRING", substr);
        r.put("MID", substr);

        r.put("CONCAT", (name, args) -> {
            StringBuilder sb = new StringBuilder();
            for (Object a : args) {
                if (a != null) sb.append(str(a));
            }
            return sb.toString();
        });
        r.put("REPLACE", (name, args) -> { // REPLACE(s, search, replacement)
            requireArgs(name, args, 3);
            if (args.get(0) == null) return null;
            return str(args.get(0)).replace(str(args.get(1)), str(args.get(2)));
        });
        r.put("LPAD", (name, args) -> padFunction(name, args, true));
        r.put("RPAD", (name, args) -> padFunction(name, args, false));
        r.put("REPEAT", (name, args) -> {
            requireArgs(name, args, 2);
            if (args.get(0) == null) return null;
            int n = length(toLong(args.get(1)));
            length((long) n * str(args.get(0)).length());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n; i++) sb.append(str(args.get(0)));
            return sb.toString();
        });
        r.put("SPACE", (name, args) -> {
            char[] sp = new char[length(toLong(args.get(0)))];
            Arrays.fill(sp, ' ');
            return new String(sp);
        });
        r.put("REVERSE", (name, args) -> args.get(0) == null ? null
            : new StringBuilder(str(args.get(0))).reverse().toString());
        r.put("ASCII", (name, args) -> {
            if (args.get(0) == null) return null;
            String s = str(args.get(0));
            return s.isEmpty() ? 0L : (long) s.charAt(0);
        });
        SqlFunction chr = (name, args) -> args.get(0) == null ? null
            : String.valueOf((char) toInt(args.get(0)));
        r.put("CHR", chr);
        r.put("CHAR", chr);
        r.put("INITCAP", (name, args) -> {
            if (args.get(0) == null) return null;
            StringBuilder sb = new StringBuilder();
            boolean start = true;
            for (char ch : str(args.get(0)).toCharArray()) {
                if (Character.isLetterOrDigit(ch)) {
                    sb.append(start ? Character.toUpperCase(ch) : Character.toLowerCase(ch));
                    start = false;
                } else {
                    sb.append(ch);
                    start = true;
                }
            }
            return sb.toString();
        });
        // LOCATE(sub, str [, start]) and POSITION(sub, str): 1-based, 0 if not found
        SqlFunction locate = (name, args) -> {
            requireArgs(name, args, 2);
            String needle = str(args.get(0));
            String hay = str(args.get(1));
            int start = args.size() >= 3 ? Math.max(0, toInt(args.get(2)) - 1) : 0;
            return (long) (hay.indexOf(needle, start) + 1);
        };
        r.put("LOCATE", locate);
        r.put("POSITION", locate);
        r.put("INSTR", (name, args) -> { // INSTR(str, sub): Oracle argument order
            requireArgs(name, args, 2);
            return (long) (str(args.get(0)).indexOf(str(args.get(1))) + 1);
        });
    }

    private static Object padFunction(String name, java.util.List<Object> args, boolean left)
            throws java.sql.SQLException {
        requireArgs(name, args, 2);
        if (args.get(0) == null) return null;
        String s = str(args.get(0));
        int len = length(toLong(args.get(1)));
        String padding = args.size() >= 3 ? str(args.get(2)) : " ";
        return pad(s, len, padding, left);
    }
}
