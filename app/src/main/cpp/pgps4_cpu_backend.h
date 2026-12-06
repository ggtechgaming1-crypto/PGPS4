#pragma once

#include <cstdint>
#include <string>

namespace pgps4 {

enum class CpuBackendMode : uint8_t {
    Interpreter = 0,
    FexArm64Jit = 1
};

struct CpuBackendStatus {
    CpuBackendMode activeMode = CpuBackendMode::Interpreter;
    bool fexJitCompiledIn = false;
    const char* name = "x86_64-Interpreter (-O3)";
};

inline CpuBackendStatus queryCpuBackendStatus() {
    CpuBackendStatus st{};
#if defined(PGPS4_ENABLE_FEX_JIT)
    st.activeMode = CpuBackendMode::FexArm64Jit;
    st.fexJitCompiledIn = true;
    st.name = "FEXCore-ARM64-JIT";
#else
    st.activeMode = CpuBackendMode::Interpreter;
    st.fexJitCompiledIn = false;
    st.name = "x86_64-Interpreter (-O3)";
#endif
    return st;
}

} // namespace pgps4
