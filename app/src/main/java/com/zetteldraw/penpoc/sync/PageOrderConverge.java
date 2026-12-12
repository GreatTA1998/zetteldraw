package com.zetteldraw.penpoc.sync;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.SyncStore;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Materialize a {@code converge_required} claim answer with the existing
 * delete and place spines. The caller claims with {@code page_order_rev}
 * only after {@link #apply} returns.
 */
public final class PageOrderConverge {
    public interface Blobs {
        byte[] get(String hash) throws IOException;
    }

    /** Tests inject a crash after each base install, delete, or place. */
    public static volatile Runnable afterOp;

    private PageOrderConverge() {
    }

    public static void apply(RoomBoardRepository repo, JSONObject answer, Blobs blobs) throws IOException {
        JSONArray logs = answer.optJSONArray("logs");
        if (logs == null) {
            throw new IOException("Hand back page order missing logs");
        }
        ArrayList<Target> targets = new ArrayList<>();
        for (int i = 0; i < logs.length(); i++) {
            targets.add(Target.parse(logs.optJSONObject(i)));
        }
        targets.sort((a, b) -> a.logId.compareTo(b.logId));
        ArrayList<String> deleted = strings(answer.optJSONArray("deleted"));

        for (Target target : targets) {
            if (!repo.openSheetForConverge(target.notebookId)) {
                throw new IOException("Hand back could not open " + target.logId);
            }
            if (!target.baseHash.equals(repo.localInkLogHash(target.logId))) {
                installBase(repo, target, blobs.get(target.baseHash));
            }
            if (!target.baseHash.equals(repo.localInkLogHash(target.logId))) {
                throw new IOException("Hand back base did not install for " + target.logId);
            }
            touched();
        }

        HashSet<String> doomed = new HashSet<>(deleted);
        for (Target target : targets) {
            for (Board page : repo.pages(target.notebookId)) {
                if (doomed.remove(page.id)) {
                    if (!repo.deletePage(page.id)) {
                        throw new IOException("Hand back delete refused " + page.id);
                    }
                    repo.commitPendingDelete();
                    touched();
                }
            }
        }

        for (Target target : targets) {
            ArrayList<String> current = ids(repo.pages(target.notebookId));
            HashSet<String> kept = longestKept(target.pageIds, current);
            for (int i = target.pageIds.size() - 1; i >= 0; i--) {
                String id = target.pageIds.get(i);
                if (kept.contains(id)) {
                    continue;
                }
                String before = i + 1 < target.pageIds.size() ? target.pageIds.get(i + 1) : null;
                if (!repo.placePageBefore(id, before, target.notebookId)) {
                    throw new IOException("Hand back move refused " + id);
                }
                touched();
            }
        }

        repo.awaitInkWrites();
        HashSet<String> gone = new HashSet<>(deleted);
        for (Target target : targets) {
            List<String> disk = repo.diskPageIds(target.logId);
            if (disk == null || !disk.equals(target.pageIds)) {
                throw new IOException("Hand back disk order mismatch for " + target.logId);
            }
            for (String id : disk) {
                if (gone.contains(id)) {
                    throw new IOException("Hand back deleted page still on disk " + id);
                }
            }
        }
        ArrayList<String> sheets = new ArrayList<>();
        sheets.add(NotebookPaper.sheetId(null));
        for (var info : repo.notebooks()) {
            sheets.add(info.id());
        }
        for (String sheet : sheets) {
            List<String> disk = repo.diskPageIds(sheet);
            if (disk == null) {
                continue;
            }
            for (String id : disk) {
                if (gone.contains(id)) {
                    throw new IOException("Hand back deleted page still on disk " + id);
                }
            }
        }
    }

    /** Longest subsequence of {@code desired} already in {@code current}'s order. */
    public static HashSet<String> longestKept(List<String> desired, List<String> current) {
        HashMap<String, Integer> at = new HashMap<>();
        for (int i = 0; i < current.size(); i++) {
            at.put(current.get(i), i);
        }
        ArrayList<String> ids = new ArrayList<>();
        ArrayList<Integer> ranks = new ArrayList<>();
        for (String id : desired) {
            Integer rank = at.get(id);
            if (rank != null) {
                ids.add(id);
                ranks.add(rank);
            }
        }
        int n = ranks.size();
        int[] len = new int[n];
        int[] prev = new int[n];
        int best = -1;
        for (int i = 0; i < n; i++) {
            len[i] = 1;
            prev[i] = -1;
            for (int j = 0; j < i; j++) {
                if (ranks.get(j) < ranks.get(i) && len[j] + 1 > len[i]) {
                    len[i] = len[j] + 1;
                    prev[i] = j;
                }
            }
            if (best < 0 || len[i] > len[best]) {
                best = i;
            }
        }
        HashSet<String> kept = new HashSet<>();
        for (int i = best; i >= 0; i = prev[i]) {
            kept.add(ids.get(i));
        }
        return kept;
    }

    private static void installBase(RoomBoardRepository repo, Target target, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Hand back base blob empty for " + target.logId);
        }
        NotebookLogEntity row = new NotebookLogEntity();
        row.id = target.logId;
        row.notebookId = target.notebookId;
        row.inkHash = target.baseHash;
        row.inkBytes = bytes.length;
        row.sliceHeight = 800;
        row.updatedAt = 1L;
        row.rev = 1L;
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.logs.add(row);
        page.blobs.put(target.baseHash, bytes);
        SyncStore.InkPullPolicy prev = repo.inkPullPolicy();
        repo.setInkPullPolicy(SyncStore.InkPullPolicy.CLAIM_ADOPT);
        try {
            repo.applyPull(page);
        } finally {
            repo.setInkPullPolicy(prev);
        }
        if (!repo.openSheetForConverge(target.notebookId)) {
            throw new IOException("Hand back could not reopen " + target.logId);
        }
    }

    private static void touched() throws IOException {
        Runnable hook = afterOp;
        if (hook != null) {
            hook.run();
        }
    }

    private static ArrayList<String> ids(List<Board> pages) {
        ArrayList<String> ids = new ArrayList<>(pages.size());
        for (Board page : pages) {
            ids.add(page.id);
        }
        return ids;
    }

    private static ArrayList<String> strings(JSONArray array) {
        ArrayList<String> out = new ArrayList<>();
        if (array == null) {
            return out;
        }
        for (int i = 0; i < array.length(); i++) {
            String id = array.optString(i, "");
            if (!id.isEmpty()) {
                out.add(id);
            }
        }
        return out;
    }

    private static final class Target {
        final String logId;
        final String notebookId;
        final String baseHash;
        final List<String> pageIds;

        Target(String logId, String notebookId, String baseHash, List<String> pageIds) {
            this.logId = logId;
            this.notebookId = notebookId;
            this.baseHash = baseHash;
            this.pageIds = pageIds;
        }

        static Target parse(JSONObject row) throws IOException {
            if (row == null) {
                throw new IOException("Hand back page order log missing");
            }
            String logId = row.optString("log_id", "");
            String base = row.optString("base_hash", "");
            if (logId.isEmpty() || base.length() != 64) {
                throw new IOException("Hand back page order log incomplete");
            }
            String notebook = null;
            if (!row.isNull("notebook_id")) {
                String raw = row.optString("notebook_id", "");
                if (!raw.isEmpty() && !"scratchpad".equals(raw)) {
                    notebook = raw;
                }
            }
            if (!logId.equals(NotebookPaper.sheetId(notebook))) {
                throw new IOException("Hand back log id does not match notebook " + logId);
            }
            return new Target(logId, notebook, base, Collections.unmodifiableList(strings(row.optJSONArray("page_ids"))));
        }
    }
}
