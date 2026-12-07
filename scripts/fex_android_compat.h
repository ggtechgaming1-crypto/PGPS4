#pragma once

#ifdef __cplusplus
#if defined(__ANDROID__)
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <stdlib.h>
#include <malloc.h>
#include <unistd.h>
#include <sys/syscall.h>

#if defined(__LP64__)
static inline void* valloc(size_t size) noexcept {
    void* ptr = nullptr;
    size_t ps = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    if (posix_memalign(&ptr, ps, size) != 0) return nullptr;
    return ptr;
}

static inline void* pvalloc(size_t size) noexcept {
    size_t ps = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    size_t rounded = (size + ps - 1) & ~(ps - 1);
    if (rounded == 0) rounded = ps;
    void* ptr = nullptr;
    if (posix_memalign(&ptr, ps, rounded) != 0) return nullptr;
    return ptr;
}
#endif

#if __ANDROID_API__ < 29
static inline ssize_t getdents64(int fd, void* dirp, size_t count) noexcept {
    return syscall(SYS_getdents64, fd, dirp, count);
}
#endif
#endif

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
    bool compare_exchange_weak(T& expected, T desired, memory_order success, memory_order failure) const noexcept {
        return __atomic_compare_exchange_n(ptr_, &expected, desired, true, static_cast<int>(success), static_cast<int>(failure));
    }
    bool compare_exchange_weak(T& expected, T desired, memory_order mo = memory_order_seq_cst) const noexcept {
        return compare_exchange_weak(expected, desired, mo, mo);
    }
    bool compare_exchange_strong(T& expected, T desired, memory_order success, memory_order failure) const noexcept {
        return __atomic_compare_exchange_n(ptr_, &expected, desired, false, static_cast<int>(success), static_cast<int>(failure));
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
#endif
