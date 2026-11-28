#!/bin/sh
# Copies the engine's market export (registry.json and the golden corpus) into the server tree.
# Run after any change to the engine registry or the golden corpus:  server/scripts/sync-market-data.sh
# Pass --no-export to copy what is already in android/engine/build/market-data without running Gradle.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
export_dir="$root/android/engine/build/market-data"

if [ "${1:-}" != "--no-export" ]; then
    (cd "$root/android" && ./gradlew --console=plain :engine:exportMarketData)
fi

[ -f "$export_dir/registry.json" ] || { echo "missing $export_dir/registry.json (run without --no-export)" >&2; exit 1; }
mkdir -p "$root/server/supabase/functions/_shared" "$root/server/tests/golden"
cp "$export_dir/registry.json" "$root/server/supabase/functions/_shared/registry.json"
cp -R "$export_dir/golden/." "$root/server/tests/golden/"
echo "synced registry.json and $(ls "$root/server/tests/golden" | wc -l | tr -d ' ') golden files"
