package dev.recompbootstrap.smoke;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The GPU driver sections of the About tab: what they say, and where A moves the selection. The ring
 * A steps through is the only way a player selects a driver, so it has to reach every installed one
 * and come back to the system driver.
 */
public final class GpuDriverAboutTest {
    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    private static GpuDriverStore.Installed driver(String name, String version) throws Exception {
        String lib = "libvulkan_freedreno.so";
        String meta = "{\"schemaVersion\":1,\"name\":\"" + name + "\",\"vendor\":\"Mesa\","
                + "\"packageVersion\":\"" + version + "\",\"libraryName\":\"" + lib + "\"}";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(bytes);
        zip.putNextEntry(new ZipEntry("meta.json"));
        zip.write(meta.getBytes("UTF-8"));
        zip.closeEntry();
        zip.putNextEntry(new ZipEntry(lib));
        zip.write("bytes".getBytes("UTF-8"));
        zip.closeEntry();
        zip.close();
        File files = Files.createTempDirectory("gpu-about").toFile();
        GpuDriverStore store = new GpuDriverStore(files, "/data/app/lib/arm64");
        String folder = store.importZip(new ByteArrayInputStream(bytes.toByteArray()), 34);
        for (GpuDriverStore.Installed installed : store.list()) {
            if (installed.folder.equals(folder)) return installed;
        }
        throw new AssertionError("the driver did not install");
    }

    public static void main(String[] args) throws Exception {
        // While the drivers are being read, the section says so rather than claiming there are none.
        check(GpuDriverAbout.text(null, "", null).equals(GpuDriverAbout.READING), "reading state");

        // No driver installed: the system driver, and the section says where to get one.
        List<GpuDriverStore.Installed> none = new ArrayList<GpuDriverStore.Installed>();
        String empty = GpuDriverAbout.text(none, "", null);
        check(empty.contains(GpuDriverAbout.NONE_INSTALLED), "says none is installed");
        check(empty.contains("In use at the next start: " + GpuDriverAbout.SYSTEM), "names the system driver");
        check(empty.contains(GpuDriverAbout.WHEN), "says when a change takes effect");
        check(empty.contains(GpuDriverAbout.RISK), "says what to do when a driver does not work");

        // Two drivers installed, the second selected.
        List<GpuDriverStore.Installed> two = new ArrayList<GpuDriverStore.Installed>();
        two.add(driver("Turnip", "25.0.3"));
        two.add(driver("Turnip", "25.1.0"));
        String text = GpuDriverAbout.text(two, two.get(1).folder, null);
        check(text.contains("In use at the next start: Turnip 25.1.0"), "names the selected driver");
        check(text.contains("  > Turnip 25.1.0"), "marks the selected driver");
        check(text.contains("    Turnip 25.0.3"), "does not mark the other one");
        check(text.contains("    " + GpuDriverAbout.SYSTEM), "the system driver is in the list, unmarked");
        check(text.indexOf("  > ") == text.lastIndexOf("  > "), "exactly one driver is marked");

        // With the system driver selected, it is the marked one.
        String system = GpuDriverAbout.text(two, "", null);
        check(system.contains("  > " + GpuDriverAbout.SYSTEM), "the system driver is marked");
        check(system.contains("In use at the next start: " + GpuDriverAbout.SYSTEM), "and named");

        // The loader's line from the last start is shown when there is one.
        check(GpuDriverAbout.text(two, "", "[GPU driver] custom label=Turnip 25.1.0 resolved=1")
                .contains("At the last game start: [GPU driver] custom"), "last status shown");
        check(!GpuDriverAbout.text(two, "", null).contains("At the last game start"), "and left out when there is none");

        // A steps through every driver and returns to the system driver.
        check(GpuDriverAbout.next("", two).equals(two.get(0).folder), "system -> first driver");
        check(GpuDriverAbout.next(two.get(0).folder, two).equals(two.get(1).folder), "first -> second");
        check(GpuDriverAbout.next(two.get(1).folder, two).isEmpty(), "last -> system");
        // With nothing installed, A changes nothing.
        check(GpuDriverAbout.next("", none).isEmpty(), "nothing to step through");
        check(GpuDriverAbout.next(null, two).equals(two.get(0).folder), "no selection behaves as the system driver");
        // A selection whose driver was removed starts the ring again rather than sticking.
        check(GpuDriverAbout.next("removed-driver", two).isEmpty(), "a stale selection returns to the system driver");

        // Stepping all the way round reaches each driver once and comes home.
        String at = "";
        List<String> seen = new ArrayList<String>();
        for (int i = 0; i <= two.size(); i++) {
            at = GpuDriverAbout.next(at, two);
            seen.add(at);
        }
        check(seen.size() == 3 && seen.get(2).isEmpty(), "the ring closes: " + seen);
        check(seen.contains(two.get(0).folder) && seen.contains(two.get(1).folder), "and passes both drivers");

        // The install section.
        check(GpuDriverAbout.installText(true, null).contains(GpuDriverAbout.INSTALLING), "installing state");
        check(GpuDriverAbout.installText(false, null).contains("choose a driver ZIP"), "idle state");
        check(GpuDriverAbout.installText(false, "That ZIP has no meta.json, so it is not a driver package.")
                .startsWith("That ZIP has no meta.json"), "a refusal is shown first");
        check(GpuDriverAbout.installed(null, null, "That ZIP has no meta.json, so it is not a driver package.")
                .contains("no meta.json"), "the refusal is passed through");
        check(GpuDriverAbout.installed(two.get(0).folder, two.get(0), null).startsWith("Turnip 25.0.3 is installed"),
                "and a success names the driver");
        // Installing does not select: the text has to say so, or a player will think it did.
        check(GpuDriverAbout.installText(false, null).contains("not selected by itself"), "says installing does not select");

        System.out.println("PASS GpuDriverAboutTest");
    }
}
