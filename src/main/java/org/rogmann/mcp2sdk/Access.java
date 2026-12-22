package org.rogmann.mcp2sdk;

/**
 * The access mode of a file-system root: readable and writable, or readable only.
 * <p>
 * A root is the project base directory or an add-on directory ({@code IDE_PROJECT_ADDON_DIR.N}).
 * The mode comes from the configuration ({@code IDE_PROJECT_ACCESS},
 * {@code IDE_PROJECT_ADDON_ACCESS.N}), is read once at startup and is binding from then on - a
 * mode that changes at run time is a mode a report cannot vouch for. See
 * {@code docs/filesystem.md}.
 * </p>
 * <p>
 * This is not a sandbox: it governs the write paths of the tools, not the process. Maven, a
 * started {@code python} or a compiled guest still write on operating-system level, and the
 * permission bits of the file system are not touched ({@code docs/filesystem.md} §7).
 * </p>
 */
public enum Access {

    /** Read and write - the default of every root. */
    RW("rw"),

    /** Read only: reads work unchanged, every write path is refused. */
    RO("ro");

    /** The token of this mode as used in the configuration properties. */
    private final String token;

    /**
     * Creates the mode.
     * @param token the configuration token ({@code rw}/{@code ro})
     */
    Access(String token) {
        this.token = token;
    }

    /**
     * The configuration token of this mode, as accepted in {@code IDE_PROJECT_ACCESS} and
     * {@code IDE_PROJECT_ADDON_ACCESS.N}.
     * @return {@code rw} or {@code ro}
     */
    public String token() {
        return token;
    }

    /**
     * Parses a configured value (case-insensitive).
     * @param value the raw value, e.g. {@code RO}
     * @return the matching mode, or null if the value is neither {@code ro} nor {@code rw}
     */
    public static Access parse(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        for (Access access : values()) {
            if (access.token.equalsIgnoreCase(normalized)) {
                return access;
            }
        }
        return null;
    }
}
