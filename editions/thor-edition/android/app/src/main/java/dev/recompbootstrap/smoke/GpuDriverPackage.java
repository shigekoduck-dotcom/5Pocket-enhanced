package dev.recompbootstrap.smoke;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One custom GPU driver package's meta.json: what the player sees in the list, and the name of the
 * library the loader opens.
 *
 * The fields are the ones the community's Adreno driver packages already carry (the format Yuzu's
 * driver manager established, which every published Turnip build for Android uses), so a driver ZIP
 * a player already has works here unchanged. Unknown fields are ignored; a newer package reads.
 *
 * Pure Java: no Android class, no file access. GpuDriverStore does the unpacking.
 */
final class GpuDriverPackage {
    /** The one schema version this build reads. */
    static final int SCHEMA = 1;
    /** Longest text accepted in a field the player sees, so no package can push the rows apart. */
    private static final int MAX_TEXT = 96;

    /** Shown as the row's label. */
    final String name;
    /** Shown under the label with the vendor; may be empty. */
    final String packageVersion;
    final String vendor;
    final String description;
    /** The soname the loader opens, e.g. libvulkan_freedreno.so. Never holds a path. */
    final String libraryName;
    /** The lowest Android API the package says it supports; 0 when it does not say. */
    final int minApi;

    private GpuDriverPackage(String name, String packageVersion, String vendor, String description,
            String libraryName, int minApi) {
        this.name = name;
        this.packageVersion = packageVersion;
        this.vendor = vendor;
        this.description = description;
        this.libraryName = libraryName;
        this.minApi = minApi;
    }

    /** Why a package was refused; the text is shown to the player as it stands. */
    static final class Invalid extends Exception {
        private static final long serialVersionUID = 1L;
        Invalid(String message) { super(message); }
    }

    /**
     * Reads meta.json. Refuses a package whose schema this build does not know, that names no
     * library, or whose library name is a path: the name is joined to the driver's own folder, so a
     * path in it would name a file somewhere else.
     */
    static GpuDriverPackage parse(String json) throws Invalid {
        Object parsed;
        try {
            parsed = JsonLite.parse(json);
        } catch (JsonLite.ParseException e) {
            throw new Invalid("The driver's meta.json could not be read.");
        }
        if (!(parsed instanceof Map)) throw new Invalid("The driver's meta.json is not a JSON object.");
        @SuppressWarnings("unchecked")
        Map<String, Object> fields = (Map<String, Object>) parsed;

        long schema = number(fields, "schemaVersion", 0);
        if (schema != SCHEMA) {
            throw new Invalid("This driver package is version " + schema + "; this build reads version " + SCHEMA + ".");
        }
        String library = text(fields, "libraryName", "");
        if (library.isEmpty()) throw new Invalid("The driver's meta.json names no libraryName.");
        if (library.indexOf('/') >= 0 || library.indexOf('\\') >= 0 || library.equals(".") || library.equals("..")) {
            throw new Invalid("The driver's libraryName must be a file name, not a path.");
        }
        if (!library.endsWith(".so")) throw new Invalid("The driver's libraryName must end in .so.");
        String name = text(fields, "name", "");
        if (name.isEmpty()) name = library;
        return new GpuDriverPackage(name, text(fields, "packageVersion", ""), text(fields, "vendor", ""),
                text(fields, "description", ""), library, (int) number(fields, "minApi", 0));
    }

    /** The row's second line: vendor and version, whichever of them the package gave. */
    String subtitle() {
        if (!vendor.isEmpty() && !packageVersion.isEmpty()) return vendor + " " + packageVersion;
        if (!vendor.isEmpty()) return vendor;
        return packageVersion;
    }

    /** What the loader's status line and the support report call this driver. */
    String label() {
        return packageVersion.isEmpty() ? name : name + " " + packageVersion;
    }

    /**
     * A folder name for this package: its label reduced to characters that are safe in a path and in
     * active.conf. Two packages with the same label land in the same folder, which is what replacing
     * a driver with a newer build of itself should do.
     */
    String folderName() {
        StringBuilder out = new StringBuilder();
        String source = label();
        for (int i = 0; i < source.length() && out.length() < 48; i++) {
            char c = source.charAt(i);
            boolean plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            char last = out.length() == 0 ? 0 : out.charAt(out.length() - 1);
            if (plain) out.append(c);
            // A '.', '-' or '_' is kept, but only directly after a letter or a digit: that way no run of
            // them survives, and in particular the folder name can never come out holding "..".
            else if ((c == '.' || c == '-' || c == '_') && last != 0 && last != '.' && last != '-' && last != '_') {
                out.append(c);
            } else if (last != 0 && last != '-' && last != '.' && last != '_') out.append('-');
        }
        while (out.length() > 0) {
            char last = out.charAt(out.length() - 1);
            if (last != '-' && last != '.' && last != '_') break;
            out.setLength(out.length() - 1);
        }
        return out.length() == 0 ? "driver" : out.toString();
    }

    /** meta.json as this build writes it back next to an unpacked driver. */
    String toJson() {
        Map<String, Object> fields = new LinkedHashMap<String, Object>();
        fields.put("schemaVersion", Long.valueOf(SCHEMA));
        fields.put("name", name);
        fields.put("description", description);
        fields.put("vendor", vendor);
        fields.put("packageVersion", packageVersion);
        fields.put("minApi", Long.valueOf(minApi));
        fields.put("libraryName", libraryName);
        return JsonLite.write(fields);
    }

    private static String text(Map<String, Object> fields, String key, String fallback) {
        Object value = fields.get(key);
        if (!(value instanceof String)) return fallback;
        String text = ((String) value).trim();
        // One line, and short enough for a row: a package does not get to lay out the screen.
        text = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
        return text;
    }

    private static long number(Map<String, Object> fields, String key, long fallback) {
        Object value = fields.get(key);
        if (value instanceof Long) return ((Long) value).longValue();
        if (value instanceof Double) return (long) ((Double) value).doubleValue();
        return fallback;
    }
}
