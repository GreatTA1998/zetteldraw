# Deploy runbook

How to deploy and roll back the two Workers. The current state is not written here: read it from Cloudflare.

```
npx wrangler deployments status --name zetteldraw        # web + door, take the (100%) id
npx wrangler deployments status --name zetteldraw-sync   # sync
```

Set `CLOUDFLARE_API_TOKEN` and, for wrangler, `CLOUDFLARE_ACCOUNT_ID=abd177cb8ee1f48845eb1df2cc244060`.

## Workers

| Worker | Role |
|---|---|
| `zetteldraw` | web app + door. Owns `zetteldraw.com` and `www`, serves `/apk` and `/aab` from R2 `zetteldraw-tip`, and sends `/healthz`, `/auth/*`, `/sync/*`, `/web/*` to the sync Worker |
| `zetteldraw-sync` | sync: Postgres through Hyperdrive, ink in R2 `zetteldraw-ink` |
| `zetteldraw-tip` | still the endpoint `scripts/publish-tip-apk.sh` PUTs the tip APK to (`TIP_BASE`); the door's own tip PUT stays off until `TIP_TOKEN` is set on it. Do not delete |
| `zetteldraw-web`, `zetteldraw-door-preview` | retired, still deployed. Do not deploy to them |

`/apk` and `/aab` must never go down. The `deploy-sync-worker.yml` workflow only triggers on a `tip` branch that no longer exists, so every deploy is manual.

## How to deploy

Deploy from a checkout where `web/node_modules` is a real directory. A symlink makes the web build panic; if that happens, roll both Workers back.

1. Sync: `cd workers/sync && npx wrangler versions upload`, then `npx wrangler versions deploy <sync-id>@100% --yes`.
2. Web and door: `bash scripts/deploy-web.sh` from the repo root. It builds the web app, deploys the door Worker (`zetteldraw`), then rolls the web Worker back by itself when `/apk`, `/aab` or `/api/session` fail. When you use `wrangler versions deploy` for the web Worker, pass `--name zetteldraw`.
3. Read the new ids with the `deployments status` commands above.

Roll back to the ids that were at 100% when the deploy started:

```
npx wrangler rollback <web-id> --name zetteldraw --yes -m "check failed"
npx wrangler rollback <sync-id> --name zetteldraw-sync --yes -m "check failed"
```

Serialize deploys. Never two at once.

## Soak, in order; stop and roll back on failure

- `/apk` and `/aab` sha256 before, during and after the deploy stay the same unless this deploy is a new tip.
- Zone routes unchanged: `zetteldraw.com` and `www` still on `zetteldraw`.
- `GET /`, `/healthz` and `/engine/engine.wasm` return 200.
- `node scripts/smoke/web.mjs` and `node scripts/smoke/lease.mjs`.
- No `GetObject` on `zetteldraw-ink` from an idle browser tab. An account GetObject can be Elton and is reported, not by itself a reason to roll back.

## Secrets, by name only; never print values

- `CLOUDFLARE_API_TOKEN` for wrangler. The box keeps a deploy token at `/workspace/secrets/cloudflare-deploy-token` (Workers Scripts Write, R2 Read, Tail Read).
- `SESSION_SECRET` and `DATABASE_URL_POOLER` are Worker secrets that the box does not hold, and nobody needs to know them. Do not rotate `SESSION_SECRET`: that would sign everyone out.
- Smoke runs sign with the Worker secret `SMOKE_SESSION_SECRET`. Its raw key is `/workspace/secrets/smoke-session-secret`. `resolveBearer` in `workers/sync/src/auth.ts` accepts it only for the throwaway user `staging-throwaway-gate0-20261213`. Usage: `SESSION_SECRET=$(cat /workspace/secrets/smoke-session-secret) node scripts/smoke/web.mjs`. Never mint a session for Elton.
- Lease reads and ageing for the throwaway user go through the Supabase connector's SQL tool on project `hlpefowgmozkkiydkccw` when `DATABASE_URL_POOLER` is missing. Do not write Elton's lease row.
- To turn the smoke key off: `wrangler versions secret delete SMOKE_SESSION_SECRET --name zetteldraw` and `--name zetteldraw-sync`, then deploy.

## Rules

- Never delete the R2 bucket `zetteldraw-ink`.
- Never print secrets.
- A failed check rolls back to the versions that were live when that deploy started.
- Production net LOC versus the PR base above +5 needs a commit trailer `LOC-OK:` with a reason (`scripts/pre-pr-loc.sh`). Prefer net-negative production LOC.
