package com.dbf.jdbc.index.ntx;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.dbf.jdbc.storage.DbfField;
import com.dbf.jdbc.storage.DbfReader;

/**
 * Keeps a table's {@code .NTX} indexes in step with its DBF after a write,
 * safely while Clipper/Harbour programs (e.g. METRO) use the same indexes.
 *
 * <p>Which indexes: only a plain index (not UNIQUE / DESCENDING / FOR) whose
 * key expression {@link NtxKeyEvaluator} reproduces exactly and whose existing
 * entries match the table (a sample is re-computed) -- proving the index
 * belongs to this table and is current. Anything else is left untouched and
 * reported as skipped.
 *
 * <p>How (the shared-mode protocol of Harbour's DBFNTX): each index is changed
 * <em>in place</em> while holding its exclusive index lock
 * ({@link NtxIndexLock}), by {@link NtxUpdater} (free-list aware page
 * allocation, complete B-tree deletes). The new tree is re-read and checked
 * before the lock is released; if the check fails every page is restored from
 * the updater's journal. No temp-file rename is ever used on a shared index
 * (on Windows a rename fails while another program has the file open).
 *
 * <p>A full rebuild is used only as a last resort and only when nobody else
 * has the index open (checked by opening it without sharing); otherwise the
 * index is reported as failed so the caller can warn that a REINDEX is needed.
 * Nothing here ever throws: index upkeep must not fail the user's DML.
 */
public final class NtxMaintainer {

    /** Default wait for an index another program is updating. */
    public static final long DEFAULT_LOCK_TIMEOUT_MS = 10_000;

    /** Entries sampled when deciding whether an index is consistent/ours. */
    private static final int SAMPLE = 256;

    private NtxMaintainer() {
    }

    /** What happened to each index of the table. */
    public static final class Report {
        /** Indexes that were brought up to date. */
        public final List<String> updated = new ArrayList<>();
        /** Indexes deliberately not touched ("NAME: reason"). */
        public final List<String> skipped = new ArrayList<>();
        /** Maintainable indexes that could NOT be updated -- now out of date ("NAME: reason"). */
        public final List<String> failed = new ArrayList<>();
    }

    // ==================== public API ====================

    /**
     * Adds the keys of {@code newRecnos} (just appended) to every maintainable
     * index of {@code table}. Never throws.
     */
    public static Report insertKeys(String folder, String table, Charset charset,
            long[] newRecnos, long lockTimeoutMs) {
        return insertKeys(folder, table, charset, newRecnos, lockTimeoutMs, null);
    }

    /**
     * As above. {@code recordLocked} (may be null) tells whether a record is
     * currently locked by another program: such a record's data may already be
     * new while its index entry is still being updated, so it is not evidence
     * of a stale index.
     */
    public static Report insertKeys(String folder, String table, Charset charset,
            long[] newRecnos, long lockTimeoutMs, java.util.function.LongPredicate recordLocked) {
        return run(folder, table, charset, newRecnos, Mode.INSERT, lockTimeoutMs, recordLocked);
    }

    /**
     * Re-keys {@code changedRecnos} (just updated) in every maintainable index
     * of {@code table}: for each record whose key changed, the old entry is
     * deleted and the new one inserted. Never throws.
     */
    public static Report updateKeys(String folder, String table, Charset charset,
            long[] changedRecnos, long lockTimeoutMs) {
        return updateKeys(folder, table, charset, changedRecnos, lockTimeoutMs, null);
    }

    /** As above, with an in-flight record probe (see {@link #insertKeys}). */
    public static Report updateKeys(String folder, String table, Charset charset,
            long[] changedRecnos, long lockTimeoutMs, java.util.function.LongPredicate recordLocked) {
        return run(folder, table, charset, changedRecnos, Mode.UPDATE, lockTimeoutMs, recordLocked);
    }

    /**
     * Fully rebuilds every maintainable index of {@code table} -- only those no
     * other program has open. Never throws.
     */
    public static Report rebuildAll(String folder, String table, Charset charset, long lockTimeoutMs) {
        return run(folder, table, charset, new long[0], Mode.REBUILD, lockTimeoutMs, null);
    }

    /** Legacy signature: incremental insert with the default timeout; names of updated indexes. */
    public static List<String> insertKeys(String folder, String table, Charset charset,
            long[] newRecnos) {
        return insertKeys(folder, table, charset, newRecnos, DEFAULT_LOCK_TIMEOUT_MS).updated;
    }

    /** Legacy signature: incremental update with the default timeout; names of updated indexes. */
    public static List<String> updateKeys(String folder, String table, Charset charset,
            long[] changedRecnos) {
        return updateKeys(folder, table, charset, changedRecnos, DEFAULT_LOCK_TIMEOUT_MS).updated;
    }

    /** Legacy signature: full rebuild with the default timeout; names of updated indexes. */
    public static List<String> rebuildAll(String folder, String table, Charset charset) {
        return rebuildAll(folder, table, charset, DEFAULT_LOCK_TIMEOUT_MS).updated;
    }

    /** Convenience overload defaulting to ISO-8859-1 (xBase code page). */
    public static List<String> rebuildAll(String folder, String table) {
        return rebuildAll(folder, table, StandardCharsets.ISO_8859_1);
    }

    // ==================== CREATE INDEX / REINDEX ====================

    /** Longest key and key expression an NTX file can hold. */
    private static final int MAX_KEY = 250;
    private static final int MAX_EXPRESSION = 255;

    /** The file of index {@code name} (any case), or null. */
    public static File findIndex(String folder, String name) {
        File[] found = new File(folder).listFiles((d, n) -> n.equalsIgnoreCase(name + ".ntx"));
        return found == null || found.length == 0 ? null : found[0];
    }

    /** True if the index's key can be computed from the table's fields. */
    public static boolean canIndex(File ntx, File dbf) throws IOException {
        try (NtxIndex idx = NtxIndex.open(ntx.getPath());
             DbfReader reader = new DbfReader(dbf.getPath(), StandardCharsets.ISO_8859_1)) {
            return new NtxKeyEvaluator(reader.getHeader().getFields()).canEvaluate(idx.keyExpression(), 1);
        }
    }

    /** Creates a new index file; the caller holds the table lock. Never overwrites a file. */
    public static void create(File ntx, File dbf, String keyExpr) throws IOException {
        Path temp = ntx.toPath().resolveSibling(ntx.getName() + ".tmp");
        try (DbfReader reader = new DbfReader(dbf.getPath(), StandardCharsets.ISO_8859_1)) {
            NtxKeyEvaluator evaluator = new NtxKeyEvaluator(reader.getHeader().getFields());
            if (keyExpr.length() > MAX_EXPRESSION || !StandardCharsets.US_ASCII.newEncoder().canEncode(keyExpr)) {
                throw new IOException("the key expression is too long or has special characters: " + keyExpr);
            }
            if (!evaluator.canEvaluate(keyExpr, 1) || usesSqlOnlyNames(keyExpr)) {
                throw new IOException("this key expression is not supported: " + keyExpr);
            }
            int length = evaluator.keyLength(keyExpr);
            if (length < 1 || length > MAX_KEY) {
                throw new IOException("the key is " + length + " characters long for a blank record; it must be 1 to "
                    + MAX_KEY + ": " + keyExpr);
            }
            List<NtxWriter.Entry> entries = sortedEntries(reader, evaluator, keyExpr, length);
            NtxWriter.rebuild(NtxWriter.newHeader(keyExpr, length), temp.toString(), entries);
            if (!verifyFull(temp.toString(), entries)) {
                throw new IOException("the new index failed its check");
            }
            Files.move(temp, ntx.toPath()); // fails if the file has appeared meanwhile
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** UCASE and LCASE exist in SQL but not in Clipper, which could not open such an index. */
    private static boolean usesSqlOnlyNames(String keyExpr) {
        return java.util.regex.Pattern.compile("(?i)\\b[UL]CASE\\s*\\(").matcher(keyExpr).find();
    }

    /**
     * Rebuilds the table's indexes, or just {@code only}. The caller holds the table lock. An
     * index is the table's if its key fits the table's fields and either its entries match the
     * table or its name starts with the table's name -- unless another table fits it better.
     */
    public static Report reindex(String folder, String table, File only) {
        Report report = new Report();
        File dbf = resolveDbf(folder, table);
        File[] files = only != null ? new File[] { only }
            : new File(folder).listFiles((d, n) -> n.toLowerCase(java.util.Locale.ROOT).endsWith(".ntx"));
        if (dbf == null || files == null) {
            return report;
        }
        java.util.Arrays.sort(files);
        try (DbfReader reader = new DbfReader(dbf.getPath(), StandardCharsets.ISO_8859_1)) {
            NtxKeyEvaluator evaluator = new NtxKeyEvaluator(reader.getHeader().getFields());
            for (File ntx : files) {
                try {
                    String keyExpr;
                    boolean plain;
                    try (NtxIndex idx = NtxIndex.open(ntx.getPath())) {
                        keyExpr = idx.keyExpression();
                        plain = idx.isPlain();
                    }
                    boolean named = isNamedAfter(ntx, dbf);
                    if (!evaluator.canEvaluate(keyExpr, 1)) {
                        if (named && ownerByName(folder, ntx).equals(dbf)) {
                            report.skipped.add(ntx.getName() + ": its key is not supported: " + keyExpr);
                        }
                    } else if (only == null && !isOwn(folder, ntx, dbf, named)) {
                        continue; // another table's index
                    } else if (!plain) {
                        report.skipped.add(ntx.getName() + ": UNIQUE/DESCENDING/FOR indexes are not supported");
                    } else if (rebuildExclusive(ntx, reader, evaluator, keyExpr)) {
                        report.updated.add(ntx.getName());
                    } else {
                        report.failed.add(ntx.getName() + ": in use by another program");
                    }
                } catch (IOException | RuntimeException e) {
                    if (only != null || isNamedAfter(ntx, dbf)) {
                        report.failed.add(ntx.getName() + ": " + e.getMessage());
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            report.failed.add(table + ": " + e.getMessage());
        }
        return report;
    }

    private static boolean isOwn(String folder, File ntx, File dbf, boolean named) {
        boolean fits = fits(ntx, dbf);
        if (!fits && !named) {
            return false;
        }
        File[] tables = tables(folder);
        for (File other : tables) {
            if (!other.equals(dbf) && fits(ntx, other)
                    && (!fits || ownerByName(folder, ntx).equals(other))) {
                return false;
            }
        }
        return fits || ownerByName(folder, ntx).equals(dbf);
    }

    /** True if the index has entries and most of those sampled match the table. */
    private static boolean fits(File ntx, File dbf) {
        try (NtxIndex idx = NtxIndex.open(ntx.getPath());
             DbfReader reader = new DbfReader(dbf.getPath(), StandardCharsets.ISO_8859_1)) {
            NtxKeyEvaluator evaluator = new NtxKeyEvaluator(reader.getHeader().getFields());
            if (idx.seekPrefix(new byte[0], 1).isEmpty() || !evaluator.canEvaluate(idx.keyExpression(), 1)) {
                return false;
            }
            return sampleFit(idx, reader, evaluator, idx.keyExpression(), new HashSet<>(), null,
                recno -> null) != Fit.FOREIGN;
        } catch (IOException | RuntimeException e) {
            return false; // unreadable file or damaged tree
        }
    }

    private static boolean isNamedAfter(File ntx, File dbf) {
        String table = dbf.getName().substring(0, dbf.getName().length() - 4);
        return ntx.getName().regionMatches(true, 0, table, 0, table.length());
    }

    /** The table with the longest name the index name starts with (SALESD1 -> SALESD, not SALES). */
    private static File ownerByName(String folder, File ntx) {
        File best = new File("");
        for (File t : tables(folder)) {
            if (isNamedAfter(ntx, t) && t.getName().length() > best.getName().length()) {
                best = t;
            }
        }
        return best;
    }

    private static File[] tables(String folder) {
        File[] t = new File(folder).listFiles((d, n) -> n.toLowerCase(java.util.Locale.ROOT).endsWith(".dbf"));
        return t == null ? new File[0] : t;
    }

    /** The table's keys, cut or padded to the key length, in Clipper's order (equal keys by RECNO). */
    private static List<NtxWriter.Entry> sortedEntries(DbfReader reader, NtxKeyEvaluator evaluator,
            String keyExpr, int length) throws IOException {
        List<NtxWriter.Entry> entries = new ArrayList<>();
        for (NtxWriter.Entry e : computeEntries(reader, evaluator, keyExpr)) {
            entries.add(new NtxWriter.Entry(padTo(e.key, length), e.recno));
        }
        entries.sort((a, b) -> NtxWriter.compare(a.key, b.key));
        return entries;
    }

    // ==================== driver ====================

    private enum Mode { INSERT, UPDATE, REBUILD }

    private static Report run(String folder, String table, Charset charset, long[] recnos,
            Mode mode, long lockTimeoutMs, java.util.function.LongPredicate recordLocked) {
        Report report = new Report();
        if (mode != Mode.REBUILD && (recnos == null || recnos.length == 0)) {
            return report;
        }
        File dbf = resolveDbf(folder, table);
        if (dbf == null) {
            return report;
        }
        File[] ntxFiles = new File(folder).listFiles((d, n) -> n.toLowerCase(java.util.Locale.ROOT).endsWith(".ntx"));
        if (ntxFiles == null || ntxFiles.length == 0) {
            return report;
        }
        java.util.Arrays.sort(ntxFiles);
        try (DbfReader reader = new DbfReader(dbf.getPath(), charset)) {
            NtxKeyEvaluator evaluator = new NtxKeyEvaluator(reader.getHeader().getFields());
            for (File ntx : ntxFiles) {
                try {
                    maintainOne(ntx, reader, evaluator, recnos, mode, lockTimeoutMs, recordLocked,
                        dbf, charset, report);
                } catch (IOException | RuntimeException e) {
                    report.failed.add(ntx.getName() + ": " + e.getMessage());
                }
            }
        } catch (IOException | RuntimeException e) {
            report.failed.add(table + ": table could not be read for index maintenance ("
                + e.getMessage() + ")");
        }
        return report;
    }

    private static void maintainOne(File ntx, DbfReader reader, NtxKeyEvaluator evaluator,
            long[] recnos, Mode mode, long lockTimeoutMs, java.util.function.LongPredicate recordLocked,
            File dbf, Charset charset, Report report) throws IOException {
        String name = ntx.getName();
        String path = ntx.getPath();

        // Header-only pre-check (no lock needed: REINDEX would rewrite the whole
        // file, and the key/flags of an index never change otherwise). This also
        // keeps us from locking indexes that belong to other tables.
        String keyExpr;
        try (NtxIndex idx = NtxIndex.open(path)) {
            keyExpr = idx.keyExpression();
            if (!idx.isPlain()) {
                report.skipped.add(name + ": UNIQUE/DESCENDING/FOR indexes are not maintained");
                return;
            }
        }
        if (!evaluator.canEvaluate(keyExpr, 1)) {
            return; // another table's index, or a function we don't reproduce
        }

        if (mode == Mode.REBUILD) {
            if (rebuildExclusive(ntx, reader, evaluator, keyExpr)) {
                report.updated.add(name);
            } else {
                report.failed.add(name + ": in use by another program; not rebuilt");
            }
            return;
        }

        boolean needsRebuild;
        String problem;
        Set<Long> beingChanged = new HashSet<>();
        if (mode == Mode.UPDATE) {
            for (long r : recnos) {
                beingChanged.add(r);
            }
        }
        try (NtxIndexLock lock = NtxIndexLock.exclusive(path, lockTimeoutMs)) {
            Change change;
            try (NtxIndex idx = NtxIndex.open(path)) {
                Fit fit = sampleFit(idx, reader, evaluator, keyExpr, beingChanged, recordLocked,
                    recno -> freshKey(dbf, charset, evaluator, keyExpr, recno));
                if (fit == Fit.FOREIGN) {
                    report.skipped.add(name + ": belongs to another table");
                    return;
                }
                if (fit == Fit.STALE) {
                    change = new Change();
                    change.problem = "index is out of date (entries don't match the table's data)";
                } else {
                    change = mode == Mode.INSERT
                        ? planInsert(idx, reader, evaluator, keyExpr, recnos)
                        : planUpdate(idx, reader, evaluator, keyExpr, recnos);
                }
            }
            if (change.isEmpty()) {
                return; // no indexed field changed for this index
            }
            if (change.problem != null) {
                needsRebuild = true;
                problem = change.problem;
            } else {
                NtxUpdater updater = new NtxUpdater(lock.file());
                try {
                    boolean clean = true;
                    for (int i = 0; i < change.removeKeys.size() && clean; i++) {
                        clean = updater.delete(change.removeKeys.get(i), change.removeRecnos.get(i));
                    }
                    for (int i = 0; i < change.addKeys.size() && clean; i++) {
                        updater.insert(change.addKeys.get(i), change.addRecnos.get(i));
                    }
                    if (clean) {
                        updater.flushHeader();
                        if (verify(path, change)) {
                            updater.commit();
                            report.updated.add(name);
                            return;
                        }
                        problem = "verification of the updated index failed";
                    } else {
                        problem = "an old key was not found in the index";
                    }
                    updater.rollback();
                    needsRebuild = true;
                } catch (IOException | RuntimeException e) {
                    updater.rollback();
                    needsRebuild = true;
                    problem = e.getMessage();
                }
            }
        }
        // The lock (and our handle) are released here: a rebuild needs the file
        // with no other handle open, including our own.
        if (needsRebuild && rebuildExclusive(ntx, reader, evaluator, keyExpr)) {
            report.updated.add(name);
        } else if (needsRebuild) {
            report.failed.add(name + ": " + problem
                + "; index left unchanged and is now out of date -- rebuild it (REINDEX)");
        }
    }

    // ==================== change planning (under the index lock) ====================

    /** Keys to delete and keys to add for one index. */
    private static final class Change {
        final List<byte[]> removeKeys = new ArrayList<>();
        final List<Long> removeRecnos = new ArrayList<>();
        final List<byte[]> addKeys = new ArrayList<>();
        final List<Long> addRecnos = new ArrayList<>();
        long expectedCount;
        String problem; // set when the index is inconsistent with the table

        boolean isEmpty() {
            return problem == null && removeKeys.isEmpty() && addKeys.isEmpty();
        }
    }

    private static Change planInsert(NtxIndex idx, DbfReader reader, NtxKeyEvaluator evaluator,
            String keyExpr, long[] newRecnos) throws IOException {
        Change c = new Change();
        // No "keys vs. rows" staleness check here: another program's append
        // writes the record before taking the index lock, so a momentarily
        // short index is normal under concurrency, not a sign of staleness.
        long before = countAll(idx);
        for (long recno : newRecnos) {
            byte[] key = keyFor(reader, evaluator, keyExpr, recno);
            if (key == null) {
                c.problem = "key of new record " + recno + " could not be computed";
                return c;
            }
            c.addKeys.add(padTo(key, idx.keyLength()));
            c.addRecnos.add(recno);
        }
        c.expectedCount = before + newRecnos.length;
        return c;
    }

    private static Change planUpdate(NtxIndex idx, DbfReader reader, NtxKeyEvaluator evaluator,
            String keyExpr, long[] changedRecnos) throws IOException {
        Change c = new Change();
        Set<Long> targets = new HashSet<>();
        for (long r : changedRecnos) {
            targets.add(r);
        }
        java.util.Map<Long, byte[]> oldKeys = new java.util.HashMap<>();
        long[] count = {0};
        idx.forEach(e -> {
            count[0]++;
            if (targets.contains(e.recordNumber)) {
                oldKeys.put(e.recordNumber, e.key);
            }
            return true;
        });
        for (long recno : changedRecnos) {
            byte[] oldKey = oldKeys.get(recno);
            if (oldKey == null) {
                c.problem = "record " + recno + " is missing from the index";
                return c;
            }
            byte[] newKey = keyFor(reader, evaluator, keyExpr, recno);
            if (newKey == null) {
                c.problem = "key of record " + recno + " could not be computed";
                return c;
            }
            newKey = padTo(newKey, oldKey.length);
            if (NtxWriter.compare(oldKey, newKey) != 0) {
                c.removeKeys.add(oldKey);
                c.removeRecnos.add(recno);
                c.addKeys.add(newKey);
                c.addRecnos.add(recno);
            }
        }
        c.expectedCount = count[0];
        return c;
    }

    /** Post-change check: sorted, expected size, added keys present, removed keys gone. */
    private static boolean verify(String path, Change change) throws IOException {
        long[] count = {0};
        byte[][] prev = {null};
        boolean[] sorted = {true};
        Set<String> present = new HashSet<>();
        Set<String> watched = new HashSet<>();
        for (int i = 0; i < change.addKeys.size(); i++) {
            watched.add(token(change.addRecnos.get(i), change.addKeys.get(i)));
        }
        for (int i = 0; i < change.removeKeys.size(); i++) {
            watched.add(token(change.removeRecnos.get(i), change.removeKeys.get(i)));
        }
        try (NtxIndex idx = NtxIndex.open(path)) {
            idx.forEach(e -> {
                count[0]++;
                if (prev[0] != null && NtxWriter.compare(prev[0], e.key) > 0) {
                    sorted[0] = false;
                    return false;
                }
                prev[0] = e.key;
                String t = token(e.recordNumber, e.key);
                if (watched.contains(t)) {
                    present.add(t);
                }
                return true;
            });
        }
        if (!sorted[0] || count[0] != change.expectedCount) {
            return false;
        }
        for (int i = 0; i < change.addKeys.size(); i++) {
            if (!present.contains(token(change.addRecnos.get(i), change.addKeys.get(i)))) {
                return false;
            }
        }
        for (int i = 0; i < change.removeKeys.size(); i++) {
            String t = token(change.removeRecnos.get(i), change.removeKeys.get(i));
            boolean alsoAdded = false;
            for (int j = 0; j < change.addKeys.size(); j++) {
                if (t.equals(token(change.addRecnos.get(j), change.addKeys.get(j)))) {
                    alsoAdded = true;
                    break;
                }
            }
            if (!alsoAdded && present.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private static String token(long recno, byte[] key) {
        return recno + ":" + new String(key, StandardCharsets.ISO_8859_1);
    }

    // ==================== full rebuild (exclusive use only) ====================

    /**
     * Rebuilds the index in place, but only if it can be opened with no sharing
     * at all -- i.e. no other program (or connection) has it open, so nobody can
     * be relying on its pages or be in the middle of updating it. Writes into the
     * existing file (no rename). Returns false if that isn't possible.
     */
    private static boolean rebuildExclusive(File ntx, DbfReader reader, NtxKeyEvaluator evaluator,
            String keyExpr) {
        Path original = ntx.toPath();
        Path temp = original.resolveSibling(ntx.getName() + ".tmp");
        try (FileChannel exclusive = openUnshared(original)) {
            if (exclusive == null) {
                return false;
            }
            ByteBuffer hb = ByteBuffer.allocate(NtxIndex.PAGE_SIZE);
            while (hb.hasRemaining() && exclusive.read(hb, hb.position()) > 0) {
                // read the whole 1024-byte header
            }
            if (hb.hasRemaining()) {
                return false;
            }
            int length = (hb.get(14) & 0xFF) | ((hb.get(15) & 0xFF) << 8);
            List<NtxWriter.Entry> entries = sortedEntries(reader, evaluator, keyExpr, length);
            NtxWriter.rebuild(hb.array(), temp.toString(), entries);
            if (!verifyFull(temp.toString(), entries)) {
                return false;
            }
            byte[] image = Files.readAllBytes(temp);
            exclusive.truncate(0);
            ByteBuffer out = ByteBuffer.wrap(image);
            long pos = 0;
            while (out.hasRemaining()) {
                pos += exclusive.write(out, pos);
            }
            exclusive.force(true);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignore) {
                // best effort
            }
        }
    }

    /**
     * Opens {@code path} read-write with NO sharing (Windows
     * {@code ExtendedOpenOption.NOSHARE_*}); null if another handle is open or
     * the platform can't express this -- in which case we must not rebuild.
     */
    private static FileChannel openUnshared(Path path) {
        try {
            Class<?> ext = Class.forName("com.sun.nio.file.ExtendedOpenOption");
            Set<OpenOption> options = new HashSet<>();
            options.add(StandardOpenOption.READ);
            options.add(StandardOpenOption.WRITE);
            for (Object c : ext.getEnumConstants()) {
                String n = ((Enum<?>) c).name();
                if (n.equals("NOSHARE_READ") || n.equals("NOSHARE_WRITE") || n.equals("NOSHARE_DELETE")) {
                    options.add((OpenOption) c);
                }
            }
            if (options.size() != 5) {
                return null;
            }
            return FileChannel.open(path, options);
        } catch (ClassNotFoundException | IOException | RuntimeException e) {
            return null;
        }
    }

    /** Re-reads a rebuilt index and confirms it holds exactly the intended keys, in order. */
    private static boolean verifyFull(String path, List<NtxWriter.Entry> expected) throws IOException {
        List<NtxWriter.Entry> got = new ArrayList<>();
        try (NtxIndex idx = NtxIndex.open(path)) {
            idx.forEach(e -> {
                got.add(new NtxWriter.Entry(e.key, e.recordNumber));
                return true;
            });
        }
        if (got.size() != expected.size()) {
            return false;
        }
        for (int i = 0; i < got.size(); i++) {
            if (got.get(i).recno != expected.get(i).recno
                    || NtxWriter.compare(got.get(i).key, expected.get(i).key) != 0) {
                return false;
            }
        }
        return true;
    }

    // ==================== helpers ====================

    private enum Fit { CURRENT, STALE, FOREIGN }

    /**
     * Re-computes the keys of the first {@link #SAMPLE} entries from the table:
     * all match -> the index is this table's and current; most match -> it is
     * this table's but out of date (some writes bypassed it); few match -> it
     * belongs to another table that happens to use the same field names.
     * Records the current statement is changing are excluded -- their data is
     * already new while their index entries are still old.
     */
    private static Fit sampleFit(NtxIndex idx, DbfReader reader, NtxKeyEvaluator evaluator,
            String keyExpr, Set<Long> beingChanged, java.util.function.LongPredicate recordLocked,
            java.util.function.LongFunction<byte[]> freshKey) throws IOException {
        int[] checked = {0};
        int[] matched = {0};
        idx.forEach(e -> {
            if (checked[0] >= SAMPLE) {
                return false;
            }
            if (beingChanged.contains(e.recordNumber)) {
                return true;
            }
            checked[0]++;
            byte[] got = keyFor(reader, evaluator, keyExpr, e.recordNumber);
            if (got != null && NtxWriter.compare(padTo(got, e.key.length), e.key) == 0) {
                matched[0]++;
                return true;
            }
            // Our reader caches pages: re-read the record from disk before judging
            // (another program may have finished updating it since we cached it).
            got = freshKey.apply(e.recordNumber);
            if (got != null && NtxWriter.compare(padTo(got, e.key.length), e.key) == 0) {
                matched[0]++;
            } else if (recordLocked != null && recordLocked.test(e.recordNumber)) {
                checked[0]--; // another program is mid-update on this record: not evidence
            }
            return true;
        });
        if (matched[0] == checked[0]) {
            return Fit.CURRENT; // includes an empty index (nothing to contradict)
        }
        return matched[0] * 2 >= checked[0] ? Fit.STALE : Fit.FOREIGN;
    }

    /**
     * True if the index's keys agree with the table (same sample test as before a write).
     * False for another table's index with the same field names and for an outdated one.
     */
    static boolean isCurrent(NtxIndex idx, DbfReader reader) throws IOException {
        NtxKeyEvaluator evaluator = new NtxKeyEvaluator(reader.getHeader().getFields());
        return sampleFit(idx, reader, evaluator, idx.keyExpression(), new HashSet<>(), null,
            recno -> null) == Fit.CURRENT;
    }

    /** Key of {@code recno} computed from a fresh read of the table (no cached pages). */
    private static byte[] freshKey(File dbf, Charset charset, NtxKeyEvaluator evaluator,
            String keyExpr, long recno) {
        try (DbfReader fresh = new DbfReader(dbf.getPath(), charset)) {
            return keyFor(fresh, evaluator, keyExpr, recno);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static byte[] keyFor(DbfReader reader, NtxKeyEvaluator evaluator, String keyExpr,
            long recno) {
        try {
            if (!reader.absolute((int) recno)) {
                return null;
            }
            return evaluator.evaluate(keyExpr, name -> rawOrTyped(reader, name), recno);
        } catch (Exception e) {
            return null;
        }
    }

    private static long countAll(NtxIndex idx) throws IOException {
        long[] n = {0};
        idx.forEach(e -> {
            n[0]++;
            return true;
        });
        return n[0];
    }

    private static List<NtxWriter.Entry> computeEntries(DbfReader reader,
            NtxKeyEvaluator evaluator, String keyExpr) throws IOException {
        List<NtxWriter.Entry> entries = new ArrayList<>();
        reader.beforeFirst();
        while (reader.next()) {
            long recno = reader.getCurrentRecord() + 1;
            byte[] key = evaluator.evaluate(keyExpr, name -> rawOrTyped(reader, name), recno);
            if (key == null) {
                throw new IOException("key of record " + recno + " could not be computed");
            }
            entries.add(new NtxWriter.Entry(key, recno));
        }
        return entries;
    }

    private static byte[] padTo(byte[] in, int len) {
        if (in.length == len) {
            return in;
        }
        byte[] k = new byte[len];
        int n = Math.min(in.length, len);
        System.arraycopy(in, 0, k, 0, n);
        for (int i = n; i < len; i++) {
            k[i] = ' ';
        }
        return k;
    }

    /** Char fields must be raw (untrimmed, fixed-width) to reproduce key bytes. */
    private static Object rawOrTyped(DbfReader reader, String name) {
        try {
            DbfField f = reader.getHeader().getField(name);
            if (f != null && Character.toUpperCase(f.getType()) == 'C') {
                return reader.getRawString(name);
            }
            return reader.getValue(name);
        } catch (Exception e) {
            return null;
        }
    }

    public static File resolveDbf(String folder, String table) {
        File dbf = new File(folder, table + ".DBF");
        if (dbf.exists()) {
            return dbf;
        }
        dbf = new File(folder, table + ".dbf");
        return dbf.exists() ? dbf : null;
    }
}
