package org.rogmann.mcp2sdk.java;

/**
 * One entry of the {@code BootstrapMethods} attribute - the recipe an {@code invokedynamic}
 * instruction names by its 0-based index.
 *
 * <p>
 * Only the shape is read: the bootstrap method itself (a method handle in the pool) and its static
 * arguments as pool indices. Interpreting them is {@link #lambdaImplementation(ConstantPool)}'s job
 * for the one recipe a call graph cares about ({@code java/lang/invoke/LambdaMetafactory}); every
 * other recipe stays unresolved instead of being guessed.
 * </p>
 *
 * <p>
 * The argument array is the reader's own array, not a copy - treat it as read-only.
 * </p>
 *
 * @param methodRef pool index of the bootstrap method handle
 * @param arguments pool indices of the static arguments, in attribute order
 */
public record BootstrapMethod(int methodRef, int[] arguments) {

    /** Owner of the lambda recipes the reader understands. */
    public static final String LAMBDA_METAFACTORY = "java/lang/invoke/LambdaMetafactory";

    /** Owner of the string-concatenation recipe (it produces no call edge). */
    public static final String STRING_CONCAT_FACTORY = "java/lang/invoke/StringConcatFactory";

    /**
     * The bootstrap method of this entry.
     *
     * @param pool the class's constant pool
     * @return the referenced method (owner {@code java/lang/invoke/LambdaMetafactory} and friends)
     * @throws ClassFormatException if the reference is not a method handle or a member reference
     */
    public MemberSpec bootstrapMethod(ConstantPool pool) throws ClassFormatException {
        return pool.memberRef(pool.methodHandleReference(methodRef));
    }

    /**
     * The method a lambda bootstrapped by this entry calls: the second static argument of
     * {@code LambdaMetafactory}'s recipes is a method handle to the implementation method (the
     * synthetic {@code lambda$...} body or a method reference).
     *
     * @param pool the class's constant pool
     * @return the implementation method, or {@code null} when this is not a lambda recipe (or the
     *         handle is missing, e.g. a hand-crafted class file)
     * @throws ClassFormatException if a pool index is broken
     */
    public MemberSpec lambdaImplementation(ConstantPool pool) throws ClassFormatException {
        MemberSpec bootstrap = bootstrapMethod(pool);
        if (!LAMBDA_METAFACTORY.equals(bootstrap.owner())) {
            return null;
        }
        if (arguments.length < 2) {
            return null;
        }
        int implHandle = arguments[1];
        if (pool.tag(implHandle) != ConstantPoolTag.METHOD_HANDLE.tag()) {
            return null;
        }
        return pool.memberRef(pool.methodHandleReference(implHandle));
    }

    /**
     * @param pool the class's constant pool
     * @return true when this entry is the string-concatenation recipe (no call edge)
     * @throws ClassFormatException if the reference is broken
     */
    public boolean isStringConcat(ConstantPool pool) throws ClassFormatException {
        return STRING_CONCAT_FACTORY.equals(bootstrapMethod(pool).owner());
    }
}
