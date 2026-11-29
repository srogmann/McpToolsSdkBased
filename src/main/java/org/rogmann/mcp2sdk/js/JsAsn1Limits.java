package org.rogmann.mcp2sdk.js;

/**
 * Limits of the {@code asn1} module, overridable via system properties.
 * <p>
 * Every limit is read once at class initialization (properties are process-wide). An invalid
 * value aborts the start-up with the property name and the offending value quoted - a silently
 * ignored guard is worse than a server that does not start, because a TLV parser without a depth
 * limit is a stack overflow waiting for hostile input.
 * </p>
 *
 * <table border="1">
 *   <caption>System properties</caption>
 *   <tr><th>Property</th><th>Default</th><th>Meaning</th></tr>
 *   <tr><td>{@code mcp.js.asn1.maxBytes}</td><td>16 MiB</td>
 *       <td>largest source ({@code .der}/{@code .pem} payload) that is parsed</td></tr>
 *   <tr><td>{@code mcp.js.asn1.maxElements}</td><td>1 000 000</td>
 *       <td>hard ceiling of the per-call {@code maxElements} option</td></tr>
 *   <tr><td>{@code mcp.js.asn1.maxDepth}</td><td>512</td>
 *       <td>hard ceiling of the per-call {@code maxDepth} option</td></tr>
 *   <tr><td>{@code mcp.js.asn1.maxTextChars}</td><td>1 MiB</td>
 *       <td>absolute ceiling of a single {@code asn1.dump()} result</td></tr>
 * </table>
 */
final class JsAsn1Limits {

    /** Prefix of all asn1-module properties. */
    static final String PROP_PREFIX = "mcp.js.asn1.";

    /** Largest source that is parsed (bytes). */
    static final long MAX_BYTES = readLong("maxBytes", 16L * 1024 * 1024);

    /** Hard ceiling of the {@code maxElements} option. */
    static final int MAX_ELEMENTS = readInt("maxElements", 1_000_000);

    /** Hard ceiling of the {@code maxDepth} option. */
    static final int MAX_DEPTH = readInt("maxDepth", 512);

    /** Absolute ceiling of one {@code asn1.dump()} result (characters). */
    static final int MAX_TEXT_CHARS = readInt("maxTextChars", 1024 * 1024);

    /** Default of {@code maxDepth} (deeper nesting is refused, BER allows any depth). */
    static final int DEFAULT_MAX_DEPTH = 32;

    /** Default of {@code maxElements}. */
    static final int DEFAULT_MAX_ELEMENTS = 20_000;

    /** Default of {@code maxValueBytes} - how many value bytes a dump line shows. */
    static final int DEFAULT_MAX_VALUE_BYTES = 16;

    /** Ceiling of the result list of {@code asn1.oids()}. */
    static final int MAX_OID_HITS = 500;

    /** Default result cap of {@code asn1.oids()}. */
    static final int DEFAULT_OID_HITS = 50;

    private JsAsn1Limits() {
        // Utility class
    }

    /**
     * Reads a long property; an unparsable or non-positive value aborts.
     *
     * @param name property name without the prefix, e.g. {@code "maxBytes"}
     * @param def default value
     * @return the configured value
     */
    private static long readLong(String name, long def) {
        String property = PROP_PREFIX + name;
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            return def;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value <= 0) {
                throw new NumberFormatException("must be positive");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Invalid value for the property '" + property + "': '"
                    + raw + "' (expected a positive integer, default " + def + ")", e);
        }
    }

    /**
     * Reads an int property, clamped to the int range.
     *
     * @param name property name without the prefix
     * @param def default value
     * @return the configured value
     */
    private static int readInt(String name, int def) {
        long value = readLong(name, def);
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }
}
