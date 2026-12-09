# Custom GPU driver support

A phone's Vulkan driver is part of its system image. On an Adreno phone it is Qualcomm's blob, and
whether GTA V's renderer draws correctly and quickly through it depends on the vendor's build and the
phone maker's choice of version — neither of which a player can change. A Mesa **Turnip** build is an
open Vulkan driver for the same hardware, and on several phones it draws correctly where the blob
does not, or the other way round.

This build can load a driver the player chose, for this app only. Nothing on the phone is replaced,
no root is needed, and the system driver stays the default.

## Using it

**About → Install GPU Driver → A** opens Android's file chooser for a driver ZIP. The packages the
Android emulator community publishes are what this reads: a `meta.json` and the library it names.
Installing does not select.

**About → GPU Driver → A** moves the selection on by one: the system driver, then each installed
driver, then back to the system driver. The section marks the selected one with `>`.

A driver is opened **the next time the game starts**: exit to the launcher and start the game again.

If a driver does not work, select the system driver here again. If the game will not start at all,
the app falls back to the system driver on its own whenever the driver cannot be opened, and
**Settings → Support → Export Diagnostics** carries the loader's line saying what happened:

    [GPU driver] custom label=Turnip 25.0.3 resolved=1 renderer=custom

`renderer=system` on a line that names a custom driver means the driver opened but the renderer did
not get it; the `note=` at the end of the line says why.

## How it works

The app's own code and the game's renderer need two different mechanisms, because the renderer is a
separate library built from `runtime/` by the builder and opened by the app at run time.

**The renderer** (what matters for the game) is opened in the driver's own linker namespace.
`libadrenotools` creates a namespace holding a private, hooked copy of the system Vulkan loader whose
driver lookup is redirected to the chosen file, and the loader then opens the renderer there with
`android_dlopen_ext(ANDROID_DLEXT_USE_NAMESPACE)`
(`android/app/src/debug/cpp/private_trace_jni.cpp`). The renderer's own `libvulkan` reference
resolves inside that namespace, so every Vulkan call it makes reaches the chosen driver without the
renderer knowing anything about this. When no driver is selected, or one cannot be opened, there is no
namespace and the renderer is opened exactly as before.

**The app's own Vulkan calls** (the Graphics Self-Test) can go through a generated forwarding layer:
`tools/gpu_driver/gen_vk_shim.py` reads the NDK's Vulkan headers and writes one forwarding definition
per entry point the tree calls directly (`tools/gpu_driver/vk_entry_points.txt`, 107 of them), each
exporting the historical symbol name and resolving in the selected driver. No call site changed.

It is **off by default** (`RECOMP_GPU_SHIM`), because the app's own libraries have no way to learn
the files directory that holds the selection -- the loader is handed that directory as an argument and
the self-test library is not -- so the layer would resolve to the system driver anyway. Build with
`-DRECOMP_GPU_SHIM=ON` once something sets it (recomp::gpu::setFilesDir), and the self-test then runs
on the selected driver, which is a way to try a driver without starting the game.

| Piece | What it does |
|---|---|
| `GpuDriverStore.java` | the drivers on the phone: install from a ZIP, list, select, remove; writes `active.conf` |
| `GpuDriverPackage.java` | one package's `meta.json`, and what it is not allowed to say |
| `GpuDriverAbout.java` | what the two About sections say, and where A moves the selection |
| `gpu_driver.cpp` | opens the selected driver, or the system one; hands out entry points and the namespace |
| `gpu_driver_config.h` | reads `active.conf` |
| `tools/gpu_driver/gen_vk_shim.py` | writes the forwarding layer from the NDK's headers |
| `tools/gpu_driver/integrate.py` | applies all of this to one app tree (the three trees are separate copies) |
| `third_party/adrenotools/` | the driver loading itself, vendored (BSD-2-Clause, one addition in `patches/adrenotools/`) |

### Where the files are

    files/gpu_drivers/active.conf          what the loader reads
    files/gpu_drivers/selected.txt         the selected driver's folder name, empty for the system driver
    files/gpu_drivers/drivers/<name>/      one unpacked package: meta.json and its library
    files/gpu_drivers/last_status.txt      the loader's line from the last game start

They are in the app's own storage because Android's linker refuses to open a library from anywhere a
player or another app could change it. A driver is installed by being unpacked there, not by being
read from the ZIP each time.

### What a package may not say

The selection decides which library the renderer loads, so the parsing refuses rather than repairs:
a `libraryName` holding a path or not ending in `.so`, a `driver_dir` that is relative or walks out
with `..`, a schema version this build does not know, a package whose `minApi` is above this phone.
A file the group or other users could write is refused before it is opened. The checks and the cases
they cover are in `android/tests/GpuDriverStoreTest.java` and
`android/tests/gpu_driver_config_test.cpp`.

## Building

The APK is built exactly as before (`docs/BUILDING.md`); nothing new has to be fetched. The one new
build requirement is that the Vulkan headers come from the NDK, which the build finds itself.

    cd editions/single-screen/android
    ./gradlew --offline --no-daemon :app:assemblePublic

`useLegacyPackaging = true` is set for the app on purpose: adrenotools loads its hook library from
`getApplicationInfo().nativeLibraryDir`, and Android only unpacks the APK's libraries there when they
are stored uncompressed. Without it a selected driver cannot be opened and the renderer silently
stays on the system driver.

## What this does not do

- It does not make a driver work. A Turnip build for one GPU generation can be wrong or slow on
  another; this only decides which driver is loaded.
- It does not change the phone's driver, or anything outside this app.
- It does not touch the launcher's own graphics check (**About → Unsupported GPU**) or, in the default
  build, the Graphics Self-Test: both report what the phone itself offers and stay on the system driver.
- A driver cannot be swapped while the game runs: Vulkan is opened once per process.
