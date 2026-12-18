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
printf 'CB6L Android bridge from %s run %s\n' "$repo" "$id" > "$RUNNER_TEMP/CB6L-link.txt"
unzip -Z1 "$apk" > "$work/files"
for lib in libc++_shared.so libhook_impl.so libmain_hook.so libfile_redirect_hook.so libgsl_alloc_hook.so; do
  if grep -Fxq "lib/arm64-v8a/$lib" "$work/files"; then
    unzip -jo "$apk" "lib/arm64-v8a/$lib" -d "$out"
  fi
done
ndk=$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
if ! test -s "$out/libc++_shared.so"; then
    cp "$ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" "$out/"
fi
# Run a tiny real ARM64 link test before building the application.
python3 cb6/version_probe.py "$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang" 2>&1 | tee -a "$RUNNER_TEMP/CB6L-link.txt"
# Android handles DT_NEEDED. Do not force a stand-in Winlator library into every APK.
rc=0
python3 cb6/bridge_deps.py "$apk" "$out" --allow-winlator-build || rc=$?
if [[ $rc == 0 && -s "$out/libwinlator.so" ]]; then
    # A direct dependency must remain available. If its metadata cannot be
    # proved, use the same pinned NDK source path used for an absent provider.
    PYTHONPATH=cb6 python3 - "$out/libwinlator.so" "$ndk" <<'WIN' || rc=$?
import sys
import subprocess
from pathlib import Path
from elf_versions import prepare_winlator
from link_group import say
path,ndk=map(Path,sys.argv[1:])
sysroot=ndk/'toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/31'
try:
    prepare_winlator(path,sysroot,say)
except (ValueError,subprocess.CalledProcessError) as exc:
    say(f'Cannot verify required Winlator: {exc}. Trying pinned NDK source.')
    sys.exit(42)
WIN
    if [[ $rc == 42 ]]; then
        readelf -W -d -V --dyn-syms "$out/libwinlator.so" > "$RUNNER_TEMP/CB6L-rejected.txt" 2>&1 || true
    fi
fi
if [[ $rc == 42 ]]; then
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
       echo '#define APP_ROOT_DIR "/data/data/com.ggtech.pgps4.cb6l"'
       echo '#define APP_FILES_DIR APP_ROOT_DIR "/files"'
       echo '#define APP_CACHE_DIR APP_ROOT_DIR "/cache"'
       echo '#define LIBVULKAN_PATH "/system/lib64/libvulkan.so"'
       echo '#define ARRAY_SIZE(a) (sizeof(a)/sizeof((a)[0]))'
    } > "$src/include/winlator.h"
    sed -i '1i #pragma once' "$src"/include/*.h
    sed -i 's/bachata_xserver/winlator/g' "$src/CMakeLists.txt"
    cmake -S "$src" -B "$work/native" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31
    cmake --build "$work/native"
    cp "$work/native/libwinlator.so" "$out/"
    python3 cb6/bridge_deps.py "$apk" "$out"
elif [[ $rc != 0 ]]; then
    exit "$rc"
fi
# Verify the actual ARM64 symbol providers before Gradle or a new core build.
python3 cb6/link_group.py "$apk" "$out" "$work" "$ndk"
# Retain the original PGPS4 driver choices if the same GGPS4 artifact
# actually contains a single usable ARM64 driver in the corresponding ZIP.
python3 - "$apk" <<'DRIVERS'
from io import BytesIO
from pathlib import Path
from zipfile import ZipFile, BadZipFile
import sys
folder=Path('app/src/main/assets/drivers')
with ZipFile(sys.argv[1]) as source:
    for filename in ('Turnip_Gen8_V36.zip','turnip-main-27.0-f2ccbe6-bionic.zip'):
        item='assets/drivers/'+filename
        if source.namelist().count(item)!=1 or source.getinfo(item).file_size>96*1024*1024:
            continue
        try:
            data=source.read(item)
            with ZipFile(BytesIO(data)) as z:
                if sum(i.file_size for i in z.infolist())>192*1024*1024: continue
                so=[i for i in z.infolist() if i.filename.endswith('.so')]
                if len(so)!=1 or so[0].file_size<=1024: continue
                with z.open(so[0]) as f: h=f.read(20)
                if h[:6]!=b'\x7fELF\x02\x01' or h[16:]!=b'\x03\x00\xb7\x00' or z.testzip(): continue
            folder.mkdir(parents=True,exist_ok=True)
            (folder/filename).write_bytes(data)
            print('Bundled original ARM64 driver option',filename)
        except (BadZipFile, RuntimeError, ValueError):
            print('Skipped unreadable optional driver',filename)
DRIVERS
python3 cb6/vortek_timeline.py "$out/libvortekrenderer.so"
for lib in "$out"/*.so; do
  readelf -h "$lib" | grep 'AArch64'
done
