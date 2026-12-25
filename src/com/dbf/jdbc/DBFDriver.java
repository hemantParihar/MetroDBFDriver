package com.dbf.jdbc;

import java.io.File;
import java.sql.*;
import java.util.Properties;
import java.util.logging.Logger;

import com.dbf.jdbc.lock.LockScheme;
import com.dbf.jdbc.tx.JournalMode;

/**
 * JDBC Driver for DBF (dBase/FoxPro) files
 * 
 * URL format: jdbc:dbf:/path/to/directory
 * Example: jdbc:dbf:/home/user/data
 */
public class DBFDriver implements Driver {
    
    static {
        try {
            DriverManager.registerDriver(new DBFDriver());
        } catch (SQLException e) {
            throw new RuntimeException("Failed to register DBFDriver", e);
        }
    }
    
    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        if (url == null) {
            throw new SQLException("URL must not be null", "08001");
        }
        if (!acceptsURL(url)) {
            return null;
        }
        
        // Extract path from URL, splitting off any ;key=value options.
        String raw = url.substring("jdbc:dbf:".length());
        Properties merged = new Properties();
        if (info != null) {
            merged.putAll(info);
        }
        java.util.List<String> unknown = new java.util.ArrayList<>();
        String path = raw;
        int opt = raw.indexOf(';');
        if (opt >= 0) {
            path = raw.substring(0, opt);
            for (String pair : raw.substring(opt + 1).split(";")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    throw new SQLException("Malformed URL option '" + pair + "' (expected name=value)", "HY024");
                }
                String name = pair.substring(0, eq).trim();
                if (!OPTIONS.contains(name)) {
                    unknown.add(name);
                }
                merged.setProperty(name, pair.substring(eq + 1).trim());
            }
        }
        // URL forms like "jdbc:dbf:/D:/data" carry a leading slash before the
        // drive letter -- strip it on Windows. But leave UNC network paths
        // ("//server/share/dir" or "\\server\share\dir") intact: multi-user
        // deployments point the driver at a shared folder over SMB.
        if (path.startsWith("/") && !path.startsWith("//")
                && File.separatorChar == '\\'
                && path.length() > 2 && path.charAt(2) == ':') {
            path = path.substring(1);
        }

        // Validate path exists
        File dir = new File(path);
        if (!dir.exists() || !dir.isDirectory()) {
            throw new SQLException("Invalid DBF directory: " + path, "08001");
        }

        // Get charset from properties or default to UTF-8. Reject an unknown name
        // up front: silently falling back would decode (and on UPDATE re-encode)
        // text in the wrong code page.
        String charset = merged.getProperty("charset", "UTF-8");
        try {
            java.nio.charset.Charset.forName(charset.trim());
        } catch (RuntimeException e) {
            throw new SQLException("Unsupported charset '" + charset
                + "' (use e.g. Cp437, Cp850, Cp1252, ISO-8859-1 or UTF-8)", "HY024", e);
        }
        charset = charset.trim();

        DBFConnection conn = new DBFConnection(path, charset);

        // Index flags, both OFF by default (opt-in). "index=on" is a shortcut
        // to enable index reads; "index=off" forces everything off; "indexRead"
        // and "indexWrite" override individually.
        String master = merged.getProperty("index", "");
        boolean masterOff = "off".equalsIgnoreCase(master);
        boolean masterOn = "on".equalsIgnoreCase(master);
        conn.setIndexRead(!masterOff
            && parseBool(merged, "indexRead", masterOn));
        conn.setIndexWrite(!masterOff
            && parseBool(merged, "indexWrite", false));

        // matchJet=true: read and compare text as the Microsoft dBase (Jet) driver
        // does (no trailing pad spaces). Default off: values exactly as stored.
        conn.setMatchJet(parseBool(merged, "matchJet", false));

        // Write-lock scheme. Default "clipper" (DBFNTX byte-range lock on the
        // .dbf) so writes coordinate with a running Clipper app (e.g. METRO).
        // "clipper2" = ntxlock2 large-file scheme; "sidecar"/"none" = the private
        // <table>.dbf.lck file (no coordination with native apps).
        // A misspelt scheme must fail: locking the wrong bytes protects nothing.
        try {
            conn.setLockScheme(LockScheme.parse(
                merged.getProperty("lockScheme", merged.getProperty("lock"))));
        } catch (IllegalArgumentException e) {
            throw new SQLException(e.getMessage(), "HY024", e);
        }

        // Crash protection of manual transactions
        try {
            conn.setJournalMode(JournalMode.parse(merged.getProperty("journal")));
        } catch (IllegalArgumentException e) {
            throw new SQLException(e.getMessage(), "HY024", e);
        }

        // How long a write waits for a record/table locked by another program
        // (e.g. a METRO user editing that record) before failing with HYT00.
        String timeout = merged.getProperty("lockTimeout");
        if (timeout != null && !timeout.trim().isEmpty()) {
            try {
                conn.setLockTimeout(Long.parseLong(timeout.trim()));
            } catch (NumberFormatException e) {
                throw new SQLException("Invalid lockTimeout '" + timeout
                    + "' (milliseconds; -1 = wait forever, 0 = no wait)", "HY024", e);
            }
        }
        for (String name : unknown) {
            // a misspelt option must not pass unnoticed
            conn.addWarning(new SQLWarning("Unknown connection option ignored: " + name
                + " (known: " + String.join(", ", OPTIONS) + ")", "01S00"));
        }
        conn.recover();
        return conn;
    }

    private static final java.util.List<String> OPTIONS = java.util.Arrays.asList("charset", "matchJet",
        "lockScheme", "lock", "lockTimeout", "index", "indexRead", "indexWrite", "journal", "user", "password");

    private static boolean parseBool(Properties options, String name, boolean defaultValue) throws SQLException {
        String value = options.getProperty(name);
        if (value == null || value.trim().isEmpty()) return defaultValue;
        switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "true":
            case "on":
            case "yes":
            case "1":
                return true;
            case "false":
            case "off":
            case "no":
            case "0":
                return false;
            default:
                throw new SQLException("Invalid value '" + value + "' for option " + name
                    + " (use true or false)", "HY024");
        }
    }

    @Override
    public boolean acceptsURL(String url) throws SQLException {
        return url != null && url.startsWith("jdbc:dbf:");
    }
    
    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        DriverPropertyInfo charset = new DriverPropertyInfo("charset", "UTF-8");
        charset.description = "Code page of CHAR/MEMO data (Clipper data is often Cp437/Cp850/Cp1252)";
        DriverPropertyInfo lockScheme = new DriverPropertyInfo("lockScheme", "clipper");
        lockScheme.description = "Write locking: clipper (DBFNTX), clipper2 (ntxlock2) or sidecar";
        lockScheme.choices = new String[] { "clipper", "clipper2", "sidecar" };
        DriverPropertyInfo lockTimeout = new DriverPropertyInfo("lockTimeout",
            String.valueOf(DBFConnection.DEFAULT_LOCK_TIMEOUT_MS));
        lockTimeout.description = "Max ms to wait for a locked record/table (-1 = forever, 0 = no wait)";
        DriverPropertyInfo indexRead = new DriverPropertyInfo("indexRead", "off");
        indexRead.description = "Use Clipper .NTX indexes to answer queries";
        indexRead.choices = new String[] { "on", "off" };
        DriverPropertyInfo indexWrite = new DriverPropertyInfo("indexWrite", "off");
        indexWrite.description = "Maintain Clipper .NTX indexes on INSERT/UPDATE/DELETE";
        indexWrite.choices = new String[] { "on", "off" };
        DriverPropertyInfo matchJet = new DriverPropertyInfo("matchJet", "false");
        matchJet.description = "true: CHAR values lose trailing spaces and comparisons ignore them, "
            + "like the Microsoft dBase (Jet) driver; false: exactly as stored";
        matchJet.choices = new String[] { "true", "false" };
        DriverPropertyInfo[] all = { charset, lockScheme, lockTimeout, indexRead, indexWrite, matchJet };
        for (DriverPropertyInfo p : all) {
            if (info != null && info.getProperty(p.name) != null) {
                p.value = info.getProperty(p.name);
            }
        }
        return all;
    }
    
    /** Driver version -- single source of truth (also used by DatabaseMetaData). See CHANGELOG.md. */
    public static final String VERSION = "1.6.0";
    public static final int MAJOR_VERSION = 1;
    public static final int MINOR_VERSION = 6;

    @Override
    public int getMajorVersion() {
        return MAJOR_VERSION;
    }

    @Override
    public int getMinorVersion() {
        return MINOR_VERSION;
    }
    
    @Override
    public boolean jdbcCompliant() {
        return false;
    }
    
    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("getParentLogger not supported");
    }
}