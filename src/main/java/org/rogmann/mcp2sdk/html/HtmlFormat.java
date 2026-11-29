package org.rogmann.mcp2sdk.html;

import java.util.Locale;

/**
 * Number formatting shared by {@code html.stats} and {@code html.outline}.
 *
 * <p>
 * The numbers are meant to be read by a model that has to decide something, so they are short and
 * comparable instead of exact: {@code 5.3k} is the same order as {@code 5.3 k} everywhere in the
 * output, and {@code 1.47 MB} says what a byte count means to a human. Exact values are available
 * in the JSON shape ({@code chars}, {@code bytes}).
 * </p>
 */
final class HtmlFormat {

    private HtmlFormat() {
        // Container class
    }

    /**
     * A byte count: {@code 812 B}, {@code 225.7 kB}, {@code 1.47 MB}.
     *
     * @param bytes the count
     * @return the formatted value
     */
    static String bytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f kB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    /**
     * A character count: {@code 412}, {@code 5.3k}, {@code 73.4k}.
     *
     * @param chars the count
     * @return the formatted value
     */
    static String chars(long chars) {
        if (chars < 1000) {
            return Long.toString(chars);
        }
        if (chars < 1000L * 1000L) {
            return String.format(Locale.ROOT, "%.1fk", chars / 1000.0);
        }
        return String.format(Locale.ROOT, "%.2fM", chars / 1_000_000.0);
    }

    /**
     * A share in percent, one decimal only below ten percent: {@code 65%}, {@code 4.2%}.
     *
     * @param share the share between 0 and 1
     * @return the formatted value
     */
    static String percent(double share) {
        double percent = share * 100.0;
        if (percent >= 10.0 || percent <= 0.0) {
            return String.format(Locale.ROOT, "%.0f%%", percent);
        }
        return String.format(Locale.ROOT, "%.1f%%", percent);
    }

    /**
     * A ratio, e.g. a link density: {@code 0.36}.
     *
     * @param value the value
     * @return the formatted value
     */
    static String ratio(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
