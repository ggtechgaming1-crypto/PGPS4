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
