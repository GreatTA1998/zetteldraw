package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.Board;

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
     * Tear-delete one Ready page (real remove, not Move) in memory only; disk,
     * outbox and link tombstones wait for {@link #commitPendingDelete} so the
     * UI can offer one Undo. Touches only this page's sheet — never opens or
     * replays another notebook. A new delete commits any prior pending delete
     * first, as do Move / Reorder / Wipe / Create page on any sheet.
     *
     * @return false when the page is not on a Ready sheet or the tear failed;
     *     the sheet is then exactly as before
     */
    boolean deletePage(String boardId);

    /**
     * Put the one pending deleted page back (most recent {@link #deletePage}
     * that has not been committed) from its in-memory pre-tear snapshot — no
     * disk read, no replay. False when nothing is pending or the sheet was
     * replaced meanwhile.
     */
    boolean undoPendingDelete();

    /**
     * Flush the deferred tear to disk/outbox and tombstone links. No-op when
     * nothing is pending. Call on undo-window timeout, dismiss, next delete,
     * or any ink edit (the window ends when the user moves on).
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
     * Files the notebook under {@code parentId}, or makes it top-level when
     * that is null. False when the parent is missing, or is this notebook or
     * one of its descendants. Already being there changes nothing.
     */
    boolean placeNotebook(String notebookId, String parentId);

    /**
     * Reorders {@code notebookId} among its siblings so it sits immediately
     * before {@code beforeSiblingId}, or last among those siblings when that
     * is null. Uses one fractional {@code position} write (no sibling rewrite).
     * False when either id is missing, parents differ, or {@code beforeSiblingId}
     * is the notebook itself. Already in that slot is a no-op success.
     */
    boolean reorderNotebook(String notebookId, String beforeSiblingId);

    /**
     * Runs on the UI thread after sync pulled changes in, once per sync pass.
     * Each screen adds its own and removes only its own, so one screen
     * closing can't silence another.
     */
    void addRemoteChangeListener(Runnable listener);

    void removeRemoteChangeListener(Runnable listener);

    /** Null {@code parentId} when this notebook is top-level. */
    record NotebookInfo(String id, String title, String parentId) {
    }

    /** One stored link. The label is resolved when the page is shown, not stored here. */
    record PageLink(String id, String sourceId, String targetId) {
    }

    /** A page's place in its notebook. {@code notebookId} null is the Scratchpad. */
    record PagePlace(String notebookId, int index, int count) {
    }
}
