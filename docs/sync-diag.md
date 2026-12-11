# Sync / crash diagnostics (`POST /sync/diag`)

Clients upload structured restore breadcrumbs, the Settings Launch log, and
crash/kill records so the coordinator can read them without photographing the
device. Tip bakes `https://zetteldraw-sync.eltonlin1998.workers.dev`.

## When the app uploads

- Signed in (Google access token) and **Send diagnostics** on (Settings; default on)
- Automatic: unmetered Wi‑Fi, after app start and after sync (success or failure)
- Settings → **Send now** forces an upload (ignores metered)
- Deduped by launch id; offline failures retry later
- Never includes ink bytes, tokens, or notebook titles (ids only)

## Payload (≤ 64 KiB JSON)

| Field | Meaning |
| --- | --- |
| `device_id` / `app_version` / `launch_id` | Device + build + launch |
| `phase` | `restore_*`, `restore_complete`, `sync_*`, `launch_log`, `crash`, … |
| `last_error` | Optional `{host,path,status,hash,message}` |
| `counts` | Ints incl. `mem_max` / `mem_total` / `mem_free` |
| `body` | Launch log or crash text (≤ 48 KiB), when phase is `launch_log` / `crash` |

Writes are best-effort: auth required, schema check skipped, always `{ok:true}`.
Postgres table `sync_diag` (account-migrations `0005` + `0006 body`).

## Crashes

`CrashArchive` + `UncaughtExceptionHandler` persist stack + launch-log tail to
`files/crash-pending.txt` (OOM uses a tiny pre-sized write). Next launch uploads
it. API 30+ also records `ApplicationExitInfo` for native/ANR/LMK kills.

## Query

```bash
SOURCE=/cursor/stores/self/internal/supabase.env ./scripts/query-sync-diag.sh
LIMIT=50 USER_ID=<google-sub> ./scripts/query-sync-diag.sh
```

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
