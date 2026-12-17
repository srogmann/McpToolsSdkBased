package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.List;

/**
 * Parser for the class-file header and the constant pool: magic, version, access flags, this/super
 * class, interfaces and the pool itself.
 *
 * <p>
 * The reader is a plain utility: it takes bytes and a byte offset, knows nothing about paths,
 * archives, JavaScript or a JDK tool, and throws {@link ClassFormatException} (an
 * {@link java.io.IOException}) for anything it does not understand. Naming the source and adding
 * the API advice is the caller's job.
 * </p>
 *
 * <p>
 * It refuses rather than guesses: an unknown pool tag, a truncated pool and malformed modified
 * UTF-8 are errors with the pool index, never a best-effort parse. A class file from a newer
 * class-file format therefore fails loudly at the entry that is new.
 * </p>
 */
public final class ClassFileReader {

    /** Java class magic ({@code 0xCAFEBABE}). */
    private static final byte[] MAGIC = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE};

    /** Length of the fixed header up to and including {@code constant_pool_count}. */
    private static final int HEADER_BYTES = 10;

    private ClassFileReader() {
        // Utility class
    }

    /**
     * Cheap content test: does this look like a class file? (The four magic bytes only - a wrong
     * guess costs one parse, a missing magic check costs a confusing error message.)
     *
     * @param data the first bytes of a source, may be {@code null}
     * @return true if the class magic is present
     */
    public static boolean looksLikeClass(byte[] data) {
        if (data == null || data.length < MAGIC.length) {
            return false;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses the header and the constant pool.
     *
     * @param data class-file bytes
     * @return the parsed class file
     * @throws ClassFormatException if the bytes are not a class file this reader understands
     */
    public static ClassFile parse(byte[] data) throws ClassFormatException {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (data.length < HEADER_BYTES) {
            throw new ClassFormatException("truncated class file: " + data.length
                    + " bytes is shorter than the 10-byte header");
        }
        if (!looksLikeClass(data)) {
            throw new ClassFormatException("the class magic 0xCAFEBABE is missing");
        }
        int minor = readU2(data, 4);
        int major = readU2(data, 6);
        int constantPoolCount = readU2(data, 8);
        ConstantPool pool = ConstantPool.parse(data, HEADER_BYTES, constantPoolCount);

        int position = pool.dataEnd();
        int accessFlags = readU2(data, position);
        int thisClass = readU2(data, position + 2);
        int superClass = readU2(data, position + 4);
        int interfaceCount = readU2(data, position + 6);
        position += 8;
        if (position + 2L * interfaceCount > data.length) {
            throw new ClassFormatException("truncated class file: " + interfaceCount
                    + " interfaces are declared, but the data ends before them");
        }
        String internalName = pool.className(thisClass);
        String superName = superClass == 0 ? null : pool.className(superClass);
        List<String> interfaces = new ArrayList<>(interfaceCount);
        for (int i = 0; i < interfaceCount; i++) {
            interfaces.add(pool.className(readU2(data, position + 2 * i)));
        }
        return new ClassFile(major, minor, accessFlags, internalName, superName,
                List.copyOf(interfaces), pool);
    }

    /**
     * Formats a class-file version the way {@code javap} does: {@code "61.0 (Java 17)"}.
     *
     * @param major major version (61 for Java 17)
     * @param minor minor version
     * @return the formatted version
     */
    public static String formatVersion(int major, int minor) {
        String release;
        if (major >= 49) {
            release = "Java " + (major - 44);
        } else if (major >= 45) {
            release = "Java 1." + (major - 44);
        } else {
            release = "Java 1.0";
        }
        return major + "." + minor + " (" + release + ")";
    }

    /**
     * Converts an internal name to the dot form, but only for plain class names: an array
     * descriptor ({@code [Ljava/lang/String;}) or a primitive ({@code I}) is returned unchanged,
     * because {@code [Ljava.lang.String;} would be a name that exists nowhere.
     *
     * @param internalName internal name or descriptor, may be {@code null}
     * @return the dot form for a plain class name, the input otherwise
     */
    public static String toDotted(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return internalName;
        }
        if (internalName.charAt(0) == '[' || internalName.indexOf('/') < 0) {
            return internalName;
        }
        return internalName.replace('/', '.');
    }

    /**
     * Reads a 16-bit unsigned big-endian value with a bounds check.
     *
     * @param data class-file bytes
     * @param offset start index
     * @return the value
     * @throws ClassFormatException if the read would run past the end
     */
    private static int readU2(byte[] data, int offset) throws ClassFormatException {
        if (offset < 0 || offset + 2 > data.length) {
            throw new ClassFormatException("truncated class file: a 2-byte field at offset "
                    + offset + " runs past the end (" + data.length + " bytes)");
        }
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }
}
