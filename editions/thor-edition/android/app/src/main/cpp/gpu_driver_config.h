// Reading <files>/gpu_drivers/active.conf: the driver the player selected.
//
// Java writes the file (GpuDriverStore.java) and this header reads it. It is a separate
// header so the host test (android/tests/gpu_driver_config_test.cpp) can check the parsing
// -- including the values it has to refuse -- without a phone or a driver.
//
// The file is `key=value` lines; blank lines and lines starting with '#' are skipped, and an
// unknown key is ignored so an older build reads a newer file without failing. A value that
// is not what its key must hold is dropped rather than repaired: a driver directory that is
// not absolute, or a library name with a path in it, would otherwise let the file name a
// library outside the app's own storage.
#pragma once

#include <cstdio>
#include <string>

namespace recomp::gpu::config {

struct Config {
    std::string driverDir;    //!< Holds the driver library. Absolute, with a trailing slash.
    std::string driverLib;    //!< The library's soname, e.g. libvulkan_freedreno.so. No path.
    std::string hookDir;      //!< getApplicationInfo().nativeLibraryDir; adrenotools' hook lives there.
    std::string tmpDir;       //!< Writable scratch for API < 29, where memfd is unavailable.
    std::string redirectDir;  //!< Where the driver's own file reads are sent, when it wants files.
    std::string label;        //!< What to show a player.

    /** A custom driver is wanted only when both the directory and the library name survived. */
    bool wantsCustom() const { return !driverDir.empty() && !driverLib.empty(); }
};

inline std::string trim(const std::string &text) {
    const auto first = text.find_first_not_of(" \t\r\n");
    if (first == std::string::npos) return {};
    const auto last = text.find_last_not_of(" \t\r\n");
    return text.substr(first, last - first + 1);
}

/** A path adrenotools can be handed: absolute, and with the trailing slash it documents. */
inline std::string directory(const std::string &value) {
    std::string path = trim(value);
    if (path.empty() || path.front() != '/') return {};
    if (path.find("/..") != std::string::npos) return {};
    if (path.back() != '/') path += '/';
    return path;
}

/**
 * A soname and nothing else. A value with a slash in it would name a library outside the
 * driver directory, so it is refused rather than cleaned up.
 */
inline std::string soname(const std::string &value) {
    const std::string name = trim(value);
    if (name.empty() || name.find('/') != std::string::npos || name == "." || name == "..") return {};
    return name;
}

/** Applies one `key=value` pair. An unknown key is ignored. */
inline void apply(Config &out, const std::string &key, const std::string &value) {
    if (key == "driver_dir") out.driverDir = directory(value);
    else if (key == "driver_lib") out.driverLib = soname(value);
    else if (key == "hook_dir") out.hookDir = directory(value);
    else if (key == "tmp_dir") out.tmpDir = directory(value);
    else if (key == "redirect_dir") out.redirectDir = directory(value);
    else if (key == "label") out.label = trim(value);
}

/** Parses the whole file's text. */
inline Config parse(const std::string &text) {
    Config out;
    std::size_t at = 0;
    while (at <= text.size()) {
        const auto end = text.find('\n', at);
        const std::string line = trim(text.substr(at, end == std::string::npos ? std::string::npos : end - at));
        if (!line.empty() && line.front() != '#') {
            const auto split = line.find('=');
            if (split != std::string::npos) apply(out, trim(line.substr(0, split)), line.substr(split + 1));
        }
        if (end == std::string::npos) break;
        at = end + 1;
    }
    return out;
}

/** Reads the file at `path`. Returns false when there is no such file: the system driver. */
inline bool read(const std::string &path, Config &out) {
    std::FILE *file = std::fopen(path.c_str(), "re");
    if (!file) return false;
    std::string text;
    char buffer[1024];
    while (std::size_t got = std::fread(buffer, 1, sizeof buffer, file)) text.append(buffer, got);
    std::fclose(file);
    out = parse(text);
    return true;
}

}  // namespace recomp::gpu::config
