package org.rogmann.mcp2sdk.java;

/**
 * The tag byte of a {@code cp_info} entry (JVMS 4.4) together with the fixed payload size.
 *
 * <p>
 * The table is a whitelist: a tag that is not listed here is refused by
 * {@link ConstantPool#parse(byte[], int, int)} instead of being skipped with a guessed size. A
 * class file from a newer class-file format is then an error with its tag and index, not a
 * half-read pool.
 * </p>
 */
public enum ConstantPoolTag {

    /** Modified UTF-8 string; payload size varies (2-byte length + bytes). */
    UTF8(1, -1, "utf8"),
    /** 4-byte int constant. */
    INTEGER(3, 4, "integer"),
    /** 4-byte float constant. */
    FLOAT(4, 4, "float"),
    /** 8-byte long constant; occupies two pool slots. */
    LONG(5, 8, "long"),
    /** 8-byte double constant; occupies two pool slots. */
    DOUBLE(6, 8, "double"),
    /** Class or array type name (index of a {@code Utf8}). */
    CLASS(7, 2, "class"),
    /** String constant (index of a {@code Utf8}). */
    STRING(8, 2, "string"),
    /** Reference to a field. */
    FIELD_REF(9, 4, "fieldRef"),
    /** Reference to a class method. */
    METHOD_REF(10, 4, "methodRef"),
    /** Reference to an interface method. */
    INTERFACE_METHOD_REF(11, 4, "interfaceMethodRef"),
    /** Name and descriptor pair. */
    NAME_AND_TYPE(12, 4, "nameAndType"),
    /** Method handle (1-byte kind + index). */
    METHOD_HANDLE(15, 3, "methodHandle"),
    /** Method type (index of a method descriptor). */
    METHOD_TYPE(16, 2, "methodType"),
    /** Dynamically computed constant (bootstrap + name and type). */
    DYNAMIC(17, 4, "dynamic"),
    /** {@code invokedynamic} call site (bootstrap + name and type). */
    INVOKE_DYNAMIC(18, 4, "invokeDynamic"),
    /** Module (index of a {@code Utf8}). */
    MODULE(19, 2, "module"),
    /** Package (index of a {@code Utf8}). */
    PACKAGE(20, 2, "package");

    /** The tag byte as stored in the class file. */
    private final int tag;

    /** Fixed payload size in bytes, {@code -1} for the variable-length {@code Utf8} entry. */
    private final int payloadBytes;

    /** Key used in the {@code counts} map of the result. */
    private final String key;

    ConstantPoolTag(int tag, int payloadBytes, String key) {
        this.tag = tag;
        this.payloadBytes = payloadBytes;
        this.key = key;
    }

    /**
     * @return the tag byte as stored in the class file
     */
    public int tag() {
        return tag;
    }

    /**
     * @return fixed payload size in bytes, {@code -1} for {@link #UTF8}
     */
    public int payloadBytes() {
        return payloadBytes;
    }

    /**
     * @return the key used in the {@code counts} map
     */
    public String key() {
        return key;
    }

    /**
     * @return true for the tags whose entry occupies two constant-pool slots
     */
    public boolean takesTwoSlots() {
        return this == LONG || this == DOUBLE;
    }

    /**
     * Looks up a tag byte.
     *
     * @param tag the tag byte value
     * @return the matching constant, or {@code null} if the byte is not a known tag
     */
    public static ConstantPoolTag of(int tag) {
        for (ConstantPoolTag candidate : values()) {
            if (candidate.tag == tag) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Name of a raw tag byte, for an error message about an entry that has the wrong kind.
     *
     * @param tag the tag byte value
     * @return the constant's key, or {@code "tag N"} for an unknown byte
     */
    static String nameOf(int tag) {
        ConstantPoolTag known = of(tag);
        return known != null ? known.key : "tag " + tag;
    }
}
