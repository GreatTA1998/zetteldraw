# Product behavior (canonical)

Short description of **what Zetteldraw does** and **how the Boox UI works**. Use this to stay aligned and to **prevent regressions**. Detail and proofs live elsewhere — do not invent features beyond this doc and the linked specs.

| Deeper topic | Spec |
| --- | --- |
| Irreversible bugs + enforced guarantees | [CORRECTNESS.md](./CORRECTNESS.md) |
| Live writer, Prepare transfer, Hand off | [CORRECTNESS.md](./CORRECTNESS.md) + README sync sections |
| Web companion | [ARCHITECTURE.md](../ARCHITECTURE.md) |

Tip APK: [https://zetteldraw.com/apk](https://zetteldraw.com/apk). Target device: **Boox Go 7 Color II**.

---

## What it is

Zetteldraw is a **handwriting-first notebook** for Boox. Live ink uses the Onyx `TouchHelper` raw/scribble path (not Android `View` drawing). Day-to-day writing is **local-first**: at launch every local notebook and page shows with its ink, and the pen works offline or online; sync runs in the background and never gates the screen.

A **notebook** is one continuous sheet of paper. A **page** is a slice of that sheet (cut, moved, or deleted). A **stroke** is points on the paper — it has an id and **no page**. Sync is one append-only ink log per notebook. **Only one live-writer Boox** may edit; others are read-only until Hand off. The web companion runs the same notebook code in the browser and can edit only while that browser is the live writer ([ARCHITECTURE.md](../ARCHITECTURE.md)).

Seed top-level notebooks: Notebook 1, Notebook 2, Notebook 3 (brand-new installs only; upgrades and restore pulls never rename or re-seed an existing library). Scratchpad is the pinned endless blank sheet outside the tree. There is no built-in Trash; optional recycling is a normal user notebook.

---

## Main UI chrome

**Compact top bar** (one strip). Scratchpad (sheet icon) | active-notebook chip | **+** | Undo · Redo | Pen · Eraser · Lasso | Settings. No persistent list of top-level notebooks and no child bars. On Scratchpad the chip shows the most recent notebook; one tap selects it, a second tap opens the **shared hierarchy menu** (same one Move / Place under use) to pick any notebook or **+ New notebook**. Long-press the chip: rename, **Place under…**, make top-level, or delete. Delete promotes children to the deleted notebook’s parent (or top-level) and sends that notebook’s own pages to Scratchpad.

**Tools.** Active tool gets a 2 dp underline; Undo / Redo fade when empty. Pen is **black only** (fountain, default 0.50 mm). Tapping Pen while it is selected opens the **width popover** (toolbar popover: hangs from the button, pen paused, outside tap closes): a tick slider 0.35 · 0.5 · 0.75 · 1 · 1.5 · 2 · 3 mm over a preview line; releasing on a tick picks it and closes. The width is device-local (kept across restarts, not synced) and only changes new strokes, which store their own per-point widths. Eraser deletes whole strokes; Wipe clears a page (via **⋮**). One `ToolController.setTool` path keeps chrome, `PageInkView`, and the raw brush aligned (no pen-draws-dash). Root overlays must not cover the top bar.

**Drawing area.** Continuous vertical scroll of pages split by a dashed line. Finger scrolls; stylus draws. Ready slices only; append via **Create new page** (not a soft trailing blank). Page chrome: top-left **k/n**; bottom-left link refs then **Link · Reorder**; bottom-right **Move · ⋮**.

**Mode UIs.** Link and Reorder use a **bottom snackbar** with Confirm/Cancel and normal nav (chip menu + scroll). Do **not** fold temporary mode chrome into the top bar or rename the standing Link / Move / Reorder labels. Move and Place under use the **shared hierarchy notebook menu** (wide multi-column packed tree over the drawing area), not snackbar+nav.

**Pages.** Every Ready slice is a real page — blank or inked — with the same Link / Reorder / Move / ⋮ actions. Create-new-page is a control, not a page.

**Tap feedback.** Quiet ambient micro-sounds on UI `ACTION_DOWN` (cycle leaf → water → wood → fabric → pebble). Ink path stays silent.

---

## Notebook open and navigation

- **First open** of a collection → last page (or empty sheet + Create new page).
- **Return** → restore prior scroll (session + SharedPreferences). Page **links** still jump to the linked page.
- Paint only when the ink-log sheet is **Ready**. Page counts and `k/n` come from the Ready paper projection (ink log).
- Switching collections clears previous ink if the target sheet is not Ready yet (no parent ink under a child’s tab).

---

## Page Link, Reorder, Move, Place under

| Control | Behavior |
| --- | --- |
| **Link** | Snackbar; navigate to target; Confirm stores two page ids. Copy: *Linking A to B*. |
| **Reorder** | Snackbar; target = page under viewport midline; Confirm places source **before** target (cross-notebook allowed). Midline past last page (over Create new page) → append. Dest = **open collection**. |
| **Move** | Hierarchy menu; pick notebook or **+ New notebook**; page appends as newest (page id + move safety kept). |
| **Place under…** | Same hierarchy menu; pick parent (self/descendants omitted). Sets `parent_id` only — does not merge sheets. |
| **Hold a notebook row** (any hierarchy menu) | Drag to reorganize: release on the **upper half** of a row = before it (same parent); **lower half** = into it as last child; **empty panel space** = top-level, last. Dragged notebook and its subtree are never targets; every other listed slot takes a drop (a notebook whose stored parent is missing or on a loop is listed at top level and is a normal target there; dropping a loop member into its mate works and leaves the mate where it showed). One `placeNotebook(id, parent, before)` call on release, nothing is written before it, and the result shows where the mark was. The menu reopens once with the new order; outside tap / chip close it as always. |
| **⋮** | **Wipe** and **Delete page** — no confirm. Wipe clears ink and keeps the page; delete removes the page. Both show one ~5s Undo snackbar; sync deferred until commit. |

Move / reorder resolve by **page id**; cross-notebook dest rewrite before source tear; Confirm disabled while lists load or on invalid source.

---

## Lasso / selection

1. Circle ink → majority-in-outline select (paper coordinates, including across the dashed mark).
2. Floating pill above the box: **Cut · Copy · Delete** (optional Paste if clipboard full).
3. Drag moves the group in the visible viewport. After drag commit, **selection stays active** (menu + handles) until tap-outside / Cut / Delete / tool change — Notes-like.
4. Tool **stays Lasso** after move/cancel (no auto-switch to Pen).
5. Cross-page transport: **Copy/Cut → normal scroll/nav → long-press Paste** at the hold point. No edge-scroll-during-drag; no top tap-anywhere paste bar.

---

## Sync model (locked)

**One live SoT Boox per Google account.** Cloud is **backup** while that device is leased. Day-to-day: live device **uploads**; others read-only until Hand off.

| Role | Ink |
| --- | --- |
| **Live writer** | **Push-only** — never adopt remote over local (except equal/idempotent). Never short-overwrite longer local disk. |
| **Non-writer / first restore / Hand off claim** | Catch-up pull may adopt longer remote. |

**Ceremony:** live Boox Settings → **Prepare transfer** (final sync + server ack; stays on device) → computer web Settings → **Hand off** → new device signs in and **claims**. Hand off stays **disabled** until Prepare transfer **or** higher-friction lost-device confirm, and backup is ready. Cancel Hand off restores the previous live writer. Never-synced device: pull before push; untouched seeds must not clobber cloud.

A web library listing is **not** a restore-safe proof. Multi-device concurrent edit of one notebook is **not** supported (no stroke CRDT).

**Compact & back-up** (Settings, manual): rewrites each log to header + live strokes in a sidecar and swaps the live `.zdl` only when the sidecar replayed to the same ink, the result is shorter, and the live log still matches the snapshot. Then it pushes through the same sync routes Prepare transfer uses, without sealing the hand-off. Ends with `before → after (n% smaller)` and `confirmed` or `pending`. Details: [compact-backup.md](./compact-backup.md).

---

## Web companion

https://zetteldraw.com runs Boox's own notebook code (compiled to WebAssembly) on the browser's private storage. A browser that is not the live writer is a read-only copy. After Hand off, or Switch editing to this browser, it can draw, add, move, reorder and delete pages, and create, rename, nest, archive and delete notebooks. Each change is saved in the browser before the UI confirms it and then syncs like a Boox. The ceremony: Hand off / Cancel / lost-device. See [ARCHITECTURE.md](../ARCHITECTURE.md).

---

## Must not regress (tester checklist)

Use this as a smoke list against tip/Play builds. Prefer failing closed over shipping a “heal” that shortens or clobbers ink.

**Always write**

- [ ] Cold launch offline: local notebooks open with ink; pen works before any sync success.
- [ ] Sync never blanks or blocks the drawing surface to wait for network.

**Chrome / tools**

- [ ] Chip shows the open notebook (underlined) or the MRU notebook on Scratchpad (not underlined); no child bars, no stray tabs.
- [ ] Parent ↔ child switch does not leave the other sheet’s ink painted while not Ready.
- [ ] Pen / Eraser / Lasso underline matches what the stylus does (single tool path); pen never draws a lasso dash; no added pen lag.
- [ ] After lasso drag, tool stays **Lasso**; selection remains until tap-outside.
- [ ] Link · Reorder stay bottom-left snackbar flows; Move · Place under stay hierarchy menu; labels unchanged.
- [ ] Blank Ready slices: Link / Reorder / Move / ⋮ enabled (same as inked).

**Navigation**

- [ ] First open → last page (or empty + Create new page); return → prior scroll; links still jump.
- [ ] `k/n` / page list match the Ready ink-log projection.

**Pages / hierarchy**

- [ ] Reorder Confirm places before midline page in the **open** collection; Move appends via menu without requiring a dest visit.
- [ ] Cross-notebook move keeps page id; no silent drop mid-tear.
- [ ] Place under sets parent only; children’s pages stay on their own sheets.
- [ ] Hold-and-drag a notebook in the hierarchy menu: reorder / nest / un-nest; a drop on itself, its subtree, or outside the panel changes nothing; every notebook is still listed once.
- [ ] Delete notebook: children promote; deleted notebook’s pages (incl. blank) → Scratchpad.

**Sync / restore**

- [ ] Second Boox cannot push while another is live (`not_live_writer`).
- [ ] While live: remote must not replace longer/different local ink; shorter remote must not install.
- [ ] Hand off disabled until Prepare transfer (or lost-device) **and** backup ready.
- [ ] Prepare transfer does not open a browser; works after Google Sign-In on the live device.
- [ ] New empty device cannot clobber cloud with seed placeholders.

**Explicit non-goals**

- Multi-device co-edit of one notebook without Hand off.
- Editing from a browser that is not the live writer.
- Pen color menu / multi-color live ink (removed; black only).
- Edge-scroll while dragging a lasso selection; top tap-anywhere paste bar.
- Folding Link/Reorder/Move mode chrome into the top bar.
- Silent cloud “heal” that shortens or overwrites the live writer’s local ink.
