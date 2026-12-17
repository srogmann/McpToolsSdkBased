package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.List;

/**
 * The part of a class file this reader looks at: version, access flags, hierarchy and the
 * constant pool.
 *
 * <p>
 * Fields, methods and attributes are deliberately absent - a member's bytecode lives in attributes
 * (the {@code Code} attribute), and reimplementing that is the job of {@code javap -c}, not of a
 * pool reader.
 * </p>
 *
 * @param major       class-file major version (61 for Java 17)
 * @param minor       class-file minor version
 * @param accessFlags the class access flags ({@code ACC_PUBLIC} etc.)
 * @param internalName internal name of this class ({@code com/example/Foo})
 * @param superName   internal name of the super class, {@code null} for {@code java/lang/Object}
 *                    and for {@code module-info}
 * @param interfaces  internal names of the implemented interfaces, in declaration order
 * @param pool        the constant pool
 */
public record ClassFile(int major, int minor, int accessFlags, String internalName, String superName,
        List<String> interfaces, ConstantPool pool) {

    /**
     * @return the class name in dot form ({@code com.example.Foo})
     */
    public String className() {
        return ClassFileReader.toDotted(internalName);
    }

    /**
     * @return the version as {@code "61.0 (Java 17)"}, the form {@code javap} uses
     */
    public String versionText() {
        return ClassFileReader.formatVersion(major, minor);
    }

    /**
     * @return the access flags as words ({@code ["public", "final"]})
     */
    public List<String> accessFlagNames() {
        return accessFlagNames(accessFlags);
    }

    /**
     * Names the access flags, for callers that keep the number only (a compact index row).
     *
     * @param accessFlags the raw flag word
     * @return the flags as words ({@code ["public", "final"]})
     */
    public static List<String> accessFlagNames(int accessFlags) {
        List<String> names = new ArrayList<>();
        if ((accessFlags & 0x0001) != 0) {
            names.add("public");
        }
        if ((accessFlags & 0x0002) != 0) {
            names.add("private");
        }
        if ((accessFlags & 0x0004) != 0) {
            names.add("protected");
        }
        if ((accessFlags & 0x0008) != 0) {
            names.add("static");
        }
        if ((accessFlags & 0x0010) != 0) {
            names.add("final");
        }
        // 0x0020 (ACC_SUPER) is deliberately not named: it says nothing about the super class,
        // it is set on every class but module-info, and javap does not print it either. The raw
        // value keeps it.
        if ((accessFlags & 0x0200) != 0) {
            names.add("interface");
        }
        if ((accessFlags & 0x0400) != 0) {
            names.add("abstract");
        }
        if ((accessFlags & 0x1000) != 0) {
            names.add("synthetic");
        }
        if ((accessFlags & 0x2000) != 0) {
            names.add("annotation");
        }
        if ((accessFlags & 0x4000) != 0) {
            names.add("enum");
        }
        if ((accessFlags & 0x8000) != 0) {
            names.add("module");
        }
        return List.copyOf(names);
    }
}
