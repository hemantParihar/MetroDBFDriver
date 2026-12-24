---
title: Read and write DBF files in Java with SQL
description: MetroDBFDriver is a free, pure-Java JDBC driver to read and write DBF files (dBASE, FoxPro, Clipper) with SQL. No ODBC, no native code, Java 8 or later.
---

# Read and write DBF files in Java with SQL

MetroDBFDriver is a free, pure-Java JDBC driver for `.dbf` files made by dBASE, FoxPro and Clipper programs. It needs no ODBC, no native code and no server.

[Download the jar](https://github.com/hemantParihar/MetroDBFDriver/releases/latest) · [Reference](reference.html) · [Replace the JDBC-ODBC bridge](replace-jdbc-odbc-bridge.html) · [Source on GitHub](https://github.com/hemantParihar/MetroDBFDriver)

## How to read a DBF file in Java

Put the jar on the classpath and connect to the **folder** that holds the files. Each `.dbf` is a table, named after the file.

```java
import java.sql.*;

public class ReadDbf {
    public static void main(String[] args) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:dbf:C:/data");
             Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE PARTY (ID NUMERIC(6), NAME CHAR(30), BAL NUMERIC(12,2))");
            s.executeUpdate("INSERT INTO PARTY (ID, NAME, BAL) VALUES (1, 'Asha Traders', 1250.50)");
            try (ResultSet r = s.executeQuery("SELECT ID, TRIM(NAME) AS NAME, BAL FROM PARTY WHERE BAL > 100")) {
                while (r.next()) {
                    System.out.println(r.getInt("ID") + " " + r.getString("NAME") + " " + r.getDouble("BAL"));
                }
            }
        }
    }
}
```

## Questions

**Which DBF formats can it open?**
It reads dBASE III, IV and 5, FoxPro, Visual FoxPro and Clipper tables, with `.DBT` and `.FPT` memo files. New tables are written as dBASE III+.

**The text looks wrong. What do I do?**
Old programs did not use UTF-8. Add the code page to the URL, for example `;charset=Cp437` for DOS programs or `;charset=Cp1252` for Windows ones.

**Can a Clipper or Harbour program use the same files at the same time?**
The driver takes the same locks those programs do. See [transactions and concurrency](reference.html#transactions--concurrency).

**Does it use Clipper NTX indexes?**
Yes. `indexRead=on` uses them for searches and `indexWrite=on` keeps them up to date. `.CDX`, `.MDX` and `.NDX` indexes are not supported.

**Can it replace `sun.jdbc.odbc.JdbcOdbcDriver`?**
For `.dbf` files, yes. See [how to replace the JDBC-ODBC bridge](replace-jdbc-odbc-bridge.html).

**What does it cost?**
Nothing. It is open source under the Apache License 2.0.
