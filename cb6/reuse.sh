#!/bin/bash
# A failed cache-only commit may be between us and the working CB6 build.
# Require a first-parent ancestor, the original CB6 tree and workflow, and
# identical core sources/tests. Never use another branch or a fork's run.
set -euo pipefail
run=
for parent in $(git rev-list --first-parent --max-count=7 HEAD^); do
    [[ $(git rev-parse --verify "$parent:cb6" 2>/dev/null || true) == 3f45dc9bb357d2190c3906772125318e8a50476f ]] || continue
    [[ $(git rev-parse --verify "$parent:.github/workflows/cb6.yml" 2>/dev/null || true) == 3f687db6b2012f9e3154a58970b403579252904f ]] || continue
    git diff --quiet "$parent" HEAD -- cb6/core-build.sh cb6/core.patch 'cb6/test_*' || continue
    echo "Checking original CB6 build at $parent"
    run=$(gh api -X GET "repos/$GITHUB_REPOSITORY/actions/runs" -f head_sha="$parent" -f branch="$GITHUB_REF_NAME" -f event=push -f status=success --jq '[.workflow_runs[] | select(.path==".github/workflows/cb6.yml" and .head_repository.full_name==.repository.full_name)][0].id // empty')
    if [[ "$run" =~ ^[0-9]+$ ]]; then break; fi
done
if [[ ! "$run" =~ ^[0-9]+$ ]]; then
    echo "No matching original CB6 run. Building from source."
    exit 0
fi
tmp=$(mktemp -d "$RUNNER_TEMP/parent.XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
gh run download "$run" -R "$GITHUB_REPOSITORY" -n PGPS4-CB6-test -D "$tmp"
unset GH_TOKEN
apk="$tmp/PGPS4-CB6.apk"
test -s "$apk"
echo "Inspecting JNI dependencies in original CB6 run $run"
python3 cb6/bridge_deps.py "$apk" || echo "::warning::Previous CB6 JNI dependency check failed. Checking fresh bridge separately."
mkdir "$tmp/core"
cd "$tmp/core"
unzip -q "$apk" 'assets/cb6/*' 'lib/arm64-v8a/libbachata_host_loader.so'
mv lib/arm64-v8a/libbachata_host_loader.so assets/cb6/
cd assets/cb6
for file in runtime.zip version.txt revision.txt submodules.txt NOTICE.android-runtime.md manifest.json libbachata_host_loader.so; do test -s "$file"; done
test -d LICENSES
test "$(cat revision.txt)" = be6bc2e9c60799e071dd2fafa6216e8d80ec619c
test "$(sha256sum runtime.zip | cut -d' ' -f1)" = "$(cat version.txt)"
unzip -tq runtime.zip
unzip -p runtime.zip host/shadps4-arm64-fex > "$tmp/core.elf"
readelf -h "$tmp/core.elf" | grep 'AArch64'
readelf -h libbachata_host_loader.so | grep 'AArch64'
grep -aFq 'CB6_CORE be6bc2e marker-nop-v1' "$tmp/core.elf"
grep -aFq 'CB6_CONSUMED words=' "$tmp/core.elf"
cd "$tmp"
mv core/assets/cb6 "$RUNNER_TEMP/cb6"
echo "Reusing the unchanged ARM64 runtime from $run"
echo "reused=true" >> "$GITHUB_OUTPUT"
