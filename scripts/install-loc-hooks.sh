#!/bin/sh
# Put the pre-push gate where this clone's git will actually run it.
set -eu
root=$(git rev-parse --show-toplevel)
git_dir=$(git rev-parse --absolute-git-dir)
mkdir -p "$git_dir/hooks"
cp "$root/.githooks/pre-push" "$git_dir/hooks/pre-push"
chmod +x "$git_dir/hooks/pre-push"
hooks=$(git config --get core.hooksPath || true)
if [ -n "$hooks" ] && [ -f "$hooks/.dispatcher" ] && [ ! -e "$hooks/pre-push" ]; then
  ln -sfn .dispatcher "$hooks/pre-push"
fi
