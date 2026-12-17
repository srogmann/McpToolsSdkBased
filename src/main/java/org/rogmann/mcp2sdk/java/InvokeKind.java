package org.rogmann.mcp2sdk.java;

import java.util.Locale;

/**
 * The category of one call site - what a call path reports about an edge, independent of the
 * instruction that produced it.
 *
 * <p>
 * The distinction that matters for an analysis is not the opcode but whether the bytecode decides
 * the target: {@code invokestatic} and {@code invokespecial} do, a virtual or interface call does
 * not (the runtime type decides), and an {@code invokedynamic} is decided by its bootstrap method -
 * resolved to a lambda body it is certain, otherwise (string concatenation, exotic recipes) it
 * stays {@link #DYNAMIC}. That is {@link #certain()}, and it is the one property a path has to
 * inherit from its edges.
 * </p>
 *
 * <p>
 * Two instructions can share a category ({@code invokestatic} and a resolved lambda are both
 * certain, {@code invokevirtual} and {@code invokeinterface} are both only possible), so this is
 * deliberately not {@link JavaOpcode}: a report keeps the category after the opcode is gone, and
 * the opcode stays on {@link InvokeSite#opcode()} where the raw instruction belongs.
 * </p>
 */
public enum InvokeKind {

    /** {@code invokestatic} - the target is decided by the instruction. */
    STATIC,

    /** {@code invokespecial} ({@code super()}, a private method, a constructor) - decided. */
    SPECIAL,

    /** {@code invokevirtual} - the runtime type decides. */
    VIRTUAL,

    /** {@code invokeinterface} - the runtime type decides. */
    INTERFACE,

    /** An {@code invokedynamic} resolved to its lambda body or method reference - decided. */
    LAMBDA,

    /** An {@code invokedynamic} whose bootstrap is no lambda recipe (string concatenation, …). */
    DYNAMIC;

    /**
     * @return true when the instruction (or the resolved bootstrap method) decides the target, so a
     *         path over this edge is a proof rather than a possibility
     */
    public boolean certain() {
        return this == STATIC || this == SPECIAL || this == LAMBDA;
    }

    /**
     * @return the category as it is reported in a result map ({@code static}, {@code special},
     *         {@code virtual}, {@code interface}, {@code lambda}, {@code dynamic})
     */
    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }
}
