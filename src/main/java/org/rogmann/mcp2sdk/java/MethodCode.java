package org.rogmann.mcp2sdk.java;

import java.util.List;

/**
 * One method of a class file: its identity, its access flags and - when it has a body - the place
 * of that body in the class-file bytes.
 *
 * <p>
 * Nothing is copied: {@link #codeOffset()} and {@link #codeLength()} address the {@code code[]}
 * array inside the class bytes, so a caller walks the instructions in place. A method without a
 * body ({@code abstract}, {@code native}, or an interface method without {@code default}) has
 * {@code codeOffset == -1}; {@link #hasCode()} says so instead of letting a reader compute
 * nonsense.
 * </p>
 *
 * <p>
 * {@link #attributesOffset()} is the start of the {@code Code} attribute's own attribute table
 * (the table's {@code attributes_count} field sits two bytes before it) - that is where a scanner
 * finds the {@code LineNumberTable} without having to recompute the exception table's length.
 * </p>
 *
 * @param accessFlags     the method's {@code access_flags}
 * @param name            the name as stored ({@code run}, {@code <init>}, {@code lambda$run$0})
 * @param descriptor      the descriptor as stored ({@code (Ljava/lang/String;I)V})
 * @param maxStack        {@code max_stack} of the {@code Code} attribute, -1 without a body
 * @param maxLocals       {@code max_locals}, -1 without a body
 * @param codeOffset      offset of {@code code[0]}, -1 without a body
 * @param codeLength      {@code code_length}, 0 without a body
 * @param attributesOffset offset of the {@code Code} attribute's attribute table, -1
 *                         without a body
 * @param annotations     internal names of the annotation types on this method
 *                        ({@code org/example/Bean}), empty when it carries none - the values of
 *                        the annotations are skipped, and the nested annotation types inside them
 *                        are not collected
 */
public record MethodCode(int accessFlags, String name, String descriptor, int maxStack,
        int maxLocals, int codeOffset, int codeLength, int attributesOffset,
        List<String> annotations) {

    /** {@code ACC_STATIC}. */
    private static final int ACC_STATIC = 0x0008;

    /** {@code ACC_NATIVE}. */
    private static final int ACC_NATIVE = 0x0100;

    /** {@code ACC_ABSTRACT}. */
    private static final int ACC_ABSTRACT = 0x0400;

    /**
     * @return true if the method has a {@code Code} attribute
     */
    public boolean hasCode() {
        return codeOffset >= 0;
    }

    /**
     * @return {@code name + descriptor}, the form a call path names a method with
     */
    public String signature() {
        return name + descriptor;
    }

    /**
     * @return true for a static method
     */
    public boolean isStatic() {
        return (accessFlags & ACC_STATIC) != 0;
    }

    /**
     * @return true for a native method
     */
    public boolean isNative() {
        return (accessFlags & ACC_NATIVE) != 0;
    }

    /**
     * @return true for an abstract method
     */
    public boolean isAbstract() {
        return (accessFlags & ACC_ABSTRACT) != 0;
    }
}
