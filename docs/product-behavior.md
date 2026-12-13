# Product behavior (canonical)

What Zetteldraw does and how the Boox UI works. Prevent regressions. Do not invent features beyond this doc.

Proofs: [CORRECTNESS.md](./CORRECTNESS.md). Web ink: [web-ready-stroke-preview.md](./web-ready-stroke-preview.md). Tip: [https://zetteldraw.com/apk](https://zetteldraw.com/apk). Device: **Boox Go 7 Color II**.

Zetteldraw is a handwriting-first Boox notebook. Live ink uses Onyx `TouchHelper`. Local-first: notebooks and pages show with ink at launch; pen works offline; sync never gates the screen. A notebook is one continuous sheet; a page is a slice; a stroke has an id and no page. One append-only ink log per notebook. Only one live-writer Boox may edit. Web is read-only except the Hand off ceremony.

Seeds on brand-new installs only: Notebook 1, Notebook 2, Notebook 3. Upgrades and restore pulls never rename or re-seed. Scratchpad is the pinned sheet outside the tree. No built-in Trash; optional recycling is a normal notebook.

## Chrome

Top bar: Scratchpad | active-notebook chip | **+** | Undo · Redo | Pen · Eraser · Lasso | Settings. No persistent notebook strip, no child bars. On Scratchpad the chip shows the most recent notebook; one tap selects it; a second tap opens the shared hierarchy menu (Move / Place under) including **+ New notebook**. Long-press chip: rename, Place under…, make top-level, delete (children promote; pages → Scratchpad).

Active tool: 2 dp underline. Undo/Redo fade when empty. Pen black only, fountain 0.50 mm. Eraser deletes whole strokes. Wipe via **⋮**. One `ToolController.setTool` path. Overlays must not cover the top bar.

Drawing area: vertical pages split by a dashed line. Finger scrolls; stylus draws. Ready slices only. Append via **Create new page**, not a trailing blank. Page chrome: top-left **k/n**; bottom-left link refs then **Link · Reorder**; bottom-right **Move · ⋮**. Every Ready slice (blank or inked) keeps Link / Reorder / Move / ⋮.

Link and Reorder: bottom snackbar, Confirm/Cancel, normal nav. Do not fold mode chrome into the top bar or rename Link / Move / Reorder. Move and Place under: shared wide hierarchy menu.

Tap sounds on UI `ACTION_DOWN` (leaf → water → wood → fabric → pebble). Ink stays silent.

## Navigation

First open → last page (or empty + Create new page). Return → prior scroll (session + SharedPreferences). Links still jump. Paint only when the ink-log sheet is Ready. `k/n` comes from the Ready paper projection. Switching collections clears prior ink if the target is not Ready.

## Link, Reorder, Move, Place under

- **Link:** snackbar; Confirm stores two page ids. Copy: *Linking A to B*.
- **Reorder:** snackbar; target = page under viewport midline; Confirm places source **before** target (cross-notebook allowed). Past last page → append. Dest = open collection.
- **Move:** hierarchy menu; page appends as newest.
- **Place under…:** same menu; self/descendants omitted; sets `parent_id` only.
- **Hold a notebook row:** upper half = before; lower half = last child; empty panel = top-level last. Subtree never a target. One `placeNotebook` on release. Menu reopens once.
- **⋮:** Wipe and Delete page, no confirm. One ~5s Undo snackbar; sync waits until commit.

Move/reorder resolve by page id. Cross-notebook dest rewrite before source tear. Confirm disabled while lists load.

## Lasso

Circle ink → majority-in-outline in paper coordinates (a stroke if at least half its points are inside). Firmware draws the outline. Hit-test thins the outline; only on-screen slices rebuild. Pill: Cut · Copy · Delete (Paste if clipboard full). Drag repaints a moved bitmap; release moves strokes then one refresh. After drag commit, selection stays until tap-outside / Cut / Delete / tool change. Tool stays Lasso. Raw drawing resumes after 500 ms. Cross-page: Copy/Cut → scroll → long-press Paste. No edge-scroll during drag; no tap-anywhere paste bar. No lasso status/helper text.

## Sync (locked)

One live SoT Boox per Google account. Cloud is backup while leased. Live writer is **push-only** — never adopt remote over local except idempotent; never short-overwrite longer local disk. Non-writer / first restore / Hand off claim may adopt longer remote.

Ceremony: live Boox **Prepare transfer** (on device) → web **Hand off** → new device claims. Hand off disabled until Prepare or lost-device confirm, and backup ready. Cancel restores the previous writer. Never-synced: pull before push; seeds must not clobber cloud. A second device must not restore/pull while another holds the writer lease unless Prepare or lost-device ran. Enforce server-side.

Web titles are not restore-safe proof. No multi-device co-edit.

Compact & back-up: manual Settings; sidecar + R2 drop box; swap only when replay matches and upload echoed sha. [compact-backup.md](./compact-backup.md).

## Web

https://zetteldraw.com — sidebar, text page list, Ready `.zdl` canvas replay. No thumbnails, drawing, or library edits. Writes: Hand off / Cancel / lost-device only.

## Must not regress

Fail closed. No heal that shortens or clobbers ink.

- [ ] Cold launch offline: ink visible; pen works before sync.
- [ ] Sync never blanks or blocks drawing for network.
- [ ] Chip: open notebook underlined, or MRU on Scratchpad not underlined; no child bars.
- [ ] Parent ↔ child switch does not leave the other sheet painted while not Ready.
- [ ] Tool underline matches the stylus; pen never draws a lasso dash; no added pen lag.
- [ ] After lasso drag, tool stays Lasso; selection remains until tap-outside.
- [ ] Link · Reorder snackbar; Move · Place under hierarchy menu; labels unchanged.
- [ ] Blank Ready slices keep Link / Reorder / Move / ⋮.
- [ ] First open → last page; return → prior scroll; links jump.
- [ ] `k/n` matches Ready ink-log projection.
- [ ] Reorder places before midline in the open collection; Move appends without visiting dest.
- [ ] Cross-notebook move keeps page id; no silent drop mid-tear.
- [ ] Place under sets parent only.
- [ ] Notebook drag: drop on self/subtree/outside changes nothing; every notebook listed once.
- [ ] Delete notebook: children promote; pages → Scratchpad.
- [ ] Second Boox cannot push while another is live.
- [ ] Live writer: remote must not replace longer/different local ink.
- [ ] Hand off disabled until Prepare (or lost-device) and backup ready.
- [ ] Prepare transfer stays on device after Sign-In.
- [ ] Empty device cannot clobber cloud with seeds.

Non-goals: multi-device co-edit without Hand off; web editing/drawing; pen color menu; edge-scroll during lasso drag; mode chrome in the top bar; silent cloud heal that shortens live ink.
