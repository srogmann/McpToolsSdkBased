package org.rogmann.mcp2sdk.utils;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Glob matching for archive entry names, shared by the modules that filter entries so that one
 * syntax means the same thing everywhere:
 * <ul>
 *   <li>{@code *} matches any run of characters <em>except</em> {@code /},</li>
 *   <li>{@code **} matches anything, including {@code /} (a following {@code /} is part of it, so
 *       {@code **}{@code /x.jar} also matches a top-level {@code x.jar}),</li>
 *   <li>{@code ?} matches exactly one character other than {@code /}.</li>
 * </ul>
 *
 * <p>
 * Everything else is literal. The pattern is anchored: it has to match the whole name. Several
 * patterns are one scope when they are passed as a list ({@link #matchesAny}), and
 * {@link #requireSupported} refuses the meta-characters of <em>other</em> glob dialects
 * ({@code {a,b}}, {@code [abc]}) instead of letting them match nothing as literals.
 * </p>
 */
public final class Globs {

    /** Characters that have to be escaped to stay literal inside the generated regex. */
    private static final String REGEX_META = ".+^${}()|[]?\\/*";

    /**
     * Characters that are glob syntax in other tools but literal here: who writes them means an
     * alternation, a comma-separated list or a character class - which this matcher does not
     * implement. Taken as literals they find nothing, so {@link #requireSupported} refuses them.
     */
    private static final String FOREIGN_SYNTAX = "{}[],";

    private Globs() {
        // Utility class
    }

    /**
     * Tests one entry name against a glob.
     *
     * @param glob the glob pattern; {@code null} or empty matches every name
     * @param name the name to test
     * @return true if the whole name matches
     */
    public static boolean matches(String glob, String name) {
        if (glob == null || glob.isEmpty()) {
            return true;
        }
        if (name == null) {
            return false;
        }
        StringBuilder regex = new StringBuilder(glob.length() * 2 + 4);
        int length = glob.length();
        for (int i = 0; i < length; i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> {
                    if (i + 1 < length && glob.charAt(i + 1) == '*') {
                        regex.append(".*");
                        i++;
                        if (i + 1 < length && glob.charAt(i + 1) == '/') {
                            i++; // consume the slash after **
                        }
                    } else {
                        regex.append("[^/]*");
                    }
                }
                case '?' -> regex.append("[^/]");
                default -> regex.append(REGEX_META.indexOf(c) >= 0 ? "\\" + c : String.valueOf(c));
            }
        }
        return Pattern.compile(regex.toString()).matcher(name).matches();
    }

    /**
     * Tests one name against a scope of several patterns: it matches when at least one of them
     * does. An empty list matches every name (no filter).
     *
     * @param globs the glob patterns, may be {@code null} or empty
     * @param name  the name to test
     * @return true if the whole name matches at least one pattern
     */
    public static boolean matchesAny(List<String> globs, String name) {
        if (globs == null || globs.isEmpty()) {
            return true;
        }
        for (String glob : globs) {
            if (matches(glob, name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuses a pattern that uses syntax this matcher does not implement.
     * <p>
     * {@code {a,b}}, {@code a,b} and {@code [abc]} are glob syntax in other tools. Here their
     * characters are literal, so such a pattern would silently match nothing (or, for
     * {@code [abc]}, a name that really contains the brackets) - the caller would read an empty
     * answer as "the artifact has none of it". The error names the syntax that is supported and
     * how to express several scopes.
     * </p>
     * @param option the option name, for the message
     * @param glob   the pattern to check, {@code null} is accepted (no filter)
     * @throws IllegalArgumentException if the pattern contains an unsupported meta-character
     */
    public static void requireSupported(String option, String glob) {
        if (glob == null) {
            return;
        }
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (FOREIGN_SYNTAX.indexOf(c) >= 0) {
                throw new IllegalArgumentException("Option '" + option + "': the pattern '" + glob
                        + "' contains '" + c + "', which this glob syntax does not implement -"
                        + " supported are '*' (not across '/'), '**' (anything, including '/') and"
                        + " '?' (exactly one character); everything else is literal. Pass an array"
                        + " for several scopes, e.g. {include: ['com/acme/**', 'com/other/**']}.");
            }
        }
    }
}
