package com.dbf.jdbc.storage;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.dbf.jdbc.lock.RegionLock;
import com.dbf.jdbc.storage.memo.MemoFile;

/**
 * Writes records to a DBF file: bulk appends, in-place field updates that rewrite only the
 * changed bytes, soft deletes, memo (.DBT/.FPT) blocks and header record-count updates. Writing
 * is coordinated by the caller's locks ({@link com.dbf.jdbc.lock}); one writer per statement.
 */
public class DbfWriter implements Closeable {
    private final RandomAccessFile file;
    private final DbfHeader header;
    private final Charset charset;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantReadWriteLock fileLock = new ReentrantReadWriteLock();
    
    // Memo support
    private MemoFile memoFile;
    private boolean hasMemo = false;
    
    public DbfWriter(String filePath, Charset charset) throws IOException {
        // "rw" would silently create an empty file for a misspelled table name
        // and leave a broken 0-byte .dbf behind; tables are created only by
        // createTable().
        if (!new File(filePath).isFile()) {
            throw new java.io.FileNotFoundException("Table file not found: " + filePath);
        }
        this.file = new RandomAccessFile(filePath, "rw");
        this.charset = charset;
        
        this.header = new DbfHeader();
        try {
            // a damaged header (or a file too short to have one) is an error, never rewritten
            this.header.read(this.file, charset);
            // Initialize memo file if needed (created if missing)
            if (header.hasMemo()) {
                this.memoFile = new MemoFile(filePath, charset, true);
                this.hasMemo = this.memoFile.hasMemoFile();
            }
        } catch (IOException | RuntimeException e) {
            try {
                this.file.close(); // an open handle would block PACK/REINDEX elsewhere
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    // Problems that do not stop a write but lose text, one message per column.
    private final java.util.Map<String, String> lossyColumns = new java.util.LinkedHashMap<>();

    /** Messages about text values that were cut to the column width or not encodable. */
    public java.util.Collection<String> getLossyColumns() {
        return lossyColumns.values();
    }

    /**
     * The value's bytes in the table's code page, cut to {@code max} bytes at a character
     * boundary (a multi-byte character is never split) and blank-padded.
     */
    private byte[] encodeText(String text, DbfField field) {
        int max = field.getLength();
        byte[] encoded = text.getBytes(charset);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 127) {
                if (!charset.newEncoder().canEncode(text)) {
                    lossyColumns.putIfAbsent(field.getName(), "Column " + field.getName()
                        + ": some characters do not exist in " + charset.name() + " and were stored as '?'");
                }
                break;
            }
        }
        if (encoded.length <= max) {
            return padRight(encoded, max);
        }
        java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(max);
        java.nio.CharBuffer in = java.nio.CharBuffer.wrap(text);
        charset.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE).encode(in, out, true);
        if (!in.toString().trim().isEmpty()) { // dropping only pad spaces loses nothing
            lossyColumns.putIfAbsent(field.getName(), "Column " + field.getName()
                + ": value cut to the column width of " + max + " bytes");
        }
        return padRight(Arrays.copyOf(out.array(), out.position()), max);
    }

    /** Throws if {@code value} cannot be stored in the field; writes nothing. */
    public void checkValue(int fieldIndex, Object value) throws IOException {
        DbfField field = header.getFields().get(fieldIndex);
        if (field.getType() != DbfFormat.FIELD_TYPE_MEMO) { // encoding a memo would append it
            formatValue(value, field);
        }
    }

    /**
     * Creates a new, empty DBF table in dBASE III PLUS format
     * (version 0x03, or 0x83 plus an empty .DBT memo file when a memo
     * column is present).
     */
    public static void createTable(String filePath, List<DbfField> fields, Charset charset)
            throws IOException {
        validateTableStructure(fields);

        boolean hasMemoField = false;
        for (DbfField field : fields) {
            if (field.getType() == DbfFormat.FIELD_TYPE_MEMO) {
                hasMemoField = true;
                break;
            }
        }

        DbfHeader newHeader = new DbfHeader();
        // Version byte sourced from the central version table (dBASE III:
        // 0x03, or 0x83 when a memo file is present).
        newHeader.setVersion((byte) DbfVersion.DBASE_3.versionByte(hasMemoField));
        newHeader.setLastUpdate(new java.util.Date());
        newHeader.setRecordCount(0);
        newHeader.setFields(new ArrayList<>(fields));

        try (RandomAccessFile out = new RandomAccessFile(filePath, "rw")) {
            out.setLength(0);
            newHeader.write(out, charset);
            out.writeByte(0x1A); // end-of-file marker
        }

        if (hasMemoField) {
            // Empty dBASE III .DBT: 512-byte header whose first 4 bytes
            // (little-endian) point at the next free block
            String memoPath = filePath.substring(0, filePath.length() - 4) + ".dbt";
            try (RandomAccessFile memo = new RandomAccessFile(memoPath, "rw")) {
                memo.setLength(0);
                byte[] memoHeader = new byte[512];
                memoHeader[0] = 1; // next free block = 1 (block 0 is this header)
                memoHeader[16] = 0x03; // dBASE III version marker
                memo.write(memoHeader);
            }
        }
    }

    /**
     * Guards against structurally impossible tables. The record length and
     * field count are both stored in fixed-width header fields, so a table
     * whose total record width exceeds 65535 bytes (or whose descriptor
     * area exceeds 65535 bytes) cannot be represented. Mirrors the DANS DBF
     * library's RecordTooLargeException / InvalidFieldLengthException.
     */
    private static void validateTableStructure(List<DbfField> fields)
            throws DbfValidationException {
        if (fields == null || fields.isEmpty()) {
            throw new DbfValidationException("A table must have at least one column",
                "42000");
        }

        // 1 deletion-flag byte plus the sum of all field widths
        long recordLength = 1;
        for (DbfField field : fields) {
            if (field.getLength() <= 0 || field.getLength() > 255) {
                throw new DbfValidationException("Invalid length " + field.getLength()
                    + " for column " + field.getName(), "42000");
            }
            recordLength += field.getLength();
        }
        if (recordLength > 0xFFFF) {
            throw new DbfValidationException("Record length " + recordLength
                + " bytes exceeds the DBF maximum of 65535", "54000");
        }

        // Header length (32-byte info block + 32 bytes per field + terminator)
        // is also a 16-bit field
        long headerLength = 32L + 32L * fields.size() + 1;
        if (headerLength > 0xFFFF) {
            throw new DbfValidationException("Too many columns (" + fields.size()
                + "): the header would exceed 65535 bytes", "54000");
        }
    }

    

    // Modify insertRecord to return the record number:
    /** DBF files end with a single 0x1A end-of-file marker. */
    private static final byte EOF_MARKER = 0x1A;

    /**
     * Updates only the record count and last-update date in the fixed header
     * (bytes 1..7), as Harbour's {@code hb_dbfWriteDBHeader()} does. The field
     * descriptors written by the creating program (Clipper, FoxPro, ...) are
     * never re-serialized on a data write, so bytes we don't model survive.
     */
    private void writeCountAndDate(int recordCount) throws IOException {
        java.time.LocalDate today = java.time.LocalDate.now();
        byte[] b = new byte[7];
        b[0] = (byte) (today.getYear() - 1900);
        b[1] = (byte) today.getMonthValue();
        b[2] = (byte) today.getDayOfMonth();
        b[3] = (byte) recordCount;
        b[4] = (byte) (recordCount >>> 8);
        b[5] = (byte) (recordCount >>> 16);
        b[6] = (byte) (recordCount >>> 24);
        file.seek(1);
        file.write(b);
        header.setRecordCount(recordCount);
    }

    /** Bulk-write buffer target (bytes); records are flushed in chunks of this size. */
    private static final int INSERT_CHUNK_BYTES = 1 << 20; // 1 MB

    /**
     * Inserts many records. The records are serialized into a bounded in-memory
     * buffer and written to disk in large chunks -- ONE positioned write per
     * ~1 MB, then a single {@code setLength} and a single header rewrite -- so a
     * batch of N rows costs O(N/chunk) syscalls instead of N. Returns the
     * 1-based record number of each inserted row.
     */
    public int[] insertRecords(List<Object[]> rows) throws IOException {
        return insertRecords(rows, null);
    }

    /** Called with new records just before they are written to the table. */
    public interface AppendListener {
        void beforeAppend(int firstRecno, byte[] records, int count) throws IOException;
    }

    /** As {@link #insertRecords(List)}; {@code listener} may be null. */
    public int[] insertRecords(List<Object[]> rows, AppendListener listener) throws IOException {
        fileLock.writeLock().lock();
        try {
            int n = rows.size();
            int[] recordNumbers = new int[n];
            if (n == 0) {
                return recordNumbers;
            }
            int recordSize = header.getRecordSize();
            int startCount = getRecordCount();
            long offset = header.getHeaderSize() + (long) startCount * recordSize;

            int rowsPerChunk = Math.max(1, INSERT_CHUNK_BYTES / recordSize);
            byte[] buffer = new byte[Math.min(n, rowsPerChunk) * recordSize];
            int inBuf = 0;
            for (int i = 0; i < n; i++) {
                byte[] rec = createRecordData(rows.get(i)); // also appends any memo blocks
                rec[0] = DbfFormat.RECORD_ACTIVE;
                System.arraycopy(rec, 0, buffer, inBuf * recordSize, recordSize);
                recordNumbers[i] = startCount + i + 1;
                if (++inBuf == rowsPerChunk || i == n - 1) { // one bulk write per chunk
                    int first = i + 1 - inBuf; // index in rows
                    if (listener != null) {
                        listener.beforeAppend(startCount + first + 1, buffer, inBuf);
                    }
                    file.seek(offset + (long) first * recordSize);
                    file.write(buffer, 0, inBuf * recordSize);
                    inBuf = 0;
                }
            }
            file.writeByte(EOF_MARKER);
            file.setLength(offset + (long) n * recordSize + 1); // one setLength for the whole batch

            // Data first, header count last: a crash in between leaves the new
            // rows invisible rather than exposing half-written records.
            writeCountAndDate(startCount + n);
            return recordNumbers;
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    /** The records as they are stored, one after the other. Memo texts are written to the memo file. */
    public byte[] encodeRecords(List<Object[]> rows) throws IOException {
        fileLock.writeLock().lock();
        try {
            int recordSize = header.getRecordSize();
            byte[] records = new byte[rows.size() * recordSize];
            for (int i = 0; i < rows.size(); i++) {
                byte[] record = createRecordData(rows.get(i));
                record[0] = DbfFormat.RECORD_ACTIVE;
                System.arraycopy(record, 0, records, i * recordSize, recordSize);
            }
            return records;
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    /** Appends records made by {@link #encodeRecords}. */
    public void appendRecords(byte[] records) throws IOException {
        fileLock.writeLock().lock();
        try {
            int count = getRecordCount();
            long offset = header.getHeaderSize() + (long) count * header.getRecordSize();
            file.seek(offset);
            file.write(records);
            file.writeByte(EOF_MARKER);
            file.setLength(offset + records.length + 1);
            writeCountAndDate(count + records.length / header.getRecordSize()); // last, as in insertRecords
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    public boolean deleteRecord(int recordNumber) throws IOException {
        fileLock.writeLock().lock();
        try {
            return doDelete(recordNumber) > 0;
        } finally {
            fileLock.writeLock().unlock();
        }
    }
    
    private int doDelete(int recordNumber) throws IOException {
        if (!recordExists(recordNumber)) {
            return 0;
        }
        
        long offset = header.getHeaderSize() + (long) (recordNumber - 1) * header.getRecordSize();
        file.seek(offset);
        file.writeByte(DbfFormat.RECORD_DELETED);
        return 1;
    }
    
    private byte[] readRecordData(int recordIndex) throws IOException {
        long offset = header.getHeaderSize() + (long) recordIndex * header.getRecordSize();
        byte[] data = new byte[header.getRecordSize()];
        file.seek(offset);
        file.readFully(data);
        return data;
    }
    
    private byte[] createRecordData(Object[] values) throws IOException {
        byte[] data = new byte[header.getRecordSize()];
        data[0] = DbfFormat.RECORD_ACTIVE;
        
        List<DbfField> fields = header.getFields();
        int fieldCount = Math.min(fields.size(), values.length);
        
        for (int i = 0; i < fieldCount; i++) {
            DbfField field = fields.get(i);
            Object value = values[i];
            byte[] fieldData = formatValue(value, field);
            
            int offset = field.getOffset();
            int length = Math.min(fieldData.length, field.getLength());
            System.arraycopy(fieldData, 0, data, offset, length);
        }
        
        return data;
    }
    
    private byte[] formatValue(Object value, DbfField field) throws IOException {
        if (value == null) {
            // Binary integers have no "blank" form; spaces would read back as 538976288.
            return field.getType() == DbfFormat.FIELD_TYPE_INTEGER
                ? new byte[field.getLength()] : spaces(field.getLength());
        }
        
        String str;
        switch (field.getType()) {
            case DbfFormat.FIELD_TYPE_CHARACTER:
                return encodeText(value.toString(), field);
                
            case DbfFormat.FIELD_TYPE_NUMERIC:
            case DbfFormat.FIELD_TYPE_FLOAT:
                Number num;
                if (value instanceof Number) {
                    num = (Number) value;
                } else {
                    // Strings must actually be numeric - never store text
                    // in a numeric field
                    String text = value.toString().trim();
                    if (text.isEmpty()) {
                        return spaces(field.getLength());
                    }
                    try {
                        num = new java.math.BigDecimal(text);
                    } catch (NumberFormatException e) {
                        throw new DbfValidationException("Value '" + text
                            + "' is not numeric (column " + field.getName() + ")",
                            DbfValidationException.DATA_MISMATCH);
                    }
                }
                // Format without java.util.Formatter (which re-parses a freshly
                // built format string on every field of every row -- a major
                // batch-insert cost). Produces the identical right-justified,
                // space-padded text that "%<len>d" / "%<len>.<dec>f" did.
                if (field.getDecimalCount() == 0 && (num instanceof Long || num instanceof Integer
                        || num instanceof Short || num instanceof Byte)) {
                    str = Long.toString(num.longValue());
                } else if (!(num instanceof Double || num instanceof Float)) {
                    // exact types keep every digit (a double holds only 15-17)
                    str = new java.math.BigDecimal(num.toString())
                        .setScale(field.getDecimalCount(), java.math.RoundingMode.HALF_UP).toPlainString();
                } else {
                    double d = num.doubleValue();
                    if (Double.isNaN(d) || Double.isInfinite(d)) {
                        throw new DbfValidationException("Value " + num + " is not a finite number"
                            + " (column " + field.getName() + ")",
                            DbfValidationException.NUMERIC_OUT_OF_RANGE);
                    }
                    // BigDecimal.valueOf(d) == new BigDecimal(Double.toString(d)),
                    // i.e. the shortest round-trip decimal -- the same basis the
                    // JDK Formatter uses, so HALF_UP here matches "%.Nf" exactly
                    // (e.g. 1.005 -> "1.01", 2.675 -> "2.68").
                    str = java.math.BigDecimal.valueOf(d)
                        .setScale(field.getDecimalCount(), java.math.RoundingMode.HALF_UP)
                        .toPlainString();
                    // BigDecimal has no signed zero, but Formatter keeps the sign
                    // ("%.2f" of -0.001 -> "-0.00"). Match it for byte-identical output.
                    if (field.getDecimalCount() > 0 && str.charAt(0) != '-'
                            && (Double.doubleToRawLongBits(d) & Long.MIN_VALUE) != 0L) {
                        str = "-" + str;
                    }
                }
                // Truncating digits would silently corrupt the value
                if (str.length() > field.getLength()) {
                    throw new DbfValidationException("Value " + num + " does not fit column "
                        + field.getName() + " " + field.getType() + "(" + field.getLength()
                        + (field.getDecimalCount() > 0 ? "," + field.getDecimalCount() : "") + ")",
                        DbfValidationException.NUMERIC_OUT_OF_RANGE);
                }
                return padLeft(str.getBytes(charset), field.getLength());

            case DbfFormat.FIELD_TYPE_DATE:
                if (value instanceof java.sql.Date) {
                    // Calendar-free fast path for the common JDBC date type.
                    java.time.LocalDate d = ((java.sql.Date) value).toLocalDate();
                    str = String.format(java.util.Locale.ROOT, "%04d%02d%02d", d.getYear(), d.getMonthValue(), d.getDayOfMonth());
                } else if (value instanceof java.time.LocalDate) {
                    java.time.LocalDate d = (java.time.LocalDate) value;
                    str = String.format(java.util.Locale.ROOT, "%04d%02d%02d", d.getYear(), d.getMonthValue(), d.getDayOfMonth());
                } else if (value instanceof java.util.Date) {
                    str = new SimpleDateFormat("yyyyMMdd", java.util.Locale.ROOT).format((java.util.Date) value);
                } else {
                    // Accept yyyyMMdd or yyyy-MM-dd strings; reject the rest
                    String text = value.toString().trim();
                    if (text.isEmpty()) {
                        return spaces(field.getLength());
                    }
                    String digits = text.replace("-", "");
                    if (!digits.matches("\\d{8}")) {
                        throw new DbfValidationException("Invalid date '" + text
                            + "' for column " + field.getName()
                            + " (expected yyyy-MM-dd or yyyyMMdd)",
                            DbfValidationException.INVALID_DATETIME);
                    }
                    str = digits;
                }
                return str.getBytes(charset);
                
            case DbfFormat.FIELD_TYPE_LOGICAL:
                boolean bool = false;
                if (value instanceof Boolean) {
                    bool = (Boolean) value;
                } else if (value instanceof String) {
                    String s = ((String) value).toUpperCase(java.util.Locale.ROOT);
                    bool = s.equals("Y") || s.equals("T") || s.equals("TRUE");
                }
                // 'T'/'F' is what Clipper, Harbour, dBASE and FoxPro write.
                return new byte[] { (byte) (bool ? 'T' : 'F') };

            case DbfFormat.FIELD_TYPE_INTEGER: {
                // Visual FoxPro 'I' is a 4-byte little-endian binary integer (the
                // reader decodes it that way); writing ASCII digits corrupted it.
                long l;
                if (value instanceof Number) {
                    l = ((Number) value).longValue();
                } else {
                    try {
                        l = Long.parseLong(value.toString().trim());
                    } catch (NumberFormatException e) {
                        throw new DbfValidationException("Value '" + value + "' is not an integer"
                            + " (column " + field.getName() + ")", DbfValidationException.DATA_MISMATCH);
                    }
                }
                if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
                    throw new DbfValidationException("Value " + l + " does not fit integer column "
                        + field.getName(), DbfValidationException.NUMERIC_OUT_OF_RANGE);
                }
                int iv = (int) l;
                byte[] b = new byte[Math.max(4, field.getLength())];
                b[0] = (byte) iv;
                b[1] = (byte) (iv >>> 8);
                b[2] = (byte) (iv >>> 16);
                b[3] = (byte) (iv >>> 24);
                return b;
            }
                
            case DbfFormat.FIELD_TYPE_MEMO:
                if (memoFile != null && hasMemo) {
                    return writeMemo(value.toString(), field);
                }
                return spaces(field.getLength());
                
            default:
                return encodeText(value.toString(), field);
        }
    }
    
    private byte[] writeMemo(String text, DbfField field) throws IOException {
        int blockNumber = memoFile.writeMemo(text);
        // dBASE stores the block number as right-aligned ASCII digits
        String blockText = String.format(java.util.Locale.ROOT, "%" + field.getLength() + "d", blockNumber);
        return blockText.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }
    
    private byte[] spaces(int length) {
        byte[] result = new byte[length];
        Arrays.fill(result, (byte) ' ');
        return result;
    }
    
    private byte[] padRight(byte[] data, int length) {
        if (data.length >= length) return data;
        byte[] result = new byte[length];
        System.arraycopy(data, 0, result, 0, data.length);
        Arrays.fill(result, data.length, length, (byte) ' ');
        return result;
    }
    
    private byte[] padLeft(byte[] data, int length) {
        if (data.length >= length) return data;
        byte[] result = new byte[length];
        int offset = length - data.length;
        System.arraycopy(data, 0, result, offset, data.length);
        Arrays.fill(result, 0, offset, (byte) ' ');
        return result;
    }
    
    /**
     * The table's record count as it is on disk NOW: the header count (which
     * another program may have advanced since this writer opened), clamped to
     * the records physically present. Matches what readers see, and is where
     * appends go -- stray bytes past the header count (left by an interrupted
     * write) are overwritten instead of being resurrected as rows.
     */
    /** Number of records in the file now. */
    public int getRecordCount() throws IOException {
        return (int) RegionLock.authoritativeRecordCount(file);
    }

    // ==================== record-level access (UPDATE / DELETE) ====================

    // Highest record count seen so far. Records never disappear while the
    // caller holds their locks (PACK/ZAP need exclusive use), so a record at or
    // below this count exists without re-reading the header (3 syscalls).
    private int knownRecordCount = 0;

    private boolean recordExists(int recno) throws IOException {
        if (recno < 1) {
            return false;
        }
        if (recno <= knownRecordCount) {
            return true;
        }
        knownRecordCount = getRecordCount();
        return recno <= knownRecordCount;
    }

    /** Fresh copy of record {@code recno} (1-based) read from disk, or null if out of range. */
    public byte[] readRecord(int recno) throws IOException {
        fileLock.readLock().lock();
        try {
            if (!recordExists(recno)) {
                return null;
            }
            return readRecordData(recno - 1);
        } finally {
            fileLock.readLock().unlock();
        }
    }

    /**
     * Returns a copy of {@code base} in which only the given fields are
     * re-encoded from {@code values}; every other byte (other fields, memo
     * pointers, the deleted flag, bytes this driver does not model) is kept
     * exactly as it was. This is how xBase engines update a record (Harbour's
     * PUTVALUE patches one field in the record buffer), and it guarantees an
     * UPDATE never alters data it was not asked to change.
     */
    public byte[] encodeFields(byte[] base, int[] fieldIndexes, Object[] values) throws IOException {
        byte[] out = base.clone();
        List<DbfField> fields = header.getFields();
        for (int k = 0; k < fieldIndexes.length; k++) {
            DbfField field = fields.get(fieldIndexes[k]);
            byte[] data = formatValue(values[k], field);
            int offset = field.getOffset();
            int length = field.getLength();
            Arrays.fill(out, offset, offset + length, (byte) ' ');
            System.arraycopy(data, 0, out, offset, Math.min(data.length, length));
        }
        return out;
    }

    /** Writes a complete record image (as produced by {@link #encodeFields}) to record {@code recno}. */
    public void writeRecord(int recno, byte[] data) throws IOException {
        if (data.length != header.getRecordSize()) {
            throw new IOException("Record image is " + data.length + " bytes, expected "
                + header.getRecordSize());
        }
        fileLock.writeLock().lock();
        try {
            if (!recordExists(recno)) {
                throw new IOException("Record " + recno + " does not exist");
            }
            file.seek(header.getHeaderSize() + (long) (recno - 1) * header.getRecordSize());
            file.write(data);
        } finally {
            fileLock.writeLock().unlock();
        }
    }
    
    public DbfHeader getHeader() { return header; }
    public Charset getCharset() { return charset; }

    /** Rewrites the header in place (e.g. after a column rename). */
    public void flushHeader() throws IOException {
        fileLock.writeLock().lock();
        try {
            header.write(file, charset);
        } finally {
            fileLock.writeLock().unlock();
        }
    }
    
    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            file.close();
            if (memoFile != null) {
                memoFile.close();
            }
        }
    }
}