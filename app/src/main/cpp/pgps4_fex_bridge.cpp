#include "pgps4_fex_bridge.h"

namespace pgps4 {

bool FexJitBridge::initialize(const FexGuestContext& ctx, HleThunkCallback cb) {
    guestCtx_ = ctx;
    thunkCb_ = cb;
#if defined(PGPS4_ENABLE_FEX_JIT)
    initialized_ = (cb != nullptr && ctx.arenaBase != 0 && ctx.arenaSize > 0);
    return initialized_;
#else
    initialized_ = false;
    return false;
#endif
}

bool FexJitBridge::isAvailable() const {
#if defined(PGPS4_ENABLE_FEX_JIT)
    return initialized_;
#else
    return false;
#endif
}

const char* FexJitBridge::statusString() const {
#if defined(PGPS4_ENABLE_FEX_JIT)
    return initialized_ ? "FEXCore-ARM64-JIT (Active)" : "FEXCore-ARM64-JIT (Not Initialized)";
#else
    return "FEXCore-ARM64-JIT (Standby - Interpreter -O3 Active)";
#endif
}

uint64_t FexJitBridge::dispatchThunk(uint64_t trapAddr, FexThunkFrame* frame) const {
    if (!thunkCb_ || !frame) return 0;
    frame->rax = thunkCb_(trapAddr, frame);
    return frame->rax;
}

} // namespace pgps4
