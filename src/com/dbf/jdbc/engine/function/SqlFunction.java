package com.dbf.jdbc.engine.function;

import java.sql.SQLException;
import java.util.List;

/**
 * A scalar SQL function. Arguments arrive already evaluated (SQL NULL is {@code null}); the
 * result is a {@code String}, {@code Long}/{@code Double}, {@code Boolean}, a
 * {@code java.util.Date} subclass or {@code null}.
 */
@FunctionalInterface
public interface SqlFunction {

    /**
     * @param name the function name as written in the SQL (used in error messages)
     * @param args the evaluated arguments
     */
    Object call(String name, List<Object> args) throws SQLException;
}
