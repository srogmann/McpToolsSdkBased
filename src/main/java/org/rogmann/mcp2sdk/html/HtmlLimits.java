package org.rogmann.mcp2sdk.html;

/**
 * Limits of the {@code html} module, overridable via system properties.
 *
 * <p>
 * An HTML page is parsed into a jsoup DOM, and that DOM is roughly ten times the size of the
 * source. The input limit therefore exists to turn "the model handed over a 40 MiB page" into a
 * named error instead of an OutOfMemoryError; it is not a policy about what may be read.
 * </p>
 *
 * <p>
 * Properties are read once at class initialization (they are process-wide). An unparsable or
 * non-positive value aborts the start with the property name and its value quoted - a limit that
 * silently falls back to a default would only be noticed by the run that hits it.
 * </p>
 *
 * <table border="1">
 *   <caption>System properties</caption>
 *   <tr><th>Property</th><th>Default</th><th>Meaning</th></tr>
 *   <tr><td>{@code mcp.js.html.maxBytes}</td><td>8 MiB</td>
 *       <td>largest source parsed into a DOM</td></tr>
 *   <tr><td>{@code mcp.js.html.maxReadChars}</td><td>200 000</td>
 *       <td>default ceiling of one {@code html.read()} result</td></tr>
 * </table>
 */
public final class HtmlLimits {

    /** Largest source parsed into a DOM (bytes). */
    public static final long MAX_INPUT_BYTES = readLong("mcp.js.html.maxBytes", 8L * 1024 * 1024);

    /** Default ceiling of one {@code html.read()} result (characters). */
    public static final int MAX_READ_CHARS = (int) readLong("mcp.js.html.maxReadChars", 200_000L);

    private HtmlLimits() {
        // Container class
    }

    /**
     * Reads a long property and validates it strictly.
     *
     * @param name  full property name
     * @param value default value
     * @return the configured value
     */
    private static long readLong(String name, long value) {
        String text = System.getProperty(name);
        if (text == null || text.isBlank()) {
            return value;
        }
        long parsed;
        try {
            parsed = Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("'" + name + "' is not a number (value: '" + text
                    + "'); expected a positive byte or character count", e);
        }
        if (parsed <= 0) {
            throw new IllegalStateException("'" + name + "' must be positive (value: '" + text
                    + "')");
        }
        return parsed;
    }
}
