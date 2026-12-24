# MetroDBFDriver — Pure-Java JDBC Driver for DBF / dBASE / FoxPro / Clipper (xBase) files

> **A pure-Java, zero-dependency JDBC driver that reads *and writes* `.dbf` database files with standard SQL.** Supports dBASE III/IV/5, FoxPro / Visual FoxPro and Clipper xBase tables, Clipper `.NTX` indexes, memo fields (`.DBT`/`.FPT`), joins, aggregates, a large function library, transactions with rollback, and **multi-user (LAN/SMB) safe writes** — a fast, modern, drop-in **replacement for the removed JDBC-ODBC bridge and the Microsoft dBASE ODBC driver**.

No native libraries, no ODBC, no DSN, no server — just point a JDBC URL at a folder of `.dbf` files, on any modern JDK.

<sub>**Topics:** DBF JDBC driver · dBASE JDBC driver · FoxPro JDBC · Clipper JDBC · xBase Java library · read/write .dbf in Java · `jdbc:dbf:` · NTX index in Java · JDBC-ODBC bridge alternative · `sun.jdbc.odbc.JdbcOdbcDriver` replacement · Microsoft dBase Driver (*.dbf) replacement · multi-user dBASE over LAN</sub>

```java
Class.forName("com.dbf.jdbc.DBFDriver");
try (Connection c = DriverManager.getConnection("jdbc:dbf:C:/data");
     Statement st = c.createStatement();
     ResultSet rs = st.executeQuery(
         "SELECT TOP 25 C_HEAD, CUST_DESC FROM MASTER " +
         "WHERE L_FLAG = 'X' AND UCASE(CUST_DESC) LIKE 'CA%' " +
         "ORDER BY UCASE(CUST_DESC)")) {
    while (rs.next()) {
        System.out.println(rs.getInt("C_HEAD") + "  " + rs.getString("CUST_DESC"));
    }
}
```

---

## Table of contents

- [Features](#features)
- [Replacing the JDBC-ODBC bridge / Microsoft dBASE ODBC driver](#replacing-the-jdbc-odbc-bridge--microsoft-dbase-odbc-driver)
- [Supported xBase / DBF formats](#supported-xbase--dbf-formats)
- [Getting started](#getting-started)
- [Connection URL & options](#connection-url--options)
- [SQL reference](#sql-reference)
  - [SELECT](#select)
  - [DDL & DML](#ddl--dml)
  - [Data types](#data-types-create-table)
  - [Functions](#functions)
  - [Operators & literals](#operators--literals)
- [Indexes (Clipper .NTX)](#indexes-clipper-ntx)
- [Transactions & concurrency](#transactions--concurrency)
- [JDBC support](#jdbc-support)
- [Multi-user / LAN (shared folder)](#multi-user--lan-shared-folder)
- [FAQ](#faq)
- [Limitations](#limitations)
- [Building](#building)
- [Credits & license](#credits--license)

---

## Features

- **Type 4 (pure-Java, "thin") JDBC driver** — single jar, zero dependencies, no native code, no ODBC, no middleware; reads/writes the `.dbf` bytes directly. Works anywhere a JDBC `DriverManager` does.
- **SQL query engine**: `SELECT` with `WHERE`, `GROUP BY`, `HAVING`, `ORDER BY`, `TOP n` / `LIMIT n`, joins (`INNER` / `LEFT`), table aliases and self-joins.
- **Aggregates** (`COUNT`, `SUM`, `AVG`, `MIN`, `MAX`) over columns *and* expressions, including aggregates over joined tables.
- **Large, SQL:2003-aligned function library** — string, numeric, date/time and conditional functions, plus `CAST`, `EXTRACT` and `CASE WHEN`.
- **DML**: `INSERT`, `UPDATE`, `DELETE`, batched `PreparedStatement` inserts, `getGeneratedKeys()` (returns RECNO).
- **DDL**: `CREATE TABLE`, `DROP TABLE`, `ALTER TABLE ADD/DROP/RENAME COLUMN/RENAME TO`.
- **Memory-safe execution**: external merge-sort (spills to disk) for `ORDER BY` and a partitioned hash join for joins — handles datasets larger than the heap.
- **Clipper `.NTX` index support**: automatic index seeks for fast lookups, plus optional index maintenance on writes (opt-in).
- **Transactions**: real `commit()` / `rollback()` via an undo log.
- **Concurrency**: cross-process exclusive write locking so multiple users can write safely.
- **Memo fields**: reads/writes `.DBT` (dBASE III/IV) and `.FPT` (FoxPro) memo files.
- **Quoted identifiers**: `` `name` `` (MySQL-style) and `[name]` (MS-Access/SQL-Server-style).

---

## Replacing the JDBC-ODBC bridge / Microsoft dBASE ODBC driver

Reading `.dbf` files from Java used to mean the **JDBC-ODBC bridge** with the **Microsoft dBase ODBC driver**:

```java
// OLD — removed from the JDK in Java 8, and 32-bit / slow:
Class.forName("sun.jdbc.odbc.JdbcOdbcDriver");
Connection c = DriverManager.getConnection(
    "jdbc:odbc:Driver={Microsoft dBase Driver (*.dbf)};DBQ=C:/data");
```

The bridge (`sun.jdbc.odbc.JdbcOdbcDriver`) was **removed in Java 8**, the Microsoft dBASE ODBC driver is **32-bit only** and needs an ODBC DSN, and it's slow. MetroDBFDriver is a pure-Java drop-in replacement — **any JDK, no ODBC, no DSN**, the same SQL, and much faster:

```java
// NEW — pure Java, any modern JDK, no ODBC:
Connection c = DriverManager.getConnection("jdbc:dbf:C:/data;charset=Cp1252");
```

In head-to-head benchmarks against the Microsoft dBASE ODBC driver (via the JDBC-ODBC bridge on JDK 7) it was dramatically faster on writes and reads while returning identical results:

| Operation (20k rows) | JDBC-ODBC (Microsoft dBASE) | MetroDBFDriver |
|---|---:|---:|
| Batch `INSERT` | ~35,700 ms | **~90 ms** (~400× faster) |
| Full table scan | ~440 ms | **~35 ms** (~12× faster) |
| Report join query | ~50 ms | **~45–50 ms** (parity) |

*(Your numbers will vary with hardware and data; the point is that it removes the ODBC bottleneck entirely.)*

---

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

**Field types**: `C` character, `N` numeric, `F` float, `D` date, `L` logical, `M` memo, `I` integer, plus `B`/`G`/`O`/`P` where present (version-dependent). A `NUMERIC(n,0)` field reads as an integer (`Long`); `NUMERIC(n,d>0)` reads as a `Double`.

> **Not supported:** dBASE 7 / Visual FoxPro auto-increment & special column types, `.CDX`/`.MDX`/`.NDX` index formats (only Clipper `.NTX` is implemented).

---

## Getting started

1. Add the driver jar (`dbf-jdbc-driver-1.4.0.jar`) to your classpath.
2. The driver auto-registers via `META-INF/services/java.sql.Driver`. (`Class.forName("com.dbf.jdbc.DBFDriver")` also works.)
3. Connect to the **folder** that contains your `.dbf` files. Each `.dbf` is one table (the table name is the file name without extension, case-insensitive).

```java
String url = "jdbc:dbf:/path/to/folder";        // Linux/macOS
String url = "jdbc:dbf:C:/accounts/data";        // Windows
Connection conn = DriverManager.getConnection(url);
```

Requires Java 8+ (developed and tested on a modern JDK).

---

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

---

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

---

## Indexes (Clipper .NTX)

The driver can read and maintain **Clipper `.NTX`** B-tree indexes that sit alongside your `.dbf`.

- **Reads** (`indexRead=on`): when a query's `WHERE` matches an index's leading key columns (equality and/or a prefix `LIKE 'abc%'`), the driver **seeks** the index instead of scanning. If the query also has `ORDER BY` on the indexed column and `TOP n`, it streams just the first *n* rows in index order — so type-ahead lookups stay fast even for broad prefixes.
- **Writes** (`indexWrite=on`): `INSERT`/`UPDATE`/`DELETE` incrementally update every index the driver can safely maintain; anything it can't reproduce/verify is left untouched (never corrupted).
- **Introspection**: `DatabaseMetaData.getIndexInfo(...)` lists each table's indexes, their columns and key expressions.

Index usage is **automatic** — you never name an index in SQL. The driver picks the most selective applicable index, and falls back to a full scan when none applies.

```java
// See which indexes exist for a table
ResultSet ix = conn.getMetaData().getIndexInfo(null, null, "MASTER", false, true);
```

---

## Transactions & concurrency

```java
conn.setAutoCommit(false);
try (Statement st = conn.createStatement()) {
    st.executeUpdate("UPDATE accounts SET bal = bal - 100 WHERE id = 1");
    st.executeUpdate("UPDATE accounts SET bal = bal + 100 WHERE id = 2");
    conn.commit();      // persist; rebuilds any maintained indexes
} catch (SQLException e) {
    conn.rollback();    // undo every change
}
```

- **Rollback** uses an undo log (no whole-file copy): it restores overwritten records and removes appended rows.
- **Record-level locking, the Clipper way** (default `lockScheme=clipper`, same offsets as Harbour's `hb_dbfRawLock`):

  | Statement | Lock taken on the `.dbf` | Who it waits for |
  |---|---|---|
  | `INSERT` | APPEND lock (header byte) + the new record slots | another program appending, or holding `FLOCK()` |
  | `UPDATE` / `DELETE` | `RLOCK` on exactly the records being changed | a program editing **those** records, or holding `FLOCK()` |
  | manual transaction | whole-table lock until `commit()`/`rollback()` | anyone writing that table |

  UPDATE/DELETE first find the matching records, lock them, then **re-read each record under the lock and re-check the WHERE**, so a change made by another user in between is never overwritten blindly. A user sitting on a METRO edit screen for one voucher does not block writes to any other record.
- **No hangs**: a lock that isn't granted within `lockTimeout` (default 10 s) fails the statement with `SQLTimeoutException` / SQLState `HYT00` and changes nothing.
- **Byte-exact updates**: `UPDATE` rewrites only the bytes of the `SET` columns; every other field (memo pointers, logicals, text in any code page, bytes the driver doesn't model) is left exactly as stored. `INSERT` updates only the record count/date in the header — field descriptors written by Clipper/FoxPro are never re-serialized.
- The `Connection` object itself is thread-safe; `Connection.close()` closes every open statement and result set (releasing file handles, which on Windows would otherwise block another program's `PACK`/`REINDEX`).

> Isolation level is **read-uncommitted**: locks prevent lost updates and corruption, not dirty reads.

---

## JDBC support

- A **Type 4 (pure-Java) JDBC driver**: 100% Java, direct file access, no native code / ODBC / middleware.
- `Driver`, `Connection`, `Statement`, `PreparedStatement`, `ResultSet`, `ResultSetMetaData`, `DatabaseMetaData`.
- `getGeneratedKeys()` returns the new RECNO(s).
- `Statement.cancel()` and `setQueryTimeout()` stop a running scan; `Connection.setReadOnly(true)` refuses writes.
- Errors carry standard SQLStates: `42000` syntax, `42S02` missing table, `42S22` unknown column, `21S01` wrong number of values, `22018`/`22003`/`22007` bad number / out of range / bad date, `HYT00` timeout, `HY008` cancelled, `25006` read-only, `40000` rollback incomplete, `58030` file error.
- Text cut to the field width, or characters the charset cannot store, are reported as a `SQLWarning` (`01004`).
- Type mapping: DBF `C → CHAR`, `N/F → NUMERIC`, `D → DATE`, `L → BOOLEAN`, `M → LONGVARCHAR` (type name `MEMO`) — single source of truth in `com.dbf.jdbc.storage.DbfType`. Integer column values come back from `getObject()` as `java.lang.Integer` (decimals as `Double`), matching typical JDBC/Jet apps.
- `jdbcCompliant()` returns `false` — this is a focused driver for xBase files, not a full SQL-92/JDBC-compliance implementation.

---

## Multi-user / LAN (shared folder)

Two or more computers can share the same `.dbf` folder over a Windows/SMB network share (`\\server\METRO\data` or a mapped drive) — the classic xBase multi-user setup:

```java
// each client points at the shared folder; indexRead=on keeps LAN traffic tiny
Connection c = DriverManager.getConnection("jdbc:dbf://server/METRO/data;indexRead=on");
```

Every write takes **Clipper-compatible byte-range OS locks** on the `.dbf` (the same offsets the DBFNTX RDD uses — record locks for UPDATE/DELETE, the append lock for INSERT), and SMB propagates those locks to the file server. So two machines' writes to the same record mutually exclude each other, writes to different records run concurrently, and both coordinate safely with a **live Clipper / Harbour application** editing the same tables. Enable `indexRead=on` so selective queries seek the `.NTX` and pull kilobytes over the wire instead of scanning the whole file.

---

## FAQ

**What is MetroDBFDriver?**
A pure-Java JDBC driver for reading and writing DBF (dBASE / FoxPro / Clipper xBase) files with SQL. No ODBC, no native code, no server — one small jar.

**How do I read a `.dbf` file in Java?**
Add the jar to your classpath and connect to the folder that holds the files:
```java
Connection c = DriverManager.getConnection("jdbc:dbf:/path/to/folder");
ResultSet rs = c.createStatement().executeQuery("SELECT * FROM MYTABLE");
```
Each `.dbf` in the folder is a table (file name without the extension).

**Can it replace the JDBC-ODBC bridge / `sun.jdbc.odbc.JdbcOdbcDriver` for dBASE?**
Yes — it's a modern, pure-Java replacement for the bridge + the `Microsoft dBase Driver (*.dbf)` ODBC driver. Works on any JDK (the bridge was removed in Java 8), needs no ODBC DSN, and is much faster. See [Replacing the JDBC-ODBC bridge](#replacing-the-jdbc-odbc-bridge--microsoft-dbase-odbc-driver).

**Which DBF / xBase formats are supported?**
Reads dBASE III/IV/5, FoxPro / Visual FoxPro and Clipper; writes dBASE III+. Memo files `.DBT` (dBASE) and `.FPT` (FoxPro). Clipper `.NTX` index read + optional maintain.

**Does it support SQL joins, `GROUP BY`, and functions?**
Yes — `INNER`/`LEFT` joins, `GROUP BY`/`HAVING`, `ORDER BY`, `TOP`/`LIMIT`, aggregates over joins, and a large SQL:2003-aligned function library (`CAST`, `EXTRACT`, `CASE`, string/date/numeric functions).

**Can multiple users use it over a network at the same time?**
Yes — see [Multi-user / LAN](#multi-user--lan-shared-folder). Writes use Clipper-style file locks that work across machines over SMB.

**Does it need the Visual FoxPro OLE DB provider or the Advantage/`ADS` driver?**
No. It talks directly to the `.dbf`/`.dbt`/`.fpt`/`.ntx` bytes.

**What database URL does it use?**
`jdbc:dbf:<folder>` — for example `jdbc:dbf:C:/accounts/data` or `jdbc:dbf://server/share/data`.

**Is it free / what license?**
Free and open source under the **Apache License 2.0**.

---

## Limitations

- Writes are emitted in **dBASE III+** format (reads cover more versions).
- Only **Clipper `.NTX`** indexes are supported (not `.CDX`/`.MDX`/`.NDX`).
- Join `ON` must be a single equi-join (put extra conditions in `WHERE`).
- Isolation is **read-uncommitted**; no savepoints.
- `CREATE`/`DROP`/`ALTER` wait for other programs' locks but are not transactional (no rollback).
- Result sets are forward-only and read-only.
- Only `commit()` of a manual transaction forces data to disk (fsync); auto-commit writes rely on the operating system's cache.
- Not implemented: window/OLAP functions, CTEs (`WITH`), `MERGE`, `POSITION(sub IN str)` infix form, `SUBSTRING(x FROM a FOR b)`, `OVERLAY`, `TRIM(LEADING/TRAILING ... FROM ...)`.

---

## Building

This is an Eclipse Java project. To build the jar from the command line:

```bash
# compile
javac -d build/classes -encoding UTF-8 $(find src -name '*.java')

# package
jar --create --file dbf-jdbc-driver-1.4.0.jar -C build/classes .
```

The `META-INF/services/java.sql.Driver` service file registers the driver automatically.

---

## Credits & license



Released under the **Apache License 2.0** (see `LICENSE`).
