package com.dbf.jdbc.tx;

import java.io.File;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

import com.dbf.jdbc.index.ntx.NtxMaintainer;
import com.dbf.jdbc.lock.LockScheme;
import com.dbf.jdbc.lock.WriteLock;
import com.dbf.jdbc.storage.DbfFormat;

/**
 * Undoes transactions whose program died before commit or rollback, from their {@link Journal}.
 *
 * <p>Clipper programs know nothing of the journal and may have changed the tables since. So only
 * what still is exactly as the transaction left it is undone: a changed record gets its old
 * content back, and added records are removed, or marked deleted when other records follow them.
 * Everything else is kept and reported. Doing it twice does no harm, so an interrupted recovery
 * is simply started again.
 */
public final class Recovery {

    private Recovery() {
    }

    /**
     * Handles all journals in the folder that have no owner. Never throws.
     *
     * @return messages for the user; empty if there was nothing to do
     */
    public static List<String> run(String folder, LockScheme scheme, long lockTimeoutMs) {
        List<String> messages = new ArrayList<>();
        for (Path path : Journal.find(folder)) {
            try (Journal.Orphan journal = Journal.Orphan.open(path)) {
                if (journal == null) {
                    continue; // still in use
                }
                if (!journal.started) {
                    journal.discardIfOld(); // no change was made yet
                    continue;
                }
                if (journal.finished) {
                    journal.finish(); // the program ended without closing its connection
                    continue;
                }
                recover(folder, journal, scheme, lockTimeoutMs, messages);
            } catch (NoSuchFileException e) {
                // another program was faster
            } catch (IOException | RuntimeException e) {
                messages.add("An interrupted transaction (" + path.getFileName()
                    + ") is not undone yet and will be tried again: " + e.getMessage());
            }
        }
        return messages;
    }

    private static void recover(String folder, Journal.Orphan journal, LockScheme scheme,
            long lockTimeoutMs, List<String> messages) throws IOException {
        List<WriteLock> locks = new ArrayList<>();
        List<String> done = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        try {
            // all tables or none
            for (Journal.TableChanges t : journal.tables) {
                if (file(folder, t).isFile()) {
                    locks.add(scheme.lockTable(file(folder, t).getPath(), lockTimeoutMs));
                }
            }
            for (Journal.TableChanges t : journal.tables) {
                if (!file(folder, t).isFile()) {
                    if (!new File(folder).isDirectory()) {
                        throw new IOException("the folder is not available");
                    }
                    notes.add("table " + t.name + " no longer exists");
                } else if (!journal.committed) {
                    undo(folder, journal, t, notes);
                } else if (journal.indexes) {
                    reindex(folder, t, notes);
                }
                done.add(t.name);
            }
            journal.finish();
        } finally {
            for (WriteLock lock : locks) {
                lock.close();
            }
        }
        if (!journal.committed) {
            messages.add("Undid a transaction that was interrupted before commit; tables: "
                + String.join(", ", done) + (notes.isEmpty() ? "" : ". Not undone: " + String.join("; ", notes)));
        } else if (!notes.isEmpty()) {
            messages.add("A transaction was interrupted while its indexes were updated: "
                + String.join("; ", notes));
        }
    }

    private static File file(String folder, Journal.TableChanges t) {
        return new File(folder, t.name + ".dbf");
    }

    private static void undo(String folder, Journal.Orphan journal, Journal.TableChanges t,
            List<String> notes) throws IOException {
        int kept = 0;
        boolean complete;
        try (TableFile table = new TableFile(file(folder, t).getPath())) {
            if (table.headerSize != t.headerSize || table.recordSize != t.recordSize) {
                notes.add("the structure of table " + t.name + " has changed since");
                return;
            }
            long count = table.recordCount();
            for (Map.Entry<Integer, List<Long>> change : t.changes.entrySet()) {
                kept += undoChange(journal, t, table, count, change.getKey(), change.getValue()) ? 0 : 1;
            }
            complete = t.appends.isEmpty();
            if (!complete) {
                BitSet ours = new BitSet(); // bit 0 = first record after the original end
                kept += findAppended(t, table, count, ours);
                if (ours.cardinality() == count - t.originalCount) {
                    table.truncate(t.originalCount); // also if only the count in the header was saved
                    complete = true;
                } else {
                    markDeleted(t, table, ours);
                }
            }
            table.sync();
        }
        if (kept > 0) {
            notes.add(kept + " record(s) of " + t.name + " that were changed again since");
        }
        if (journal.indexes && (kept > 0 || !complete)) {
            // the indexes still match the state before the transaction, not this one
            reindex(folder, t, notes);
        }
    }

    private static void reindex(String folder, Journal.TableChanges t, List<String> notes) {
        for (String failed : NtxMaintainer.reindex(folder, t.name, null).failed) {
            notes.add("an index, run REINDEX " + t.name + " (" + failed + ")");
        }
    }

    /** False if the record holds something the transaction did not write. */
    private static boolean undoChange(Journal.Orphan journal, Journal.TableChanges t, TableFile table,
            long count, int recno, List<Long> positions) throws IOException {
        if (recno > count) {
            return false; // packed since
        }
        byte[] original = journal.image(positions.get(0), t.recordSize, false);
        byte[] now = table.read(recno);
        if (Arrays.equals(now, original)) {
            return true; // not written yet, or undone already
        }
        List<byte[]> states = new ArrayList<>();
        states.add(original);
        for (long position : positions) {
            states.add(journal.image(position, t.recordSize, true));
        }
        // After a power cut each disk sector can hold another state of the record
        for (int from = 0, to; from < now.length; from = to) {
            to = table.sectorEnd(recno, from);
            if (!matchesAny(now, states, from, to)) {
                return false;
            }
        }
        table.write(recno, original);
        return true;
    }

    private static boolean matchesAny(byte[] now, List<byte[]> states, int from, int to) {
        for (byte[] state : states) {
            int i = from;
            while (i < to && now[i] == state[i]) {
                i++;
            }
            if (i == to) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the records the transaction added that nobody has changed since.
     *
     * @param ours receives them
     * @return how many of its records hold something else now
     */
    private static int findAppended(Journal.TableChanges t, TableFile table, long count, BitSet ours)
            throws IOException {
        BitSet written = new BitSet();
        for (int[] run : t.appends) {
            for (int i = 1; i < run.length; i++) {
                long recno = (long) run[0] + i - 1;
                if (recno <= count) {
                    int bit = (int) (recno - t.originalCount - 1);
                    written.set(bit);
                    byte[] record = table.read(recno);
                    if (Journal.crc(record, 0, record.length) == run[i] || hasEmptySector(table, recno, record)) {
                        ours.set(bit);
                    }
                }
            }
        }
        return written.cardinality() - ours.cardinality();
    }

    /** True if a part of the record never reached the disk: after a power cut it reads as zeros. */
    private static boolean hasEmptySector(TableFile table, long recno, byte[] record) {
        for (int from = 0, to; from < record.length; from = to) {
            to = table.sectorEnd(recno, from);
            int i = from;
            while (i < to && record[i] == 0) {
                i++;
            }
            if (i == to) {
                return true;
            }
        }
        return false;
    }

    /** For records that others follow: they cannot be removed, because the RECNOs must not move. */
    private static void markDeleted(Journal.TableChanges t, TableFile table, BitSet ours) throws IOException {
        for (int bit = ours.nextSetBit(0); bit >= 0; bit = ours.nextSetBit(bit + 1)) {
            long recno = t.originalCount + 1 + bit;
            byte[] record = table.read(recno);
            for (int i = 0; i < record.length; i++) {
                if (record[i] == 0) {
                    record[i] = ' '; // never saved; blanks are valid in every field
                }
            }
            record[0] = DbfFormat.RECORD_DELETED;
            table.write(recno, record);
        }
    }
}
