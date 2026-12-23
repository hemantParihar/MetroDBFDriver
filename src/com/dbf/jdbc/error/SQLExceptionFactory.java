package com.dbf.jdbc.error;

import java.io.IOException;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTimeoutException;

import com.dbf.jdbc.sql.parser.Lexer;
import com.dbf.jdbc.sql.parser.ParameterBinding;
import com.dbf.jdbc.lock.LockTimeoutException;
import com.dbf.jdbc.storage.DbfValidationException;

/**
 * Factory for creating consistent SQL exceptions
 * Centralizes error code and message management
 */
public class SQLExceptionFactory {
    public static final String SQL_STATE_NO_DATA = "02000";
    public static final String SQL_STATE_DATA_EXCEPTION = "22000";
    public static final String SQL_STATE_TRANSACTION_ROLLBACK = "40000";
    public static final String SQL_STATE_INVALID_COLUMN_NAME = "42S22";
    public static final String SQL_STATE_SYSTEM_ERROR = "58000";
    public static final String SQL_STATE_IO_ERROR = "58030";
    public static final String SQL_STATE_FEATURE_NOT_SUPPORTED = "0A000";
    
    // ==================== Generic SQL State ====================
    
    public static final String SQL_STATE_GENERAL = "HY000";  // ← ADDED THIS
    
    // ==================== Vendor Error Codes ====================
    
    public static final int ERROR_GENERAL = 17000;
    public static final int ERROR_NO_DATA = 17003;
    public static final int ERROR_INVALID_COLUMN = 17006;
    public static final int ERROR_DATA_CONVERSION = 17009;
    public static final int ERROR_IO = 17011;
    public static final int ERROR_LOCK_TIMEOUT = 17012;
    public static final int ERROR_NOT_SUPPORTED = 17090;
    
    // ==================== ResultSet Exceptions ====================
    
    public static SQLException resultSetClosed() {
        return new SQLException(
            "ResultSet is closed",
            "24000",
            ERROR_GENERAL
        );
    }
    
    public static SQLException noCurrentRow() {
        return new SQLException(
            "No current row in ResultSet. Did you call next()?",
            SQL_STATE_NO_DATA,
            ERROR_NO_DATA
        );
    }
    
    public static SQLException invalidColumn(String columnName) {
        return new SQLException(
            "Invalid column name: '" + columnName + "'",
            SQL_STATE_INVALID_COLUMN_NAME,
            ERROR_INVALID_COLUMN
        );
    }
    
    public static SQLException invalidColumnIndex(int columnIndex) {
        return new SQLException(
            "Invalid column index: " + columnIndex,
            SQL_STATE_INVALID_COLUMN_NAME,
            ERROR_INVALID_COLUMN
        );
    }
    
    // ==================== Data Exceptions ====================
    
    public static SQLException dataConversionError(String columnName, String fromType, String toType) {
        return new SQLDataException(
            "Cannot convert column '" + columnName + "' from " + fromType + " to " + toType,
            SQL_STATE_DATA_EXCEPTION,
            ERROR_DATA_CONVERSION
        );
    }
    
    public static SQLException ioError(String message, IOException cause) {
        SQLException special = interruption(cause);
        if (special != null) {
            return special;
        }
        return new SQLException(
            "I/O error: " + message,
            SQL_STATE_IO_ERROR,
            ERROR_IO,
            cause
        );
    }
    
    // ==================== Lock & Concurrency Exceptions ====================
    
    public static SQLException lockTimeout(int recordNumber) {
        return new SQLException(
            "Could not acquire lock for record " + recordNumber + " within timeout period",
            SQL_STATE_TRANSACTION_ROLLBACK,
            ERROR_LOCK_TIMEOUT
        );
    }
    
    // ==================== Feature Not Supported ====================
    
    public static SQLException featureNotSupported(String feature) {
        return new SQLFeatureNotSupportedException(
            "Feature not supported: " + feature,
            SQL_STATE_FEATURE_NOT_SUPPORTED,
            ERROR_NOT_SUPPORTED
        );
    }
    
    // ==================== Generic Exceptions ====================
    
    public static SQLException create(String message) {
        return new SQLException(message, SQL_STATE_GENERAL, ERROR_GENERAL);
    }
    
    public static SQLException create(String message, String sqlState) {
        return new SQLException(message, sqlState, ERROR_GENERAL);
    }
    
    public static SQLException create(String message, Throwable cause) {
        return new SQLException(message, SQL_STATE_GENERAL, ERROR_GENERAL, cause);
    }
    
    public static SQLException create(String message, String sqlState, Throwable cause) {
        return new SQLException(message, sqlState, ERROR_GENERAL, cause);
    }
    
    public static SQLException create(String message, String sqlState, int vendorCode) {
        return new SQLException(message, sqlState, vendorCode);
    }

    /**
     * Maps low-level write failures to SQL exceptions; field validation
     * failures become SQLDataExceptions with their proper SQLState.
     */
    public static SQLException writeError(String operation, IOException e) {
        SQLException special = interruption(e);
        if (special != null) {
            return special;
        }
        if (e instanceof DbfValidationException) {
            String state = ((DbfValidationException) e).getSqlState();
            // Class 22 is a data exception; other classes (42xxx syntax,
            // 54xxx program limit) are not, so don't force SQLDataException
            if (state != null && state.startsWith("22")) {
                return new java.sql.SQLDataException(e.getMessage(), state,
                    ERROR_DATA_CONVERSION, e);
            }
            return new SQLException(e.getMessage(), state,
                ERROR_GENERAL, e);
        }
        if (e instanceof java.io.FileNotFoundException) {
            return new SQLException(operation + " failed: " + e.getMessage(), "42S02", e);
        }
        return new SQLException(operation + " failed: " + e.getMessage(), SQL_STATE_IO_ERROR, ERROR_IO, e);
    }

    /** Syntax errors, lock timeout, query timeout and cancel have their own exception type and SQLState; else null. */
    private static SQLException interruption(IOException e) {
        if (e instanceof Lexer.SqlSyntaxException) {
            return new SQLException("SQL parse error: " + e.getMessage(), "42000", ERROR_GENERAL, e);
        }
        if (e instanceof LockTimeoutException) {
            return new SQLTimeoutException(e.getMessage(), "HYT00", ERROR_LOCK_TIMEOUT, e);
        }
        if (e instanceof StatementInterruptedException) {
            return ((StatementInterruptedException) e).isTimeout()
                ? new SQLTimeoutException(e.getMessage(), "HYT00", ERROR_GENERAL, e)
                : new SQLException(e.getMessage(), "HY008", ERROR_GENERAL, e);
        }
        return null;
    }

    /** An unexpected failure inside the driver, reported as JDBC requires. */
    public static SQLException internal(Throwable e) {
        if (e instanceof SQLException) {
            return (SQLException) e;
        }
        if (e instanceof StackOverflowError) {
            return new SQLException("Statement is too complex (nested too deeply)", "54001", ERROR_GENERAL, e);
        }
        if (e instanceof ParameterBinding.UnboundParameterException) {
            return new SQLException(e.getMessage(), "07001", ERROR_GENERAL);
        }
        if (e.getCause() instanceof SQLException) {
            return (SQLException) e.getCause();
        }
        return new SQLException(e.getMessage() == null ? e.toString() : e.getMessage(),
            SQL_STATE_GENERAL, ERROR_GENERAL, e);
    }
}
