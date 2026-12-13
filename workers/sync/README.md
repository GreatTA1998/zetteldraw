# zetteldraw-sync (Cloudflare Worker)

Shape A sync door: Supabase Postgres (Hyperdrive) + R2 ink + Hand off HTML.

- Live: https://zetteldraw-sync.eltonlin1998.workers.dev
- Hand off UI: `/` or `/handoff`
- Routes: `/auth/google`, `/sync/*`, `/web/writer*`, `/web/backup-status`
- Secrets: `SESSION_SECRET`, `GOOGLE_CLIENT_IDS`, `DEVICE_TOKENS`
- Bindings: R2 `zetteldraw-ink`, Hyperdrive `zetteldraw-supabase`
