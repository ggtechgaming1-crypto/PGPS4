#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace pgps4 {

struct BoundImportSlot {
    uint64_t gotOffset;
    std::string rawSymbol;
    std::string nid;
    std::string resolvedName;
    bool isHleKnown;
};

struct LoadedGuestModule {
    std::string ebootPath;
    std::string gameDir;
    void* arenaBase = nullptr;
    uint64_t arenaSize = 0;
    uint64_t baseVaddr = 0;
    uint64_t entryVaddr = 0;
    uint64_t pltGotVaddr = 0;
    uint64_t tlsVaddr = 0;
    uint64_t tlsFileSize = 0;
    uint64_t tlsMemSize = 0;
    uint64_t procParamVaddr = 0;
    uint32_t ptLoadMapped = 0;
    uint32_t ptLoadTotal = 0;
    uint32_t relaApplied = 0;
    uint32_t pltBound = 0;
    uint32_t hleKnownCount = 0;
    uint32_t hleStubCount = 0;
    std::vector<std::string> neededModules;
    std::vector<BoundImportSlot> importSlots;
    std::string dumpedElfPath;
    bool loaded = false;
};

struct HleTelemetry {
    uint64_t frameCount = 0;
    uint64_t hleCallsTotal = 0;
    uint64_t videoFlips = 0;
    uint64_t gnmSubmits = 0;
    uint64_t padReads = 0;
    uint64_t audioWrites = 0;
    uint64_t directMemAllocatedBytes = 0;
    uint64_t cpuInstructions = 0;
    uint64_t cpuHleTraps = 0;
    uint64_t cpuRip = 0;
    uint32_t activePadMask = 0;
    double fps = 0.0;
    std::string cpuState = "Idle";
    std::string status = "Idle";
};

// Shared linker & runtime APIs
void appendRuntimeLog(const std::string& line);
std::string getRuntimeLogTail(size_t maxChars = 3000);
void clearRuntimeLog();

std::string lookupKnownOrbisNid(const std::string& nid);
uint64_t getHleTrampolineAddress(uint32_t slotIndex);

bool loadAndLinkGuestFself(
    const std::string& ebootPath,
    const std::string& sessionDir,
    LoadedGuestModule& outMod,
    std::string& outError
);
void unloadGuestModule(LoadedGuestModule& mod);

} // namespace pgps4
