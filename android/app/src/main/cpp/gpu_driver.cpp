#include "gpu_driver.h"

#include "gpu_driver_config.h"

#include <dlfcn.h>
#include <sys/stat.h>

#include <cstdio>
#include <mutex>
#include <set>
#include <string>

#if defined(__ANDROID__)
#include <android/log.h>
#include <adrenotools/driver.h>
#define GPU_LOG(...) __android_log_print(ANDROID_LOG_INFO, "RecompGpuDriver", __VA_ARGS__)
#else
#define GPU_LOG(...) (std::printf(__VA_ARGS__), std::putchar('\n'))
#endif

// Where the selection is read from. setFilesDir() is the normal way; a build that would rather name
// the directory itself can define RECOMP_GPU_FILES_DIR (the host test does). Deliberately no
// fallback to a guessed path: with no directory, the system driver is used.
//
// The app directory helper (runtime/recomp_app_dir.h) is not used here on purpose. This file is
// compiled into the game window's loader, which is built as C++17, and that header needs C++20.

namespace recomp::gpu {
namespace {

constexpr const char *kConfigRelative = "/gpu_drivers/active.conf";
constexpr const char *kSystemLibrary = "libvulkan.so";

std::string line_of(const Status &status);
void writeStatus(const char *files, struct State &s);

/** Set by setFilesDir() before the driver is opened. */
std::string &filesDir() {
    static std::string value;
    return value;
}

struct State {
    std::once_flag once;
    void *handle = nullptr;
    /** struct android_namespace_t * of the custom driver, or nullptr for the system driver. */
    void *driverNs = nullptr;
    void *(*getInstanceProcAddr)(void *, const char *) = nullptr;
    void *instance = nullptr;
    Status status;
    std::mutex missingLock;
    std::set<std::string> missing;
};

State &state() {
    static State value;
    return value;
}

/** The system loader, the behaviour of the upstream build. Never fails in practice. */
void openSystem(State &s, std::string detail) {
    s.handle = ::dlopen(kSystemLibrary, RTLD_NOW | RTLD_LOCAL);
    s.status.resolved = s.handle != nullptr;
    s.status.custom = false;
    s.status.label = "System driver";
    s.status.detail = std::move(detail);
    if (!s.handle) {
        const char *why = ::dlerror();
        s.status.detail = std::string("no-system-driver: ") + (why ? why : "unknown");
    }
    GPU_LOG("GPU_DRIVER system resolved=%u detail=%s", unsigned(s.status.resolved),
            s.status.detail.empty() ? "-" : s.status.detail.c_str());
}

#if defined(__ANDROID__)
/**
 * The player's driver. adrenotools opens a private copy of the system loader in its own
 * linker namespace with the driver's soname patched in, so the copy loads the file from the
 * app's files directory instead of the vendor blob. That needs the hook library, which lives
 * in the APK's native library directory and is only unpacked there when the APK was built
 * with useLegacyPackaging = true (see android/app/build.gradle.kts).
 */
bool openCustom(State &s, const config::Config &config) {
    struct stat info {};
    const std::string library = config.driverDir + config.driverLib;
    if (::stat(library.c_str(), &info) != 0 || !S_ISREG(info.st_mode)) {
        openSystem(s, "driver-file-missing: " + library);
        return false;
    }
    // A driver anyone could overwrite is a driver anyone could use to run their code in this
    // process, and Android's linker refuses such a file anyway. Keeping the check here makes
    // the refusal readable in the support report instead of an opaque dlopen failure.
    if (info.st_mode & (S_IWGRP | S_IWOTH)) {
        openSystem(s, "driver-file-writable-by-others: " + library);
        return false;
    }
    int features = ADRENOTOOLS_DRIVER_CUSTOM;
    const char *redirect = nullptr;
    if (!config.redirectDir.empty()) {
        features |= ADRENOTOOLS_DRIVER_FILE_REDIRECT;
        redirect = config.redirectDir.c_str();
    }
    struct android_namespace_t *ns = nullptr;
    void *handle = ::adrenotools_open_libvulkan_ns(
        RTLD_NOW | RTLD_LOCAL, features,
        config.tmpDir.empty() ? nullptr : config.tmpDir.c_str(),
        config.hookDir.c_str(), config.driverDir.c_str(), config.driverLib.c_str(),
        redirect, nullptr, &ns);
    if (!handle) {
        const char *why = ::dlerror();
        openSystem(s, std::string("custom-driver-refused: ") + (why ? why : "adrenotools returned null"));
        return false;
    }
    s.handle = handle;
    s.driverNs = ns;
    s.status.resolved = true;
    s.status.custom = true;
    if (!ns) {
        // The driver opened but the namespace did not come back: the renderer could then still be
        // opened, but in the app's own namespace, where it would use the system driver. Saying so
        // here is the difference between "the driver did not help" and "the driver was not used".
        s.status.detail = "renderer-stays-on-system-driver: no namespace";
    }
    s.status.label = config.label.empty() ? config.driverLib : config.label;
    GPU_LOG("GPU_DRIVER custom label=%s library=%s", s.status.label.c_str(), library.c_str());
    return true;
}
#endif

void open(State &s) {
#if defined(RECOMP_GPU_FILES_DIR)
    if (filesDir().empty()) filesDir() = RECOMP_GPU_FILES_DIR ? RECOMP_GPU_FILES_DIR : "";
#endif
    const char *files = filesDir().empty() ? nullptr : filesDir().c_str();
    config::Config config;
    const bool present = files && config::read(std::string(files) + kConfigRelative, config);
    const bool wantsCustom = present && config.wantsCustom();
#if defined(__ANDROID__)
    if (wantsCustom) {
        if (config.hookDir.empty()) {
            openSystem(s, "no-hook-dir");   // Java did not write nativeLibraryDir: nothing to patch with.
        } else if (!openCustom(s, config)) {
            // openCustom already fell back and said why.
        }
    } else {
        openSystem(s, {});
    }
#else
    openSystem(s, wantsCustom ? "custom-driver-unsupported-on-host" : std::string{});
#endif
    if (s.handle) {
        s.getInstanceProcAddr = reinterpret_cast<void *(*)(void *, const char *)>(
            ::dlsym(s.handle, "vkGetInstanceProcAddr"));
    }
    writeStatus(files, s);
}

/**
 * Leaves the status line where the launcher's About page and the support ZIP can read it
 * (GpuDriverStatus.java): the game runs in its own process, so a refused custom driver would
 * otherwise show only in logcat. Best effort -- a line that cannot be written changes nothing.
 */
void writeStatus(const char *files, State &s) {
    if (!files) return;
    const std::string path = std::string(files) + "/gpu_drivers/last_status.txt";
    std::FILE *file = std::fopen(path.c_str(), "we");
    if (!file) return;   // no gpu_drivers directory: no driver was ever selected
    const std::string line = line_of(s.status);
    std::fwrite(line.data(), 1, line.size(), file);
    std::fputc('\n', file);
    std::fclose(file);
}

}  // namespace

void setFilesDir(const char *path) {
    if (path && *path) filesDir() = path;
}

void *proc(const char *name) {
    State &s = state();
    std::call_once(s.once, [&s] { open(s); });
    if (!s.handle || !name) return nullptr;
    if (void *symbol = ::dlsym(s.handle, name)) return symbol;
    // Extension entry points are not exported as symbols; the instance knows them.
    if (s.getInstanceProcAddr && s.instance) return s.getInstanceProcAddr(s.instance, name);
    return nullptr;
}

void *driverNamespace() {
    State &s = state();
    std::call_once(s.once, [&s] { open(s); });
    return s.driverNs;
}

void recordInstance(void *instance) {
    State &s = state();
    if (instance) s.instance = instance;
}

void reportMissing(const char *name) {
    if (!name) return;
    State &s = state();
    {
        std::lock_guard lock(s.missingLock);
        if (!s.missing.insert(name).second) return;
    }
    GPU_LOG("GPU_DRIVER_MISSING %s driver=%s", name, s.status.label.empty() ? "-" : s.status.label.c_str());
}

const Status &status() {
    State &s = state();
    std::call_once(s.once, [&s] { open(s); });
    return s.status;
}

std::string statusLine() {
    return line_of(status());
}

namespace {
std::string line_of(const Status &current) {
    std::string line = "[GPU driver] ";
    line += current.custom ? "custom" : "system";
    line += " label=";
    line += current.label.empty() ? "-" : current.label;
    line += " resolved=";
    line += current.resolved ? "1" : "0";
    line += " renderer=";
    line += current.custom && current.detail.empty() ? "custom" : "system";
    if (!current.detail.empty()) {
        line += " note=";
        line += current.detail;
    }
    return line;
}
}  // namespace

}  // namespace recomp::gpu
