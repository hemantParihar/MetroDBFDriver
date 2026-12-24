---
title: Replace the JDBC-ODBC bridge for DBF files (Java 8 and later)
description: The JDBC-ODBC bridge was removed in Java 8. How to move Java code that reads DBF files through sun.jdbc.odbc.JdbcOdbcDriver and the Microsoft dBase driver to a pure-Java JDBC driver.
---

# Replace the JDBC-ODBC bridge for DBF files

[Home](./) · [Reference](reference.html) · [GitHub](https://github.com/hemantParihar/MetroDBFDriver)

Java 8 removed the JDBC-ODBC bridge, so code that opened `.dbf` files through the Microsoft dBase ODBC driver now fails with:

```
java.lang.ClassNotFoundException: sun.jdbc.odbc.JdbcOdbcDriver
```

MetroDBFDriver reads and writes the same files from Java directly, without ODBC.

## Steps

1. Put [the jar](https://github.com/hemantParihar/MetroDBFDriver/releases/latest) on the classpath.
2. Remove `Class.forName("sun.jdbc.odbc.JdbcOdbcDriver")`. The new driver registers itself.
3. Change the URL. `DBQ` becomes the folder:

```java
// before
DriverManager.getConnection("jdbc:odbc:Driver={Microsoft dBase Driver (*.dbf)};DBQ=C:/data");
// after
DriverManager.getConnection("jdbc:dbf:C:/data;matchJet=true");
```

4. Run your queries on a copy of the data and compare the results before you switch.

## What `matchJet=true` changes

A `.dbf` pads text with spaces to the full column width. The Microsoft (Jet) driver hides that padding; the file itself, and Clipper, keep it.

| | `matchJet=true` | default |
|---|---|---|
| `getString` on a `CHAR(6)` holding `LUK` | `LUK` | `LUK` and three spaces |
| `WHERE CODE = 'LUK'` | finds it | finds it only with `TRIM(CODE)` or the full width |

## Speed

| Operation (20,000 rows) | JDBC-ODBC bridge + Microsoft dBase driver | MetroDBFDriver |
|---|---:|---:|
| Batch `INSERT` | about 35,700 ms | about 90 ms |
| Full table scan | about 440 ms | about 35 ms |
| Report query with joins | about 50 ms | about 45 to 50 ms |

Measured on one Windows PC, with the bridge on 32-bit JDK 7. Your numbers will differ. The driver is not
faster at everything: inserting rows one at a time took about 14 ms a row against 6.5 ms for the Microsoft
driver, so use `addBatch()` for bulk inserts.

## What still works

`TOP n`, `UCASE`, `IIF`, `#2025-04-01#` dates, `[quoted names]` in queries and joins work as before. Text in `VALUES` must be quoted, and an unknown column is an error. The [reference](reference.html) lists the full syntax and the limitations.
