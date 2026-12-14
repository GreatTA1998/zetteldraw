# Tip branch

Tips ship **only** from the unified integration branch `cursor/unified-tip-d644` (older aliases: `tip`, `cursor/tip-436d`).

- Build + publish APKs with `scripts/publish-tip-apk.sh` from a clean unified-tip checkout.
- Other worker PRs merge **into** the unified tip; never tip a feature branch on its own.
- `scripts/tip-required-commits.txt` lists fix commits that must be ancestors of `HEAD`; the publish script refuses otherwise.
