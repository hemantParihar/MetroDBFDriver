package com.dbf.jdbc;

import java.io.IOException;
import java.nio.charset.Charset;
import java.sql.*;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;

import com.dbf.jdbc.error.SQLExceptionFactory;
import com.dbf.jdbc.lock.LockScheme;
import com.dbf.jdbc.lock.LockTimeoutException;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.storage.DbfWriter;
import com.dbf.jdbc.tx.Journal;
import com.dbf.jdbc.tx.JournalMode;
import com.dbf.jdbc.tx.Recovery;
import com.dbf.jdbc.tx.Transaction;

/**
 * JDBC connection to a folder of DBF tables.
 *
 * <p>Thread-safety: this connection is safe to share across threads. Its
 * mutable state (closed/autoCommit/isolation/index flags) is held in
 * {@code volatile} fields, the warning chain is guarded by a lock, and
 * {@code clientInfo} uses a synchronized {@link Properties}. Each
 * {@link #createStatement()} / {@link #prepareStatement(String)} returns an
 * independent statement that opens its own file handles, so concurrent
 * <em>reads</em> across statements are fully parallel. Writes take
 * Clipper-compatible locks on the {@code .dbf} (see {@link LockScheme}):
 * INSERT takes the append lock, UPDATE/DELETE lock only the records they change,
 * so writers on different records (in this JVM, other processes, or a running
 * Clipper application) proceed concurrently. A lock that cannot be obtained
 * within {@link #getLockTimeout()} fails the statement with
 * {@link SQLTimeoutException} (SQLState {@code HYT00}).
 */
public class DBFConnection implements Connection {
    private final String path;
    private final String charset;
    // Index feature flags (see DBFDriver for the URL/property names).
    // Both default OFF and are strictly opt-in: index seeking (read) only
    // kicks in with indexRead=on, and .NTX maintenance (write) only with
    // indexWrite=on. With the defaults, every query is a plain table scan and
    // no index file is ever touched.
    private volatile boolean indexRead = false;
    private volatile boolean indexWrite = false;
    // How table write locks are taken. Default CLIPPER: an OS byte-range lock on
    // the .dbf at the offsets Clipper's DBFNTX RDD uses, so writes coordinate
    // with a running Clipper application (e.g. METRO) on the same files.
    private volatile LockScheme lockScheme = LockScheme.CLIPPER;
    // Max wait for a table/record lock held by another program or connection
    // before the statement fails with SQLTimeoutException (HYT00). Negative =
    // wait forever (the pre-2026-10 behaviour), 0 = fail immediately.
    public static final long DEFAULT_LOCK_TIMEOUT_MS = 10_000;
    private volatile long lockTimeoutMs = DEFAULT_LOCK_TIMEOUT_MS;
    private volatile JournalMode journalMode = JournalMode.ON;
    /** Longest wait for a table while undoing an interrupted transaction; it is tried again later. */
    private static final long RECOVERY_LOCK_TIMEOUT_MS = 2_000;
    // Open statements, so close() can release their file handles (a leaked
    // handle on Windows blocks a Clipper PACK/REINDEX that needs exclusive use).
    // Weak keys: a statement the application dropped can still be collected.
    private final java.util.Set<Statement> openStatements =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Statement, Boolean>());
    // matchJet: text behaves as through the Microsoft dBase (Jet) driver. Off by default.
    private volatile boolean matchJet = false;
    private volatile boolean closed = false;
    private volatile boolean readOnly = false;
    private volatile int networkTimeout = 0;
    private volatile boolean autoCommit = true;
    private volatile int transactionIsolation = TRANSACTION_READ_UNCOMMITTED;
    private final Object warningLock = new Object();
    private SQLWarning warnings = null;
    // Properties is Hashtable-backed, so individual reads/writes are synchronized.
    private final Properties clientInfo = new Properties();
    // Manual-transaction state (only used when autoCommit is off). Guarded by txnLock.
    private final Object txnLock = new Object();
    private Transaction currentTxn = null;
    private Journal journal = null; // kept for the next transaction while none is open

    public DBFConnection(String path, String charset) {
        this.path = path;
        this.charset = charset;
    }
    
    public String getPath() {
        return path;
    }
    
    public String getCharset() {
        return charset;
    }

    /** True when text values are read and compared as Jet does ({@code matchJet=true}). */
    public boolean isMatchJet() {
        return matchJet;
    }

    /**
     * On: CHAR values are returned without their trailing pad spaces and comparisons
     * ignore trailing spaces, as in the Microsoft dBase (Jet) driver. Off (default):
     * values are returned and compared exactly as stored. Applies to statements
     * executed after the call.
     */
    public void setMatchJet(boolean matchJet) {
        this.matchJet = matchJet;
    }

    public boolean isIndexReadEnabled() {
        return indexRead;
    }

    public boolean isIndexWriteEnabled() {
        return indexWrite;
    }

    public void setIndexRead(boolean indexRead) {
        this.indexRead = indexRead;
    }

    public void setIndexWrite(boolean indexWrite) {
        this.indexWrite = indexWrite;
    }

    public LockScheme getLockScheme() {
        return lockScheme;
    }

    public void setLockScheme(LockScheme lockScheme) {
        this.lockScheme = lockScheme;
    }

    /** Max wait in ms for a conflicting lock (negative = forever, 0 = no wait). */
    public long getLockTimeout() {
        return lockTimeoutMs;
    }

    public void setLockTimeout(long lockTimeoutMs) {
        this.lockTimeoutMs = lockTimeoutMs;
    }

    void registerStatement(Statement statement) {
        synchronized (openStatements) {
            openStatements.add(statement);
        }
    }

    void unregisterStatement(Statement statement) {
        synchronized (openStatements) {
            openStatements.remove(statement);
        }
    }
    
    @Override
    public Statement createStatement() throws SQLException {
        checkClosed();
        return new DBFStatement(this);
    }
    
    @Override
    public CallableStatement prepareCall(String sql) throws SQLException {
        throw new SQLFeatureNotSupportedException("CallableStatement not supported");
    }
    
    @Override
    public String nativeSQL(String sql) throws SQLException {
        checkClosed();
        if (sql == null) {
            throw new SQLException("SQL must not be null", "HY009");
        }
        return com.dbf.jdbc.sql.JdbcEscapes.translate(sql);
    }
    
    @Override
    public void setAutoCommit(boolean autoCommit) throws SQLException {
        checkClosed();
        // Turning autoCommit back on commits any pending manual transaction.
        if (autoCommit && !this.autoCommit) {
            synchronized (txnLock) {
                if (currentTxn != null) {
                    commitTransaction();
                }
            }
        }
        this.autoCommit = autoCommit;
    }

    @Override
    public boolean getAutoCommit() throws SQLException {
        checkClosed();
        return autoCommit;
    }

    @Override
    public void commit() throws SQLException {
        checkClosed();
        if (autoCommit) {
            throw new SQLException("Cannot commit when autoCommit is enabled", "25000");
        }
        synchronized (txnLock) {
            if (currentTxn != null) {
                commitTransaction();
            }
        }
    }

    @Override
    public void rollback() throws SQLException {
        checkClosed();
        if (autoCommit) {
            throw new SQLException("Cannot rollback when autoCommit is enabled", "25000");
        }
        rollbackTransaction();
    }

    /** Undoes the open transaction, if any; its locks are released even when this fails. */
    private void rollbackTransaction() throws SQLException {
        synchronized (txnLock) {
            Transaction txn = currentTxn;
            currentTxn = null;
            if (txn != null) {
                try {
                    txn.rollback();
                } catch (IOException e) {
                    throw new SQLException(e.getMessage(), "40000", e);
                } finally {
                    journal = txn.takeJournal();
                }
            }
        }
    }

    @Override
    public void close() throws SQLException {
        if (closed) {
            return;
        }
        closed = true;
        SQLException first = null;
        // Closing with an open transaction rolls it back (and frees its locks).
        try {
            rollbackTransaction();
        } catch (SQLException e) {
            first = e;
        }
        synchronized (txnLock) {
            if (journal != null) {
                journal.close();
                journal = null;
            }
        }
        // Close every statement still open (and with it its result set and file
        // handles), as the JDBC spec requires.
        Statement[] open;
        synchronized (openStatements) {
            open = openStatements.toArray(new Statement[0]);
            openStatements.clear();
        }
        for (Statement s : open) {
            try {
                s.close();
            } catch (SQLException e) {
                if (first == null) {
                    first = e;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    /**
     * Acquires the lock for appending {@code rows} records the way Clipper's
     * APPEND does: the header (append) lock plus the new record slots. Programs
     * editing existing records are not blocked. In auto-commit mode the returned lock must be closed by the caller after the write;
     * inside a transaction the table joins the transaction and stays locked until
     * commit or rollback.
     */
    public WriteLock beginAppend(String tableName, int rows) throws SQLException {
        String table = normalizeTableName(tableName);
        checkWritable();
        if (autoCommit) {
            checkClosed();
            try {
                return lockScheme.lockAppend(tableFile(table), rows, lockTimeoutMs);
            } catch (IOException e) {
                throw lockError(table, e);
            }
        }
        return beginTransactionTable(table);
    }

    /**
     * Acquires record locks (Clipper RLOCK) on exactly the given 1-based record
     * numbers, so other programs can keep editing every other record. The
     * caller must re-read each record after locking (it may have changed since
     * it was selected). In auto-commit mode the returned lock must be closed by the caller after the write;
     * inside a transaction the table joins the transaction and stays locked until
     * commit or rollback.
     */
    public WriteLock beginRecordWrite(String tableName, int[] recnos) throws SQLException {
        String table = normalizeTableName(tableName);
        checkWritable();
        if (autoCommit) {
            checkClosed();
            try {
                return lockScheme.lockRecords(tableFile(table), recnos, lockTimeoutMs);
            } catch (IOException e) {
                throw lockError(table, e);
            }
        }
        return beginTransactionTable(table);
    }

    private void checkWritable() throws SQLException {
        checkClosed();
        if (readOnly) {
            throw new SQLException("Connection is read-only (setReadOnly(true))", "25006");
        }
    }

    /** Must precede every CREATE, ALTER and DROP. */
    public void beginDdl() throws SQLException {
        checkWritable();
        synchronized (txnLock) {
            if (currentTxn == null) {
                recover();
            }
        }
    }

    /** Crash protection of the transactions that start after the call. */
    public void setJournalMode(JournalMode journalMode) {
        this.journalMode = journalMode;
    }

    /** Undoes transactions whose program died in the middle; reports them as warnings. */
    void recover() {
        long timeout = lockTimeoutMs < 0 ? RECOVERY_LOCK_TIMEOUT_MS
            : Math.min(lockTimeoutMs, RECOVERY_LOCK_TIMEOUT_MS);
        for (String message : Recovery.run(path, lockScheme, timeout)) {
            addWarning(new SQLWarning(message, "01000"));
        }
    }

    /**
     * Locks a whole table for a structure change, waiting for other programs' locks. DDL cannot
     * be rolled back, so it is refused for a table the open transaction has changed.
     */
    public WriteLock lockForDdl(String tableName) throws SQLException {
        String table = normalizeTableName(tableName);
        synchronized (txnLock) {
            if (currentTxn != null && currentTxn.hasTable(table)) {
                throw new SQLException("Table " + table
                    + " was changed in the open transaction: commit or roll back first", "25001");
            }
        }
        try {
            return lockScheme.lockTable(tableFile(table), lockTimeoutMs);
        } catch (IOException e) {
            throw lockError(table, e);
        }
    }

    private WriteLock beginTransactionTable(String table) throws SQLException {
        checkClosed();
        synchronized (txnLock) {
            if (currentTxn == null) {
                recover();
                currentTxn = new Transaction(path, resolveCharset(), indexWrite, lockScheme,
                    lockTimeoutMs, journalMode, journal);
                journal = null;
            }
            try {
                currentTxn.beginTable(table);
            } catch (IOException e) {
                throw lockError(table, e);
            }
        }
        return null;
    }

    private String tableFile(String table) {
        return path + "/" + table + ".dbf";
    }

    private static SQLException lockError(String table, IOException e) {
        if (e instanceof LockTimeoutException) {
            return new SQLTimeoutException(e.getMessage(), "HYT00", e);
        }
        return new SQLException("Could not lock table " + table + ": " + e.getMessage(),
            e instanceof java.io.FileNotFoundException ? "42S02" : "58030", e);
    }

    /**
     * Normalizes a table name for lock/transaction keying so the lock file is
     * always {@code <TABLE>.dbf.lck} and matches the data file regardless of how
     * the caller spelled the name. Strips surrounding quote characters
     * (backtick, brackets, double-quote) and an optional trailing {@code .dbf}
     * extension. Without this, e.g. {@code `MASTER`} produced a stray
     * {@code `MASTER`.dbf.lck} that did not guard the real {@code MASTER.dbf}.
     */
    public static String normalizeTableName(String tableName) {
        if (tableName == null) {
            return null;
        }
        String t = tableName.trim();
        if (t.length() >= 2) {
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if ((first == '`' && last == '`')
                || (first == '[' && last == ']')
                || (first == '"' && last == '"')) {
                t = t.substring(1, t.length() - 1).trim();
            }
        }
        if (t.length() > 4 && t.regionMatches(true, t.length() - 4, ".dbf", 0, 4)) {
            t = t.substring(0, t.length() - 4);
        }
        return t;
    }

    /** Releases a per-statement write lock (no-op inside a transaction). */
    public void endWrite(WriteLock handle) {
        if (handle != null) {
            handle.close();
        }
    }

    /**
     * Tells the open transaction, if any, that a record is about to change. Call
     * {@link #flushJournal()} before writing it.
     */
    public void recordChange(String tableName, int recno, byte[] before, byte[] after) throws IOException {
        synchronized (txnLock) {
            if (currentTxn != null) {
                currentTxn.recordChange(normalizeTableName(tableName), recno, before, after);
            }
        }
    }

    /**
     * Must precede every statement that may read or change a table: rows that the open transaction
     * holds in memory are written to the file.
     *
     * @param sql only the tables named in it matter; null = all
     */
    public void writeHeldRows(String sql) throws SQLException {
        synchronized (txnLock) {
            if (currentTxn != null) {
                try {
                    currentTxn.writeHeldRows(sql);
                } catch (IOException e) {
                    throw SQLExceptionFactory.writeError("Writing the rows of the open transaction", e);
                }
            }
        }
    }

    /**
     * Inserts rows: in a transaction they are held in memory, if there are not too many.
     *
     * @return their RECNOs
     */
    public int[] insertRows(String tableName, DbfWriter writer, java.util.List<Object[]> rows)
            throws IOException {
        synchronized (txnLock) {
            if (currentTxn != null) {
                return insertInTransaction(normalizeTableName(tableName), writer, rows);
            }
        }
        return writer.insertRecords(rows);
    }

    private int[] insertInTransaction(String table, DbfWriter writer, java.util.List<Object[]> rows)
            throws IOException {
        if (!currentTxn.canHold((long) rows.size() * writer.getHeader().getRecordSize())) {
            currentTxn.writeHeldRows(table);
            return writer.insertRecords(rows, (first, records, count) -> {
                currentTxn.recordAppend(table, first, records, count);
                currentTxn.flushJournal();
            });
        }
        int[] recordNumbers = new int[rows.size()];
        if (recordNumbers.length > 0) {
            byte[] records = writer.encodeRecords(rows);
            int first = currentTxn.holdRows(table, records, writer.getRecordCount());
            for (int i = 0; i < recordNumbers.length; i++) {
                recordNumbers[i] = first + i;
            }
        }
        return recordNumbers;
    }

    /** Must be called after announcing changes and before making them. */
    public void flushJournal() throws IOException {
        synchronized (txnLock) {
            if (currentTxn != null) {
                currentTxn.flushJournal();
            }
        }
    }

    /** True while a manual transaction is in progress (autoCommit off and a write happened). */
    public boolean inTransaction() {
        synchronized (txnLock) {
            return currentTxn != null;
        }
    }

    private Charset resolveCharset() {
        try {
            return (charset == null || charset.isEmpty())
                ? Charset.forName("UTF-8") : Charset.forName(charset);
        } catch (Exception e) {
            return Charset.forName("UTF-8");
        }
    }
    
    @Override
    public boolean isClosed() throws SQLException {
        return closed;
    }
    
    @Override
    public DatabaseMetaData getMetaData() throws SQLException {
        checkClosed();
        return new DBFDatabaseMetaData(this);
    }
    
    @Override
    public void setReadOnly(boolean readOnly) throws SQLException {
        checkClosed();
        synchronized (txnLock) {
            if (currentTxn != null && readOnly != this.readOnly) {
                throw new SQLException("Cannot change read-only mode inside a transaction", "25001");
            }
        }
        this.readOnly = readOnly;
    }
    
    @Override
    public boolean isReadOnly() throws SQLException {
        checkClosed();
        return readOnly;
    }
    
    @Override
    public void setCatalog(String catalog) throws SQLException {
        checkClosed();
        // Ignore
    }
    
    @Override
    public String getCatalog() throws SQLException {
        checkClosed();
        return path;
    }
    
    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        checkClosed();
        // Writes reach the file at once (undo-logged for rollback), so other connections
        // can see uncommitted data: READ_UNCOMMITTED is the only real isolation level.
        if (level != TRANSACTION_NONE && level != TRANSACTION_READ_UNCOMMITTED) {
            throw new SQLException("DBF supports only TRANSACTION_READ_UNCOMMITTED (or TRANSACTION_NONE)", "HY024");
        }
        this.transactionIsolation = level;
    }
    
    @Override
    public int getTransactionIsolation() throws SQLException {
        checkClosed();
        return transactionIsolation;
    }
    
    @Override
    public SQLWarning getWarnings() throws SQLException {
        checkClosed();
        synchronized (warningLock) {
            return warnings;
        }
    }

    @Override
    public void clearWarnings() throws SQLException {
        checkClosed();
        synchronized (warningLock) {
            warnings = null;
        }
    }

    /**
     * Commits and ends the open transaction (caller holds txnLock). Index problems become
     * warnings; data that could not be saved to the disk is an error.
     */
    private void commitTransaction() throws SQLException {
        Transaction txn = currentTxn;
        currentTxn = null;
        java.util.List<String> indexProblems = new java.util.ArrayList<>();
        try {
            txn.commit(indexProblems);
        } catch (IOException e) {
            throw new SQLException("Commit failed: " + e.getMessage(), "58030", e);
        } finally {
            journal = txn.takeJournal();
            for (String problem : indexProblems) {
                addWarning(new SQLWarning("At commit: " + problem, "01000"));
            }
        }
    }

    /** Appends a warning to the chain (thread-safe). */
    void addWarning(SQLWarning warning) {
        if (warning == null) {
            return;
        }
        synchronized (warningLock) {
            if (warnings == null) {
                warnings = warning;
            } else {
                warnings.setNextWarning(warning);
            }
        }
    }
    
    @Override
    public Statement createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        noteResultSetType(resultSetType, resultSetConcurrency);
        return createStatement();
    }

    /** JDBC: an unsupported result set type is replaced by a supported one, with a warning. */
    private void noteResultSetType(int type, int concurrency) throws SQLException {
        checkClosed();
        if (type != ResultSet.TYPE_FORWARD_ONLY && type != ResultSet.TYPE_SCROLL_INSENSITIVE
                && type != ResultSet.TYPE_SCROLL_SENSITIVE
                || concurrency != ResultSet.CONCUR_READ_ONLY && concurrency != ResultSet.CONCUR_UPDATABLE) {
            throw new SQLException("Invalid result set type or concurrency", "HY024");
        }
        if (type != ResultSet.TYPE_FORWARD_ONLY || concurrency != ResultSet.CONCUR_READ_ONLY) {
            addWarning(new SQLWarning("Result sets are forward-only and read-only", "01S02"));
        }
    }
    
    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
        throw new SQLFeatureNotSupportedException("CallableStatement not supported");
    }
    
    @Override
    public Map<String, Class<?>> getTypeMap() throws SQLException {
        checkClosed();
        return new java.util.HashMap<>();
    }
    
    @Override
    public void setTypeMap(Map<String, Class<?>> map) throws SQLException {
        throw new SQLFeatureNotSupportedException("setTypeMap not supported");
    }
    
    @Override
    public void setHoldability(int holdability) throws SQLException {
        checkClosed();
        if (holdability != ResultSet.HOLD_CURSORS_OVER_COMMIT) {
            throw new SQLFeatureNotSupportedException("Only HOLD_CURSORS_OVER_COMMIT is supported");
        }
    }
    
    @Override
    public int getHoldability() throws SQLException {
        checkClosed();
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }
    
    @Override
    public Savepoint setSavepoint() throws SQLException {
        throw new SQLFeatureNotSupportedException("Savepoints not supported");
    }
    
    @Override
    public Savepoint setSavepoint(String name) throws SQLException {
        throw new SQLFeatureNotSupportedException("Savepoints not supported");
    }
    
    @Override
    public void rollback(Savepoint savepoint) throws SQLException {
        throw new SQLFeatureNotSupportedException("Savepoints not supported");
    }
    
    @Override
    public void releaseSavepoint(Savepoint savepoint) throws SQLException {
        throw new SQLFeatureNotSupportedException("Savepoints not supported");
    }
    
    @Override
    public Statement createStatement(int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        return createStatement(resultSetType, resultSetConcurrency);
    }
    
 
    @Override
    public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        throw new SQLFeatureNotSupportedException("CallableStatement not supported");
    }
    

    
    @Override
    public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
        return prepareStatement(sql);
    }
    
    @Override
    public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
        return prepareStatement(sql);
    }
    
    @Override
    public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
        return prepareStatement(sql);
    }
    
    @Override
    public Clob createClob() throws SQLException {
        return new DBFClob("");
    }
    
    @Override
    public Blob createBlob() throws SQLException {
        return new DBFBlob(new byte[0]);
    }
    
    @Override
    public NClob createNClob() throws SQLException {
        return new DBFNClob("");
    }
    
    @Override
    public SQLXML createSQLXML() throws SQLException {
        throw new SQLFeatureNotSupportedException("SQLXML not supported");
    }
    
    @Override
    public boolean isValid(int timeout) throws SQLException {
        if (timeout < 0) {
            throw new SQLException("Timeout cannot be negative", "HY024");
        }
        // a dropped network share makes the folder disappear
        return !closed && new java.io.File(path).isDirectory();
    }
    
    @Override
    public void setClientInfo(String name, String value) throws SQLClientInfoException {
        if (value == null) {
            clientInfo.remove(name);
        } else {
            clientInfo.setProperty(name, value);
        }
    }
    
    @Override
    public void setClientInfo(Properties properties) throws SQLClientInfoException {
        clientInfo.putAll(properties);
    }
    
    @Override
    public String getClientInfo(String name) throws SQLException {
        checkClosed();
        return clientInfo.getProperty(name);
    }
    
    @Override
    public Properties getClientInfo() throws SQLException {
        checkClosed();
        return (Properties) clientInfo.clone();
    }
    
    @Override
    public Array createArrayOf(String typeName, Object[] elements) throws SQLException {
        throw new SQLFeatureNotSupportedException("Array not supported");
    }
    
    @Override
    public Struct createStruct(String typeName, Object[] attributes) throws SQLException {
        throw new SQLFeatureNotSupportedException("Struct not supported");
    }
    
    @Override
    public void setSchema(String schema) throws SQLException {
        // Ignore
    }
    
    @Override
    public String getSchema() throws SQLException {
        return null;
    }
    
    @Override
    public void abort(Executor executor) throws SQLException {
        if (executor == null) {
            throw new SQLException("Executor must not be null", "HY024");
        }
        if (closed) {
            return;
        }
        // stop running scans first, then release files and locks in the background
        synchronized (openStatements) {
            for (Statement s : openStatements) {
                ((DBFStatement) s).scanGuard().cancel();
            }
        }
        executor.execute(() -> {
            try {
                close();
            } catch (SQLException e) {
                // abort reports nothing; the connection is closed either way
            }
        });
    }
    
    @Override
    public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {
        checkClosed();
        if (milliseconds < 0) {
            throw new SQLException("Timeout cannot be negative", "HY024");
        }
        networkTimeout = milliseconds; // reported back only: file access has no socket to time out
    }
    
    @Override
    public int getNetworkTimeout() throws SQLException {
        checkClosed();
        return networkTimeout;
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
    
    private void checkClosed() throws SQLException {
        if (closed) {
            throw new SQLException("Connection is closed", "08003");
        }
    }
    
    @Override
    public PreparedStatement prepareStatement(String sql) throws SQLException {
        checkClosed();
        // Use the enhanced prepared statement
        return new DBFPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency) throws SQLException {
        noteResultSetType(resultSetType, resultSetConcurrency);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
        return prepareStatement(sql, resultSetType, resultSetConcurrency);
    }
}