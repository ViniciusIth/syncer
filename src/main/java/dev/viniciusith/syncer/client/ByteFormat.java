package dev.viniciusith.syncer.client;

import java.util.Locale;

/**
 * Formats byte sizes for display in the client sync UI.
 */
public final class ByteFormat {
    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB"};

    private ByteFormat() {
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must not be negative: " + bytes);
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double scaled = bytes;
        int unit = 0;
        while (scaled >= 1024.0 && unit < UNITS.length - 1) {
            scaled /= 1024.0;
            unit++;
        }
        if (unit < UNITS.length - 1 && Math.round(scaled * 10.0) / 10.0 >= 1024.0) {
            scaled /= 1024.0;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %s", scaled, UNITS[unit]);
    }
}
