package com.zetteldraw.web;

import com.zetteldraw.penpoc.data.db.BoardEntity;
import com.zetteldraw.penpoc.data.db.NotebookEntity;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.OutboxEntry;
import com.zetteldraw.penpoc.data.db.PageLinkEntity;
import com.zetteldraw.penpoc.data.db.SyncState;
import com.zetteldraw.penpoc.data.db.ZettelDao;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Predicate;

/**
 * The Room tables as maps. Every outermost transaction, and every write outside
 * one, ends by writing the whole snapshot to {@code rows.bin} and syncing it, so
 * a returned write is on disk. A throwing transaction restores the maps.
 */
final class WebDatabase extends ZettelDatabase implements ZettelDao {
    private static final int FORMAT = 1;
    private final File file;
    private Map<String, NotebookEntity> notebooks = new HashMap<>();
    private Map<String, NotebookLogEntity> logs = new HashMap<>();
    private Map<String, PageLinkEntity> links = new HashMap<>();
    private Map<String, BoardEntity> boards = new HashMap<>();
    private Map<String, OutboxEntry> outbox = new HashMap<>();
    private SyncState state;
    private int depth;
    private boolean dirty;

    WebDatabase(File file) throws IOException {
        this.file = file;
        if (file.isFile()) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
                read(in);
            }
        }
    }

    @Override
    public ZettelDao dao() {
        return this;
    }

    @Override
    public void runInTransaction(Runnable body) {
        runInTransaction(() -> {
            body.run();
            return null;
        });
    }

    @Override
    public <V> V runInTransaction(Callable<V> body) {
        Object[] before = depth == 0 ? tables() : null;
        depth++;
        boolean ok = false;
        try {
            V value = body.call();
            ok = true;
            return value;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            depth--;
            if (before != null && !ok) {
                restore(before);
            } else if (depth == 0) {
                commit();
            }
        }
    }

    private Object[] tables() {
        return new Object[] {new HashMap<>(notebooks), new HashMap<>(logs), new HashMap<>(links),
                new HashMap<>(boards), new HashMap<>(outbox), state, dirty};
    }

    @SuppressWarnings("unchecked")
    private void restore(Object[] t) {
        notebooks = (Map<String, NotebookEntity>) t[0];
        logs = (Map<String, NotebookLogEntity>) t[1];
        links = (Map<String, PageLinkEntity>) t[2];
        boards = (Map<String, BoardEntity>) t[3];
        outbox = (Map<String, OutboxEntry>) t[4];
        state = (SyncState) t[5];
        dirty = (Boolean) t[6];
    }

    private void changed() {
        dirty = true;
        if (depth == 0) {
            commit();
        }
    }

    private void commit() {
        if (!dirty) {
            return;
        }
        File staged = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(staged)) {
            write(new DataOutputStream(new BufferedOutputStream(out, 1 << 16)));
            out.getFD().sync();
        } catch (IOException e) {
            throw new IllegalStateException("Could not save to browser storage: " + e.getMessage(), e);
        }
        if (!staged.renameTo(file)) {
            throw new IllegalStateException("Could not save to browser storage.");
        }
        dirty = false;
    }

    private static <T> List<T> select(Map<String, T> table, Predicate<T> keep, Comparator<T> order) {
        ArrayList<T> out = new ArrayList<>();
        for (T row : table.values()) {
            if (keep.test(row)) {
                out.add(row);
            }
        }
        if (order != null) {
            out.sort(order);
        }
        return out;
    }

    private static <T> List<T> copies(List<T> rows, java.util.function.UnaryOperator<T> copy) {
        rows.replaceAll(copy);
        return rows;
    }

    private static <T> T copyOf(T row, java.util.function.UnaryOperator<T> copy) {
        return row == null ? null : copy.apply(row);
    }

    private static final Comparator<String> NULLS_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());

    @Override
    public List<NotebookEntity> liveNotebooks() {
        return copies(select(notebooks, n -> n.deletedAt == null,
                Comparator.comparing((NotebookEntity n) -> n.position).thenComparing(n -> n.id)), NotebookEntity::copy);
    }

    @Override
    public NotebookEntity notebook(String id) {
        return copyOf(notebooks.get(id), NotebookEntity::copy);
    }

    @Override
    public String lastNotebookPosition() {
        String max = null;
        for (NotebookEntity n : notebooks.values()) {
            if (max == null || n.position.compareTo(max) > 0) {
                max = n.position;
            }
        }
        return max;
    }

    @Override
    public void upsertNotebook(NotebookEntity notebook) {
        notebooks.put(notebook.id, notebook.copy());
        changed();
    }

    @Override
    public void deleteNotebookRow(String id) {
        notebooks.remove(id);
        changed();
    }

    @Override
    public NotebookLogEntity notebookLog(String id) {
        return copyOf(logs.get(id), NotebookLogEntity::copy);
    }

    @Override
    public List<NotebookLogEntity> liveNotebookLogs() {
        return copies(select(logs, l -> l.deletedAt == null && l.conflictOf == null, null), NotebookLogEntity::copy);
    }

    @Override
    public List<NotebookLogEntity> conflictLogCopies() {
        return copies(select(logs, l -> l.deletedAt == null && l.conflictOf != null, null), NotebookLogEntity::copy);
    }

    @Override
    public void upsertNotebookLog(NotebookLogEntity log) {
        logs.put(log.id, log.copy());
        changed();
    }

    @Override
    public void deleteNotebookLog(String id) {
        logs.remove(id);
        changed();
    }

    @Override
    public PageLinkEntity pageLink(String id) {
        return copyOf(links.get(id), PageLinkEntity::copy);
    }

    @Override
    public PageLinkEntity liveLink(String sourceId, String targetId) {
        List<PageLinkEntity> hit = select(links, l -> l.deletedAt == null
                && l.sourceId.equals(sourceId) && l.targetId.equals(targetId), null);
        return hit.isEmpty() ? null : hit.get(0).copy();
    }

    private static final Comparator<PageLinkEntity> LINK_ORDER =
            Comparator.comparingLong((PageLinkEntity l) -> l.createdAt).thenComparing(l -> l.id);

    @Override
    public List<PageLinkEntity> liveLinksTouching(String pageId) {
        return copies(select(links, l -> l.deletedAt == null
                && (l.sourceId.equals(pageId) || l.targetId.equals(pageId)), LINK_ORDER), PageLinkEntity::copy);
    }

    @Override
    public List<PageLinkEntity> livePageLinks() {
        return copies(select(links, l -> l.deletedAt == null, LINK_ORDER), PageLinkEntity::copy);
    }

    @Override
    public void upsertPageLink(PageLinkEntity link) {
        links.put(link.id, link.copy());
        changed();
    }

    @Override
    public BoardEntity board(String id) {
        return copyOf(boards.get(id), BoardEntity::copy);
    }

    @Override
    public List<BoardEntity> liveBoardsForIndex() {
        return copies(select(boards, b -> b.deletedAt == null, Comparator.comparing((BoardEntity b) -> b.notebookId, NULLS_FIRST)
                .thenComparing(b -> b.position).thenComparing(b -> b.id)), BoardEntity::copy);
    }

    @Override
    public void upsertBoard(BoardEntity board) {
        boards.put(board.id, board.copy());
        changed();
    }

    private static String key(String entity, String id) {
        return entity + "\n" + id;
    }

    private static OutboxEntry copy(OutboxEntry e) {
        OutboxEntry c = new OutboxEntry();
        c.entity = e.entity;
        c.id = e.id;
        c.op = e.op;
        c.queuedAt = e.queuedAt;
        return c;
    }

    @Override
    public void upsertOutbox(OutboxEntry entry) {
        outbox.put(key(entry.entity, entry.id), copy(entry));
        changed();
    }

    @Override
    public OutboxEntry outbox(String entity, String id) {
        return copyOf(outbox.get(key(entity, id)), WebDatabase::copy);
    }

    @Override
    public List<OutboxEntry> outboxBatch(int limit) {
        List<OutboxEntry> all = select(outbox, e -> true, Comparator.comparingInt((OutboxEntry e) ->
                OutboxEntry.NOTEBOOK.equals(e.entity) ? 0 : 1).thenComparingLong(e -> e.queuedAt));
        return copies(new ArrayList<>(all.subList(0, Math.min(limit, all.size()))), WebDatabase::copy);
    }

    @Override
    public int outboxCount() {
        return outbox.size();
    }

    @Override
    public long maxQueuedAt() {
        long max = 0;
        for (OutboxEntry e : outbox.values()) {
            max = Math.max(max, e.queuedAt);
        }
        return max;
    }

    @Override
    public int deleteOutboxIfUnchanged(String entity, String id, long queuedAt) {
        OutboxEntry e = outbox.get(key(entity, id));
        if (e == null || e.queuedAt != queuedAt) {
            return 0;
        }
        deleteOutbox(entity, id);
        return 1;
    }

    @Override
    public void deleteOutbox(String entity, String id) {
        outbox.remove(key(entity, id));
        changed();
    }

    @Override
    public SyncState syncState() {
        if (state == null) {
            return null;
        }
        SyncState c = new SyncState();
        c.cursor = state.cursor;
        c.lastOkAt = state.lastOkAt;
        c.restoring = state.restoring;
        return c;
    }

    @Override
    public void upsertSyncState(SyncState next) {
        state = new SyncState();
        state.cursor = next.cursor;
        state.lastOkAt = next.lastOkAt;
        state.restoring = next.restoring;
        changed();
    }

    private void write(DataOutputStream out) throws IOException {
        out.writeInt(FORMAT);
        out.writeInt(notebooks.size());
        for (NotebookEntity n : notebooks.values()) {
            str(out, n.id, n.title, n.position, n.parentId);
            num(out, n.createdAt, n.updatedAt, n.rev);
            opt(out, n.deletedAt);
            out.writeBoolean(n.archived);
        }
        out.writeInt(logs.size());
        for (NotebookLogEntity l : logs.values()) {
            str(out, l.id, l.notebookId, l.inkHash, l.conflictOf);
            num(out, l.inkBytes, l.sliceHeight, l.createdAt, l.updatedAt, l.rev);
            opt(out, l.deletedAt);
        }
        out.writeInt(links.size());
        for (PageLinkEntity l : links.values()) {
            str(out, l.id, l.sourceId, l.targetId);
            num(out, l.createdAt, l.updatedAt, l.rev);
            opt(out, l.deletedAt);
        }
        out.writeInt(boards.size());
        for (BoardEntity b : boards.values()) {
            str(out, b.id, b.notebookId, b.position, b.inkHash, b.thumbHash, b.conflictOf);
            num(out, b.inkBytes, b.createdAt, b.updatedAt, b.rev);
            opt(out, b.deletedAt);
        }
        out.writeInt(outbox.size());
        for (OutboxEntry e : outbox.values()) {
            str(out, e.entity, e.id, e.op);
            num(out, e.queuedAt);
        }
        out.writeBoolean(state != null);
        if (state != null) {
            num(out, state.cursor);
            opt(out, state.lastOkAt);
            out.writeBoolean(state.restoring);
        }
        out.flush();
    }

    private void read(DataInputStream in) throws IOException {
        if (in.readInt() != FORMAT) {
            throw new IOException("Unknown browser database format.");
        }
        for (int i = in.readInt(); i > 0; i--) {
            NotebookEntity n = new NotebookEntity();
            n.id = str(in);
            n.title = str(in);
            n.position = str(in);
            n.parentId = str(in);
            n.createdAt = in.readLong();
            n.updatedAt = in.readLong();
            n.rev = in.readLong();
            n.deletedAt = opt(in);
            n.archived = in.readBoolean();
            notebooks.put(n.id, n);
        }
        for (int i = in.readInt(); i > 0; i--) {
            NotebookLogEntity l = new NotebookLogEntity();
            l.id = str(in);
            l.notebookId = str(in);
            l.inkHash = str(in);
            l.conflictOf = str(in);
            l.inkBytes = in.readLong();
            l.sliceHeight = (int) in.readLong();
            l.createdAt = in.readLong();
            l.updatedAt = in.readLong();
            l.rev = in.readLong();
            l.deletedAt = opt(in);
            logs.put(l.id, l);
        }
        for (int i = in.readInt(); i > 0; i--) {
            PageLinkEntity l = new PageLinkEntity();
            l.id = str(in);
            l.sourceId = str(in);
            l.targetId = str(in);
            l.createdAt = in.readLong();
            l.updatedAt = in.readLong();
            l.rev = in.readLong();
            l.deletedAt = opt(in);
            links.put(l.id, l);
        }
        for (int i = in.readInt(); i > 0; i--) {
            BoardEntity b = new BoardEntity();
            b.id = str(in);
            b.notebookId = str(in);
            b.position = str(in);
            b.inkHash = str(in);
            b.thumbHash = str(in);
            b.conflictOf = str(in);
            b.inkBytes = in.readLong();
            b.createdAt = in.readLong();
            b.updatedAt = in.readLong();
            b.rev = in.readLong();
            b.deletedAt = opt(in);
            boards.put(b.id, b);
        }
        for (int i = in.readInt(); i > 0; i--) {
            OutboxEntry e = new OutboxEntry();
            e.entity = str(in);
            e.id = str(in);
            e.op = str(in);
            e.queuedAt = in.readLong();
            outbox.put(key(e.entity, e.id), e);
        }
        if (in.readBoolean()) {
            state = new SyncState();
            state.cursor = in.readLong();
            state.lastOkAt = opt(in);
            state.restoring = in.readBoolean();
        }
    }

    private static void str(DataOutputStream out, String... values) throws IOException {
        for (String v : values) {
            out.writeBoolean(v != null);
            if (v != null) {
                out.writeUTF(v);
            }
        }
    }

    private static void num(DataOutputStream out, long... values) throws IOException {
        for (long v : values) {
            out.writeLong(v);
        }
    }

    private static void opt(DataOutputStream out, Long value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) {
            out.writeLong(value);
        }
    }

    private static String str(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static Long opt(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readLong() : null;
    }
}
