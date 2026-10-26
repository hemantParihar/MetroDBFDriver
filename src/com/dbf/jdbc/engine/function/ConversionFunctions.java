package com.dbf.jdbc.engine.function;

import java.util.Locale;
import java.util.Map;

import static com.dbf.jdbc.engine.function.FunctionArgs.requireArgs;
import static com.dbf.jdbc.engine.function.FunctionArgs.round;
import static com.dbf.jdbc.engine.function.FunctionArgs.str;
import static com.dbf.jdbc.engine.function.FunctionArgs.toBoolean;
import static com.dbf.jdbc.engine.function.FunctionArgs.toDate;
import static com.dbf.jdbc.engine.function.FunctionArgs.toDouble;
import static com.dbf.jdbc.engine.function.FunctionArgs.toLong;

/** Type conversion functions: STR, VAL, TO_DATE, CAST. */
final class ConversionFunctions {

    private ConversionFunctions() {
    }

    static void register(Map<String, SqlFunction> r) {
        // STR(n) -> whole-number text; STR(n, len, dec) -> rounded to dec decimals.
        // Note: MS Jet's Str() puts a leading space before non-negative numbers (" 1");
        // this STR does not.
        r.put("STR", (name, args) -> {
            if (args.get(0) == null) return null;
            double d = toDouble(args.get(0));
            if (args.size() >= 3) {
                return String.valueOf(round(d, (int) toLong(args.get(2))));
            }
            return String.valueOf((long) d);
        });
        // VAL(text) -> number; non-numeric text gives 0.0
        r.put("VAL", (name, args) -> {
            if (args.get(0) == null) return null;
            try {
                return Double.parseDouble(str(args.get(0)).trim());
            } catch (NumberFormatException e) {
                return 0.0;
            }
        });
        r.put("TO_DATE", (name, args) -> args.get(0) == null ? null
            : java.sql.Date.valueOf(toDate(args.get(0))));
        // CAST(value, 'TYPE') -- the parser desugars CAST(value AS TYPE) to this form
        r.put("CAST", (name, args) -> {
            requireArgs(name, args, 2);
            Object v = args.get(0);
            if (v == null) return null;
            String type = str(args.get(1)).toUpperCase(Locale.ROOT).trim();
            if (type.startsWith("INT") || type.equals("BIGINT") || type.equals("SMALLINT")
                    || type.equals("TINYINT")) {
                return (long) toDouble(v);
            }
            if (type.startsWith("NUMERIC") || type.startsWith("DECIMAL")
                    || type.startsWith("FLOAT") || type.startsWith("DOUBLE")
                    || type.startsWith("REAL") || type.startsWith("DEC")) {
                return toDouble(v);
            }
            if (type.startsWith("BOOL") || type.equals("LOGICAL")) {
                return toBoolean(v);
            }
            if (type.startsWith("DATE")) {
                return java.sql.Date.valueOf(toDate(v));
            }
            return str(v); // CHAR/VARCHAR/TEXT/... and anything else
        });
    }
}
