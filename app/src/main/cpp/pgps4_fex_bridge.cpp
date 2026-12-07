#include "pgps4_fex_bridge.h"

#include <cstdio>
#include <mutex>
#include <unistd.h>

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

#include <FEXCore/Config/Config.h>
#include <FEXCore/Core/Context.h>
#include <FEXCore/Core/CoreState.h>
#include <FEXCore/Core/HostFeatures.h>
#include <FEXCore/Core/SignalDelegator.h>
#include <FEXCore/HLE/SyscallHandler.h>
#include <type_traits>
#endif

namespace pgps4 {

#if defined(PGPS4_ENABLE_FEX_JIT)
namespace {

class Pgps4SignalDelegator final : public FEXCore::SignalDelegator {
public:
    uintptr_t GetThunkCallbackRET() const override { return 0; }
};

class Pgps4SyscallHandler final : public FEXCore::HLE::SyscallHandler {
public:
    Pgps4SyscallHandler(uint64_t arenaBase, uint64_t arenaSize)
        : arenaBase_(arenaBase), arenaSize_(arenaSize) {}

    void HandleSyscall(FEXCore::Core::CpuStateFrame* /*Frame*/) override {}

    FEXCore::HLE::ExecutableRangeInfo QueryGuestExecutableRange(
        FEXCore::Core::InternalThreadState* /*Thread*/,
        uint64_t Address
    ) override {
        if (Address >= arenaBase_ && Address < (arenaBase_ + arenaSize_)) {
            return {arenaBase_, arenaSize_, false};
        }
        return {Address & ~0xFFFULL, 0x1000ULL, false};
    }

    using SectionLookupResult = decltype(
        std::declval<FEXCore::HLE::SyscallHandler*>()->LookupExecutableFileSection(nullptr, 0)
    );

    SectionLookupResult LookupExecutableFileSection(
        FEXCore::Core::InternalThreadState* /*Thread*/,
        uint64_t /*GuestAddr*/
    ) override {
        return std::nullopt;
    }

private:
    uint64_t arenaBase_ = 0;
    uint64_t arenaSize_ = 0;
};

struct FexRuntimeHolder {
    Pgps4SignalDelegator signalDelegator{};
    std::unique_ptr<Pgps4SyscallHandler> syscallHandler;
    fextl::unique_ptr<FEXCore::Context::Context> ctx;
    FEXCore::Core::InternalThreadState* thread = nullptr;

    ~FexRuntimeHolder() {
        if (ctx && thread) {
            ctx->DestroyThread(thread);
            thread = nullptr;
        }
    }
};

std::once_flag gFexConfigOnce;

} // namespace
#endif

FexJitBridge::~FexJitBridge() {
    shutdown();
}

void FexJitBridge::shutdown() {
#if defined(PGPS4_ENABLE_FEX_JIT)
    if (fexRuntimeHandle_) {
        auto* holder = static_cast<FexRuntimeHolder*>(fexRuntimeHandle_);
        delete holder;
        fexRuntimeHandle_ = nullptr;
    }
#endif
    initialized_ = false;
    entryJitCompiled_ = false;
}

bool FexJitBridge::initialize(const FexGuestContext& ctx, HleThunkCallback cb) {
    shutdown();
    guestCtx_ = ctx;
    thunkCb_ = cb;
#if defined(PGPS4_ENABLE_FEX_JIT)
    if (!cb || ctx.arenaBase == 0 || ctx.arenaSize == 0) {
        detailStatus_ = "FEXCore ARM64 JIT: Invalid guest arena";
        return false;
    }

    std::call_once(gFexConfigOnce, []() {
        FEXCore::Config::Initialize();
        FEXCore::Config::ReloadMetaLayer();
    });

    auto* holder = new FexRuntimeHolder();
    holder->syscallHandler = std::make_unique<Pgps4SyscallHandler>(ctx.arenaBase, ctx.arenaSize);

    FEXCore::HostFeatures features{};
    features.DCacheLineLog2 = 4;
    features.SupportsAtomics = 1;
    features.ProcessFeatures.HostType = FEXCore::HostFeatures::HostTypeEnum::Linux;
    features.ProcessFeatures.Is64BitMode = 1;
    features.CPUMIDRs.resize(8, 0x410FD034U);
    features.ProcessPID = static_cast<uint32_t>(getpid());

    holder->ctx = FEXCore::Context::Context::CreateNewContext(features);
    if (!holder->ctx) {
        delete holder;
        detailStatus_ = "FEXCore ARM64 JIT: CreateNewContext failed";
        return false;
    }

    holder->ctx->SetSignalDelegator(&holder->signalDelegator);
    holder->ctx->SetSyscallHandler(holder->syscallHandler.get());

    if (!holder->ctx->InitCore()) {
        delete holder;
        detailStatus_ = "FEXCore ARM64 JIT: InitCore failed";
        return false;
    }

    FEXCore::Core::CPUState initState{};
    initState.rip = ctx.entryRip;
    initState.gregs[4] = ctx.stackRsp;

    holder->thread = holder->ctx->CreateThread(&initState);
    if (!holder->thread) {
        delete holder;
        detailStatus_ = "FEXCore ARM64 JIT: CreateThread failed";
        return false;
    }

    if (ctx.entryRip >= ctx.arenaBase && ctx.entryRip < (ctx.arenaBase + ctx.arenaSize)) {
        holder->ctx->CompileRIPCount(holder->thread, ctx.entryRip, 8);
        entryJitCompiled_ = true;
    }

    fexRuntimeHandle_ = holder;
    initialized_ = true;

    char buf[192];
    std::snprintf(
        buf,
        sizeof(buf),
        "FEXCore ARM64 JIT: Embedded Active | InitCore:OK | Entry@0x%llX %s",
        static_cast<unsigned long long>(ctx.entryRip - ctx.arenaBase + ctx.baseVaddr),
        entryJitCompiled_ ? "JIT-Compiled" : "Ready"
    );
    detailStatus_ = buf;
    return true;
#else
    detailStatus_ = "FEXCore ARM64 JIT: Standby (Interpreter -O3)";
    return false;
#endif
}

bool FexJitBridge::isAvailable() const {
#if defined(PGPS4_ENABLE_FEX_JIT)
    return initialized_ && (fexRuntimeHandle_ != nullptr);
#else
    return false;
#endif
}

const char* FexJitBridge::statusString() const {
#if defined(PGPS4_ENABLE_FEX_JIT)
    return isAvailable() ? "FEXCore-ARM64-JIT (Embedded Active)" : "FEXCore-ARM64-JIT (Ready)";
#else
    return "FEXCore-ARM64-JIT (Standby - Interpreter -O3 Active)";
#endif
}

std::string FexJitBridge::detailedStatus() const {
    return detailStatus_;
}

uint64_t FexJitBridge::dispatchThunk(uint64_t trapAddr, FexThunkFrame* frame) const {
    if (!thunkCb_ || !frame) return 0;
    frame->rax = thunkCb_(trapAddr, frame);
    return frame->rax;
}

} // namespace pgps4
