# Changelog

All notable changes to the MetroDBF JDBC driver. Versions follow
[Semantic Versioning](https://semver.org/): MAJOR.MINOR.PATCH.

The version is defined once in `com.dbf.jdbc.DBFDriver.VERSION` (reported by
`Driver.getMajorVersion()/getMinorVersion()` and `DatabaseMetaData.getDriverVersion()`)
and must match `<version>` in `pom.xml` and the jar name `dbf-jdbc-driver-<version>.jar`.
Release jars are always compiled with `--release 8` (they run on Java 8 to 25).

---

## [1.2.0] - 2026-10-25

### PreparedStatement: real parameter binding
- Parameters are now bound as values instead of being pasted into the SQL text. Fixes:
  a string with a quote (`O'BRIEN`) failed to parse in a SELECT and was stored as `O''BRIEN` by
  INSERT/UPDATE; backslashes were doubled when stored; `setBoolean(true)` stored false and matched
  nothing; large doubles (`1.2345678E7`) broke the parse; `?` inside a `"..."` literal was counted
  as a parameter; `setCharacterStream`/`setAsciiStream`/`setBinaryStream` without a length read
  nothing. Parameter text can no longer change the statement (no SQL injection).
- `setObject(x, targetSqlType)` converts the value (e.g. `"12"` as INTEGER); timestamps bind as their
  date; `setArray`/`setRef`/`setRowId` throw `SQLFeatureNotSupportedException`.
- Unset parameter -> SQLState `07001`; bad index -> `07009`. `getParameterMetaData()` counts parameters
  exactly; `getMetaData()` works before execution.
- SQL literals accept the standard `''` escape (`'MC''DONALD'`) in SELECT, INSERT and UPDATE.

### JDBC behaviour
- `Statement.execute()` + `getUpdateCount()` now return the real update count (was always -1), and
  `getResultSet()` is null after an update.
- `Statement.executeBatch()` / `PreparedStatement.executeBatch()`: a failing command no longer
  silently yields -3; the batch continues and a `BatchUpdateException` with all update counts is
  thrown at the end.
- `DatabaseMetaData`: metadata result sets are regular result sets (`getObject("COLUMN_NAME")`,
  `getDouble`, `getDate` ... returned null/0 before); 140 auto-generated stubs replaced with real
  answers (GROUP BY, outer joins incl. FULL, transactions, generated keys, JDBC 4.2, type info, table
  types; methods that returned `null` now return empty result sets); name patterns are
  case-insensitive with literal special characters.
- Transaction isolation: `TRANSACTION_READ_UNCOMMITTED` (what the driver really provides) is the
  default and accepted; `TRANSACTION_NONE` still accepted.

### Code structure (no change to query results or speed)
- 62 unreachable classes removed (old optimizer, NDX/MDX index code, alternative join/sort/result-set
  engines, unused operators, connection pool, `EnhancedDriver`, `RowLockManager`) and ~125 unused
  methods/fields; the stale driver copy inside the test folder removed.
- New package layout: `storage` (DBF format, I/O, memo), `sql.parser` / `sql.ast`, `engine` (planner,
  expression evaluation, `function`, `operator`), `dml`, `ddl`, `result`, `lock`, `tx`, `index.ntx`,
  `error`. Internal classes renamed consistently (`DbfReader`, `DbfWriter`, `DbfHeader`, `DbfField`,
  `DbfFormat`). Public JDBC classes (`com.dbf.jdbc.DBFDriver`, `DBFConnection`, `DBFStatement`, ...)
  keep their names; code that imported internal classes must use the new packages.
- `DBFStatement` (2,645 lines) split into `QueryPlanner`, `InsertExecutor`, `UpdateExecutor`,
  `UpdateJoinExecutor`, `DeleteExecutor`, `DdlExecutor` and SQL text/literal helpers; it now holds only
  the JDBC Statement API. SQL functions split into string / numeric / date-time / conditional /
  conversion classes behind one registry.
- Javadoc for every package and class.

### Tests
- 52 suites, 647 checks pass (new: `PreparedStatementBindingTest` 42, `JdbcComplianceTest` 28); memory
  tests pass under `-Xmx32m`.

---

## [1.1.0] - 2026-10-25

### Locking and multi-user (safe alongside a running Clipper/Harbour METRO)
- **Record-level locking like Clipper/Harbour.** INSERT takes only the APPEND lock; UPDATE/DELETE lock only the
  records they change (RLOCK), at the DBFNTX offsets Harbour uses. A METRO user editing one record no longer
  blocks writes to any other record.
- **No more hangs.** Lock waits are bounded by the new `lockTimeout` option (default 10 s; `-1` = wait forever,
  `0` = no wait). A timeout fails the statement with `SQLTimeoutException` (SQLState `HYT00`) and changes nothing.
- UPDATE/DELETE re-read each record after locking it and re-check the WHERE, so a change made by another user in
  between is never overwritten blindly.
- `.NTX` indexes: readers take the shared index lock, writers the exclusive one (byte 1,000,000,000 of the
  index, Harbour `hb_ntxIndexLockRead/Write`), with timeout.

### Data fidelity
- **UPDATE now rewrites only the SET columns' bytes.** Previously every field was re-encoded, which wrote a new
  memo block for every updated row (`.DBT` grew on each UPDATE), turned logical `T/F` into `Y/N`, and could
  destroy non-ASCII text and binary fields.
- INSERT updates only the record count and date in the header; field descriptors written by Clipper/FoxPro are
  never rewritten.
- Logical fields are written as `T`/`F` (Clipper/Harbour/dBASE standard).
- Visual FoxPro `I` (integer) fields are written as 4-byte binary (were written as text).
- Clipper CHAR fields longer than 255 bytes are read and written correctly.
- Record count = header count clamped to the records physically present: a header that over-states the file no
  longer crashes a scan; appends go right after the real data.
- The writer refuses to create a table file implicitly (a misspelled table name no longer leaves an empty .dbf).

### .NTX index maintenance (`indexWrite=on`) - now safe with METRO running
- Fixed three index-corruption bugs (verified with Harbour's own DBFNTX engine):
  free-page list (header offset 8) was written as an end-of-file pointer; unused page slot offsets were left 0
  (Harbour stores the next key there); deletes fell back to a rename-based full rebuild that fails while the
  index is open on Windows.
- Complete in-place B-tree delete (internal keys, borrow/merge, free-page reuse), journalled with byte-exact
  rollback if the post-change verification fails.
- Full rebuild only when no other program has the index open; otherwise the statement gets an `SQLWarning`
  ("Index not updated ... rebuild it (REINDEX)") instead of a silent stale index.
- UNIQUE / DESCENDING / FOR indexes are never seeked or modified.
- DELETE no longer rebuilds indexes (xBase delete is a flag; keys don't change).
- Transaction commit updates indexes incrementally instead of rebuilding them.

### Performance
- Numeric, date and logical fields are decoded straight from the record bytes (no intermediate Strings);
  results bit-identical.
- Single-table GROUP BY decodes only the referenced columns (was all columns + memo): ~10x faster.
- Removed exceptions thrown per row in date comparisons and MIN/MAX of dates/text.
- ORDER BY sort buffer scales with the heap (16-256 MB) instead of a fixed 16 MB: medium sorts no longer spill
  to disk (~3x faster).
- Column references are resolved once per query instead of once per row (~20% on wide joins on Java 8).
- UPDATE/DELETE scan only the columns their WHERE needs; header re-reads cached (UPDATE of all rows ~4x faster).

### SQL
- Derived tables / subqueries in FROM and JOIN: `... LEFT JOIN (SELECT ... GROUP BY ...) AS x ON ...`,
  `FROM (SELECT ...) AS x` (uncorrelated, single-table subquery).
- `SELECT *` after ORDER BY no longer leaks internal sort-key columns.

### Robustness / JDBC
- `Connection.close()` closes all open statements and result sets (releases file handles that would otherwise
  block another program's PACK/REINDEX on Windows).
- A failed table open no longer leaks the file handle.
- Unknown `charset` or invalid `lockTimeout` is rejected at connect time.
- `Driver.getPropertyInfo()` lists all connection options.
- Version is a single constant (`DBFDriver.VERSION`).

---

## [1.0.0] - 2026-07-05

Initial release: pure-Java Type 4 JDBC driver for DBF/dBASE/FoxPro/Clipper files.
- SELECT with joins (multi-table, aliases, self-joins), WHERE, GROUP BY/HAVING, ORDER BY, TOP/LIMIT,
  aggregates over expressions, FIRST()/LAST(), qualified `TABLE.*`, MS Access `#date#` literals, quoted identifiers.
- Large scalar function library (string, numeric, date, IIF/CASE/CAST/EXTRACT).
- INSERT / UPDATE (incl. UPDATE ... JOIN) / DELETE, CREATE/DROP/ALTER TABLE, batch inserts, generated keys (RECNO).
- Memo fields (.DBT/.FPT), Clipper .NTX index seek (`indexRead`) and maintenance (`indexWrite`).
- Transactions with rollback, Clipper-compatible file locking, SQL three-valued NULL logic,
  `getObject()` returns Integer for whole numbers (Jet-compatible).
