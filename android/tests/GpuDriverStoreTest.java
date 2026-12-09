package dev.recompbootstrap.smoke;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Importing and selecting a custom GPU driver: what a driver ZIP must hold, what active.conf says
 * afterwards, and the packages that have to be refused. active.conf decides which library the
 * renderer's loader opens, so a package that could put a path in it, or a half-written import the
 * loader could reach, is the thing these checks are for.
 *
 * Pure Java, like the class it tests: no phone, no driver, no Vulkan.
 */
public final class GpuDriverStoreTest {
    private static final String LIB = "libvulkan_freedreno.so";

    private static byte[] zip(String[][] entries) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZipOutputStream out = new ZipOutputStream(bytes);
        for (String[] entry : entries) {
            out.putNextEntry(new ZipEntry(entry[0]));
            out.write(entry[1].getBytes("UTF-8"));
            out.closeEntry();
        }
        out.close();
        return bytes.toByteArray();
    }

    private static String meta(String name, String version, String library, int minApi) {
        return "{\"schemaVersion\":1,\"name\":\"" + name + "\",\"description\":\"a test driver\","
                + "\"vendor\":\"Mesa\",\"packageVersion\":\"" + version + "\",\"minApi\":" + minApi
                + ",\"libraryName\":\"" + library + "\"}";
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), "UTF-8");
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    /** The message of the Refused this import throws, or null when it is not refused. */
    private static String refusal(GpuDriverStore store, byte[] archive, int api) throws Exception {
        try {
            store.importZip(new ByteArrayInputStream(archive), api);
            return null;
        } catch (GpuDriverStore.Refused e) {
            return e.getMessage();
        }
    }

    public static void main(String[] args) throws Exception {
        File files = Files.createTempDirectory("gpu-driver-test").toFile();
        String nativeLibDir = "/data/app/~~ab==/dev.recompbootstrap.smoke-cd==/lib/arm64";
        GpuDriverStore store = new GpuDriverStore(files, nativeLibDir);

        // Nothing imported yet: the system driver, and a config that names no driver.
        check(store.list().isEmpty(), "no drivers to start with");
        check(store.selected().isEmpty(), "system driver to start with");
        store.writeConfig();
        check(store.configFile().isFile(), "active.conf written");
        check(!read(store.configFile()).contains("driver_dir="), "no driver named in the system config");

        // A driver package as the community publishes them: meta.json plus the library it names.
        String folder = store.importZip(new ByteArrayInputStream(
                zip(new String[][]{{"meta.json", meta("Turnip", "25.0.3", LIB, 27)}, {LIB, "ELF-ish bytes"}})), 34);
        check(folder.equals("Turnip-25.0.3"), "folder name from the package's label, got " + folder);
        List<GpuDriverStore.Installed> installed = store.list();
        check(installed.size() == 1, "one driver installed");
        check(installed.get(0).meta.libraryName.equals(LIB), "library name kept");
        check(installed.get(0).meta.subtitle().equals("Mesa 25.0.3"), "subtitle from vendor and version");
        // Importing does not select: the player chooses, and until then nothing about the renderer changes.
        check(store.selected().isEmpty(), "import does not select");
        check(!read(store.configFile()).contains("driver_dir="), "import does not change the config");

        // Selecting writes what the loader reads.
        store.select(folder);
        String config = read(store.configFile());
        check(store.selected().equals(folder), "selection kept");
        check(config.contains("driver_lib=" + LIB + "\n"), "config names the library");
        check(config.contains("driver_dir=" + new File(store.driversDir(), folder).getAbsolutePath() + "\n"),
                "config names the driver's folder");
        check(config.contains("hook_dir=" + nativeLibDir + "\n"), "config names the hook directory");
        check(config.contains("label=Turnip 25.0.3\n"), "config carries the label");
        check(store.tempDir().isDirectory(), "scratch directory made for api < 29");

        // The loader's parser has to accept what was just written.
        check(config.indexOf("driver_dir=/") > 0, "the driver directory is absolute");

        // A nested package (a ZIP with the files inside a folder) is still read.
        GpuDriverStore nested = new GpuDriverStore(Files.createTempDirectory("gpu-nested").toFile(), nativeLibDir);
        check(nested.importZip(new ByteArrayInputStream(zip(new String[][]{
                {"turnip-25.1/meta.json", meta("Turnip", "25.1", LIB, 0)},
                {"turnip-25.1/" + LIB, "bytes"}})), 34).equals("Turnip-25.1"), "nested package imported");

        // Re-importing the same label replaces it: that is how a player updates a driver.
        String again = store.importZip(new ByteArrayInputStream(
                zip(new String[][]{{"meta.json", meta("Turnip", "25.0.3", LIB, 27)}, {LIB, "newer bytes"}})), 34);
        check(again.equals(folder), "same label replaces the folder");
        check(store.list().size() == 1, "no second copy of the same driver");
        check(read(new File(new File(store.driversDir(), folder), LIB)).equals("newer bytes"), "library replaced");

        // Packages that must be refused.
        check(refusal(store, zip(new String[][]{{LIB, "bytes"}}), 34)
                .contains("no meta.json"), "a ZIP without meta.json is refused");
        check(refusal(store, zip(new String[][]{{"meta.json", meta("T", "1", LIB, 0)}}), 34)
                .contains(LIB), "a ZIP without the library it names is refused");
        check(refusal(store, zip(new String[][]{{"meta.json", meta("T", "1", LIB, 99)}, {LIB, "b"}}), 34)
                .contains("API 99"), "a package needing a newer Android is refused");
        check(refusal(store, zip(new String[][]{{"meta.json",
                "{\"schemaVersion\":9,\"libraryName\":\"" + LIB + "\"}"}, {LIB, "b"}}), 34)
                .contains("version 9"), "an unknown schema version is refused");
        check(refusal(store, zip(new String[][]{{"meta.json", "not json at all"}, {LIB, "b"}}), 34)
                .contains("could not be read"), "unreadable meta.json is refused");
        // A library name with a path in it would name a file outside the driver's folder.
        check(refusal(store, zip(new String[][]{{"meta.json",
                meta("T", "1", "../../../../vendor/lib64/hw/vulkan.adreno.so", 0)}, {LIB, "b"}}), 34)
                .contains("not a path"), "a library name with a path is refused");
        check(refusal(store, zip(new String[][]{{"meta.json", meta("T", "1", "libvulkan_freedreno", 0)}, {LIB, "b"}}), 34)
                .contains(".so"), "a library name that is not a library is refused");
        // A refused import leaves the installed and selected driver alone.
        check(store.list().size() == 1 && store.selected().equals(folder), "refusals change nothing");
        check(store.tempDir().list() == null || store.tempDir().list().length == 0, "no staging left behind");

        // A package whose label has characters a path cannot hold still gets a usable folder.
        GpuDriverStore odd = new GpuDriverStore(Files.createTempDirectory("gpu-odd").toFile(), nativeLibDir);
        String oddFolder = odd.importZip(new ByteArrayInputStream(zip(new String[][]{
                {"meta.json", meta("Turnip / ../ Mesa!", "25.0", LIB, 0)}, {LIB, "b"}})), 34);
        check(oddFolder.indexOf('/') < 0 && !oddFolder.contains(".."), "folder name is a plain name: " + oddFolder);
        check(new File(odd.driversDir(), oddFolder).isDirectory(), "and it is where the driver landed");

        // Deleting the selected driver falls back to the system driver rather than leaving the loader
        // pointed at a library that is gone.
        store.delete(folder);
        check(store.list().isEmpty(), "driver deleted");
        check(store.selected().isEmpty(), "selection fell back to the system driver");
        check(!read(store.configFile()).contains("driver_dir="), "and the config no longer names one");

        // Selecting something that is not installed is the system driver, not a broken config.
        store.select("no-such-driver");
        check(store.selected().isEmpty(), "unknown selection is the system driver");
        check(!read(store.configFile()).contains("driver_dir="), "unknown selection writes no driver");

        System.out.println("PASS GpuDriverStoreTest");
    }
}
