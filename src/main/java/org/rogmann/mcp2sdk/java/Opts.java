package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Parsed option map of a module call with strict name checking: an unknown option is an error, so a
 * typo can never silently widen or narrow a result.
 *
 * <p>
 * The same class serves the {@code javap} and the {@code javaxref} namespace, so both refuse a bad
 * option in one wording. The {@code context} is what the messages name - a caller learns which
 * module refused and where its help is, not only that something was wrong.
 * </p>
 *
 * <p>
 * Every message names the option and the accepted values; nothing falls back to a default
 * silently (see {@code AGENTS.md}: a wrong configuration must be noticed, not absorbed).
 * </p>
 */
public final class Opts {

    /** The raw option map (never {@code null}). */
    private final Map<String, Object> raw;

    /** Module name for messages and the help pointer ({@code javap}, {@code javaxref}). */
    private final String context;

    /**
     * Validates the option names.
     *
     * @param raw     the option map as the sandbox passed it, may be {@code null}
     * @param context module name for messages and the help pointer
     * @param allowed the option names this call accepts
     * @throws IllegalArgumentException if an option name is not in {@code allowed}
     */
    public Opts(Map<String, Object> raw, String context, String... allowed) {
        this.raw = raw == null ? Map.of() : raw;
        this.context = context;
        for (String key : this.raw.keySet()) {
            boolean known = false;
            for (String name : allowed) {
                if (name.equals(key)) {
                    known = true;
                    break;
                }
            }
            if (!known) {
                throw new IllegalArgumentException("Unknown " + context + " option '" + key
                        + "'. Valid options here: " + String.join(", ", allowed) + ". See "
                        + context + ".help().");
            }
        }
    }

    /**
     * Reads a string option.
     *
     * @param name option name
     * @return the value, {@code null} when absent or blank
     * @throws IllegalArgumentException if the value is not a string
     */
    public String string(String name) {
        Object value = raw.get(name);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException("Option '" + name + "' must be a string");
        }
        return text.isBlank() ? null : text;
    }

    /**
     * Reads an option that is more than a string, like {@code refs: false | "class" | "all"}.
     *
     * @param name option name
     * @return the raw value, {@code null} when absent
     */
    public Object value(String name) {
        return raw.get(name);
    }

    /**
     * Reads an integer option within a range.
     *
     * @param name     option name
     * @param fallback value used when the option is absent
     * @param min      smallest accepted value
     * @param max      largest accepted value
     * @return the option value
     * @throws IllegalArgumentException if the value is not a number or out of range
     */
    public int intInRange(String name, int fallback, int min, int max) {
        long parsed = longInRange(name, fallback, min, max);
        return (int) parsed;
    }

    /**
     * Reads a long option within a range.
     *
     * @param name     option name
     * @param fallback value used when the option is absent
     * @param min      smallest accepted value
     * @param max      largest accepted value
     * @return the option value
     * @throws IllegalArgumentException if the value is not a number or out of range
     */
    public long longInRange(String name, long fallback, long min, long max) {
        Object value = raw.get(name);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("Option '" + name + "' must be a number");
        }
        long parsed = number.longValue();
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("Option '" + name + "' must be between " + min
                    + " and " + max + " (got " + parsed + ")");
        }
        return parsed;
    }

    /**
     * Reads a list option: a single string or an array of strings.
     *
     * @param name option name
     * @return the values, empty when the option is absent
     * @throws IllegalArgumentException if the value is neither a string nor an array of strings
     */
    public List<String> strings(String name) {
        Object value = raw.get(name);
        if (value == null) {
            return List.of();
        }
        if (value instanceof String text) {
            return text.isBlank() ? List.of() : List.of(text);
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException("Option '" + name + "' must be a string or an array"
                    + " of strings");
        }
        List<String> values = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException("Option '" + name + "' is an array, so every"
                        + " element has to be a non-empty string (got " + element + ")");
            }
            values.add(text);
        }
        return values;
    }

    /**
     * Reads a boolean option.
     *
     * @param name     option name
     * @param fallback value used when the option is absent
     * @return the option value
     * @throws IllegalArgumentException if the value is not a boolean
     */
    public boolean bool(String name, boolean fallback) {
        Object value = raw.get(name);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Boolean flag)) {
            throw new IllegalArgumentException("Option '" + name
                    + "' must be true or false (got " + value + ")");
        }
        return flag;
    }
}
