package com.dbf.jdbc.storage;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.sql.SQLException;

import com.dbf.jdbc.storage.io.RecordReader;
import com.dbf.jdbc.storage.memo.MemoResolver;

/**
 * Refactored DbfReader - Now just orchestrates the components
 * Size reduced from ~21KB to ~5KB
 */  
public class DbfReader implements Closeable {
    private final RecordReader recordReader;
    private final DbfHeader header;
    private final FieldDecoder fieldDecoder;
    private final BinaryDeserializer binaryDeserializer;
    private final MemoResolver memoResolver;
    private final Charset charset;
    
    private Object[] currentRowCache;
    private boolean closed = false;
    private boolean matchJet = false;
    private ScanGuard guard;
    
    public DbfReader(String filePath, Charset charset) throws IOException {
        this.charset = charset;
        RandomAccessFile file = new RandomAccessFile(filePath, "r");
        try {
            this.header = new DbfHeader();
            this.header.read(file, charset);

            // The header count is authoritative (dBASE/Clipper), but never read past
            // the records physically present: a header that over-states the file
            // (seen on real data after an interrupted write) would otherwise make a
            // scan fail at the end of the table.
            long physical = Math.max(0,
                (file.length() - header.getHeaderSize()) / header.getRecordSize());
            int recordCount = (int) Math.min(header.getRecordCount(), physical);
            header.setRecordCount(recordCount);

            this.recordReader = new RecordReader(
                file,
                header.getHeaderSize(),
                header.getRecordSize(),
                recordCount,
                header.hasMemo()
            );

            this.fieldDecoder = new FieldDecoder(charset);
            this.binaryDeserializer = new BinaryDeserializer(charset);

            if (header.hasMemo()) {
                this.memoResolver = new MemoResolver(filePath, charset);
            } else {
                this.memoResolver = null;
            }
        } catch (IOException | RuntimeException e) {
            // Don't leak the handle: on Windows an open handle blocks other
            // programs' exclusive operations (PACK, REINDEX) on this table.
            try {
                file.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }
    
    /** {@code matchJet=true}: CHAR values without trailing pad spaces, empty memo = NULL. */
    public void setMatchJet(boolean matchJet) {
        this.matchJet = matchJet;
        fieldDecoder.setTrimTrailingSpaces(matchJet);
        currentRowCache = null;
    }

    /** Checked for every record read, so the owning statement can stop the scan. */
    public void setGuard(ScanGuard guard) {
        this.guard = guard;
    }

    public DbfHeader getHeader() {
        return header;
    }
    
    public boolean next() throws IOException {
        if (guard != null) {
            guard.check();
        }
        boolean hasNext = recordReader.next();
        if (hasNext) {
            currentRowCache = null;
        }
        return hasNext;
    }
    
    public boolean previous() throws IOException {
        boolean hasPrev = recordReader.previous();
        if (hasPrev) {
            currentRowCache = null;
        }
        return hasPrev;
    }
    
    public boolean absolute(int recordNumber) throws IOException {
        if (guard != null) {
            guard.check();
        }
        boolean success = recordReader.absolute(recordNumber);
        if (success) {
            currentRowCache = null;
        }
        return success;
    }
    
    public void beforeFirst() {
        recordReader.beforeFirst();
        currentRowCache = null;
    }
    
    public void afterLast() {
        recordReader.afterLast();
        currentRowCache = null;
    }
    
    public int getCurrentRecord() {
        return recordReader.getCurrentRecordNumber();
    }

    /** Raw bytes of the current record (including the deleted flag), for undo capture. */
    public byte[] getCurrentRecordRaw() {
        byte[] data = recordReader.getCurrentRecordData();
        return data == null ? null : data.clone();
    }
    
    public boolean isDeleted() {
        return recordReader.isCurrentRecordDeleted();
    }
    
    public Object getValue(int columnIndex) throws IOException, SQLException {
        if (recordReader.getCurrentRecordNumber() < 0) {
            throw new IOException("No current record");
        }
        
        Object[] row = getCurrentRow();
        if (columnIndex < 0 || columnIndex >= row.length) {
            return null;
        }
        return row[columnIndex];
    }
    
    public Object getValue(String columnName) throws IOException, SQLException {
        DbfField field = header.getField(columnName);
        if (field == null) return null;
        return getValue(field.getPosition() - 1);
    }

    /** Charset of the text fields. */
    public Charset getCharset() {
        return charset;
    }

    /**
     * Raw fixed-width field text exactly as stored, WITHOUT the trimming that
     * {@link #getValue} applies. Needed to reproduce Clipper index keys, where
     * character fields contribute their full padded width (including leading
     * and trailing spaces). Each byte becomes one character (ISO-8859-1), whatever the
     * connection's charset, so no byte is lost. Returns null if there is no current record.
     */
    public String getRawString(String columnName) throws IOException {
        byte[] recordData = recordReader.getCurrentRecordData();
        if (recordData == null) {
            return null;
        }
        int offset = 1; // skip the deleted flag
        for (DbfField f : header.getFields()) {
            int len = f.getLength();
            if (f.getName().equalsIgnoreCase(columnName)) {
                if (offset + len > recordData.length) {
                    return null;
                }
                return new String(recordData, offset, len,
                    java.nio.charset.StandardCharsets.ISO_8859_1);
            }
            offset += len;
        }
        return null;
    }
    
    private Object[] getCurrentRow() throws IOException, SQLException {
        if (currentRowCache != null) {
            return currentRowCache;
        }
        
        // No-copy buffer: decoded immediately below into currentRowCache and not
        // retained, so we can read the reader's internal buffer directly.
        byte[] recordData = recordReader.getCurrentRecordBuffer();
        if (recordData == null) {
            return null;
        }

        java.util.List<DbfField> fields = header.getFields();
        currentRowCache = new Object[fields.size()];
        
        for (int i = 0; i < fields.size(); i++) {
            DbfField field = fields.get(i);
            
            if (field.getType() == 'M' && memoResolver != null && memoResolver.isAvailable()) {
                int blockNumber = fieldDecoder.getMemoBlockNumber(recordData, field);
                currentRowCache[i] = memoValue(blockNumber);
            } else if (isBinaryType(field.getType())) {
                byte[] fieldData = extractFieldData(recordData, field);
                currentRowCache[i] = binaryDeserializer.deserialize(fieldData, field);
            } else {
                currentRowCache[i] = fieldDecoder.decode(recordData, field);
            }
        }
        
        return currentRowCache;
    }
    
    /**
     * Decodes ONLY the fields flagged true in {@code needed} for the current
     * record; unflagged slots are left null. Same column layout/indexes as
     * {@link #getCurrentRow()} -- callers that never read the skipped columns get
     * identical results while avoiding the cost of decoding them. Reads the
     * record buffer directly (decoded immediately, not retained).
     */
    public Object[] getCurrentRowPruned(boolean[] needed) throws IOException, SQLException {
        byte[] recordData = recordReader.getCurrentRecordBuffer();
        if (recordData == null) {
            return null;
        }
        return decodeRecord(recordData, needed);
    }

    /**
     * Decodes a raw record image (e.g. one re-read under a record lock by
     * {@link DbfWriter#readRecord}) with this table's layout. Only fields
     * flagged in {@code needed} are decoded (null = all); others are left null.
     */
    public Object[] decodeRecord(byte[] recordData, boolean[] needed) throws IOException, SQLException {
        java.util.List<DbfField> fields = header.getFields();
        if (needed == null) {
            needed = new boolean[fields.size()];
            java.util.Arrays.fill(needed, true);
        }
        Object[] row = new Object[fields.size()];
        for (int i = 0; i < fields.size(); i++) {
            if (!needed[i]) {
                continue;
            }
            row[i] = decodeField(recordData, fields.get(i));
        }
        return row;
    }

    private Object decodeField(byte[] recordData, DbfField field) throws IOException, SQLException {
        if (field.getType() == 'M' && memoResolver != null && memoResolver.isAvailable()) {
            return memoValue(fieldDecoder.getMemoBlockNumber(recordData, field));
        }
        if (isBinaryType(field.getType())) {
            return binaryDeserializer.deserialize(extractFieldData(recordData, field), field);
        }
        return fieldDecoder.decode(recordData, field);
    }

    /** A WHERE test on a decoded row. */
    public interface RowTest {
        boolean matches(Object[] row, int recno) throws SQLException;
    }

    /**
     * The current record, or null if it fails {@code test}. Only the columns the test reads
     * are decoded first; the others are decoded just for records that pass. A search that
     * finds a few rows in a wide table then costs little more than reading the file.
     *
     * @param testColumns columns the test reads (null = unknown, decode everything first)
     * @param needed      columns the caller wants (null = all)
     */
    public Object[] getCurrentRowIf(RowTest test, boolean[] testColumns, boolean[] needed)
            throws IOException, SQLException {
        Object[] row = getCurrentRowPruned(testColumns == null ? needed : testColumns);
        if (row == null || !test.matches(row, getCurrentRecord() + 1)) {
            return null;
        }
        if (testColumns != null) {
            byte[] recordData = recordReader.getCurrentRecordBuffer();
            java.util.List<DbfField> fields = header.getFields();
            for (int i = 0; i < row.length; i++) {
                if (!testColumns[i] && (needed == null || needed[i])) {
                    row[i] = decodeField(recordData, fields.get(i));
                }
            }
        }
        return row;
    }

    /** The memo text; with {@code matchJet} an empty memo is NULL, as in Jet. */
    private String memoValue(int blockNumber) throws IOException, SQLException {
        String memo = memoResolver.resolveMemo(blockNumber);
        return matchJet && memo != null && memo.isEmpty() ? null : memo;
    }

    private byte[] extractFieldData(byte[] recordData, DbfField field) {
        int offset = field.getOffset();
        int length = field.getLength();
        byte[] data = new byte[length];
        System.arraycopy(recordData, offset, data, 0, length);
        return data;
    }
    
    private boolean isBinaryType(char type) {
        return type == 'I' || type == 'O' || type == 'Y' || type == 'T' || type == 'B';
    }
    
    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                recordReader.close();
            } finally {
                if (memoResolver != null) {
                    memoResolver.close();
                }
            }
        }
    }
}