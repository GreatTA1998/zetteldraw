# Tip branch

Tips ship **only** from `tip` (PR head alias: `cursor/tip-436d`).

- Build + publish APKs with `scripts/publish-tip-apk.sh` from a clean `tip` / `cursor/tip-436d` checkout.
- Other worker PRs merge **into** `tip`; never tip a feature branch on its own.
- `scripts/tip-required-commits.txt` lists fix commits that must be ancestors of `HEAD`; the publish script refuses otherwise.
