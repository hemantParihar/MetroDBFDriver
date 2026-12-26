package com.dbf.jdbc;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import com.dbf.jdbc.ddl.DdlExecutor;
import com.dbf.jdbc.ddl.IndexDdlExecutor;
import com.dbf.jdbc.dml.DeleteExecutor;
import com.dbf.jdbc.dml.InsertExecutor;
import com.dbf.jdbc.dml.UpdateExecutor;
import com.dbf.jdbc.engine.QueryPlanner;
import com.dbf.jdbc.engine.operator.MaterializedRowStream;
import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.sql.JdbcEscapes;
import com.dbf.jdbc.sql.ast.SelectNode;
import com.dbf.jdbc.sql.parser.Parser;
import com.dbf.jdbc.storage.DbfReader;
import com.dbf.jdbc.storage.ScanGuard;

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
    private boolean escapeProcessing = true;
    private boolean closeOnCompletion = false;
    private final ScanGuard guard = new ScanGuard();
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

    @Override
    public ScanGuard scanGuard() {
        return guard;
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
        begin(sql);
        try {
            SelectNode selectNode = new Parser(new StringReader(translate(sql)), connection.isMatchJet()).parseSelect();

            connection.writeHeldRows(sql);

            // Open the base table. A derived-table FROM (subquery) has no base table
            // of its own -- its readers are opened inside the pipeline.
            String tableName = selectNode.getFrom().getTableName();
            DbfReader reader = null;
            if (tableName != null) {
                reader = new DbfReader(connection.getPath() + "/" + tableName + ".dbf", charset());
                reader.setMatchJet(connection.isMatchJet());
                reader.setGuard(guard);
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

            currentResultSet.setOwner(this, guard, selectNode.isDistinct());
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
            throw SQLExceptionFactory.writeError("Query", e);
        } catch (Parser.ParseException e) {
            throw new SQLException("SQL parse error: " + e.getMessage(), "42000", e);
        } catch (RuntimeException | StackOverflowError e) {
            throw SQLExceptionFactory.internal(e);
        }
    }

    /** Common start of every execution: closes the previous results and resets cancel/timeout. */
    private void begin(String sql) throws SQLException {
        checkClosed();
        if (sql == null) {
            throw new SQLException("SQL must not be null", "HY009");
        }
        boolean keepOpen = closeOnCompletion; // re-executing is not completion
        closeOnCompletion = false;
        try {
            closeCurrentResultSet();
        } finally {
            closeOnCompletion = keepOpen;
        }
        clearWarnings();
        currentUpdateCount = -1;
        guard.start(queryTimeout);
    }

    private String translate(String sql) throws SQLException {
        return escapeProcessing ? JdbcEscapes.translate(sql) : sql;
    }

    /** Called by the result set when it closes. */
    void resultSetClosed(DBFResultSet closedResult) throws SQLException {
        if (closeOnCompletion && closedResult == currentResultSet) {
            close();
        }
    }

    @Override
    public int executeUpdate(String sql) throws SQLException {
        begin(sql);
        lastGeneratedKeys.clear();
        try {
            int count = dispatchUpdate(translate(sql));
            currentUpdateCount = count;
            return count;
        } catch (RuntimeException | StackOverflowError e) {
            throw SQLExceptionFactory.internal(e);
        }
    }

    private int dispatchUpdate(String sql) throws SQLException {
        String keyword = leadingKeyword(sql);
        if (!keyword.equals("INSERT")) { // INSERT ... VALUES reads no table
            connection.writeHeldRows(sql);
        }
        switch (keyword) {
            case "INSERT":
                return new InsertExecutor(this).executeInsert(sql);
            case "UPDATE":
                return new UpdateExecutor(this).executeUpdateStatement(sql);
            case "DELETE":
                return new DeleteExecutor(this).executeDelete(sql);
            case "CREATE":
                return isIndexDdl(sql) ? new IndexDdlExecutor(this).executeCreateIndex(sql)
                    : new DdlExecutor(this).executeCreateTable(sql);
            case "DROP":
                return isIndexDdl(sql) ? new IndexDdlExecutor(this).executeDropIndex(sql)
                    : new DdlExecutor(this).executeDropTable(sql);
            case "REINDEX":
                return new IndexDdlExecutor(this).executeReindex(sql);
            case "ALTER":
                return new DdlExecutor(this).executeAlterTable(sql);
            case "SELECT":
                throw new SQLException("executeUpdate cannot run a SELECT; use executeQuery", "07005");
            default:
                throw new SQLException("Unsupported SQL statement: " + sql, "42000");
        }
    }

    /** True for CREATE [UNIQUE] INDEX and DROP INDEX. */
    private static boolean isIndexDdl(String sql) {
        String[] words = sql.trim().split("\\s+", 4);
        return words.length > 1 && (words[1].equalsIgnoreCase("INDEX")
            || words[1].equalsIgnoreCase("UNIQUE"));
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
        if (sql != null && "SELECT".equals(leadingKeyword(sql))) {
            executeQuery(sql);
            return true;
        }
        executeUpdate(sql);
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
        checkClosed();
        closeCurrentResultSet();
        currentUpdateCount = -1;
        return false;
    }

    @Override
    public boolean getMoreResults(int current) throws SQLException {
        checkClosed();
        if (current == KEEP_CURRENT_RESULT) {
            throw new SQLFeatureNotSupportedException("Only one open result per statement is supported");
        }
        if (current != CLOSE_CURRENT_RESULT && current != CLOSE_ALL_RESULTS) {
            throw new SQLException("Invalid argument: " + current, "HY024");
        }
        return getMoreResults();
    }

    // ==================== batch ====================

    @Override
    public void addBatch(String sql) throws SQLException {
        checkClosed();
        if (sql == null) {
            throw new SQLException("SQL must not be null", "HY009");
        }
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
        if (rows < 0) throw new SQLException("Fetch size cannot be negative", "HY024");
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
        if (max < 0) throw new SQLException("Max rows cannot be negative", "HY024");
        this.maxRows = max;
    }

    @Override
    public int getMaxRows() throws SQLException {
        return maxRows;
    }

    /**
     * Seconds a statement may spend scanning tables (0 = no limit). For a streamed query the
     * limit applies to executeQuery() and then to each next(), not to the time the
     * application spends between rows.
     */
    @Override
    public void setQueryTimeout(int seconds) throws SQLException {
        checkClosed();
        if (seconds < 0) throw new SQLException("Query timeout cannot be negative", "HY024");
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

    /** On by default: {d '...'}, {ts '...'}, {fn ...} and {oj ...} are translated. */
    @Override
    public void setEscapeProcessing(boolean enable) throws SQLException {
        checkClosed();
        escapeProcessing = enable;
    }

    @Override
    public int getMaxFieldSize() throws SQLException {
        return 0;
    }

    @Override
    public void setMaxFieldSize(int max) throws SQLException {
        if (max < 0) throw new SQLException("Max field size cannot be negative", "HY024");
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
        checkClosed();
        closeOnCompletion = true;
    }

    @Override
    public boolean isCloseOnCompletion() throws SQLException {
        checkClosed();
        return closeOnCompletion;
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

    /**
     * Stops the running query, or the search phase of a running UPDATE/DELETE, from another
     * thread; it fails with SQLState HY008. Once records are being changed the statement finishes.
     */
    @Override
    public void cancel() throws SQLException {
        checkClosed();
        guard.cancel();
    }

    // ==================== large counts (tables hold at most 2^31-1 records) ====================

    @Override
    public long getLargeUpdateCount() throws SQLException {
        return getUpdateCount();
    }

    @Override
    public void setLargeMaxRows(long max) throws SQLException {
        // a table cannot hold more than Integer.MAX_VALUE records, so a larger cap means "no cap"
        setMaxRows(max > Integer.MAX_VALUE ? 0 : (int) Math.max(max, -1));
    }

    @Override
    public long getLargeMaxRows() throws SQLException {
        return getMaxRows();
    }

    @Override
    public long[] executeLargeBatch() throws SQLException {
        return Arrays.stream(executeBatch()).asLongStream().toArray();
    }

    @Override
    public long executeLargeUpdate(String sql) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public long executeLargeUpdate(String sql, int autoGeneratedKeys) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public long executeLargeUpdate(String sql, int[] columnIndexes) throws SQLException {
        return executeUpdate(sql);
    }

    @Override
    public long executeLargeUpdate(String sql, String[] columnNames) throws SQLException {
        return executeUpdate(sql);
    }

    protected void checkClosed() throws SQLException {
        if (closed) {
            throw new SQLException("Statement is closed", "HY010");
        }
    }

    protected void closeCurrentResultSet() throws SQLException {
        DBFResultSet open = currentResultSet;
        currentResultSet = null;
        if (open != null) {
            open.close();
        }
    }
}
