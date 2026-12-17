package org.rogmann.mcp2sdk.javaxref;

import java.util.Locale;

/**
 * The dispatch mode of a {@code targetsOf} answer: which of the three declaration sets a caller
 * chooses to reason with.
 *
 * <p>
 * The mode does <em>not</em> change what is computed - {@code targetsOf} reports all three sets side
 * by side, because only their difference tells whether a statement hangs on the dispatch width. It
 * selects which set the result echoes as {@code targets}, and it is the vocabulary a later
 * {@code paths}/{@code reach} takes over.
 * </p>
 *
 * <p>
 * {@link #CHA} is the default: the module is built for foreign applications in which a container
 * creates its beans through reflection, so a virtual call has no {@code new} at its use site for an
 * RTA to see. A path found under {@code cha} is a proof under <em>some</em> instantiation - the
 * right modality for "could service X be affected" - while {@link #RTA} is the narrowest set and
 * the one that can lose targets.
 * </p>
 */
public enum DispatchMode {

    /**
     * Only the declaration the instruction names, resolved from the declared owner up its super
     * chain.
     *
     * <p>
     * This is what {@code invokestatic}/{@code invokespecial} decides, and a lower bound for a
     * virtual call: the runtime type may still be a subtype that overrides the method.
     * </p>
     */
    DECLARED("declared", "declared: the declaration the instruction names, resolved from the owner"
            + " up its super chain; the runtime type may still be a subtype, so the set is a lower"
            + " bound unless the method is static, private or final"),

    /**
     * Every declaration in the subtype closure of the owner, inside the index.
     *
     * <p>
     * A call site of the method can reach each of them under <em>some</em> instantiation, so a path
     * through one of them is a proof under that instantiation. Implementations in jars outside the
     * analysis are missing - the answer names them in its warnings.
     * </p>
     */
    CHA("cha", "cha: every declaration in the subtype closure of the owner inside the index; a call"
            + " site of this method can reach each of them under some instantiation, so a path"
            + " through one of them is a proof under that instantiation"),

    /**
     * Only the declarations reached by classes the bytecode instantiates with {@code new}.
     *
     * <p>
     * The narrowest set, and the one that can <em>lose</em> targets: a container creates its beans by
     * reflection, and a factory method's {@code new} says nothing about which bean the container
     * hands out. Offered for the question "which of these can a test really hit", never as the
     * default.
     * </p>
     */
    RTA("rta", "rta: only declarations reached by classes the bytecode instantiates with 'new' -"
            + " classes created by reflection, by the JDK or by a container are missing, so this set"
            + " can lose targets");

    /** The mode a caller gets when the option is absent: the widest honest one. */
    public static final DispatchMode DEFAULT = CHA;

    /** The mode as it is reported in a result map. */
    private final String key;

    /** The one sentence that says what a row of this mode's set is a proof of. */
    private final String definition;

    DispatchMode(String key, String definition) {
        this.key = key;
        this.definition = definition;
    }

    /**
     * @return the mode as a result map reports it ({@code declared}, {@code cha}, {@code rta})
     */
    public String key() {
        return key;
    }

    /**
     * @return the one sentence that says what the set of this mode means (part of every answer)
     */
    public String definition() {
        return definition;
    }

    /**
     * Parses the {@code dispatch} option.
     *
     * @param value the option value, may be {@code null}
     * @return the mode, {@link #DEFAULT} when the value is {@code null}
     * @throws IllegalArgumentException if the value is no mode name
     */
    public static DispatchMode of(String value) {
        if (value == null) {
            return DEFAULT;
        }
        String key = value.trim().toLowerCase(Locale.ROOT);
        for (DispatchMode mode : values()) {
            if (mode.key.equals(key)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Option 'dispatch' must be one of " + keys()
                + " (got '" + value + "') - see javaxref.help().");
    }

    /**
     * @return the mode names as an error message lists them ({@code declared, cha, rta})
     */
    public static String keys() {
        StringBuilder keys = new StringBuilder();
        for (DispatchMode mode : values()) {
            if (!keys.isEmpty()) {
                keys.append(", ");
            }
            keys.append(mode.key);
        }
        return keys.toString();
    }
}
