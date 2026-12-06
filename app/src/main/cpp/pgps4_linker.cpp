#include "pgps4_runtime_core.h"

#include <sys/mman.h>
#include <unistd.h>
#include <errno.h>
#include <zlib.h>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <deque>

namespace pgps4 {

static std::mutex gLogMutex;
static std::deque<std::string> gRuntimeLogs;

void appendRuntimeLog(const std::string& line) {
    std::lock_guard<std::mutex> lock(gLogMutex);
    gRuntimeLogs.push_back(line);
    if (gRuntimeLogs.size() > 300) {
        gRuntimeLogs.pop_front();
    }
}

std::string getRuntimeLogTail(size_t maxChars) {
    std::lock_guard<std::mutex> lock(gLogMutex);
    std::string out;
    for (const auto& l : gRuntimeLogs) {
        out += l;
        out += "\n";
    }
    if (out.size() > maxChars) {
        return out.substr(out.size() - maxChars);
    }
    return out.empty() ? "Runtime log empty." : out;
}

void clearRuntimeLog() {
    std::lock_guard<std::mutex> lock(gLogMutex);
    gRuntimeLogs.clear();
}

// Synthetic HLE trampoline address space marker for x86_64 PLT/GOT binding
uint64_t getHleTrampolineAddress(uint32_t slotIndex) {
    return 0x7FFF00000000ULL + (static_cast<uint64_t>(slotIndex) * 16ULL);
}

// Core Orbis NID -> PS4 HLE API dictionary (Kernel, CRT0, Libc, VideoOut, GNM, Pad, Audio, Sysmodule)
std::string lookupKnownOrbisNid(const std::string& nid) {
    static const std::unordered_map<std::string, std::string> kNidMap = {
        // libkernel / CRT0 / Memory / Threading
        {"QvsKzerrL6U", "sceKernelUsleep"},
        {"4J2s9ABbh58", "sceKernelGetProcessTime"},
        {"rTXw65TTwhA", "sceKernelAllocateDirectMemory"},
        {"L-Q3LEjIbgA", "sceKernelMapDirectMemory"},
        {"B+vc2AO2Zrc", "sceKernelReleaseDirectMemory"},
        {"pO96ACdYTOY", "sceKernelGetDirectMemorySize"},
        {"mL8NDH86iQI", "sceKernelMapNamedFlexibleMemory"},
        {"wzvqT4UqKX8", "sceKernelLoadStartModule"},
        {"D0OdFMjp46I", "sceKernelCreateEqueue"},
        {"fzyMKs9ft08", "sceKernelWaitEqueue"},
        {"OxhIB8V-Eus", "scePthreadCreate"},
        {"2Of0f+3mhhE", "scePthreadMutexInit"},
        {"ltCfaGr2JGE", "scePthreadMutexLock"},
        {"9UK1v1uxL+A", "scePthreadMutexUnlock"},
        {"2Tb92quprl0", "scePthreadCondInit"},
        {"Op8TBGY5KHg", "scePthreadCondWait"},
        {"k+17y168c4I", "scePthreadAttrInit"},
        {"14bOACANTBo", "scePthreadOnce"},
        {"3k+-+530d38", "sceKernelGetCompiledSdkVersion"},
        {"+g+O-g-p-gI", "sceKernelIsNeoMode"},
        {"WB66evu8BOU", "sceKernelGetModuleInfoFromAddr"},
        {"1G3lF1Gg1k8", "sceKernelOpen"},
        {"+rOH1PrSDbg", "sceKernelRead"},
        {"4wS-2-1-2-3", "sceKernelClose"},
        {"k+AXqu2-eBc", "sceKernelStat"},
        {"2-mG7H8+J4Y", "sceFiosInitialize"},
        // libSceVideoOut & libSceGnmDriver
        {"Up36PTk687E", "sceVideoOutOpen"},
        {"w3BY+tAEiQY", "sceVideoOutRegisterBuffers"},
        {"U46GkNVQArY", "sceVideoOutSubmitFlip"},
        {"j6RaAUlaLv0", "sceVideoOutWaitVblank"},
        {"i6-sR91Wt-4", "sceVideoOutSetFlipRate"},
        {"zwY0YV91TTI", "sceGnmSubmitCommandBuffers"},
        {"xbxNatawoG8", "sceGnmSubmitAndFlipCommandBuffers"},
        {"GG6441Z+m3Y", "sceGnmDrawIndex"},
        {"b0xyllnVY-I", "sceGnmWaitUntilSafeForRendering"},
        {"t-8-8-8-8-8", "sceGnmSubmitDone"},
        // libScePad & libSceAudioOut
        {"hv1luiJrqQM", "scePadInit"},
        {"YndgXqQVV7c", "scePadOpen"},
        {"YMyLXq515mQ", "scePadReadState"},
        {"Jfjubd+t+rI", "sceAudioOutInit"},
        {"ekNvsT22rsY", "sceAudioOutOpen"},
        {"QOQtbeDqsT4", "sceAudioOutOutput"},
        // System / User / SaveData / Net
        {"g8cM39EUZ6o", "sceSysmoduleLoadModule"},
        {"j3YMu0Q+t5c", "sceUserServiceInitialize"},
        {"y6EY3kt91sY", "sceUserServiceGetInitialUser"},
        {"Vo5V8KAwCmk", "sceSystemServiceHideSplashScreen"},
        {"32HQAQdwM2o", "sceSaveDataInitialize3"},
        {"0z45WHil+LI", "sceSaveDataMount2"},
        {"Nlev7Lg8k3A", "sceNetInit"},
        {"0Tf-81hF5A4", "sceNpCheckCallback"},
        // Libc / C++ runtime
        {"Q3VBxCXhUHs", "__cxa_atexit"},
        {"tsvEmnenz48", "__cxa_atexit"},
        {"8zsu04XNsZ4", "malloc"},
        {"gQX+4GDQjpM", "malloc"},
        {"bzQExy189ZI", "_init_env"},
        {"8G2LB+A3rzg", "atexit"},
        {"ZtjspkJQ+vw", "_Locksyslock"},
        {"tIhsqj0qsFE", "free"},
        {"Q3VBxCXhUH0", "memset"},
        {"Q3VBxCXhUH1", "memcpy"}
    };
    auto it = kNidMap.find(nid);
    if (it != kNidMap.end()) return it->second;
    return "";
}

struct LocalSelfSeg {
    uint64_t flags;
    uint64_t fileOffset;
    uint64_t compSize;
    uint64_t uncompSize;
    bool isEncrypted() const { return (flags & 0x2ULL) != 0ULL; }
    bool isCompressed() const { return (flags & 0x8ULL) != 0ULL; }
    bool hasBlocks() const { return (flags & 0x800ULL) != 0ULL; }
    int phdrIdx() const { return static_cast<int>((flags >> 20) & 0xFFFULL); }
};

struct LocalPhdr {
    int index;
    uint32_t type;
    uint32_t flags;
    uint64_t offset;
    uint64_t vaddr;
    uint64_t paddr;
    uint64_t filesz;
    uint64_t memsz;
    uint64_t align;
};

static uint16_t rd16(const uint8_t* p, size_t off) {
    return static_cast<uint16_t>(p[off]) | (static_cast<uint16_t>(p[off + 1]) << 8);
}

static uint32_t rd32(const uint8_t* p, size_t off) {
    return static_cast<uint32_t>(p[off]) |
           (static_cast<uint32_t>(p[off + 1]) << 8) |
           (static_cast<uint32_t>(p[off + 2]) << 16) |
           (static_cast<uint32_t>(p[off + 3]) << 24);
}

static uint64_t rd64(const uint8_t* p, size_t off) {
    return static_cast<uint64_t>(rd32(p, off)) |
           (static_cast<uint64_t>(rd32(p, off + 4)) << 32);
}

static void wr64(uint8_t* p, size_t off, uint64_t val) {
    std::memcpy(p + off, &val, sizeof(uint64_t));
}

static bool inflateSegment(const std::vector<uint8_t>& in, std::vector<uint8_t>& out, size_t expectedOut) {
    if (in.empty()) return false;
    z_stream zs{};
    if (inflateInit(&zs) != Z_OK) return false;
    zs.next_in = const_cast<Bytef*>(in.data());
    zs.avail_in = static_cast<uInt>(in.size());

    size_t cap = std::min<size_t>(std::max<size_t>(expectedOut, in.size() * 2), 96ULL * 1024ULL * 1024ULL);
    out.resize(cap);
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

static bool readPhdrBytes(
    FILE* fp,
    uint64_t fileSize,
    bool isSelf,
    const std::vector<LocalSelfSeg>& selfSegs,
    const LocalPhdr& ph,
    std::vector<uint8_t>& outBuf
) {
    outBuf.clear();
    const uint64_t kMaxBytes = 96ULL * 1024ULL * 1024ULL;
    if (isSelf) {
        const LocalSelfSeg* seg = nullptr;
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
        uint64_t toRead = std::min<uint64_t>({seg->compSize, fileSize - seg->fileOffset, kMaxBytes});
        std::vector<uint8_t> raw(static_cast<size_t>(toRead));
        std::fseek(fp, static_cast<long>(seg->fileOffset), SEEK_SET);
        size_t got = std::fread(raw.data(), 1, raw.size(), fp);
        raw.resize(got);
        if (raw.empty()) return false;
        if (seg->isCompressed()) return inflateSegment(raw, outBuf, static_cast<size_t>(seg->uncompSize));
        outBuf.swap(raw);
        return true;
    } else {
        if (ph.offset == 0 || ph.filesz == 0 || ph.offset >= fileSize) return false;
        uint64_t toRead = std::min<uint64_t>({ph.filesz, fileSize - ph.offset, kMaxBytes});
        outBuf.resize(static_cast<size_t>(toRead));
        std::fseek(fp, static_cast<long>(ph.offset), SEEK_SET);
        size_t got = std::fread(outBuf.data(), 1, outBuf.size(), fp);
        outBuf.resize(got);
        return !outBuf.empty();
    }
}

static std::string readCStringSafe(const std::vector<uint8_t>& blob, uint64_t baseOff, uint64_t strOff) {
    uint64_t pos = baseOff + strOff;
    if (pos >= blob.size()) return "";
    size_t end = static_cast<size_t>(pos);
    size_t limit = std::min<size_t>(blob.size(), static_cast<size_t>(pos) + 128U);
    while (end < limit && blob[end] != 0) ++end;
    return std::string(reinterpret_cast<const char*>(blob.data() + pos), end - static_cast<size_t>(pos));
}

void unloadGuestModule(LoadedGuestModule& mod) {
    if (mod.arenaBase != nullptr && mod.arenaSize > 0) {
        munmap(mod.arenaBase, static_cast<size_t>(mod.arenaSize));
    }
    mod = LoadedGuestModule{};
}

bool loadAndLinkGuestFself(
    const std::string& ebootPath,
    const std::string& sessionDir,
    LoadedGuestModule& outMod,
    std::string& outError
) {
    unloadGuestModule(outMod);
    outMod.ebootPath = ebootPath;
    size_t slash = ebootPath.find_last_of('/');
    outMod.gameDir = (slash != std::string::npos) ? ebootPath.substr(0, slash) : "";

    FILE* fp = std::fopen(ebootPath.c_str(), "rb");
    if (!fp) {
        outError = "Cannot open eboot.bin (errno=" + std::to_string(errno) + ")";
        return false;
    }

    std::fseek(fp, 0, SEEK_END);
    long fs = std::ftell(fp);
    std::fseek(fp, 0, SEEK_SET);
    uint64_t fileSize = (fs > 0) ? static_cast<uint64_t>(fs) : 0ULL;

    size_t hdrRead = static_cast<size_t>(std::min<uint64_t>(fileSize, 65536ULL));
    std::vector<uint8_t> hdr(hdrRead);
    size_t got = (hdrRead > 0) ? std::fread(hdr.data(), 1, hdrRead, fp) : 0;
    hdr.resize(got);
    if (got < 64) {
        std::fclose(fp);
        outError = "Binary header too short";
        return false;
    }

    bool isSelf = (hdr[0] == 0x4F && hdr[1] == 0x15 && hdr[2] == 0x3D && hdr[3] == 0x1D);
    std::vector<LocalSelfSeg> selfSegs;
    size_t elfOff = SIZE_MAX;

    if (isSelf) {
        uint16_t nSegs = rd16(hdr.data(), 0x18);
        uint16_t safeSegs = std::min<uint16_t>(nSegs, 128);
        for (uint16_t i = 0; i < safeSegs; ++i) {
            size_t pos = 0x20U + static_cast<size_t>(i) * 0x20U;
            if (pos + 0x20U > got) break;
            selfSegs.push_back(LocalSelfSeg{
                rd64(hdr.data(), pos),
                rd64(hdr.data(), pos + 8),
                rd64(hdr.data(), pos + 16),
                rd64(hdr.data(), pos + 24)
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
        outError = "Not a valid PS4 FSELF or ELF64";
        return false;
    }

    outMod.entryVaddr = rd64(hdr.data(), elfOff + 24);
    uint64_t ePhoff = rd64(hdr.data(), elfOff + 32);
    uint16_t ePhent = rd16(hdr.data(), elfOff + 54);
    uint16_t ePhnum = rd16(hdr.data(), elfOff + 56);

    std::vector<LocalPhdr> phdrs;
    uint64_t minVa = UINT64_MAX;
    uint64_t maxVa = 0;
    const LocalPhdr* dynPh = nullptr;
    const LocalPhdr* dynlibPh = nullptr;

    if (ePhent >= 56 && ePhoff < got) {
        uint16_t cnt = std::min<uint16_t>(ePhnum, 64);
        phdrs.reserve(cnt);
        for (uint16_t i = 0; i < cnt; ++i) {
            size_t pos = elfOff + static_cast<size_t>(ePhoff) + static_cast<size_t>(i) * ePhent;
            if (pos + 56 > got) break;
            LocalPhdr ph{};
            ph.index = static_cast<int>(i);
            ph.type = rd32(hdr.data(), pos);
            ph.flags = rd32(hdr.data(), pos + 4);
            ph.offset = rd64(hdr.data(), pos + 8);
            ph.vaddr = rd64(hdr.data(), pos + 16);
            ph.paddr = rd64(hdr.data(), pos + 24);
            ph.filesz = rd64(hdr.data(), pos + 32);
            ph.memsz = rd64(hdr.data(), pos + 40);
            ph.align = rd64(hdr.data(), pos + 48);
            phdrs.push_back(ph);

            if (ph.type == 1U && ph.memsz > 0) {
                if (ph.vaddr < minVa) minVa = ph.vaddr;
                if (ph.vaddr + ph.memsz > maxVa) maxVa = ph.vaddr + ph.memsz;
            } else if (ph.type == 7U) {
                outMod.tlsVaddr = ph.vaddr;
                outMod.tlsFileSize = ph.filesz;
                outMod.tlsMemSize = ph.memsz;
            } else if (ph.type == 0x61000001U) {
                outMod.procParamVaddr = ph.vaddr;
            }
        }
        for (const auto& ph : phdrs) {
            if (ph.type == 2U) dynPh = &ph;
            if (ph.type == 0x61000000U) dynlibPh = &ph;
        }
    }

    if (minVa == UINT64_MAX || maxVa <= minVa) {
        std::fclose(fp);
        outError = "No PT_LOAD segments found";
        return false;
    }

    long ps = sysconf(_SC_PAGESIZE);
    uint64_t pageSize = (ps > 0) ? static_cast<uint64_t>(ps) : 4096ULL;
    uint64_t baseVa = minVa & ~(pageSize - 1ULL);
    uint64_t endVa = (maxVa + pageSize - 1ULL) & ~(pageSize - 1ULL);
    uint64_t span = endVa - baseVa;

    if (span > 512ULL * 1024ULL * 1024ULL) {
        std::fclose(fp);
        outError = "Guest image span exceeds 512MB safety cap";
        return false;
    }

    void* arena = mmap(nullptr, static_cast<size_t>(span), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (arena == MAP_FAILED) {
        std::fclose(fp);
        outError = "mmap failed for guest arena (errno=" + std::to_string(errno) + ")";
        return false;
    }

    outMod.arenaBase = arena;
    outMod.arenaSize = span;
    outMod.baseVaddr = baseVa;

    // 1. Load all PT_LOAD segments into persistent guest arena
    for (const auto& ph : phdrs) {
        if (ph.type != 1U || ph.memsz == 0) continue;
        outMod.ptLoadTotal++;
        uint64_t rel = ph.vaddr - baseVa;
        std::vector<uint8_t> payload;
        if (readPhdrBytes(fp, fileSize, isSelf, selfSegs, ph, payload)) {
            uint64_t copyLen = std::min<uint64_t>({payload.size(), ph.memsz, span - rel});
            if (copyLen > 0) {
                std::memcpy(static_cast<uint8_t*>(arena) + rel, payload.data(), static_cast<size_t>(copyLen));
                outMod.ptLoadMapped++;
            }
        }
    }

    // 2. Read PT_SCE_DYNLIBDATA and PT_DYNAMIC with validated non-zero tag fallback
    std::vector<uint8_t> dynlibData;
    if (dynlibPh != nullptr) {
        if (!readPhdrBytes(fp, fileSize, isSelf, selfSegs, *dynlibPh, dynlibData) && dynlibPh->filesz > 0) {
            if (dynlibPh->offset > 0 && dynlibPh->offset < fileSize) {
                size_t len = static_cast<size_t>(std::min<uint64_t>({dynlibPh->filesz, fileSize - dynlibPh->offset, 32ULL * 1024ULL * 1024ULL}));
                dynlibData.resize(len);
                std::fseek(fp, static_cast<long>(dynlibPh->offset), SEEK_SET);
                size_t rd = std::fread(dynlibData.data(), 1, len, fp);
                dynlibData.resize(rd);
            }
        }
    }

    auto isKnownDynTag = [](uint64_t tag) -> bool {
        return (tag >= 1ULL && tag <= 50ULL) ||
               (tag >= 0x61000000ULL && tag <= 0x61000060ULL) ||
               (tag == 0x6FFFFFF0ULL || tag == 0x6FFFFFFEULL || tag == 0x6FFFFFFFULL);
    };
    auto hasValidDynTags = [&](const std::vector<uint8_t>& buf) -> bool {
        if (buf.size() < 48) return false;
        int valid = 0;
        for (size_t off = 0; off + 16 <= buf.size() && off < 512; off += 16) {
            uint64_t t = rd64(buf.data(), off);
            if (t == 0ULL) break;
            if (isKnownDynTag(t)) valid++;
        }
        return valid >= 3;
    };

    std::string dynSource = "None";
    std::vector<uint8_t> dynBytes;
    if (dynPh != nullptr) {
        std::vector<uint8_t> cand;
        // 1. Check ALL SELF segments matching dynPh->index (skip digest/metadata segments)
        if (isSelf) {
            for (const auto& s : selfSegs) {
                if (s.phdrIdx() != dynPh->index || s.isEncrypted() || s.fileOffset == 0 || s.compSize == 0 || s.fileOffset >= fileSize) continue;
                uint64_t toRead = std::min<uint64_t>({s.compSize, fileSize - s.fileOffset, 262144ULL});
                std::vector<uint8_t> raw(static_cast<size_t>(toRead));
                std::fseek(fp, static_cast<long>(s.fileOffset), SEEK_SET);
                raw.resize(std::fread(raw.data(), 1, raw.size(), fp));
                cand.clear();
                if (s.isCompressed()) {
                    if (!inflateSegment(raw, cand, static_cast<size_t>(s.uncompSize))) continue;
                } else {
                    cand.swap(raw);
                }
                if (hasValidDynTags(cand)) {
                    dynBytes.swap(cand);
                    dynSource = "SELF";
                    break;
                }
            }
        }
        // 2. Arena fallback (ONLY if dynPh->vaddr is non-zero)
        if (dynBytes.empty() && dynPh->vaddr > 0 && dynPh->vaddr >= baseVa && dynPh->filesz >= 48 && (dynPh->vaddr - baseVa) + dynPh->filesz <= span) {
            size_t len = static_cast<size_t>(std::min<uint64_t>(dynPh->filesz, 131072ULL));
            cand.resize(len);
            std::memcpy(cand.data(), static_cast<uint8_t*>(arena) + (dynPh->vaddr - baseVa), len);
            if (hasValidDynTags(cand)) {
                dynBytes.swap(cand);
                dynSource = "Arena";
            }
        }
        // 3. DynlibData fallback
        if (dynBytes.empty() && !dynlibData.empty() && dynlibPh != nullptr && dynPh->offset >= dynlibPh->offset) {
            uint64_t relOff = dynPh->offset - dynlibPh->offset;
            if (relOff + 48 <= dynlibData.size()) {
                size_t len = static_cast<size_t>(std::min<uint64_t>({dynPh->filesz, dynlibData.size() - relOff, 131072ULL}));
                cand.assign(dynlibData.begin() + static_cast<ptrdiff_t>(relOff),
                            dynlibData.begin() + static_cast<ptrdiff_t>(relOff + len));
                if (hasValidDynTags(cand)) {
                    dynBytes.swap(cand);
                    dynSource = "DynlibData";
                }
            }
        }
        // 4. Raw file offset fallback
        if (dynBytes.empty() && dynPh->offset > 0 && dynPh->filesz >= 48) {
            uint64_t rawCandidates[2] = { dynPh->offset, elfOff + dynPh->offset };
            for (uint64_t rawPos : rawCandidates) {
                if (rawPos >= fileSize) continue;
                size_t len = static_cast<size_t>(std::min<uint64_t>({dynPh->filesz, fileSize - rawPos, 131072ULL}));
                cand.resize(len);
                std::fseek(fp, static_cast<long>(rawPos), SEEK_SET);
                cand.resize(std::fread(cand.data(), 1, len, fp));
                if (hasValidDynTags(cand)) {
                    dynBytes.swap(cand);
                    dynSource = "RawFile";
                    break;
                }
            }
        }
    }

    // 3. Parse DT_SCE_* tags
    uint64_t strTabOff = 0, strTabSz = 0;
    uint64_t symTabOff = 0, symTabSz = 0;
    uint64_t jmpRelOff = 0, jmpRelSz = 0;
    uint64_t relaOff = 0, relaSz = 0;
    uint32_t dynTagCount = 0;
    std::vector<uint64_t> neededModNameOffs;

    std::string firstTags;
    for (size_t off = 0; off + 16 <= dynBytes.size(); off += 16) {
        uint64_t tag = rd64(dynBytes.data(), off);
        uint64_t val = rd64(dynBytes.data(), off + 8);
        if (tag == 0ULL) break;
        if (dynTagCount < 6) {
            char tb[48];
            std::snprintf(tb, sizeof(tb), "0x%llX:0x%llX ",
                static_cast<unsigned long long>(tag),
                static_cast<unsigned long long>(val));
            firstTags += tb;
        }
        dynTagCount++;
        switch (tag) {
            case 0x61000035ULL: case 5ULL:  strTabOff = val; break;
            case 0x61000037ULL: case 10ULL: strTabSz = val; break;
            case 0x61000039ULL: case 6ULL:  symTabOff = val; break;
            case 0x6100003FULL:             symTabSz = val; break;
            case 0x61000029ULL: case 23ULL: jmpRelOff = val; break;
            case 0x6100002DULL: case 2ULL:  jmpRelSz = val; break;
            case 0x6100002FULL: case 7ULL:  relaOff = val; break;
            case 0x61000031ULL: case 8ULL:  relaSz = val; break;
            case 0x61000027ULL: case 3ULL:  outMod.pltGotVaddr = val; break;
            case 0x6100000FULL: case 1ULL:  neededModNameOffs.push_back(val & 0xFFFFFFFFULL); break;
            default: break;
        }
    }

    if (!dynlibData.empty()) {
        for (uint64_t nameOff : neededModNameOffs) {
            std::string modName = readCStringSafe(dynlibData, strTabOff, nameOff);
            if (!modName.empty()) outMod.neededModules.push_back(modName);
        }

        auto* arenaBytes = static_cast<uint8_t*>(arena);
        uint64_t runtimeBase = reinterpret_cast<uint64_t>(arena);
        uint32_t nextTrampSlot = 1;

        auto processRelaTable = [&](uint64_t tblOff, uint64_t tblSz, bool isPlt) {
            if (tblSz < 24 || tblOff >= dynlibData.size()) return;
            uint64_t avail = std::min<uint64_t>(tblSz, dynlibData.size() - tblOff);
            uint64_t count = std::min<uint64_t>(avail / 24ULL, 32768ULL);

            for (uint64_t i = 0; i < count; ++i) {
                size_t rPos = static_cast<size_t>(tblOff + i * 24ULL);
                uint64_t rOffset = rd64(dynlibData.data(), rPos);
                uint64_t rInfo = rd64(dynlibData.data(), rPos + 8);
                int64_t rAddend = static_cast<int64_t>(rd64(dynlibData.data(), rPos + 16));
                uint32_t rType = static_cast<uint32_t>(rInfo & 0xFFFFFFFFULL);
                uint32_t symIdx = static_cast<uint32_t>(rInfo >> 32);

                if (rOffset < baseVa || (rOffset - baseVa) + 8ULL > span) continue;
                size_t patchOff = static_cast<size_t>(rOffset - baseVa);

                if (rType == 8U) { // R_X86_64_RELATIVE
                    uint64_t val = runtimeBase + static_cast<uint64_t>(rAddend) - baseVa;
                    wr64(arenaBytes, patchOff, val);
                    outMod.relaApplied++;
                } else if (rType == 7U || rType == 6U || rType == 1U) {
                    std::string rawSym;
                    if (symTabOff + static_cast<uint64_t>(symIdx) * 24ULL + 24ULL <= dynlibData.size()) {
                        size_t sPos = static_cast<size_t>(symTabOff + static_cast<uint64_t>(symIdx) * 24ULL);
                        uint32_t stName = rd32(dynlibData.data(), sPos);
                        uint64_t stVal = rd64(dynlibData.data(), sPos + 8);
                        rawSym = readCStringSafe(dynlibData, strTabOff, stName);
                        if (stVal != 0 && !isPlt) {
                            wr64(arenaBytes, patchOff, runtimeBase + stVal - baseVa + static_cast<uint64_t>(rAddend));
                            outMod.relaApplied++;
                            continue;
                        }
                    }

                    std::string nid = rawSym;
                    size_t hashPos = nid.find('#');
                    if (hashPos != std::string::npos) nid = nid.substr(0, hashPos);

                    std::string known = lookupKnownOrbisNid(nid);
                    bool isKnown = !known.empty();
                    uint64_t trampAddr = getHleTrampolineAddress(nextTrampSlot++);
                    wr64(arenaBytes, patchOff, trampAddr);

                    if (isKnown) outMod.hleKnownCount++;
                    else outMod.hleStubCount++;
                    if (isPlt) outMod.pltBound++;
                    else outMod.relaApplied++;

                    outMod.importSlots.push_back(BoundImportSlot{
                        rOffset, rawSym, nid, isKnown ? known : ("stub_" + nid), isKnown
                    });
                }
            }
        };

        processRelaTable(relaOff, relaSz, false);
        processRelaTable(jmpRelOff, jmpRelSz, true);
    }

    // 4. Optional unpacked ELF64 dump for FEX runner inspection
    if (!sessionDir.empty()) {
        std::string dumpPath = sessionDir + "/eboot_unpacked.elf";
        FILE* outFp = std::fopen(dumpPath.c_str(), "wb");
        if (outFp) {
            size_t headerBlock = std::min<size_t>(got - elfOff, 64U + static_cast<size_t>(ePhnum) * ePhent);
            std::fwrite(hdr.data() + elfOff, 1, headerBlock, outFp);
            for (const auto& ph : phdrs) {
                if (ph.type != 1U || ph.filesz == 0 || ph.offset == 0) continue;
                std::vector<uint8_t> payload;
                if (readPhdrBytes(fp, fileSize, isSelf, selfSegs, ph, payload)) {
                    std::fseek(outFp, static_cast<long>(ph.offset), SEEK_SET);
                    std::fwrite(payload.data(), 1, std::min<size_t>(payload.size(), static_cast<size_t>(ph.filesz)), outFp);
                }
            }
            std::fclose(outFp);
            outMod.dumpedElfPath = dumpPath;
        }
    }

    std::fclose(fp);
    outMod.loaded = (outMod.ptLoadMapped > 0);

    char logBuf[360];
    std::snprintf(
        logBuf,
        sizeof(logBuf),
        "[Linker] PT_LOAD:%u/%u (%.2fMB) | Dyn:%u(%s) Dynlib:%zuKB | Rela:%u PLT:%u | HLE:%u/%u",
        outMod.ptLoadMapped,
        outMod.ptLoadTotal,
        static_cast<double>(outMod.arenaSize) / (1024.0 * 1024.0),
        dynTagCount,
        dynSource.c_str(),
        dynlibData.size() / 1024U,
        outMod.relaApplied,
        outMod.pltBound,
        outMod.hleKnownCount,
        outMod.hleStubCount
    );
    appendRuntimeLog(logBuf);
    char diagBuf[320];
    std::snprintf(
        diagBuf,
        sizeof(diagBuf),
        "[Linker:Diag] Jmp=0x%llX(%llu) Rela=0x%llX(%llu) Sym=0x%llX Str=0x%llX | Tags: %s",
        static_cast<unsigned long long>(jmpRelOff),
        static_cast<unsigned long long>(jmpRelSz),
        static_cast<unsigned long long>(relaOff),
        static_cast<unsigned long long>(relaSz),
        static_cast<unsigned long long>(symTabOff),
        static_cast<unsigned long long>(strTabOff),
        firstTags.c_str()
    );
    appendRuntimeLog(diagBuf);
    return outMod.loaded;
}

} // namespace pgps4
