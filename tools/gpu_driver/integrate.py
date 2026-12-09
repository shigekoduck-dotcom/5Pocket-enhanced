#!/usr/bin/env python3
"""Adds custom GPU driver support to one of the app trees.

The published APKs are built from the edition trees (editions/README.md), each of which carries its
own copy of the app's sources. This script applies the same change to whichever tree it is given, so
the three trees do not have to be edited by hand and cannot drift apart:

  python3 tools/gpu_driver/integrate.py editions/single-screen/android
  python3 tools/gpu_driver/integrate.py editions/thor-edition/android

What it changes, all of it described in android/app/src/main/cpp/gpu_driver.h:

  * copies the driver classes and the native loader in
  * adds two sections to the About tab: GPU Driver (A moves the selection on) and
    Install GPU Driver (A opens the file chooser)
  * the game window's loader opens the renderer in the selected driver's linker namespace
  * the app's own Vulkan calls go through the generated forwarding layer
  * Gradle: useLegacyPackaging, which adrenotools needs to find its hook library

Running it twice is a no-op: every change is checked for first. It fails loudly rather than writing
half a change, so a tree that has moved on upstream reports which anchor it could not find.
"""

import argparse
import pathlib
import re
import shutil
import sys

JAVA_FILES = ["GpuDriverPackage.java", "GpuDriverStore.java", "GpuDriverAbout.java",
              "GpuDriverStatus.java", "GpuDriverRoute.java"]
CPP_FILES = ["gpu_driver.h", "gpu_driver.cpp", "gpu_driver_config.h", "gpu_driver_app_dir.cpp"]

ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE_JAVA = ROOT / "android/app/src/main/java/dev/recompbootstrap/smoke"
SOURCE_CPP = ROOT / "android/app/src/main/cpp"
SOURCE_LOADER = ROOT / "android/app/src/debug/cpp/private_trace_jni.cpp"


class Failed(Exception):
    pass


def widened(signature: str, extra: str) -> str:
    """The same method signature with extra parameters added before its closing parenthesis.

    The signatures differ between the trees (one takes gpuTryAnyway, another does not), so they are
    widened at the parenthesis rather than by matching their text.
    """
    close = signature.rfind(")")
    if close < 0:
        raise Failed(f"cannot widen a signature without a parenthesis: {signature!r}")
    return signature[:close] + ", " + extra + signature[close:]


def replace_once(text, old, new, what):
    """One replacement that must apply exactly once, or the tree has moved on."""
    if new in text:
        return text, False
    if text.count(old) != 1:
        raise Failed(f"{what}: expected one place to change, found {text.count(old)}")
    return text.replace(old, new, 1), True


def patch(path: pathlib.Path, changes, label):
    text = original = path.read_text()
    for old, new, what in changes:
        text, _ = replace_once(text, old, new, f"{label}: {what}")
    if text != original:
        path.write_text(text)
        return True
    return False


def about_sections(shell_pages: str):
    """The index the two new About sections get: the length of the existing list."""
    match = re.search(r"static final String\[\] ABOUT_SECTIONS = \{(.*?)\};", shell_pages, re.S)
    if not match:
        raise Failed("ShellPages: ABOUT_SECTIONS not found")
    entries = [part.strip() for part in match.group(1).split(",") if part.strip()]
    return match, len(entries)


def patch_shell_pages(path: pathlib.Path):
    text = path.read_text()
    if "ABOUT_GPU_DRIVER" in text:
        return False
    match, count = about_sections(text)
    # the two new sections, after the ones the tree already has
    text = text[:match.end(1)] + ",\n            GpuDriverAbout.SECTION, GpuDriverAbout.INSTALL_SECTION" + text[match.end(1):]
    constants = re.search(r"(static final int ABOUT_APP = 0[^;]*);", text, re.S)
    if not constants:
        raise Failed("ShellPages: the ABOUT_* constants were not found")
    text = (text[:constants.end(1)]
            + f",\n            ABOUT_GPU_DRIVER = {count}, ABOUT_GPU_INSTALL = {count + 1}"
            + text[constants.end(1):])

    # The prompt for each new section, in the widest about() overload: a new overload is added so
    # that every existing caller and test keeps working.
    overloads = re.findall(r"    static void about\(MenuScenes\.Page page, ShellNav nav, List<String> lines, int scroll([^)]*)\) \{",
                           text)
    if not overloads:
        raise Failed("ShellPages: about() was not found")
    widest = max(overloads, key=len)
    signature = f"    static void about(MenuScenes.Page page, ShellNav nav, List<String> lines, int scroll{widest}) {{"
    forwarded = ", ".join(part.strip().split()[-1] for part in widest.split(",") if part.strip())
    call = f"page, nav, lines, scroll{', ' + forwarded if forwarded else ''}"
    new_signature = (
        "    /**\n"
        "     * As above, with the two GPU driver sections.\n"
        "     *\n"
        "     * driversToStep: A on the GPU Driver section would move the selection on (a driver is\n"
        "     * installed); driverInstallable: A on the Install GPU Driver section would open the file\n"
        "     * chooser. Each prompt is left off while its A does nothing, as the Captures prompt is.\n"
        "     */\n"
        f"{signature}\n"
        f"        about({call}, false, false);\n"
        "    }\n\n"
        + widened(signature, "boolean driversToStep, boolean driverInstallable")
    )
    text, _ = replace_once(text, signature, new_signature, "ShellPages: the widest about() overload")

    prompt = """        if (level == ShellNav.COLUMN && section == ABOUT_GPU_DRIVER) {
            if (driversToStep) page.prompts.add(select(GpuDriverAbout.PROMPT_NEXT));
        } else if (level == ShellNav.COLUMN && section == ABOUT_GPU_INSTALL) {
            if (driverInstallable) page.prompts.add(select(GpuDriverAbout.PROMPT_INSTALL));
        } else if (level == ShellNav.COLUMN && section == ABOUT_CAPTURES) {"""
    text, _ = replace_once(text, "        if (level == ShellNav.COLUMN && section == ABOUT_CAPTURES) {",
                           prompt, "ShellPages: the Captures prompt")
    path.write_text(text)
    return True


def patch_about_screen(path: pathlib.Path):
    if "GpuDriverAbout" in path.read_text():
        return False
    body = (SOURCE_JAVA / "AboutScreen.java").read_text()
    # The driver methods are taken from the tree they were written in, so the three trees run the
    # same code rather than three hand-typed copies of it.
    start = body.index("    /** The driver store for this app's own storage")
    end = body.index("    /** The same test the settings tab uses for its input option")
    methods = body[start:end]

    text = path.read_text()
    changes = [
        ("import java.io.File;\nimport java.io.IOException;",
         "import android.net.Uri;\nimport java.io.File;\nimport java.io.IOException;\nimport java.io.InputStream;",
         "imports"),
        ("    /** Captures: {pictures, bytes, not yet in the shared folder}; null while they are counted. */",
         "    /** The custom GPU drivers on this phone; null while they are read (GpuDriverAbout.READING). */\n"
         "    private List<GpuDriverStore.Installed> drivers;\n"
         "    /** The selected driver's folder name, \"\" for the system driver. */\n"
         "    private String driverSelected = \"\";\n"
         "    private boolean installingDriver;\n"
         "    /** What the last install on this visit said, or null. */\n"
         "    private String driverMessage;\n"
         "    /** The loader's line from the last game start, or null when the game has not run yet. */\n"
         "    private String driverStatus;\n"
         "    /** Captures: {pictures, bytes, not yet in the shared folder}; null while they are counted. */",
         "the driver fields"),
        ("    /** The same test the settings tab uses for its input option",
         methods + "    /** The same test the settings tab uses for its input option",
         "the driver methods"),
        ("            case ShellPages.ABOUT_CAPTURES: return captures;",
         "            case ShellPages.ABOUT_CAPTURES: return captures;\n"
         "            case ShellPages.ABOUT_GPU_DRIVER: return gpuDriver;\n"
         "            case ShellPages.ABOUT_GPU_INSTALL: return gpuInstall;",
         "the section texts"),
    ]
    text = patch_text(text, changes, path)

    # sectionText gains an overload rather than changing the one the tests call.
    old = re.search(r"    static String sectionText\(int section, String versionLine, String codeLine, "
                    r"String namesBlock, boolean ship,?\s*\n?\s*String captures\) \{", text)
    if not old:
        raise Failed("AboutScreen: the six-argument sectionText was not found")
    new = (old.group(0)
           + "\n        return sectionText(section, versionLine, codeLine, namesBlock, ship, captures,\n"
             "                GpuDriverAbout.text(new java.util.ArrayList<GpuDriverStore.Installed>(), \"\", null),\n"
             "                GpuDriverAbout.installText(false, null));\n"
             "    }\n\n"
             "    /** As above, with the two GPU driver sections' texts (GpuDriverAbout). */\n"
           + widened(old.group(0), "String gpuDriver, String gpuInstall"))
    text = text[:old.start()] + new + text[old.end():]

    # the texts, and the two sections acting on A instead of scrolling. The call is written
    # differently in each tree (one line in the editions, wrapped in the development tree), so it is
    # matched by its arguments rather than by its layout.
    call = re.search(r"sectionText\(section, versionLine, codeLine, namesBlock, ship,\s*\n?\s*"
                     r"CaptureAbout\.text\(captures, copyingCaptures, captureResult\)\)", text)
    if not call:
        raise Failed("AboutScreen: the call that builds a section's text was not found")
    text = (text[:call.end()]
            .removesuffix(")")
            + ",\n                    GpuDriverAbout.text(drivers, driverSelected, driverStatus),\n"
              "                    GpuDriverAbout.installText(installingDriver, driverMessage))"
            + text[call.end():])
    text = re.sub(r"(return section != ShellPages\.ABOUT_SELF_TEST && section != ShellPages\.ABOUT_CAPTURES)",
                  r"\1\n                && section != ShellPages.ABOUT_GPU_DRIVER && section != ShellPages.ABOUT_GPU_INSTALL",
                  text, count=1)
    text = re.sub(r"ShellPages\.about\(page, nav, shown, scroll(.*?)\);",
                  lambda m: f"ShellPages.about(page, nav, shown, scroll{m.group(1)}, driversToStep(), driverInstallable());",
                  text, count=1)

    # reading the installed drivers when the tab is entered
    text, _ = replace_once(
        text,
        "        captureResult = null;",
        "        final GpuDriverStore driverStore = driverStore();\n"
        "        final List<GpuDriverStore.Installed>[] listedDrivers = newListHolder();\n"
        "        final String[] selectedDriver = new String[1];\n"
        "        final String[] lastDriverStatus = new String[1];\n"
        "        captureResult = null;\n"
        "        driverMessage = null;   // a new visit: the last install's sentence has been read",
        "AboutScreen: the start of a visit")
    text, _ = replace_once(
        text,
        "                counted[0] = countCaptures(activity, new File(filesDir, CaptureStore.FOLDER));",
        "                // A directory listing in this app's own storage: nothing here opens Vulkan.\n"
        "                try {\n"
        "                    listedDrivers[0] = driverStore.list();\n"
        "                    selectedDriver[0] = driverStore.selected();\n"
        "                    lastDriverStatus[0] = GpuDriverStatus.read(filesDir);\n"
        "                } catch (RuntimeException unreadable) {\n"
        "                    listedDrivers[0] = new java.util.ArrayList<GpuDriverStore.Installed>();\n"
        "                    selectedDriver[0] = \"\";\n"
        "                }\n"
        "                counted[0] = countCaptures(activity, new File(filesDir, CaptureStore.FOLDER));",
        "AboutScreen: the background read")
    # The result of that read, handed to the fields the sections show. "captures = counted[0];"
    # appears again in the copy's own re-count, so only the first one -- this visit's -- is changed.
    kept = "captures = counted[0];"
    at = text.find(kept)
    if at < 0:
        raise Failed("AboutScreen: the line that takes the read's result was not found")
    text = (text[:at] + kept
            + "\n                drivers = listedDrivers[0];"
              "\n                driverSelected = selectedDriver[0] == null ? \"\" : selectedDriver[0];"
              "\n                driverStatus = lastDriverStatus[0];"
            + text[at + len(kept):])
    path.write_text(text)
    return True


def patch_text(text, changes, path):
    for old, new, what in changes:
        text, _ = replace_once(text, old, new, f"{path.name}: {what}")
    return text


def patch_launcher_screen(path: pathlib.Path):
    return patch(path, [
        ("""        } else if (tab == ShellNav.ABOUT && nav.column(ShellNav.ABOUT) == ShellPages.ABOUT_CAPTURES) {""",
         """        } else if (tab == ShellNav.ABOUT && nav.column(ShellNav.ABOUT) == ShellPages.ABOUT_GPU_DRIVER) {
            about.nextGpuDriver();      // "Next Driver"; does nothing while no driver is installed
        } else if (tab == ShellNav.ABOUT && nav.column(ShellNav.ABOUT) == ShellPages.ABOUT_GPU_INSTALL) {
            about.installGpuDriver();   // "Choose ZIP": Android's file chooser
        } else if (tab == ShellNav.ABOUT && nav.column(ShellNav.ABOUT) == ShellPages.ABOUT_CAPTURES) {""",
         "the A actions"),
        ("""    @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {
        // This screen starts nothing for a result.
    }""",
         """    @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {
        // The driver ZIP chooser, opened from the About tab's Install GPU Driver section.
        if (requestCode == GpuDriverRoute.CODE) about.onDriverPicked(resultCode, data);
    }""",
         "the chooser's result"),
    ], path.name)


def patch_cmake(path: pathlib.Path, depth: int):
    text = path.read_text()
    if "adrenotools" in text:
        return False
    up = "/".join([".."] * depth)
    source = (SOURCE_CPP / "CMakeLists.txt").read_text()
    block = source[source.index("# ---------------------------------------------------------------------------- custom GPU driver"):
                   source.index("add_library(recomp_bootstrap SHARED")]
    block = block.replace('"${CMAKE_CURRENT_SOURCE_DIR}/../../../../../third_party/adrenotools"',
                          f'"${{CMAKE_CURRENT_SOURCE_DIR}}/{up}/third_party/adrenotools"')
    block = block.replace('"${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tools/gpu_driver"',
                          f'"${{CMAKE_CURRENT_SOURCE_DIR}}/{up}/tools/gpu_driver"')
    text = block + text[text.index("add_library(recomp_bootstrap SHARED"):] if False else \
        text.replace("add_library(recomp_bootstrap SHARED", block + "add_library(recomp_bootstrap SHARED", 1)

    changes = [
        (re.compile(r"(add_library\(recomp_bootstrap SHARED\n(?:.*\n)*?)\)", re.M),
         lambda m: m.group(1) + "    gpu_driver.cpp\n)\n\n"
                   "if(RECOMP_GPU_SHIM)\n"
                   '    target_sources(recomp_bootstrap PRIVATE "${gpu_shim_source}" gpu_driver_app_dir.cpp)\n'
                   "    add_dependencies(recomp_bootstrap recomp_gpu_shim_source)\n"
                   '    target_include_directories(recomp_bootstrap PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")\n'
                   "endif()"),
    ]
    for pattern, repl in changes:
        text, number = pattern.subn(repl, text, count=1)
        if not number:
            raise Failed("CMakeLists: the recomp_bootstrap sources were not found")

    # the self-test library stops linking the system loader when the shim provides the entry points
    text, _ = replace_once(
        text,
        '    "${vulkan_library}"\n)',
        "    adrenotools\n    dl\n)\n"
        "# With the shim in, this library defines the Vulkan entry points itself, so it must not also\n"
        "# link the system loader: linking both would leave which one a call reaches to the linker.\n"
        "if(NOT RECOMP_GPU_SHIM)\n"
        '    target_link_libraries(recomp_bootstrap PRIVATE "${vulkan_library}")\n'
        "endif()",
        "CMakeLists: the self-test library's libraries")
    # the game window's loader
    text = re.sub(r"(add_library\(recomp_private_debug SHARED [^)]*?)\)",
                  r"\1 gpu_driver.cpp)", text, count=1)
    text = re.sub(r'(target_link_libraries\(recomp_private_debug PRIVATE[^)]*?)\)',
                  r"\1 adrenotools)", text, count=1)
    path.write_text(text)
    return True


def patch_loader(path: pathlib.Path):
    source = SOURCE_LOADER.read_text()
    helper_start = source.index("// Custom GPU driver (gpu_driver.h): when the player selected one")
    helper_end = source.index("}\n", source.index("recomp::gpu::statusLine().c_str());")) + 2
    helper = source[helper_start:helper_end]
    text = path.read_text()
    if "useCustomDriverNamespace" in text:
        return False
    text, _ = replace_once(text, '#include "private_trace_arguments.h"',
                           '#include "gpu_driver.h"\n#include "private_trace_arguments.h"',
                           "the loader's includes")
    # The helper goes just before the first exported function, which is the first one that opens
    # the renderer. Every tree has that line; its exact wording is matched loosely.
    anchor = re.search(r'\nextern "C" JNIEXPORT|\nJNIEXPORT', text)
    if not anchor:
        raise Failed("the loader: no exported function to put the namespace helper before")
    text = text[:anchor.start()] + "\n" + helper + text[anchor.start():]
    opens = re.findall(r"( *)android_dlextinfo extension\{\};extension\.flags=ANDROID_DLEXT_USE_LIBRARY_FD;extension\.library_fd=fd;",
                       text)
    if not opens:
        raise Failed("the loader: the renderer's dlopen was not found")
    text = re.sub(r"( *)(android_dlextinfo extension\{\};extension\.flags=ANDROID_DLEXT_USE_LIBRARY_FD;extension\.library_fd=fd;)",
                  r"\1\2\n\1useCustomDriverNamespace(extension,path);", text)
    path.write_text(text)
    return True


def patch_gradle(path: pathlib.Path):
    text = path.read_text()
    if "useLegacyPackaging" in text:
        return False
    note = ("""
    // adrenotools opens a custom GPU driver by loading its hook library from
    // getApplicationInfo().nativeLibraryDir, and Android only unpacks the APK's libraries to that
    // directory when they are stored uncompressed. Without this, a selected driver cannot be opened
    // and the renderer stays on the system driver (gpu_driver.h).
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
""")
    match = re.search(r"\n(    buildTypes \{)", text)
    if not match:
        raise Failed("build.gradle.kts: buildTypes was not found")
    text = text[:match.start(1)] + note.lstrip("\n") + "\n" + text[match.start(1):]
    path.write_text(text)
    return True


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("tree", type=pathlib.Path, help="an app tree's android/ folder")
    args = parser.parse_args()
    tree = args.tree.resolve()
    java = tree / "app/src/main/java/dev/recompbootstrap/smoke"
    cpp = tree / "app/src/main/cpp"
    if not java.is_dir() or not cpp.is_dir():
        sys.exit(f"integrate: {tree} does not look like an app tree")
    # how far the tree's cpp folder is from the repository root, for the vendored paths
    depth = len(cpp.relative_to(ROOT).parts)

    # Atomic: every file this may write is kept, and all of them are put back if any step fails.
    touched = [java / name for name in JAVA_FILES] + [cpp / name for name in CPP_FILES] + [
        java / "ShellPages.java", java / "AboutScreen.java", java / "LauncherScreen.java",
        cpp / "CMakeLists.txt", tree / "app/src/debug/cpp/private_trace_jni.cpp",
        tree / "app/build.gradle.kts"]
    kept = {path: path.read_bytes() for path in touched if path.is_file()}
    absent = [path for path in touched if not path.is_file()]

    done = []
    try:
        for name in JAVA_FILES:
            target = java / name
            if not target.is_file() or target.read_text() != (SOURCE_JAVA / name).read_text():
                shutil.copy2(SOURCE_JAVA / name, target)
                done.append(f"copied {name}")
        for name in CPP_FILES:
            target = cpp / name
            if not target.is_file() or target.read_text() != (SOURCE_CPP / name).read_text():
                shutil.copy2(SOURCE_CPP / name, target)
                done.append(f"copied {name}")
        if patch_shell_pages(java / "ShellPages.java"):
            done.append("ShellPages: two About sections")
        if patch_about_screen(java / "AboutScreen.java"):
            done.append("AboutScreen: the sections and their actions")
        if patch_launcher_screen(java / "LauncherScreen.java"):
            done.append("LauncherScreen: A and the chooser's result")
        if patch_cmake(cpp / "CMakeLists.txt", depth):
            done.append("CMakeLists: adrenotools and the forwarding layer")
        if patch_loader(tree / "app/src/debug/cpp/private_trace_jni.cpp"):
            done.append("the loader: the driver's linker namespace")
        if patch_gradle(tree / "app/build.gradle.kts"):
            done.append("build.gradle.kts: useLegacyPackaging")
    except Exception as problem:   # a missing anchor, and equally a bug in this script
        for path, bytes_ in kept.items():
            path.write_bytes(bytes_)
        for path in absent:
            if path.is_file():
                path.unlink()
        sys.exit(f"integrate: {problem}\nThe tree was put back as it was; nothing is half changed.")

    print(f"integrate: {tree.relative_to(ROOT)}")
    for line in done or ["nothing to do: the tree already has it"]:
        print(f"  {line}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
