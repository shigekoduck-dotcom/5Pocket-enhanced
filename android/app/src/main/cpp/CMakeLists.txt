cmake_minimum_required(VERSION 3.22.1)

project(RecompBootstrap LANGUAGES CXX)

# This source repacks every displayed pixel, including in private debug runs.
# Preserve validation/fences while avoiding an unoptimized per-frame hot loop.
set_source_files_properties(vulkan_smoke.cpp PROPERTIES COMPILE_OPTIONS "-O2")

# ---------------------------------------------------------------------------- custom GPU driver
# Loading a Vulkan driver the player chose instead of the one the phone shipped with. The library
# that does the loading is libadrenotools (third_party/adrenotools, BSD-2-Clause, vendored with one
# addition of ours: patches/adrenotools/0001-expose-driver-namespace.patch). Its four hook libraries
# are SHARED targets, so Gradle packages them into the APK, and adrenotools needs them unpacked at
# getApplicationInfo().nativeLibraryDir -- which is why the app sets useLegacyPackaging = true
# (android/app/build.gradle.kts). Without that the hook cannot be found and the loader falls back to
# the system driver.
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../../../../../third_party/adrenotools" adrenotools)

# The Vulkan entry points this app's own code calls go through a generated forwarding layer, so the
# Graphics Self-Test runs on the selected driver too (the game's renderer is a separate library and
# gets the driver through its linker namespace instead; gpu_driver.h explains both). Turn this off to
# build the app's own Vulkan code against the system driver only.
option(RECOMP_GPU_SHIM "Route this app's own Vulkan calls through the selected GPU driver" OFF)

set(gpu_shim_dir "${CMAKE_CURRENT_BINARY_DIR}/gpu_shim")
set(gpu_shim_source "${gpu_shim_dir}/vk_shim.cpp")
set(gpu_tools "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tools/gpu_driver")

# The Vulkan headers of the NDK this build uses; the generator reads the entry points' real
# signatures from them rather than carrying a copy that could fall behind the NDK.
find_path(recomp_vulkan_include_dir "vulkan/vulkan_core.h"
    PATHS "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
          "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/darwin-x86_64/sysroot/usr/include"
          "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/include"
          "${CMAKE_SYSROOT}/usr/include"
    NO_DEFAULT_PATH)

if(RECOMP_GPU_SHIM AND NOT recomp_vulkan_include_dir)
    message(FATAL_ERROR
        "The GPU driver shim needs the NDK's Vulkan headers and they were not found. Build with "
        "-DRECOMP_GPU_SHIM=OFF for the old behaviour (this app's own Vulkan calls on the system "
        "driver), or pass -Drecomp_vulkan_include_dir=<path holding vulkan/vulkan_core.h>.")
endif()

if(RECOMP_GPU_SHIM)
    find_package(Python3 COMPONENTS Interpreter REQUIRED)
    add_custom_command(
        OUTPUT "${gpu_shim_source}"
        COMMAND "${Python3_EXECUTABLE}" "${gpu_tools}/gen_vk_shim.py"
                --headers "${recomp_vulkan_include_dir}/vulkan"
                --symbols "${gpu_tools}/vk_entry_points.txt"
                --out-dir "${gpu_shim_dir}"
        DEPENDS "${gpu_tools}/gen_vk_shim.py" "${gpu_tools}/vk_entry_points.txt"
        COMMENT "Generating the Vulkan forwarding layer for custom GPU driver support"
        VERBATIM)
    add_custom_target(recomp_gpu_shim_source DEPENDS "${gpu_shim_source}")
endif()

add_library(recomp_bootstrap SHARED
    guest_address_space.cpp
    guest_cooperative_executor.cpp
    guest_execution_guard.cpp
    guest_image_loader.cpp
    guest_import_registry.cpp
    guest_native_initialization.cpp
    guest_thread_environment.cpp
    guest_thread_storage_pool.cpp
    guest_title_environment.cpp
    guest_xex_header.cpp
    smoke_jni.cpp
    smoke_runtime.cpp
    vulkan_smoke.cpp
    xenos_command_stream.cpp
    shader_constant_upload.cpp
    gpu_driver.cpp
)

if(RECOMP_GPU_SHIM)
    target_sources(recomp_bootstrap PRIVATE "${gpu_shim_source}" gpu_driver_app_dir.cpp)
    add_dependencies(recomp_bootstrap recomp_gpu_shim_source)
    target_include_directories(recomp_bootstrap PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
endif()

# The self-test library shares headers with the game runtime, and those use C++20 (std::span, <bit>) since
# September: with C++17 this target no longer compiles (ship week finding, 2026-10-05). Only this target moves to
# C++20; the loader target below keeps the exact flags the installed loader was built with.
target_compile_features(recomp_bootstrap PRIVATE cxx_std_20)
find_package(Threads REQUIRED)
target_link_libraries(recomp_bootstrap PRIVATE Threads::Threads)
target_compile_options(recomp_bootstrap PRIVATE
    -Wall
    -Wextra
    -Wpedantic
)

set_target_properties(recomp_bootstrap PROPERTIES
    CXX_EXTENSIONS OFF
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES
)

target_compile_definitions(recomp_bootstrap PRIVATE VK_USE_PLATFORM_ANDROID_KHR=1)

find_library(android_log_library log REQUIRED)
find_library(android_native_library android REQUIRED)
find_library(vulkan_library vulkan REQUIRED)
target_link_libraries(recomp_bootstrap PRIVATE
    "${android_log_library}"
    "${android_native_library}"
    adrenotools
    dl
)
# With the shim in, this library defines the Vulkan entry points itself and resolves them in the
# selected driver, so it must not also link the system loader: linking both would leave which one a
# call reaches up to the linker. Without the shim it links the system loader as it always did.
if(NOT RECOMP_GPU_SHIM)
    target_link_libraries(recomp_bootstrap PRIVATE "${vulkan_library}")
endif()

# The game window's loader (the library keeps its historical name; the Java classes that load it are
# PrivateTraceActivity and ControllerCheckActivity). Built for every build type since ship week: the shipped app
# starts the game with it. It is a small asset-free adapter; the game library itself is never a CMake source or
# dependency. It reaches the app as a file the app verifies (see ShipFirstRun) and this loader opens.
# Sources and flags are exactly those of the debug-only target it replaces, so that a Debug build of it is the
# installed loader byte for byte except for the linker's build id (checked 2026-10-05).
# gpu_driver.cpp: the loader opens the renderer in the selected driver's linker namespace
# (useCustomDriverNamespace in private_trace_jni.cpp). Its own Vulkan calls stay on the system
# loader: this library only starts the game, and the renderer brings its own driver with it.
add_library(recomp_private_debug SHARED ../../debug/cpp/private_trace_jni.cpp
    guest_address_space.cpp smoke_runtime.cpp vulkan_smoke.cpp gpu_driver.cpp)
target_compile_features(recomp_private_debug PRIVATE cxx_std_17)
target_include_directories(recomp_private_debug PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}"
    "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tools/host_guest_trace")
target_compile_definitions(recomp_private_debug PRIVATE VK_USE_PLATFORM_ANDROID_KHR=1)
target_compile_options(recomp_private_debug PRIVATE -Wall -Wextra -Werror)
target_link_libraries(recomp_private_debug PRIVATE dl Threads::Threads
    "${android_log_library}" "${android_native_library}" "${vulkan_library}" adrenotools)
set_target_properties(recomp_private_debug PROPERTIES CXX_VISIBILITY_PRESET hidden)
# The build that is handed out is not debuggable: nobody can look into its storage, and a game library that
# Android's linker refuses would show only as "REJECT NATIVE RUN". With this option the loader writes three log
# lines (tag RecompPrivateTrace): LIBRARY_OPENED, LIBRARY_OPEN_REFUSED with the linker's reason, and
# LIBRARY_ENTRY_MISSING. Only the ship build type turns it on (app/build.gradle.kts); the debug build's loader
# stays the code every qualified session ran with (ship_checks.sh debug-apk compares it with the installed one).
# The launcher's graphics check (GpuCheck.java; bug report 2026-11-07, Adreno 650): one read-only look at what Vulkan
# device 0 reports for each thing the game's device gate asks. Loaded only by the launcher, never by the game window.
add_library(fivepocket_gpu_check SHARED gpu_check_jni.cpp)
target_compile_features(fivepocket_gpu_check PRIVATE cxx_std_17)
target_compile_options(fivepocket_gpu_check PRIVATE -Wall -Wextra -Werror)
target_link_libraries(fivepocket_gpu_check PRIVATE "${android_log_library}" "${vulkan_library}")
set_target_properties(fivepocket_gpu_check PROPERTIES CXX_VISIBILITY_PRESET hidden)
option(RECOMP_LOADER_OPEN_LOG "The loader logs whether the game library opened, and the linker's reason when it did not" OFF)
if(RECOMP_LOADER_OPEN_LOG)
    target_compile_definitions(recomp_private_debug PRIVATE RECOMP_LOADER_OPEN_LOG=1)
endif()
