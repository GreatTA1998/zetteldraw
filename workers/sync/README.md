# zetteldraw-sync (Cloudflare Worker)

Shape A sync door: Supabase Postgres (Hyperdrive) + R2 ink + Hand off HTML.

- Live: https://zetteldraw-sync.eltonlin1998.workers.dev
- Hand off UI: `/` or `/handoff` (computer; no Render)
- Same routes as the Render Fastify server (`/auth/google`, `/sync/*`, `/web/writer*`, `/web/backup-status`)
- Secrets: `SESSION_SECRET`, `GOOGLE_CLIENT_IDS`, `DEVICE_TOKENS` (match Render during dual-run so `zd1` tokens work)
- Bindings: R2 `zetteldraw-ink`, Hyperdrive `zetteldraw-supabase`

Render web and sync may be suspended after the Cloudflare site, sync Worker, and `/apk` checks pass. Do not delete those services until a later restore check says deletion is safe.
