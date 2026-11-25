#!/bin/sh
# Merge gate. Every check must pass before a branch is merged into main.
# Usage: tools/gate.sh   (run from anywhere inside the repo)
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"

fail() { echo "GATE FAIL: $1" >&2; exit 1; }

echo "[1/4] no skipped or disabled tests"
if grep -rnE '@(Ignore|Disabled)\b' android --include='*.kt' --include='*.java' 2>/dev/null; then
    fail "disabled tests found"
fi

echo "[2/4] no secrets in tracked files"
if git ls-files -z -- . ':!tools/gate.sh' | xargs -0 grep -nIE '(gho_|ghp_|sk-[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----)' 2>/dev/null; then
    fail "possible secret in tracked files"
fi

echo "[3/4] engine has no Android dependency"
if grep -rnE '^import (android|androidx)\.' android/engine/src 2>/dev/null; then
    fail "engine module must stay pure JVM"
fi

echo "[4/4] build and tests"
tasks=":engine:test"
if [ -d android/app ]; then
    tasks="$tasks :app:testPlayDebugUnitTest :app:lintPlayDebug :app:assemblePlayDebug"
fi
# shellcheck disable=SC2086
(cd android && ./gradlew --console=plain $tasks) || fail "gradle"

echo "GATE PASS"
