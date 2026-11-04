# Settings → Compact & back-up to cloud (v195)

One manual action. For every live notebook log it (1) rewrites the append-only `.zdl` as header + one `APPEND` per live stroke — no erased strokes, no `DELETE`/`TRANSLATE`/`TEAR` history — and (2) uploads that compacted copy straight to Supabase Storage. Then it shows `49 MB → 18 MB (63% smaller) · 12 of 12 backed up`. No WorkManager, no server round trip, nothing automatic.

Code: `data/InkCompaction` (the pass), `InkSheetStore.snapshotLog` / `swapCompactedLog` (the only places that touch live state), `NotebookPaper.compactedBytes` (the same bytes Move/Reorder already write), `sync/SupabaseBackup` (HTTP), `CanvasActivity.startCompactBackup` (Settings). Tests: `InkCompactionTest`.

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

- Project `hlpefowgmozkkiydkccw`, **private** bucket `backup` (separate from `zetteldraw-ink` and the public `tip` bucket).
- The APK carries **no key**. At run time it fetches `tip/backup.json` (`{"anonKey": "…", "bucket": "backup"}`) from the public tip bucket; rotating the key needs no new APK. If the file is missing the action says "Cloud backup is not set up for this app yet. Nothing was changed."
- The anon key is **INSERT-only** (RLS policy `backup_anon_insert` on `storage.objects`): it may create objects matching `^<uuid>/<yyyymmdd>T<hhmmss>Z/(<uuid>-<sha256>.zdl|manifest.json)$` in bucket `backup` and nothing else — no read, list, overwrite (`x-upsert: false`, and update is not granted) or delete. A leaked key can add files to a drop box; it cannot see or damage a backup.
- Each run is one folder `<deviceId>/<UTC time>/` with the logs (sha256 in the name) and a `manifest.json` (`sheetId → {label, bytes, sha256}`). Restore = download with the service keys, verify the sha, drop the file in as the notebook's `.zdl`.

Known limits: the upload is verified by TLS + 2xx + key echo + sidecar re-hash, not by reading the object back (the key cannot read). The regular Render sync pushes the compacted log on its next run (outbox is queued by the swap); the server's disk guard refuses a *shorter* log from a non-live-writer device, which is the single-live-writer model working as intended.
