package org.rogmann.mcp2sdk.java;

/**
 * One {@code invoke*} or {@code invokedynamic} instruction of a method body.
 *
 * <p>
 * {@link #opcode()} is the instruction itself ({@link JavaOpcode#INVOKEVIRTUAL} and friends - with
 * its mnemonic and its operand length), {@link #target()} the constant-pool reference it names:
 * owner, name, descriptor and kind ({@code method}, {@code interface} or - for
 * {@code invokedynamic} - {@code dynamic} with a {@code null} owner, because which method the call
 * reaches is decided by the bootstrap method). {@link #lambdaTarget()} is filled when the bootstrap
 * method was resolved to a lambda recipe: the method the synthetic {@code lambda$...} body (or the
 * method reference) actually calls.
 * </p>
 *
 * <p>
 * {@link #kind()} is the edge category a call path reports ({@link InvokeKind}) - {@code LAMBDA}
 * instead of {@code DYNAMIC} once the bootstrap was resolved. It is deliberately not the
 * instruction: two instructions can share a category, and an edge kind must survive a report that
 * no longer has the opcode at hand.
 * </p>
 *
 * @param offset       bytecode offset of the instruction - counted from the first byte of
 *                     the method's code array, as `javap` prints it (not from the start of the
 *                     class file)
 * @param opcode       the instruction ({@link JavaOpcode#INVOKEVIRTUAL} … {@link JavaOpcode#INVOKEDYNAMIC})
 * @param target       the referenced member (never {@code null})
 * @param lambdaTarget the resolved lambda implementation, {@code null} when not a resolved lambda
 * @param line         source line from the {@code LineNumberTable}, {@code -1} when unknown
 */
public record InvokeSite(int offset, JavaOpcode opcode, MemberSpec target, MemberSpec lambdaTarget,
        int line) {

    /**
     * @return the edge category - {@link InvokeKind#LAMBDA} for a resolved
     *         {@code invokedynamic}, {@link InvokeKind#DYNAMIC} for one that stayed unresolved
     * @throws IllegalStateException if the site holds no invoke instruction
     */
    public InvokeKind kind() {
        if (lambdaTarget != null) {
            return InvokeKind.LAMBDA;
        }
        return switch (opcode) {
            case INVOKESTATIC -> InvokeKind.STATIC;
            case INVOKESPECIAL -> InvokeKind.SPECIAL;
            case INVOKEVIRTUAL -> InvokeKind.VIRTUAL;
            case INVOKEINTERFACE -> InvokeKind.INTERFACE;
            case INVOKEDYNAMIC -> InvokeKind.DYNAMIC;
            default -> throw new IllegalStateException("not an invoke instruction: " + opcode.mnemonic());
        };
    }

    /**
     * @return the instruction's mnemonic ({@code invokevirtual})
     */
    public String mnemonic() {
        return opcode.mnemonic();
    }

    /**
     * @return the called member in one string: {@code owner#name descriptor}, or
     *         {@code #name descriptor} for an unresolved {@code invokedynamic}
     */
    public String targetName() {
        String owner = target.owner();
        return (owner == null ? "#" : owner + "#") + target.name() + target.descriptor();
    }

    /**
     * @return the name of the method a resolved lambda calls ({@code owner#name descriptor}) or
     *         {@code null}
     */
    public String lambdaName() {
        if (lambdaTarget == null) {
            return null;
        }
        return lambdaTarget.owner() + "#" + lambdaTarget.name() + lambdaTarget.descriptor();
    }
}
