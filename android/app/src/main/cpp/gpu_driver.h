// Custom GPU driver support: which Vulkan driver the game's renderer talks to.
//
// Without this, every Vulkan call in the tree is linked against the system loader,
// libvulkan.so, and the system loader only ever opens the driver named by the phone's own
// system properties -- the vendor blob. A player on an Adreno phone whose blob renders
// GTA V wrongly (or slowly) has no way out.
//
// With this, the calls go through the generated shim (tools/gpu_driver/gen_vk_shim.py),
// which asks proc() for each entry point. proc() resolves it in the driver the player
// selected in Settings -> Graphics -> GPU driver, opened with libadrenotools
// (third_party/adrenotools) so a Mesa Turnip build can be loaded from the app's own files
// without root. With no driver selected -- the default -- proc() resolves in the system
// loader and the renderer behaves exactly as the upstream build does.
//
// Java writes the selection to <files>/gpu_drivers/active.conf before the renderer starts
// (GpuDriverStore.java); this code only reads it. Nothing here ever throws: every failure
// falls back to the system loader and is named in the status line, which the support ZIP
// carries.
#pragma once

#include <string>

namespace recomp::gpu {

/**
 * Where to look for the selection: the app's files directory, the only place Android's linker will
 * open a library from that the app itself wrote. Call this before anything else here, from code that
 * knows the directory (the loader is handed it as a JNI argument). Ignored once the driver has been
 * opened, and ignored for a null or empty path.
 *
 * Without it, this falls back to RECOMP_GPU_FILES_DIR when the build defines one, and otherwise uses
 * the system driver -- never a guessed path.
 */
void setFilesDir(const char *path);

/** How the active driver was opened; for the diagnostics line and the launcher's report. */
struct Status {
    bool resolved = false;      //!< A driver is open (custom or system).
    bool custom = false;        //!< The open driver is the player's, not the system's.
    std::string label;          //!< What to show a player: "System driver", "Turnip 25.0.3", ...
    std::string detail;         //!< Empty when nothing went wrong; otherwise why the fallback happened.
};

/**
 * The active driver's function for `name`, or nullptr when the driver does not have it.
 * Opens the driver on the first call. Safe from any thread.
 */
void *proc(const char *name);

/**
 * Called by the shim after a successful vkCreateInstance. Entry points that the driver does
 * not export as symbols (extension entry points) are resolved through this instance.
 * `instance` is a VkInstance; the type is kept out of this header so it needs no Vulkan include.
 */
void recordInstance(void *instance);

/** Called by the shim when an entry point cannot be resolved at all. Logs once per name. */
void reportMissing(const char *name);

/** The active driver, opening it if that has not happened yet. */
const Status &status();

/** The status as one line for the support report and the launcher's graphics block. */
std::string statusLine();

/**
 * The linker namespace the custom driver was loaded into, or nullptr when the system driver is in
 * use (or the driver could not be opened). Opens the driver on the first call.
 *
 * The game's renderer is a separate library that the loader opens, and it links libvulkan itself.
 * Opening it in this namespace is what makes its Vulkan calls reach the custom driver: android's
 * linker resolves its libvulkan to the hooked copy in the namespace rather than the system one.
 * The loader passes this to android_dlopen_ext with ANDROID_DLEXT_USE_NAMESPACE
 * (private_trace_jni.cpp), and opens the renderer the way it always did when this is nullptr.
 *
 * The type is kept out of this header (it is struct android_namespace_t *) so it needs no Android
 * include on the host.
 */
void *driverNamespace();

}  // namespace recomp::gpu
