#include "pgps4_fex_bridge.h"

#if defined(PGPS4_ENABLE_FEX_JIT)
#include <atomic>
#if !defined(__cpp_lib_atomic_ref)
namespace std {
template <typename T>
class atomic_ref {
    T* ptr_;
public:
    explicit atomic_ref(T& obj) noexcept : ptr_(&obj) {}
    atomic_ref(const atomic_ref&) noexcept = default;
    atomic_ref& operator=(const atomic_ref&) = delete;
    T load(memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_load_n(ptr_, static_cast<int>(mo));
    }
    void store(T desired, memory_order mo = memory_order_seq_cst) const noexcept {
        __atomic_store_n(ptr_, desired, static_cast<int>(mo));
    }
    T exchange(T desired, memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_exchange_n(ptr_, desired, static_cast<int>(mo));
    }
    bool compare_exchange_weak(T& expected, T desired, memory_order s, memory_order f) const noexcept {
        return __atomic_compare_exchange_n(ptr_, &expected, desired, true, static_cast<int>(s), static_cast<int>(f));
    }
    bool compare_exchange_weak(T& expected, T desired, memory_order mo = memory_order_seq_cst) const noexcept {
        return compare_exchange_weak(expected, desired, mo, mo);
    }
    bool compare_exchange_strong(T& expected, T desired, memory_order s, memory_order f) const noexcept {
        return __atomic_compare_exchange_n(ptr_, &expected, desired, false, static_cast<int>(s), static_cast<int>(f));
    }
    bool compare_exchange_strong(T& expected, T desired, memory_order mo = memory_order_seq_cst) const noexcept {
        return compare_exchange_strong(expected, desired, mo, mo);
    }
    T fetch_add(T arg, memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_fetch_add(ptr_, arg, static_cast<int>(mo));
    }
    T fetch_sub(T arg, memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_fetch_sub(ptr_, arg, static_cast<int>(mo));
    }
    T fetch_and(T arg, memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_fetch_and(ptr_, arg, static_cast<int>(mo));
    }
    T fetch_or(T arg, memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_fetch_or(ptr_, arg, static_cast<int>(mo));
    }
    T fetch_xor(T arg, memory_order mo = memory_order_seq_cst) const noexcept {
        return __atomic_fetch_xor(ptr_, arg, static_cast<int>(mo));
    }
    operator T() const noexcept { return load(); }
    T operator=(T desired) const noexcept { store(desired); return desired; }
};
} // namespace std
#endif

#include <FEXCore/Core/Context.h>
#include <FEXCore/Core/HostFeatures.h>
#endif

namespace pgps4 {

FexJitBridge::~FexJitBridge() {
#if defined(PGPS4_ENABLE_FEX_JIT)
    if (fexContextHandle_) {
        auto* holder = static_cast<fextl::unique_ptr<FEXCore::Context::Context>*>(fexContextHandle_);
        delete holder;
        fexContextHandle_ = nullptr;
    }
#endif
}

bool FexJitBridge::initialize(const FexGuestContext& ctx, HleThunkCallback cb) {
    guestCtx_ = ctx;
    thunkCb_ = cb;
#if defined(PGPS4_ENABLE_FEX_JIT)
    if (!cb || ctx.arenaBase == 0 || ctx.arenaSize == 0) {
        initialized_ = false;
        return false;
    }
    FEXCore::HostFeatures features{};
    auto fexCtx = FEXCore::Context::Context::CreateNewContext(features);
    if (!fexCtx) {
        initialized_ = false;
        return false;
    }
    fexContextHandle_ = new fextl::unique_ptr<FEXCore::Context::Context>(std::move(fexCtx));
    initialized_ = true;
    return true;
#else
    initialized_ = false;
    return false;
#endif
}

bool FexJitBridge::isAvailable() const {
#if defined(PGPS4_ENABLE_FEX_JIT)
    return initialized_ && (fexContextHandle_ != nullptr);
#else
    return false;
#endif
}

const char* FexJitBridge::statusString() const {
#if defined(PGPS4_ENABLE_FEX_JIT)
    return isAvailable() ? "FEXCore-ARM64-JIT (Context Active)" : "FEXCore-ARM64-JIT (Ready)";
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
