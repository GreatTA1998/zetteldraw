# Settings → Compact & back-up to cloud (v196)

One manual action. For every live notebook log it (1) rewrites the append-only `.zdl` as header + one `APPEND` per live stroke — no erased strokes, no `DELETE`/`TRANSLATE`/`TEAR` history — and (2) uploads that compacted copy straight to the private R2 backup bucket through a PUT-only drop box (no sync server in the path). Then it shows `49 MB → 18 MB (63% smaller) · 12 of 12 backed up`. No WorkManager, no server round trip, nothing automatic.

Code: `data/InkCompaction` (the pass), `InkSheetStore.snapshotLog` / `swapCompactedLog` (the only places that touch live state), `NotebookPaper.compactedBytes` (the same bytes Move/Reorder already write), `sync/CloudBackup` (HTTP) + `workers/backup-dropbox` (the Worker in front of R2), `CanvasActivity.startCompactBackup` (Settings). Tests: `InkCompactionTest`.

## The safety gate (why live ink cannot be corrupted)

The live `.zdl` and the Ready paper are untouched until the last step, and the last step is one `rename`.

| Step | What is proven | On failure |
| --- | --- | --- |
| 1. Snapshot | Open sheet: `paper.bytes()` + `generation` under the repository lock, refused while `holdFlush` (Move / delete in flight). Closed sheet: the disk file. The snapshot's identity is `LogId(length, sha256, generation, open)`. | notebook reported "busy", skipped |
| 2. Replay + re-encode | `NotebookPaper.replay(snapshot)` must consume every byte (`logIs(length, sha)`), else the log has a damaged tail and is skipped rather than "healed" silently. `compactedBytes()` is pure. | skipped with reason |
| 3. Fixed point | The compacted bytes are replayed again; they must re-encode to **themselves** with the same slice count, stroke count and last-inked slice. A log that is not its own fixed point is never installed. | exception → sidecar discarded |
| 4. Sidecar + upload | Bytes go to `<id>.compact.tmp` next to the live file (never the live name). Upload under `<deviceId>/<UTC time>/<sheetId>-<sha256>.zdl`; the server must answer 2xx **and** echo the exact key. The sidecar is re-hashed **after** the upload — the bytes about to go live are the bytes the cloud holds. | sidecar discarded, live log unchanged (a successful upload stays as a backup) |
| 5. Swap | On the ink-writer thread under the repository lock — the same thread that performs every other ink write, so no flush can interleave. Refused unless the live log is still exactly the snapshot (open: same `generation` + length + sha256 of `paper.log`; closed: still not open, file length + sha256). Then `rename(sidecar → live)`, `paper.adoptLog`, `flushed = compacted.length`, `generation++`, Room meta + outbox + Documents mirror through `ensureNotebookLogMetaLocked` — the spine `rewriteSheetOrFalse` already uses. | refused → "changed while compacting — backed up, not compacted"; nothing on disk or in memory changed |

Only a **shorter** log is swapped; a log that would not shrink is still backed up. Everything up to step 5 runs off the writer thread, so drawing (once Settings is closed) is never blocked; if the user draws into a notebook mid-run, step 5 simply refuses it.

Memory: a snapshot is at most one extra copy of one log at a time; `replay` aliases the caller's array when the whole log replays, and the snapshot/paper references are dropped before the fixed-point check.

## Cloud side (least privilege)

- Blobs live in Cloudflare **R2** (Elton 2026-11-04: R2 for ink / tip / backup blobs, Supabase Free for Postgres only). The backup bucket `zetteldraw-backup` is **private**; the app never talks to R2 directly but to the **backup drop box**, a ~60-line Cloudflare Worker in [`workers/backup-dropbox`](../workers/backup-dropbox/src/index.ts). **`CloudBackup.BASE` is currently `https://zetteldraw-backup.eltonlin1998.workers.dev`** (zone NS still on GoDaddy); intended production host after cutover is `https://backup.zetteldraw.com`.
- The APK carries **no secret**. At run time it fetches `GET /backup.json` → `{"uploadUrl": "…", "token": "…"}`; rotating the token (`wrangler secret put BACKUP_TOKEN`) needs no new APK. While the Worker is not deployed (404) the action says "Cloud backup is not set up for this app yet. Nothing was changed."
- The box is **PUT-only and create-only**: `PUT /<deviceId>/<yyyymmdd>T<hhmmss>Z/(<sheetId>-<sha256>.zdl|manifest.json)` with `Authorization: Bearer <token>` and `x-zd-sha256`. Any other method is 405, any other name 400, an existing key 409 (a backup can never be overwritten), and **R2 verifies the body against the sha256** and refuses a mismatch — so the `201 {key, sha256, size}` echo the app checks is proof the exact bytes landed. A leaked token can add files to the box; it cannot see or damage one.
- Each run is one folder `<deviceId>/<UTC time>/` with the logs (sha256 in the name) and a `manifest.json` (`sheetId → {label, bytes, sha256}`). Restore = download with the R2 account keys, verify the sha, drop the file in as the notebook's `.zdl`.
- Free-cap pressure: compacted logs are what the box receives (Scratchpad 49 → 18 MB), and the sync store shrinks the same way once compacted logs are pushed; keep the two latest backup runs (deleted with the account keys — the app cannot).

Known limits: the upload is verified by TLS + R2's server-side sha256 check + key/sha echo + sidecar re-hash, not by reading the object back (the token cannot read). The regular Render sync pushes the compacted log on its next run (outbox is queued by the swap); the server's disk guard refuses a *shorter* log from a non-live-writer device, which is the single-live-writer model working as intended.

## Tip (v196 on R2)

APK tip mirror is the public R2 tip Worker ([`workers/tip`](../workers/tip/src/index.ts)):

| | URL |
| --- | --- |
| Live (until NS cutover) | `https://zetteldraw-tip.eltonlin1998.workers.dev/{zetteldraw.apk,release.json}` |
| Intended | `https://tip.zetteldraw.com/…` |
| User link | `https://zetteldraw.com/apk` (web prefers the tip mirror; GitHub fallback) |

Publish: `TIP_TAG=v196 TIP_APK=… ./scripts/publish-tip-apk.sh` (needs store `internal/cloudflare-tip.env`). `release.json` shape unchanged: `{ tag, sha256, filename, size }`. The v195 tip APK was built before `CloudBackup.BASE` switched to workers.dev; v196 is the rebuild that ships that BASE.
