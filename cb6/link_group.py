"""Build and audit the Vortek load group. Never run a foreign binary on the runner."""
import os
import re
import shutil
import subprocess as sp
import sys
from pathlib import Path
from zipfile import ZipFile
import bridge_deps as deps
import elf_versions

HERE = Path(__file__).resolve().parent
GROUP = 'libcb6l_group.so'
RENDER = 'libvortekrenderer.so'
X11 = 'libbachata_xserver.so'
ADRENO = 'libadrenotools.so'
WIN = 'libwinlator.so'
ENTRY = [RENDER, X11, ADRENO]
# Collections used across the renderer/Winlator boundary, not Android API symbols.
API = re.compile(r'(?:ArrayList|ArrayBuffer|HashMap|LinkedList|HashSet|SparseArray|StringBuilder|RingBuffer|SharedMemory|SysVSharedMemory|GPUImage|SocketStream)_[a-zA-Z0-9_]+\Z')
# Revisions tied to the original ARM64 runtime, with the original Winlator tree last.
SOURCES = [
    ('JICA98/bachata-xserver','80e65f396e20efe819e499be225b94c445bfda34','x'),
    ('JICA98/vortek','df8183df5c2b024f116a5f796a9e4147aa696cd0','server'),
    ('brunodev85/winlator-app','72ec347c9ced676e206fbc3762b9d567852cb3e3','winapp'),
    ('JICA98/winlator-app','72ec347c9ced676e206fbc3762b9d567852cb3e3','winfork'),
]

def say(s):
    print('CB6L '+s,flush=True)
    if 'RUNNER_TEMP' in os.environ:
        with (Path(os.environ['RUNNER_TEMP'])/'CB6L-link.txt').open('a') as f:
            f.write(s+'\n')

def elf(path, *args):
    return sp.check_output(['readelf','-W',*args,str(path)],text=True,
                           env={**os.environ,'LC_ALL':'C'},errors='replace')

def symbols(path):
    need, give = set(), set()
    for row in elf(path,'--dyn-syms').splitlines():
        cols=row.split()
        if len(cols)<8 or not cols[0].endswith(':') or not cols[0][:-1].isdigit(): continue
        typ,bind,vis,ndx,name=cols[3:8]
        if bind not in ('GLOBAL','WEAK') or vis not in ('DEFAULT','PROTECTED'): continue
        if not API.fullmatch(name.split('@')[0]): continue
        if ndx=='UND':
            if bind=='GLOBAL':
                if '@' in name: raise ValueError('Versioned helper needs matching ABI: '+name)
                need.add(name)
        elif typ in ('FUNC','IFUNC') and ndx!='ABS' and ('@' not in name or '@@' in name):
            give.add(name.split('@')[0])
    return need,give

def edges(path):
    info=elf(path,'-d')
    needed=re.findall(r'\(NEEDED\).*?\[([^\]]+)\]',info)
    soname=re.search(r'\(SONAME\).*?\[([^\]]+)\]',info)
    if soname and soname[1]!=path.name:
        raise ValueError(f'Unexpected SONAME for {path.name}: {soname[1]}')
    return needed

def closure(folder, roots):
    system=deps.system_libs()
    files={}
    todo=list(roots)
    while todo:
        name=todo.pop(0)
        if name in files or name in system: continue
        if not deps.VALID.fullmatch(name) or name in deps.FORBIDDEN:
            raise ValueError('Bad dependency '+name)
        lib=folder/name
        if not lib.is_file(): raise ValueError('Missing group member: '+name)
        elf_versions.validate(lib)
        files[name]=symbols(lib)
        todo.extend(edges(lib))
    return files

def missing(files):
    needs=set().union(*(n for n,g in files.values()))
    gives=set().union(*(g for n,g in files.values()))
    return needs-gives

def audit(folder, label):
    files=closure(folder,[GROUP])
    if not set(ENTRY).issubset(edges(folder/GROUP)):
        raise ValueError('Loader missing direct Vortek, X11 or AdrenoTools edge')
    say(f'{label}: verified DT_VERNEED, version hashes and dependency names for '+', '.join(files))
    required=files[RENDER][0]
    for name in sorted(required):
        providers=[p for p,(_,g) in files.items() if name in g]
        say(f'{label}: {RENDER} {name} -> {", ".join(providers) or "MISSING"}')
    gaps=missing(files)
    if gaps: raise RuntimeError('Unresolved collection or bridge helpers: '+', '.join(sorted(gaps)))
    say(f'{label}: checked {len(required)} Vortek helper imports. Group: '+', '.join(files))
    if 'ArrayList_add' not in required: say('Renderer does not import ArrayList_add in this artifact.')

def checkout(work, repo, rev, tag):
    root=work/tag
    def git(*cmd):
        return sp.check_output(['git','-C',str(root),*cmd],text=True,timeout=90,
                               env={**os.environ,'GIT_TERMINAL_PROMPT':'0'}).strip()
    root.mkdir(exist_ok=True)
    try:
        if not (root/'.git').exists():
            git('init','-q')
            git('remote','add','origin','https://github.com/'+repo+'.git')
            if tag in ('winapp','winfork'):
                git('config','remote.origin.promisor','true')
                git('config','remote.origin.partialclonefilter','blob:none')
                git('fetch','--depth=1','--filter=blob:none','--no-tags','origin',rev)
                git('sparse-checkout','init','--cone')
                git('sparse-checkout','set','app/src/main/cpp')
            else:
                git('fetch','--depth=1','--no-tags','origin',rev)
            git('checkout','-q','--detach','FETCH_HEAD')
        if git('rev-parse','HEAD')!=rev: return None
    except (sp.CalledProcessError,sp.TimeoutExpired):
        say('Source unavailable: '+repo+' @ '+rev)
        return None
    return root

def compile_group(cc, folder, work, members, helpers=(), headers=(), exports=()):
    # The root's own JNI hook prevents dlsym returning another member's hook.
    # Scope helper symbols to those the group actually imports.
    ver=work/'group.exports'
    ver.write_text('{ global: JNI_OnLoad; '+''.join(x+'; ' for x in sorted(exports))+'local: *; };\n')
    args=[*cc,'-shared','-fPIC','-O2','-ffunction-sections','-fdata-sections',
          '-Wl,--gc-sections,-z,now,-z,relro,-z,max-page-size=16384',
          '-Wl,-soname,'+GROUP,'-Wl,--version-script='+str(ver),
          '-Wl,-z,defs','-Wl,--allow-shlib-undefined',
          '-o',str(folder/GROUP),str(HERE/'link_group.c')]
    for inc in headers: args+=['-I',str(inc)]
    args+=[str(x) for x in helpers]
    args+=['-L',str(folder),'-Wl,--no-as-needed']+['-l:'+n for n in members]
    args+=['-Wl,--as-needed','-lm','-ldl']
    if 'android' in Path(cc[0]).name: args+=['-llog','-landroid']
    sp.run(args,check=True)

def units(root, gaps):
    # Use only upstream collection implementation units. No fabricated ABI,
    # empty stubs, or forwarding functions that silently return success.
    groups={n.split('_')[0] for n in gaps}
    if not groups.issubset({'ArrayList','ArrayBuffer','HashMap','HashSet','SparseArray','StringBuilder','LinkedList','RingBuffer'}):
        return [],[]
    found=[]
    for c in sorted(root.rglob('*.c')):
        if c.is_symlink() or not c.resolve().is_relative_to(root.resolve()): continue
        if c.stat().st_size>2*1024*1024: continue
        text=c.read_text(errors='replace')
        if 'JNI_OnLoad(' in text: continue
        # Require a definition, not a header declaration or a caller.
        if any(re.search(r'\b'+re.escape(n)+r'\s*\([^;{}]*\)\s*\{',text) for n in gaps):
            found.append(c)
    if not found: return [],[]
    includes=[]
    for c in found:
        for inc in (c.parent,c.parent/'include',c.parent.parent/'include',c.parent.parent,root/'include',root):
            if not inc.resolve().is_relative_to(root.resolve()): continue
            if inc.is_dir() and inc not in includes: includes.append(inc)
    return found,includes

def from_source(cc, folder, work, members, gaps):
    for repo,rev,tag in SOURCES:
        root=checkout(work,repo,rev,tag)
        if not root: continue
        candidates,headers=units(root,gaps)
        if not candidates: continue
        say('Testing '+repo+' '+rev+' '+', '.join(str(x.relative_to(root)) for x in candidates))
        try:
            compile_group(cc,folder,work,members,candidates,headers,gaps)
            if missing(closure(folder,[GROUP])): continue
        except (sp.CalledProcessError,ValueError):
            continue
        # Preserve implementation, headers and notice for this source-built component.
        source=Path('app/src/main/assets/cb6l-source')
        source.mkdir(parents=True,exist_ok=True)
        note=f'Helper source https://github.com/{repo} at {rev}\n'
        for c in candidates:
            note+=str(c.relative_to(root))+'\n'
            dest=source/c.relative_to(root)
            dest.parent.mkdir(parents=True,exist_ok=True)
            shutil.copyfile(c,dest)
        for pattern in ('*.h','LICENSE*','COPYING*','UPSTREAM.md'):
            for h in root.rglob(pattern):
                if h.is_symlink() or not h.is_file() or not h.resolve().is_relative_to(root.resolve()): continue
                if pattern=='*.h' and h.parent not in headers: continue
                dest=source/h.relative_to(root)
                dest.parent.mkdir(parents=True,exist_ok=True)
                shutil.copyfile(h,dest)
        (source/'ORIGIN.txt').write_text(note)
        say('Compiled actual collection helpers from '+repo+' @ '+rev)
        return
    raise RuntimeError('No verified native provider for '+', '.join(sorted(gaps))+
                       '. Read CB6L-link.txt. No APK was issued.')

def optional_winlator(apk,folder,work,deficit,sysroot=None):
    # If not already required by the renderer, consider the matching APK only.
    # Never import a different standalone Winlator release or the Bionic core.
    with ZipFile(apk) as z:
        if z.namelist().count(deps.ARCH+WIN)!=1: return False
        dest=work/'candidate'/WIN
        dest.parent.mkdir(exist_ok=True)
        dest.write_bytes(z.read(deps.ARCH+WIN))
        try:
            deps.resolve(z,dest.parent,roots=(WIN,))
            elf_versions.prepare_winlator(dest,sysroot,say)
            candidate=closure(dest.parent,[WIN])
            if not (deficit & candidate[WIN][1]):
                say('No needed helpers in the optional Winlator candidate')
                return False
            for lib in dest.parent.glob('*.so'):
                if (folder/lib.name).exists() and (folder/lib.name).read_bytes()!=lib.read_bytes():
                    raise ValueError('Conflicting library: '+lib.name)
            for lib in dest.parent.glob('*.so'):
                if not (folder/lib.name).exists(): shutil.copyfile(lib,folder/lib.name)
        except (ValueError,sp.CalledProcessError) as exc:
            say('Skipping optional Winlator library: '+str(exc))
            return False
    return True

def build(apk, folder, work, cc, sysroot=None):
    say('Inspecting the Vortek load group before compiling the emulator')
    members=ENTRY.copy()
    if (folder/WIN).is_file():
        # Mandatory here, so a bad copy cannot simply be omitted.
        elf_versions.prepare_winlator(folder/WIN,sysroot,say)
    files=closure(folder,members)
    for name,(need,give) in files.items():
        say(f'{name} needs={sorted(need)} supplies={sorted(give)}')
    gaps=missing(files)
    if gaps and WIN not in files and optional_winlator(apk,folder,work,gaps,sysroot):
        members.append(WIN)
        files=closure(folder,members)
        gaps=missing(files)
    if gaps:
        say('Missing in original group: '+', '.join(sorted(gaps)))
        from_source(cc,folder,work,members,gaps)
    else:
        compile_group(cc,folder,work,members)
    deps.dynamic(folder/GROUP)
    audit(folder,'pre-Gradle')

if __name__=='__main__':
    apk,folder,work,ndk=map(Path,sys.argv[1:])
    compiler=ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang'
    try:
        sysroot=compiler.parent.parent/'sysroot/usr/lib/aarch64-linux-android/31'
        if not (sysroot/'libc.so').is_file():
            raise RuntimeError('Missing API 31 AArch64 NDK stubs')
        build(apk,folder,work,[str(compiler)],sysroot)
    except Exception as exc:
        say(f'Preflight failed: {type(exc).__name__}: {str(exc)[:650]}')
        raise
    finally:
        # Retain linkage metadata for troubleshooting, even if the donor was rejected.
        if 'RUNNER_TEMP' in os.environ:
            for tag,path in [('donor',work/'candidate'/WIN),('winlator',folder/WIN),
                             ('renderer',folder/RENDER),('group',folder/GROUP)]:
                if not path.is_file():
                    continue
                with (Path(os.environ['RUNNER_TEMP'])/('CB6L-'+tag+'.txt')).open('w') as report:
                    sp.run(['readelf','-W','-d','-V','--dyn-syms',str(path)],
                           stdout=report,stderr=sp.STDOUT,check=False)
