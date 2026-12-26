---
title: Developer guide
description: How the MetroDBFDriver source code is organised, how a query and a write run, how to add features, and what to improve next.
---

# Developer guide

For anyone who wants to read, fix or extend the driver. For using it, see the [reference](reference.html).

1. [Start here](#1-start-here)
2. [Package map](#2-package-map)
3. [How a SELECT runs](#3-how-a-select-runs)
4. [How a write runs](#4-how-a-write-runs)
5. [Locks and transactions](#5-locks-and-transactions)
6. [NTX indexes](#6-ntx-indexes)
7. [Rules you must not break](#7-rules-you-must-not-break)
8. [How to add things](#8-how-to-add-things)
9. [Testing and debugging](#9-testing-and-debugging)
10. [What to improve next](#10-what-to-improve-next)

## 1. Start here

You need a JDK 9 or later to build. The code itself must stay Java 8 compatible and has no dependencies. In Git Bash, Linux or macOS:

```bash
javac --release 8 -encoding UTF-8 -d build/classes $(find src -name '*.java')
mkdir -p build/classes/META-INF/services
cp src/META-INF/services/java.sql.Driver build/classes/META-INF/services/
jar --create --file build/dbf-jdbc-driver-dev.jar -C build/classes .
```

Read these classes first, in this order. They show most of the design:

1. `DBFDriver.connect`: reads the URL and its options.
2. `DBFStatement.executeQuery` and `dispatchUpdate`: where every SQL statement starts.
3. `engine/QueryPlanner.buildResultSet`: decides how a SELECT runs.
4. `engine/operator/RowStream`: the interface that all query steps share.
5. `dml/UpdateExecutor`: the safest pattern for changing data.

## 2. Package map

All packages are under `com.dbf.jdbc`. Only the classes in the top package are for users of the driver.

| Package | What it does | Main classes |
|---|---|---|
| (top) | The JDBC classes | `DBFDriver`, `DBFConnection`, `DBFStatement`, `DBFPreparedStatement`, `DBFResultSet` |
| `sql.parser` | SQL text to tokens to a tree | `Lexer`, `Parser`, `ParameterBinding` |
| `sql.ast` | The tree of a SELECT or an expression | `SelectNode`, `ExpressionNode`, `JoinNode` |
| `sql` | Text helpers for INSERT, UPDATE, DELETE and DDL | `SqlText`, `SqlLiterals`, `JdbcEscapes` |
| `engine` | Plans and runs SELECT | `QueryPlanner`, `AggregateQueryExecutor` |
| `engine.operator` | The steps of a query | scan, filter, join, sort, limit, projection |
| `engine.expr` | Calculates expressions for a row | `RowExpressionEvaluator`, `ExpressionTypes`, `FilterEngine` |
| `engine.function` | SQL functions such as `UPPER` | `FunctionLibrary`, `StringFunctions` |
| `dml` | INSERT, UPDATE, DELETE | `InsertExecutor`, `UpdateExecutor`, `UpdateJoinExecutor`, `DeleteExecutor` |
| `ddl` | CREATE, ALTER, DROP, REINDEX | `DdlExecutor`, `IndexDdlExecutor` |
| `storage` | The `.dbf` format | `DbfReader`, `DbfWriter`, `DbfHeader`, `FieldDecoder`, `DbfType` |
| `storage.io` | Reads records through a page cache | `RecordReader`, `PageCache` |
| `storage.memo` | `.dbt` and `.fpt` memo files | `MemoFile`, `MemoResolver` |
| `index.ntx` | Clipper `.ntx` indexes | `NtxIndex`, `NtxPlanner`, `NtxUpdater`, `NtxWriter`, `NtxMaintainer` |
| `lock` | Clipper-compatible file locks | `LockScheme`, `RegionLock`, `TableLock` |
| `tx` | Commit, rollback and undo after a crash | `Transaction`, `Journal`, `Recovery` |
| `result` | Converts values for the JDBC getters | `TypeConverter`, `RowProjector` |
| `error` | Builds `SQLException`s with an SQLState | `SQLExceptionFactory` |

The executors do not use `DBFStatement` directly. They extend `StatementComponent` and see it through the small `StatementContext` interface.

## 3. How a SELECT runs

```text
SQL text
  -> JdbcEscapes.translate      {d '...'} and {fn ...} become plain SQL
  -> Lexer -> Parser            tokens, then a SelectNode tree
  -> QueryPlanner               picks one of the paths below
  -> a chain of RowStreams      each step pulls one row at a time from the step before
  -> DBFResultSet               next() pulls one row; getters convert the value
```

The planner takes the first path that fits:

| Query | Path |
|---|---|
| Aggregates or `GROUP BY` | `AggregateQueryExecutor`: one pass, one hash entry per group |
| One table, `indexRead=on`, and an index that suits the `WHERE` | `NtxPlanner`, then `RecnoListScanOperator` reads only those records |
| Joins, calculated columns, or sorting by a column that is not selected | The general chain: scan, joins, filter, sort, projection |
| Only `ORDER BY` | `ExternalMergeSortOperator` over a scan |
| Everything else | `DBFResultSet` reads straight from `DbfReader` |

The algorithms:

| Step | Algorithm | Memory |
|---|---|---|
| Table scan | Reads 64 KB pages, keeps 16 of them. Decodes only the columns the query needs | About 1 MB per open table |
| Join | Hash join. The right table is held in memory up to 100,000 rows; above that both sides are split into 32 temporary files (Grace hash join) | One of the 32 parts |
| `ORDER BY` | Sorts in memory, then writes sorted runs to temporary files and merges them | 1/6 of the heap, between 16 and 256 MB |
| `ORDER BY` with `TOP` or `LIMIT` | Keeps only the best N rows | N rows |
| `GROUP BY` | Hash table | **Grows with the number of groups** |
| `DISTINCT` | Set of rows already returned | **Grows with the number of distinct rows** |
| `WHERE` in a join | Conditions on the first table are applied before the join | None |

Joins run in the order you write them, and indexes are not used in joins.

**Prepared statements.** Each `?` becomes a marker such as `?1`. The lexer turns the marker into a value taken from `ParameterBinding`, so values are never pasted into SQL text and SQL injection through parameters is not possible. The SQL is parsed again on each execution. Batched INSERTs have a fast path that parses once.

## 4. How a write runs

`UpdateExecutor` and `UpdateJoinExecutor` work in this order. Keep it if you change them:

1. **Find** the matching records without any lock.
2. **Lock** only those records.
3. **Read them again** under the lock and test the `WHERE` again, because another program may have changed them.
4. **Check** every new value (`DbfWriter.checkValue`) before writing any of them, so a bad value changes nothing.
5. **Save** the old and new bytes for rollback and in the journal (`connection.recordChange`, then `flushJournal`).
6. **Write** the record. Only the bytes of the `SET` columns change. `DmlSupport.RecordChanges` does steps 5 and 6 for groups of records. Never write a record before its journal entry.
7. **Update the indexes** if `indexWrite=on`, while the records are still locked.
8. **Unlock** in a `finally` block.

INSERT locks the append position instead. DELETE only sets the deleted flag, as dBASE does.

SELECT and `WHERE` use the real parser. The outer parts of INSERT, UPDATE, DELETE and DDL are split by hand with the helpers in `SqlText`, which skip quoted text and brackets. Never search SQL with plain `indexOf`: it finds matches inside quoted text.

## 5. Locks and transactions

Clipper programs do not lock the data itself. They lock byte positions far beyond the end of the file, and the driver uses the same positions (`lockScheme`):

| Scheme | Lock base | Used by |
|---|---|---|
| `clipper` (default) | 1,000,000,000 | Clipper and Harbour DBFNTX |
| `clipper2` | 4,000,000,000 | Programs linked with `ntxlock2` |
| `sidecar` | A separate `.lck` file | This driver only |

With `setAutoCommit(false)`, `Transaction` locks each table at its first write and keeps the old bytes of changed records **in memory**. `rollback()` writes them back and cuts off added records. `commit()` flushes the files to disk, updates the indexes and unlocks. If the flush fails it throws an error; an index that cannot be updated is only a warning.

Limits to know:

- Updates and deletes go to the file at once, so other programs can see them before `commit()`. New rows are held in memory (`Transaction.holdRows`).
- Code that reads a table must first call `DBFConnection.writeHeldRows`, or it misses the held rows. `DBFStatement` does this for every statement except `INSERT`, for the tables whose name occurs in the SQL text.
- A single statement in auto-commit mode is not protected against a crash. See [item 1](#10-what-to-improve-next).

### Undo after a crash

1. Before the first change, the connection creates a file `dbfjdbc-<time>-<random>.journal` in the data folder and locks one byte of it. It uses the file for its later transactions too, each added after the one before, and deletes it when it closes. The system releases that lock when the program ends, however it ends.
2. Every change is written to the journal before the table: the old and new bytes of a changed record, and a checksum of an added one. With `journal=on` the journal is also forced to the disk first.
3. `commit()` forces the tables to the disk and then adds a commit entry to the journal. That entry is always forced to the disk, with `journal=fast` too. From that moment the transaction counts as done. Then the indexes are updated and a last entry says that nothing is left to do. `rollback()` ends with the same last entry.
4. `Recovery.run` is called when a program connects, starts a transaction or changes a table's structure. It looks for journals that nobody has locked, and only at the last transaction in each. Without a commit entry it undoes the changes; with one it rebuilds the indexes, which may be half updated.

Clipper programs do not know the journal and may have changed the tables after the crash. So `Recovery` compares before it writes. It restores a record only if the record still holds what the transaction wrote. It cuts off added records only if nothing follows them, and otherwise marks them as deleted. What it leaves alone is reported as a warning.

A recovery that is interrupted simply starts again, because doing it twice changes nothing. Keep that true if you change it.

## 6. NTX indexes

An `.ntx` file is a B-tree of 1024-byte pages. The first page is the header, which holds the key expression, for example `UPPER(NAME)+STR(RECNO(),9)`.

| Class | Job |
|---|---|
| `NtxIndex` | Reads and searches. Never writes |
| `NtxKeyEvaluator` | Calculates the key of a record, byte for byte as Clipper does |
| `NtxPlanner` | Decides if an index can answer a `WHERE` |
| `NtxUpdater` | Adds and removes single keys in place |
| `NtxWriter` | Builds a complete new index |
| `NtxMaintainer` | Chooses which indexes to update, checks the result, undoes it on failure |
| `NtxIndexLock` | The index lock that Clipper and Harbour use |

- If `NtxKeyEvaluator` does not know a function, the index is left alone. A wrong key is worse than no key.
- The full `WHERE` is applied again after an index search, so extra index entries do no harm. **Missing entries do**: those rows are not found.
- Before use, a sample of up to 256 entries is compared with the table. Clipper and Harbour do not check at all, so a full check is left out on purpose.

## 7. Rules you must not break

1. **Java 8, no dependencies.** Always compile with `--release 8`.
2. **Never write outside a lock**, and always unlock in `finally`.
3. **Only `SQLException` may reach the user.** Use `SQLExceptionFactory` or give an SQLState.
4. **`matchJet=false` returns text exactly as stored**, with its trailing spaces. Trimming belongs only to `matchJet=true`.
5. **`getObject` returns `Integer` for whole numbers that fit**, not `Long`. Applications cast to it.
6. **`TRIM` in SQL removes only spaces.** The Clipper functions in index keys have their own rules in `NtxKeyEvaluator`. Do not share the code.
7. **A `null` from the index planner means "scan the table".** If you are not sure an index is right, return `null`.
8. **Work on copies of real files**, never on live data.

## 8. How to add things

### A SQL function

Add it to the matching class in `engine/function`. The parser needs no change. In `StringFunctions.register`:

```java
r.put("SHOUT", (name, args) -> {
    requireArgs(name, args, 1);
    return args.get(0) == null ? null : str(args.get(0)) + "!";
});
```

- Return `null` for a NULL argument unless SQL says otherwise.
- If it returns a number, date or boolean, also add its name to `RESULT_TYPES` in `FunctionLibrary`. Otherwise its column is reported as `CHAR`.
- If it returns one of its arguments, as `COALESCE` does, add it to `ExpressionTypes.functionType` instead.
- Add it to `docs/reference.md`.

### A connection option

1. Add the name to `OPTIONS` in `DBFDriver`. Without this the user gets an "unknown option" warning.
2. Read it in `DBFDriver.connect`. Reject a bad value with SQLState `HY024`.
3. Store it in `DBFConnection` with a getter and setter.
4. Add it to `docs/reference.md`.

### A SQL statement

Add a case in `DBFStatement.dispatchUpdate`, and write an executor that extends `StatementComponent`. `IndexDdlExecutor` is a small, complete example.

### A query step

Implement `RowStream` and add it to the chain in `QueryPlanner`. `next()` returns `null` at the end, `close()` closes its input, and `LimitOperator` is the simplest example. Return `currentRecno()` from the input if rows still match single records.

### A function in index keys

Add it to `NtxKeyEvaluator`. First make an index with real Clipper or Harbour and compare every key. Test empty values, dates, negative numbers and characters above 127.

### A column type

Add it to `DbfType`, then `FieldDecoder` (reading) and `DbfWriter.formatValue` (writing). `FilterEngine`, `TypeConverter` and `ExpressionTypes` may need it too.

## 9. Testing and debugging

The automated tests are **not in this repository yet** ([item 2](#10-what-to-improve-next)). Until then, write a small Java program that works on a new temporary folder, and test at least:

- the normal case, NULL, an empty table, and deleted records
- `matchJet=true` and `matchJet=false`
- a failing statement: the data must be unchanged
- Java 8 and the newest Java
- for index or lock changes: open the files with a real Clipper or Harbour program afterwards

| JVM option | Effect |
|---|---|
| `-Ddbf.indexDebug=1` | Prints which index each query uses |
| `-Ddbf.join.inMemory=off` | Forces joins to use temporary files |
| `-Ddbf.sortBufferRows=100` | Makes sorts of more than 100 rows use temporary files |

| Problem | Look in |
|---|---|
| Wrong or missing rows | `QueryPlanner`, `RowExpressionEvaluator`. Try `indexRead=off` first |
| Wrong value or type | `FieldDecoder`, `TypeConverter`; for calculated columns `ExpressionTypes` |
| "SQL parse error" | `Lexer`, `Parser` |
| Wrong characters | The `charset` option, `FieldDecoder` |
| Waits or lock timeouts | `RegionLock`, `LockScheme` |
| Index not updated | The statement's `getWarnings()`, `NtxMaintainer` |

## 10. What to improve next

In order of value. Sizes: S is under a day, M a few days, L a week or more.

### 1. Protect single statements against a crash (M)

**Now:** only transactions have a journal. An auto-commit `UPDATE` of 1,000 records that is killed halfway leaves some records changed.  
**Do:** give an auto-commit statement that changes more than one record its own `Journal`. `Recovery` must then lock only those records, or accept waiting for the whole table.  
**Where:** `DmlSupport.RecordChanges`, `InsertExecutor`, `tx/Recovery`.  
**Check:** kill the program at random moments during such an `UPDATE`, then reconnect and compare the table.

### 2. Publish the tests and run them automatically (M)

**Now:** contributors cannot run the tests, and nothing checks a pull request. The Maven file expects tests in `src/test/java`, but it also compiles everything under `src`, so tests put there would end up in the jar.  
**Do:** move the code to `src/main/java` and tests to `src/test/java`, turn the tests into JUnit tests, and add a GitHub Actions workflow for Java 8 and the newest Java on Windows and Linux. Use invented sample data only.  
**Check:** a pull request with a deliberate bug fails.

### 3. An SQLState for every error (S)

Many `new SQLException("...")` calls have no SQLState, mostly in `DdlExecutor`. An unknown column gives `42S22` in `WHERE` but none in the select list. Use `SQLExceptionFactory`.

### 4. One parser for all SQL (L)

**Now:** SELECT has a real parser. INSERT, UPDATE, DELETE and DDL are cut up by hand, which is where parsing bugs are most likely.  
**Do:** add tree classes such as `UpdateNode`, parse them in `Parser`, and move one statement at a time. This also allows checking SQL in `prepareStatement` and parsing it only once.

### 5. Split the longest methods (M)

| Method | Lines | Suggested split |
|---|---|---|
| `UpdateJoinExecutor.executeUpdateJoin` | 172 | parse, load the joined table, find records, write |
| `DbfWriter.formatValue` | 121 | one method per column type |
| `DdlExecutor.parseColumnDefinition` | 114 | name, type, size |
| `UpdateExecutor.executeUpdateStatement` | 112 | parse, find records, write |
| `AggregateQueryExecutor.executeCore` | 100 | read, group, HAVING and sort |

Finish item 2 first, so that tests protect this work.

### 6. Loosen the package links (M)

The top package depends on `engine`, `dml` and `ddl`, and they depend on it. Give `StatementContext` the few connection methods the executors need, and move the shared types to an internal package. Then set `Automatic-Module-Name` in the jar manifest.

### 7. Smaller features

- `DataSource` class, which connection pools and application servers expect (S)
- Choose the charset from the code page byte in the DBF header when no `charset` is given. The byte is read today but not used (S)
- Optional logging through `java.util.logging` instead of `System.err` (S)
- `WHERE x IN (SELECT ...)`, `UNION`, and joins written as `FROM a, b` (M each)
- Limit the memory of `GROUP BY` and `DISTINCT` by using temporary files, as joins and sorts do (M)
- Use indexes in joins (L)
