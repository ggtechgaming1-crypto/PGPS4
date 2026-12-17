"""Resolve the Android JNI dependency graph before Gradle and again in the APK."""
from pathlib import Path
import os, re, sys, tempfile, subprocess
from zipfile import ZipFile

ARCH = "lib/arm64-v8a/"
ROOTS = ("libvortekrenderer.so", "libbachata_xserver.so", "libadrenotools.so")
FORBIDDEN = {"libbachata_native_runtime.so", "libbachata_host_loader.so"}
VALID = re.compile(r'lib[a-zA-Z0-9_.+-]+\.so\Z')
DEFAULT_SYSTEM = set("""libc.so libdl.so libm.so liblog.so libvulkan.so libandroid.so libnativewindow.so
libjnigraphics.so libz.so libOpenSLES.so libEGL.so libGLESv1_CM.so libGLESv2.so libGLESv3.so
libmediandk.so libaaudio.so libcamera2ndk.so libOpenMAXAL.so libstdc++.so libsync.so""".split())

def system_libs():
    allowed = DEFAULT_SYSTEM.copy()
    if os.getenv("ANDROID_HOME"):
        base = Path(os.environ["ANDROID_HOME"]) / "ndk"
        for stub in base.glob("*/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/31/lib*.so"):
            allowed.add(stub.name)
    allowed.discard("libc++_shared.so")
    return allowed

def dynamic(path):
    with path.open("rb") as f:
        h = f.read(20)
    if h[:6] != b"\x7fELF\x02\x01" or h[16:20] != b"\x03\x00\xb7\x00":
        raise ValueError(f"{path.name} is not an ARM64 shared library")
    info = subprocess.check_output(["readelf","-W","-d",str(path)],text=True,env={**os.environ,"LC_ALL":"C"})
    needs = re.findall(r"\(NEEDED\).*?\[([^\]]+)\]",info)
    soname = re.search(r"\(SONAME\).*?\[([^\]]+)\]",info)
    print(f"CB6L {path.name} SONAME={soname[1] if soname else '-'} needs={','.join(needs) or '-'}",flush=True)
    return needs

def resolve(archive, folder, *, allow_stub=False, roots=ROOTS):
    system = system_libs()
    seen = set()
    pending = [(lib, 'bridge') for lib in roots]
    entries = archive.namelist()
    missing = []
    while pending:
        lib, origin = pending.pop(0)
        if lib in system or lib in seen:
            continue
        if not VALID.fullmatch(lib) or lib in FORBIDDEN:
            raise ValueError(f"{origin} requests unsupported Android dependency {lib!r}")
        seen.add(lib)
        dst = folder/lib
        if not dst.is_file():
            entry = ARCH+lib
            count = entries.count(entry)
            if count == 0:
                missing.append((origin,lib))
                continue
            if count != 1:
                raise ValueError(f"duplicate library {entry}")
            dst.write_bytes(archive.read(entry))
            print(f"CB6L {origin} -> {lib}")
        for dep in dynamic(dst):
            pending.append((dep,lib))
    if missing:
        if allow_stub and all(name == "libwinlator.so" for _,name in missing):
            return False
        raise ValueError("Unresolved JNI dependencies: "+", ".join(f"{dep} needs {lib}" for dep,lib in missing))
    if ROOTS[0] not in seen:
        return True
    renderer = folder / ROOTS[0]
    symbols = subprocess.check_output(["readelf","-W","--dyn-syms",str(renderer)],text=True)
    prefix = "Java_com_winlator_xenvironment_components_VortekRendererComponent_"
    methods = ("initVulkanWrapper","createVkContext","destroyVkContext","handleExtraDataRequest","nativeGetHardwareBufferPtr")
    absent = [name for name in methods if prefix+name not in symbols]
    if absent:
        print("CB6L check runtime JNI registration for", ", ".join(absent), "JNI_OnLoad present:", "JNI_OnLoad" in symbols)
    print("Verified Android dependency names for",len(seen),"libraries")
    return True

if __name__ == "__main__":
    with ZipFile(sys.argv[1]) as archive:
        if len(sys.argv)==2:
            with tempfile.TemporaryDirectory() as d:
                resolve(archive,Path(d))
        elif not resolve(archive,Path(sys.argv[2]),allow_stub="--allow-winlator-build" in sys.argv):
            sys.exit(42)
