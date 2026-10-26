package com.dbf.jdbc.engine.function;

import java.util.Map;

import static com.dbf.jdbc.engine.function.FunctionArgs.requireArgs;
import static com.dbf.jdbc.engine.function.FunctionArgs.round;
import static com.dbf.jdbc.engine.function.FunctionArgs.toDouble;
import static com.dbf.jdbc.engine.function.FunctionArgs.toLong;

/**
 * Numeric functions: ABS, ROUND, INT, MOD, CEIL/CEILING, FLOOR, POWER/POW, SQRT, EXP, LN, LOG,
 * LOG10, SIGN, TRUNC/TRUNCATE, PI, RAND/RANDOM. Whole-number results are {@code Long}.
 */
final class NumericFunctions {

    private NumericFunctions() {
    }

    static void register(Map<String, SqlFunction> r) {
        r.put("ABS", (name, args) -> args.get(0) == null ? null : Math.abs(toDouble(args.get(0))));
        r.put("ROUND", (name, args) -> {
            requireArgs(name, args, 2);
            return args.get(0) == null ? null : round(toDouble(args.get(0)), (int) toLong(args.get(1)));
        });
        r.put("INT", (name, args) -> args.get(0) == null ? null : (long) toDouble(args.get(0)));
        r.put("MOD", (name, args) -> {
            requireArgs(name, args, 2);
            return toDouble(args.get(0)) % toDouble(args.get(1));
        });
        SqlFunction ceil = (name, args) -> args.get(0) == null ? null : (long) Math.ceil(toDouble(args.get(0)));
        r.put("CEIL", ceil);
        r.put("CEILING", ceil);
        r.put("FLOOR", (name, args) -> args.get(0) == null ? null : (long) Math.floor(toDouble(args.get(0))));
        SqlFunction power = (name, args) -> {
            requireArgs(name, args, 2);
            return Math.pow(toDouble(args.get(0)), toDouble(args.get(1)));
        };
        r.put("POWER", power);
        r.put("POW", power);
        r.put("SQRT", (name, args) -> args.get(0) == null ? null : Math.sqrt(toDouble(args.get(0))));
        r.put("EXP", (name, args) -> args.get(0) == null ? null : Math.exp(toDouble(args.get(0))));
        r.put("LN", (name, args) -> args.get(0) == null ? null : Math.log(toDouble(args.get(0))));
        r.put("LOG", (name, args) -> { // LOG(x) = natural log; LOG(base, x)
            if (args.get(0) == null) return null;
            if (args.size() >= 2) {
                return Math.log(toDouble(args.get(1))) / Math.log(toDouble(args.get(0)));
            }
            return Math.log(toDouble(args.get(0)));
        });
        r.put("LOG10", (name, args) -> args.get(0) == null ? null : Math.log10(toDouble(args.get(0))));
        r.put("SIGN", (name, args) -> args.get(0) == null ? null : (long) Math.signum(toDouble(args.get(0))));
        SqlFunction trunc = (name, args) -> {
            if (args.get(0) == null) return null;
            int dec = args.size() >= 2 ? (int) toLong(args.get(1)) : 0;
            double factor = Math.pow(10, dec);
            double v = toDouble(args.get(0));
            return (v < 0 ? Math.ceil(v * factor) : Math.floor(v * factor)) / factor;
        };
        r.put("TRUNC", trunc);
        r.put("TRUNCATE", trunc);
        r.put("PI", (name, args) -> Math.PI);
        SqlFunction rand = (name, args) -> Math.random();
        r.put("RAND", rand);
        r.put("RANDOM", rand);
    }
}
