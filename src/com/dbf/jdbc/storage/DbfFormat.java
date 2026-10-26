package com.dbf.jdbc.storage;

/**
 * DBF file format constants
 * Based on public DBF specification (XBase file format)
 */
public final class DbfFormat {
    public static final byte DBF_III_PLUS_NO_MEMO = 0x03;    // dBASE III PLUS no memo
    
    // Field types
    public static final char FIELD_TYPE_CHARACTER = 'C';
    public static final char FIELD_TYPE_NUMERIC = 'N';
    public static final char FIELD_TYPE_FLOAT = 'F';
    public static final char FIELD_TYPE_DATE = 'D';
    public static final char FIELD_TYPE_LOGICAL = 'L';
    public static final char FIELD_TYPE_MEMO = 'M';
    public static final char FIELD_TYPE_INTEGER = 'I';
    public static final int FIELD_DESCRIPTOR_SIZE = 32;
    public static final int TERMINATOR = 0x0D;
    
    // Record flags
    public static final byte RECORD_ACTIVE = 0x20;
    public static final byte RECORD_DELETED = 0x2A;
    ;
    
    private DbfFormat() {}
}