package dev.recompbootstrap.smoke;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * The line the renderer's driver loader left behind at the last game start (gpu_driver.cpp writes
 * gpu_drivers/last_status.txt as it opens the driver). The About tab shows it, and the support ZIP
 * carries it: when a custom driver was refused and the system driver was used instead, this line is
 * where that is visible.
 *
 * The file is written by the game's process and read by the launcher's, so it may be absent (the game
 * has not run yet), and it is never required for anything.
 */
final class GpuDriverStatus {
    static final String FILE = "gpu_drivers/last_status.txt";
    /** Longest line read; the loader writes one short line. */
    private static final int MAX = 4096;

    private GpuDriverStatus() {}

    /** The line, or null when the game has not run yet or the file cannot be read. */
    static String read(File filesDir) {
        if (filesDir == null) return null;
        File file = new File(filesDir, FILE);
        try {
            if (!file.isFile() || file.length() > MAX) return null;
            String text = new String(Files.readAllBytes(file.toPath()), "UTF-8").trim();
            if (text.isEmpty()) return null;
            // One line on the About page, whatever the file holds.
            int end = text.indexOf('\n');
            return end < 0 ? text : text.substring(0, end).trim();
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }
}
