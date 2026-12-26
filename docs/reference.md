---
title: DBF JDBC driver reference - SQL, connection options, NTX indexes, locking
description: Reference for MetroDBFDriver, the pure-Java JDBC driver for DBF files. Connection URL options, SQL syntax, functions, data types, Clipper NTX indexes, transactions and locking.
---

# MetroDBFDriver reference

[Home](./) · [Replace the JDBC-ODBC bridge](replace-jdbc-odbc-bridge.html) · [GitHub](https://github.com/hemantParihar/MetroDBFDriver)

* TOC
{:toc}

## Supported xBase / DBF formats

| Format | Read | Write | Memo file | Notes |
|---|:---:|:---:|---|---|
| dBASE III / III+ | ✅ | ✅ | `.DBT` | Default write format |
| dBASE IV | ✅ | ➖ | `.DBT` | Read; written as dBASE III |
| dBASE 5 | ✅ | ➖ | `.DBT` | Read |
| FoxPro 2.x / Visual FoxPro | ✅ | ➖ | `.FPT` | Read; FoxPro memo supported |
| Clipper 5 | ✅ | ➖ | `.DBT` | Read (2-byte header terminator detected) |
| Clipper index `.NTX` | ✅ | ✅* | — | Seek + maintain (opt-in, see below) |

\* `.NTX` write/maintenance is **opt-in** (`indexWrite=on`) and only touches indexes the driver can reproduce byte-for-byte and verify.

**Field types**: `C` character, `N` numeric, `F` float, `D` date, `L` logical, `M` memo, `I` integer, plus `B`/`G`/`O`/`P` where present (version-dependent). A `NUMERIC(n,0)` field reads as an `Integer` (`Long` only when the value does not fit); `NUMERIC(n,d>0)` reads as a `Double`.

> **Not supported:** dBASE 7 / Visual FoxPro auto-increment & special column types, `.CDX`/`.MDX`/`.NDX` index formats (only Clipper `.NTX` is implemented).

## Connection URL & options

```
jdbc:dbf:<folder>[;key=value;key=value...]
```

Options can also be passed via a `java.util.Properties` argument.

| Option | Default | Meaning |
|---|---|---|
| `charset` | `UTF-8` | Character set used to decode/encode text fields (e.g. `Cp437`, `Cp850`, `Cp1252`, `ISO-8859-1`). An unknown name is rejected at connect time. |
| `lockScheme` | `clipper` | How writes lock: `clipper` (DBFNTX byte-range locks, coordinates with Clipper/Harbour apps), `clipper2` (ntxlock2 large-file offsets) or `sidecar` (private `.lck` file, driver-only). |
| `lockTimeout` | `10000` | Milliseconds a write waits for a record/table locked by another program before failing with `SQLTimeoutException` (SQLState `HYT00`). `-1` = wait forever, `0` = don't wait. |
| `journal` | `on` | Crash protection of manual transactions. `on` = an interrupted transaction is undone, also after a power cut. `fast` = after a killed program, but not after a power cut; a little quicker for transactions with many `UPDATE` or `DELETE` statements. `off` = no protection. |
| `matchJet` | `false` | `true` = text behaves as in the Microsoft dBase ODBC (Jet) driver: CHAR values without trailing spaces, comparisons ignore trailing spaces, `NOT IN` skips blank rows. `false` = values exactly as stored. |
| `indexRead` | `off` | When `on`, eligible queries seek a matching `.NTX` index instead of scanning. |
| `indexWrite` | `off` | When `on`, `INSERT`/`UPDATE`/`DELETE` keep matching `.NTX` indexes up to date. |
| `index` | — | Shortcut: `index=on` enables index reads; `index=off` disables both. |

```java
// Fast indexed lookups, leave indexes read-only
DriverManager.getConnection("jdbc:dbf:C:/data;indexRead=on");

// Indexed lookups and keep indexes in sync on writes
DriverManager.getConnection("jdbc:dbf:C:/data;indexRead=on;indexWrite=on");
```

## SQL reference

### SELECT

```sql
SELECT [DISTINCT] [TOP n] <select-list>
FROM   <table> [alias] [ {INNER|LEFT} JOIN <table> [alias] ON <a.col = b.col> ... ]
[WHERE  <condition>]
[GROUP BY <cols>]
[HAVING <condition>]
[ORDER BY <expr> [ASC|DESC] ...]
[LIMIT n]
```

- `SELECT *`, qualified columns (`M.CUST_DESC`), expressions and constants (`0 AS x`, `'' AS y`, `null AS z`).
- `RECNO()` pseudo-column (1-based record number).
- `TOP n` and `LIMIT n` (`TOP n PERCENT` is rejected). `DISTINCT` works in the outer query, not in a derived table.
- JDBC escapes: `{d '2025-04-01'}`, `{t ...}`, `{ts ...}`, `{fn UCASE(x)}`, `{oj ...}`.
- `ORDER BY` on columns, expressions, or aggregate functions (incl. non-selected columns).
- Joins must use a single equi-join condition in `ON` (put any extra conditions in `WHERE`).

### DDL & DML

```sql
CREATE TABLE t (ID NUMERIC(6), NAME CHAR(30), BAL NUMERIC(12,2), DOB DATE, NOTE MEMO);
DROP TABLE t;
ALTER TABLE t ADD COLUMN EMAIL CHAR(40);
ALTER TABLE t DROP COLUMN EMAIL;
ALTER TABLE t RENAME COLUMN NAME TO FULLNAME;
ALTER TABLE t RENAME TO customers;

INSERT INTO t (ID, NAME) VALUES (1, 'Alice');
UPDATE t SET NAME = 'Bob' WHERE ID = 1;
DELETE FROM t WHERE ID = 1;     -- soft delete (xBase deleted flag)
```

`PreparedStatement` is supported, including batched inserts:

```java
try (PreparedStatement ps = conn.prepareStatement(
         "INSERT INTO t (ID, NAME) VALUES (?, ?)")) {
    for (...) { ps.setInt(1, id); ps.setString(2, name); ps.addBatch(); }
    ps.executeBatch();
}
```

### Data types (CREATE TABLE)

| SQL keyword(s) | DBF type | Notes |
|---|---|---|
| `CHAR`, `CHARACTER`, `VARCHAR` | `C` | length 1–254 |
| `NUMERIC`, `DECIMAL`, `NUMBER` | `N` | `NUMERIC(p[,s])` |
| `INT`, `INTEGER`, `SMALLINT`, `BIGINT` | `N` | integer (scale 0) |
| `DOUBLE`, `FLOAT`, `REAL` | `N` | scale 5 |
| `DATE` | `D` | 8 bytes |
| `BOOLEAN`, `LOGICAL`, `BIT` | `L` | 1 byte |
| `MEMO`, `TEXT`, `CLOB`, `LONGVARCHAR` | `M` | creates a `.DBT` |

Tables are written in **dBASE III+** format. Column names follow xBase rules (≤ 10 chars, letter first).

### Functions

**String:** `UPPER`/`UCASE`, `LOWER`/`LCASE`, `TRIM`/`ALLTRIM`, `LTRIM`, `RTRIM`, `LEN`/`LENGTH`, `CHAR_LENGTH`/`CHARACTER_LENGTH`, `OCTET_LENGTH`, `LEFT`, `RIGHT`, `SUBSTR`/`SUBSTRING`, `CONCAT`, `REPLACE`, `LPAD`, `RPAD`, `REPEAT`, `SPACE`, `REVERSE`, `ASCII`, `CHR`/`CHAR`, `INITCAP`, `LOCATE(sub,str[,start])`, `INSTR(str,sub)`, `POSITION(sub,str)`, `STR`, `VAL`

The trim functions remove spaces only; a Tab or Enter stays (as in Jet).

**Numeric:** `ABS`, `ROUND`, `INT`, `MOD`, `CEIL`/`CEILING`, `FLOOR`, `POWER`/`POW`, `SQRT`, `EXP`, `LN`, `LOG`, `LOG10`, `SIGN`, `TRUNC`/`TRUNCATE`, `PI`, `RAND`/`RANDOM`

**Date/time:** `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE`, `SECOND`, `CURRENT_DATE`, `CURRENT_TIME`, `CURRENT_TIMESTAMP`, `NOW`, `DATEDIFF(d1,d2)`, `DATEADD(date,days)`, `DAYOFWEEK`, `DAYOFYEAR`, `QUARTER`, `WEEK`, `LAST_DAY`, `MONTHNAME`, `DAYNAME`, `TO_DATE`

**Conditional / null:** `ISNULL`, `ISBLANK`, `NVL`, `NVL2`, `COALESCE`, `NULLIF`, `IIF`, `DECODE`, `GREATEST`, `LEAST`

**Aggregate:** `COUNT`, `SUM`, `AVG`, `MIN`, `MAX`

**Special grammar:**

```sql
CAST(expr AS INTEGER|NUMERIC(p,s)|CHAR|DATE|...)
EXTRACT(YEAR|MONTH|DAY|QUARTER|... FROM d)
CASE WHEN cond THEN r [WHEN ...] [ELSE e] END      -- searched
CASE x WHEN v THEN r [WHEN ...] [ELSE e] END        -- simple
```

`CURRENT_DATE`, `CURRENT_TIME`, `CURRENT_TIMESTAMP` may be used with or without parentheses.

**Arithmetic is type-preserving:** `int + int = int`, `int + double = double`, `SUM(int) = int`, `AVG(int) = int`, `SUM(double)`/`AVG(double) = double` — so an integer value comes back as `11455`, not `11455.0`.

### Operators & literals

- Comparison: `=`, `<>` / `!=`, `<`, `<=`, `>`, `>=`
- Logical: `AND`, `OR`, `NOT`
- `LIKE` (`%`, `_`), `IN (...)`, `BETWEEN`, `IS [NOT] NULL`
- String concatenation with `+` (when either side is non-numeric)
- Date literals MS-Access style: `#2025-04-01#` or `#04/01/2025#`
- String literals in single quotes: `'X'`; write a quote inside as `''`. A backslash is an ordinary character (`'C:\DATA'`).
- `TRUE` / `FALSE`

## Indexes (Clipper .NTX)

The driver can read and maintain **Clipper `.NTX`** B-tree indexes that sit alongside your `.dbf`.

- **Reads** (`indexRead=on`): when a query's `WHERE` matches an index's leading key columns (equality and/or a prefix `LIKE 'abc%'`), the driver **seeks** the index instead of scanning. If the query also has `ORDER BY` on the indexed column and `TOP n`, it streams just the first *n* rows in index order — so type-ahead lookups stay fast even for broad prefixes.
- **Writes** (`indexWrite=on`): `INSERT`/`UPDATE`/`DELETE` incrementally update every index the driver can safely maintain; an index it can't reproduce is left untouched, so REINDEX it in your xBase program. The driver compares the first 256 entries with the table before it trusts an index.
- **Introspection**: `DatabaseMetaData.getIndexInfo(...)` lists each table's indexes, their columns and key expressions.

**Creating and rebuilding indexes** (since 1.5.0):

```sql
CREATE INDEX PARTY1 ON PARTY (NAME);                         -- key: NAME
CREATE INDEX PARTY2 ON PARTY (CITY, ID);                     -- key: CITY+STR(ID,6)
CREATE INDEX PARTY3 ON PARTY (UPPER(NAME)+STR(RECNO(),9));   -- a Clipper key, stored as written
REINDEX PARTY;                                               -- rebuild all indexes of the table
REINDEX INDEX PARTY1 ON PARTY;                               -- rebuild one
DROP INDEX PARTY1;
```

- The index is the file `PARTY1.ntx` in the data folder. Start the name with the table's name; `REINDEX` uses it to tell apart tables with the same columns.
- Column types: character, numeric and date. `UNIQUE` and `DESC` are not supported.
- `CREATE INDEX` waits for other programs' locks on the table. `REINDEX` also needs the index files closed in every other program; otherwise it fails and leaves them as they were.
- A Clipper or Harbour program only updates the indexes it opens itself. If one changes the table without opening your index, run `REINDEX`.

Index usage is **automatic** — you never name an index in SQL. The driver picks the most selective applicable index, and falls back to a full scan when none applies.

```java
// See which indexes exist for a table
ResultSet ix = conn.getMetaData().getIndexInfo(null, null, "MASTER", false, true);
```

## Transactions & concurrency

```java
conn.setAutoCommit(false);
try (Statement st = conn.createStatement()) {
    st.executeUpdate("UPDATE accounts SET bal = bal - 100 WHERE id = 1");
    st.executeUpdate("UPDATE accounts SET bal = bal + 100 WHERE id = 2");
    conn.commit();      // persist; updates any maintained indexes
} catch (SQLException e) {
    conn.rollback();    // undo every change
}
```

- **Rollback** uses an undo log (no whole-file copy): it restores overwritten records and removes appended rows.
- **Crash protection**: if the program is killed or the power fails before `commit()`, the changes are undone the next time a program connects to the folder with this driver, or starts a transaction there.
  - From its first transaction until it is closed, a connection keeps a file `dbfjdbc-….journal` with the undo data in the folder. Do not delete it: without it the changes cannot be undone.
  - Records that another program has changed since the crash are left as they are. `Connection.getWarnings()` says what was undone and what was not.
  - If another program is using a table, the undo waits up to 2 seconds and is tried again later. Until then the unfinished changes are visible.
- **New rows wait in memory**: rows added in a transaction are written at `commit()`, or earlier when a statement of the same connection names their table or they reach 4 MB. Your own connection always sees them; other programs may not see them before `commit()`. If writing them fails, the later statement or `commit()` reports the error.
- **Record-level locking, the Clipper way** (default `lockScheme=clipper`, same offsets as Harbour's `hb_dbfRawLock`):

  | Statement | Lock taken on the `.dbf` | Who it waits for |
  |---|---|---|
  | `INSERT` | APPEND lock (header byte) + the new record slots | another program appending, or holding `FLOCK()` |
  | `UPDATE` / `DELETE` | `RLOCK` on exactly the records being changed | a program editing **those** records, or holding `FLOCK()` |
  | manual transaction | whole-table lock until `commit()`/`rollback()` | anyone writing that table |

  UPDATE/DELETE first find the matching records, lock them, then **re-read each record under the lock and re-check the WHERE**, so a change made by another user in between is never overwritten blindly. A user editing one voucher in another program does not block writes to any other record.
- **No hangs**: a lock that isn't granted within `lockTimeout` (default 10 s) fails the statement with `SQLTimeoutException` / SQLState `HYT00` and changes nothing.
- **Byte-exact updates**: `UPDATE` rewrites only the bytes of the `SET` columns; every other field (memo pointers, logicals, text in any code page, bytes the driver doesn't model) is left exactly as stored. `INSERT` updates only the record count/date in the header — field descriptors written by Clipper/FoxPro are never re-serialized.
- The `Connection` object itself is thread-safe; `Connection.close()` closes every open statement and result set (releasing file handles, which on Windows would otherwise block another program's `PACK`/`REINDEX`).

> Isolation level is **read-uncommitted**: locks prevent lost updates and corruption, not dirty reads.

## JDBC support

- A **Type 4 (pure-Java) JDBC driver**: 100% Java, direct file access, no native code / ODBC / middleware.
- `Driver`, `Connection`, `Statement`, `PreparedStatement`, `ResultSet`, `ResultSetMetaData`, `DatabaseMetaData`.
- `getGeneratedKeys()` returns the new RECNO(s).
- `Statement.cancel()` and `setQueryTimeout()` stop a running scan; `Connection.setReadOnly(true)` refuses writes.
- Errors carry standard SQLStates: `42000` syntax, `42S02` missing table, `42S22` unknown column, `21S01` wrong number of values, `22018`/`22003`/`22007` bad number / out of range / bad date, `HYT00` timeout, `HY008` cancelled, `25006` read-only, `40000` rollback incomplete, `58030` file error.
- Text cut to the field width, or characters the charset cannot store, are reported as a `SQLWarning` (`01004`).
- Type mapping: DBF `C → CHAR`, `N/F → NUMERIC`, `D → DATE`, `L → BOOLEAN`, `M → LONGVARCHAR` (type name `MEMO`) — single source of truth in `com.dbf.jdbc.storage.DbfType`. Integer column values come back from `getObject()` as `java.lang.Integer` (decimals as `Double`), matching typical JDBC/Jet apps.
- `jdbcCompliant()` returns `false` — this is a focused driver for xBase files, not a full SQL-92/JDBC-compliance implementation.

## Multi-user / LAN (shared folder)

Two or more computers can share the same `.dbf` folder over a Windows/SMB network share (`\\server\share\data` or a mapped drive) — the classic xBase multi-user setup:

```java
// each client points at the shared folder; indexRead=on keeps LAN traffic tiny
Connection c = DriverManager.getConnection("jdbc:dbf://server/share/data;indexRead=on");
```

Every write takes **Clipper-compatible byte-range OS locks** on the `.dbf` (the same offsets the DBFNTX RDD uses — record locks for UPDATE/DELETE, the append lock for INSERT), and SMB propagates those locks to the file server. So two machines' writes to the same record mutually exclude each other, writes to different records run concurrently, and both coordinate safely with a **live Clipper / Harbour application** editing the same tables. Enable `indexRead=on` so selective queries seek the `.NTX` and pull kilobytes over the wire instead of scanning the whole file.

The locking is tested with several programs on one PC. Test it on your own network, on a copy of the data, before you rely on it.

## Limitations

- Writes are emitted in **dBASE III+** format (reads cover more versions).
- Only **Clipper `.NTX`** indexes are supported (not `.CDX`/`.MDX`/`.NDX`).
- Join `ON` must be a single equi-join (put extra conditions in `WHERE`).
- Isolation is **read-uncommitted**; no savepoints.
- `CREATE`/`DROP`/`ALTER` wait for other programs' locks but are not transactional (no rollback).
- Result sets are forward-only and read-only.
- Crash protection covers manual transactions. A single auto-commit statement that changes many records can be left half done if the program is killed while it runs.
- Only `commit()` of a manual transaction forces data to disk (fsync); auto-commit writes rely on the operating system's cache.
- Not implemented: window/OLAP functions, CTEs (`WITH`), `MERGE`, `POSITION(sub IN str)` infix form, `SUBSTRING(x FROM a FOR b)`, `OVERLAY`, `TRIM(LEADING/TRAILING ... FROM ...)`.

