package com.dbf.jdbc.tx;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;

import com.dbf.jdbc.lock.RegionLock;

/**
 * Record-level access to a .dbf for undoing changes. The caller holds the table lock.
 *
 * <p>Reads fetch a block at a time, and records written one after the other are collected, so a
 * large undo needs few disk operations. Therefore do not read a record again after writing it,
 * and finish with {@link #truncate} or {@link #sync}, which write what was collected.
 */
final class TableFile implements AutoCloseable {
    private static final int SECTOR = 512; // the smallest unit a disk writes
    private static final int BLOCK_BYTES = 1 << 20;

    final int headerSize;
    final int recordSize;
    private final RandomAccessFile file;

    private byte[] block;
    private long blockStart;
    private int blockCount;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private long pendingStart;
    private long nextWrite = -1;

    TableFile(String path) throws IOException {
        if (!new File(path).isFile()) {
            throw new FileNotFoundException(path + " is no longer there"); // "rw" would create it
        }
        file = new RandomAccessFile(path, "rw");
        try {
            byte[] h = new byte[32];
            file.readFully(h);
            headerSize = (h[8] & 0xFF) | ((h[9] & 0xFF) << 8);
            recordSize = (h[10] & 0xFF) | ((h[11] & 0xFF) << 8);
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    long recordCount() throws IOException {
        return RegionLock.authoritativeRecordCount(file);
    }

    byte[] read(long recno) throws IOException {
        if (recno < blockStart || recno >= blockStart + blockCount) {
            int count = (int) Math.max(1, Math.min(BLOCK_BYTES / recordSize, recordCount() - recno + 1));
            block = new byte[count * recordSize];
            blockCount = 0;
            file.seek(position(recno));
            file.readFully(block);
            blockStart = recno;
            blockCount = count;
        }
        int offset = (int) (recno - blockStart) * recordSize;
        return Arrays.copyOfRange(block, offset, offset + recordSize);
    }

    void write(long recno, byte[] record) throws IOException {
        if (recno != nextWrite || pending.size() >= BLOCK_BYTES) {
            flush();
            pendingStart = recno;
        }
        pending.write(record);
        nextWrite = recno + 1;
    }

    private void flush() throws IOException {
        if (pending.size() > 0) {
            file.seek(position(pendingStart));
            file.write(pending.toByteArray());
            pending.reset();
        }
        nextWrite = -1;
    }

    private long position(long recno) {
        return headerSize + (recno - 1) * recordSize;
    }

    /** End, within the record, of the disk sector that holds its byte {@code index}. */
    int sectorEnd(long recno, int index) {
        return (int) Math.min(recordSize, index + SECTOR - (position(recno) + index) % SECTOR);
    }

    /** Drops the records after {@code count}. */
    void truncate(long count) throws IOException {
        flush();
        long end = headerSize + count * recordSize;
        // count first: if this stops halfway, the table is still valid
        file.seek(4);
        file.write(new byte[] { (byte) count, (byte) (count >>> 8), (byte) (count >>> 16), (byte) (count >>> 24) });
        file.setLength(end + 1);
        file.seek(end);
        file.write(0x1A); // EOF marker
    }

    void sync() throws IOException {
        flush();
        file.getFD().sync();
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
