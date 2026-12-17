package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;
import org.rogmann.mcp2sdk.java.InvokeKind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The edges of a code index, resolved under one dispatch mode and cached - the substrate every
 * graph answer ({@code callsOf}, {@code callersOf}, {@code reach}, {@code paths}) walks on.
 *
 * <p>
 * A call site names a declared target; the declarations it can reach are the dispatch set of that
 * target under the mode in force ({@link Dispatch}). Both are kept per edge, so a forward answer can
 * show the instruction <em>and</em> what it can reach, while a path search follows the reachable
 * declarations only.
 * </p>
 *
 * <p>
 * Three caches make repeated questions cheap: the class ids and the subtype closure per owner name,
 * and the dispatch set per {@code (owner, signature)}. Without them a forward question would resolve
 * the same target once per call site - and a method usually calls the same interface several times.
 * The edges of a method are memoized as well, because {@code reach}/{@code paths} ask for them more
 * than once (the search and the cycle analysis).
 * </p>
 */
final class GraphQuery {

    /** One call site and what it can reach. */
    record Edge(int siteIndex, CodeIndex.Site site, String target, int[] targets, boolean known,
            String reason) {

        /**
         * @return how many declarations the site can reach under the mode in force
         */
        int targetsCount() {
            return targets.length;
        }

        /**
         * @return true when the instruction decides the target (static, special, a resolved lambda)
         */
        boolean certain() {
            return site.kind().certain();
        }
    }

    /** Reason of an {@code invokedynamic} that is no lambda recipe. */
    static final String NO_TARGET = "no-target";

    /** Reason of a target whose owner is not in the index. */
    static final String NOT_IN_INDEX = "not-in-index";

    private static final int[] NONE = new int[0];

    private final CodeIndex code;
    private final ClassIndex index;
    private final DispatchMode mode;
    private final Map<String, Integer> byName;
    private final Map<String, int[]> roots = new HashMap<>();
    private final Map<String, int[]> closures = new HashMap<>();
    private final Map<String, Dispatch> dispatches = new HashMap<>();
    private final Map<Integer, List<Edge>> edges = new HashMap<>();

    /** Types the resolution passed through but could not read. */
    private final Set<String> missing = new TreeSet<>();

    /** Owners a call site names that the index does not contain. */
    private final Set<String> outside = new TreeSet<>();

    /**
     * @param code  the code index
     * @param index the class index
     * @param mode  the dispatch mode in force
     */
    GraphQuery(CodeIndex code, ClassIndex index, DispatchMode mode) {
        this.code = code;
        this.index = index;
        this.mode = mode;
        this.byName = Hierarchy.byName(index);
    }

    /**
     * @return the mode in force
     */
    DispatchMode mode() {
        return mode;
    }

    /**
     * @return the types the resolution walks through but cannot read
     */
    Set<String> missing() {
        return missing;
    }

    /**
     * @return the owners a call site names that the index does not contain
     */
    Set<String> outside() {
        return outside;
    }

    /**
     * @param owner a class name in internal form
     * @return its class ids, empty when the index does not contain it
     */
    int[] roots(String owner) {
        return roots.computeIfAbsent(owner, index::classIdsOf);
    }

    /**
     * @param owner     a class name in internal form
     * @param signature {@code name+descriptor}
     * @return the declarations this class resolves the signature to, under the mode in force
     */
    List<Integer> targets(String owner, String signature) {
        Dispatch dispatch = dispatch(owner, signature);
        if (dispatch == null) {
            return List.of();
        }
        return new ArrayList<>(dispatch.set(mode).keySet());
    }

    /**
     * @param owner     a class name in internal form
     * @param signature {@code name+descriptor}
     * @return the dispatch sets, {@code null} when the owner is not in the index
     */
    Dispatch dispatch(String owner, String signature) {
        if (owner == null) {
            return null;
        }
        String key = owner + '\u0000' + signature;
        if (dispatches.containsKey(key)) {
            return dispatches.get(key);
        }
        int[] classIds = roots(owner);
        Dispatch dispatch = null;
        if (classIds.length > 0) {
            int[] closure = closures.computeIfAbsent(owner,
                    name -> Hierarchy.closure(index, roots(name)));
            dispatch = Dispatch.of(code, index, byName, closure, classIds, signature, missing);
        }
        dispatches.put(key, dispatch);
        return dispatch;
    }

    /**
     * The call sites of one method, resolved under the mode in force.
     *
     * @param methodId a method
     * @return its edges, in bytecode order (empty for a method without a body)
     */
    List<Edge> successors(int methodId) {
        List<Edge> known = edges.get(methodId);
        if (known != null) {
            return known;
        }
        List<Edge> collected = new ArrayList<>();
        int count = code.siteCount(methodId);
        for (int siteIndex = 0; siteIndex < count; siteIndex++) {
            CodeIndex.Site site = code.site(methodId, siteIndex);
            String target = null;
            int[] targets = NONE;
            boolean resolvable = true;
            String reason = null;
            if (site.kind() == InvokeKind.DYNAMIC) {
                resolvable = false;
                reason = NO_TARGET;
            } else {
                String owner;
                String signature;
                if (site.kind() == InvokeKind.LAMBDA) {
                    target = site.lambda();
                    owner = ownerOf(target);
                    signature = signatureOf(target);
                } else {
                    target = site.owner() + "#" + site.name() + site.descriptor();
                    owner = site.owner();
                    signature = site.name() + site.descriptor();
                }
                Dispatch dispatch = dispatch(owner, signature);
                if (dispatch == null) {
                    resolvable = false;
                    reason = NOT_IN_INDEX;
                    if (owner != null) {
                        outside.add(owner);
                    }
                } else {
                    targets = toArray(dispatch.set(mode).keySet());
                }
            }
            collected.add(new Edge(siteIndex, site, target, targets, resolvable, reason));
        }
        edges.put(methodId, collected);
        return collected;
    }

    /**
     * @param methodIds the declarations of one dispatch set
     * @return them as an array
     */
    private static int[] toArray(Set<Integer> methodIds) {
        int[] array = new int[methodIds.size()];
        int position = 0;
        for (int methodId : methodIds) {
            array[position++] = methodId;
        }
        return array;
    }

    /**
     * @param key a lambda key ({@code owner#name+descriptor})
     * @return the owner, or {@code null} when the key is not that shape
     */
    static String ownerOf(String key) {
        int hash = key == null ? -1 : key.indexOf('#');
        return hash <= 0 ? null : key.substring(0, hash);
    }

    /**
     * @param key a lambda key ({@code owner#name+descriptor})
     * @return the signature, or {@code null} when the key is not that shape
     */
    static String signatureOf(String key) {
        int hash = key == null ? -1 : key.indexOf('#');
        return hash <= 0 || hash == key.length() - 1 ? null : key.substring(hash + 1);
    }
}
