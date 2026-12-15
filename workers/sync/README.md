# zetteldraw-sync (Cloudflare Worker)

The sync Worker: Supabase Postgres (Hyperdrive) + R2 ink.

- Live: https://zetteldraw.com (the `zetteldraw` door Worker routes here), and at https://zetteldraw-sync.eltonlin1998.workers.dev
- Hand off UI: the web app's Hand off dialog
- Routes: `/healthz`, `/auth/google`, `/sync/*`, `/web/*` (session, backup-status, writer)
- Secrets: `SESSION_SECRET`, `GOOGLE_CLIENT_IDS`, `DEVICE_TOKENS`, and the optional `SMOKE_SESSION_SECRET` (see HANDOFF.md)
- Bindings: R2 `zetteldraw-ink`, Hyperdrive `zetteldraw-supabase`
