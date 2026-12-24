package com.dbf.jdbc.index.ntx;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-place, incremental changes to a Clipper {@code .NTX} B-tree (insert and
 * delete of single keys), following Harbour's DBFNTX on-disk conventions so the
 * result is safe for Clipper/Harbour programs sharing the file:
 * <ul>
 *   <li><b>page allocation</b>: header offset 8 is the head of the free-page
 *       list (a free page stores the next free page in its first item's child
 *       pointer); pages are taken from that list first and only then appended
 *       at the end of the file ({@code hb_ntxPageNew} / {@code hb_ntxPageAlloc});
 *       pages emptied by a delete are put back on the list
 *       ({@code hb_ntxPageFree});</li>
 *   <li><b>page layout</b>: every one of the {@code maxItems+1} slot offsets is
 *       written ({@code hb_ntxPageInit}) because Clipper/Harbour take a new
 *       key's storage location from the first unused slot;</li>
 *   <li><b>header</b>: on {@link #commit()} only the version (offset 2, +1 so
 *       other processes discard cached pages), root (4) and free-list head (8)
 *       change.</li>
 * </ul>
 *
 * <p>Deletes are complete B-tree deletes: a key held in an internal page is
 * replaced by its in-order predecessor, and a page left empty borrows from a
 * sibling or is merged into one (the empty page goes to the free list), so no
 * delete ever needs a full rebuild. Pages may be under-full (as in Clipper).
 *
 * <p>Every page this updater overwrites is journalled first; {@link #rollback()}
 * restores those pages, the header and the file length exactly, so a caller
 * that finds a problem after applying changes can undo them in place (no
 * file rename, which fails on Windows while another program has the index open).
 *
 * <p>The caller must hold the index's exclusive lock ({@link NtxIndexLock}).
 */
public final class NtxUpdater implements Closeable {

    private static final int PAGE = NtxIndex.PAGE_SIZE;

    private final RandomAccessFile raf;
    private final boolean ownsFile;   // path constructor: close() commits (legacy API)
    private final int keyLen;
    private final int entrySize;
    private final int maxItems;
    private final int entryStart;
    private final byte[] originalHeader;
    private final long originalLength;
    private long rootOffset;
    private long freeHead;
    private long fileEnd;
    private final Map<Long, byte[]> undo = new HashMap<>();
    private boolean finished;

    /** Opens the index read-write; {@link #close()} commits (legacy convenience API). */
    public NtxUpdater(String path) throws IOException {
        this(new RandomAccessFile(path, "rw"), true);
    }

    /**
     * Works on an already open handle (normally {@link NtxIndexLock#file()}).
     * Nothing is committed unless {@link #commit()} is called; {@link #close()}
     * without commit rolls back.
     */
    public NtxUpdater(RandomAccessFile raf) throws IOException {
        this(raf, false);
    }

    private NtxUpdater(RandomAccessFile raf, boolean ownsFile) throws IOException {
        this.raf = raf;
        this.ownsFile = ownsFile;
        try {
            this.originalHeader = new byte[PAGE];
            raf.seek(0);
            raf.readFully(originalHeader);
            this.originalLength = raf.length();
            this.rootOffset = u32(originalHeader, 4);
            this.freeHead = u32(originalHeader, 8);
            this.entrySize = u16(originalHeader, 12);
            this.keyLen = u16(originalHeader, 14);
            this.maxItems = u16(originalHeader, 18);
            this.entryStart = 2 + (maxItems + 1) * 2;
            if (maxItems < 2 || keyLen < 1 || entrySize < keyLen + 8
                    || entryStart + (maxItems + 1) * entrySize > PAGE) {
                throw new IOException("Unsupported NTX page layout (maxItems=" + maxItems
                    + ", keyLen=" + keyLen + ", itemSize=" + entrySize + ")");
            }
            if (!validPage(rootOffset, true) || !validPage(freeHead, true)) {
                throw new IOException("NTX header points outside the file (root=" + rootOffset
                    + ", free=" + freeHead + ", length=" + originalLength + ")");
            }
            this.fileEnd = Math.max(PAGE, (originalLength + PAGE - 1) / PAGE * PAGE);
        } catch (IOException | RuntimeException e) {
            if (ownsFile) {
                raf.close();
            }
            throw e;
        }
    }

    // ==================== insert ====================

    /** Inserts one (key, recno). Key is padded/truncated to the key length. */
    public void insert(byte[] keyIn, long recno) throws IOException {
        byte[] key = fit(keyIn);

        if (rootOffset == 0) {
            Node leaf = new Node(true);
            leaf.addLeafEntry(0, key, recno);
            long off = allocate();
            writeNode(off, leaf);
            rootOffset = off;
            return;
        }

        // Descend to the leaf, recording the child index taken at each level.
        List<Frame> path = new ArrayList<>();
        long off = rootOffset;
        while (true) {
            Node node = readNode(off);
            int pos = upperBound(node.keys, key);
            path.add(new Frame(off, node, pos));
            if (node.leaf) {
                break;
            }
            off = node.children.get(pos);
        }

        Frame leafFrame = path.get(path.size() - 1);
        leafFrame.node.addLeafEntry(leafFrame.pos, key, recno);

        // Walk back up, splitting overflowed nodes.
        Promotion promo = null;
        for (int level = path.size() - 1; level >= 0; level--) {
            Frame fr = path.get(level);
            Node node = fr.node;
            if (promo != null) {
                node.keys.add(fr.pos, promo.key);
                node.recnos.add(fr.pos, promo.recno);
                node.children.add(fr.pos + 1, promo.rightPage);
                promo = null;
            }
            if (node.keys.size() <= maxItems) {
                writeNode(fr.offset, node);
                return; // no split: nothing above changes
            }
            int mid = node.keys.size() / 2;
            byte[] midKey = node.keys.get(mid);
            long midRecno = node.recnos.get(mid);
            Node right = node.splitOff(mid);
            long rightOff = allocate();
            writeNode(fr.offset, node);
            writeNode(rightOff, right);
            promo = new Promotion(midKey, midRecno, rightOff);

            if (level == 0) {
                Node newRoot = new Node(false);
                newRoot.keys.add(midKey);
                newRoot.recnos.add(midRecno);
                newRoot.children.add(fr.offset);
                newRoot.children.add(rightOff);
                long newRootOff = allocate();
                writeNode(newRootOff, newRoot);
                rootOffset = newRootOff;
            }
        }
    }

    // ==================== delete ====================

    /**
     * Removes the entry ({@code key}, {@code recno}); returns false (changing
     * nothing) if no such entry exists. Handles every case: the entry may be in
     * a leaf or an internal page, among duplicates spread over several pages,
     * and pages may need borrowing/merging afterwards.
     */
    public boolean delete(byte[] keyIn, long recno) throws IOException {
        byte[] key = fit(keyIn);
        if (rootOffset == 0) {
            return false;
        }
        List<Frame> path = new ArrayList<>();
        if (!find(rootOffset, key, recno, path)) {
            return false;
        }

        Frame hit = path.get(path.size() - 1);
        if (!hit.node.leaf) {
            // Replace with the in-order predecessor (the last entry of the
            // right-most leaf of the left subtree), then delete that leaf entry.
            Node internal = hit.node;
            int i = hit.pos;
            long off = internal.children.get(i);
            while (true) {
                Node n = readNode(off);
                if (n.leaf) {
                    path.add(new Frame(off, n, n.keys.size() - 1));
                    break;
                }
                path.add(new Frame(off, n, n.children.size() - 1));
                off = n.children.get(n.children.size() - 1);
            }
            Frame leafFrame = path.get(path.size() - 1);
            internal.keys.set(i, leafFrame.node.keys.get(leafFrame.pos));
            internal.recnos.set(i, leafFrame.node.recnos.get(leafFrame.pos));
            writeNode(hit.offset, internal);
        }

        Frame leaf = path.get(path.size() - 1);
        leaf.node.removeLeafEntry(leaf.pos);
        writeNode(leaf.offset, leaf.node);
        rebalance(path);
        return true;
    }

    /**
     * Searches the whole run of keys equal to {@code key} (it may span several
     * pages and subtrees) for the one with {@code recno}. On success {@code path}
     * holds a frame per level; ancestors carry the child index taken, the last
     * frame the entry index.
     */
    private boolean find(long off, byte[] key, long recno, List<Frame> path) throws IOException {
        Node node = readNode(off);
        int k = lowerBound(node.keys, key);
        while (true) {
            if (!node.leaf) {
                path.add(new Frame(off, node, k));
                if (find(node.children.get(k), key, recno, path)) {
                    return true;
                }
                path.remove(path.size() - 1);
            }
            if (k < node.keys.size() && NtxWriter.compare(node.keys.get(k), key) == 0) {
                if (node.recnos.get(k) == recno) {
                    path.add(new Frame(off, node, k));
                    return true;
                }
                k++;
            } else {
                return false; // past the run of equal keys
            }
        }
    }

    /** Restores the "no empty page" invariant from the bottom of {@code path} up. */
    private void rebalance(List<Frame> path) throws IOException {
        for (int level = path.size() - 1; level >= 1; level--) {
            Node node = path.get(level).node;
            if (!node.keys.isEmpty()) {
                return;
            }
            long nodeOff = path.get(level).offset;
            Frame pf = path.get(level - 1);
            Node parent = pf.node;
            int ci = pf.pos; // index of `node` among parent's children

            // Borrow from a sibling that can spare a key.
            if (ci > 0) {
                long leftOff = parent.children.get(ci - 1);
                Node left = readNode(leftOff);
                if (left.keys.size() >= 2) {
                    node.keys.add(0, parent.keys.get(ci - 1));
                    node.recnos.add(0, parent.recnos.get(ci - 1));
                    node.children.add(0, left.children.remove(left.children.size() - 1));
                    parent.keys.set(ci - 1, left.keys.remove(left.keys.size() - 1));
                    parent.recnos.set(ci - 1, left.recnos.remove(left.recnos.size() - 1));
                    writeNode(leftOff, left);
                    writeNode(nodeOff, node);
                    writeNode(pf.offset, parent);
                    return;
                }
            }
            if (ci < parent.children.size() - 1) {
                long rightOff = parent.children.get(ci + 1);
                Node right = readNode(rightOff);
                if (right.keys.size() >= 2) {
                    node.keys.add(parent.keys.get(ci));
                    node.recnos.add(parent.recnos.get(ci));
                    node.children.add(right.children.remove(0));
                    parent.keys.set(ci, right.keys.remove(0));
                    parent.recnos.set(ci, right.recnos.remove(0));
                    writeNode(rightOff, right);
                    writeNode(nodeOff, node);
                    writeNode(pf.offset, parent);
                    return;
                }
            }

            // Siblings hold one key each: merge (separator comes down).
            if (ci > 0) {
                long leftOff = parent.children.get(ci - 1);
                Node left = readNode(leftOff);
                mergeInto(left, parent, ci - 1, node);
                writeNode(leftOff, left);
                freePage(nodeOff);
            } else {
                long rightOff = parent.children.get(1);
                Node right = readNode(rightOff);
                mergeInto(node, parent, 0, right);
                writeNode(nodeOff, node);
                freePage(rightOff);
            }
            writeNode(pf.offset, parent);
            // the parent lost a key; the loop checks whether it is now empty
        }

        // Root: an internal root left without keys collapses onto its only child.
        Frame rootFrame = path.get(0);
        Node root = rootFrame.node;
        if (!root.leaf && root.keys.isEmpty()) {
            rootOffset = root.children.get(0);
            freePage(rootFrame.offset);
        }
        // An empty root leaf (index now empty) stays in place with count 0.
    }

    /** left := left + separator(sepIdx) + right; removes the separator and right's link. */
    private static void mergeInto(Node left, Node parent, int sepIdx, Node right) {
        left.keys.add(parent.keys.get(sepIdx));
        left.recnos.add(parent.recnos.get(sepIdx));
        left.keys.addAll(right.keys);
        left.recnos.addAll(right.recnos);
        left.children.addAll(right.children);
        parent.keys.remove(sepIdx);
        parent.recnos.remove(sepIdx);
        parent.children.remove(sepIdx + 1);
    }

    // ==================== commit / rollback ====================

    /**
     * Writes the header (version+1, root, free-list head) without ending the
     * update, so the caller can re-read and verify the new tree through the
     * file -- and still {@link #rollback()} if the check fails.
     */
    public void flushHeader() throws IOException {
        if (finished) {
            return;
        }
        byte[] header = originalHeader.clone();
        putU16(header, 2, (u16(originalHeader, 2) + 1) & 0xFFFF);
        putU32(header, 4, rootOffset);
        putU32(header, 8, freeHead);
        raf.seek(0);
        raf.write(header);
    }

    /** Makes the changes durable: header (version+1, root, free list) then flush. */
    public void commit() throws IOException {
        if (finished) {
            return;
        }
        flushHeader();
        raf.getChannel().force(true);
        finished = true;
    }

    /** Undoes every change made through this updater, restoring the file exactly. */
    public void rollback() throws IOException {
        if (finished) {
            return;
        }
        for (Map.Entry<Long, byte[]> e : undo.entrySet()) {
            raf.seek(e.getKey());
            raf.write(e.getValue());
        }
        raf.seek(0);
        raf.write(originalHeader);
        raf.setLength(originalLength);
        raf.getChannel().force(true);
        undo.clear();
        finished = true;
    }

    /** Legacy (path) API: commit and close. Handle API: roll back if not committed. */
    @Override
    public void close() throws IOException {
        try {
            if (!finished) {
                if (ownsFile) {
                    commit();
                } else {
                    rollback();
                }
            }
        } finally {
            if (ownsFile) {
                raf.close();
            }
        }
    }

    // ==================== page node ====================

    private static final class Node {
        final boolean leaf;
        final List<byte[]> keys = new ArrayList<>();
        final List<Long> recnos = new ArrayList<>();
        // children.size() == keys.size() + 1 always; all zeros for a leaf
        final List<Long> children = new ArrayList<>();

        Node(boolean leaf) {
            this.leaf = leaf;
            if (leaf) {
                children.add(0L);
            }
        }

        void addLeafEntry(int pos, byte[] key, long recno) {
            keys.add(pos, key);
            recnos.add(pos, recno);
            children.add(0L);
        }

        void removeLeafEntry(int pos) {
            keys.remove(pos);
            recnos.remove(pos);
            children.remove(children.size() - 1);
        }

        /** Splits off entries (mid, end) into a new right node; drops the median. */
        Node splitOff(int mid) {
            Node right = new Node(leaf);
            right.children.clear();
            right.keys.addAll(keys.subList(mid + 1, keys.size()));
            right.recnos.addAll(recnos.subList(mid + 1, recnos.size()));
            right.children.addAll(children.subList(mid + 1, children.size()));
            keys.subList(mid, keys.size()).clear();
            recnos.subList(mid, recnos.size()).clear();
            children.subList(mid + 1, children.size()).clear();
            return right;
        }
    }

    private static final class Frame {
        final long offset;
        final Node node;
        final int pos;

        Frame(long offset, Node node, int pos) {
            this.offset = offset;
            this.node = node;
            this.pos = pos;
        }
    }

    private static final class Promotion {
        final byte[] key;
        final long recno;
        final long rightPage;

        Promotion(byte[] key, long recno, long rightPage) {
            this.key = key;
            this.recno = recno;
            this.rightPage = rightPage;
        }
    }

    // ==================== page I/O ====================

    private Node readNode(long offset) throws IOException {
        if (!validPage(offset, false)) {
            throw new IOException("NTX page offset " + offset + " is invalid (length " + raf.length() + ")");
        }
        byte[] page = readRaw(offset);
        int count = u16(page, 0);
        if (count > maxItems) {
            throw new IOException("NTX page at " + offset + " claims " + count + " keys (max " + maxItems + ")");
        }
        long firstChild = 0;
        Node node = null;
        for (int i = 0; i <= count; i++) {
            int slot = u16(page, 2 + i * 2);
            if (slot < 2 || slot + 8 + (i < count ? keyLen : 0) > PAGE) {
                throw new IOException("NTX page at " + offset + " has a bad slot offset " + slot);
            }
            long child = u32(page, slot);
            if (i == 0) {
                firstChild = child;
                node = new Node(child == 0); // internal pages have non-zero child links
                node.children.clear();
            }
            node.children.add(node.leaf ? 0L : child);
            if (i < count) {
                node.recnos.add(u32(page, slot + 4));
                byte[] key = new byte[keyLen];
                System.arraycopy(page, slot + 8, key, 0, keyLen);
                node.keys.add(key);
            }
        }
        if (firstChild != 0) {
            for (long c : node.children) {
                if (!validPage(c, false)) {
                    throw new IOException("NTX page at " + offset + " links to invalid page " + c);
                }
            }
        }
        return node;
    }

    /** Writes a page in Harbour's layout, journalling its old image first. */
    private void writeNode(long offset, Node node) throws IOException {
        byte[] page = new byte[PAGE];
        int count = node.keys.size();
        putU16(page, 0, count);
        for (int i = 0; i <= maxItems; i++) {           // all slot offsets (hb_ntxPageInit)
            putU16(page, 2 + i * 2, entryStart + i * entrySize);
        }
        for (int i = 0; i <= count; i++) {
            int slot = entryStart + i * entrySize;
            putU32(page, slot, node.leaf ? 0 : node.children.get(i));
            if (i < count) {
                putU32(page, slot + 4, node.recnos.get(i));
                System.arraycopy(node.keys.get(i), 0, page, slot + 8, keyLen);
            }
        }
        writeRaw(offset, page);
    }

    /** Puts a page on the free list (hb_ntxPageInit + hb_ntxPageFree). */
    private void freePage(long offset) throws IOException {
        byte[] page = new byte[PAGE];
        for (int i = 0; i <= maxItems; i++) {
            putU16(page, 2 + i * 2, entryStart + i * entrySize);
        }
        putU32(page, entryStart, freeHead); // next free page in item 0's child link
        writeRaw(offset, page);
        freeHead = offset;
    }

    /** A page from the free list if there is one, else a new page at the end of file. */
    private long allocate() throws IOException {
        if (freeHead != 0) {
            long off = freeHead;
            byte[] page = readRaw(off);
            long next = u32(page, u16(page, 2)); // item 0's child link
            if (!validPage(next, true)) {
                throw new IOException("NTX free-page list is corrupt at page " + off);
            }
            freeHead = next;
            return off;
        }
        long off = fileEnd;
        fileEnd += PAGE;
        if (raf.length() < fileEnd) {
            raf.setLength(fileEnd);
        }
        return off;
    }

    private byte[] readRaw(long offset) throws IOException {
        byte[] page = new byte[PAGE];
        raf.seek(offset);
        raf.readFully(page);
        return page;
    }

    private void writeRaw(long offset, byte[] page) throws IOException {
        if (offset < originalLength && !undo.containsKey(offset)) {
            undo.put(offset, readRaw(offset));
        }
        raf.seek(offset);
        raf.write(page);
    }

    private boolean validPage(long offset, boolean zeroAllowed) throws IOException {
        if (offset == 0) {
            return zeroAllowed;
        }
        return offset >= PAGE && offset % PAGE == 0 && offset + PAGE <= Math.max(raf.length(), fileEnd);
    }

    private byte[] fit(byte[] in) {
        if (in.length == keyLen) {
            return in;
        }
        byte[] k = new byte[keyLen];
        int n = Math.min(in.length, keyLen);
        System.arraycopy(in, 0, k, 0, n);
        for (int i = n; i < keyLen; i++) {
            k[i] = ' ';
        }
        return k;
    }

    /** First index whose key is greater: as in Clipper, a new entry goes after equal keys. */
    private static int upperBound(List<byte[]> keys, byte[] key) {
        int lo = 0;
        int hi = keys.size();
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (NtxWriter.compare(keys.get(m), key) <= 0) {
                lo = m + 1;
            } else {
                hi = m;
            }
        }
        return lo;
    }

    private static int lowerBound(List<byte[]> keys, byte[] key) {
        int lo = 0;
        int hi = keys.size();
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (NtxWriter.compare(keys.get(m), key) < 0) {
                lo = m + 1;
            } else {
                hi = m;
            }
        }
        return lo;
    }

    // ==================== little-endian ====================

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
            | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    private static void putU16(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32(byte[] b, int o, long v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
        b[o + 2] = (byte) ((v >>> 16) & 0xFF);
        b[o + 3] = (byte) ((v >>> 24) & 0xFF);
    }
}
