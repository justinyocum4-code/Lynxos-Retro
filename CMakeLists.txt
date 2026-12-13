# Lynxos Retro — native bridges for the custom libretro players.
# Plain C11, no C++. Warnings are not errors: the NDK is the only
# compiler for these files, so a warning must never sink a build the
# way an error would.
cmake_minimum_required(VERSION 3.22.1)
project("lynxos_native_bridges")

set(CMAKE_C_STANDARD 11)

# Nintendo 64 bridge (lynxos_n64_jni.c) — kept for the N64 player.
add_library(lynxos_n64_jni SHARED lynxos_n64_jni.c)

# PlayStation 2 bridge (v2.0.0): the same architecture for the
# Play! core, built for BOTH ABIs — the TV runs Android in 32-bit
# mode (armeabi-v7a) and is this player's whole reason to exist.
add_library(lynxos_ps2_jni SHARED lynxos_ps2_jni.c)

# v1.4.9: keep debug info in the bridge .so files so the crash
# recorder's backtrace offsets resolve with addr2line. AGP would
# otherwise strip them in the release build (see doNotStrip in the
# workflow's build.gradle). The prebuilt cores ship stripped and
# stay that way.
target_compile_options(lynxos_n64_jni PRIVATE -g)
target_compile_options(lynxos_ps2_jni PRIVATE -g)

find_library(log-lib log)
find_library(android-lib android)
find_library(egl-lib EGL)
find_library(gles-lib GLESv3)

target_link_libraries(lynxos_n64_jni
    ${log-lib}
    ${android-lib}
    ${egl-lib}
    ${gles-lib}
    dl)

target_link_libraries(lynxos_ps2_jni
    ${log-lib}
    ${android-lib}
    ${egl-lib}
    ${gles-lib}
    dl)
