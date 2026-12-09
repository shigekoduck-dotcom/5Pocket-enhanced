// What active.conf is allowed to say. The parser decides which driver the renderer opens, so
// a value it should refuse (a relative directory, a library name with a path in it) must not
// survive parsing: that is what keeps the selection inside the app's own storage.
#include "gpu_driver_config.h"

#include <cassert>
#include <string>

using recomp::gpu::config::Config;
using recomp::gpu::config::parse;

int main() {
    // A file written by GpuDriverStore for a selected driver.
    {
        const Config c = parse(
            "# written by GpuDriverStore\n"
            "label=Turnip 25.0.3\n"
            "driver_dir=/data/user/0/dev.recompbootstrap.smoke/files/gpu_drivers/turnip-25.0.3\n"
            "driver_lib=libvulkan_freedreno.so\n"
            "hook_dir=/data/app/~~ab==/dev.recompbootstrap.smoke-cd==/lib/arm64\n"
            "tmp_dir=/data/user/0/dev.recompbootstrap.smoke/files/gpu_drivers/.tmp\n"
            "redirect_dir=/data/user/0/dev.recompbootstrap.smoke/files/gpu_drivers/turnip-25.0.3\n");
        assert(c.wantsCustom());
        assert(c.label == "Turnip 25.0.3");
        assert(c.driverLib == "libvulkan_freedreno.so");
        // The trailing slash adrenotools documents is added here, not asked of Java.
        assert(c.driverDir.back() == '/');
        assert(c.hookDir.back() == '/');
        assert(c.redirectDir.back() == '/');
        assert(c.driverDir == "/data/user/0/dev.recompbootstrap.smoke/files/gpu_drivers/turnip-25.0.3/");
    }

    // The system driver: the file says so, or says nothing usable.
    {
        assert(!parse("").wantsCustom());
        assert(!parse("# nothing selected\n").wantsCustom());
        assert(!parse("label=System driver\n").wantsCustom());
        assert(!parse("driver_dir=/data/files/gpu_drivers/turnip\n").wantsCustom());   // no library named
        assert(!parse("driver_lib=libvulkan_freedreno.so\n").wantsCustom());           // no directory named
    }

    // Values that must not survive.
    {
        // A relative directory would be read against whatever the process' working directory
        // happens to be.
        assert(parse("driver_dir=gpu_drivers/turnip\ndriver_lib=libvulkan_freedreno.so\n").driverDir.empty());
        // '..' would walk out of the app's files directory.
        assert(parse("driver_dir=/data/user/0/app/files/../../../vendor/lib64\n").driverDir.empty());
        // A library name with a path in it would name a file outside the driver directory.
        assert(parse("driver_lib=../../../../vendor/lib64/hw/vulkan.adreno.so\n").driverLib.empty());
        assert(parse("driver_lib=/vendor/lib64/hw/vulkan.adreno.so\n").driverLib.empty());
        assert(parse("driver_lib=.\n").driverLib.empty());
        assert(parse("driver_lib=..\n").driverLib.empty());
        // Refusing one value does not discard the rest of the file.
        const Config mixed = parse("driver_dir=relative/path\ndriver_lib=libvulkan_freedreno.so\nlabel=Turnip\n");
        assert(mixed.driverDir.empty());
        assert(mixed.driverLib == "libvulkan_freedreno.so");
        assert(mixed.label == "Turnip");
        assert(!mixed.wantsCustom());   // and with no directory, no custom driver is opened
    }

    // Shapes a hand-edited file can have: spaces, CRLF, a missing final newline, an unknown key
    // (so a file from a newer build still reads), and '=' inside a value.
    {
        const Config c = parse(
            "  label  =  Turnip 25.0.3  \r\n"
            "\r\n"
            "future_key=whatever\r\n"
            "driver_dir =/data/files/gpu_drivers/t\r\n"
            "driver_lib= libvulkan_freedreno.so \r\n"
            "hook_dir=/data/app/~~a=b==/lib/arm64");
        assert(c.label == "Turnip 25.0.3");
        assert(c.driverDir == "/data/files/gpu_drivers/t/");
        assert(c.driverLib == "libvulkan_freedreno.so");
        assert(c.hookDir == "/data/app/~~a=b==/lib/arm64/");   // the '=' in the path is kept
        assert(c.wantsCustom());
    }

    // A line without '=' is skipped, not treated as a key.
    {
        const Config c = parse("garbage\ndriver_lib=libvulkan_freedreno.so\n");
        assert(c.driverLib == "libvulkan_freedreno.so");
    }
    return 0;
}
