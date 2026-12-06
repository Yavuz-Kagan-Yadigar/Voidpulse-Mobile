cmake_minimum_required(VERSION 3.22.1)
project(voidpulse_audio)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

# ── TagLib ───────────────────────────────────────────────────────────────────
# Built from source rather than pulled as a prebuilt: we need it to read and
# write through a file descriptor (Android hands us one from SAF, never a
# path), which means compiling our own IOStream against its headers.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_BINDINGS OFF CACHE BOOL "" FORCE)
set(BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(WITH_ZLIB ON CACHE BOOL "" FORCE)
add_subdirectory(third_party/taglib EXCLUDE_FROM_ALL)

# ── libsoxr ──────────────────────────────────────────────────────────────────
# The resampler the desktop uses (resampler.py drives the same library through
# python-soxr), built here from the upstream 0.1.3 sources with a hand-written
# soxr-config.h -- see third_party/soxr/src/soxr-config.h for which engines are
# enabled and why. Upstream's own CMake pulls in coefficient generators that
# have to run on the host, which cross-compiling cannot do.
set(SOXR_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/soxr/src)
add_library(soxr STATIC
    ${SOXR_ROOT}/soxr.c
    ${SOXR_ROOT}/data-io.c
    ${SOXR_ROOT}/dbesi0.c
    ${SOXR_ROOT}/filter.c
    ${SOXR_ROOT}/fft4g64.c
    ${SOXR_ROOT}/fft4g.c
    ${SOXR_ROOT}/cr.c
    ${SOXR_ROOT}/cr32.c
    ${SOXR_ROOT}/fft4g32.c
    ${SOXR_ROOT}/cr32s.c
    ${SOXR_ROOT}/fft4g32s.c
    ${SOXR_ROOT}/util32s.c)
target_compile_definitions(soxr PRIVATE SOXR_LIB)
target_include_directories(soxr PUBLIC ${SOXR_ROOT})
# The SIMD translation units are compiled for the vector unit; soxr checks at
# runtime (should_use_simd32) before calling into them, so this does not raise
# the ABI's baseline.
if(ANDROID_ABI STREQUAL "x86_64" OR ANDROID_ABI STREQUAL "x86")
    set_source_files_properties(
        ${SOXR_ROOT}/cr32s.c ${SOXR_ROOT}/fft4g32s.c ${SOXR_ROOT}/util32s.c
        PROPERTIES COMPILE_OPTIONS "-msse3")
endif()

# ── libebur128 ───────────────────────────────────────────────────────────────
# EBU R128 loudness, for ReplayGain analysis of files that carry no gain tag.
# One C file plus a header; upstream's CMake only adds packaging around it.
set(EBUR128_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/ebur128)
add_library(ebur128 STATIC ${EBUR128_ROOT}/ebur128.c)
target_include_directories(ebur128 PUBLIC ${EBUR128_ROOT} ${EBUR128_ROOT}/queue)

add_library(voidpulse_audio SHARED
    audio_probe.cpp
    bitperfect_output.cpp
    ebur128_jni.cpp
    soxr_jni.cpp
    tag_io.cpp)

# TagLib only publishes INSTALL_INTERFACE include paths, which apply to an
# installed copy rather than one consumed from the build tree -- so consuming
# it in-tree means collecting the header directories ourselves. Derived from
# the headers on disk rather than hardcoded, so a TagLib upgrade that moves
# files does not silently break the build.
set(TAGLIB_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/taglib)
file(GLOB_RECURSE TAGLIB_HEADERS ${TAGLIB_ROOT}/taglib/*.h)
set(TAGLIB_INCLUDE_DIRS "")
foreach(header ${TAGLIB_HEADERS})
    get_filename_component(dir ${header} DIRECTORY)
    list(APPEND TAGLIB_INCLUDE_DIRS ${dir})
endforeach()
list(REMOVE_DUPLICATES TAGLIB_INCLUDE_DIRS)

target_include_directories(voidpulse_audio PRIVATE
    ${TAGLIB_ROOT}                                   # for <taglib/fileref.h>
    ${TAGLIB_INCLUDE_DIRS}                           # for its internal <tfile.h>
    ${CMAKE_CURRENT_BINARY_DIR}/third_party/taglib   # generated taglib_config.h
)

target_link_libraries(voidpulse_audio
    oboe::oboe
    ebur128
    soxr
    tag
    z
    android
    log)
