package dev.recompbootstrap.smoke;

import java.util.List;

/**
 * What the About tab's two GPU driver sections say, and which driver A selects next.
 *
 * A custom driver is a Mesa Turnip (or other) build of Vulkan for this phone's GPU, packaged as a
 * ZIP with a meta.json -- the packages the Android emulator community already publishes. The
 * renderer opens the selected one instead of the driver the phone shipped with
 * (gpu_driver.cpp, third_party/adrenotools). The phone's own driver is not touched or replaced:
 * nothing here needs root, and the selection applies to this app alone.
 *
 * Pure Java; AboutScreen reads and writes the files (GpuDriverStore) off the UI thread and shows
 * what this class returns.
 */
final class GpuDriverAbout {
    private GpuDriverAbout() {}

    static final String SECTION = "GPU Driver";
    static final String INSTALL_SECTION = "Install GPU Driver";
    /** The prompt on the GPU Driver section: A moves the selection on by one. */
    static final String PROMPT_NEXT = "Next Driver";
    /** The prompt on the Install GPU Driver section. */
    static final String PROMPT_INSTALL = "Choose ZIP";

    static final String SYSTEM = "System driver";
    static final String READING = "Reading the installed drivers…";
    static final String INSTALLING = "Installing the driver…";

    /** Why a custom driver exists, and what it does not do. */
    static final String WHAT = "A custom driver is a build of Vulkan for this phone's GPU -- usually Mesa Turnip on an"
            + " Adreno phone -- that this app loads instead of the driver the phone shipped with. The phone's own driver"
            + " is left alone, nothing outside this app changes, and no root is needed.";
    static final String WHEN = "A driver is chosen the next time the game starts: exit to the launcher and start the"
            + " game again for a change here to take effect.";
    static final String RISK = "A driver that this phone's GPU cannot use shows wrong pictures, runs slowly, or does not"
            + " start. If that happens, select " + SYSTEM + " here again. If the game no longer starts at all, the app"
            + " falls back to " + SYSTEM + " on its own when the driver cannot be opened.";
    static final String WHERE = "Driver packages are the ZIPs published for Android emulators: a meta.json and the"
            + " library it names. Put one in this phone's storage, then use " + INSTALL_SECTION + ".";
    static final String NONE_INSTALLED = "No custom driver is installed, so the game uses " + SYSTEM + ".";

    /** The line naming what the renderer will use at the next start. */
    static String activeLine(String selectedLabel) {
        return "In use at the next start: " + (selectedLabel == null || selectedLabel.isEmpty() ? SYSTEM : selectedLabel);
    }

    /**
     * The whole GPU Driver section.
     *
     * @param installed every installed driver, in the order the list shows them; null while they are read
     * @param selectedFolder the selected driver's folder name, "" for the system driver
     * @param lastStatus the loader's line from the last game start (gpu_driver.cpp statusLine), or null
     */
    static String text(List<GpuDriverStore.Installed> installed, String selectedFolder, String lastStatus) {
        if (installed == null) return READING;
        StringBuilder text = new StringBuilder();
        String selectedLabel = "";
        for (GpuDriverStore.Installed driver : installed) {
            if (driver.folder.equals(selectedFolder)) selectedLabel = driver.meta.label();
        }
        text.append(activeLine(selectedLabel));
        text.append("\n\n");
        if (installed.isEmpty()) {
            text.append(NONE_INSTALLED);
        } else {
            // The selected one is marked rather than moved to the top: a list that reorders itself under
            // A is hard to step through.
            text.append("Press A to move the selection on by one:\n");
            text.append(mark(selectedLabel.isEmpty())).append(SYSTEM).append(" (what this phone shipped with)\n");
            for (GpuDriverStore.Installed driver : installed) {
                text.append(mark(driver.folder.equals(selectedFolder))).append(driver.meta.label());
                String subtitle = driver.meta.subtitle();
                if (!subtitle.isEmpty() && !driver.meta.label().equals(subtitle)) {
                    text.append(" -- ").append(subtitle);
                }
                text.append('\n');
            }
        }
        text.append('\n').append(WHAT);
        text.append("\n\n").append(WHEN);
        text.append("\n\n").append(RISK);
        if (lastStatus != null && !lastStatus.isEmpty()) {
            text.append("\n\nAt the last game start: ").append(lastStatus);
        }
        return text.toString();
    }

    /** The Install GPU Driver section. last: what the import on this visit said, or null. */
    static String installText(boolean installing, String last) {
        StringBuilder text = new StringBuilder();
        if (installing) text.append(INSTALLING).append("\n\n");
        else if (last != null && !last.isEmpty()) text.append(last).append("\n\n");
        text.append("Press A to choose a driver ZIP from this phone's storage.");
        text.append("\n\n").append(WHERE);
        text.append("\n\n").append("An installed driver is not selected by itself: choose it in " + SECTION + " after"
                + " installing it. Installing a driver whose name and version match one already installed replaces it.");
        return text.toString();
    }

    /** What to say after an import. folder: the installed driver's folder, null when it was refused. */
    static String installed(String folder, GpuDriverStore.Installed driver, String refusal) {
        if (folder == null) return refusal == null ? "The driver could not be installed." : refusal;
        String label = driver == null ? folder : driver.meta.label();
        return label + " is installed. Choose it in " + SECTION + " to use it at the next game start.";
    }

    private static String mark(boolean selected) {
        return selected ? "  > " : "    ";
    }

    /**
     * The folder to select when A is pressed: the system driver, then each installed driver in the
     * order the list shows them, then back to the system driver. Returns "" for the system driver.
     * A selection that is not in the list (a driver that was removed) starts the ring again.
     */
    static String next(String selectedFolder, List<GpuDriverStore.Installed> installed) {
        if (installed == null || installed.isEmpty()) return "";
        String current = selectedFolder == null ? "" : selectedFolder;
        if (current.isEmpty()) return installed.get(0).folder;
        for (int i = 0; i < installed.size(); i++) {
            if (installed.get(i).folder.equals(current)) {
                return i + 1 < installed.size() ? installed.get(i + 1).folder : "";
            }
        }
        return "";
    }
}
