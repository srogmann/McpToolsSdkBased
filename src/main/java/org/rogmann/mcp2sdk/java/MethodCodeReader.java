package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads the method table, the {@code BootstrapMethods} attribute and the annotations of a class
 * file.
 *
 * <p>
 * This is the additive second reader beside {@link ClassFileReader}: that one stops after the
 * {@code interfaces} array (a pool question does not need more), this one continues from
 * {@link ConstantPool#dataEnd()} and interprets exactly three things - where a method's
 * {@code Code} attribute lies, what the {@code BootstrapMethods} entries say, and which annotation
 * types sit on the class and on its methods (both retentions, {@code RuntimeVisibleAnnotations}
 * and {@code RuntimeInvisibleAnnotations}, because the analysis reads the file and never a loaded
 * class). Every other attribute ({@code Signature}, {@code StackMapTable},
 * {@code LocalVariableTable}, …) and every annotation <em>value</em> is skipped by its declared
 * length, so a class file from a newer JDK is read as long as its pool is understood.
 * </p>
 *
 * <p>
 * Of an annotation only its type is kept: the element values are walked (they are nested
 * structures with nested annotations of their own) and dropped, so a class that uses an annotation
 * with a large array or a self-made class literal costs the same as one without.
 * </p>
 *
 * <p>
 * The reader refuses rather than guesses: a length that runs past the end, a method table that is
 * cut short, a {@code Code} attribute whose {@code code_length} is impossible, an annotation whose
 * structure does not end where its attribute length says, or an unknown {@code element_value} tag
 * is an error naming the method and the offset - never a half-read method list.
 * </p>
 */
public final class MethodCodeReader {

    /** Highest {@code code_length} the JVM accepts (JVMS 4.7.3). */
    private static final int MAX_CODE_LENGTH = 65535;

    /** Size of one {@code exception_table} entry. */
    private static final int EXCEPTION_ENTRY_BYTES = 8;

    /** Size of a member's fixed header: access, name, descriptor, attributes_count. */
    private static final int MEMBER_HEADER_BYTES = 8;

    /** Size of an attribute's fixed header: name index and length. */
    private static final int ATTRIBUTE_HEADER_BYTES = 6;

    /** Size of the {@code Code} attribute's fixed header before {@code code[]}. */
    private static final int CODE_HEADER_BYTES = 8;

    /** The two attributes this reader keeps - a class or method annotation list, per retention. */
    private static final List<String> ANNOTATION_ATTRIBUTES = List.of("RuntimeVisibleAnnotations",
            "RuntimeInvisibleAnnotations");

    /**
     * Deepest nesting of annotation element values this reader walks. The limit exists because the
     * values are a recursive structure parsed straight from the bytes: 16 levels are far more than
     * any compiler emits, and a broken file fails by name instead of by stack overflow.
     */
    private static final int MAX_ANNOTATION_DEPTH = 16;

    private MethodCodeReader() {
        // static reader
    }

    /**
     * Reads the methods and bootstrap methods of a class file.
     *
     * @param data class-file bytes
     * @param pool the constant pool already parsed from those bytes
     * @return the method table and the bootstrap methods
     * @throws ClassFormatException if the file is truncated or a structure is impossible
     */
    public static ClassCode read(byte[] data, ConstantPool pool) throws ClassFormatException {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (pool == null) {
            throw new IllegalArgumentException("pool must not be null");
        }
        int position = pool.dataEnd();
        require(data, position, 6, "class header");
        position += 6; // access_flags, this_class, super_class
        int interfaceCount = u2(data, position, "interfaces_count");
        position += 2;
        require(data, position, 2L * interfaceCount, "interfaces array");
        position += 2 * interfaceCount;

        int fieldCount = u2(data, position, "fields_count");
        position += 2;
        for (int index = 0; index < fieldCount; index++) {
            position = skipMember(data, position, "field", index);
        }

        int methodCount = u2(data, position, "methods_count");
        position += 2;
        List<MethodCode> methods = new ArrayList<>(methodCount);
        for (int index = 0; index < methodCount; index++) {
            MethodRead read = readMethod(data, pool, position, index);
            methods.add(read.method());
            position = read.end();
        }

        int attributeCount = u2(data, position, "attributes_count of the class");
        position += 2;
        List<BootstrapMethod> bootstraps = List.of();
        List<String> annotations = new ArrayList<>();
        for (int index = 0; index < attributeCount; index++) {
            int nameIndex = u2(data, position, "attribute_name_index");
            long length = u4(data, position + 2, "attribute_length");
            int body = position + ATTRIBUTE_HEADER_BYTES;
            require(data, body, length, "class attribute " + index);
            String attribute = pool.utf8(nameIndex);
            if ("BootstrapMethods".equals(attribute)) {
                bootstraps = parseBootstrapMethods(data, body, (int) length);
            } else if (ANNOTATION_ATTRIBUTES.contains(attribute)) {
                readAnnotations(data, pool, body, (int) length, annotations,
                        "class attribute " + index + " (" + attribute + ")");
            }
            position = body + (int) length;
        }
        return new ClassCode(pool, methods, bootstraps, List.copyOf(annotations));
    }

    /**
     * Reads one method entry including its attributes.
     *
     * @param data     class-file bytes
     * @param pool     constant pool
     * @param position offset of the {@code access_flags}
     * @param index    index of the method, for messages
     * @return the method and the offset after it
     * @throws ClassFormatException if the entry is truncated or its {@code Code} attribute is broken
     */
    private static MethodRead readMethod(byte[] data, ConstantPool pool, int position, int index)
            throws ClassFormatException {
        require(data, position, MEMBER_HEADER_BYTES, "method " + index + " header");
        int accessFlags = u2(data, position, "access_flags");
        String name = pool.utf8(u2(data, position + 2, "name_index"));
        String descriptor = pool.utf8(u2(data, position + 4, "descriptor_index"));
        int attributeCount = u2(data, position + 6, "attributes_count of method " + index);
        position += MEMBER_HEADER_BYTES;
        String where = "method " + index + " (" + name + descriptor + ")";

        int maxStack = -1;
        int maxLocals = -1;
        int codeOffset = -1;
        int codeLength = -1;
        int codeAttributes = -1;
        List<String> annotations = new ArrayList<>();
        for (int attribute = 0; attribute < attributeCount; attribute++) {
            int attributeName = u2(data, position, "attribute_name_index of " + where);
            long length = u4(data, position + 2, "attribute_length of " + where);
            int body = position + ATTRIBUTE_HEADER_BYTES;
            require(data, body, length, "attribute of " + where);
            String attributeType = pool.utf8(attributeName);
            if ("Code".equals(attributeType)) {
                maxStack = u2(data, body, "max_stack of " + where);
                maxLocals = u2(data, body + 2, "max_locals of " + where);
                long declared = u4(data, body + 4, "code_length of " + where);
                if (declared <= 0 || declared > MAX_CODE_LENGTH) {
                    throw new ClassFormatException(where + ": code_length " + declared
                            + " is impossible (1.." + MAX_CODE_LENGTH + ")");
                }
                codeLength = (int) declared;
                codeOffset = body + CODE_HEADER_BYTES;
                require(data, codeOffset, codeLength, "code array of " + where);
                int exceptionTable = codeOffset + codeLength;
                int exceptionCount = u2(data, exceptionTable, "exception_table_length of " + where);
                int attributesCount = exceptionTable + 2 + EXCEPTION_ENTRY_BYTES * exceptionCount;
                codeAttributes = attributesCount + 2; // the count field itself, then the table
                if (codeAttributes > body + (int) length) {
                    throw new ClassFormatException(where + ": the exception table ends at offset "
                            + attributesCount + ", past the Code attribute (ends at "
                            + (body + (int) length) + ")");
                }
            } else if (ANNOTATION_ATTRIBUTES.contains(attributeType)) {
                readAnnotations(data, pool, body, (int) length, annotations,
                        where + ", attribute " + attribute + " (" + attributeType + ")");
            }
            position = body + (int) length;
        }
        MethodCode method = new MethodCode(accessFlags, name, descriptor, maxStack, maxLocals,
                codeOffset, codeLength == -1 ? 0 : codeLength, codeAttributes,
                List.copyOf(annotations));
        return new MethodRead(method, position);
    }

    /**
     * Skips one field entry including its attributes.
     *
     * @param data     class-file bytes
     * @param position offset of the {@code access_flags}
     * @param kind     {@code "field"}, for messages
     * @param index    index of the member, for messages
     * @return the offset after the entry
     * @throws ClassFormatException if the entry is truncated
     */
    private static int skipMember(byte[] data, int position, String kind, int index)
            throws ClassFormatException {
        require(data, position, MEMBER_HEADER_BYTES, kind + " " + index + " header");
        int attributeCount = u2(data, position + 6, "attributes_count of " + kind + " " + index);
        position += MEMBER_HEADER_BYTES;
        for (int attribute = 0; attribute < attributeCount; attribute++) {
            long length = u4(data, position + 2, "attribute_length of " + kind + " " + index);
            int body = position + ATTRIBUTE_HEADER_BYTES;
            require(data, body, length, "attribute of " + kind + " " + index);
            position = body + (int) length;
        }
        return position;
    }

    /**
     * Reads the {@code BootstrapMethods} attribute.
     *
     * @param data     class-file bytes
     * @param position offset of the attribute body
     * @param length   declared attribute length
     * @return the entries, in attribute order
     * @throws ClassFormatException if the attribute is truncated or inconsistent
     */
    private static List<BootstrapMethod> parseBootstrapMethods(byte[] data, int position,
            int length) throws ClassFormatException {
        int end = position + length;
        int count = u2(data, position, "num_bootstrap_methods");
        position += 2;
        List<BootstrapMethod> entries = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            int methodRef = u2(data, position, "bootstrap_method_ref");
            int argumentCount = u2(data, position + 2, "num_bootstrap_arguments");
            int argumentsStart = position + 4;
            require(data, argumentsStart, 2L * argumentCount, "bootstrap arguments");
            int[] arguments = new int[argumentCount];
            for (int argument = 0; argument < argumentCount; argument++) {
                arguments[argument] = u2(data, argumentsStart + 2 * argument, "bootstrap argument");
            }
            position = argumentsStart + 2 * argumentCount;
            entries.add(new BootstrapMethod(methodRef, arguments));
        }
        if (position != end) {
            throw new ClassFormatException("BootstrapMethods attribute: the entries end at offset "
                    + position + ", but the attribute declares its end at " + end);
        }
        return List.copyOf(entries);
    }

    /**
     * Reads the annotation types of one {@code RuntimeVisibleAnnotations} or
     * {@code RuntimeInvisibleAnnotations} attribute.
     *
     * <p>
     * Only the types are collected: every annotation's element value pairs are walked and dropped
     * ({@link #skipElementValue}), because an element value may contain a class literal, an enum
     * constant, an array or another annotation - a structure whose shape this module never asks
     * about but must traverse exactly, or the next {@code u2} would be read at the wrong place.
     * </p>
     *
     * @param data     class-file bytes
     * @param pool     constant pool (for the type descriptors)
     * @param position offset of the attribute body (its {@code num_annotations})
     * @param length   declared attribute length
     * @param out      collector of the annotation types, in attribute order
     * @param what     what is being read, for the message
     * @throws ClassFormatException if the structure is truncated, unknown or does not end where the
     *                              attribute length says
     */
    private static void readAnnotations(byte[] data, ConstantPool pool, int position, int length,
            List<String> out, String what) throws ClassFormatException {
        int end = position + length;
        int count = u2(data, position, "num_annotations of " + what);
        position += 2;
        for (int index = 0; index < count; index++) {
            int typeIndex = u2(data, position, "annotation type_index of " + what);
            out.add(annotationType(pool.utf8(typeIndex), what));
            position = skipAnnotation(data, position, what);
        }
        if (position != end) {
            throw new ClassFormatException(what + ": the annotations end at offset " + position
                    + ", but the attribute declares its end at " + end);
        }
    }

    /**
     * Walks one {@code annotation} structure and its element value pairs.
     *
     * @param data     class-file bytes
     * @param position offset of the annotation's {@code type_index}
     * @param what     what is being read, for the message
     * @return the offset after the annotation
     * @throws ClassFormatException if the structure is truncated
     */
    private static int skipAnnotation(byte[] data, int position, String what)
            throws ClassFormatException {
        int pairs = u2(data, position + 2, "num_element_value_pairs of " + what);
        int cursor = position + 4;
        for (int pair = 0; pair < pairs; pair++) {
            cursor = skipElementValue(data, cursor + 2, what, 0); // after element_name_index
        }
        return cursor;
    }

    /**
     * Walks one {@code element_value} structure.
     *
     * <p>
     * The tags are the ones of JVMS 4.7.16.1: the constants ({@code B C D F I J S Z s c}) cost one
     * pool index, an enum constant two, an array a count and that many values, and a nested
     * annotation is the structure again. Everything else is refused by tag - an unknown tag means
     * the bytes are not what this reader thinks they are.
     * </p>
     *
     * @param data     class-file bytes
     * @param position offset of the {@code tag}
     * @param what     what is being read, for the message
     * @param depth    nesting depth, bounded by {@link #MAX_ANNOTATION_DEPTH}
     * @return the offset after the value
     * @throws ClassFormatException if the tag is unknown, the structure truncated or nested too deep
     */
    private static int skipElementValue(byte[] data, int position, String what, int depth)
            throws ClassFormatException {
        if (depth > MAX_ANNOTATION_DEPTH) {
            throw new ClassFormatException(what + ": annotation element values are nested deeper"
                    + " than " + MAX_ANNOTATION_DEPTH + " levels at offset " + position);
        }
        int tag = u1(data, position, "element_value tag of " + what);
        switch (tag) {
            case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c':
                return position + 3; // tag + const_value_index
            case 'e':
                return position + 5; // tag + type_name_index + const_name_index
            case '@':
                return skipAnnotation(data, position + 1, what);
            case '[':
                int count = u2(data, position + 1, "num_values of " + what);
                int cursor = position + 3;
                for (int index = 0; index < count; index++) {
                    cursor = skipElementValue(data, cursor, what, depth + 1);
                }
                return cursor;
            default:
                throw new ClassFormatException(what + ": unknown element_value tag " + tag
                        + " at offset " + position + " (expected one of B C D F I J S Z s c e @ [)");
        }
    }

    /**
     * @param descriptor the annotation type as the pool stores it ({@code Lorg/example/Bean;})
     * @param what       what is being read, for the message
     * @return the internal name ({@code org/example/Bean})
     * @throws ClassFormatException if the descriptor is no class descriptor
     */
    private static String annotationType(String descriptor, String what)
            throws ClassFormatException {
        if (descriptor.length() < 3 || descriptor.charAt(0) != 'L'
                || descriptor.charAt(descriptor.length() - 1) != ';') {
            throw new ClassFormatException(what + ": annotation type '" + descriptor
                    + "' is no class descriptor (expected L…;)");
        }
        return descriptor.substring(1, descriptor.length() - 1);
    }

    /**
     * Reads an 8-bit unsigned value with a bounds check.
     *
     * @param data   class-file bytes
     * @param offset start index
     * @param what   structure being read, for the message
     * @return the value
     * @throws ClassFormatException if the read would run past the end
     */
    private static int u1(byte[] data, int offset, String what) throws ClassFormatException {
        require(data, offset, 1, what);
        return data[offset] & 0xFF;
    }

    /**
     * Reads a 16-bit unsigned big-endian value with a bounds check.
     *
     * @param data   class-file bytes
     * @param offset start index
     * @param what   structure being read, for the message
     * @return the value
     * @throws ClassFormatException if the read would run past the end
     */
    private static int u2(byte[] data, int offset, String what) throws ClassFormatException {
        require(data, offset, 2, what);
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    /**
     * Reads a 32-bit unsigned big-endian value with a bounds check.
     *
     * @param data   class-file bytes
     * @param offset start index
     * @param what   structure being read, for the message
     * @return the value
     * @throws ClassFormatException if the read would run past the end
     */
    private static long u4(byte[] data, int offset, String what) throws ClassFormatException {
        require(data, offset, 4, what);
        return ((long) (data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }

    /**
     * Requires a range to lie inside the class bytes.
     *
     * @param data   class-file bytes
     * @param offset start of the range
     * @param length length of the range
     * @param what   structure being read, for the message
     * @throws ClassFormatException if the range leaves the class bytes
     */
    private static void require(byte[] data, int offset, long length, String what)
            throws ClassFormatException {
        if (offset < 0 || length < 0 || offset + length > data.length) {
            throw new ClassFormatException("truncated class file: " + what + " needs " + length
                    + " bytes at offset " + offset + ", but only "
                    + Math.max(0, data.length - offset) + " are left (" + data.length + " bytes)");
        }
    }

    /**
     * One read method and the offset after it.
     *
     * @param method the method
     * @param end    offset after the method entry
     */
    private record MethodRead(MethodCode method, int end) {
    }
}
