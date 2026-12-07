#pragma once

#include <cstdint>
#include <string>
#include "pgps4_cpu_backend.h"

namespace pgps4 {

struct FexGuestContext {
    uint64_t arenaBase = 0;
    uint64_t arenaSize = 0;
    uint64_t baseVaddr = 0;
    uint64_t entryRip = 0;
    uint64_t stackRsp = 0;
    uint64_t fsBase = 0;
};

struct FexThunkFrame {
    uint64_t rdi = 0;
    uint64_t rsi = 0;
    uint64_t rdx = 0;
    uint64_t rcx = 0;
    uint64_t r8 = 0;
    uint64_t r9 = 0;
    uint64_t rax = 0;
};

using HleThunkCallback = uint64_t (*)(uint64_t trapAddr, FexThunkFrame* frame);

class FexJitBridge {
public:
    FexJitBridge() = default;
    ~FexJitBridge();

    bool initialize(const FexGuestContext& ctx, HleThunkCallback cb);
    void shutdown();
    bool isAvailable() const;
    const char* statusString() const;
    std::string detailedStatus() const;
    uint64_t dispatchThunk(uint64_t trapAddr, FexThunkFrame* frame) const;

private:
    FexGuestContext guestCtx_{};
    HleThunkCallback thunkCb_ = nullptr;
    void* fexRuntimeHandle_ = nullptr;
    bool initialized_ = false;
    bool entryJitCompiled_ = false;
    std::string detailStatus_ = "FEXCore-ARM64-JIT (Idle)";
};

} // namespace pgps4
