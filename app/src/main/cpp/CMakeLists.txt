cmake_minimum_required(VERSION 3.22.1)
project("pgps4_native")

add_library(
    pgps4_native
    SHARED
    pgps4_native.cpp
    pgps4_hle_core.cpp
    pgps4_gpu_shader.cpp
    pgps4_fself_loader.cpp
    pgps4_linker.cpp
    pgps4_x86_cpu.cpp
    pgps4_hle_runtime.cpp
    pgps4_fps_pacer.cpp
)

find_library(
    log-lib
    log
)

target_link_libraries(
    pgps4_native
    ${log-lib}
    android
    dl
    z
)

# Hybrid CPU Architecture: FEXCore ARM64 JIT hook + -O3 hot-loop optimization
option(PGPS4_ENABLE_FEX_JIT "Enable FEXCore ARM64 JIT backend" OFF)
set_source_files_properties(pgps4_x86_cpu.cpp PROPERTIES COMPILE_OPTIONS "-O3")
if(PGPS4_ENABLE_FEX_JIT)
    target_compile_features(pgps4_native PRIVATE cxx_std_20)
    target_compile_options(pgps4_native PRIVATE -std=gnu++20)
    target_compile_definitions(pgps4_native PRIVATE PGPS4_ENABLE_FEX_JIT=1)
    if(DEFINED PGPS4_FEX_LIB_DIR)
        target_link_directories(pgps4_native PRIVATE ${PGPS4_FEX_LIB_DIR})
        target_link_libraries(pgps4_native FEXCore)
    endif()
endif()
target_sources(pgps4_native PRIVATE pgps4_fex_bridge.cpp)

# Auto-detect prebuilt FEXCore ARM64 artifact
set(PGPS4_FEX_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/fexcore")
if(EXISTS "${PGPS4_FEX_ROOT}/fex_build/FEXCore/Source/libFEXCore.a")
    message(STATUS "PGPS4: Linking FEXCore ARM64 JIT + dependencies")
    file(GLOB_RECURSE PGPS4_FEX_LIBS "${PGPS4_FEX_ROOT}/fex_build/*.a")
    list(SORT PGPS4_FEX_LIBS)
    target_compile_features(pgps4_native PRIVATE cxx_std_20)
    target_compile_options(pgps4_native PRIVATE -std=gnu++20)
    target_compile_definitions(pgps4_native PRIVATE PGPS4_ENABLE_FEX_JIT=1)
    target_include_directories(pgps4_native PRIVATE
        "${PGPS4_FEX_ROOT}/fex_src/FEXCore/include"
        "${PGPS4_FEX_ROOT}/fex_build/include"
        "${PGPS4_FEX_ROOT}/fex_src/External/fmt/include"
        "${PGPS4_FEX_ROOT}/fex_src/FEXHeaderUtils"
        "${PGPS4_FEX_ROOT}/fex_src/External/unordered_dense/include"
    )
    target_link_libraries(pgps4_native
        -Wl,--start-group ${PGPS4_FEX_LIBS} -Wl,--end-group
        ${log-lib} android dl z m
    )
endif()
