"""Regression test for the CB6K failure. Generate ELF inputs, never execute them."""
from pathlib import Path
from tempfile import TemporaryDirectory
import struct
import subprocess
import sys

from elf_versions import Versions, validate, prepare_winlator


def generate(cc, root):
    stubs = root/'providers'
    stubs.mkdir()
    script = root/'symbols.map'
    def compile(target, source, *extra):
        subprocess.run([cc,'-fPIC','-shared','-nostdlib','-Wl,-z,defs','-Wl,-soname,'+target.name,
                        '-o',str(target),'-x','c','-',*extra],input=source,text=True,check=True)
    for name in ('first','second'):
        # Both providers use the same version tag. Import names must disambiguate.
        script.write_text('TEST_ABI { global: '+name+'; local: *; };\n')
        compile(stubs/('lib'+name+'.so'),'int '+name+'(void) { return 21; }',
                '-Wl,--version-script='+str(script))
    target = root/'libwinlator.so'
    compile(target,'extern int first(void), second(void); int ArrayBuffer_putFloat4(void) '
            '{ return first()+second(); } int ArrayList_add(void) { return first(); }',
            '-L'+str(stubs),'-lfirst','-lsecond')
    return target, stubs


def damage(clean):
    info = Versions(clean)
    if len(info.records)!=2:
        raise AssertionError('missing test provider')
    index = info.strings.index(b'ArrayBuffer_putFloat4\0')+2
    bad = bytearray(clean)
    struct.pack_into('<I',bad,info.records[0].field,index)
    struct.pack_into('<I',bad,info.records[1].aux[0].field,index)
    return bytes(bad)


def check(cc, root):
    target, stubs = generate(cc,root)
    clean = target.read_bytes()
    prepare_winlator(target,stubs,print)
    if target.read_bytes()!=clean:
        raise AssertionError('modified valid input')
    bad = damage(clean)
    target.write_bytes(bad)
    try:
        validate(target)
    except ValueError as exc:
        if 'rayBuffer_putFloat4' not in str(exc):
            raise
    else:
        raise AssertionError('missed CB6K regression')
    prepare_winlator(target,stubs,print)
    # A linker may place the same version name twice in the string table.
    # Compare semantic names and require all bytes outside the two fields to match.
    restored = target.read_bytes()
    original = Versions(clean)
    marked = bytearray(bad)
    for field in (original.records[0].field,original.records[1].aux[0].field):
        marked[field:field+4] = restored[field:field+4]
    if (restored!=marked or Versions(restored).records!=original.records or
            validate(target)!=2):
        raise AssertionError('offset repair failed to reproduce reference file')
    # An unknown version hash must fail, with no partial edits.
    broken = bytearray(bad)
    a = Versions(clean).records[0].aux[0]
    struct.pack_into('<I',broken,a.field-8,a.digest ^ 1)
    target.write_bytes(broken)
    try:
        prepare_winlator(target,stubs,lambda _: None)
    except ValueError:
        if target.read_bytes()!=broken:
            raise AssertionError('unexpected partial write')
    else:
        raise AssertionError('accepted unknown version hash')
    print('PASS ELF regression: invalid names detected, correct offsets restored, unknown version rejected')


if __name__=='__main__':
    print('Starting synthetic ELF regression using two test libraries',flush=True)
    with TemporaryDirectory() as work:
        check(sys.argv[1],Path(work))
