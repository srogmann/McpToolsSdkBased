package org.rogmann.mcp2sdk.utils;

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
 * Everything else is literal. The pattern is anchored: it has to match the whole name.
 * </p>
 */
public final class Globs {

    /** Characters that have to be escaped to stay literal inside the generated regex. */
    private static final String REGEX_META = ".+^${}()|[]?\\/*";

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
}
