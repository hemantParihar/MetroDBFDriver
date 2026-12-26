package com.dbf.jdbc.tx;

import java.util.Locale;

/** Crash protection of manual transactions ({@code journal=} connection option). */
public enum JournalMode {
    /** Survives a killed program and a power cut: the journal is forced to the disk before each change. */
    ON,
    /** Survives a killed program, not a power cut in the middle of it: the disk is waited for only at commit. */
    FAST,
    /** No journal: changes of an interrupted transaction stay in the files. */
    OFF;

    public static JournalMode parse(String value) {
        if (value == null || value.trim().isEmpty()) {
            return ON;
        }
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "on":
            case "true":
                return ON;
            case "fast":
                return FAST;
            case "off":
            case "false":
                return OFF;
            default:
                throw new IllegalArgumentException("Unknown journal mode '" + value + "' (use on, fast or off)");
        }
    }
}
