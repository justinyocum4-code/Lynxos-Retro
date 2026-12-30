# Lynxos Retro — native player bridges.
# Plain C11, no C++. Warnings are not errors on the first build: the
# NDK is the only compiler for these files, so a warning must never
# sink a build the way an error would.
cmake_minimum_required(VERSION 3.22.1)
project("lynxos_native_bridges")

set(CMAKE_C_STANDARD 11)

add_library(lynxos_n64_jni SHARED lynxos_n64_jni.c)

# v2.1.36: the Dreamcast bridge — the N64 bridge's design carried
# over for the Flycast core (see lynxos_dc_jni.c's header).
add_library(lynxos_dc_jni SHARED lynxos_dc_jni.c)

# v1.4.9: keep debug info in the bridge .so files so the crash
# recorder's backtrace offsets resolve with addr2line. AGP would
# otherwise strip them in the release build (see doNotStrip in the
# workflow's build.gradle). The prebuilt cores ship stripped and
# stay that way.
target_compile_options(lynxos_n64_jni PRIVATE -g)
target_compile_options(lynxos_dc_jni PRIVATE -g)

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

target_link_libraries(lynxos_dc_jni
    ${log-lib}
    ${android-lib}
    ${egl-lib}
    ${gles-lib}
    dl)
