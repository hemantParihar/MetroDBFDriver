package com.dbf.jdbc.engine.function;

import java.time.LocalDate;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.util.Locale;
import java.util.Map;

import static com.dbf.jdbc.engine.function.FunctionArgs.requireArgs;
import static com.dbf.jdbc.engine.function.FunctionArgs.toDate;
import static com.dbf.jdbc.engine.function.FunctionArgs.toLong;
import static com.dbf.jdbc.engine.function.FunctionArgs.toTimestamp;

/**
 * Date and time functions: YEAR, MONTH, DAY, HOUR, MINUTE, SECOND, CURRENT_DATE, CURRENT_TIME,
 * CURRENT_TIMESTAMP/NOW, DATEDIFF, DATEADD, DAYOFWEEK, DAYOFYEAR, QUARTER, WEEK, LAST_DAY,
 * MONTHNAME, DAYNAME. Date parts are {@code Long}; dates are {@code java.sql.Date}.
 */
final class DateTimeFunctions {

    private DateTimeFunctions() {
    }

    static void register(Map<String, SqlFunction> r) {
        r.put("YEAR", (name, args) -> args.get(0) == null ? null : (long) toDate(args.get(0)).getYear());
        r.put("MONTH", (name, args) -> args.get(0) == null ? null : (long) toDate(args.get(0)).getMonthValue());
        r.put("DAY", (name, args) -> args.get(0) == null ? null : (long) toDate(args.get(0)).getDayOfMonth());
        r.put("HOUR", (name, args) -> args.get(0) == null ? null
            : (long) toTimestamp(args.get(0)).toLocalDateTime().getHour());
        r.put("MINUTE", (name, args) -> args.get(0) == null ? null
            : (long) toTimestamp(args.get(0)).toLocalDateTime().getMinute());
        r.put("SECOND", (name, args) -> args.get(0) == null ? null
            : (long) toTimestamp(args.get(0)).toLocalDateTime().getSecond());

        r.put("CURRENT_DATE", (name, args) -> new java.sql.Date(System.currentTimeMillis()));
        r.put("CURRENT_TIME", (name, args) -> new java.sql.Time(System.currentTimeMillis()));
        SqlFunction now = (name, args) -> new java.sql.Timestamp(System.currentTimeMillis());
        r.put("CURRENT_TIMESTAMP", now);
        r.put("NOW", now);

        r.put("DATEDIFF", (name, args) -> { // DATEDIFF(d1, d2) -> whole days d1 - d2
            requireArgs(name, args, 2);
            if (args.get(0) == null || args.get(1) == null) return null;
            return ChronoUnit.DAYS.between(toDate(args.get(1)), toDate(args.get(0)));
        });
        r.put("DATEADD", (name, args) -> { // DATEADD(date, days) -> date + days
            requireArgs(name, args, 2);
            if (args.get(0) == null) return null;
            return java.sql.Date.valueOf(toDate(args.get(0)).plusDays(toLong(args.get(1))));
        });
        // 1 = Sunday .. 7 = Saturday (SQL/ODBC convention)
        r.put("DAYOFWEEK", (name, args) -> args.get(0) == null ? null
            : (long) (toDate(args.get(0)).getDayOfWeek().getValue() % 7 + 1));
        r.put("DAYOFYEAR", (name, args) -> args.get(0) == null ? null : (long) toDate(args.get(0)).getDayOfYear());
        r.put("QUARTER", (name, args) -> args.get(0) == null ? null
            : (long) ((toDate(args.get(0)).getMonthValue() - 1) / 3 + 1));
        r.put("WEEK", (name, args) -> args.get(0) == null ? null
            : (long) toDate(args.get(0)).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
        r.put("LAST_DAY", (name, args) -> {
            if (args.get(0) == null) return null;
            LocalDate d = toDate(args.get(0));
            return java.sql.Date.valueOf(d.withDayOfMonth(d.lengthOfMonth()));
        });
        r.put("MONTHNAME", (name, args) -> args.get(0) == null ? null
            : toDate(args.get(0)).getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH));
        r.put("DAYNAME", (name, args) -> args.get(0) == null ? null
            : toDate(args.get(0)).getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH));
    }
}
