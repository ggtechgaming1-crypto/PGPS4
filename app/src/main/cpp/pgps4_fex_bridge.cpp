#include "pgps4_fex_bridge.h"
#include "pgps4_runtime_core.h"

#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <memory>
#include <mutex>
#include <setjmp.h>
#include <signal.h>
#include <ucontext.h>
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
#include <FEXCore/Utils/AllocatorHooks.h>
#include <FEXCore/Utils/LogManager.h>
#include <type_traits>
#endif

namespace pgps4 {

#if defined(PGPS4_ENABLE_FEX_JIT)
namespace {

template <typename F>
struct FirstArg;
template <typename R, typename A1, typename A2>
struct FirstArg<R (*)(A1, A2)> {
    using type = A1;
};
using FexMsgLevel = FirstArg<LogMan::Msg::MsgHandler>::type;

static constexpr int kGuardedSigs[] = {SIGSEGV, SIGBUS, SIGILL, SIGTRAP, SIGABRT, SIGFPE};
static constexpr size_t kGuardedSigCount = sizeof(kGuardedSigs) / sizeof(kGuardedSigs[0]);

static std::mutex gFexInitMutex;
static bool gFexGlobalInitDone = false;
static struct sigaction gPrevSigActions[kGuardedSigCount]{};

static thread_local sigjmp_buf gFexJmpBuf;
static thread_local volatile sig_atomic_t gFexGuardActive = 0;
static thread_local volatile sig_atomic_t gFexCaughtSig = 0;
static thread_local volatile uintptr_t gFexCaughtPc = 0;
static thread_local volatile uintptr_t gFexCaughtAddr = 0;
static thread_local const char* gFexStage = "Idle";
static thread_local char gFexThrowMsg[256]{};

static void pgps4FexCrashSignalHandler(int sig, siginfo_t* info, void* uctx) {
    if (gFexGuardActive) {
        gFexGuardActive = 0;
        gFexCaughtSig = sig;
        gFexCaughtAddr = info ? reinterpret_cast<uintptr_t>(info->si_addr) : 0;
        gFexCaughtPc = 0;
#if defined(__aarch64__)
        if (uctx) {
            gFexCaughtPc = static_cast<uintptr_t>(
                reinterpret_cast<ucontext_t*>(uctx)->uc_mcontext.pc
            );
        }
#endif
        siglongjmp(gFexJmpBuf, sig != 0 ? sig : 1);
    }

    for (size_t i = 0; i < kGuardedSigCount; ++i) {
        if (kGuardedSigs[i] == sig) {
            const auto& prev = gPrevSigActions[i];
            if ((prev.sa_flags & SA_SIGINFO) && prev.sa_sigaction) {
                prev.sa_sigaction(sig, info, uctx);
                return;
            }
            if (prev.sa_handler != SIG_DFL && prev.sa_handler != SIG_IGN && prev.sa_handler != nullptr) {
                prev.sa_handler(sig);
                return;
            }
            sigaction(sig, &prev, nullptr);
            raise(sig);
            return;
        }
    }
}

struct FexSignalGuardScope {
    FexSignalGuardScope() {
        struct sigaction sa{};
        sa.sa_sigaction = &pgps4FexCrashSignalHandler;
        sigemptyset(&sa.sa_mask);
        sa.sa_flags = SA_SIGINFO | SA_NODEFER;
        for (size_t i = 0; i < kGuardedSigCount; ++i) {
            sigaction(kGuardedSigs[i], &sa, &gPrevSigActions[i]);
        }
    }
    ~FexSignalGuardScope() {
        gFexGuardActive = 0;
        for (size_t i = 0; i < kGuardedSigCount; ++i) {
            sigaction(kGuardedSigs[i], &gPrevSigActions[i], nullptr);
        }
    }
};

static void pgps4FexThrowHandler(const char* msg) {
    if (msg) {
        std::snprintf(gFexThrowMsg, sizeof(gFexThrowMsg), "%s", msg);
    } else {
        std::snprintf(gFexThrowMsg, sizeof(gFexThrowMsg), "Unknown FEXCore throw");
    }
    if (gFexGuardActive) {
        gFexGuardActive = 0;
        siglongjmp(gFexJmpBuf, 99);
    }
}

static void pgps4FexMsgHandler(FexMsgLevel /*level*/, const char* msg) {
    if (msg && msg[0] != '\0') {
        appendRuntimeLog(std::string("[FEXCore:Msg] ") + msg);
    }
}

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
    FEXCore::Core::CPUState::gdt_segment gdt[32]{};
    FEXCore::Core::CPUState::gdt_segment ldt[32]{};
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

    std::lock_guard<std::mutex> initLock(gFexInitMutex);
    gFexThrowMsg[0] = '\0';
    gFexCaughtSig = 0;
    gFexCaughtPc = 0;
    gFexCaughtAddr = 0;
    gFexStage = "Start";

    FexSignalGuardScope sigGuard;
    int jumpCode = sigsetjmp(gFexJmpBuf, 1);
    if (jumpCode != 0) {
        char diag[384];
        if (jumpCode == 99) {
            std::snprintf(
                diag,
                sizeof(diag),
                "FEXCore ARM64 JIT: Caught Throw @%s -> %s",
                gFexStage,
                gFexThrowMsg
            );
        } else {
            Dl_info dlInfo{};
            const char* symName = "unknown";
            uintptr_t relOff = 0;
            if (gFexCaughtPc != 0 && dladdr(reinterpret_cast<void*>(gFexCaughtPc), &dlInfo) != 0) {
                if (dlInfo.dli_sname) symName = dlInfo.dli_sname;
                if (dlInfo.dli_fbase) {
                    relOff = gFexCaughtPc - reinterpret_cast<uintptr_t>(dlInfo.dli_fbase);
                }
            }
            std::snprintf(
                diag,
                sizeof(diag),
                "FEXCore ARM64 JIT: Caught sig=%d @%s | addr=0x%llX | off=0x%llX (%s)",
                static_cast<int>(gFexCaughtSig),
                gFexStage,
                static_cast<unsigned long long>(gFexCaughtAddr),
                static_cast<unsigned long long>(relOff),
                symName
            );
        }
        detailStatus_ = diag;
        appendRuntimeLog(std::string("[FEXCore:Guard] ") + diag);
        return false;
    }

    gFexGuardActive = 1;

    if (!gFexGlobalInitDone) {
        gFexStage = "LogMan";
        LogMan::Throw::InstallHandler(&pgps4FexThrowHandler);
        LogMan::Msg::InstallHandler(&pgps4FexMsgHandler);

        gFexStage = "SetupHooks";
        long ps = sysconf(_SC_PAGESIZE);
        size_t pageSize = (ps > 0) ? static_cast<size_t>(ps) : 4096ULL;
        FEXCore::Allocator::SetupHooks(pageSize);

        gFexStage = "ConfigInit";
        FEXCore::Config::Initialize();
        FEXCore::Config::Set(FEXCore::Config::ConfigOption::CONFIG_IS64BIT_MODE, "1");
        FEXCore::Config::ReloadMetaLayer();
        gFexGlobalInitDone = true;
    }

    gFexStage = "AllocHolder";
    auto* holder = new FexRuntimeHolder();
    holder->syscallHandler = std::make_unique<Pgps4SyscallHandler>(ctx.arenaBase, ctx.arenaSize);

    gFexStage = "HostFeatures";
    FEXCore::HostFeatures features{};
    features.DCacheLineLog2 = 4;
    features.SupportsAtomics = 1;
    features.ProcessFeatures.HostType = FEXCore::HostFeatures::HostTypeEnum::Linux;
    features.ProcessFeatures.Is64BitMode = 1;
    features.CPUMIDRs.resize(8, 0x410FD034U);
    features.ProcessPID = static_cast<uint32_t>(getpid());

    gFexStage = "CreateNewContext";
    holder->ctx = FEXCore::Context::Context::CreateNewContext(features);
    if (!holder->ctx) {
        gFexGuardActive = 0;
        delete holder;
        detailStatus_ = "FEXCore ARM64 JIT: CreateNewContext failed";
        return false;
    }

    gFexStage = "SetHandlers";
    holder->ctx->SetSignalDelegator(&holder->signalDelegator);
    holder->ctx->SetSyscallHandler(holder->syscallHandler.get());

    gFexStage = "InitCore";
    if (!holder->ctx->InitCore()) {
        gFexGuardActive = 0;
        delete holder;
        detailStatus_ = "FEXCore ARM64 JIT: InitCore failed";
        return false;
    }

    gFexStage = "CreateThread";
    auto setup64CodeSeg = [](FEXCore::Core::CPUState::gdt_segment& seg) {
        seg.Limit0 = 0xFFFF;
        seg.Limit1 = 0xF;
        seg.Type = 0xB;
        seg.S = 1;
        seg.DPL = 3;
        seg.P = 1;
        seg.L = 1;
        seg.D = 0;
        seg.G = 1;
    };
    setup64CodeSeg(holder->gdt[0]);
    setup64CodeSeg(holder->gdt[6]); // selector 0x33 -> index 6, RPL 3

    FEXCore::Core::CPUState initState{};
    initState.rip = ctx.entryRip;
    initState.gregs[4] = ctx.stackRsp;
    initState.cs_idx = 0x33;
    initState.fs_cached = ctx.fsBase;
    initState.mxcsr = 0x1F80;
    initState.segment_arrays[0] = holder->gdt;
    initState.segment_arrays[1] = holder->ldt;

    holder->thread = holder->ctx->CreateThread(&initState);
    if (!holder->thread) {
        gFexGuardActive = 0;
        delete holder;
        detailStatus_ = "FEXCore ARM64 JIT: CreateThread failed";
        return false;
    }

    gFexStage = "CompileRIPCount";
    if (ctx.entryRip >= ctx.arenaBase && ctx.entryRip < (ctx.arenaBase + ctx.arenaSize)) {
        holder->ctx->CompileRIPCount(holder->thread, ctx.entryRip, 8);
        entryJitCompiled_ = true;
    }

    gFexGuardActive = 0;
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
