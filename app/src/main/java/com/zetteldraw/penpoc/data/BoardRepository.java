package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.Board;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * What the UI calls. Nothing here touches the network or waits on sync.
 * Structural writes (move, wipe, delete, notebooks) finish before returning;
 * {@link #saveInk} is write-behind. Returned {@link Board} instances are
 * shared: the same id always maps to the same object, so the UI thread can
 * mutate {@code strokes} and then call {@link #saveInk}. Only the UI thread
 * mutates {@code strokes}.
 */
public interface BoardRepository {
    List<NotebookInfo> notebooks();

    /**
     * One page list: the Scratchpad ({@code notebookId == null}) or a notebook,
     * oldest first. Ready slices only — no ephemeral trailing blank. Empty when
     * the sheet has no slices yet (tap Create new page) or the notebook is gone.
     */
    List<Board> pages(String notebookId);

    /**
     * Append one real blank slice to a Ready sheet and flush. Returns the new
     * page, or null when the sheet is not Ready.
     */
    Board createPage(String notebookId);

    default List<Board> scratchpadPages() {
        return pages(null);
    }

    default List<Board> notebookPages(String notebookId) {
        return pages(notebookId);
    }

    /**
     * Persist ink write-behind. Ready pages ({@code paper != null}) flush the
     * sheet log. Paper-null calls are a no-op — there is no BoardEntity
     * {@code .zdi} write-behind. Never blocks on encoding or file I/O.
     */
    void saveInk(Board page);

    /**
     * Switches this notebook onto its Ready ink log ({@code .zdl}).
     *
     * @return true when the sheet is {@linkplain #isSheetReady Ready} afterward.
     *     False when height is unknown, the notebook is gone, or replay could
     *     not finish — the UI must not show or remember scroll yet.
     */
    boolean ensureSheet(String notebookId, int pageHeight);

    /**
     * True when {@link #pages} for this notebook projects from a fully installed
     * ink-log sheet (not the legacy Room board-row fallback).
     */
    boolean isSheetReady(String notebookId);

    /** True while an ensure for this notebook is in flight (joiners included). */
    default boolean isSheetEnsuring(String notebookId) {
        return false;
    }

    /**
     * Append the page as the newest page of the notebook. Ready sheets only —
     * same {@link #placePageBefore} spine as the UI Move menu (slice id
     * preserved, dest-first disk). Paper-null / unmigrated ids return false.
     *
     * @return false when nothing changed (not Ready, missing source/dest, etc.)
     */
    boolean movePageToNotebook(String boardId, String notebookId);

    /**
     * Place {@code boardId} immediately before {@code beforeBoardId}.
     * Destination notebook is inferred from the target page's sheet.
     * Prefer {@link #placePageBefore(String, String, String)} with an explicit
     * dest so a stale on-screen target cannot misfile into the wrong notebook.
     * Same-notebook Reorder and cross-notebook Move share this spine (UI already
     * did; the old {@code reorderPageAfter} dual path is gone).
     *
     * @return false when nothing changed
     */
    boolean placePageBefore(String boardId, String beforeBoardId);

    /**
     * Place {@code boardId} immediately before {@code beforeBoardId} in
     * {@code destNotebookId} ({@code null} = Scratchpad).
     * Same notebook and cross-notebook both use paper {@code tearMove*} (same
     * paper reorders in place; other notebook tears across). When
     * {@code beforeBoardId} is null <em>or</em> the target belongs to a different
     * sheet than {@code destNotebookId}, the page is appended at the end of the
     * destination (so a stale midline page from the notebook you just left
     * cannot steal the move). Dense pages stay atomic.
     *
     * @return false when nothing changed (missing source/dest, noop append, etc.)
     */
    boolean placePageBefore(String boardId, String beforeBoardId, String destNotebookId);

    /**
     * Clear one Ready page's ink (paper slice wipe + log flush). Paper-null /
     * unmigrated ids are a no-op — open via {@link #ensureSheet} first.
     */
    void wipePage(String boardId);

    /**
     * Tear-delete one Ready page in memory, on its own sheet only (no other
     * notebook is opened). Disk, outbox and link tombstones wait for
     * {@link #commitPendingDelete} so the UI can offer one Undo. A new delete,
     * Move, Reorder, Wipe or Create page commits any pending delete first.
     *
     * @return false when the page is not on a Ready sheet
     */
    boolean deletePage(String boardId);

    /**
     * Put the pending deleted page back from its in-memory pre-tear snapshot
     * (no disk read). False when nothing is pending or the sheet was replaced.
     */
    boolean undoPendingDelete();

    /**
     * Flush the deferred tear to disk/outbox and tombstone links. No-op when
     * nothing is pending. Call on undo-window timeout, dismiss, next delete,
     * or any ink edit.
     */
    void commitPendingDelete();

    /**
     * Stores one link from {@code sourceId} to {@code targetId}. Null when the
     * two ids are the same or that live pair already exists. Copies no ink.
     */
    PageLink createLink(String sourceId, String targetId);

    /** Live links that start or end at this page, oldest first. */
    List<PageLink> linksTouching(String pageId);

    /**
     * Where this page sits right now, read from the lists already in memory.
     * Null when the page is gone. {@code notebookId} null is the Scratchpad.
     * {@code index} is 0-based; {@code count} is Ready slice count.
     */
    PagePlace placeOf(String pageId);

    /** New top-level notebook, ordered after every existing one. Blank titles are rejected (returns null). */
    NotebookInfo createNotebook(String title);

    /**
     * New notebook under {@code parentId}, or top-level when that is null.
     * Blank titles and a missing parent are rejected (returns null).
     */
    NotebookInfo createNotebook(String title, String parentId);

    /** Blank titles are ignored. */
    void renameNotebook(String notebookId, String title);

    /**
     * Tombstones the notebook. Its own pages move back to the Scratchpad.
     * Its children are not deleted: each is promoted to this notebook's parent
     * (or to top-level) and keeps its pages.
     */
    void deleteNotebook(String notebookId);

    /**
     * The one tree/order write. Files the notebook under {@code parentId}
     * (null = top-level) immediately before {@code beforeSiblingId}, or last
     * among those siblings when that is null. Parent and sibling are read in
     * the tree {@link #notebooks()} shows, so a slot the menu lists is a slot
     * this accepts, and afterwards the notebook is shown in it. One transaction
     * writes the notebook's row (parent + fractional position) and, when a
     * stored loop runs through the new parent, the one pointer on it the tree
     * rule already ignores, so a refused or failed call leaves the tree exactly
     * as it was. False when the notebook or the parent is gone, the parent is
     * shown at or below the notebook, or the sibling is not shown under that
     * parent. Already shown in that slot changes nothing.
     */
    boolean placeNotebook(String notebookId, String parentId, String beforeSiblingId);

    /**
     * Sets the archive view/filter flag. Does not move the notebook or change
     * {@code parentId}; unarchive restores the same place. No-op when missing
     * or already in that state.
     */
    void setNotebookArchived(String notebookId, boolean archived);

    /**
     * Runs on the UI thread after sync pulled changes in, once per sync pass.
     * Each screen adds its own and removes only its own, so one screen
     * closing can't silence another.
     */
    void addRemoteChangeListener(Runnable listener);

    void removeRemoteChangeListener(Runnable listener);

    /**
     * {@code parentId} is the parent this notebook is shown under; null at top
     * level. A stored parent that is missing, deleted or below this notebook
     * reads as null, so the list is always a forest in which every live
     * notebook has exactly one place. {@code archived} is the view/filter flag
     * (default hierarchy hides archived; Archive shows them).
     */
    record NotebookInfo(String id, String title, String parentId, boolean archived) {
    }

    /**
     * Hierarchy for one view: only rows with {@code archived == wantArchived}.
     * Display parent is the SoT shown parent when that parent is in the same
     * view; otherwise null (orphan root leaf). SoT parent is unchanged.
     */
    static List<NotebookInfo> hierarchyView(List<NotebookInfo> all, boolean wantArchived) {
        HashSet<String> ids = new HashSet<>();
        for (NotebookInfo n : all) {
            if (n.archived() == wantArchived) {
                ids.add(n.id());
            }
        }
        ArrayList<NotebookInfo> out = new ArrayList<>();
        for (NotebookInfo n : all) {
            if (n.archived() != wantArchived) {
                continue;
            }
            String parent = n.parentId() != null && ids.contains(n.parentId()) ? n.parentId() : null;
            out.add(parent == n.parentId() ? n : new NotebookInfo(n.id(), n.title(), parent, n.archived()));
        }
        return out;
    }

    /** One stored link. The label is resolved when the page is shown, not stored here. */
    record PageLink(String id, String sourceId, String targetId) {
    }

    /** A page's place in its notebook. {@code notebookId} null is the Scratchpad. */
    record PagePlace(String notebookId, int index, int count) {
    }
}
