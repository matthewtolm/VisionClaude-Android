# Builds libvc_bergamot.so (JNI, Android) and vc-bergamot-smoke (host/emulator test) on top of
# Mozilla's Bergamot inference engine. BERGAMOT_SOURCE_DIR must point at the `inference/` directory
# of a mozilla/translations checkout at the commit pinned in scripts/build_translation_native.sh.
cmake_minimum_required(VERSION 3.16)
project(vc_bergamot CXX C)

set(BERGAMOT_SOURCE_DIR "" CACHE PATH "mozilla/translations inference/ directory")
if(NOT EXISTS "${BERGAMOT_SOURCE_DIR}/CMakeLists.txt")
  message(FATAL_ERROR "Set BERGAMOT_SOURCE_DIR to mozilla/translations/inference")
endif()

# Engine options: no CUDA, no submodule updates at configure time, bundled PCRE2, library only.
set(GIT_SUBMODULE OFF CACHE BOOL "" FORCE)
set(COMPILE_CUDA OFF CACHE BOOL "" FORCE)
set(SSPLIT_USE_INTERNAL_PCRE2 ON CACHE BOOL "" FORCE)
set(COMPILE_TESTS OFF CACHE BOOL "" FORCE)
set(COMPILE_UNIT_TESTS OFF CACHE BOOL "" FORCE)
if(ANDROID)
  # Marian selects ruy (int8 GEMM + SGEMM) and simd_utils (SSE->NEON) for ARM targets.
  set(BUILD_ARCH armv8-a CACHE STRING "" FORCE)
  set(USE_STATIC_LIBS ON CACHE BOOL "" FORCE)
  # marian-fork sets these for its own directory only; Bergamot's translator sources include the same headers
  # (simd_utils SSE->NEON shims) and fail to compile without them. Upstream only builds those sources for WASM.
  add_compile_definitions(ARM FMA SSE)
  add_compile_options(-flax-vector-conversions)
endif()

# Static engine libraries end up inside a shared JNI library, so everything must be position independent.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_subdirectory(${BERGAMOT_SOURCE_DIR} bergamot EXCLUDE_FROM_ALL)

# The JNI library: always on Android; on the host only with -DVC_HOST_JNI=ON (needs a JDK), so the same
# bergamot_jni.cpp can be exercised from a plain JVM by android-overlay/jvm-checks/TranslationChecks.kt.
option(VC_HOST_JNI "Build libvc_bergamot.so for the host JVM" OFF)
if(ANDROID OR VC_HOST_JNI)
  add_library(vc_bergamot SHARED bergamot_jni.cpp)
  # Only the JNIEXPORT entry points are exported.
  target_compile_options(vc_bergamot PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)
  if(ANDROID)
    target_link_libraries(vc_bergamot PRIVATE bergamot-translator-source log)
    # Export only the JNI entry points; strip; 16 KB pages (required for Android 15+ devices with 16 KB pages).
    target_link_options(vc_bergamot PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -s
                        "-Wl,-z,max-page-size=16384")
  else()
    find_package(JNI REQUIRED)
    target_include_directories(vc_bergamot PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(vc_bergamot PRIVATE bergamot-translator-source)
    target_link_options(vc_bergamot PRIVATE -Wl,--exclude-libs,ALL)
  endif()
endif()

add_executable(vc-bergamot-smoke smoke_test.cpp)
target_link_libraries(vc-bergamot-smoke PRIVATE bergamot-translator-source)
if(ANDROID)
  # Static so it runs under qemu-aarch64 user mode (no /system/bin/linker64) as well as via `adb shell`.
  # Android has no static liblog/libandroid (pulled in by cpuinfo), so link test-only stubs under those names.
  set(VC_STUB_DIR ${CMAKE_BINARY_DIR}/static-stubs)
  add_library(vc_stub_log STATIC android_static_stubs.c)
  add_library(vc_stub_android STATIC android_static_stubs.c)
  set_target_properties(vc_stub_log PROPERTIES OUTPUT_NAME log ARCHIVE_OUTPUT_DIRECTORY ${VC_STUB_DIR})
  set_target_properties(vc_stub_android PROPERTIES OUTPUT_NAME android ARCHIVE_OUTPUT_DIRECTORY ${VC_STUB_DIR})
  add_dependencies(vc-bergamot-smoke vc_stub_log vc_stub_android)
  target_link_directories(vc-bergamot-smoke BEFORE PRIVATE ${VC_STUB_DIR})
  target_link_options(vc-bergamot-smoke PRIVATE -static)
endif()
