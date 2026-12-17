package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The dispatch sets of one signature over one owner: which declaration each class of the closure
 * resolves to, once for each {@link DispatchMode}.
 *
 * <p>
 * The three sets come out of <em>one</em> pass over the closure, because they are three views of the
 * same resolution: {@code declared} resolves the owner only, {@code cha} every class of the closure,
 * {@code rta} the closure classes the bytecode instantiates. A caller that only needs one mode still
 * pays one pass - the cheap modes are cheap because the closure is small, not because less is
 * resolved.
 * </p>
 *
 * <p>
 * A static, private or final declaration is not widened at all: it cannot be overridden, so the
 * instruction decides and all three sets are the declaration itself ({@link #wideable()} is false,
 * which the answers report as {@code certainty: "certain"}).
 * </p>
 */
final class Dispatch {

    /** Resolved declarations of the declared owner: method id to the classes resolving to it. */
    private final Map<Integer, Set<Integer>> declared;

    /** Resolved declarations of the whole subtype closure. */
    private final Map<Integer, Set<Integer>> cha;

    /** Resolved declarations of the instantiated part of the closure. */
    private final Map<Integer, Set<Integer>> rta;

    /** False when the declaration cannot be overridden (static, private, final). */
    private final boolean wideable;

    private Dispatch(Map<Integer, Set<Integer>> declared, Map<Integer, Set<Integer>> cha,
            Map<Integer, Set<Integer>> rta, boolean wideable) {
        this.declared = declared;
        this.cha = cha;
        this.rta = rta;
        this.wideable = wideable;
    }

    /**
     * Resolves one signature over one owner.
     *
     * @param code      the code index
     * @param index     the class index
     * @param byName    internal class name to class id ({@link Hierarchy#byName})
     * @param closure   the subtype closure of the owner ({@link Hierarchy#closure})
     * @param roots     the class ids of the owner
     * @param signature {@code name+descriptor}
     * @param missing   collects the types the resolution passes through but cannot read
     * @return the three sets
     */
    static Dispatch of(CodeIndex code, ClassIndex index, Map<String, Integer> byName, int[] closure,
            int[] roots, String signature, Set<String> missing) {
        Hierarchy.Resolver resolver = new Hierarchy.Resolver(code, index, byName);
        Map<Integer, Set<Integer>> declared = new TreeMap<>();
        Map<Integer, Set<Integer>> cha = new TreeMap<>();
        Map<Integer, Set<Integer>> rta = new TreeMap<>();
        for (int classId : closure) {
            int methodId = resolver.resolve(classId, signature, missing);
            if (methodId < 0) {
                continue;
            }
            via(cha, methodId).add(classId);
            if (code.isInstantiated(classId)) {
                via(rta, methodId).add(classId);
            }
        }
        for (int root : roots) {
            int methodId = resolver.resolve(root, signature, missing);
            if (methodId >= 0) {
                via(declared, methodId).add(root);
            }
        }
        boolean wideable = wideable(code, declared.keySet());
        if (!wideable) {
            // Not overridable: the instruction decides, so every mode names the same declaration.
            cha = copy(declared);
            rta = copy(declared);
        }
        return new Dispatch(declared, cha, rta, wideable);
    }

    /**
     * @param mode a dispatch mode
     * @return the declarations of that mode (method id to the classes resolving to it)
     */
    Map<Integer, Set<Integer>> set(DispatchMode mode) {
        return switch (mode) {
            case DECLARED -> declared;
            case RTA -> rta;
            default -> cha;
        };
    }

    /**
     * @return false when the declaration cannot be overridden (static, private, final)
     */
    boolean wideable() {
        return wideable;
    }

    /**
     * @return true when no class of the closure resolves the signature (the index has no declaration)
     */
    boolean isEmpty() {
        return cha.isEmpty() && declared.isEmpty();
    }

    /**
     * @param code     the code index
     * @param declared the resolved declarations of the owner
     * @return true when a subtype can override them
     */
    private static boolean wideable(CodeIndex code, Set<Integer> declared) {
        for (int methodId : declared) {
            int access = code.methodAccessFlags(methodId);
            if ((access & (Hierarchy.ACC_STATIC | Hierarchy.ACC_PRIVATE | Hierarchy.ACC_FINAL)) != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param via a dispatch set
     * @param methodId a declaration
     * @return the set of classes resolving to that declaration
     */
    private static Set<Integer> via(Map<Integer, Set<Integer>> via, int methodId) {
        return via.computeIfAbsent(methodId, key -> new TreeSet<>());
    }

    /**
     * @param source a dispatch set
     * @return an independent copy of it
     */
    private static Map<Integer, Set<Integer>> copy(Map<Integer, Set<Integer>> source) {
        Map<Integer, Set<Integer>> copy = new TreeMap<>();
        for (Map.Entry<Integer, Set<Integer>> entry : source.entrySet()) {
            copy.put(entry.getKey(), new TreeSet<>(entry.getValue()));
        }
        return copy;
    }
}
