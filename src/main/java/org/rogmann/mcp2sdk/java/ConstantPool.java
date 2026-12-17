package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only view of the constant pool of a class file.
 *
 * <p>
 * The pool is not decoded while parsing: only the tag and the payload offset of every entry are
 * kept, so a scan over thousands of classes pays for the entries it asks for and not for the whole
 * string table. Every accessor validates the index and the entry kind, so a wrong expectation is
 * an error naming the index instead of a plausible-looking nonsense value.
 * </p>
 *
 * <p>
 * {@code long} and {@code double} entries occupy two slots: the second one is unusable and is
 * reported as such (tag {@code 0}). {@link #slotCount()} is {@code constant_pool_count - 1} (all
 * indices), {@link #entryCount()} is the number of entries actually stored (a {@code long} counts
 * once) - that pair is what {@code javap -verbose} shows as the {@code #N = ...} lines.
 * </p>
 */
public final class ConstantPool {

    /** Raw pool bytes (shared with the class file, not copied). */
    private final byte[] data;

    /** Tag per index; {@code 0} for an unused index (the second slot of a long/double). */
    private final int[] tags;

    /** Payload offset per index; {@code 0} for an unused index. */
    private final int[] offsets;

    /** Number of indices ({@code constant_pool_count - 1}). */
    private final int slotCount;

    /** Number of stored entries (a long/double counts once). */
    private final int entryCount;

    /** Offset of the first byte after the pool. */
    private final int dataEnd;

    private ConstantPool(byte[] data, int[] tags, int[] offsets, int slotCount, int entryCount,
            int dataEnd) {
        this.data = data;
        this.tags = tags;
        this.offsets = offsets;
        this.slotCount = slotCount;
        this.entryCount = entryCount;
        this.dataEnd = dataEnd;
    }

    /**
     * Parses the constant pool.
     *
     * @param data               class-file bytes
     * @param offset            offset of the first {@code cp_info} (10 for a class file)
     * @param constantPoolCount the {@code constant_pool_count} field of the class file
     * @return the parsed pool
     * @throws ClassFormatException if an entry is truncated, has an unknown tag or a bad length
     */
    public static ConstantPool parse(byte[] data, int offset, int constantPoolCount)
            throws ClassFormatException {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (constantPoolCount < 1) {
            throw new ClassFormatException("constant_pool_count " + constantPoolCount
                    + " is invalid (must be 1 or more)");
        }
        int slots = constantPoolCount - 1;
        int[] tags = new int[slots + 1];
        int[] offsets = new int[slots + 1];
        int position = offset;
        int entries = 0;
        for (int index = 1; index <= slots; index++) {
            if (position >= data.length) {
                throw new ClassFormatException("truncated class file: the constant pool declares "
                        + slots + " slots, but the data ends at index " + index);
            }
            int rawTag = data[position] & 0xFF;
            ConstantPoolTag declared = ConstantPoolTag.of(rawTag);
            if (declared == null) {
                throw new ClassFormatException("unsupported constant pool tag " + rawTag
                        + " at index " + index + " (class file from a newer JDK?)");
            }
            position++;
            int size;
            if (declared == ConstantPoolTag.UTF8) {
                if (position + 2 > data.length) {
                    throw new ClassFormatException("truncated class file: the Utf8 length of"
                            + " entry " + index + " is missing");
                }
                size = 2 + readU2(data, position);
            } else {
                size = declared.payloadBytes();
            }
            if (position + size > data.length) {
                throw new ClassFormatException("truncated class file: entry " + index + " ("
                        + declared.key() + ") needs " + size + " payload bytes, but only "
                        + (data.length - position) + " are left");
            }
            tags[index] = rawTag;
            offsets[index] = position;
            entries++;
            position += size;
            if (declared.takesTwoSlots()) {
                index++; // the following slot is unusable (tags/offsets stay 0)
            }
        }
        return new ConstantPool(data, tags, offsets, slots, entries, position);
    }

    /**
     * @return the number of indices, i.e. {@code constant_pool_count - 1}
     */
    public int slotCount() {
        return slotCount;
    }

    /**
     * @return the number of stored entries (a long/double counts once, not twice)
     */
    public int entryCount() {
        return entryCount;
    }

    /**
     * @return the offset of the first byte after the pool (where the class-file header continues)
     */
    public int dataEnd() {
        return dataEnd;
    }

    /**
     * @param index pool index ({@code 1 .. slotCount})
     * @return the raw tag byte, {@code 0} for an unusable index
     * @throws ClassFormatException if the index is out of range
     */
    public int tag(int index) throws ClassFormatException {
        if (index < 1 || index > slotCount) {
            throw new ClassFormatException("constant pool index " + index + " is out of range (1.."
                    + slotCount + ")");
        }
        return tags[index];
    }

    /**
     * All indices that hold an entry of the given kind, in pool order.
     *
     * @param expected the wanted tag
     * @return the indices (possibly empty)
     */
    public List<Integer> indices(ConstantPoolTag expected) {
        List<Integer> found = new ArrayList<>();
        for (int index = 1; index <= slotCount; index++) {
            if (tags[index] == expected.tag()) {
                found.add(index);
            }
        }
        return found;
    }

    /**
     * Number of entries per tag, in the order of {@link ConstantPoolTag}.
     *
     * @return a map keyed by {@link ConstantPoolTag#key()}, every tag present (zero included)
     */
    public Map<String, Integer> counts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ConstantPoolTag known : ConstantPoolTag.values()) {
            counts.put(known.key(), 0);
        }
        for (int index = 1; index <= slotCount; index++) {
            ConstantPoolTag known = ConstantPoolTag.of(tags[index]);
            if (known != null) {
                counts.merge(known.key(), 1, Integer::sum);
            }
        }
        return counts;
    }

    /**
     * An {@code Utf8} entry.
     *
     * @param index pool index
     * @return the decoded string
     * @throws ClassFormatException if the index is not an {@code Utf8} entry or the bytes are not
     *                              valid modified UTF-8
     */
    public String utf8(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.UTF8);
        int offset = offsets[index];
        int length = readU2(data, offset);
        try {
            return ModifiedUtf8.decode(data, offset + 2, length);
        } catch (ClassFormatException e) {
            throw new ClassFormatException("malformed modified UTF-8 at pool index " + index
                    + ": " + e.getMessage());
        }
    }

    /**
     * The name of a {@code Class} entry, as the class file stores it: {@code com/example/Foo},
     * an array descriptor ({@code [Ljava/lang/String;}) or a primitive ({@code I}).
     *
     * @param index pool index
     * @return the internal name or descriptor
     * @throws ClassFormatException if the index is not a {@code Class} entry
     */
    public String className(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.CLASS);
        return utf8(readU2(data, offsets[index]));
    }

    /**
     * @param index pool index
     * @return the value of a {@code String} constant
     * @throws ClassFormatException if the index is not a {@code String} entry
     */
    public String stringValue(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.STRING);
        return utf8(readU2(data, offsets[index]));
    }

    /**
     * A field, method or interface-method reference.
     *
     * @param index pool index
     * @return the reference, resolved to owner, name and descriptor
     * @throws ClassFormatException if the index is not one of the three reference kinds or a
     *                              referenced index is broken
     */
    public MemberSpec memberRef(int index) throws ClassFormatException {
        int rawTag = tag(index);
        String kind;
        if (rawTag == ConstantPoolTag.FIELD_REF.tag()) {
            kind = MemberSpec.KIND_FIELD;
        } else if (rawTag == ConstantPoolTag.METHOD_REF.tag()) {
            kind = MemberSpec.KIND_METHOD;
        } else if (rawTag == ConstantPoolTag.INTERFACE_METHOD_REF.tag()) {
            kind = MemberSpec.KIND_INTERFACE;
        } else {
            throw new ClassFormatException("constant pool index " + index + " is a "
                    + ConstantPoolTag.nameOf(rawTag) + ", expected a field or method reference");
        }
        int offset = offsets[index];
        String owner = className(readU2(data, offset));
        int nameAndType = readU2(data, offset + 2);
        return new MemberSpec(owner, nameAndTypeName(nameAndType), nameAndTypeDescriptor(nameAndType),
                kind);
    }

    /**
     * @param index pool index of a {@code Dynamic} or {@code InvokeDynamic} entry
     * @return the member name of that entry
     * @throws ClassFormatException if the index is not such an entry
     */
    public String dynamicName(int index) throws ClassFormatException {
        return nameAndTypeName(dynamicNameAndType(index));
    }

    /**
     * @param index pool index of a {@code Dynamic} or {@code InvokeDynamic} entry
     * @return the descriptor of that entry
     * @throws ClassFormatException if the index is not such an entry
     */
    public String dynamicDescriptor(int index) throws ClassFormatException {
        return nameAndTypeDescriptor(dynamicNameAndType(index));
    }

    /**
     * @param index pool index of a {@code MethodHandle} entry
     * @return the reference kind (1 = getField ... 9 = invokeInterface)
     * @throws ClassFormatException if the index is not a {@code MethodHandle} entry
     */
    public int methodHandleKind(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.METHOD_HANDLE);
        return data[offsets[index]] & 0xFF;
    }

    /**
     * @param index pool index of a {@code MethodHandle} entry
     * @return the pool index of the referenced field or method
     * @throws ClassFormatException if the index is not a {@code MethodHandle} entry
     */
    public int methodHandleReference(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.METHOD_HANDLE);
        return readU2(data, offsets[index] + 1);
    }

    /**
     * @param index pool index of a {@code Dynamic} or {@code InvokeDynamic} entry
     * @return the 0-based index into the class's {@code BootstrapMethods} attribute
     * @throws ClassFormatException if the index is not such an entry
     */
    public int dynamicBootstrap(int index) throws ClassFormatException {
        dynamicNameAndType(index); // validates the entry kind
        return readU2(data, offsets[index]);
    }

    /**
     * @param index pool index of a {@code MethodType} entry
     * @return the method descriptor stored there
     * @throws ClassFormatException if the index is not a {@code MethodType} entry
     */
    public String methodTypeDescriptor(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.METHOD_TYPE);
        return utf8(readU2(data, offsets[index]));
    }

    /**
     * @param index pool index of a {@code Module} entry
     * @return the module name
     * @throws ClassFormatException if the index is not a {@code Module} entry
     */
    public String moduleName(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.MODULE);
        return utf8(readU2(data, offsets[index]));
    }

    /**
     * @param index pool index of a {@code Package} entry
     * @return the package name in internal form ({@code com/example})
     * @throws ClassFormatException if the index is not a {@code Package} entry
     */
    public String packageName(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.PACKAGE);
        return utf8(readU2(data, offsets[index]));
    }

    /**
     * @param index pool index of a {@code NameAndType} entry
     * @return the member name
     * @throws ClassFormatException if the index is not a {@code NameAndType} entry
     */
    public String nameAndTypeName(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.NAME_AND_TYPE);
        return utf8(readU2(data, offsets[index]));
    }

    /**
     * @param index pool index of a {@code NameAndType} entry
     * @return the descriptor
     * @throws ClassFormatException if the index is not a {@code NameAndType} entry
     */
    public String nameAndTypeDescriptor(int index) throws ClassFormatException {
        require(index, ConstantPoolTag.NAME_AND_TYPE);
        return utf8(readU2(data, offsets[index] + 2));
    }

    /**
     * The {@code NameAndType} index of a {@code Dynamic}/{@code InvokeDynamic} entry.
     *
     * @param index pool index
     * @return the referenced index
     * @throws ClassFormatException if the entry is neither {@code Dynamic} nor {@code InvokeDynamic}
     */
    private int dynamicNameAndType(int index) throws ClassFormatException {
        int rawTag = tag(index);
        if (rawTag != ConstantPoolTag.DYNAMIC.tag() && rawTag != ConstantPoolTag.INVOKE_DYNAMIC.tag()) {
            throw new ClassFormatException("constant pool index " + index + " is a "
                    + ConstantPoolTag.nameOf(rawTag) + ", expected a dynamic entry");
        }
        return readU2(data, offsets[index] + 2);
    }

    /**
     * Requires the given index to hold an entry of the expected kind.
     *
     * @param index    pool index
     * @param expected expected tag
     * @throws ClassFormatException if the index is out of range, unusable or of another kind
     */
    private void require(int index, ConstantPoolTag expected) throws ClassFormatException {
        int rawTag = tag(index);
        if (rawTag == 0) {
            throw new ClassFormatException("constant pool index " + index
                    + " is not usable (second slot of a long/double)");
        }
        if (rawTag != expected.tag()) {
            throw new ClassFormatException("constant pool index " + index + " is a "
                    + ConstantPoolTag.nameOf(rawTag) + ", expected a " + expected.key());
        }
    }

    /**
     * Reads a 16-bit unsigned big-endian value with a bounds check.
     *
     * @param data class-file bytes (not {@code null})
     * @param offset start index
     * @return the value
     * @throws ClassFormatException if the read would run past the end
     */
    private static int readU2(byte[] data, int offset) throws ClassFormatException {
        if (offset < 0 || offset + 2 > data.length) {
            throw new ClassFormatException("truncated class file: a 2-byte index at offset "
                    + offset + " runs past the end (" + data.length + " bytes)");
        }
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }
}
