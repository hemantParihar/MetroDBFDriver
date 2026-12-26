# Changelog

All notable changes to the MetroDBF JDBC driver. Versions follow
[Semantic Versioning](https://semver.org/): MAJOR.MINOR.PATCH.

The version is defined once in `com.dbf.jdbc.DBFDriver.VERSION` (reported by
`Driver.getMajorVersion()/getMinorVersion()` and `DatabaseMetaData.getDriverVersion()`)
and must match `<version>` in `pom.xml` and the jar name `dbf-jdbc-driver-<version>.jar`.
Release jars are always compiled with `--release 8` (they run on Java 8 to 25).

---

## [1.6.1] - 2026-12-26

### Changed
- Many small `INSERT`s in a transaction are as fast with `journal=on` as without a journal. New rows are held in memory
  until `commit()`, until a statement names their table, or until they reach 4 MB. Other programs and connections
  therefore see them later than before, usually at `commit()`.
- A connection keeps its `dbfjdbc-….journal` file for its next transactions and deletes it when it is closed.

### Fixed
- `journal=fast`: a power cut shortly after `commit()` could make the next connection undo the committed transaction.
  With 1.6.0, use `journal=on`.
- A power cut shortly after `rollback()` could do the same to a later transaction that wrote the same values.

## [1.6.0] - 2026-12-25

### Fixed
- Calculated columns report their real type. `YEAR(D)`, `IIF(...)`, `CAST(...)`, `COALESCE(...)`, `CEILING(N)` and
  others were reported as `CHAR` although their values are numbers or dates. The values themselves have not changed.
  When the results of `IIF` or `CASE` mix numbers and text, the column is `CHAR`, as in Jet.
- `NOW()` and FoxPro date-time (`T`) columns are reported as `TIMESTAMP`.
- `commit()` throws an `SQLException` (SQLState 58030) when the data cannot be saved to the disk, for example because
  the network drive is gone, and the transaction is rolled back. Before, this was only a warning, or nothing at all.
- A program that was killed during a transaction left its unfinished changes in the files. They are now undone at the next
  connection. During a transaction the data folder contains a `dbfjdbc-….journal` file for this.

### Removed
- The undocumented JVM option `dbf.insert.bulk=off`, which lost rows in batch inserts.

### Added
- Connection option `journal=on|fast|off` for this crash protection; the default is `on`. Each statement in a transaction
  waits for the disk once, which took about 2 ms on an SSD. Batches wait once per 4 MB, or once per batch if smaller.
- `docs/developer-guide.md`: how the code works and how to change it.

## [1.5.0] - 2026-12-24

### Added
- `CREATE INDEX [IF NOT EXISTS] name ON table (column | key expression, ...)`, `DROP INDEX [IF EXISTS] name [ON table]`,
  `REINDEX table` and `REINDEX INDEX name ON table` for Clipper `.NTX` files. The files match those of CA-Clipper 5.2e.

### Fixed
- `indexWrite=on`: a blank date in a `DTOS()` key stopped the index update, and `STR(field)` without a width used 10
  instead of the field's width.
- An index rebuilt for an empty table had no page, so Clipper would not add keys to it.

## [1.4.0] - 2026-12-23

Robustness release: a wrong statement now fails with an error and changes nothing, where earlier versions
sometimes guessed. **Read "Behaviour changes" before upgrading.**

### Fixed - could damage data
- `DELETE`/`UPDATE` with a misspelt or empty WHERE (`WHERE ISNULL(TYPO)`, `WHERE NOT TYPO=1`, `WHERE `) changed
  every row; `WHERE ID=1 ADN ID=2` ran as `WHERE ID=1`. All are errors now.
- An `UPDATE` that failed halfway left the earlier rows changed. All rows are checked before the first write.
- `SET NAME=TYPO` blanked the value; `INSERT` accepted fewer values than columns.
- Text was cut in the middle of a multi-byte character (Hindi, UTF-8).
- Two programs adding memos at the same time could get the same memo block (Harbour's memo lock is now taken).
- A failed rollback is reported (`40000`) instead of ignored; `commit()` forces the data to disk.
- A damaged `.dbf` header is reported and never written over.

### Fixed - wrong results
- `ORDER BY` a column that is not selected was not sorted.
- `SELECT DISTINCT` was ignored.
- `RECNO()` in sorted or computed selects was NULL.
- Derived tables (`FROM (SELECT ...)`): `TOP n` was ignored, a WHERE on a column not selected returned no rows,
  and `setMaxRows` cut the inner query.
- `indexWrite=on`: index keys are now byte-for-byte those of CA-Clipper 5.2e and Harbour. Characters above 127
  were stored as `?`; `LTRIM`/`ALLTRIM` keys with a Tab or Enter were wrong; a row whose key equals existing
  ones now goes after them. Indexes written by an earlier version with such data need a REINDEX.
- `indexWrite=on`: an index whose key has spaces inside brackets, such as `Trim( LF_NO )` in METRO's
  `MASTER2.NTX`, was silently not updated. Such an index needs one REINDEX.
- `indexRead=on` could miss rows: `TRIM(F)='x'` with leading spaces, `UPPER(F)='X'` on a key without UPPER,
  an index of another table with the same field names, an index seen to be outdated (its first 256 entries are checked), and `TOP n` over deleted rows.
  Such searches now use a fitting index or scan the table.
- `BigDecimal` values are read and written exactly; numbers such as 99999999999 no longer wrap in functions.

### Added
- `LEFT()`/`RIGHT()` in any expression, `TRUE`/`FALSE`, JDBC escapes (`{d}`, `{t}`, `{ts}`, `{fn}`, `{oj}`).
- `cancel()`, `setQueryTimeout`, `setReadOnly`, `closeOnCompletion`, large update counts, warnings (`01004`)
  for cut or unstorable text, `getObject(col, Class)`, Calendar variants, Blob/NClob.
- Standard SQLStates throughout; `DatabaseMetaData.getTables/getColumns` return the columns JDBC specifies.
- WHERE with thousands of AND/OR terms no longer depends on the thread's stack size.

### Behaviour changes
- An unknown column is an error (`42S22`), not NULL.
- `getInt`/`getDate`/... on text that is not a number/date throws; blank still gives 0/NULL.
- Backslash in a string literal is an ordinary character.
- A decimal written to a whole-number column is rounded, not truncated.
- `TOP n PERCENT`, unquoted text in `VALUES`, and unknown `lockScheme`/boolean option values are rejected.
- `TRIM`, `ALLTRIM`, `LTRIM` and `RTRIM` remove spaces only, as Jet does; a Tab or Enter in the text stays.
- Removed the unused internal class `result.RowMapper`.

### Performance
- The WHERE is checked before the other columns are decoded, so `SELECT *` searches that find few rows in a
  wide table are several times faster.

---

## [1.3.0] - 2026-12-23

### Added
- Connection option `matchJet` (`jdbc:dbf:D:/data;matchJet=true`, or the `matchJet` property, or
  `DBFConnection.setMatchJet`). Default `false`: nothing changes, values are returned and compared exactly
  as stored. With `true`, text behaves as through the Microsoft dBase ODBC driver (Jet):
  - CHAR values come back without their trailing pad spaces (`LEN(LF_NO)` = 1 for `E`); leading spaces stay.
  - `=`, `<>`, `<`, `>`, `<=`, `>=`, `IN`, `BETWEEN` ignore trailing spaces; `LIKE` does not.
  - `NOT IN` / `NOT LIKE` / `NOT (...)` leave out rows where the column is blank (NULL).
  - An empty memo is NULL.
  Applies to SELECT and to the WHERE / SET of UPDATE and DELETE. Index (.NTX) keys and stored bytes are not
  affected.

---

## [1.2.3] - 2026-11-10

### Reverted
- The 1.2.2 change "text comparisons ignore trailing spaces" is removed. Comparisons are again exact
  (space- and case-sensitive on the value as stored): a CHAR(10) field holding `E` + 9 spaces does not
  equal `'E'`; use `TRIM(col) = 'E'`. The 1.2.1 fix (`UPDATE t SET t.col = ...`) is kept.
- Background (measured on SG20 MASTER, Microsoft dBase ODBC driver): Jet does not compare padded
  values specially - it returns CHAR fields with trailing spaces already removed (`LEN(LF_NO)` = 1,
  `LF_NO & '|'` = `E|`), which is why `LF_NO = 'E'` matches there. This driver returns the field
  exactly as stored (10 characters).

---

## [1.2.2] - 2026-10-26 (comparison change reverted in 1.2.3)

### Fixed
- Text comparisons now ignore TRAILING spaces, as the dBASE ODBC (Jet) engine does (SQL "pad space" rule
  for CHAR). `WHERE UCASE(LF_NO) IN ('E','I1','K3')` against a CHAR(10) LF_NO matched 0 rows instead of
  Jet's 4, and `<>` kept padded rows Jet excludes. Applies to `=`, `<>`, `<`, `>`, `<=`, `>=`, `IN` and
  parameters. Leading spaces and letter case are still significant, exactly as in Jet. Verified against Jet
  on SG20 MASTER (all probes equal); sales-register and TRAN/LOTE comparisons still identical to Jet.
- Note: this replaces the earlier (June 2026) "space-sensitive" rule; queries that used `TRIM(col)=...`
  still work unchanged.

---

## [1.2.1] - 2026-10-26

### Fixed
- `UPDATE SALES SET SALES.V_TYPE='LC', ...` failed with "Unknown column in SET: SALES.V_TYPE". A SET
  target may now be qualified with the updated table's name (also `[SALES].[V_TYPE]`), as MS Jet allows;
  a qualifier naming a different table is still rejected. Verified against Jet on a copy of jt26:
  same update count, byte-identical SALES.DBF.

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
