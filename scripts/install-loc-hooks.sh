#!/bin/sh
# Put the LOC gates where this clone's git will actually run them.
set -eu
root=$(git rev-parse --show-toplevel)
git_dir=$(git rev-parse --absolute-git-dir)
mkdir -p "$git_dir/hooks"
for hook in pre-push pre-commit; do
  cp "$root/.githooks/$hook" "$git_dir/hooks/$hook"
  chmod +x "$git_dir/hooks/$hook"
done
hooks=$(git config --get core.hooksPath || true)
if [ -n "$hooks" ] && [ -f "$hooks/.dispatcher" ]; then
  for hook in pre-push pre-commit; do
    if [ ! -e "$hooks/$hook" ]; then
      ln -sfn .dispatcher "$hooks/$hook"
    fi
  done
fi
