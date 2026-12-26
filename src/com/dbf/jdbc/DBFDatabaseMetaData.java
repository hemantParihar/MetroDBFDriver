package com.dbf.jdbc;





import java.io.File;
import java.nio.charset.Charset;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

import com.dbf.jdbc.engine.operator.MaterializedRowStream;
import com.dbf.jdbc.index.ntx.NtxPlanner;
import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;
import com.dbf.jdbc.storage.DbfType;

/**
 * {@link java.sql.DatabaseMetaData} for a folder of DBF tables: one table per .dbf file, no
 * catalogs or schemas, Clipper .NTX indexes reported by getIndexInfo(). Capability methods
 * describe what this driver really supports; metadata result sets are regular forward-only
 * {@link DBFResultSet}s.
 */
public class DBFDatabaseMetaData implements DatabaseMetaData {
    private final DBFConnection connection;
    
    public DBFDatabaseMetaData(DBFConnection connection) {
        this.connection = connection;
    }
    
    @Override
    public boolean allProceduresAreCallable() throws SQLException {
        return false;
    }
    
    @Override
    public boolean allTablesAreSelectable() throws SQLException {
        return true;
    }
    
    @Override
    public String getURL() throws SQLException {
        return "jdbc:dbf:" + connection.getPath();
    }
    
    @Override
    public String getUserName() throws SQLException {
        return System.getProperty("user.name");
    }
    
    @Override
    public boolean isReadOnly() throws SQLException {
        return connection.isReadOnly();
    }
    
    @Override
    public boolean nullsAreSortedHigh() throws SQLException {
        return false;
    }
    
    @Override
    public boolean nullsAreSortedLow() throws SQLException {
        return true;
    }
    
    @Override
    public boolean nullsAreSortedAtStart() throws SQLException {
        return false;
    }
    
    @Override
    public boolean nullsAreSortedAtEnd() throws SQLException {
        return false;
    }
    
    @Override
    public String getDatabaseProductName() throws SQLException {
        return "DBF JDBC Driver";
    }
    
    @Override
    public String getDatabaseProductVersion() throws SQLException {
        return "dBASE III/Clipper";
    }
    
    @Override
    public String getDriverName() throws SQLException {
        return "DBF JDBC Driver";
    }
    
    @Override
    public String getDriverVersion() throws SQLException {
        return DBFDriver.VERSION;
    }

    @Override
    public int getDriverMajorVersion() {
        return DBFDriver.MAJOR_VERSION;
    }

    @Override
    public int getDriverMinorVersion() {
        return DBFDriver.MINOR_VERSION;
    }
    
    @Override
    public boolean usesLocalFiles() throws SQLException {
        return true;
    }
    
    @Override
    public boolean usesLocalFilePerTable() throws SQLException {
        return true;
    }
    
    @Override
    public boolean supportsResultSetType(int type) throws SQLException {
        return type == ResultSet.TYPE_FORWARD_ONLY;
    }
    
    @Override
    public boolean supportsResultSetConcurrency(int type, int concurrency) throws SQLException {
        return type == ResultSet.TYPE_FORWARD_ONLY && concurrency == ResultSet.CONCUR_READ_ONLY;
    }
    
    @Override
    public boolean ownUpdatesAreVisible(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean ownDeletesAreVisible(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean ownInsertsAreVisible(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean othersUpdatesAreVisible(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean othersDeletesAreVisible(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean othersInsertsAreVisible(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean updatesAreDetected(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean deletesAreDetected(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean insertsAreDetected(int type) throws SQLException {
        return false;
    }
    
    @Override
    public boolean supportsBatchUpdates() throws SQLException {
        return true;
    }
    
    @Override
    public ResultSet getCatalogs() throws SQLException {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{connection.getPath()});
        return createStringResultSet(new String[]{"TABLE_CAT"}, rows);
    }
    
    @Override
    public ResultSet getSchemas() throws SQLException {
        List<String[]> rows = new ArrayList<>();
        return createStringResultSet(new String[]{"TABLE_SCHEM", "TABLE_CATALOG"}, rows);
    }
    
    /** The .dbf files whose table name matches the pattern, sorted by name. */
    private List<File> tableFiles(String catalog, String schemaPattern, String tableNamePattern) {
        List<File> out = new ArrayList<>();
        // there are no schemas, and the only catalog is the folder
        if (schemaPattern != null && !schemaPattern.isEmpty() && !schemaPattern.equals("%")
                || catalog != null && !catalog.isEmpty() && !catalog.equalsIgnoreCase(connection.getPath())) {
            return out;
        }
        File[] files = new File(connection.getPath()).listFiles(
            (d, name) -> name.toLowerCase(java.util.Locale.ROOT).endsWith(".dbf"));
        if (files != null) {
            for (File file : files) {
                if (matchesPattern(tableName(file), tableNamePattern)) {
                    out.add(file);
                }
            }
        }
        out.sort((a, b) -> tableName(a).compareToIgnoreCase(tableName(b)));
        return out;
    }

    private static String tableName(File dbf) {
        return dbf.getName().substring(0, dbf.getName().length() - 4);
    }

    @Override
    public ResultSet getTables(String catalog, String schemaPattern, String tableNamePattern, String[] types) throws SQLException {
        List<String[]> rows = new ArrayList<>();
        boolean wanted = types == null;
        if (types != null) {
            for (String type : types) {
                wanted |= "TABLE".equalsIgnoreCase(type);
            }
        }
        if (wanted) {
            for (File file : tableFiles(catalog, schemaPattern, tableNamePattern)) {
                rows.add(new String[] { connection.getPath(), null, tableName(file), "TABLE", "DBF File",
                    null, null, null, null, null });
            }
        }
        return createStringResultSet(new String[] {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "TABLE_TYPE", "REMARKS",
            "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "SELF_REFERENCING_COL_NAME", "REF_GENERATION"
        }, rows);
    }

    @Override
    public ResultSet getColumns(String catalog, String schemaPattern, String tableNamePattern, String columnNamePattern) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        for (File file : tableFiles(catalog, schemaPattern, tableNamePattern)) {
            try (DbfReader reader = new DbfReader(file.getPath(), getCharset())) {
                int ordinal = 0;
                for (DbfField field : reader.getHeader().getFields()) {
                    ordinal++; // position in the table, also when the pattern skips columns
                    if (!matchesPattern(field.getName(), columnNamePattern)) {
                        continue;
                    }
                    rows.add(new Object[] {
                        connection.getPath(),                      // TABLE_CAT
                        null,                                      // TABLE_SCHEM
                        tableName(file),                           // TABLE_NAME
                        field.getName(),                           // COLUMN_NAME
                        mapTypeToSQL(field.getType()),             // DATA_TYPE
                        getTypeName(field.getType()),              // TYPE_NAME
                        field.getLength(),                         // COLUMN_SIZE
                        0,                                         // BUFFER_LENGTH
                        field.getDecimalCount(),                   // DECIMAL_DIGITS
                        10,                                        // NUM_PREC_RADIX
                        columnNullable,                            // NULLABLE (a blank field is NULL)
                        null,                                      // REMARKS
                        null,                                      // COLUMN_DEF
                        0,                                         // SQL_DATA_TYPE
                        0,                                         // SQL_DATETIME_SUB
                        field.getLength(),                         // CHAR_OCTET_LENGTH
                        ordinal,                                   // ORDINAL_POSITION
                        "YES",                                     // IS_NULLABLE
                        null, null, null, null,                    // SCOPE_*, SOURCE_DATA_TYPE
                        "NO",                                      // IS_AUTOINCREMENT
                        "NO"                                       // IS_GENERATEDCOLUMN
                    });
                }
            } catch (java.io.IOException | RuntimeException e) {
                // one damaged file must not hide the others, but say so
                connection.addWarning(new java.sql.SQLWarning("Table " + tableName(file)
                    + " skipped: " + e.getMessage(), "01000"));
            }
        }
        return createObjectResultSet(new String[] {
            "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE",
            "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH", "DECIMAL_DIGITS", "NUM_PREC_RADIX",
            "NULLABLE", "REMARKS", "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB",
            "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE",
            "SCOPE_CATALOG", "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE",
            "IS_AUTOINCREMENT", "IS_GENERATEDCOLUMN"
        }, rows);
    }

    private int mapTypeToSQL(char dbfType) {
        // Single source of truth: see DbfType
        return DbfType.sqlType(dbfType);
    }
    
    private String getTypeName(char dbfType) {
        switch (dbfType) {
            case 'C': return "CHARACTER";
            case 'N': return "NUMERIC";
            case 'F': return "FLOAT";
            case 'D': return "DATE";
            case 'L': return "LOGICAL";
            case 'I': return "INTEGER";
            case 'O': return "DOUBLE";
            case 'M': return "MEMO";
            default: return "UNKNOWN";
        }
    }
    
    /**
     * JDBC metadata pattern match: % = any run, _ = any one character, everything else literal.
     * Case-insensitive, because table names are file names and DBF field names are upper case.
     */
    private static boolean matchesPattern(String name, String pattern) {
        if (pattern == null) return true;
        StringBuilder regex = new StringBuilder();
        boolean escaped = false;
        for (char ch : pattern.toCharArray()) {
            if (escaped) {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(ch)));
                escaped = false;
            } else if (ch == '\\') {
                escaped = true; // getSearchStringEscape()
            } else if (ch == '%') {
                regex.append(".*");
            } else if (ch == '_') {
                regex.append('.');
            } else {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(ch)));
            }
        }
        return java.util.regex.Pattern.compile(regex.toString(),
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL)
            .matcher(name).matches();
    }
    
    private ResultSet createStringResultSet(String[] columns, List<String[]> rows) throws SQLException {
        List<Object[]> objRows = new ArrayList<>();
        for (String[] row : rows) {
            objRows.add(row);
        }
        return createObjectResultSet(columns, objRows);
    }
    
    private ResultSet createObjectResultSet(String[] columns, List<Object[]> rows) throws SQLException {
        // a regular forward-only driver result set over the materialized rows
        return new DBFResultSet(new MaterializedRowStream(rows, columns), null);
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

	@Override
	public boolean autoCommitFailureClosesAllResultSets() throws SQLException {
		return false;
	}

	@Override
	public boolean dataDefinitionCausesTransactionCommit() throws SQLException {
		return false;
	}

	@Override
	public boolean dataDefinitionIgnoredInTransactions() throws SQLException {
		return false;
	}

	@Override
	public boolean doesMaxRowSizeIncludeBlobs() throws SQLException {
		return false;
	}

	@Override
	public boolean generatedKeyAlwaysReturned() throws SQLException {
		return true;
	}

	@Override
	public ResultSet getAttributes(String arg0, String arg1, String arg2, String arg3) throws SQLException {
		return createObjectResultSet(new String[] { "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "ATTR_NAME", "DATA_TYPE", "ATTR_TYPE_NAME", "ATTR_SIZE", "DECIMAL_DIGITS", "NUM_PREC_RADIX", "NULLABLE", "REMARKS", "ATTR_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SCOPE_CATALOG", "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE" }, new ArrayList<>());
	}

	@Override
	public ResultSet getBestRowIdentifier(String arg0, String arg1, String arg2, int arg3, boolean arg4)
			throws SQLException {
		return createObjectResultSet(new String[] { "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH", "DECIMAL_DIGITS", "PSEUDO_COLUMN" }, new ArrayList<>());
	}
///////////////////////////////////////////////////////
	@Override
	public String getCatalogSeparator() throws SQLException {
		return "";
	}

	@Override
	public String getCatalogTerm() throws SQLException {
		return "catalog";
	}

	@Override
	public ResultSet getClientInfoProperties() throws SQLException {
		return createObjectResultSet(new String[] { "NAME", "MAX_LEN", "DEFAULT_VALUE", "DESCRIPTION" }, new ArrayList<>());
	}

	@Override
	public ResultSet getColumnPrivileges(String arg0, String arg1, String arg2, String arg3) throws SQLException {
		return createObjectResultSet(new String[] { "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "GRANTOR", "GRANTEE", "PRIVILEGE", "IS_GRANTABLE" }, new ArrayList<>());
	}

	@Override
	public Connection getConnection() throws SQLException {
		return connection;
	}

	@Override
	public ResultSet getCrossReference(String arg0, String arg1, String arg2, String arg3, String arg4, String arg5)
			throws SQLException {
		return createObjectResultSet(new String[] { "PKTABLE_CAT", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_CAT", "FKTABLE_SCHEM", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "UPDATE_RULE", "DELETE_RULE", "FK_NAME", "PK_NAME", "DEFERRABILITY" }, new ArrayList<>());
	}

	@Override
	public int getDatabaseMajorVersion() throws SQLException {
		return DBFDriver.MAJOR_VERSION;
	}

	@Override
	public int getDatabaseMinorVersion() throws SQLException {
		return DBFDriver.MINOR_VERSION;
	}

	@Override
	public int getDefaultTransactionIsolation() throws SQLException {
		return Connection.TRANSACTION_READ_UNCOMMITTED;
	}

	@Override
	public ResultSet getExportedKeys(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "PKTABLE_CAT", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_CAT", "FKTABLE_SCHEM", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "UPDATE_RULE", "DELETE_RULE", "FK_NAME", "PK_NAME", "DEFERRABILITY" }, new ArrayList<>());
	}

	@Override
	public String getExtraNameCharacters() throws SQLException {
		return "";
	}

	@Override
	public ResultSet getFunctionColumns(String arg0, String arg1, String arg2, String arg3) throws SQLException {
		return createObjectResultSet(new String[] { "FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "COLUMN_NAME", "COLUMN_TYPE", "DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE", "REMARKS", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME" }, new ArrayList<>());
	}

	@Override
	public ResultSet getFunctions(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "REMARKS", "FUNCTION_TYPE", "SPECIFIC_NAME" }, new ArrayList<>());
	}

	@Override
	public String getIdentifierQuoteString() throws SQLException {
		return "`";
	}

	@Override
	public ResultSet getImportedKeys(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "PKTABLE_CAT", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_CAT", "FKTABLE_SCHEM", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "UPDATE_RULE", "DELETE_RULE", "FK_NAME", "PK_NAME", "DEFERRABILITY" }, new ArrayList<>());
	}

	@Override
	public ResultSet getIndexInfo(String catalog, String schema, String table,
			boolean unique, boolean approximate) throws SQLException {
		List<Object[]> rows = new ArrayList<>();
		if (table != null && !unique) { // .NTX files do not record uniqueness
			File dbf = new File(connection.getPath(), table + ".DBF");
			if (!dbf.exists()) {
				dbf = new File(connection.getPath(), table + ".dbf");
			}
			if (dbf.exists()) {
				connection.writeHeldRows(null);
				try (DbfReader reader = new DbfReader(dbf.getPath(), getCharset())) {
					List<DbfField> fields = reader.getHeader().getFields();
					for (NtxPlanner.IndexInfo info
							: NtxPlanner.describeIndexes(
								connection.getPath(), table, fields)) {
						int ordinal = 1;
						for (String column : info.columns) {
							rows.add(new Object[] {
								connection.getPath(),              // TABLE_CAT
								null,                              // TABLE_SCHEM
								table,                             // TABLE_NAME
								Boolean.TRUE,                      // NON_UNIQUE
								null,                              // INDEX_QUALIFIER
								info.indexName,                    // INDEX_NAME
								(short) tableIndexOther,           // TYPE
								(short) (ordinal++),               // ORDINAL_POSITION
								column,                            // COLUMN_NAME
								"A",                               // ASC_OR_DESC
								0,                                 // CARDINALITY
								0,                                 // PAGES
								info.keyExpression                 // FILTER_CONDITION (raw Clipper key)
							});
						}
					}
				} catch (Exception e) {
					// Unreadable table/index: return what we have.
				}
			}
		}
		return createObjectResultSet(new String[] {
			"TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "NON_UNIQUE", "INDEX_QUALIFIER",
			"INDEX_NAME", "TYPE", "ORDINAL_POSITION", "COLUMN_NAME", "ASC_OR_DESC",
			"CARDINALITY", "PAGES", "FILTER_CONDITION"
		}, rows);
	}

	@Override
	public int getJDBCMajorVersion() throws SQLException {
		return 4;
	}

	@Override
	public int getJDBCMinorVersion() throws SQLException {
		return 2;
	}

	@Override
	public int getMaxBinaryLiteralLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxCatalogNameLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxCharLiteralLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxColumnNameLength() throws SQLException {
		return 10;
	}

	@Override
	public int getMaxColumnsInGroupBy() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxColumnsInIndex() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxColumnsInOrderBy() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxColumnsInSelect() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxColumnsInTable() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxConnections() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxCursorNameLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxIndexLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxProcedureNameLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxRowSize() throws SQLException {
		return 65535;
	}

	@Override
	public int getMaxSchemaNameLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxStatementLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxStatements() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxTableNameLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxTablesInSelect() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public int getMaxUserNameLength() throws SQLException {
		return 0; // no fixed limit / unknown
	}

	@Override
	public String getNumericFunctions() throws SQLException {
		return "ABS,CEILING,EXP,FLOOR,LOG,LOG10,MOD,PI,POWER,RAND,ROUND,SIGN,SQRT,TRUNCATE";
	}

	@Override
	public ResultSet getPrimaryKeys(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "KEY_SEQ", "PK_NAME" }, new ArrayList<>());
	}

	@Override
	public ResultSet getProcedureColumns(String arg0, String arg1, String arg2, String arg3) throws SQLException {
		return createObjectResultSet(new String[] { "PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "COLUMN_NAME", "COLUMN_TYPE", "DATA_TYPE", "TYPE_NAME", "PRECISION", "LENGTH", "SCALE", "RADIX", "NULLABLE", "REMARKS", "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SPECIFIC_NAME" }, new ArrayList<>());
	}

	@Override
	public String getProcedureTerm() throws SQLException {
		return "procedure";
	}

	@Override
	public ResultSet getProcedures(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "PROCEDURE_CAT", "PROCEDURE_SCHEM", "PROCEDURE_NAME", "RESERVED1", "RESERVED2", "RESERVED3", "REMARKS", "PROCEDURE_TYPE", "SPECIFIC_NAME" }, new ArrayList<>());
	}

	@Override
	public ResultSet getPseudoColumns(String arg0, String arg1, String arg2, String arg3) throws SQLException {
		return createObjectResultSet(new String[] { "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE", "COLUMN_SIZE", "DECIMAL_DIGITS", "NUM_PREC_RADIX", "COLUMN_USAGE", "REMARKS", "CHAR_OCTET_LENGTH", "IS_NULLABLE" }, new ArrayList<>());
	}

	@Override
	public int getResultSetHoldability() throws SQLException {
		return ResultSet.HOLD_CURSORS_OVER_COMMIT;
	}

	@Override
	public RowIdLifetime getRowIdLifetime() throws SQLException {
		return RowIdLifetime.ROWID_UNSUPPORTED;
	}

	@Override
	public String getSQLKeywords() throws SQLException {
		return "IIF,ISNULL,LIMIT,MID,RECNO,TOP";
	}

	@Override
	public int getSQLStateType() throws SQLException {
		return DatabaseMetaData.sqlStateSQL;
	}

	@Override
	public String getSchemaTerm() throws SQLException {
		return "schema";
	}

	@Override
	public ResultSet getSchemas(String arg0, String arg1) throws SQLException {
		return createObjectResultSet(new String[] { "TABLE_SCHEM", "TABLE_CATALOG" }, new ArrayList<>());
	}

	@Override
	public String getSearchStringEscape() throws SQLException {
		return "\\";
	}

	@Override
	public String getStringFunctions() throws SQLException {
		return "ASCII,CHAR,CONCAT,LCASE,LEFT,LENGTH,LOCATE,LTRIM,REPEAT,REPLACE,RIGHT,RTRIM,SPACE,SUBSTRING,UCASE";
	}

	@Override
	public ResultSet getSuperTables(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "SUPERTABLE_NAME" }, new ArrayList<>());
	}

	@Override
	public ResultSet getSuperTypes(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "SUPERTYPE_CAT", "SUPERTYPE_SCHEM", "SUPERTYPE_NAME" }, new ArrayList<>());
	}

	@Override
	public String getSystemFunctions() throws SQLException {
		return "";
	}

	@Override
	public ResultSet getTablePrivileges(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "GRANTOR", "GRANTEE", "PRIVILEGE", "IS_GRANTABLE" }, new ArrayList<>());
	}

	@Override
	public ResultSet getTableTypes() throws SQLException {
		List<Object[]> rows = new ArrayList<>();
		rows.add(new Object[] { "TABLE" });
		return createObjectResultSet(new String[] { "TABLE_TYPE" }, rows);
	}

	@Override
	public String getTimeDateFunctions() throws SQLException {
		return "CURRENT_DATE,CURRENT_TIME,CURRENT_TIMESTAMP,DAYNAME,DAYOFWEEK,DAYOFYEAR,HOUR,MINUTE,MONTH,MONTHNAME,NOW,QUARTER,SECOND,WEEK,YEAR";
	}

	@Override
	public ResultSet getTypeInfo() throws SQLException {
		return typeInfo();
	}

	@Override
	public ResultSet getUDTs(String arg0, String arg1, String arg2, int[] arg3) throws SQLException {
		return createObjectResultSet(new String[] { "TYPE_CAT", "TYPE_SCHEM", "TYPE_NAME", "CLASS_NAME", "DATA_TYPE", "REMARKS", "BASE_TYPE" }, new ArrayList<>());
	}

	@Override
	public ResultSet getVersionColumns(String arg0, String arg1, String arg2) throws SQLException {
		return createObjectResultSet(new String[] { "SCOPE", "COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH", "DECIMAL_DIGITS", "PSEUDO_COLUMN" }, new ArrayList<>());
	}

	@Override
	public boolean isCatalogAtStart() throws SQLException {
		return false;
	}

	@Override
	public boolean locatorsUpdateCopy() throws SQLException {
		return false;
	}

	@Override
	public boolean nullPlusNonNullIsNull() throws SQLException {
		return true;
	}

	@Override
	public boolean storesLowerCaseIdentifiers() throws SQLException {
		return false;
	}

	@Override
	public boolean storesLowerCaseQuotedIdentifiers() throws SQLException {
		return false;
	}

	@Override
	public boolean storesMixedCaseIdentifiers() throws SQLException {
		return false;
	}

	@Override
	public boolean storesMixedCaseQuotedIdentifiers() throws SQLException {
		return false;
	}

	@Override
	public boolean storesUpperCaseIdentifiers() throws SQLException {
		return true;
	}

	@Override
	public boolean storesUpperCaseQuotedIdentifiers() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsANSI92EntryLevelSQL() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsANSI92FullSQL() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsANSI92IntermediateSQL() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsAlterTableWithAddColumn() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsAlterTableWithDropColumn() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsCatalogsInDataManipulation() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsCatalogsInIndexDefinitions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsCatalogsInPrivilegeDefinitions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsCatalogsInProcedureCalls() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsCatalogsInTableDefinitions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsColumnAliasing() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsConvert() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsConvert(int arg0, int arg1) throws SQLException {
		return false;
	}

	@Override
	public boolean supportsCoreSQLGrammar() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsCorrelatedSubqueries() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsDataDefinitionAndDataManipulationTransactions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsDataManipulationTransactionsOnly() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsDifferentTableCorrelationNames() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsExpressionsInOrderBy() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsExtendedSQLGrammar() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsFullOuterJoins() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsGetGeneratedKeys() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsGroupBy() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsGroupByBeyondSelect() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsGroupByUnrelated() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsIntegrityEnhancementFacility() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsLikeEscapeClause() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsLimitedOuterJoins() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsMinimumSQLGrammar() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsMixedCaseIdentifiers() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsMixedCaseQuotedIdentifiers() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsMultipleOpenResults() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsMultipleResultSets() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsMultipleTransactions() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsNamedParameters() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsNonNullableColumns() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsOpenCursorsAcrossCommit() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsOpenCursorsAcrossRollback() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsOpenStatementsAcrossCommit() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsOpenStatementsAcrossRollback() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsOrderByUnrelated() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsOuterJoins() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsPositionedDelete() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsPositionedUpdate() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsResultSetHoldability(int arg0) throws SQLException {
		return arg0 == ResultSet.HOLD_CURSORS_OVER_COMMIT;
	}

	@Override
	public boolean supportsSavepoints() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSchemasInDataManipulation() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSchemasInIndexDefinitions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSchemasInPrivilegeDefinitions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSchemasInProcedureCalls() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSchemasInTableDefinitions() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSelectForUpdate() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsStatementPooling() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsStoredFunctionsUsingCallSyntax() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsStoredProcedures() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSubqueriesInComparisons() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSubqueriesInExists() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSubqueriesInIns() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsSubqueriesInQuantifieds() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsTableCorrelationNames() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsTransactionIsolationLevel(int arg0) throws SQLException {
		return arg0 == Connection.TRANSACTION_NONE || arg0 == Connection.TRANSACTION_READ_UNCOMMITTED;
	}

	@Override
	public boolean supportsTransactions() throws SQLException {
		return true;
	}

	@Override
	public boolean supportsUnion() throws SQLException {
		return false;
	}

	@Override
	public boolean supportsUnionAll() throws SQLException {
		return false;
	}
	private Charset getCharset() {
        String charsetName = connection.getCharset();
        if (charsetName == null || charsetName.isEmpty()) {
            return Charset.forName("UTF-8");
        }
        try {
            return Charset.forName(charsetName);
        } catch (Exception e) {
            return Charset.forName("UTF-8");
        }
    }

    /** getTypeInfo(): one row per DBF field type, with the JDBC type it is reported as. */
    private ResultSet typeInfo() throws SQLException {
        String[] cols = { "TYPE_NAME", "DATA_TYPE", "PRECISION", "LITERAL_PREFIX", "LITERAL_SUFFIX",
            "CREATE_PARAMS", "NULLABLE", "CASE_SENSITIVE", "SEARCHABLE", "UNSIGNED_ATTRIBUTE",
            "FIXED_PREC_SCALE", "AUTO_INCREMENT", "LOCAL_TYPE_NAME", "MINIMUM_SCALE", "MAXIMUM_SCALE",
            "SQL_DATA_TYPE", "SQL_DATETIME_SUB", "NUM_PREC_RADIX" };
        List<Object[]> rows = new ArrayList<>();
        rows.add(typeRow("CHARACTER", Types.CHAR, 254, "'", "'", "length", true, 0, 0));
        rows.add(typeRow("NUMERIC", Types.NUMERIC, 19, null, null, "precision,scale", false, 0, 18));
        rows.add(typeRow("FLOAT", Types.NUMERIC, 19, null, null, "precision,scale", false, 0, 18));
        rows.add(typeRow("DATE", Types.DATE, 8, "#", "#", null, false, 0, 0));
        rows.add(typeRow("LOGICAL", Types.BOOLEAN, 1, null, null, null, false, 0, 0));
        rows.add(typeRow("MEMO", Types.LONGVARCHAR, Integer.MAX_VALUE, "'", "'", null, true, 0, 0));
        rows.sort((a, b) -> Integer.compare((Integer) a[1], (Integer) b[1])); // required order
        return createObjectResultSet(cols, rows);
    }

    private static Object[] typeRow(String name, int jdbcType, int precision, String prefix, String suffix,
            String createParams, boolean caseSensitive, int minScale, int maxScale) {
        return new Object[] { name, jdbcType, precision, prefix, suffix, createParams,
            (int) DatabaseMetaData.typeNullable, caseSensitive, (int) DatabaseMetaData.typeSearchable,
            false, false, false, name, minScale, maxScale, null, null, 10 };
    }
}
