# Settings → Compact & back-up

One manual action, Settings → **Compact & back-up**. For every live notebook log it rewrites the append-only `.zdl` as header + one `APPEND` per live stroke, swaps the live file only when that rewrite is shorter and still the same ink, then calls the same push-and-confirm step Prepare transfer uses. It shows `49 MB → 18 MB (63% smaller) · confirmed`, or `pending` with what is still unconfirmed. That step does not seal, release the lease, or change the writer. No WorkManager, nothing automatic.

Code: `data/InkCompaction` (the pass), `InkSheetStore.stageCompacted` / `swapCompactedLog` (the only places that touch live state), `NotebookPaper.writeCompacted` (one encode path; Move/Reorder rewrite via `rewriteLogCompacted`), `CanvasActivity.startCompact` (Settings). Tests: `InkCompactionTest`.

The cloud backup upload is deprecated. Bucket `zetteldraw-backup` is unchanged. Hand-off “backup ready” is `backupStatus` on the sync ink store (`zetteldraw-ink`), not this Compact action.

## The safety gate (why live ink cannot be corrupted)

The live `.zdl` and the Ready paper are untouched until the last step, and the last step is one `rename`.

| Step | What is proven | On failure |
| --- | --- | --- |
| 1. Stage | Open sheet: in-place `logLength`/`logSha256` + structural `snapshotForCompact` under the lock (refused while `holdFlush`); stream `writeCompacted` to `<id>.compact.tmp` outside the lock. Closed sheet: one disk replay, stream, `releaseHistory`. Identity is `LogId(length, sha256, generation, open)`. | notebook reported "busy", skipped |
| 2. Fixed point | Sidecar is replayed; digest-re-encode must match sha with the same slice/stroke/last-inked counts. | exception → sidecar discarded |
| 3. Sidecar bytes | Re-hash the sidecar. It must still be the sha that passed the fixed point. | sidecar discarded, live log unchanged |
| 4. Swap | On the ink-writer thread under the repository lock. Refused unless the result is shorter **and** the live log is still exactly the snapshot (open: same `generation` + length + sha256 of `paper.log`; closed: still not open, file length + sha256). Then `rename(sidecar → live)`, drop fat log ref, read compacted once, `paper.adoptLog`, `flushed = compacted.length`, `generation++`, Room meta + outbox + Documents mirror. | refused → "changed while compacting — not compacted"; nothing on disk or in memory changed |

Previously the swap also required a 2xx upload that echoed the sha-named key, and the sidecar re-hash happened after that upload. That upload is no longer a precondition. The swap still happens only when the compacted file is a fixed point, the sidecar still hashes to that proof, the result is shorter, and the live log still matches the snapshot. A stroke drawn after the snapshot changes generation, length, or sha, so the swap returns false and the new stroke stays. A failed proof never renames. A log that would not shrink is left as it is.

Only a **shorter** log is swapped. Everything up to the swap runs off the writer thread.

## Tip

This change does not publish a tip and does not touch `https://zetteldraw.com/apk`.
