package com.zetteldraw.penpoc;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Install seed notebooks. A notebook is one sheet of paper cut into pages.
 *
 * <p>Id keys stay stable ({@code comedy}/{@code journal}/{@code actions.life}) so
 * restores adopt the same rows as older tips; only the visible labels are generic.
 * Existing libraries are never renamed — {@code seedNotebooks} skips any id that
 * already has a row (including tombstones).
 *
 * <p>Trash is not a seed. Devices that ran v171–v174 may still have a normal
 * notebook row titled Trash (legacy seed id); treat it like any user notebook.
 */
public enum Notebook {
    NOTEBOOK_1("comedy", "Notebook 1"),
    NOTEBOOK_2("journal", "Notebook 2"),
    NOTEBOOK_3("actions.life", "Notebook 3");

    public final String id;
    public final String label;
    /**
     * Stable across devices so every install seeds the same notebook rows
     * and sync does not create duplicates.
     */
    public final String uuid;

    Notebook(String id, String label) {
        this.id = id;
        this.label = label;
        this.uuid = UUID.nameUUIDFromBytes(("zetteldraw:notebook:" + id)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }
}
