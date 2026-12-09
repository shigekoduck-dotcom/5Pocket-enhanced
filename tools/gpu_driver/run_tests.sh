#!/bin/sh
# The custom GPU driver tests, run on this computer -- no phone, no driver, no Android SDK.
#
#   tools/gpu_driver/run_tests.sh
#
# What they cover: what a driver package may and may not say (the parsing that decides which library
# the renderer loads), what installing and selecting one writes, and where A moves the selection.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
work=${TMPDIR:-/tmp}/fivepocket-gpu-tests
rm -rf "$work"
mkdir -p "$work"

echo "== the loader's config parsing (C++) =="
${CXX:-c++} -std=c++17 -I "$root/android/app/src/main/cpp" -Wall -Wextra -Wpedantic -Werror \
    -o "$work/gpu_driver_config_test" "$root/android/tests/gpu_driver_config_test.cpp"
"$work/gpu_driver_config_test"
echo "PASS gpu_driver_config_test"

echo "== installing, selecting and the About sections (Java) =="
javac -nowarn -d "$work/classes" \
    "$root/android/app/src/main/java/dev/recompbootstrap/smoke/JsonLite.java" \
    "$root/android/app/src/main/java/dev/recompbootstrap/smoke/AtomicFiles.java" \
    "$root/android/app/src/main/java/dev/recompbootstrap/smoke/GpuDriverPackage.java" \
    "$root/android/app/src/main/java/dev/recompbootstrap/smoke/GpuDriverStore.java" \
    "$root/android/app/src/main/java/dev/recompbootstrap/smoke/GpuDriverAbout.java" \
    "$root/android/app/src/main/java/dev/recompbootstrap/smoke/GpuDriverStatus.java" \
    "$root/android/tests/GpuDriverStoreTest.java" \
    "$root/android/tests/GpuDriverAboutTest.java"
java -ea -cp "$work/classes" dev.recompbootstrap.smoke.GpuDriverStoreTest
java -ea -cp "$work/classes" dev.recompbootstrap.smoke.GpuDriverAboutTest

echo "== the Vulkan forwarding layer generates and compiles =="
# The NDK's headers are the ones the app is built against, so the layer is generated and compiled
# with the NDK's own clang: a host compiler cannot use that sysroot (its headers would shadow the
# host's libc and nothing would compile). Without an NDK, a standalone set of Vulkan headers in
# VULKAN_HEADERS compiles with the host compiler instead, and without either this is skipped.
headers=""
compiler=""
compile_flags=""
for prebuilt in linux-x86_64 darwin-x86_64 darwin-arm64; do
    ndk_sysroot="${ANDROID_NDK_HOME:-}/toolchains/llvm/prebuilt/$prebuilt/sysroot/usr/include"
    ndk_clang="${ANDROID_NDK_HOME:-}/toolchains/llvm/prebuilt/$prebuilt/bin/clang++"
    if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -f "$ndk_sysroot/vulkan/vulkan_core.h" ] && [ -x "$ndk_clang" ]; then
        headers=$ndk_sysroot
        compiler=$ndk_clang
        compile_flags="--target=aarch64-none-linux-android26"
        break
    fi
done
if [ -z "$headers" ] && [ -n "${VULKAN_HEADERS:-}" ] && [ -f "${VULKAN_HEADERS}/vulkan/vulkan_core.h" ]; then
    headers=$VULKAN_HEADERS
    compiler=${CXX:-c++}
fi
if [ -z "$headers" ]; then
    echo "SKIP: set ANDROID_NDK_HOME to an NDK, or VULKAN_HEADERS to a folder holding vulkan/vulkan_core.h"
else
    python3 "$root/tools/gpu_driver/gen_vk_shim.py" --headers "$headers/vulkan" \
        --symbols "$root/tools/gpu_driver/vk_entry_points.txt" --out-dir "$work/shim"
    # shellcheck disable=SC2086
    "$compiler" $compile_flags -std=c++20 -I "$headers" -I "$root/android/app/src/main/cpp" \
        -Wall -Wextra -Wpedantic -Werror -c "$work/shim/vk_shim.cpp" -o "$work/vk_shim.o"
    echo "PASS the forwarding layer compiles"
fi

echo
echo "All GPU driver tests passed."
