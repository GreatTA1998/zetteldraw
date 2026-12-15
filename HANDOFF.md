# Handoff

Written 2026-12-15 01:45 Asia/Taipei for the next session, which works from GitHub. Elton merges. This file does not change the app.

## What is live

zetteldraw.com is the #166 speedup on top of the diagnostics fold (#160) and the schema shim (#162). #163, #164, #165, and the single-hash follow-up are not deployed.

| Worker | Role | Version at 100% | Previous, for rollback |
|---|---|---|---|
| zetteldraw | web + door | `d34494f1-ee75-40c4-af0e-38fd08545b43` | `c1af8e5f-4af9-4b66-9f96-a7d6ad2ca9b4` |
| zetteldraw-sync | sync | `b3d00e9b-37b3-4f6c-a895-fd33fbe2db0b` | `bcbab0df-987f-4dd3-b2cc-0f026b471347` |
| zetteldraw-web | old web Worker, still present | `b3003634-b3ec-42ca-b3a6-9492f43e1270` | not recorded this session |
| zetteldraw-tip | tip publish | `c0b29069-ddb2-43e3-8fa8-2d885d55acd3` | not recorded this session |
| door-preview | none | This Worker does not exist on the account. | |

The #162 deploy, still inside the current tree, replaced sync `9bb73d95-fab8-4f92-9110-450b7544b68a` and web `086e3bed-fc5b-43bb-84ee-57e6026bf67e`. An earlier rollback target, from before the cancelled deletion attempt, is sync `814bd001-ebb5-40ed-acc4-076e458ca3d0` and web `d5222f55-5092-4944-be36-d87c4fef4e2c`.

`/apk` and `/aab` did not change. apk sha256 `7ac943de057d0b0614df008bc347e068ccbbc53569fbb559c337dae3d43678bb` (15,353,315 bytes, prefix `7ac943de057d0b06`). aab sha256 `77c2110e4146f6a325f59e5818fc6b75d87320379976edacaa04671ce67fe2dd` (8,933,812 bytes, prefix `77c2110e4146f6a3`).

Live engine.wasm is 715,579 bytes, sha256 prefix `bdc37c4467f755e8`, and contains the JsBytes splat `Uint8Array(zdmem`.

Deploy tree: `cursor/byte-copy-deploy-6d4b` at `57a7498` (parent `750f160`, cherry-pick of #166 `41bed744`). Deploying the bare #166 branch, or #163–#165 as they are stacked today, drops that commit and reverts the speedup. Rebase those branches onto `57a7498` before any deploy.

## Open time

Click the notebook until the dialog is gone and `[aria-busy=true]` is detached. Ready label: `Open page 1 of 72`.

The measured notebook is the throwaway `open-bench 32mb`, 32,413,027 bytes, 72 pages, the same log size as Elton's `stress 32mb`. His notebook and lease were not opened or changed. Do not sign in as Elton. Do not press Hand off on the timing profile: that calls `boot(true)` and wipes OPFS.

| | Before #166 | After #166 |
|---|---|---|
| First open | 1052 ms | 1038 ms |
| Reopen after leaving | 3088 ms | 385 ms |

#166's own bench, a 26,818,566-byte synthetic log (sha256 `6b84d7a6d1bb4a582754202a9e77302f3ef15ffd6433bc7040b613b77db024db`): `copyToJavaArray` 2.3 s versus JsBytes 38 ms, OPFS read 2.48 s versus 0.27 s. That bench was the PR measurement, not re-run tonight.

## #166 status

Live and verified. Smoke, lease, and the idle tab passed. Idle ink downloads were 0. Cloudflare window 2026-12-14T17:22:07Z–17:32:07Z (01:22–01:32 Taipei): workers ok, no `zetteldraw-ink` GetObject. One HeadObject series and one 63-byte PutObject, which are not the idle gate.

No further deploy from this handoff. #163 was not started on production. A local cherry-pick of #163 exists only on the machine that wrote this file and was not pushed.

## How to deploy

Deploy from the checkout where `web/node_modules` is a real directory. A symlink makes the web build panic; if that happens, roll both Workers back.

1. Upload sync: `cd workers/sync && npx wrangler versions upload`
2. `npx wrangler versions deploy <sync-id>@100% --yes --name zetteldraw-sync` is not required as a flag when run inside that directory. The command used is `npx wrangler versions deploy <sync-id>@100% --yes`.
3. Web and door: `bash scripts/deploy-web.sh` from the repo root. It builds the door and the web Worker.
4. Read the new web id: `npx wrangler deployments status --name zetteldraw` and take the `(100%)` id.

On any failed check, roll both back to the ids that were at 100% when that deploy started:

```
npx wrangler rollback <web-id> --name zetteldraw --yes -m "check failed"
npx wrangler rollback <sync-id> --name zetteldraw-sync --yes -m "check failed"
```

There is no migration step in the #166 deploy. Schema is already 5 on both sides.

Secrets and env, by name only. Never print the values.

- `CLOUDFLARE_API_TOKEN` for wrangler. Account id `abd177cb8ee1f48845eb1df2cc244060` is in wrangler.toml.
- `SESSION_SECRET` via `ZD_SESSION_SECRET_FILE` for the smoke cookie. Smoke owner is `staging-throwaway-gate0-20261213`. Never mint a session for Elton.
- `DATABASE_URL_POOLER` via `ZD_DATABASE_URL_FILE` for lease reads. The direct `DATABASE_URL` is IPv6 and fails with ENETUNREACH. Do not write Elton's lease row.
- `TIP_TOKEN` is not bound. Leave `TIP_BASE` unchanged until #165 is green.

Soak, in order, and stop the deploy on failure:

- apk and aab sha256 before, during, and after. Both must stay the hashes above.
- Zone routes unchanged (`zetteldraw.com` and `www` for `/apk`, `/aab`, `/auth`, `/healthz`, `/sync`, `/web`, and the apex still script `zetteldraw`).
- `GET /`, `/healthz`, and `/engine/engine.wasm` return 200.
- `node scripts/smoke/web.mjs` and `node scripts/smoke/lease.mjs`.
- Idle tab: `IDLE_MS=360000 OPEN=smoke-web`. The gate is that browser's own `/sync/blob` count, and the log line must be `ink downloads while idle: 0`.
- Cloudflare account window: 600 seconds from when the idle tab settled. Inspect `zetteldraw-ink` GetObject. The idle-browser count is the rollback gate. An account GetObject during the window can be Elton and is reported, not by itself a rollback.

The loc hook is `scripts/pre-pr-loc.sh`. Production net versus the PR base above +5 needs a commit trailer `LOC-OK:` with a reason. Prefer net-negative production LOC. Count owned feature code only.

Serialize deploys. Never two at once.

## Single-hash follow-up

Opening a log SHA-256s it twice, in `SyncClient.getBlobOnce` and again in `releaseLog`, about 230 ms each in TeaVM. One hash should own the log identity, computed once and reused.

Correctness: `getBlobOnce` returns the bytes without hashing. After `NotebookPaper.replay`, `paper.acceptsHash(bytes, remote.inkHash)` is the check before `writeLog`. When replay kept the same array (`paper.log == bytes`, which is the whole log), `logSha256()` is the running digest and `releaseLog` does not hash again. A torn tail is a shorter copy, so that path still hashes the bytes that will be written. The content address of the file cannot drift from a healed prefix. `setLog` and `adoptLog` clear the digest. An append updates the digest with only the new record. Keep the exception text `blob hash mismatch for ` so the user-copy path still matches `blob hash mismatch`.

Tests that already passed on the local commit: `NotebookPaperTest.paperDigestIsTheLogIdentity` and `ConflictTest.pullRejectsALogWhoseHashIsNotTheBytes`. Full Boox unit suite was green. Production net versus the #166 parent was −1.

The commit is local only (`3d01ab0`, parent `41bed744`). It was not pushed, because that branch tracks #166 and a push would move someone else's branch. Open it as its own PR onto the live tree (`cursor/byte-copy-deploy-6d4b` or its successor), deploy with the same soak, and measure the 32.4 MB open again. Do not merge.

## Remaining cleanup

Do these only after reading this file. Elton clicks every merge. Separate PRs, net-negative, a correctness argument, and the soak above.

1. Rebase #163, #164, and #165 onto the live tree so JsBytes stays, then deploy in that order. #163 is native controls (−55). #164 folds `/api/session` onto one handler and keeps `ZD_SERVER_URL` (−20). #165 moves tip PUT onto the door (−63). `GET /apk` and `GET /aab` stay. Do not wrangler-delete `zetteldraw-tip`, and do not set `TIP_TOKEN` or change `TIP_BASE`, until #165 is green.
2. The single-hash PR above, then one more open-time measurement.
3. Dec 21 and later: Elton deletes the old Workers himself. The 24-hour deletion timer is cancelled. `door-preview` is already gone. `zetteldraw-web` is still deployed. Do not delete it from this handoff.
4. Skipped on purpose, do not reopen unless Elton asks: lease, single-writer, and restore gates; hiddenapibypass; native pen; debug keystore; Compact & back-up; the `/apk` and `/aab` routes; folding `BoardRepository` into `SyncStore`; dropping `ZD_SERVER_URL`.

## Rules

- Never delete the R2 bucket `zetteldraw-ink`.
- Never print secrets.
- Elton merges. Do not merge from the agent.
- A failed check rolls back to the versions that were live when that deploy started.
- apk and aab bytes stay identical. Do not rebuild or republish them.
- No self-scheduled runs and no timers.

## GitHub mirror

Origin `main` is `1f2f337de6caa0bb3cc72d9c72de193fc52b5585` (`Fence a silent cloud writer after three minutes (#161)`). GitHub `main` was `e08df4c115b125cc91dba38875fd9bb5628584e9` (`web: stop truncating decoded proxy bodies and end infinite skeletons`). Neither is an ancestor of the other, so GitHub `main` was not force-updated. This file is an extra commit on each main.

`cursor/ink-r2-cutover-34bc` also differs (GitHub `556d110e5ef8`, Origin `2c4376f4044b`) and was left as GitHub had it. Every other open PR head was pushed under the same name. `cursor/byte-copy-deploy-6d4b` is on GitHub at `57a7498` and is not an Origin pull request. `cursor/always-on-sync-server-ab52` fast-forwarded `f83db59` to `00244ec`.

## Open pull requests

Branch, base, and purpose are the Origin pull request. LOC is the production net when this session measured it, otherwise a figure already in the title, otherwise not recomputed.

| PR | Head | Base | Purpose | LOC | Deploy |
|---|---|---|---|---|---|
| 1 | `cursor/nicer-strokes-eraser-wipe-71af` | `main` | Nicer strokes, eraser, and wipe | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 2 | `cursor/google-account-sync-ce54` | `main` | Google account sync + one-shot claim (v32) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 3 | `cursor/scratchpad-zdl-compaction-measure-ddd4` | `main` | Offline .zdl compaction measurer (Scratchpad cold-open) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 4 | `cursor/minimal-settings-1ed1` | `main` | Minimal Android Settings dialog (v169) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 5 | `cursor/settings-launch-log-dd13` | `main` | v170: Launch log from Settings (not Scratchpad hold) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 6 | `cursor/trash-page-delete-c6e7` | `main` | v171: Delete page → Trash notebook + undo snackbar | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 7 | `cursor/compact-nav-bar-8968` | `main` | v172: compact Scratchpad + active-notebook nav bar | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 8 | `cursor/zero-page-chrome-padding-fb19` | `main` | v173: zero page chrome Link/Reorder/Move/⋮ padding | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 9 | `cursor/chrome-margin-menu-toggle-df97` | `main` | v174: chrome margins, Trash icon, menu toggle, no lasso hint | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 10 | `cursor/delete-undo-drop-trash-b2c0` | `main` | v175: real page delete + Undo; drop special Trash; chip name ▾ | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 11 | `cursor/nav-underline-chrome-spacing-d296` | `main` | v176: nav underline xor, no chip ▾, page chrome insets, settings gear toggle | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 12 | `cursor/chip-select-then-menu-d296` | `main` | v177: chip select-then-menu; slightly larger ⋮ | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 13 | `cursor/page-more-finger-tap-d296` | `main` | v178: page ⋮ 20sp + finger-sized hit box | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 14 | `cursor/move-ellipsis-align-d296` | `main` | v179: Move text-aligned with Link/Reorder; ⋮ finger host | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 15 | `cursor/pen-lasso-tool-switch-4694` | `main` | v183: rollback tool-apply to v179 (undo v180–v182) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 16 | `cursor/chrome-align-tools-divider-4694` | `cursor/pen-lasso-tool-switch-4694` | v184: align page ⋮ with Link/Reorder/Move; drop undo↔pen rule | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 17 | `cursor/pen-lasso-underline-4b87` | `cursor/chrome-align-tools-divider-4694` | v186 (4.65): Pen↔Lasso takes the Eraser's path; roll back v185 scribble leave | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 18 | `cursor/cut-legacy-tests-prompts-b30e` | `cursor/pen-lasso-underline-4b87` | v187 (4.66): cut legacy tests and stale prompt docs — −1 389 test LOC, prod behavior unchanged | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 19 | `cursor/scratchpad-delete-hang-228e` | `cursor/page-chrome-optical-align-feed` | v190 (4.69): Scratchpad page delete — no main-thread library replay, snapshot Undo, left-pill chip (prod −16) | -16 | Open. Not the current production Worker. |
| 20 | `cursor/page-chrome-optical-align-feed` | `cursor/cut-legacy-tests-prompts-b30e` | v188 (4.67): lift Link/Reorder/Move to the ⋮ ink midline; ⋮ ink 22dp from rim | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 21 | `cursor/cut-stale-markdown-4547` | `cursor/scratchpad-delete-hang-228e` | docs: cut stale markdown — thumbnail / bar-+ / Play residue, delete play-store + web-preview docs (markdown only, prod LOC 0) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 22 | `cursor/notebook-menu-drag-reorder-ac6a` | `cursor/pen-lasso-strokes-vanish-8c08` | v194 (4.73): hold-and-drag a notebook in the hierarchy menu; one tree rule shared by menu and placeNotebook (prod +43 / 0 / +7) | +43 | Open. Not the current production Worker. |
| 23 | `cursor/pen-lasso-strokes-vanish-8c08` | `cursor/scratchpad-delete-hang-228e` | v191 (4.70): Pen→Lasso keeps strokes (live ink waits for the repaint); no lasso status text; undo/pen rule back (prod −48) | -48 | Open. Not the current production Worker. |
| 24 | `cursor/compact-backup-supabase-a2ba` | `cursor/notebook-menu-drag-reorder-ac6a` | v195 (4.74): Settings → Compact & back-up to cloud — sidecar compaction, proven-equal swap, PUT-only R2 drop box (prod +337) | +337 | Open. Not the current production Worker. |
| 25 | `cursor/tip-publish-v195-r2-cdbc` | `cursor/compact-backup-supabase-a2ba` | Tip-publish v195 on R2 tip Worker; CloudBackup.BASE → workers.dev | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 26 | `cursor/tip-v196-backup-base-c88c` | `cursor/tip-publish-v195-r2-cdbc` | v196 (4.75): tip rebuild so CloudBackup.BASE workers.dev ships | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 27 | `cursor/remove-sync-now-d3e3` | `cursor/tip-v196-backup-base-c88c` | Settings: drop Sync now — Compact & back-up is the cloud action | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 28 | `cursor/lasso-menu-settle-2a5f` | `cursor/remove-sync-now-d3e3` | v197 (4.76): lasso menu anchors once — no jump while circle settles (prod −11) | -11 | Open. Not the current production Worker. |
| 29 | `cursor/chip-menu-gap-eb99` | `cursor/lasso-menu-settle-2a5f` | v198 (4.77): flush hierarchy menu under nav chip (prod −1) | -1 | Open. Not the current production Worker. |
| 30 | `cursor/notebook-archive-e93d` | `cursor/chip-menu-gap-eb99` | v199: notebook Archive as view/filter flag | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 31 | `cursor/archive-loc-cut-e93d` | `cursor/notebook-archive-e93d` | v200: Archive LOC cut + dead prod deletes | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 32 | `cursor/page-space-viewport-6ff3` | `cursor/archive-loc-cut-e93d` | v203: fixed page space, centered on wider screens, shrunk to fit on narrower | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 33 | `cursor/page-space-device-native-def3` | `cursor/page-space-viewport-6ff3` | v204 (4.83): device-native page size — fill creating device; transfer is edge case | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 34 | `cursor/page-space-loc-cut-def3` | `cursor/page-space-device-native-def3` | v205: hindsight LOC cut after device-native page space (−84) | -84 | Open. Not the current production Worker. |
| 35 | `cursor/apk-r2-edge-cutover-6915` | `main` | Tip /apk edge cutover: R2 Worker path (no Render cold start) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 36 | `cursor/settings-layout-1c03` | `cursor/page-space-loc-cut-def3` | v206 (4.85): Settings popover — identity header, sparse actions (−8) | -8 | Open. Not the current production Worker. |
| 37 | `cursor/settings-compact-primary-1c03` | `cursor/settings-layout-1c03` | v207 (4.86): Settings — Compact & back-up primary (−7) | -7 | Open. Not the current production Worker. |
| 38 | `cursor/settings-compact-button-1c03` | `cursor/settings-compact-primary-1c03` | v208 (4.87): Settings Compact full-width button + one-row footer | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 39 | `cursor/settings-v208-loc-cut-1c03` | `cursor/settings-compact-button-1c03` | v209 (4.88): hindsight LOC cut after Compact button (−29) | -29 | Open. Not the current production Worker. |
| 40 | `cursor/settings-compact-fullwidth-1c03` | `cursor/settings-v208-loc-cut-1c03` | v210 (4.89): Compact full-width dark + footer fits (Boox smoke) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 41 | `cursor/settings-v210-loc-cut-1c03` | `cursor/settings-compact-fullwidth-1c03` | v211 (4.90): hindsight LOC cut after Compact dark (−30) | -30 | Open. Not the current production Worker. |
| 42 | `cursor/settings-compact-soft-1c03` | `cursor/settings-v210-loc-cut-1c03` | v212 (4.91): Soft dark Compact + single-line footer | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 43 | `cursor/settings-v212-loc-cut-1c03` | `cursor/settings-compact-soft-1c03` | v213 (4.92): hindsight LOC cut after soft Compact (−35) | -35 | Open. Not the current production Worker. |
| 44 | `cursor/scratchpad-menu-toggle-2017` | `cursor/settings-v212-loc-cut-1c03` | v214 (4.93): Scratchpad re-tap toggles notebook menu | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 45 | `cursor/scratchpad-v214-loc-cut-2017` | `cursor/scratchpad-menu-toggle-2017` | v215 (4.94): hindsight LOC cut after Scratchpad menu (−21) | -21 | Open. Not the current production Worker. |
| 46 | `cursor/archive-scratchpad-menu-icons-2017` | `cursor/scratchpad-v214-loc-cut-2017` | v216: Archive+Scratchpad as hierarchy menu icons | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 47 | `cursor/archive-v216-loc-cut-2017` | `cursor/archive-scratchpad-menu-icons-2017` | v217: hindsight LOC cut after Archive menu icons (−25) | -25 | Open. Not the current production Worker. |
| 48 | `cursor/compact-mid-grey-last-backup-2017` | `cursor/archive-v216-loc-cut-2017` | v218: Compact mid-grey, last back-up, Message Elton | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 49 | `cursor/compact-v218-loc-cut-2017` | `cursor/compact-mid-grey-last-backup-2017` | v219: hindsight LOC cut after Compact mid-grey (−29) | -29 | Open. Not the current production Worker. |
| 50 | `cursor/strip-message-elton-2017` | `cursor/compact-v218-loc-cut-2017` | v220: strip Message Elton; keep mid-grey Compact + last back-up | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 51 | `cursor/eraser-stroke-vanish-2017` | `cursor/strip-message-elton-2017` | v221: defer eraser scribble-drop until stroke lists commit | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 52 | `cursor/eraser-v221-loc-cut-2017` | `cursor/eraser-stroke-vanish-2017` | v222: hindsight LOC cut after eraser Ready-loss fix (−25) | -25 | Open. Not the current production Worker. |
| 53 | `cursor/sync-boot-storage-402-2017` | `cursor/eraser-v221-loc-cut-2017` | fix(sync): do not exit 1 on Supabase Storage 402 at boot | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 54 | `cursor/rls-page-links-account-migrations-2017` | `cursor/sync-boot-storage-402-2017` | security: enable RLS on page_links and account_migrations | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 55 | `cursor/compact-stream-oom-cedd` | `cursor/eraser-v221-loc-cut-2017` | v223 (5.02): stream Compact — fix Scratchpad OOM (~100 pages) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 56 | `cursor/compact-oom-class-cut-d586` | `cursor/compact-stream-oom-cedd` | v224 (5.03): kill dual full-file buffer OOM class (−7) | -7 | Open. Not the current production Worker. |
| 57 | `cursor/create-soft-limit-snackbar-efdf` | `cursor/compact-oom-class-cut-d586` | v225 (5.04): Create-page 20MB soft tip + keep-scroll (no + chain) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 58 | `cursor/soft-limit-v225-loc-cut-cc0c` | `cursor/create-soft-limit-snackbar-efdf` | v226 (5.05): hindsight LOC cut after soft-limit tip (−33) | -33 | Open. Not the current production Worker. |
| 59 | `cursor/notebook-first-page-cc0c` | `cursor/soft-limit-v225-loc-cut-cc0c` | v227 (5.06): new notebook seeds one Create (+) first page | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 60 | `cursor/scratchpad-first-page-cc0c` | `cursor/notebook-first-page-cc0c` | v228 (5.07): Scratchpad cold-open seeds one Create (+) page | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 61 | `cursor/scratchpad-v228-loc-cut-cc0c` | `cursor/scratchpad-first-page-cc0c` | v229 (5.08): hindsight LOC cut after Scratchpad first-page (−18) | -18 | Open. Not the current production Worker. |
| 62 | `cursor/eraser-delay-20fa` | `cursor/scratchpad-v228-loc-cut-cc0c` | v230 (5.09): eraser dirty-frame refresh — tip held for design review | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 63 | `cursor/eraser-flash-fresh-ink-24b8` | `cursor/eraser-delay-20fa` | v231 (5.10): dirty HAND_WRITING on leave-scribble — stop fresh-ink flash | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 64 | `cursor/stylus-add-page-8bf2` | `cursor/eraser-flash-fresh-ink-24b8` | v232 (5.11): stylus tap on + Create — TouchHelper exclude hole | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 65 | `cursor/ui-size-scale-95fa` | `cursor/move-page-crash-heal-019f` | v236 (5.15): Settings UI size — chrome scale, ink unchanged | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 66 | `cursor/move-page-crash-heal-019f` | `cursor/stylus-add-page-8bf2` | v235 (5.14): heal Move-open crash on stylus-+ stack | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 67 | `cursor/share-page-image-f207` | `cursor/ui-size-scale-95fa` | v237 (5.16): Share page as PNG from page chrome | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 68 | `cursor/ui-scale-topbar-fit-95fa` | `cursor/open-sheet-heal-recover-019f` | v239 (5.18): UI-scale top bar keeps Lasso reachable | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 69 | `cursor/open-sheet-heal-recover-019f` | `cursor/share-page-image-f207` | v238 (5.17): open empty-safe when sheet heal cannot Ready | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 70 | `cursor/ui-size-options-fit-95fa` | `cursor/zetteldraw-open-crash-heal-0e11` | v241 (5.20): UI size options — Normal=pre-scale, font>density | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 71 | `cursor/zetteldraw-open-crash-heal-0e11` | `cursor/ui-scale-topbar-fit-95fa` | v240 (5.19): opening a notebook that links a deleted page no longer OOMs | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 72 | `cursor/add-page-bounded-scroll-cb2b` | `cursor/ui-size-options-fit-95fa` | v242 (5.21): Create (+) bounded scroll — page top near fold, + stays below | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 73 | `cursor/notebook-menu-type-hierarchy-4bbb` | `cursor/add-page-bounded-scroll-cb2b` | v243 (5.22): notebook menu root vs nested type hierarchy | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 74 | `cursor/ui-size-bold-largest-95fa` | `cursor/notebook-menu-type-hierarchy-4bbb` | v244 (5.23): UI size Largest + Bold; compact Display&Text control | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 75 | `cursor/hindsight-loc-cut-v245-0e11` | `cursor/ui-size-bold-largest-95fa` | v245 (5.24): hindsight cut — crash-state into launch log, one heal remap, one top bar | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 76 | `cursor/sign-in-expired-34bc` | `cursor/hindsight-loc-cut-v245-0e11` | v246 (5.25): Sign-in expired CTA + bake Google Web client id | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 77 | `cursor/prepare-nav-feedback-34bc` | `cursor/sign-in-expired-34bc` | v247 (5.26): plain Prepare copy; drop navbar toolHint | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 78 | `cursor/schema-compat-prepare-34bc` | `cursor/prepare-nav-feedback-34bc` | v248 (5.27): negotiate sync wire schema 5→4 for deployed server | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 79 | `cursor/ui-size-seekbar-95fa` | `cursor/schema-compat-prepare-34bc` | v249 (5.28): UI size SeekBar snaps per tick; apply on release | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 80 | `cursor/prepare-reachability-34bc` | `cursor/ui-size-seekbar-95fa` | v250: Prepare distinguishes network vs server errors | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 81 | `cursor/schema-wire-retry-34bc` | `cursor/prepare-reachability-34bc` | v251: adopt wire schema on 409; drop Aa Bb Cc | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 82 | `cursor/ink-r2-cutover-34bc` | `cursor/schema-wire-retry-34bc` | v255: Prepare drops unreadable cloud Ready zombies | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 83 | `cursor/sync-worker-aae3` | `tip` | Sync Worker (Shape A): Supabase lease + R2 ink, no Render | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 84 | `cursor/tip-sync-worker-aae3` | `tip` | Tip: bake SYNC_URL to the Cloudflare sync Worker | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 85 | `cursor/settings-dialog-height-d1a8` | `tip` | fix(settings): grow dialog with Prepare-transfer status | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 86 | `cursor/install-tip-adb-11b1` | `tip` | scripts: install-tip.sh for wireless/USB tip soak | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 87 | `cursor/blobstore-iface-3eb9` | `tip` | BlobStore interface + storage portfolio SoT + contract tests | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 88 | `cursor/blobstore-wire-3eb9` | `tip` | Wire BlobStore through web/sync; stop swallowing ink get failures | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 89 | `cursor/blobstore-delete-s3-3eb9` | `tip` | Remove dead S3 blob path; add BlobStore CI guard | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 90 | `cursor/zdl-single-source-4628` | `tip` | One ZDL format source: shared codec + version contract | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 91 | `cursor/page-video-recording-poc-c175` | `tip` | Draft: experimental page video + animation recording PoC (v256) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 92 | `cursor/prepare-progress-chip-34bc` | `tip` | v257 (5.36): Prepare progress names notebooks like Compact | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 93 | `cursor/tip-436d` | `cursor/ink-r2-cutover-34bc` | tip v258: unified tip + Worker Prepare SoT (held_logs/tombstone) | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 103 | `cursor/worker-sync-diag-2cbe` | `tip` | fix(sync): deploy Worker /sync/diag + keep pull page budget | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 104 | `cursor/tip-436d` | `main` | v265 (5.44): page-record mic, in-app preview, Animate | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 105 | `cursor/sot-freeze-1c2c` | `tip` | v266: freeze non-writer installs as read-only source of truth | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 106 | `cursor/sot-restore-gate-1c2c` | `tip` | Server: refuse non-writer library pulls until hand-off | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 107 | `cursor/wipe-undo-9408` | `cursor/tip-436d` | Wipe immediately with the delete Undo window | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 108 | `cursor/remove-page-record-a1ed` | `cursor/tip-436d` | Remove page recording, mic capture, replay, and Animate | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 110 | `cursor/prepare-one-try-480a` | `cursor/tip-436d` | v272: Prepare transfer drains in one try | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 111 | `cursor/worker-pool-max-4-d68f` | `cursor/tip-436d` | Cap Worker postgres.js sessions at 4 | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 112 | `cursor/prepare-no-pull-1332` | `cursor/tip-436d` | v273: live-writer Prepare skips the pull | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 113 | `cursor/prepare-unchanged-1332` | `cursor/tip-436d` | Prepare skips unchanged logs and stops a stalled pass | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 114 | `cursor/auto-stream-diag-c1ef` | `cursor/tip-436d` | v276: stream diagnostics only while Send diagnostics is ticked | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 115 | `cursor/diag-stream-status-c1ef` | `cursor/tip-436d` | Make diagnostics streaming a clear Settings checkbox | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 116 | `cursor/handoff-sync-simplify-3bd9` | `cursor/tip-436d` | Unify sync, explicit lease state machine, and cloud structure ops in @zetteldraw/sync | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 117 | `cursor/cloud-writer-unify-38f4` | `cursor/handoff-sync-simplify-3bd9` | Delete-only undo, shared tree rule, and app structure semantics | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 118 | `cursor/cloud-writer-delete-budget-38f4` | `cursor/cloud-writer-unify-38f4` | Keep page deletes on one notebook log | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 119 | `cursor/golden-log-bytes-38f4` | `cursor/cloud-writer-delete-budget-38f4` | Lock shared log mutations to the same output bytes | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 120 | `cursor/cf-web-host-aae3` | `cursor/cloud-writer-delete-budget-38f4` | Host the web companion on Cloudflare beside Render | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 121 | `cursor/structure-optimistic-ui-38f4` | `cursor/golden-log-bytes-38f4` | Show page deletes and moves before the log write returns | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 122 | `cursor/sync-web-reads-d4c4` | `cursor/cf-web-host-aae3` | Serve notebook reads from the shared sync module | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 123 | `cursor/structure-write-queue-38f4` | `cursor/structure-optimistic-ui-38f4` | Queue page edits so the grid stays usable while writes finish | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 124 | `cursor/library-write-lock-d4c4` | `cursor/unified-web-build-d4c4` | Wait briefly for the library write lock and bound the transaction | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 125 | `cursor/device-converge-structure-d644` | `cursor/unified-tip-d644` | Converge web page order on the Boox before Hand-back claim | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 126 | `cursor/page-placements-d4c4` | `cursor/delete-503-memory-d4c4` | Record web page structure as placements and claim with page_order 2 | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 127 | `cursor/always-on-sync-server-ab52` | `cursor/delete-503-memory-d4c4` | Stage A: Fastify sync on Fly.io Tokyo, with direct R2 and a Worker proxy rollback | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 128 | `cursor/zdl-one-replay-6f0d` | `cursor/unified-tip-d644` | Run one zdl replay for drawing and cloud ops | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 129 | `cursor/structure-two-round-trips-6f0d` | `cursor/unified-tip-d644` | Run each structure op in two database round trips | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 130 | `cursor/lease-one-round-trip-6f0d` | `cursor/structure-two-round-trips-6f0d` | Take the per-user lock and its timeouts in one statement | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 131 | `cursor/pr-loc-check-6c7f` | `cursor/unified-tip-d644` | Show every PR's net LOC against its base | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 132 | `cursor/rules-token-diet-3d71` | `cursor/unified-tip-d644` | Cut always-read doc tokens on the unified tip | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 133 | `cursor/boox-claim-explicit-8e74` | `cursor/unified-tip-d644` | Claim only on a confirmed tap, and name each hand-off banner state | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 134 | `cursor/claim-loc-cut-8e74` | `cursor/boox-claim-explicit-8e74` | Cut duplicate claim and banner plumbing | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 135 | `cursor/web-move-feedback-54c6` | `cursor/unified-tip-d644` | Confirm page moves and show the destination list | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 136 | `cursor/web-notebook-menu-54c6` | `cursor/web-move-feedback-54c6` | Add the notebook menu and remove the chip switcher | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 137 | `cursor/notebook-menu-fly-ab52` | `cursor/always-on-sync-server-ab52` | Serve notebook create, rename, archive, and delete on the Fly sync server | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 138 | `cursor/web-create-notebook-54c6` | `cursor/web-notebook-menu-54c6` | Show a notebook created from the Move dialog | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 139 | `cursor/drop-loc-prompt-3d71` | `cursor/unified-tip-d644` | Move LOC guidance into the hook failure message | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 141 | `cursor/positions-from-order-9315` | `cursor/notebook-menu-fly-ab52` | Generate Boox position keys from shared order.ts | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 142 | `cursor/boox-engine-poc-89ac` | `cursor/notebook-menu-fly-ab52` | Throwaway CheerpJ replay of one local .zdl | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 143 | `cursor/lean-replay-89ac` | `cursor/boox-engine-poc-89ac` | Replay each log once and record retained heap | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 144 | `cursor/boox-sheet-engine-89ac` | `cursor/lean-replay-89ac` | Draw open sheets with the Boox renderer | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 145 | `cursor/packed-stroke-arrays-89ac` | `cursor/unified-tip-d644` | Pack stroke arrays and cut Scratchpad replay allocation | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 147 | `cursor/deterministic-loc-4e22` | `cursor/unified-tip-d644` | Make net LOC a deterministic git-object check | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 158 | `cursor/rename-door-worker-f7c9` | `main` | Deploy the apex Worker as zetteldraw | not recomputed; run scripts/pre-pr-loc.sh against the base | Open. Not the current production Worker. |
| 160 | `cursor/loc-cleanup-6d4b` | `main` | Keep one diagnostics uploader | diagnostics fold; live inside the current Worker (exact net not recomputed here) | Live, folded into the current Workers |
| 162 | `cursor/schema-equal-6d4b` | `cursor/loc-cleanup-6d4b` | Drop the schema-4 wire shim | schema shim; live inside the current Worker (exact net not recomputed here) | Live, folded into the current Workers |
| 163 | `cursor/native-controls-6d4b` | `cursor/schema-equal-6d4b` | Use native controls for columns and the token label | −55 production, all web/src. Not deployed. | Not deployed. Do not deploy this branch as-is: it does not contain the JsBytes commit and would revert the speedup. |
| 164 | `cursor/session-fold-6d4b` | `cursor/native-controls-6d4b` | Fold /api/session onto one handler | −20 production (web −25, door +5). Not deployed. | Not deployed. Same rebase requirement as #163. |
| 165 | `cursor/tip-put-door-6d4b` | `cursor/session-fold-6d4b` | Move tip publish onto the door | −63 production. Not deployed. | Not deployed. Same rebase requirement as #163. Do not delete zetteldraw-tip and do not bind TIP_TOKEN until this is green. |
| 166 | `cursor/fast-byte-copy-72f6` | `main` | Copy notebook logs into wasm a word at a time | +56 production, waived LOC-OK for the measured copy. The patch is live via cursor/byte-copy-deploy-6d4b, not by deploying this branch alone. | Live on zetteldraw.com via cursor/byte-copy-deploy-6d4b (57a7498, cherry-pick of 41bed744 onto the schema tree). |

## Box secrets (added 2026-12-15; paths only, values are never written here)

All on the Grok Bot box, directory `/workspace/secrets/` (mode 700), files mode 600. Never print them.

| File | What it is | Used for |
|---|---|---|
| `/workspace/secrets/cloudflare-deploy-token` | Cloudflare account API token `zetteldraw-box-deploy` (Workers Scripts Write, Workers R2 Storage Read, Workers Tail Read). No Hyperdrive or Account Settings access. | `wrangler versions upload/deploy`, `deployments`, `tail`. Always export `CLOUDFLARE_ACCOUNT_ID=abd177cb8ee1f48845eb1df2cc244060` so wrangler skips the memberships lookup. |
| `/workspace/secrets/smoke-session-secret` | Raw smoke signing key. Set as the Worker secret `SMOKE_SESSION_SECRET` on `zetteldraw` and `zetteldraw-sync`. | Signs `zd1` tokens that the Workers accept only for the throwaway user `staging-throwaway-gate0-20261213`. |

- `SESSION_SECRET` and `DATABASE_URL_POOLER` are not on the box and nobody needs to know them. `SESSION_SECRET` is a Worker secret that Cloudflare never returns. It is not rotated, because that would sign out every user. The smoke key replaces it for smokes.
- Smoke usage: `SESSION_SECRET=$(cat /workspace/secrets/smoke-session-secret) node scripts/smoke/web.mjs` (the script signs with whatever `SESSION_SECRET` holds). Never run it as Elton.
- Lease reads: when `DATABASE_URL_POOLER` is missing, read and age only the throwaway user's lease row with the Supabase connector's SQL tool on project `hlpefowgmozkkiydkccw`.
- Rule enforced in code: `resolveBearer` in `workers/sync/src/auth.ts` accepts a token signed with `SMOKE_SESSION_SECRET` only when `sub === SMOKE_SUB`. The door Worker runs the same function through `sync.fetch`.
- To turn the smoke key off: `wrangler versions secret delete SMOKE_SESSION_SECRET --name zetteldraw` (and `--name zetteldraw-sync`), then deploy.
- Other Fly and R2 tokens in `/workspace` (`zetteldraw-r2-token.txt`, `fly-token.env`, `zetteldraw-fly-deploy.env`) are older and are not for deploys.

## Live now (2026-12-15 09:20 Asia/Taipei, supersedes the table at the top of this file)

| Worker | Version at 100% | Previous (rollback) |
|---|---|---|
| zetteldraw (web + door) | `9178304a-74eb-4240-bc21-219e9feece15` (code from `smoke-key-landing-sh` 74b24e6 + secret `SMOKE_SESSION_SECRET`) | `991be3b1-7b56-4d4e-a253-fee9949c94eb`, before that `3afe51d7-1faa-4cce-8aa6-bc9be8ecc0d3` (apk-landing-page) |
| zetteldraw-sync | `c5d90059-7bc8-4859-b666-87063847958a` (same code, plus the secret) | `bb2ee01a-d5cd-4570-a350-5c9c4f573d81`, before that `b511e7f5-a89e-4feb-99a1-6d984b8b23d2` |

Live code is #47 (single-hash), #54–#56 (the `-sh` stack, superseding #48–#50), `apk-landing-page` and the smoke key (#57). Deploy the web Worker with `--name zetteldraw` when using `wrangler versions deploy`: `web/wrangler.jsonc` is named `zetteldraw-web`.
