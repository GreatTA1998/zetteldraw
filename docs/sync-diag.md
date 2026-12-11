# Sync restore diagnostics (`POST /sync/diag`)

Tip/Play clients POST small structured breadcrumbs during restore/sync so the
coordinator can read them server-side without photographing Launch log.

## Payload (bounded ≤ 8 KiB)

| Field | Meaning |
| --- | --- |
| `device_id` | Local device id |
| `app_version` | `versionCode` |
| `launch_id` | On-device launch number |
| `phase` | e.g. `restore_start`, `restore_pull`, `push`, `length_sync`, `restore_done`, `sync_failed` |
| `last_error` | Optional `{host,path,status,hash,message}` — no ink, no tokens |
| `counts` | Optional ints (`logs_done`, `logs_total`, `notebooks`, `pushed`) |
| `bytes` / `elapsed_ms` | Optional size / age of this sync pass |

Writes are **best-effort**: auth required, schema check skipped, always `{ok:true}`,
never fails or blocks sync. Stored in Postgres `sync_diag` (Render account-migration
`0005_sync_diag.sql`; Worker also `CREATE TABLE IF NOT EXISTS`).

## Query recent rows

```bash
SOURCE=/path/to/internal/supabase.env ./scripts/query-sync-diag.sh
LIMIT=50 USER_ID=<google-sub> ./scripts/query-sync-diag.sh
```

## Tip default sync door

Debug tip bakes `https://zetteldraw-sync.eltonlin1998.workers.dev` (see
`app/build.gradle.kts`). Settings → Launch log is unchanged.
