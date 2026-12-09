package dev.recompbootstrap.smoke;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The custom GPU drivers on this phone: what is installed, which one is selected, and the file the
 * renderer's loader reads (gpu_driver.cpp).
 *
 * Layout under the app's files directory, which is the only place Android's linker will open a
 * library from that the app itself wrote:
 *
 *   gpu_drivers/active.conf          what the loader reads; rewritten on every selection
 *   gpu_drivers/selected.txt         the selected driver's folder name, or empty for the system driver
 *   gpu_drivers/drivers/<folder>/    one unpacked package: meta.json and the library it names
 *   gpu_drivers/.tmp/                scratch for an import in flight, and for adrenotools on API < 29
 *
 * Pure Java: the caller passes the two directories it gets from Android (the files directory and
 * getApplicationInfo().nativeLibraryDir), so this class and its test run without a phone.
 */
final class GpuDriverStore {
    /** Entries in one driver ZIP, and the largest file this reads out of it: a Turnip build is a few MiB. */
    private static final int MAX_ENTRIES = 256;
    private static final long MAX_LIBRARY_BYTES = 64L * 1024 * 1024;
    private static final long MAX_META_BYTES = 64L * 1024;

    /** One installed driver. */
    static final class Installed {
        final String folder;
        final GpuDriverPackage meta;
        /** The library's size on disk, for the row's second line. */
        final long bytes;

        Installed(String folder, GpuDriverPackage meta, long bytes) {
            this.folder = folder;
            this.meta = meta;
            this.bytes = bytes;
        }
    }

    /** Why an import was refused; the text is shown to the player as it stands. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        Refused(String message) { super(message); }
    }

    private final File root;
    private final String nativeLibraryDir;

    /**
     * @param filesDir the app's files directory (Context.getFilesDir())
     * @param nativeLibraryDir getApplicationInfo().nativeLibraryDir, where adrenotools' hook library
     *     sits. Without it a custom driver cannot be opened, and the loader stays on the system driver.
     */
    GpuDriverStore(File filesDir, String nativeLibraryDir) {
        this.root = new File(filesDir, "gpu_drivers");
        this.nativeLibraryDir = nativeLibraryDir == null ? "" : nativeLibraryDir;
    }

    File driversDir() { return new File(root, "drivers"); }
    File tempDir() { return new File(root, ".tmp"); }
    File configFile() { return new File(root, "active.conf"); }
    File selectionFile() { return new File(root, "selected.txt"); }

    /** Installed drivers, by name, so the list does not reorder itself between openings. */
    List<Installed> list() {
        List<Installed> out = new ArrayList<Installed>();
        File[] folders = driversDir().listFiles();
        if (folders == null) return out;
        for (File folder : folders) {
            if (!folder.isDirectory()) continue;
            Installed installed = read(folder);
            if (installed != null) out.add(installed);
        }
        Collections.sort(out, new Comparator<Installed>() {
            public int compare(Installed a, Installed b) {
                int byName = a.meta.name.compareToIgnoreCase(b.meta.name);
                return byName != 0 ? byName : a.folder.compareTo(b.folder);
            }
        });
        return out;
    }

    /** One unpacked folder, or null when it does not hold a readable package and its library. */
    private Installed read(File folder) {
        File metaFile = new File(folder, "meta.json");
        if (!metaFile.isFile()) return null;
        try {
            byte[] bytes = readAtMost(metaFile, MAX_META_BYTES);
            GpuDriverPackage meta = GpuDriverPackage.parse(new String(bytes, "UTF-8"));
            File library = new File(folder, meta.libraryName);
            if (!library.isFile()) return null;
            return new Installed(folder.getName(), meta, library.length());
        } catch (IOException | GpuDriverPackage.Invalid e) {
            return null;
        }
    }

    /** The selected driver's folder name, or "" for the system driver. */
    String selected() {
        try {
            if (!selectionFile().isFile()) return "";
            String name = new String(readAtMost(selectionFile(), 1024), "UTF-8").trim();
            if (name.isEmpty() || name.indexOf('/') >= 0 || name.equals(".") || name.equals("..")) return "";
            return new File(driversDir(), name).isDirectory() ? name : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** The selected driver, or null when the system driver is selected (or the selected one is gone). */
    Installed selectedDriver() {
        String folder = selected();
        return folder.isEmpty() ? null : read(new File(driversDir(), folder));
    }

    /**
     * Selects a driver by folder name, or the system driver for "" or null, and rewrites active.conf
     * so the next renderer start uses it. A driver already running is not swapped: Vulkan is opened
     * once per process.
     */
    void select(String folder) throws IOException {
        String name = folder == null ? "" : folder.trim();
        if (!name.isEmpty() && read(new File(driversDir(), name)) == null) {
            name = "";   // asked for a driver that is not installed any more
        }
        root.mkdirs();
        AtomicFiles.write(selectionFile(), name.getBytes("UTF-8"));
        writeConfig();
    }

    /** Removes an installed driver, and falls back to the system driver when it was the selected one. */
    void delete(String folder) throws IOException {
        if (folder == null || folder.isEmpty() || folder.indexOf('/') >= 0
                || folder.equals(".") || folder.equals("..")) {
            return;
        }
        deleteTree(new File(driversDir(), folder));
        if (folder.equals(selected())) select("");
        else writeConfig();
    }

    /**
     * Writes what the loader reads. With the system driver selected it holds only a comment, so a
     * previous selection cannot be left behind in it.
     */
    void writeConfig() throws IOException {
        root.mkdirs();
        Installed driver = selectedDriver();
        StringBuilder out = new StringBuilder();
        out.append("# Written by GpuDriverStore. The renderer's loader (gpu_driver.cpp) reads this.\n");
        if (driver == null) {
            out.append("# No custom driver selected: the renderer uses the system driver.\n");
        } else {
            File folder = new File(driversDir(), driver.folder);
            out.append("label=").append(driver.meta.label()).append('\n');
            out.append("driver_dir=").append(folder.getAbsolutePath()).append('\n');
            out.append("driver_lib=").append(driver.meta.libraryName).append('\n');
            out.append("hook_dir=").append(nativeLibraryDir).append('\n');
            out.append("tmp_dir=").append(tempDir().getAbsolutePath()).append('\n');
            // Mesa drivers read nothing from here, but a blob driver looks for its own files; sending
            // those reads into the driver's own folder keeps them off the vendor's copies.
            out.append("redirect_dir=").append(folder.getAbsolutePath()).append('\n');
        }
        tempDir().mkdirs();
        AtomicFiles.write(configFile(), out.toString().getBytes("UTF-8"));
    }

    /**
     * Unpacks a driver ZIP the player chose: reads meta.json, then the library it names, and leaves
     * them in gpu_drivers/drivers/<folder>. The folder is built in .tmp and moved into place, so a
     * failed or cancelled import never leaves half a driver where the loader could open it. An
     * existing folder with the same name is replaced: re-importing a newer build of the same driver
     * is how a player updates one.
     *
     * @param apiLevel Build.VERSION.SDK_INT, checked against the package's own minApi
     * @return the folder name of the installed driver
     */
    String importZip(InputStream zip, int apiLevel) throws Refused, IOException {
        byte[] meta = null;
        byte[] library = null;
        String libraryName = null;
        GpuDriverPackage parsed = null;
        // One pass: meta.json can come after the library in the ZIP, so the library is kept until
        // meta.json has been read and has named it.
        List<String[]> candidates = new ArrayList<String[]>();   // {entry name, leaf name}
        List<byte[]> candidateBytes = new ArrayList<byte[]>();
        ZipInputStream in = new ZipInputStream(zip);
        int entries = 0;
        ZipEntry entry;
        while ((entry = in.getNextEntry()) != null) {
            if (++entries > MAX_ENTRIES) throw new Refused("That ZIP holds too many files for a driver package.");
            if (entry.isDirectory()) continue;
            String name = entry.getName().replace('\\', '/');
            String leaf = name.substring(name.lastIndexOf('/') + 1);
            if (leaf.isEmpty() || name.startsWith("/") || name.contains("../")) continue;
            if (leaf.equals("meta.json") && meta == null) {
                meta = readAtMost(in, MAX_META_BYTES, "meta.json");
            } else if (leaf.endsWith(".so")) {
                candidates.add(new String[]{name, leaf});
                candidateBytes.add(readAtMost(in, MAX_LIBRARY_BYTES, leaf));
            }
        }
        if (meta == null) throw new Refused("That ZIP has no meta.json, so it is not a driver package.");
        try {
            parsed = GpuDriverPackage.parse(new String(meta, "UTF-8"));
        } catch (GpuDriverPackage.Invalid e) {
            throw new Refused(e.getMessage());
        }
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i)[1].equals(parsed.libraryName)) {
                library = candidateBytes.get(i);
                libraryName = parsed.libraryName;
                break;
            }
        }
        if (library == null) {
            throw new Refused("That ZIP does not hold " + parsed.libraryName + ", the library its meta.json names.");
        }
        if (parsed.minApi > 0 && apiLevel > 0 && apiLevel < parsed.minApi) {
            throw new Refused("That driver needs Android API " + parsed.minApi + "; this phone is API " + apiLevel + ".");
        }

        String folderName = parsed.folderName();
        File staging = new File(tempDir(), "import-" + folderName);
        deleteTree(staging);
        if (!staging.mkdirs()) throw new IOException("cannot make " + staging);
        try {
            writePrivate(new File(staging, libraryName), library);
            writePrivate(new File(staging, "meta.json"), parsed.toJson().getBytes("UTF-8"));
            File target = new File(driversDir(), folderName);
            driversDir().mkdirs();
            deleteTree(target);
            if (!staging.renameTo(target)) throw new IOException("cannot move the driver into place");
        } finally {
            deleteTree(staging);
        }
        return folderName;
    }

    /**
     * A file only this app can read or write. Android's linker refuses to open a library that other
     * users or apps could have changed, and the loader checks for the same thing before it opens one
     * (gpu_driver.cpp), so a driver written any other way would be refused at the point it mattered.
     */
    private static void writePrivate(File target, byte[] content) throws IOException {
        AtomicFiles.write(target, content);
        target.setReadable(false, false);
        target.setWritable(false, false);
        target.setExecutable(false, false);
        target.setReadable(true, true);
        target.setWritable(true, true);
    }

    private static byte[] readAtMost(File file, long limit) throws IOException {
        InputStream in = java.nio.file.Files.newInputStream(file.toPath());
        try {
            return readAtMost(in, limit, file.getName());
        } finally {
            in.close();
        }
    }

    /** Reads a stream, refusing anything over `limit` rather than filling the phone's storage. */
    private static byte[] readAtMost(InputStream in, long limit, String what) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int got;
        while ((got = in.read(buffer)) > 0) {
            total += got;
            if (total > limit) throw new IOException(what + " is larger than this build reads (" + limit + " bytes)");
            out.write(buffer, 0, got);
        }
        return out.toByteArray();
    }

    /** Copies a stream out to a file; used by the screen when it wants no in-memory copy. */
    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int got;
        while ((got = in.read(buffer)) > 0) out.write(buffer, 0, got);
    }

    private static void deleteTree(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        target.delete();
    }
}
