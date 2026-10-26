package com.dbf.jdbc;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import com.dbf.jdbc.ddl.DdlExecutor;
import com.dbf.jdbc.dml.DeleteExecutor;
import com.dbf.jdbc.dml.InsertExecutor;
import com.dbf.jdbc.dml.UpdateExecutor;
import com.dbf.jdbc.engine.QueryPlanner;
import com.dbf.jdbc.engine.operator.MaterializedRowStream;
import com.dbf.jdbc.sql.ast.SelectNode;
import com.dbf.jdbc.sql.parser.Parser;
import com.dbf.jdbc.storage.DbfReader;

/**
 * JDBC {@link Statement} over a folder of DBF tables.
 *
 * <p>This class holds the JDBC state (result set, limits, warnings, batch, generated keys) and
 * dispatches each SQL statement: SELECT to the {@link QueryPlanner}; INSERT, UPDATE (incl.
 * Access-style UPDATE ... JOIN) and DELETE to the executors in {@code com.dbf.jdbc.dml}; CREATE,
 * ALTER and DROP TABLE to {@link DdlExecutor}. Statements run synchronously in the calling
 * thread; a statement is not meant to be shared between threads.
 */
public class DBFStatement implements Statement, StatementContext {

    protected final DBFConnection connection;
    protected DBFResultSet currentResultSet;
    /** Update count of the last statement run through {@link #execute(String)}; -1 if none. */
    private int currentUpdateCount = -1;
    protected final List<String> batchCommands = new ArrayList<>();
    protected boolean closed = false;
    protected int fetchSize = 100;
    protected int maxRows = 0;
    protected int queryTimeout = 0;
    protected SQLWarning warnings = null;
    /** RECNOs of rows inserted by the most recent INSERT (or batch). */
    protected final List<Integer> lastGeneratedKeys = new ArrayList<>();

    public DBFStatement(DBFConnection connection) {
        this.connection = connection;
        connection.registerStatement(this);
    }

    // ==================== StatementContext ====================

    @Override
    public DBFConnection dbfConnection() {
        return connection;
    }

    /** The table character set; an unknown or empty name falls back to UTF-8. */
    @Override
    public Charset charset() {
        String charsetName = connection.getCharset();
        if (charsetName == null || charsetName.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(charsetName);
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }

    @Override
    public int maxRows() {
        return maxRows;
    }

    @Override
    public List<Integer> generatedKeys() {
        return lastGeneratedKeys;
    }

    /** Appends a warning to this statement's warning chain. */
    @Override
    public void addWarning(SQLWarning w) {
        if (warnings == null) {
            warnings = w;
        } else {
            warnings.setNextWarning(w);
        }
    }

    // ==================== execution ====================

    @Override
    public ResultSet executeQuery(String sql) throws SQLException {
        checkClosed();
        closeCurrentResultSet();
        currentUpdateCount = -1;
        try {
            SelectNode selectNode = new Parser(new StringReader(sql)).parseSelect();

            // Open the base table. A derived-table FROM (subquery) has no base table
            // of its own -- its readers are opened inside the pipeline.
            String tableName = selectNode.getFrom().getTableName();
            DbfReader reader = null;
            if (tableName != null) {
                reader = new DbfReader(connection.getPath() + "/" + tableName + ".dbf", charset());
            }
            try {
                currentResultSet = new QueryPlanner(this).buildResultSet(reader, selectNode);
            } catch (IOException | SQLException | RuntimeException e) {
                if (reader != null) {
                    try {
                        reader.close();
                    } catch (IOException suppressed) {
                        // the original failure is more useful than the close error
                    }
                }
                throw e;
            }

            currentResultSet.setFetchSize(fetchSize);
            // SQL row limit (TOP n / LIMIT n), honouring a tighter setMaxRows() cap
            int limit = selectNode.getLimit();
            if (maxRows > 0) {
                limit = limit < 0 ? maxRows : Math.min(limit, maxRows);
            }
            if (limit >= 0) {
                currentResultSet.setLimit(limit);
            }
            return currentResultSet;
        } catch (IOException e) {
            throw new SQLException("Error executing query: " + e.getMessage(), e);
        } catch (Parser.ParseException e) {
            throw new SQLException("SQL parse error: " + e.getMessage(), "42000", e);
        }
    }

    @Override
    public int executeUpdate(String sql) throws SQLException {
        checkClosed();
        lastGeneratedKeys.clear();
        switch (leadingKeyword(sql)) {
            case "INSERT":
                return new InsertExecutor(this).executeInsert(sql);
            case "UPDATE":
                return new UpdateExecutor(this).executeUpdateStatement(sql);
            case "DELETE":
                return new DeleteExecutor(this).executeDelete(sql);
            case "CREATE":
                return new DdlExecutor(this).executeCreateTable(sql);
            case "DROP":
                return new DdlExecutor(this).executeDropTable(sql);
            case "ALTER":
                return new DdlExecutor(this).executeAlterTable(sql);
            default:
                throw new SQLException("Unsupported SQL statement: " + sql, "42000");
        }
    }

    /** First word of the statement, upper case ("" if none). */
    private static String leadingKeyword(String sql) {
        String t = sql.trim();
        int end = 0;
        while (end < t.length() && Character.isLetter(t.charAt(end))) {
            end++;
        }
        return t.substring(0, end).toUpperCase(Locale.ROOT);
    }

    /**
     * Runs any statement. Returns {@code true} for a SELECT (result via
     * {@link #getResultSet()}), {@code false} otherwise (count via {@link #getUpdateCount()}).
     */
    @Override
    public boolean execute(String sql) throws SQLException {
        checkClosed();
        if ("SELECT".equals(leadingKeyword(sql))) {
            executeQuery(sql);
            return true;
        }
        closeCurrentResultSet();
        currentUpdateCount = executeUpdate(sql);
        return false;
    }

    @Override
    public ResultSet getResultSet() throws SQLException {
        checkClosed();
        return currentResultSet;
    }

    @Override
    public int getUpdateCount() throws SQLException {
        checkClosed();
        return currentUpdateCount;
    }

    @Override
    public boolean getMoreResults() throws SQLException {
        closeCurrentResultSet();
        currentUpdateCount = -1;
        return false;
    }

    @Override
    public boolean getMoreResults(int current) throws SQLException {
        return getMoreResults();
    }

    // ==================== batch ====================

    @Override
    public void addBatch(String sql) throws SQLException {
        checkClosed();
        batchCommands.add(sql);
    }

    @Override
    public void clearBatch() throws SQLException {
        checkClosed();
        batchCommands.clear();
    }

    /**
     * Runs every queued command. A failing command does not stop the batch; when any failed,
     * a {@link BatchUpdateException} is thrown at the end carrying all update counts
     * ({@link Statement#EXECUTE_FAILED} for the failed ones) and the first failure as cause.
     */
    @Override
    public int[] executeBatch() throws SQLException {
        checkClosed();
        int[] results = new int[batchCommands.size()];
        SQLException firstFailure = null;
        try {
            for (int i = 0; i < batchCommands.size(); i++) {
                try {
                    results[i] = executeUpdate(batchCommands.get(i));
                } catch (SQLException e) {
                    results[i] = EXECUTE_FAILED;
                    if (firstFailure == null) {
                        firstFailure = e;
                    }
                }
            }
        } finally {
            batchCommands.clear();
        }
        if (firstFailure != null) {
            throw new BatchUpdateException("Batch command failed: " + firstFailure.getMessage(),
                firstFailure.getSQLState(), firstFailure.getErrorCode(),
                Arrays.copyOf(results, results.length), firstFailure);
        }
        return results;
    }

    // ==================== generated keys ====================

    /**
     * dBASE has no declared primary keys; the physical record number (RECNO) is the row
     * identity, so inserted rows report their RECNO as the generated key.
     */
    @Override
    public ResultSet getGeneratedKeys() throws SQLException {
        checkClosed();
        List<Object[]> rows = new ArrayList<>(lastGeneratedKeys.size());
        for (Integer key : lastGeneratedKeys) {
            rows.add(new Object[] { key });
        }
        return new DBFResultSet(new MaterializedRowStream(rows, new String[] { "RECNO" }), null);
    }

    @Override
    public int executeUpdate(String sql, int autoGeneratedKeys) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public int executeUpdate(String sql, int[] columnIndexes) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public int executeUpdate(String sql, String[] columnNames) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public boolean execute(String sql, int autoGeneratedKeys) throws SQLException {
        return execute(sql);
    }

    @Override
    public boolean execute(String sql, int[] columnIndexes) throws SQLException {
        return execute(sql);
    }

    @Override
    public boolean execute(String sql, String[] columnNames) throws SQLException {
        return execute(sql);
    }

    // ==================== statement properties ====================

    @Override
    public void setFetchSize(int rows) throws SQLException {
        if (rows < 0) throw new SQLException("Fetch size cannot be negative");
        this.fetchSize = rows;
        if (currentResultSet != null) {
            currentResultSet.setFetchSize(rows);
        }
    }

    @Override
    public int getFetchSize() throws SQLException {
        return fetchSize;
    }

    @Override
    public int getResultSetConcurrency() throws SQLException {
        return ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public int getResultSetType() throws SQLException {
        return ResultSet.TYPE_FORWARD_ONLY;
    }

    @Override
    public int getResultSetHoldability() throws SQLException {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return connection;
    }

    @Override
    public void setMaxRows(int max) throws SQLException {
        if (max < 0) throw new SQLException("Max rows cannot be negative");
        this.maxRows = max;
    }

    @Override
    public int getMaxRows() throws SQLException {
        return maxRows;
    }

    /** Accepted and reported back; statements are not interrupted by a timer. */
    @Override
    public void setQueryTimeout(int seconds) throws SQLException {
        if (seconds < 0) throw new SQLException("Query timeout cannot be negative");
        this.queryTimeout = seconds;
    }

    @Override
    public int getQueryTimeout() throws SQLException {
        return queryTimeout;
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        return warnings;
    }

    @Override
    public void clearWarnings() throws SQLException {
        warnings = null;
    }

    /** Named cursors are not supported; the call is ignored. */
    @Override
    public void setCursorName(String name) throws SQLException {
        // positioned UPDATE/DELETE is not supported
    }

    /** JDBC escape syntax is not processed; the setting is ignored. */
    @Override
    public void setEscapeProcessing(boolean enable) throws SQLException {
        // no escape processing
    }

    @Override
    public int getMaxFieldSize() throws SQLException {
        return 0;
    }

    @Override
    public void setMaxFieldSize(int max) throws SQLException {
        // no field size limit is applied
    }

    @Override
    public void setFetchDirection(int direction) throws SQLException {
        // result sets are forward-only
    }

    @Override
    public int getFetchDirection() throws SQLException {
        return ResultSet.FETCH_FORWARD;
    }

    @Override
    public void setPoolable(boolean poolable) throws SQLException {
        // statements are not pooled
    }

    @Override
    public boolean isPoolable() throws SQLException {
        return false;
    }

    @Override
    public void closeOnCompletion() throws SQLException {
        // not supported: the statement stays open after its result set closes
    }

    @Override
    public boolean isCloseOnCompletion() throws SQLException {
        return false;
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Cannot unwrap to " + iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this);
    }

    // ==================== lifecycle ====================

    @Override
    public void close() throws SQLException {
        if (!closed) {
            closed = true;
            connection.unregisterStatement(this);
            closeCurrentResultSet();
        }
    }

    @Override
    public boolean isClosed() throws SQLException {
        return closed;
    }

    /** Queries run synchronously in the calling thread, so there is nothing to cancel. */
    @Override
    public void cancel() throws SQLException {
        checkClosed();
    }

    protected void checkClosed() throws SQLException {
        if (closed) {
            throw new SQLException("Statement is closed");
        }
    }

    protected void closeCurrentResultSet() throws SQLException {
        if (currentResultSet != null) {
            currentResultSet.close();
            currentResultSet = null;
        }
    }
}
