package com.zetteldraw.penpoc;

import com.zetteldraw.penpoc.data.NotebookPaper;

/**
 * One page: a slice id on a notebook's paper, and nothing else.
 *
 * <p>The paper owns every fact about the page (its index, origin, height and
 * ink), so those are read from it, never copied here. The only state is which
 * notebook holds the page and that notebook's open paper; {@link #seat} is the
 * one place either changes.
 */
public final class Board {
    public final String id;
    /** Written whole by {@link #seat}, so any thread reads a sheet and paper that belong together. */
    private volatile Seat seat = new Seat(null, null);

    private record Seat(String sheetId, NotebookPaper paper) {}

    public Board(String id) {
        this.id = id;
    }

    /** Point this page at its notebook's sheet and open paper (null while that notebook is evicted). */
    public void seat(String sheetId, NotebookPaper paper) {
        seat = new Seat(sheetId, paper);
    }

    /** Sheet of the notebook that holds this page. */
    public String sheetId() {
        return seat.sheetId();
    }

    /** The notebook's open paper, or null while it is not in memory. */
    public NotebookPaper paper() {
        return seat.paper();
    }

    /** Index of this page on {@link #paper}, or -1 when the paper is closed or no longer has it. */
    public int sliceIndex() {
        NotebookPaper paper = paper();
        return paper == null ? -1 : paper.indexOfSliceId(id);
    }

    /** Paper y of this page's top edge (0 when not on an open paper). */
    public float paperOrigin() {
        NotebookPaper paper = paper();
        int index = paper == null ? -1 : paper.indexOfSliceId(id);
        return index < 0 ? 0f : paper.origin(index);
    }

    /** Page height in paper pixels (0 when not on an open paper). */
    public int slicePx() {
        NotebookPaper paper = paper();
        int index = paper == null ? -1 : paper.indexOfSliceId(id);
        return index < 0 ? 0 : paper.heightAt(index);
    }

    /**
     * True when this id has no ink on the live paper (or is orphaned). Content
     * helper only — Ready slices are real pages either way; Link / Reorder /
     * Share / Move / ⋮ do not gate on this.
     */
    public boolean isBlank() {
        NotebookPaper paper = paper();
        int index = paper == null ? -1 : paper.indexOfSliceId(id);
        return index < 0 || !paper.containsInk(index);
    }
}
