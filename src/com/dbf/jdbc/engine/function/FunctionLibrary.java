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
