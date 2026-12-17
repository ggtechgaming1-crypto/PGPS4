"""Validate the runtime ELF version references used by Android's dynamic linker.

Repairs are restricted to stale string offsets in a staged copy of libwinlator.so.
Use the provider's versioned exports, not a guess based on library order. Never
remove version checks, change code, invent symbols or edit the input APK.
"""
from collections import defaultdict
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
import os
import re
import struct
import subprocess

NEEDED, STRTAB, SYMTAB, STRSZ, SYMENT = 1, 5, 6, 10, 11
VERSYM, VERNEED, VERNEEDNUM = 0x6ffffff0, 0x6ffffffe, 0x6fffffff


def elf_hash(name):
    result = 0
    for char in name:
        result = (result << 4) + char
        result ^= (result & 0xf0000000) >> 24
        result &= 0x0fffffff
    return result


@dataclass(frozen=True)
class Aux:
    index: int
    field: int
    tag: bytes
    digest: int


@dataclass(frozen=True)
class Need:
    field: int
    library: bytes
    aux: tuple


class Versions:
    def __init__(self, data):
        self.data = data
        if data[:6] != b'\x7fELF\x02\x01' or self.unpack('H',16)[0] != 3:
            raise ValueError('expected a little-endian ELF64 shared object')
        self.machine = self.unpack('H',18)[0]
        phoff, self.shoff = self.unpack('QQ',32)
        phsize, phnum, self.shsize, self.shnum = self.unpack('HHHH',54)
        if phsize != 56 or not 0 < phnum <= 1024:
            raise ValueError('invalid ELF program header layout')
        self.loads = []
        dynamic = []
        for i in range(phnum):
            kind, flags, start, vaddr, _, size, _, _ = self.unpack('IIQQQQQQ',phoff+i*phsize)
            if kind == 1:
                self.loads.append((vaddr, start, size))
            if kind == 2:
                dynamic.append((start,size))
        if len(dynamic) != 1:
            raise ValueError('expected exactly one PT_DYNAMIC')
        base, size = dynamic[0]
        if size % 16 or base + size > len(data):
            raise ValueError('bad PT_DYNAMIC bounds')
        self.dt = {}
        needed = []
        for pos in range(base,base+size,16):
            key, value = self.unpack('QQ',pos)
            if not key:
                break
            if key == NEEDED:
                needed.append(value)
            elif key in (STRTAB, STRSZ, SYMTAB, SYMENT, VERSYM, VERNEED, VERNEEDNUM):
                if key in self.dt:
                    raise ValueError('duplicate dynamic tag')
                self.dt[key] = value
        else:
            raise ValueError('unterminated PT_DYNAMIC')
        n = self.tag(STRSZ)
        off = self.offset(self.tag(STRTAB),n)
        self.strings = bytes(data[off:off+n])
        if not self.strings or self.strings[0] or self.strings[-1]:
            raise ValueError('invalid dynamic string table')
        self.needed = {self.string(i):i for i in needed}
        if b'' in self.needed:
            raise ValueError('empty DT_NEEDED name')
        if (VERNEED in self.dt) != (VERNEEDNUM in self.dt):
            raise ValueError('incomplete DT_VERNEED')
        self.records = list(self.read_needs())

    def tag(self,key):
        if key not in self.dt:
            raise ValueError(f'missing dynamic tag {key:#x}')
        return self.dt[key]

    def unpack(self,fmt,off):
        if off < 0 or off + struct.calcsize('<'+fmt) > len(self.data):
            raise ValueError('ELF structure out of bounds')
        return struct.unpack_from('<'+fmt,self.data,off)

    def offset(self,addr,n):
        offsets = {start+addr-va for va,start,size in self.loads
                   if va <= addr and addr+n <= va+size}
        if len(offsets) != 1 or next(iter(offsets))+n > len(self.data):
            raise ValueError('ELF table is outside a unique file-backed PT_LOAD')
        return next(iter(offsets))

    def string(self,index):
        if not 0 <= index < len(self.strings):
            return b''
        return self.strings[index:self.strings.index(b'\0', index)]

    def read_needs(self):
        total = self.dt.get(VERNEEDNUM,0)
        if not total:
            return
        if total > 4096:
            raise ValueError('excessive version requirement count')
        pos = self.tag(VERNEED)
        occupied, seen = set(), set()
        def record(addr):
            off = self.offset(addr,16)
            words = set(range(off,off+16,4))
            if off % 4 or occupied & words:
                raise ValueError('overlapping or unaligned verneed records')
            occupied.update(words)
            return off
        for i in range(total):
            off = record(pos)
            version, count, name, aux, nxt = self.unpack('HHIII',off)
            if version != 1 or not count or bool(nxt) != (i+1 < total):
                raise ValueError('invalid version requirement chain')
            ap = pos+aux
            items = []
            for j in range(count):
                a = record(ap)
                digest, _, index, tag, step = self.unpack('IHHII',a)
                index &= 0x7fff
                if index < 2 or index in seen or bool(step) != (j+1 < count):
                    raise ValueError('invalid Vernaux index or chain')
                seen.add(index)
                items.append(Aux(index, a+8, self.string(tag), digest))
                ap += step
            yield Need(off+4,self.string(name),tuple(items))
            pos += nxt

    def errors(self):
        for i,entry in enumerate(self.records):
            if entry.library not in self.needed:
                yield f'verneed[{i}] {entry.library[:90]!r} absent from DT_NEEDED'
            for a in entry.aux:
                if not a.tag or elf_hash(a.tag) != a.digest:
                    yield f'verneed[{i}] version {a.index} {a.tag[:70]!r} mismatches hash {a.digest:#x}'

    def section(self,kind,addr):
        if self.shsize != 64:
            raise ValueError('need section headers for verified offset recovery')
        for n in range(self.shnum):
            _, typ, flags, va, off, size, _, _, _, entsize = self.unpack(
                'IIQQQQIIQQ',self.shoff + n*self.shsize)
            if typ == kind and va == addr and size and off == self.offset(va,size) and flags & 2 and not flags & 4:
                return off, size, entsize
        raise ValueError(f'no matching allocated section of type {kind:#x}')

    def imports(self):
        # Do not ask readelf to decode a corrupt version name. Use original
        # st_name and the numeric DT_VERSYM entry for each undefined symbol.
        start, length, width = self.section(11,self.tag(SYMTAB))
        if width != 24 or self.tag(SYMENT) != 24 or length % width:
            raise ValueError('unexpected dynamic symbol size')
        count = length//width
        vers = self.offset(self.tag(VERSYM),2*count)
        grouped = defaultdict(set)
        for i in range(count):
            name, info, _, shndx = self.unpack('IBBH',start+i*width)
            idx = self.unpack('H',vers+2*i)[0] & 0x7fff
            if not shndx and idx > 1 and info >> 4 in (1,2):
                sym = self.string(name)
                if not sym:
                    raise ValueError('missing versioned symbol name')
                grouped[idx].add(sym)
        return grouped


def catalog(folder,sysroot,names,machine):
    # Only direct NEEDED dependencies in this build can own a version.
    result = {}
    for name in names:
        if not re.fullmatch(rb'lib[-+a-zA-Z0-9_.]+\.so(?:\.\d+)*',name):
            raise ValueError(f'invalid dependency name {name!r}')
        filename = name.decode()
        path = folder/filename
        if not path.is_file() and sysroot is not None:
            path = sysroot/filename
        if not path.is_file():
            raise ValueError(f'no matching dependency or NDK stub for {filename}')
        with path.open('rb') as f:
            header = f.read(20)
        if header[:6] != b'\x7fELF\x02\x01' or header[18:20] != struct.pack('<H',machine):
            raise ValueError('wrong architecture for '+filename)
        rows = subprocess.check_output(['readelf','-W','--dyn-syms',str(path)],
                                       env={**os.environ,'LC_ALL':'C'}).splitlines()
        versions = defaultdict(set)
        for row in rows:
            fields = row.split()
            if len(fields)<8 or fields[4] not in (b'GLOBAL',b'WEAK'):
                continue
            if fields[5] not in (b'DEFAULT',b'PROTECTED') or fields[6] in (b'UND',b'ABS'):
                continue
            sym, _, version = fields[7].partition(b'@')
            if sym and version:
                versions[version.lstrip(b'@')].add(sym)
        result[name] = versions
    return result


def recover(info,folder,sysroot,log):
    start, size, _ = info.section(0x6ffffffe, info.tag(VERNEED))
    imports = info.imports()
    providers = catalog(folder,sysroot,info.needed,info.machine)
    changes = {}
    for i,record in enumerate(info.records):
        matches = []
        for name,versions in providers.items():
            tags = []
            for a in record.aux:
                symbols = imports.get(a.index)
                choices = [tag for tag,exported in versions.items()
                           if symbols and elf_hash(tag) == a.digest and symbols <= exported]
                if len(choices) != 1:
                    break
                tags.append(choices[0])
            else:
                matches.append((name,tags))
        if len(matches) != 1:
            for a in record.aux:
                symbols = sorted(imports.get(a.index,()))
                log(f'verneed[{i}] index={a.index} digest={a.digest:#x} imports={len(symbols)} sample={symbols[:10]!r}')
            raise ValueError(f'verneed[{i}] no unique proven provider: {matches!r}')
        name, tags = matches[0]
        if record.library != name:
            if record.library in info.needed:
                raise ValueError('inconsistent existing direct dependency, refusing to redirect')
            changes[record.field] = info.needed[name]
        for a,tag in zip(record.aux,tags):
            if a.tag != tag:
                pos = info.strings.find(tag+b'\0')
                if pos < 1:
                    raise ValueError(f'no original version string for {tag!r}')
                changes[a.field] = pos
        log(f'verneed[{i}] {record.library[:90]!r} -> {name!r} versions={tags!r} (matched version hashes and imports)')
    output = bytearray(info.data)
    for field, value in changes.items():
        if not start <= field <= start+size-4:
            raise ValueError('offset correction outside .gnu.version_r')
        struct.pack_into('<I',output,field,value)
    check = Versions(output)
    if (not changes or check.needed != info.needed or check.strings != info.strings or
            check.imports() != imports or list(check.errors())):
        raise ValueError('version check after correction failed')
    return bytes(output),len(changes)


def validate(path):
    info = Versions(path.read_bytes())
    issues = list(info.errors())
    if issues:
        raise ValueError(path.name+' '+', '.join(issues[:5]))
    return len(info.records)


def prepare_winlator(path,sysroot,log):
    if path.name != 'libwinlator.so' or path.is_symlink():
        raise ValueError('expected a staged libwinlator.so')
    data = path.read_bytes()
    info = Versions(data)
    issues = list(info.errors())
    log(f'{path.name} sha256={sha256(data).hexdigest()} DT_NEEDED={list(info.needed)!r}')
    if not issues:
        log('Original version references valid. Kept unchanged.')
        return
    log('Detected malformed version references: '+', '.join(issues[:6]))
    result, count = recover(info,path.parent,sysroot,log)
    temp = path.with_suffix('.verified')
    temp.write_bytes(result)
    validate(temp)
    temp.replace(path)
    log(f'Corrected {count} string offsets only in .gnu.version_r. sha256={sha256(result).hexdigest()}')
