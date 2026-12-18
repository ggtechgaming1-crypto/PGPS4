#!/bin/bash
# The only eligible parent is the pinned CB6P commit with identical runtime inputs.
# Reuse the glibc runtime alone. The corrected Android renderer is always built separately.
set -euo pipefail
parent=e050c196af52d716173958b46c7e2bb975403a9d
[[ "$(git rev-parse HEAD^)" == "$parent" ]]
[[ "$(git rev-parse "$parent:.github/workflows/cb6.yml")" == 806e10495901f77e509e4179725f67ca964e247c ]]
git diff --quiet "$parent" HEAD -- cb6/core-build.sh cb6/core.patch 'cb6/test_*'
run=$(gh api -X GET "repos/$GITHUB_REPOSITORY/actions/runs" -f head_sha="$parent" -f branch=captain-cb6-mips-p1 -f event=push -f status=success --jq '[.workflow_runs[] | select(.path==".github/workflows/cb6.yml" and .head_repository.full_name==.repository.full_name)][0].id // empty')
if [[ ! "$run" =~ ^[0-9]+$ ]]; then
    echo "No matching CB6P run. Building from source."
    exit 0
fi
tmp=$(mktemp -d "$RUNNER_TEMP/parent.XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
gh run download "$run" -R "$GITHUB_REPOSITORY" -n PGPS4-CB6L-test -D "$tmp"
unset GH_TOKEN
apk="$tmp/PGPS4-CB6L.apk"
test -s "$apk"
echo "Inspecting JNI dependencies in CB6P run $run"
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
grep -aFq 'CB6_MIP ' "$tmp/core.elf"
unzip -p runtime.zip host/lib/libvulkan_vortek.so > "$tmp/client.so"
grep -aFq 'CB6_COPY ' "$tmp/client.so"
cd "$tmp"
test ! -e "$RUNNER_TEMP/cb6"
mv core/assets/cb6 "$RUNNER_TEMP/cb6"
echo "Reusing the unchanged ARM64 runtime from $run"
echo "reused=true" >> "$GITHUB_OUTPUT"
