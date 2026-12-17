package org.rogmann.mcp2sdk.java;

/**
 * One member reference of a constant pool: which class, which name, which descriptor and what kind
 * of reference it is.
 *
 * <p>
 * The descriptor is kept as stored ({@code "(Ljava/lang/String;I)V"}), because that is what a
 * bytecode comparison and a javap output use; {@link Descriptors} decodes it on request. Names are
 * in their internal form ({@code com/example/Foo}), not dot-separated.
 * </p>
 *
 * @param owner      internal name of the referenced class ({@code com/example/Foo}), {@code null}
 *                   for a {@link #KIND_DYNAMIC dynamic} entry (its owner is decided by the
 *                   bootstrap method, which is not read)
 * @param name       member name, e.g. {@code add} or {@code <init>}
 * @param descriptor field descriptor ({@code I}) or method descriptor ({@code (I)V})
 * @param kind       {@link #KIND_METHOD}, {@link #KIND_INTERFACE}, {@link #KIND_FIELD} or
 *                   {@link #KIND_DYNAMIC}
 */
public record MemberSpec(String owner, String name, String descriptor, String kind) {

    /** {@code CONSTANT_Methodref}. */
    public static final String KIND_METHOD = "method";

    /** {@code CONSTANT_InterfaceMethodref}. */
    public static final String KIND_INTERFACE = "interface";

    /** {@code CONSTANT_Fieldref}. */
    public static final String KIND_FIELD = "field";

    /** {@code CONSTANT_InvokeDynamic} or {@code CONSTANT_Dynamic}. */
    public static final String KIND_DYNAMIC = "dynamic";
}
