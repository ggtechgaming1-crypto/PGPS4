#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>
#include <errno.h>
#include <zlib.h>
#include <algorithm>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

struct SelfSeg {
    uint64_t flags;
    uint64_t fileOffset;
    uint64_t compSize;
    uint64_t uncompSize;
    bool isEncrypted() const { return (flags & 0x2ULL) != 0ULL; }
    bool isCompressed() const { return (flags & 0x8ULL) != 0ULL; }
    bool hasBlocks() const { return (flags & 0x800ULL) != 0ULL; }
    int phdrIdx() const { return static_cast<int>((flags >> 20) & 0xFFFULL); }
};

struct ElfPhdr {
    int index;
    uint32_t type;
    uint32_t flags;
    uint64_t offset;
    uint64_t vaddr;
    uint64_t filesz;
    uint64_t memsz;
};

static uint16_t rdU16(const uint8_t* p, size_t off) {
    return static_cast<uint16_t>(p[off]) | (static_cast<uint16_t>(p[off + 1]) << 8);
}

static uint32_t rdU32(const uint8_t* p, size_t off) {
    return static_cast<uint32_t>(p[off]) |
           (static_cast<uint32_t>(p[off + 1]) << 8) |
           (static_cast<uint32_t>(p[off + 2]) << 16) |
           (static_cast<uint32_t>(p[off + 3]) << 24);
}

static uint64_t rdU64(const uint8_t* p, size_t off) {
    return static_cast<uint64_t>(rdU32(p, off)) |
           (static_cast<uint64_t>(rdU32(p, off + 4)) << 32);
}

static bool inflateZlibBuf(const std::vector<uint8_t>& in, std::vector<uint8_t>& out, size_t expectedOut) {
    if (in.empty()) return false;
    z_stream zs{};
    if (inflateInit(&zs) != Z_OK) return false;
    zs.next_in = const_cast<Bytef*>(in.data());
    zs.avail_in = static_cast<uInt>(in.size());

    size_t maxCap = std::min<size_t>(std::max<size_t>(expectedOut, in.size() * 2), 64ULL * 1024ULL * 1024ULL);
    out.resize(maxCap);
    zs.next_out = out.data();
    zs.avail_out = static_cast<uInt>(out.size());

    int ret = inflate(&zs, Z_FINISH);
    size_t produced = static_cast<size_t>(zs.total_out);
    inflateEnd(&zs);

    if (ret != Z_STREAM_END && produced == 0) {
        out.clear();
        return false;
    }
    out.resize(produced);
    return true;
}

static bool readPhdrPayload(
    FILE* fp,
    uint64_t fileSize,
    bool isSelf,
    const std::vector<SelfSeg>& selfSegs,
    const ElfPhdr& ph,
    std::vector<uint8_t>& outBuf
) {
    outBuf.clear();
    const uint64_t kMaxSegRead = 64ULL * 1024ULL * 1024ULL;
    if (isSelf) {
        const SelfSeg* seg = nullptr;
        for (const auto& s : selfSegs) {
            if (s.hasBlocks() && s.phdrIdx() == ph.index) { seg = &s; break; }
        }
        if (!seg) {
            for (const auto& s : selfSegs) {
                if (s.phdrIdx() == ph.index && s.compSize > 0) { seg = &s; break; }
            }
        }
        if (!seg || seg->isEncrypted() || seg->fileOffset == 0 || seg->compSize == 0 || seg->fileOffset >= fileSize) {
            return false;
        }
        uint64_t toRead = std::min<uint64_t>({seg->compSize, fileSize - seg->fileOffset, kMaxSegRead});
        std::vector<uint8_t> raw(static_cast<size_t>(toRead));
        std::fseek(fp, static_cast<long>(seg->fileOffset), SEEK_SET);
        size_t got = std::fread(raw.data(), 1, raw.size(), fp);
        raw.resize(got);
        if (raw.empty()) return false;
        if (seg->isCompressed()) {
            return inflateZlibBuf(raw, outBuf, static_cast<size_t>(seg->uncompSize));
        }
        outBuf.swap(raw);
        return true;
    } else {
        if (ph.offset == 0 || ph.filesz == 0 || ph.offset >= fileSize) return false;
        uint64_t toRead = std::min<uint64_t>({ph.filesz, fileSize - ph.offset, kMaxSegRead});
        outBuf.resize(static_cast<size_t>(toRead));
        std::fseek(fp, static_cast<long>(ph.offset), SEEK_SET);
        size_t got = std::fread(outBuf.data(), 1, outBuf.size(), fp);
        outBuf.resize(got);
        return !outBuf.empty();
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeLoadFselfFull(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jPath
) {
    if (jPath == nullptr) return env->NewStringUTF("FSELF-Loader:PathNull");
    const char* path = env->GetStringUTFChars(jPath, nullptr);
    if (!path) return env->NewStringUTF("FSELF-Loader:PathOOM");

    FILE* fp = std::fopen(path, "rb");
    if (!fp) {
        std::string err = "FSELF-Loader:OpenFailed(e:" + std::to_string(errno) + ")";
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF(err.c_str());
    }

    std::fseek(fp, 0, SEEK_END);
    long fsLong = std::ftell(fp);
    std::fseek(fp, 0, SEEK_SET);
    uint64_t fileSize = (fsLong > 0) ? static_cast<uint64_t>(fsLong) : 0ULL;

    size_t hdrRead = static_cast<size_t>(std::min<uint64_t>(fileSize, 65536ULL));
    std::vector<uint8_t> hdr(hdrRead);
    size_t got = (hdrRead > 0) ? std::fread(hdr.data(), 1, hdrRead, fp) : 0;
    hdr.resize(got);

    if (got < 64) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("FSELF-Loader:FileTooShort");
    }

    bool isSelf = (hdr[0] == 0x4F && hdr[1] == 0x15 && hdr[2] == 0x3D && hdr[3] == 0x1D);
    std::vector<SelfSeg> selfSegs;
    size_t elfOff = SIZE_MAX;

    if (isSelf) {
        uint16_t nSegs = rdU16(hdr.data(), 0x18);
        uint16_t safeSegs = std::min<uint16_t>(nSegs, 128);
        for (uint16_t i = 0; i < safeSegs; ++i) {
            size_t pos = 0x20U + static_cast<size_t>(i) * 0x20U;
            if (pos + 0x20U > got) break;
            selfSegs.push_back(SelfSeg{
                rdU64(hdr.data(), pos),
                rdU64(hdr.data(), pos + 8),
                rdU64(hdr.data(), pos + 16),
                rdU64(hdr.data(), pos + 24)
            });
        }
        size_t guess = 0x20U + static_cast<size_t>(nSegs) * 0x20U;
        if (guess + 64 <= got && hdr[guess] == 0x7F && hdr[guess + 1] == 'E' && hdr[guess + 2] == 'L' && hdr[guess + 3] == 'F') {
            elfOff = guess;
        } else {
            for (size_t i = 0x20; i + 64 <= got; i += 4) {
                if (hdr[i] == 0x7F && hdr[i + 1] == 'E' && hdr[i + 2] == 'L' && hdr[i + 3] == 'F') {
                    elfOff = i;
                    break;
                }
            }
        }
    } else if (hdr[0] == 0x7F && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F') {
        elfOff = 0;
    }

    if (elfOff == SIZE_MAX || elfOff + 64 > got || hdr[elfOff + 4] != 2) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("FSELF-Loader:NotElf64OrSelf");
    }

    uint64_t eEntry = rdU64(hdr.data(), elfOff + 24);
    uint64_t ePhoff = rdU64(hdr.data(), elfOff + 32);
    uint16_t ePhent = rdU16(hdr.data(), elfOff + 54);
    uint16_t ePhnum = rdU16(hdr.data(), elfOff + 56);

    std::vector<ElfPhdr> phdrs;
    uint64_t minVa = UINT64_MAX;
    uint64_t maxVa = 0;
    const ElfPhdr* dynPh = nullptr;
    const ElfPhdr* dynlibPh = nullptr;

    if (ePhent >= 56 && ePhoff < got) {
        uint16_t cnt = std::min<uint16_t>(ePhnum, 64);
        phdrs.reserve(cnt);
        for (uint16_t i = 0; i < cnt; ++i) {
            size_t pos = elfOff + static_cast<size_t>(ePhoff) + static_cast<size_t>(i) * ePhent;
            if (pos + 56 > got) break;
            ElfPhdr ph{};
            ph.index = static_cast<int>(i);
            ph.type = rdU32(hdr.data(), pos);
            ph.flags = rdU32(hdr.data(), pos + 4);
            ph.offset = rdU64(hdr.data(), pos + 8);
            ph.vaddr = rdU64(hdr.data(), pos + 16);
            ph.filesz = rdU64(hdr.data(), pos + 32);
            ph.memsz = rdU64(hdr.data(), pos + 40);
            phdrs.push_back(ph);
            if (ph.type == 1U && ph.memsz > 0) {
                if (ph.vaddr < minVa) minVa = ph.vaddr;
                if (ph.vaddr + ph.memsz > maxVa) maxVa = ph.vaddr + ph.memsz;
            }
        }
        for (const auto& ph : phdrs) {
            if (ph.type == 2U) dynPh = &ph;
            if (ph.type == 0x61000000U) dynlibPh = &ph;
        }
    }

    if (minVa == UINT64_MAX || maxVa <= minVa) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("FSELF-Loader:NoPtLoad");
    }

    long ps = sysconf(_SC_PAGESIZE);
    uint64_t pageSize = (ps > 0) ? static_cast<uint64_t>(ps) : 4096ULL;
    uint64_t baseVa = minVa & ~(pageSize - 1ULL);
    uint64_t endVa = (maxVa + pageSize - 1ULL) & ~(pageSize - 1ULL);
    uint64_t span = endVa - baseVa;

    if (span > 512ULL * 1024ULL * 1024ULL) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("FSELF-Loader:SpanOver512MB");
    }

    void* arena = mmap(nullptr, static_cast<size_t>(span), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena == MAP_FAILED) {
        std::string err = "FSELF-Loader:MmapFailed(e:" + std::to_string(errno) + ")";
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF(err.c_str());
    }

    int loadTotal = 0;
    int loadMapped = 0;
    int rxOk = 0;
    uint64_t bytesLoaded = 0;

    for (const auto& ph : phdrs) {
        if (ph.type != 1U || ph.memsz == 0) continue;
        loadTotal++;
        uint64_t rel = ph.vaddr - baseVa;
        std::vector<uint8_t> payload;
        if (readPhdrPayload(fp, fileSize, isSelf, selfSegs, ph, payload)) {
            uint64_t copyLen = std::min<uint64_t>({payload.size(), ph.memsz, span - rel});
            if (copyLen > 0) {
                std::memcpy(static_cast<uint8_t*>(arena) + rel, payload.data(), static_cast<size_t>(copyLen));
                bytesLoaded += copyLen;
                loadMapped++;
            }
        }
    }

    // Read real x86_64 machine code bytes at entry point BEFORE mprotect
    std::string entryBytesHex = "OOB";
    if (eEntry >= baseVa && (eEntry - baseVa) + 12ULL <= span) {
        const uint8_t* ep = static_cast<const uint8_t*>(arena) + (eEntry - baseVa);
        char hexBuf[64];
        std::snprintf(
            hexBuf,
            sizeof(hexBuf),
            "%02X %02X %02X %02X %02X %02X %02X %02X %02X %02X %02X %02X",
            ep[0], ep[1], ep[2], ep[3], ep[4], ep[5],
            ep[6], ep[7], ep[8], ep[9], ep[10], ep[11]
        );
        entryBytesHex = hexBuf;
    }

    // Parse PT_DYNAMIC (from SELF block, mapped PT_LOAD arena, or PT_SCE_DYNLIBDATA)
    std::vector<uint8_t> dynBytes;
    if (dynPh != nullptr) {
        if (!readPhdrPayload(fp, fileSize, isSelf, selfSegs, *dynPh, dynBytes)) {
            if (dynPh->vaddr >= baseVa && dynPh->filesz >= 16 && (dynPh->vaddr - baseVa) + dynPh->filesz <= span) {
                dynBytes.resize(static_cast<size_t>(std::min<uint64_t>(dynPh->filesz, 65536ULL)));
                std::memcpy(dynBytes.data(), static_cast<uint8_t*>(arena) + (dynPh->vaddr - baseVa), dynBytes.size());
            } else if (dynlibPh != nullptr && dynPh->offset >= dynlibPh->offset) {
                std::vector<uint8_t> dlBuf;
                if (readPhdrPayload(fp, fileSize, isSelf, selfSegs, *dynlibPh, dlBuf)) {
                    uint64_t relOff = dynPh->offset - dynlibPh->offset;
                    if (relOff + 16 <= dlBuf.size()) {
                        size_t len = static_cast<size_t>(std::min<uint64_t>({dynPh->filesz, dlBuf.size() - relOff, 65536ULL}));
                        dynBytes.assign(dlBuf.begin() + static_cast<ptrdiff_t>(relOff), dlBuf.begin() + static_cast<ptrdiff_t>(relOff + len));
                    }
                }
            }
        }
    }

    int dynTags = 0;
    int neededMods = 0;
    int importLibs = 0;
    uint64_t pltRelSz = 0;
    uint64_t relaSz = 0;
    uint64_t symtabSz = 0;

    for (size_t off = 0; off + 16 <= dynBytes.size(); off += 16) {
        uint64_t tag = rdU64(dynBytes.data(), off);
        uint64_t val = rdU64(dynBytes.data(), off + 8);
        if (tag == 0ULL) break;
        dynTags++;
        if (tag == 1ULL || tag == 0x6100000FULL) neededMods++;
        else if (tag == 0x61000015ULL) importLibs++;
        else if (tag == 2ULL || tag == 0x6100002DULL) pltRelSz = val;
        else if (tag == 8ULL || tag == 0x61000031ULL) relaSz = val;
        else if (tag == 0x6100003FULL) symtabSz = val;
    }

    // Apply R-X protection to executable PT_LOAD segments
    for (const auto& ph : phdrs) {
        if (ph.type != 1U || ph.memsz == 0 || (ph.flags & 0x1U) == 0) continue;
        uint64_t rel = ph.vaddr - baseVa;
        uint64_t sStart = rel & ~(pageSize - 1ULL);
        uint64_t sEnd = (rel + ph.memsz + pageSize - 1ULL) & ~(pageSize - 1ULL);
        if (sEnd <= span && mprotect(static_cast<uint8_t*>(arena) + sStart, static_cast<size_t>(sEnd - sStart), PROT_READ | PROT_EXEC) == 0) {
            rxOk++;
        }
    }

    munmap(arena, static_cast<size_t>(span));
    std::fclose(fp);
    env->ReleaseStringUTFChars(jPath, path);

    char out[512];
    std::snprintf(
        out,
        sizeof(out),
        "FSELF-Full:OK | Mapped:%d/%d PT_LOAD (%.2f/%.2fMB, RX:%d)\n"
        "x86_64 @0x%llX: [%s]\n"
        "Dyn:%d | Mods:%d Libs:%d | PLT-Slots:%llu | Rela:%llu | Syms:%llu",
        loadMapped,
        loadTotal,
        static_cast<double>(bytesLoaded) / (1024.0 * 1024.0),
        static_cast<double>(span) / (1024.0 * 1024.0),
        rxOk,
        static_cast<unsigned long long>(eEntry),
        entryBytesHex.c_str(),
        dynTags,
        neededMods,
        importLibs,
        static_cast<unsigned long long>(pltRelSz / 24ULL),
        static_cast<unsigned long long>(relaSz / 24ULL),
        static_cast<unsigned long long>(symtabSz / 24ULL)
    );
    return env->NewStringUTF(out);
}
