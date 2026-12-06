#pragma once

#include "pgps4_runtime_core.h"
#include <cstdint>
#include <string>

namespace pgps4 {

struct X86CpuReport {
    uint64_t instructionsExecuted = 0;
    uint64_t hleTrapsHandled = 0;
    uint64_t syscallsHandled = 0;
    uint64_t lastRip = 0;
    std::string state = "Idle";
    std::string stopReason;
};

class X86GuestCpu {
public:
    X86GuestCpu() = default;
    ~X86GuestCpu();

    bool init(const LoadedGuestModule& mod);
    void reset();
    X86CpuReport runBurst(const LoadedGuestModule& mod, uint64_t maxInstructions);

private:
    static constexpr uint64_t kHleTrampolineBase = 0x7FFF00000000ULL;
    static constexpr uint64_t kHleTrampolineEnd  = 0x7FFF01000000ULL;
    static constexpr uint64_t kExitSentinelRip   = 0x7FFE00000000ULL;
    static constexpr size_t   kGuestStackSize    = 2ULL * 1024ULL * 1024ULL;
    static constexpr size_t   kGuestTlsSize      = 64ULL * 1024ULL;
    static constexpr size_t   kGuestHeapSize     = 64ULL * 1024ULL * 1024ULL;

    uint64_t regs[16]{};     // 0:RAX..7:RDI, 8:R8..15:R15
    uint64_t xmm[16][2]{};   // 16 x 128-bit XMM registers
    uint64_t rip = 0;
    uint64_t rflags = 0x202ULL;
    uint64_t fsBase = 0;

    void* stackBase = nullptr;
    uint64_t stackVaddrLow = 0;
    uint64_t stackVaddrHigh = 0;

    void* tlsBase = nullptr;
    uint64_t tlsVaddrLow = 0;
    uint64_t tlsVaddrHigh = 0;

    void* heapBase = nullptr;
    uint64_t heapVaddrLow = 0;
    uint64_t heapVaddrHigh = 0;
    uint64_t heapCursor = 0;

    uint64_t ripHistory[8]{};
    uint32_t ripHistIdx = 0;
    std::string lastLoggedTrap;
    uint32_t uniqueTrapsLogged = 0;

    bool initialized = false;
    bool halted = false;
    std::string haltReason;

    uint64_t totalInsns = 0;
    uint64_t totalTraps = 0;
    uint64_t totalSyscalls = 0;

    uint8_t* translatePtr(const LoadedGuestModule& mod, uint64_t addr, size_t len) const;
    bool readMem(const LoadedGuestModule& mod, uint64_t addr, void* dst, size_t len) const;
    bool writeMem(const LoadedGuestModule& mod, uint64_t addr, const void* src, size_t len) const;
    bool push64(const LoadedGuestModule& mod, uint64_t val);
    bool pop64(const LoadedGuestModule& mod, uint64_t& outVal);
    uint64_t allocGuestHeap(uint64_t size, uint64_t align = 16ULL);

    uint64_t readReg(uint8_t idx, int size, bool hasRex) const;
    void writeReg(uint8_t idx, int size, bool hasRex, uint64_t val);

    void updateFlagsAdd(uint64_t a, uint64_t b, uint64_t res, int size);
    void updateFlagsSub(uint64_t a, uint64_t b, uint64_t res, int size);
    void updateFlagsLogic(uint64_t res, int size);
    bool evalCondition(uint8_t cc) const;
    bool handleHleTrampoline(const LoadedGuestModule& mod);
    bool handleOrbisSyscall();
};

} // namespace pgps4
