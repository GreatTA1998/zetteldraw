# Zetteldraw

Pushes, `gh pr create`, `origin pr create`, and a finished agent turn are blocked when production cloc net versus the PR base is above +5. The hook prints the net LOC report. The only waiver is a commit trailer `LOC-OK: reason` with a non-empty reason. `scripts/pre-pr-loc.sh` prints the same report. The first shell command in a clone installs the git pre-push hook. No separate machine setup is required.
