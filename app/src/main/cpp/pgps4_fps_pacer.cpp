#include <jni.h>
#include <link.h>
#include <elf.h>
#include <sys/mman.h>
#include <unistd.h>
#include <time.h>
#include <errno.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>

namespace {

using AcquireNextImageFn = uint64_t (*)(void*);

std::atomic<int32_t> g_target_fps{0};
std::atomic<bool> g_hook_installed{false};
std::atomic<AcquireNextImageFn> g_orig_acquire{nullptr};
std::mutex g_pace_mutex;
int64_t g_next_deadline_ns = 0;
int32_t g_last_fps = 0;

std::mutex g_stats_mutex;
int64_t g_frame_ts[256]{};
int g_frame_write = 0;
int g_frame_count = 0;
int64_t g_last_frame_ns = 0;
float g_ema_frame_ms = 0.0f;

inline int64_t now_monotonic_ns() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

uint64_t hooked_acquire_next_image(void* self) {
    const int32_t fps = g_target_fps.load(std::memory_order_relaxed);
    if (fps > 0) {
        const int64_t period_ns = 1000000000LL / static_cast<int64_t>(fps);
        int64_t sleep_until = 0;
        {
            std::lock_guard<std::mutex> lk(g_pace_mutex);
            const int64_t now = now_monotonic_ns();
            if (g_last_fps != fps || g_next_deadline_ns == 0 || (now - g_next_deadline_ns) > (period_ns * 2)) {
                g_next_deadline_ns = now + period_ns;
                g_last_fps = fps;
            } else {
                sleep_until = g_next_deadline_ns;
                g_next_deadline_ns += period_ns;
            }
        }
        if (sleep_until > 0) {
            const int64_t now = now_monotonic_ns();
            if (sleep_until > now) {
                struct timespec ts{};
                ts.tv_sec = static_cast<time_t>(sleep_until / 1000000000LL);
                ts.tv_nsec = static_cast<long>(sleep_until % 1000000000LL);
                while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr) == EINTR) {
                    if (g_target_fps.load(std::memory_order_relaxed) != fps) break;
                }
            }
        }
    } else if (g_last_fps != 0) {
        std::lock_guard<std::mutex> lk(g_pace_mutex);
        g_last_fps = 0;
        g_next_deadline_ns = 0;
    }

    AcquireNextImageFn orig = g_orig_acquire.load(std::memory_order_acquire);
    if (!orig) return 0;
    const uint64_t ret = orig(self);
    const int64_t done_ns = now_monotonic_ns();
    {
        std::lock_guard<std::mutex> lk(g_stats_mutex);
        if (g_last_frame_ns > 0 && done_ns > g_last_frame_ns) {
            const float dt_ms = static_cast<float>(done_ns - g_last_frame_ns) / 1000000.0f;
            if (dt_ms > 0.2f && dt_ms < 1000.0f) {
                g_ema_frame_ms = (g_ema_frame_ms <= 0.0f) ? dt_ms : (g_ema_frame_ms * 0.8f + dt_ms * 0.2f);
            }
        }
        g_last_frame_ns = done_ns;
        g_frame_ts[g_frame_write] = done_ns;
        g_frame_write = (g_frame_write + 1) % 256;
        if (g_frame_count < 256) g_frame_count++;
    }
    return ret;
}

bool install_got_hook(char* out_msg, size_t out_sz) {
    if (g_hook_installed.load(std::memory_order_acquire)) {
        std::snprintf(out_msg, out_sz, "FPS-Pacer:ACTIVE(cached)");
        return true;
    }

    struct WalkCtx {
        bool found_lib = false;
        bool patched = false;
        uintptr_t got_addr = 0;
        uintptr_t orig_addr = 0;
        int mprot_err = 0;
        int rela_count = 0;
    } ctx;

    dl_iterate_phdr([](struct dl_phdr_info* info, size_t, void* data) -> int {
        auto* c = reinterpret_cast<WalkCtx*>(data);
        if (!info->dlpi_name || !std::strstr(info->dlpi_name, "libbachata_native_runtime.so")) {
            return 0;
        }
        c->found_lib = true;
        const uintptr_t base = static_cast<uintptr_t>(info->dlpi_addr);

        const Elf64_Dyn* dyn = nullptr;
        for (Elf64_Half i = 0; i < info->dlpi_phnum; ++i) {
            if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
                dyn = reinterpret_cast<const Elf64_Dyn*>(base + info->dlpi_phdr[i].p_vaddr);
                break;
            }
        }
        if (!dyn) return 1;

        auto fix_ptr = [base](Elf64_Addr v) -> uintptr_t {
            if (v == 0) return 0;
            return (v < base) ? (base + static_cast<uintptr_t>(v)) : static_cast<uintptr_t>(v);
        };

        const char* strtab = nullptr;
        const Elf64_Sym* symtab = nullptr;
        const Elf64_Rela* jmprel = nullptr;
        size_t pltrelsz = 0;
        const Elf64_Rela* rela = nullptr;
        size_t relasz = 0;

        for (const Elf64_Dyn* d = dyn; d->d_tag != DT_NULL; ++d) {
            switch (d->d_tag) {
                case DT_STRTAB:   strtab = reinterpret_cast<const char*>(fix_ptr(d->d_un.d_ptr)); break;
                case DT_SYMTAB:   symtab = reinterpret_cast<const Elf64_Sym*>(fix_ptr(d->d_un.d_ptr)); break;
                case DT_JMPREL:   jmprel = reinterpret_cast<const Elf64_Rela*>(fix_ptr(d->d_un.d_ptr)); break;
                case DT_PLTRELSZ: pltrelsz = static_cast<size_t>(d->d_un.d_val); break;
                case DT_RELA:     rela = reinterpret_cast<const Elf64_Rela*>(fix_ptr(d->d_un.d_ptr)); break;
                case DT_RELASZ:   relasz = static_cast<size_t>(d->d_un.d_val); break;
                default: break;
            }
        }
        if (!strtab || !symtab) return 1;

        static constexpr const char* kTargetSym = "_ZN6Vulkan9Swapchain16AcquireNextImageEv";
        auto scan_table = [&](const Elf64_Rela* tbl, size_t bytes) -> bool {
            if (!tbl || bytes == 0) return false;
            const size_t n = bytes / sizeof(Elf64_Rela);
            c->rela_count += static_cast<int>(n);
            for (size_t i = 0; i < n; ++i) {
                const uint32_t sym_idx = static_cast<uint32_t>(ELF64_R_SYM(tbl[i].r_info));
                const Elf64_Sym& s = symtab[sym_idx];
                const char* name = strtab + s.st_name;
                if (std::strcmp(name, kTargetSym) == 0) {
                    const uintptr_t slot_addr = base + static_cast<uintptr_t>(tbl[i].r_offset);
                    void** slot = reinterpret_cast<void**>(slot_addr);
                    uintptr_t orig = reinterpret_cast<uintptr_t>(*slot);
                    if (s.st_shndx != SHN_UNDEF && s.st_value != 0) {
                        orig = base + static_cast<uintptr_t>(s.st_value);
                    }
                    if (orig == 0) return false;

                    const long ps = sysconf(_SC_PAGESIZE);
                    const uintptr_t page_sz = (ps > 0) ? static_cast<uintptr_t>(ps) : 4096U;
                    const uintptr_t page_start = slot_addr & ~(page_sz - 1);
                    if (mprotect(reinterpret_cast<void*>(page_start), page_sz, PROT_READ | PROT_WRITE) != 0) {
                        c->mprot_err = errno;
                        return false;
                    }
                    g_orig_acquire.store(reinterpret_cast<AcquireNextImageFn>(orig), std::memory_order_release);
                    *slot = reinterpret_cast<void*>(&hooked_acquire_next_image);
                    std::atomic_thread_fence(std::memory_order_seq_cst);
                    c->got_addr = slot_addr;
                    c->orig_addr = orig;
                    c->patched = true;
                    return true;
                }
            }
            return false;
        };

        if (!scan_table(jmprel, pltrelsz)) {
            scan_table(rela, relasz);
        }
        return 1;
    }, &ctx);

    if (ctx.patched) {
        g_hook_installed.store(true, std::memory_order_release);
        std::snprintf(
            out_msg,
            out_sz,
            "FPS-Pacer:ACTIVE(GOT=0x%lx->0x%lx)",
            static_cast<unsigned long>(ctx.got_addr),
            static_cast<unsigned long>(ctx.orig_addr)
        );
        return true;
    }

    std::snprintf(
        out_msg,
        out_sz,
        "FPS-Pacer:FALLBACK(lib=%d,rela=%d,errno=%d)",
        ctx.found_lib ? 1 : 0,
        ctx.rela_count,
        ctx.mprot_err
    );
    return false;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeFpsLimiter_nativeInstallFpsPacer(JNIEnv* env, jobject, jint initialFps) {
    const int32_t clean = (initialFps >= 15 && initialFps <= 240) ? static_cast<int32_t>(initialFps) : 0;
    g_target_fps.store(clean, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(g_stats_mutex);
        g_frame_write = 0;
        g_frame_count = 0;
        g_last_frame_ns = 0;
        g_ema_frame_ms = 0.0f;
    }
    char msg[160]{};
    install_got_hook(msg, sizeof(msg));
    return env->NewStringUTF(msg);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeFpsLimiter_nativeGetSwapchainStats(JNIEnv* env, jobject) {
    float fps = 0.0f;
    float ms = 0.0f;
    const int64_t now = now_monotonic_ns();
    {
        std::lock_guard<std::mutex> lk(g_stats_mutex);
        if (g_last_frame_ns > 0 && (now - g_last_frame_ns) <= 1500000000LL) {
            const int64_t cutoff = now - 1000000000LL;
            int in_window = 0;
            int64_t oldest = now;
            int64_t newest = 0;
            for (int i = 0; i < g_frame_count; ++i) {
                const int64_t ts = g_frame_ts[i];
                if (ts >= cutoff) {
                    in_window++;
                    if (ts < oldest) oldest = ts;
                    if (ts > newest) newest = ts;
                }
            }
            const float span_sec = (newest > oldest) ? (static_cast<float>(newest - oldest) / 1000000000.0f) : 0.0f;
            if (in_window >= 2 && span_sec >= 0.15f) {
                fps = static_cast<float>(in_window - 1) / span_sec;
            } else if (in_window >= 1 && g_ema_frame_ms > 0.5f) {
                fps = 1000.0f / g_ema_frame_ms;
            }
            if (fps < 0.0f) fps = 0.0f;
            if (fps > 240.0f) fps = 240.0f;
            ms = (g_ema_frame_ms > 0.1f) ? g_ema_frame_ms : ((fps > 0.1f) ? (1000.0f / fps) : 0.0f);
            if (ms > 1000.0f) ms = 1000.0f;
        }
    }
    char out[48]{};
    std::snprintf(out, sizeof(out), "%.1f|%.1f", fps, ms);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ggtech_pgps4_NativeFpsLimiter_nativeSetFpsLimit(JNIEnv*, jobject, jint fps) {
    const int32_t clean = (fps >= 15 && fps <= 240) ? static_cast<int32_t>(fps) : 0;
    g_target_fps.store(clean, std::memory_order_release);
}
