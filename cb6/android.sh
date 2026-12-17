#!/bin/bash
set -euo pipefail
# Reuse only the existing Android graphics bridge from the owner's GGPS4 build.
out=app/src/main/jniLibs/arm64-v8a
mkdir -p "$out" app/compile-libs
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/dalvik/annotation/optimization"
cat > "$work/dalvik/annotation/optimization/CriticalNative.java" <<'JAVA'
package dalvik.annotation.optimization;
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
@java.lang.annotation.Target(java.lang.annotation.ElementType.METHOD)
public @interface CriticalNative {}
JAVA
javac "$work/dalvik/annotation/optimization/CriticalNative.java"
jar cf app/compile-libs/critical-native-stub.jar -C "$work" dalvik/annotation/optimization/CriticalNative.class
repo=ggtechgaming1-crypto/GGPS4
id=$(gh run list -R "$repo" --workflow=build-ggps4.yml --status=success -L 1 --json databaseId -q '.[0].databaseId' || true)
id="${id:-47526663330}"
echo "Android graphics bridge from $repo, run $id"
gh run download "$id" -R "$repo" -n GGPS4-Debug-APK -D "$work/bridge"
unset GH_TOKEN
apk=$(find "$work/bridge" -name '*.apk' -print -quit)
test -s "$apk"
sha256sum "$apk"
for lib in libbachata_xserver.so libadrenotools.so libvortekrenderer.so; do
  unzip -jo "$apk" "lib/arm64-v8a/$lib" -d "$out"
done
unzip -Z1 "$apk" > "$work/files"
rm -f "$out/libwinlator.so"
for lib in libc++_shared.so libhook_impl.so libmain_hook.so libfile_redirect_hook.so libgsl_alloc_hook.so; do
  if grep -Fxq "lib/arm64-v8a/$lib" "$work/files"; then
    unzip -jo "$apk" "lib/arm64-v8a/$lib" -d "$out"
  fi
done
ndk=$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
if ! test -s "$out/libc++_shared.so"; then
    cp "$ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" "$out/"
fi
if ! test -s "$out/libwinlator.so"; then
    git init -q "$work/x"
    git -C "$work/x" fetch --depth=1 https://github.com/JICA98/bachata-xserver.git 80e65f396e20efe819e499be225b94c445bfda34
    git -C "$work/x" checkout --detach FETCH_HEAD
    src="$work/x/cpp/xserver"
    test -f "$src/CMakeLists.txt"
    {
       echo '#pragma once'
       for h in stddef stdint stdbool stdlib stdio string unistd pthread jni; do echo "#include <$h.h>"; done
       for h in "$src"/include/*.h; do
         name=$(basename "$h")
         if [[ $name != winlator.h ]]; then echo "#include \"$name\""; fi
       done
       echo '#define MEMFREE(p) do { if (p) { free(p); (p) = NULL; } } while (0)'
       echo '#define CLOSEFD(fd) do { if ((fd) >= 0) { close(fd); (fd) = -1; } } while (0)'
       echo '#define APP_ROOT_DIR "/data/data/com.ggtech.pgps4.cb6"'
       echo '#define APP_FILES_DIR APP_ROOT_DIR "/files"'
       echo '#define APP_CACHE_DIR APP_ROOT_DIR "/cache"'
       echo '#define LIBVULKAN_PATH "/system/lib64/libvulkan.so"'
       echo '#define ARRAY_SIZE(a) (sizeof(a)/sizeof((a)[0]))'
    } > "$src/include/winlator.h"
    sed -i '1i #pragma once' "$src"/include/*.h
    sed -i 's/bachata_xserver/winlator/g' "$src/CMakeLists.txt"
    cmake_gen="Unix Makefiles"
    if command -v ninja >/dev/null 2>&1; then cmake_gen="Ninja"; fi
    cmake -S "$src" -B "$work/native" -G "$cmake_gen" -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31
    cmake --build "$work/native" -j"$(nproc)"
    cp "$work/native/libwinlator.so" "$out/"
    readelf -d "$out/libwinlator.so" | grep -Fq '[libwinlator.so]'
    python3 - "$out/libwinlator.so" <<'VERNEED_PY'
import re, subprocess, sys
so = sys.argv[1]
dyn = subprocess.check_output(["readelf", "-d", so], text=True)
ver = subprocess.check_output(["readelf", "-V", so], text=True)
syms = subprocess.check_output(["readelf", "-W", "--dyn-syms", so], text=True)
needed = set(re.findall(r"\(NEEDED\).*\[([^\]]+)\]", dyn))
ver_files = set(re.findall(r"File:\s+(\S+)", ver))
missing_ver = ver_files - needed
if missing_ver:
    raise SystemExit(f"Corrupt verneed in {so}: {missing_ver} not in DT_NEEDED")
required = [
    "ArrayList_add", "ArrayList_free", "ArrayList_fromStrings", "ArrayList_removeAt",
    "RingBuffer_create", "RingBuffer_free", "RingBuffer_getSHMemSize",
    "RingBuffer_hasStatus", "RingBuffer_read", "RingBuffer_setStatus", "RingBuffer_write",
    "AHardwareBuffer_getFd",
]
missing_syms = [r for r in required if not re.search(rf"\b{r}(@|\s|$)", syms)]
if missing_syms:
    raise SystemExit(f"Missing symbols in {so}: {missing_syms}")
print("Verified clean libwinlator.so | verneed:", sorted(ver_files), "| symbols:", len(required))
VERNEED_PY
fi
for lib in "$out"/*.so; do
  readelf -h "$lib" | grep 'AArch64'
done
