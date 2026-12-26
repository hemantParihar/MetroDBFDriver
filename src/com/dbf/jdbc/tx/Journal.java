package com.dbf.jdbc.tx;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * The undo journal of a connection's open transaction: a file {@code dbfjdbc-*.journal} in the data folder that
 * says how to take back every change, written <em>before</em> the change itself. If the program
 * dies, the next connection finds the file and {@link Recovery} undoes the transaction.
 *
 * <p>The connection keeps the file for its next transactions, because creating and deleting one
 * each time takes longer than writing it, and deletes it when it closes. Each transaction starts
 * after the entries of the previous one and never overwrites them: a power cut in between could
 * destroy the commit entry of the previous transaction but keep its changes. Only the last
 * transaction in the file matters to recovery.
 *
 * <p>The owner holds a lock on one byte of the file for as long as it lives; the system drops the
 * lock when the program ends, however it ends. So a journal that can be locked has no owner.
 *
 * <p>Format: entries of {@code int length, byte type, data, int crc32}. A last entry that is cut
 * off or damaged is ignored: the change it describes was never made.
 */
public final class Journal {

    private static final String PREFIX = "dbfjdbc-";
    private static final String SUFFIX = ".journal";
    private static final long MAGIC_1 = 0x4442464A524E4C31L; // "DBFJRNL1": 1.6.0, one transaction per file
    private static final long MAGIC = 0x4442464A524E4C32L; // "DBFJRNL2"
    /** When the file is larger than this after a transaction, it is emptied. */
    private static final int KEEP_BYTES = 1 << 20;
    private static final long LOCK_POSITION = 1L << 40; // far beyond the data, which stays readable

    static final byte START = 'S';
    static final byte TABLE = 'T';
    static final byte CHANGE = 'C';
    static final byte APPEND = 'A';
    static final byte COMMIT = 'K';
    static final byte FINISHED = 'U';

    /**
     * Journals open in this JVM. They must not even be opened to test their lock: on Linux,
     * closing any handle of a file drops all locks this process has on it.
     */
    private static final Set<Path> LIVE = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private final Path path;
    private final FileChannel channel;
    private boolean sync;
    private long position;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private final Map<String, Integer> tables = new HashMap<>();

    private Journal(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    // ==================== writing ====================

    /**
     * Starts a transaction.
     *
     * @param sync force every entry to the disk
     * @param indexes whether the transaction updates indexes at commit
     */
    void start(boolean sync, boolean indexes) throws IOException {
        this.sync = sync;
        pending.reset();
        tables.clear();
        DataOutputStream out = begin(START);
        out.writeLong(MAGIC);
        out.writeBoolean(indexes);
        end();
    }

    static Journal create(String folder) throws IOException {
        while (true) {
            // names sort by age: recovery undoes the newest transaction first
            Path path = new File(folder, String.format("%s%013x-%s%s", PREFIX, System.currentTimeMillis(),
                UUID.randomUUID().toString().substring(0, 8), SUFFIX)).toPath().toAbsolutePath().normalize();
            LIVE.add(path);
            FileChannel channel = null;
            boolean ready = false;
            try {
                channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
                // Nothing is written before the lock is held: a file with content was locked
                if (lock(channel) != null) {
                    Journal journal = new Journal(path, channel);
                    syncFolder(path.getParent());
                    ready = true;
                    return journal;
                }
            } catch (FileAlreadyExistsException e) {
                // another name
            } finally {
                if (!ready) {
                    LIVE.remove(path);
                    if (channel != null) {
                        channel.close();
                    }
                }
            }
        }
    }

    /** Makes the new file itself survive a power cut; needed, and possible, only on Unix. */
    private static void syncFolder(Path folder) {
        try (FileChannel c = FileChannel.open(folder, StandardOpenOption.READ)) {
            c.force(true);
        } catch (IOException e) {
            // Windows
        }
    }

    private ByteArrayOutputStream entry;

    private DataOutputStream begin(byte type) throws IOException {
        entry = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(entry);
        out.writeByte(type);
        return out;
    }

    private void end() throws IOException {
        byte[] data = entry.toByteArray();
        DataOutputStream out = new DataOutputStream(pending);
        out.writeInt(data.length);
        out.write(data);
        out.writeInt(crc(data, 0, data.length));
    }

    boolean hasTable(String table) {
        return tables.containsKey(table);
    }

    void table(String table, long recordCount, int headerSize, int recordSize) throws IOException {
        tables.put(table, tables.size());
        DataOutputStream out = begin(TABLE);
        out.writeUTF(table);
        out.writeLong(recordCount);
        out.writeInt(headerSize);
        out.writeInt(recordSize);
        end();
    }

    /** Record {@code recno}, which existed before the transaction, is about to be overwritten. */
    void change(String table, int recno, byte[] before, byte[] after) throws IOException {
        DataOutputStream out = begin(CHANGE);
        out.writeInt(tables.get(table));
        out.writeInt(recno);
        out.write(before);
        out.write(after);
        end();
    }

    /** {@code count} records are about to be written after the original end of the table. */
    void append(String table, int firstRecno, byte[] records, int count, int recordSize) throws IOException {
        DataOutputStream out = begin(APPEND);
        out.writeInt(tables.get(table));
        out.writeInt(firstRecno);
        out.writeInt(count);
        for (int i = 0; i < count; i++) {
            out.writeInt(crc(records, i * recordSize, recordSize));
        }
        end();
    }

    /** Must return before the changes announced so far are written to the table. */
    void flush() throws IOException {
        flush(sync);
    }

    private void flush(boolean force) throws IOException {
        if (pending.size() > 0) {
            ByteBuffer data = ByteBuffer.wrap(pending.toByteArray());
            long to = position;
            while (data.hasRemaining()) {
                to += channel.write(data, to);
            }
            position = to;
            pending.reset();
            if (force) {
                channel.force(false);
            }
        }
    }

    /** From here on the transaction is committed: recovery only repairs the indexes. */
    void commit() throws IOException {
        long size = position;
        try {
            finalEntry(COMMIT, true);
        } catch (IOException e) {
            channel.truncate(size); // not committed after all
            position = size;
            pending.reset();
            throw e;
        }
    }

    /** The tables are restored: from here on recovery has nothing to do. */
    void undone() throws IOException {
        pending.reset();
        finalEntry(FINISHED, true);
    }

    /**
     * The entry that ends a transaction is forced to the disk in fast mode too. Otherwise a power
     * cut could lose it but keep the entries before it, and recovery would undo a transaction that
     * was committed.
     */
    private void finalEntry(byte type, boolean force) throws IOException {
        begin(type);
        end();
        flush(force);
    }

    /** The transaction is over, its indexes are up to date: the file is free for the next one. */
    void finish() {
        try {
            if (position > KEEP_BYTES) {
                channel.truncate(0);
                channel.force(true);
                position = 0;
            } else {
                finalEntry(FINISHED, false);
            }
        } catch (IOException e) {
            // committed or undone already: recovery would only rebuild the indexes once more
        }
    }

    /** Deletes the file; only between transactions. */
    public void close() {
        abandon();
        delete(path);
    }

    /** Leaves the journal for {@link Recovery}. */
    void abandon() {
        try {
            channel.close();
        } catch (IOException e) {
            // the lock ends with the program at the latest
        } finally {
            LIVE.remove(path);
        }
    }

    static int crc(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    private static FileLock lock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock(LOCK_POSITION, 1, false);
        } catch (OverlappingFileLockException e) {
            return null; // locked in this JVM
        }
    }

    private static void delete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            // an empty journal means nothing; find() removes it later
        }
    }

    // ==================== reading ====================

    /** The folder's journals, newest first. */
    static List<Path> find(String folder) {
        String[] names = new File(folder).list((d, n) -> n.startsWith(PREFIX) && n.endsWith(SUFFIX));
        List<Path> found = new ArrayList<>();
        if (names != null) {
            Arrays.sort(names, Collections.reverseOrder());
            for (String name : names) {
                found.add(new File(folder, name).toPath().toAbsolutePath().normalize());
            }
        }
        return found;
    }

    /** What a journal without owner says about one table. */
    static final class TableChanges {
        String name;
        long originalCount;
        int headerSize;
        int recordSize;
        /** RECNO -> positions of its CHANGE entries in the journal, oldest first. */
        final Map<Integer, List<Long>> changes = new java.util.TreeMap<>();
        /** {first RECNO, crc of record, crc of next record, ...} */
        final List<int[]> appends = new ArrayList<>();
    }

    /** A journal whose owner is gone, locked for recovery. */
    static final class Orphan implements AutoCloseable {
        private final Path path;
        private final FileChannel channel;
        private byte[] block = new byte[0];
        private long blockStart;
        final List<TableChanges> tables = new ArrayList<>();
        boolean committed;
        /** Nothing is left to do. */
        boolean finished;
        boolean indexes;
        boolean started;
        private static final int BLOCK_BYTES = 1 << 20;

        private Orphan(Path path, FileChannel channel) {
            this.path = path;
            this.channel = channel;
        }

        /** Null if the owner is alive or another program is recovering it. */
        static Orphan open(Path path) throws IOException {
            if (!LIVE.add(path)) {
                return null;
            }
            FileChannel channel = null;
            Orphan orphan = null;
            try {
                channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
                if (lock(channel) != null) {
                    Orphan o = new Orphan(path, channel);
                    o.read();
                    orphan = o;
                }
                return orphan;
            } finally {
                if (orphan == null) {
                    LIVE.remove(path);
                    if (channel != null) {
                        channel.close();
                    }
                }
            }
        }

        private void read() throws IOException {
            long size = channel.size();
            long position = 0;
            while (position + 4 <= size) {
                int length = read(position, 4).getInt();
                if (length < 1 || position + 8L + length > size) {
                    return; // cut off
                }
                ByteBuffer data = read(position + 4, length + 4);
                if (crc(data.array(), 0, length) != data.getInt(length)) {
                    return;
                }
                data.limit(length);
                byte type = data.get();
                if (!started || type == START) {
                    long magic = type == START ? data.getLong() : 0;
                    if (magic != MAGIC && magic != MAGIC_1) {
                        throw new IOException("not a journal of this driver version");
                    }
                    indexes = data.get() != 0;
                    tables.clear(); // an earlier transaction of the same connection is over
                    committed = false;
                    finished = false;
                    started = true;
                } else if (type == TABLE) {
                    TableChanges t = new TableChanges();
                    byte[] name = new byte[data.getShort() & 0xFFFF];
                    data.get(name);
                    t.name = new String(name, StandardCharsets.UTF_8);
                    t.originalCount = data.getLong();
                    t.headerSize = data.getInt();
                    t.recordSize = data.getInt();
                    tables.add(t);
                } else if (type == CHANGE) {
                    TableChanges t = tables.get(data.getInt());
                    t.changes.computeIfAbsent(data.getInt(), k -> new ArrayList<>(1)).add(position + 13);
                } else if (type == APPEND) {
                    TableChanges t = tables.get(data.getInt());
                    int[] run = new int[1 + data.getInt(data.position() + 4)];
                    run[0] = data.getInt();
                    data.getInt();
                    for (int i = 1; i < run.length; i++) {
                        run[i] = data.getInt();
                    }
                    t.appends.add(run);
                } else if (type == COMMIT) {
                    committed = true;
                } else if (type == FINISHED) {
                    finished = true;
                }
                position += 8L + length;
            }
        }

        /** The record before (or after) the change whose data is at {@code position}. */
        byte[] image(long position, int recordSize, boolean after) throws IOException {
            return read(position + (after ? recordSize : 0), recordSize).array();
        }

        private ByteBuffer read(long position, int length) throws IOException {
            if (position < blockStart || position + length > blockStart + block.length) {
                // the journal is mostly read from start to end, so fetch more than asked for
                int size = (int) Math.min(Math.max(length, BLOCK_BYTES), channel.size() - position);
                if (size < length) {
                    throw new EOFException("journal is too short");
                }
                ByteBuffer buffer = ByteBuffer.allocate(size);
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, position + buffer.position()) < 0) {
                        throw new EOFException("journal is too short");
                    }
                }
                block = buffer.array();
                blockStart = position;
            }
            int offset = (int) (position - blockStart);
            return ByteBuffer.wrap(Arrays.copyOfRange(block, offset, offset + length));
        }

        /** Everything is dealt with. */
        void finish() throws IOException {
            channel.truncate(0);
            channel.force(true);
            close();
            delete(path);
        }

        /** An empty file: its owner died, or is about to lock it, so only an old one is deleted. */
        void discardIfOld() throws IOException {
            boolean old = System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis() > 3_600_000;
            close();
            if (old) {
                delete(path);
            }
        }

        @Override
        public void close() throws IOException {
            try {
                channel.close();
            } finally {
                LIVE.remove(path);
            }
        }
    }
}
