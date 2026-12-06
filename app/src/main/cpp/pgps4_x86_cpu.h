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

    uint64_t regs[16]{}; // 0:RAX 1:RCX 2:RDX 3:RBX 4:RSP 5:RBP 6:RSI 7:RDI 8..15:R8..R15
    uint64_t rip = 0;
    uint64_t rflags = 0x202ULL;
    uint64_t fsBase = 0;

    void* stackBase = nullptr;
    uint64_t stackVaddrLow = 0;
    uint64_t stackVaddrHigh = 0;
    bool initialized = false;

    uint64_t totalInsns = 0;
    uint64_t totalTraps = 0;
    uint64_t totalSyscalls = 0;

    uint8_t* translatePtr(const LoadedGuestModule& mod, uint64_t addr, size_t len) const;
    bool readMem(const LoadedGuestModule& mod, uint64_t addr, void* dst, size_t len) const;
    bool writeMem(const LoadedGuestModule& mod, uint64_t addr, const void* src, size_t len) const;
    bool push64(const LoadedGuestModule& mod, uint64_t val);
    bool pop64(const LoadedGuestModule& mod, uint64_t& outVal);

    void updateFlagsSub64(uint64_t a, uint64_t b, uint64_t res);
    void updateFlagsLogic64(uint64_t res);
    bool evalCondition(uint8_t cc) const;
    bool handleHleTrampoline(const LoadedGuestModule& mod);
    bool handleOrbisSyscall();
};

} // namespace pgps4
