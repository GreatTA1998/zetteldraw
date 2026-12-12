# Sync / crash diagnostics (`POST /sync/diag`)

Clients stream the Settings Launch log, crash/ANR records, and restore/sync
phase rows so the coordinator can read them without photographing the device.
Tip bakes `https://zetteldraw-sync.eltonlin1998.workers.dev`.

## When the app uploads

- Signed in (Google access token)
- Settings → **Stream diagnostics automatically (Wi-Fi only)** checkbox (default **off**, remembered). The line under it reads Off, Not signed in, Waiting for Wi-Fi, or Streaming - last sent HH:MM.
- Unmetered network (Wi‑Fi / not metered)
- Continuous while the checkbox is on: new launch-log lines after the stored
  cursor, crash/ANR pending file, and `SyncDiag` phase rows
- Failures back off (15 s … 5 min); success idles 15 s
- Never includes ink bytes, tokens, or notebook titles (ids only)

Unticking the checkbox stops uploads immediately. The loop never runs on the
UI thread and does not block Prepare or WorkManager sync.

## Payload (≤ 64 KiB JSON)

| Field | Meaning |
| --- | --- |
| `device_id` / `app_version` / `launch_id` | Device + build + launch |
| `phase` | `restore_*`, `restore_complete`, `sync_*`, `launch_log`, `crash`, … |
| `last_error` | Optional `{host,path,status,hash,message}` |
| `counts` | Ints on phase rows (restore/sync). Launch-log and crash posts carry `body` only. |
| `body` | Launch log slice or crash text (≤ 48 KiB) |
| `at` (client) | ISO timestamp; Postgres `created_at` is the server stamp |

Writes are best-effort: auth required, schema check skipped, always `{ok:true}`.
Postgres table `sync_diag` (account-migrations `0005` + `0006 body`).

**Retention (Worker, not live until deploy):** after each insert, rows older
than 14 days are deleted, and each `device_id` keeps its newest 400 rows.

## Crashes

`CrashArchive` + `UncaughtExceptionHandler` persist stack + launch-log tail to
`files/crash-pending.txt`. Next ticks upload it when the checkbox is on.
API 30+ also records `ApplicationExitInfo` for native/ANR/LMK kills.

## Query (agents)

Read-only Postgres via `internal/supabase.env` (`DATABASE_URL_POOLER`):

```bash
SOURCE=/cursor/stores/self/internal/supabase.env ./scripts/read-device-logs.sh
DEVICE_ID=<id> LIMIT=50 ./scripts/read-device-logs.sh
FOLLOW=1 DEVICE_ID=<id> ./scripts/read-device-logs.sh
```

`scripts/query-sync-diag.sh` is the same query (kept for old notes).

## Launch log viewer

Settings → Launch log tails `LaunchLog` in-process. New lines appear without
quitting the app.

## Restore freeze + completion

One DB flag (`sync_state.restoring`): from Google sign-in until the first full
cloud seed finishes, the app shows a loading shell (pen off, no Create / Move /
Reorder / Link / Prepare / push). Crash mid-restore resumes frozen. Writer claim
and local push only after the flag clears.

Same bottom chip: **Restoring X of Y** → red fail + Retry → persistent
**Restore complete: N notebooks, M pages…** (Dismiss). Settings shows
**Last restore: complete at …**. Diag phase `restore_complete` carries
`notebooks` / `pages` / `completed_at`.

## Restore heap harness

```bash
ZD_TEST_HEAP=256m ./gradlew :app:testDebugUnitTest --tests com.zetteldraw.penpoc.sync.RestorePullHeapTest
```
