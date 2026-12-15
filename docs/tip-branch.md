# Tip branch

Tips ship **only** from `origin-main`, the integration branch (GitHub's default). `scripts/publish-tip-apk.sh` refuses to run from any other branch.

- Build + publish APKs with `scripts/publish-tip-apk.sh` from a clean `origin-main` checkout.
- Other work merges **into** `origin-main` first; never tip a feature branch on its own.
- `scripts/tip-required-commits.txt` lists fix commits that must be ancestors of `HEAD`; the publish script refuses otherwise.
