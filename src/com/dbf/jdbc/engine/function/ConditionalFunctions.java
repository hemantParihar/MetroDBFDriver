package com.dbf.jdbc.engine.function;

import java.util.Map;

import static com.dbf.jdbc.engine.function.FunctionArgs.compareValues;
import static com.dbf.jdbc.engine.function.FunctionArgs.requireArgs;
import static com.dbf.jdbc.engine.function.FunctionArgs.toBoolean;
import static com.dbf.jdbc.engine.function.FunctionArgs.valuesEqual;

/** NULL handling and conditional functions: ISNULL, ISBLANK, NVL, NVL2, COALESCE, NULLIF, IIF, DECODE, GREATEST, LEAST. */
final class ConditionalFunctions {

    private ConditionalFunctions() {
    }

    static void register(Map<String, SqlFunction> r) {
        // 1 arg: VFP/Jet boolean null test; 2 args: SQL Server coalesce
        r.put("ISNULL", (name, args) -> {
            if (args.size() == 1) {
                return args.get(0) == null;
            }
            requireArgs(name, args, 2);
            return args.get(0) != null ? args.get(0) : args.get(1);
        });
        r.put("ISBLANK", (name, args) -> {
            requireArgs(name, args, 1);
            Object v = args.get(0);
            return v == null || v.toString().trim().isEmpty();
        });
        r.put("NVL", (name, args) -> {
            requireArgs(name, args, 2);
            return args.get(0) != null ? args.get(0) : args.get(1);
        });
        r.put("NVL2", (name, args) -> { // NVL2(x, ifNotNull, ifNull)
            requireArgs(name, args, 3);
            return args.get(0) != null ? args.get(1) : args.get(2);
        });
        r.put("COALESCE", (name, args) -> {
            for (Object a : args) {
                if (a != null) return a;
            }
            return null;
        });
        r.put("NULLIF", (name, args) -> {
            requireArgs(name, args, 2);
            return valuesEqual(args.get(0), args.get(1)) ? null : args.get(0);
        });
        r.put("IIF", (name, args) -> {
            requireArgs(name, args, 3);
            return toBoolean(args.get(0)) ? args.get(1) : args.get(2);
        });
        r.put("DECODE", (name, args) -> { // DECODE(expr, s1, r1, [s2, r2, ...], [default])
            requireArgs(name, args, 3);
            Object expr = args.get(0);
            int i = 1;
            for (; i + 1 < args.size(); i += 2) {
                if (valuesEqual(expr, args.get(i))) return args.get(i + 1);
            }
            return i < args.size() ? args.get(i) : null; // trailing default, else null
        });
        r.put("GREATEST", (name, args) -> extreme(args, true));
        r.put("LEAST", (name, args) -> extreme(args, false));
    }

    /** Largest (or smallest) non-null argument; null when all are null. */
    private static Object extreme(java.util.List<Object> args, boolean greatest) {
        Object best = null;
        for (Object a : args) {
            if (a == null) continue;
            if (best == null || (greatest ? compareValues(a, best) > 0 : compareValues(a, best) < 0)) {
                best = a;
            }
        }
        return best;
    }
}
