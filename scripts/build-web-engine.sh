#!/usr/bin/env bash
# Compile Boox's notebook code (app/src/main/java) to WebAssembly for the web
# engine worker. CI runs this and fails when web/public/engine differs.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root/shared/engine"
rm -rf target
mvn -q -B package
teavm="$(find "${M2_HOME_REPO:-$HOME/.m2/repository}/org/teavm/teavm-core/0.14.1" -name 'teavm-core-0.14.1.jar' | head -1)"
out="$root/web/public/engine"
mkdir -p "$out"
cp target/wasm/engine.wasm "$out/engine.wasm"
unzip -p "$teavm" org/teavm/backend/wasm/wasm-gc-module-runtime.min.js > "$out/runtime.js"
