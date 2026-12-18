from bridge_deps import resolve
from link_group import audit, GROUP, say
from tempfile import TemporaryDirectory
from pathlib import Path
from zipfile import ZipFile
from hashlib import sha256
from io import BytesIO
import sys
with ZipFile(sys.argv[1]) as apk:
    for lib in ['libbachata_host_loader','libbachata_xserver','libadrenotools','libvortekrenderer','libpgps4_native']:
        if not apk.getinfo('lib/arm64-v8a/'+lib+'.so').file_size: raise ValueError(lib)
    if any(x.endswith('/libbachata_native_runtime.so') for x in apk.namelist()):
        raise ValueError('Unexpected Bionic core')
    with TemporaryDirectory() as temp:
        try:
            resolve(apk,Path(temp),roots=(GROUP,))
            audit(Path(temp),"final APK")
        except Exception as exc:
            say(f'Final APK failed verification: {exc}')
            raise
    from vortek_timeline import verify as verify_timeline
    verify_timeline(apk.read('lib/arm64-v8a/libvortekrenderer.so'))
    print("CB6Q final APK timeline verified")
    data=apk.read('assets/cb6/runtime.zip')
    if sha256(data).hexdigest()!=apk.read('assets/cb6/version.txt').decode().strip():
        raise ValueError("Runtime hash mismatch")
    with ZipFile(BytesIO(data)) as runtime:
        for name in ['host/libc.so.6','host/lib/libvulkan_vortek.so','host/shadps4-arm64-fex']:
            if not runtime.getinfo(name).file_size: raise ValueError(name)
        exe=runtime.read('host/shadps4-arm64-fex')
        if b'CB6_MIP ' not in exe or b'CB6_HOLD ' not in exe or b'CB6_COPY ' not in runtime.read('host/lib/libvulkan_vortek.so'):
            raise ValueError("Stale CB6 runtime or Vortek client")
        if exe[:4]!=b'\x7fELF' or exe[18:20]!=b'\xb7\x00' or b'CB6_CORE be6bc2e marker-nop-v1' not in exe or b'CB6_CONSUMED words=' not in exe:
            raise ValueError("Missing ARM64 CB6 executable")
    print("CB6 core verified in APK",sha256(exe).hexdigest())
