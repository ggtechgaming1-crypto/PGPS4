#!/bin/bash
# Only take the core from the corresponding successful CB6 parent push in this repo.
set -euo pipefail
parent=$(git rev-parse HEAD^)
[ "$(git rev-parse "$parent:cb6")" = 3f45dc9bb357d2190c3906772125318e8a50476f ] || exit 0
git diff --quiet "$parent" HEAD -- cb6/core-build.sh cb6/core.patch 'cb6/test_*' || exit 0
run=$(gh api -X GET "repos/$GITHUB_REPOSITORY/actions/runs" -f head_sha="$parent" -f branch="$GITHUB_REF_NAME" -f event=push -f status=success --jq '[.workflow_runs[] | select(.path==".github/workflows/cb6.yml" and .head_repository.full_name==.repository.full_name)][0].id // empty')
[[ "$run" =~ ^[0-9]+$ ]] || exit 0
tmp=$(mktemp -d "$RUNNER_TEMP/parent.XXXXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
gh run download "$run" -R "$GITHUB_REPOSITORY" -n PGPS4-CB6-test -D "$tmp"
unset GH_TOKEN
apk="$tmp/PGPS4-CB6.apk"
test -s "$apk"
echo "Inspecting JNI dependencies in CB6 parent run $run"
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
