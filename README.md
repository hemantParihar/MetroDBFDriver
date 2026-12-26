# MetroDBFDriver: Java JDBC driver for DBF files (dBASE, FoxPro, Clipper)

MetroDBFDriver is a pure-Java JDBC driver that reads and writes `.dbf` files with SQL. It opens dBASE, FoxPro and Clipper tables directly, with no ODBC, no native code and no server. It replaces the JDBC-ODBC bridge that was removed in Java 8.

[Download the latest jar](https://github.com/hemantParihar/MetroDBFDriver/releases/latest) · [Documentation](https://hemantparihar.github.io/MetroDBFDriver/) · [Changelog](CHANGELOG.md)

## Quickstart

1. Download `dbf-jdbc-driver-1.6.1.jar` from [Releases](https://github.com/hemantParihar/MetroDBFDriver/releases/latest) and put it on the classpath. It needs Java 8 or later and has no dependencies.
2. Connect to the **folder** that holds the files. Each `.dbf` in it is a table.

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

Save it as `ReadDbf.java`, create the folder `C:/data`, and run it (Java 11 or later runs a source file directly):

```bash
java -cp dbf-jdbc-driver-1.6.1.jar ReadDbf.java
```

If your files hold text in an older code page, add it to the URL: `jdbc:dbf:C:/data;charset=Cp1252`.

## What it does

- **SQL:** `SELECT` with joins, `GROUP BY`, `HAVING`, `ORDER BY`, `TOP`/`LIMIT` and more than 80 functions; `INSERT`, `UPDATE`, `DELETE`; `CREATE`, `ALTER` and `DROP TABLE`.
- **Memo fields:** `.DBT` (dBASE, Clipper) and `.FPT` (FoxPro).
- **Clipper `.NTX` indexes:** used for searches with `indexRead=on` and kept up to date with `indexWrite=on`. The keys are checked byte for byte against CA-Clipper 5.2e and Harbour.
- **Transactions:** `commit()` and `rollback()`. If the program is killed or the power fails before `commit()`, the changes are undone at the next connection.
- **Shared files:** the same record and append locks as Clipper and Harbour programs, so both can use the tables together.
- **Jet compatibility:** `matchJet=true` treats trailing spaces as the Microsoft dBase ODBC driver does.

| Format | Read | Write |
|---|:---:|:---:|
| dBASE III / III+ | yes | yes |
| dBASE IV, dBASE 5 | yes | new tables are written as dBASE III+ |
| FoxPro 2.x, Visual FoxPro | yes | no |
| Clipper `.NTX` index | yes | yes, with `indexWrite=on` |

Not supported: `.CDX`, `.MDX` and `.NDX` indexes, and dBASE 7 column types. See [all limitations](https://hemantparihar.github.io/MetroDBFDriver/reference.html#limitations).

## Replacing the JDBC-ODBC bridge

```java
// before, up to Java 7
DriverManager.getConnection("jdbc:odbc:Driver={Microsoft dBase Driver (*.dbf)};DBQ=C:/data");
// now, Java 8 and later
DriverManager.getConnection("jdbc:dbf:C:/data;matchJet=true");
```

| Operation (20,000 rows) | JDBC-ODBC bridge + Microsoft dBase driver | MetroDBFDriver |
|---|---:|---:|
| Batch `INSERT` | about 35,700 ms | about 90 ms |
| Full table scan | about 440 ms | about 35 ms |
| Report query with joins | about 50 ms | about 45 to 50 ms |

Measured on one Windows PC, with the bridge on 32-bit JDK 7. Your numbers will differ. The driver is not
faster at everything: inserting rows one at a time took about 14 ms a row against 6.5 ms for the Microsoft
driver, so use `addBatch()` for bulk inserts.

Steps and differences: [replace the JDBC-ODBC bridge for DBF files](https://hemantparihar.github.io/MetroDBFDriver/replace-jdbc-odbc-bridge.html).

## Documentation

- [Reference](https://hemantparihar.github.io/MetroDBFDriver/reference.html): URL options, SQL syntax, functions, data types, indexes, locking
- [Changelog](CHANGELOG.md): what each version changed

## Contributing and license

Bug reports with a small sample `.dbf` are the most useful help; see [CONTRIBUTING.md](CONTRIBUTING.md). Report security problems as described in [SECURITY.md](SECURITY.md).

Built and maintained by [hemantParihar](https://github.com/hemantParihar). Released under the [Apache License 2.0](LICENSE).
