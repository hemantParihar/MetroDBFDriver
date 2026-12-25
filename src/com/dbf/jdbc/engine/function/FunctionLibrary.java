package com.dbf.jdbc.engine.function;

import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Registry of the scalar SQL / xBase functions usable in SELECT, WHERE, GROUP BY and ORDER BY.
 * Function names are case-insensitive. The implementations live in
 * {@link ConditionalFunctions}, {@link StringFunctions}, {@link NumericFunctions},
 * {@link DateTimeFunctions} and {@link ConversionFunctions}.
 */
public final class FunctionLibrary {

    private static final Map<String, SqlFunction> FUNCTIONS;

    static {
        Map<String, SqlFunction> r = new HashMap<>();
        ConditionalFunctions.register(r);
        StringFunctions.register(r);
        NumericFunctions.register(r);
        DateTimeFunctions.register(r);
        ConversionFunctions.register(r);
        FUNCTIONS = Collections.unmodifiableMap(r);
    }

    /**
     * Result type of the functions that do not return text. Functions that return one of their
     * arguments (IIF, NVL, COALESCE, ...) are handled in ExpressionTypes. CURRENT_TIME counts as
     * text: DBF has no type for a time alone.
     */
    private static final Map<String, Character> RESULT_TYPES = new HashMap<>();

    static {
        types('N', "ABS", "ROUND", "INT", "MOD", "CEIL", "CEILING", "FLOOR", "POWER", "POW", "SQRT", "EXP",
            "LN", "LOG", "LOG10", "SIGN", "TRUNC", "TRUNCATE", "PI", "RAND", "RANDOM", "VAL",
            "LEN", "LENGTH", "CHAR_LENGTH", "CHARACTER_LENGTH", "OCTET_LENGTH", "ASCII", "LOCATE",
            "POSITION", "INSTR", "YEAR", "MONTH", "DAY", "HOUR", "MINUTE", "SECOND", "DATEDIFF",
            "DAYOFWEEK", "DAYOFYEAR", "QUARTER", "WEEK");
        types('D', "CURRENT_DATE", "TO_DATE", "DATEADD", "LAST_DAY");
        types('T', "NOW", "CURRENT_TIMESTAMP");
        types('L', "ISBLANK");
    }

    private static void types(char type, String... names) {
        for (String name : names) {
            RESULT_TYPES.put(name, type);
        }
    }

    private FunctionLibrary() {
    }

    /** Whether {@code name} is a known scalar function. */
    public static boolean isFunction(String name) {
        return FUNCTIONS.containsKey(name.toUpperCase(Locale.ROOT));
    }

    /** Names of all known functions (upper case). */
    public static Set<String> names() {
        return FUNCTIONS.keySet();
    }

    /** DBF type code of the function's result: C, N, D, T or L. */
    public static char resultType(String name) {
        return RESULT_TYPES.getOrDefault(name.toUpperCase(Locale.ROOT), 'C');
    }

    /** DBF type code of {@code CAST(x AS sqlType)}: C, N, D or L. */
    public static char castType(String sqlType) {
        String type = sqlType.toUpperCase(Locale.ROOT).trim();
        if (isIntegerType(type) || type.startsWith("NUMERIC") || type.startsWith("DEC")
                || type.startsWith("FLOAT") || type.startsWith("DOUBLE") || type.startsWith("REAL")) {
            return 'N';
        }
        if (type.startsWith("BOOL") || type.equals("LOGICAL")) {
            return 'L';
        }
        return type.startsWith("DATE") ? 'D' : 'C';
    }

    static boolean isIntegerType(String type) {
        return type.startsWith("INT") || type.equals("BIGINT") || type.equals("SMALLINT")
            || type.equals("TINYINT");
    }

    /** Calls function {@code name} with already-evaluated arguments. */
    public static Object call(String name, List<Object> args) throws SQLException {
        SqlFunction f = FUNCTIONS.get(name.toUpperCase(Locale.ROOT));
        if (f == null) {
            throw new SQLException("Unknown function: " + name, "42000");
        }
        try {
            return f.call(name, args);
        } catch (FunctionArgs.NullArgumentException e) {
            return null;
        } catch (StringIndexOutOfBoundsException e) {
            throw e; // a driver bug, not a missing argument
        } catch (IndexOutOfBoundsException e) {
            throw new SQLException("Wrong arguments for function " + name + " ("
                + args.size() + " given)", "42000");
        }
    }
}
