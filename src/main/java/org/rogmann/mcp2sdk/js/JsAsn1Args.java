package org.rogmann.mcp2sdk.js;

import org.graalvm.polyglot.Value;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Strict reader of the options argument of the {@code asn1} module.
 * <p>
 * Every option is checked where it is read: an unknown key, a wrong type or a value outside
 * the allowed range is an error that names the function, the option and the accepted values.
 * A silently ignored option would leave the caller believing it had asked for something else -
 * {@code {style: 'opennssl'}} must not fall back to the dump format without a word.
 * </p>
 */
final class JsAsn1Args {

    /** The supported option names, in the order the error message lists them. */
    private static final List<String> SUPPORTED = List.of("style", "strict", "oids", "hex",
            "times", "maxDepth", "maxElements", "maxValueBytes", "oidTable");

    /** Upper bound of {@code maxValueBytes} (one line cannot show more than this sensibly). */
    private static final int MAX_VALUE_BYTES_LIMIT = 1_000_000;

    private JsAsn1Args() {
        // Utility class
    }

    /**
     * Parses the options object of one call.
     *
     * @param options the JS argument (may be null/undefined)
     * @param function the function name for the error message
     * @return the options (defaults for everything not given)
     */
    static JsAsn1.Options parse(Value options, String function) {
        JsAsn1.Options defaults = JsAsn1.Options.defaults();
        if (options == null || options.isNull()) {
            return defaults;
        }
        if (!options.hasMembers() || options.hasArrayElements()) {
            throw new IllegalArgumentException("asn1." + function
                    + "(source, options): the options must be an object {"
                    + String.join(", ", SUPPORTED) + "}");
        }
        Set<String> unknown = new HashSet<>(options.getMemberKeys());
        unknown.removeAll(SUPPORTED);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("asn1." + function + ": unknown option(s) "
                    + unknown + " (supported: " + String.join(", ", SUPPORTED) + ")");
        }
        return new JsAsn1.Options(
                choice(options, function, "style", defaults.style(), "dump", "openssl"),
                flag(options, function, "strict", defaults.strict()),
                flag(options, function, "oids", defaults.oids()),
                choice(options, function, "hex", defaults.hex(), "first", "none", "all"),
                choice(options, function, "times", defaults.times(), "iso", "raw"),
                number(options, function, "maxDepth", defaults.maxDepth(), 1,
                        JsAsn1Limits.MAX_DEPTH),
                number(options, function, "maxElements", defaults.maxElements(), 1,
                        JsAsn1Limits.MAX_ELEMENTS),
                number(options, function, "maxValueBytes", defaults.maxValueBytes(), 0,
                        MAX_VALUE_BYTES_LIMIT),
                text(options, function, "oidTable", defaults.oidTable()));
    }

    /**
     * Reads one member of the options object.
     *
     * @param options the options
     * @param name the member name
     * @return the value, or null when absent (or JS null/undefined)
     */
    private static Value member(Value options, String name) {
        Value value = options.getMember(name);
        return value == null || value.isNull() ? null : value;
    }

    /**
     * Reads an option that has a fixed set of allowed strings.
     *
     * @param options the options
     * @param function the function name for the error message
     * @param name the option name
     * @param defaultValue the value to use when absent
     * @param allowed the allowed values
     * @return the value
     */
    private static String choice(Value options, String function, String name, String defaultValue,
            String... allowed) {
        Value value = member(options, name);
        if (value == null) {
            return defaultValue;
        }
        if (!value.isString()) {
            throw new IllegalArgumentException("asn1." + function + ": '" + name
                    + "' must be a string (" + String.join("|", allowed) + ")");
        }
        String text = value.asString();
        for (String candidate : allowed) {
            if (candidate.equals(text)) {
                return text;
            }
        }
        throw new IllegalArgumentException("asn1." + function + ": '" + name + "': '" + text
                + "' is not supported (" + String.join("|", allowed) + ")");
    }

    /**
     * Reads a boolean option.
     *
     * @param options the options
     * @param function the function name for the error message
     * @param name the option name
     * @param defaultValue the value to use when absent
     * @return the value
     */
    private static boolean flag(Value options, String function, String name,
            boolean defaultValue) {
        Value value = member(options, name);
        if (value == null) {
            return defaultValue;
        }
        if (!value.isBoolean()) {
            throw new IllegalArgumentException("asn1." + function + ": '" + name
                    + "' must be true or false");
        }
        return value.asBoolean();
    }

    /**
     * Reads an integer option and checks its range.
     *
     * @param options the options
     * @param function the function name for the error message
     * @param name the option name
     * @param defaultValue the value to use when absent
     * @param min smallest allowed value
     * @param max largest allowed value
     * @return the value
     */
    private static int number(Value options, String function, String name, int defaultValue,
            int min, int max) {
        Value value = member(options, name);
        if (value == null) {
            return defaultValue;
        }
        if (!value.isNumber() || !value.fitsInLong()) {
            throw new IllegalArgumentException("asn1." + function + ": '" + name
                    + "' must be an integer (" + min + ".." + max + ")");
        }
        long number = value.asLong();
        if (number < min || number > max) {
            throw new IllegalArgumentException("asn1." + function + ": '" + name + "' is " + number
                    + ", allowed is " + min + ".." + max);
        }
        return (int) number;
    }

    /**
     * Reads a string option.
     *
     * @param options the options
     * @param function the function name for the error message
     * @param name the option name
     * @param defaultValue the value to use when absent
     * @return the value
     */
    private static String text(Value options, String function, String name, String defaultValue) {
        Value value = member(options, name);
        if (value == null) {
            return defaultValue;
        }
        if (!value.isString()) {
            throw new IllegalArgumentException("asn1." + function + ": '" + name
                    + "' must be a string (a project path)");
        }
        String text = value.asString();
        return text.isBlank() ? defaultValue : text;
    }
}
