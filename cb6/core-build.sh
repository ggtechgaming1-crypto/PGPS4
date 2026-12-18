#!/bin/bash
# Only run inside an empty Debian Trixie AMD64 container.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive BACHATA_INSIDE_DEBIAN_CONTAINER=1
export CMAKE_BUILD_PARALLEL_LEVEL=3 ASAN_OPTIONS=detect_leaks=0
revision=be6bc2e9c60799e071dd2fafa6216e8d80ec619c
apt-get update -qq
apt-get install -y --no-install-recommends git ca-certificates
git init -q /work
cd /work
git remote add origin https://github.com/zenithblue-oss/shadps4-arm64.git
git fetch --no-tags --depth=1 origin "$revision"
git checkout -q --detach FETCH_HEAD
test "$(git rev-parse HEAD)" = "$revision"
git apply --check /cb6/core.patch
bash runtime/scripts/install-debian-runtime-deps.sh
apt-get install -y --no-install-recommends xkb-data libvulkan-dev:arm64 nasm perl python3-setuptools libgl-dev:arm64
CB6_BASELINE=1 python3 /cb6/test_marker.py .
git apply /cb6/core.patch
python3 /cb6/test_images.py .
git diff --check
python3 /cb6/test_marker.py .
python3 /cb6/test_pm4.py .
g++ -std=c++20 -I. -Isrc /cb6/test_ipc.cpp src/platform/bachata/controller_snapshot.cpp -o /tmp/test_ipc
/tmp/test_ipc
git submodule update --init --recursive --jobs 5 --depth 1 || git submodule update --init --recursive --jobs 3
chmod +x runtime/scripts/*.sh
bash runtime/scripts/build-runtime-debian.sh
assets=android/BachataS4/app/src/main/assets/runtime
jni=android/BachataS4/core/runtime/src/main/jniLibs/arm64-v8a
test -s "$assets/runtime.zip"
test -s "$jni/libbachata_host_loader.so"
unzip -tq "$assets/runtime.zip"
unzip -p "$assets/runtime.zip" host/shadps4-arm64-fex > /tmp/cb6-core
readelf -h /tmp/cb6-core | grep 'AArch64'
grep -aFq 'CB6_CORE be6bc2e marker-nop-v1' /tmp/cb6-core
grep -aFq 'CB6_CONSUMED words=' /tmp/cb6-core
grep -aFq 'CB6_HOLD ' /tmp/cb6-core
unzip -p "$assets/runtime.zip" host/lib/libvulkan_vortek.so > /tmp/cb6-client.so
grep -aFq 'CB6_COPY ' /tmp/cb6-client.so
cp "$assets/runtime.zip" "$assets/manifest.json" "$jni/libbachata_host_loader.so" /out/
cp -r LICENSES /out/
cp NOTICE.android-runtime.md /out/
git submodule status --recursive > /out/submodules.txt
echo "$revision" >/out/revision.txt
(cd /out && sha256sum runtime.zip | cut -d' ' -f1 > version.txt)
