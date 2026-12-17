package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassFileReader;
import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;
import org.rogmann.mcp2sdk.java.CodeIndexBuild;
import org.rogmann.mcp2sdk.java.CodeIndexes;
import org.rogmann.mcp2sdk.java.Opts;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The call graph over a code index: what a method calls ({@code callsOf}) and who calls it
 * ({@code callersOf}).
 *
 * <p>
 * Both directions use the same resolution as {@code targetsOf} ({@link Dispatch}): a call site names
 * a <em>declared</em> target, and the declarations it can really reach are the dispatch set of that
 * target under the mode in force. So an edge in this graph is never "who is named" but "what can
 * run", and its certainty is the certainty of the instruction
 * ({@code invokestatic}/{@code invokespecial}/a resolved lambda are certain, a virtual or interface
 * call is possible).
 * </p>
 *
 * <p>
 * Both directions are bounded and say so: {@code depth} (how many hops), {@code maxRows} and
 * {@code maxTargets} cap the answer, the counts stay exact and a capped list is named in
 * {@code notes}. What the index cannot see is named in {@code warnings} - a target owner outside the
 * index ({@code java/util/List}) and a super type the resolution walks through but cannot read are
 * the two that occur in every real artifact.
 * </p>
 */
final class CallGraph {

    /** Default cap of the edge or caller list. */
    static final int DEFAULT_MAX_ROWS = 200;

    /** Hard cap of the edge or caller list. */
    static final int MAX_ROWS_LIMIT = 5000;

    /** Default cap of the declarations one edge names. */
    static final int DEFAULT_MAX_TARGETS = 20;

    /** Hard cap of the declarations one edge names. */
    static final int MAX_TARGETS_LIMIT = 200;

    /** Default number of hops. */
    static final int DEFAULT_DEPTH = 1;

    /** Hard number of hops (a call graph is not a search engine). */
    static final int MAX_DEPTH = 10;

    /** How many names a {@code via}/`lines`/`kinds` list carries before it is cut. */
    private static final int MAX_LISTED = 8;

    private CallGraph() {
        // static queries
    }

    /**
     * Answers {@code javaxref.callsOf}: the call sites of one method and what they can reach.
     *
     * @param handle  the code index handle
     * @param options {@code from} (required), {@code depth}, {@code dispatch}, {@code maxRows},
     *                {@code maxTargets}
     * @return the edges, their targets and the counting rule
     */
    static Map<String, Object> callsOf(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "from", "depth", "dispatch", "maxRows",
                "maxTargets");
        String from = opts.string("from");
        if (from == null) {
            throw new IllegalArgumentException("Option 'from' is required: 'owner#name' or"
                    + " 'owner#name+descriptor' (for example 'com/example/Service#run') - see"
                    + " javaxref.help().");
        }
        DispatchMode mode = DispatchMode.of(opts.string("dispatch"));
        int depth = opts.intInRange("depth", DEFAULT_DEPTH, 1, MAX_DEPTH);
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_ROWS, 1, MAX_ROWS_LIMIT);
        int maxTargets = opts.intInRange("maxTargets", DEFAULT_MAX_TARGETS, 1, MAX_TARGETS_LIMIT);
        MethodRef ref = MethodRef.parse("from", from);
        CodeIndexBuild build = CodeIndexes.of(handle);
        CodeIndex code = build.code();
        ClassIndex index = build.index();
        GraphQuery query = new GraphQuery(code, index, mode);

        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("from", from.trim());
        result.put("owner", ref.owner());
        result.put("className", ClassFileReader.toDotted(ref.owner()));
        result.put("name", ref.name());
        result.put("descriptor", ref.descriptor());
        result.put("dispatch", mode.key());
        result.put("definition", mode.definition());
        result.put("depth", depth);

        int[] roots = query.roots(ref.owner());
        if (roots.length == 0) {
            warnings.add(unknownOwner(ref.owner(), index));
            return empty(result, "not-in-index", warnings, notes, code, mode);
        }

        Map<Integer, Integer> reached = new LinkedHashMap<>();
        List<Integer> queue = new ArrayList<>();
        List<String> signatures = ref.descriptor() != null ? List.of(ref.descriptor())
                : Hierarchy.descriptorsNamed(code, ref.name());
        for (String signature : signatures) {
            for (int methodId : query.targets(ref.owner(), ref.name() + signature)) {
                if (!reached.containsKey(methodId)) {
                    reached.put(methodId, 0);
                    queue.add(methodId);
                }
            }
        }
        boolean found = !queue.isEmpty();
        result.put("known", true);
        result.put("found", found);
        if (!found) {
            notes.add("the index knows no declaration of '" + ref.name()
                    + (ref.descriptor() == null ? "" : ref.descriptor()) + "' in the closure of "
                    + ref.owner() + " - there is no body to walk");
            result.put("methods", List.of());
            result.put("edges", List.of());
            result.put("summary", summary(0, 0, 0));
            result.put("counts", Map.of("startMethods", 0, "methodsReached", 0, "sites", 0,
                    "edges", 0));
            result.put("coverage", DispatchSets.coverage(code, mode.key()));
            result.put("warnings", warnings);
            result.put("truncated", false);
            result.put("notes", notes);
            return result;
        }

        List<Map<String, Object>> startRows = new ArrayList<>();
        for (int methodId : queue) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("method", Hierarchy.key(code, methodId));
            row.put("className", ClassFileReader.toDotted(code.className(code.methodClassId(methodId))));
            row.put("name", code.methodName(methodId));
            row.put("descriptor", code.methodDescriptor(methodId));
            row.put("hasCode", code.methodHasCode(methodId));
            row.put("sites", code.siteCount(methodId));
            startRows.add(row);
        }

        List<Map<String, Object>> edges = new ArrayList<>();
        int certain = 0;
        int possible = 0;
        int sites = 0;
        int dynamic = 0;
        boolean truncated = false;
        int head = 0;
        while (head < queue.size()) {
            int methodId = queue.get(head++);
            int atDepth = reached.get(methodId);
            if (atDepth >= depth || !code.methodHasCode(methodId)) {
                continue;
            }
            for (GraphQuery.Edge edge : query.successors(methodId)) {
                sites++;
                if (edge.certain()) {
                    certain++;
                } else {
                    possible++;
                }
                if (GraphQuery.NO_TARGET.equals(edge.reason())) {
                    dynamic++;
                }
                if (atDepth + 1 <= depth) {
                    for (int targetId : edge.targets()) {
                        if (!reached.containsKey(targetId)) {
                            reached.put(targetId, atDepth + 1);
                            queue.add(targetId);
                        }
                    }
                }
                if (edges.size() < maxRows) {
                    edges.add(edgeRow(code, methodId, atDepth, edge, maxTargets));
                } else {
                    truncated = true;
                }
            }
        }

        if (truncated) {
            notes.add("the edge list is capped at maxRows=" + maxRows + " of " + sites
                    + " call sites - a lower bound");
        }
        notes.add("depth is " + depth + ": the call sites of the reached declarations were not"
                + " walked further (raise 'depth' for the next hop)");
        if (dynamic > 0) {
            notes.add(dynamic + " invokedynamic site(s) have no lambda recipe - a string"
                    + " concatenation, for example, produces no call edge");
        }
        if (!query.missing().isEmpty()) {
            warnings.add(missingWarning(query.missing()));
        }
        Set<String> outside = query.outside();
        if (!outside.isEmpty()) {
            warnings.add(outside.size() + " called owner(s) are not in the index ("
                    + Hierarchy.listed(outside) + ") - what they call is unknown, so this answer is"
                    + " a lower bound");
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("startMethods", startRows.size());
        counts.put("methodsReached", reached.size());
        counts.put("sites", sites);
        counts.put("edges", edges.size());
        counts.put("targets", countTargets(edges));
        result.put("methods", startRows);
        result.put("edges", edges);
        result.put("summary", summary(certain, possible, sites));
        result.put("counts", counts);
        result.put("coverage", DispatchSets.coverage(code, mode.key()));
        result.put("warnings", warnings);
        result.put("truncated", truncated);
        result.put("notes", notes);
        return result;
    }

    /**
     * Answers {@code javaxref.callersOf}: the methods whose call sites can reach a declaration.
     *
     * @param handle  the code index handle
     * @param options {@code to} (required), {@code depth}, {@code dispatch}, {@code maxRows}
     * @return the callers, their sites and the counting rule
     */
    static Map<String, Object> callersOf(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "to", "depth", "dispatch", "maxRows");
        String to = opts.string("to");
        if (to == null) {
            throw new IllegalArgumentException("Option 'to' is required: 'owner#name' or"
                    + " 'owner#name+descriptor' (for example 'com/example/Helper#load') - see"
                    + " javaxref.help().");
        }
        DispatchMode mode = DispatchMode.of(opts.string("dispatch"));
        int depth = opts.intInRange("depth", DEFAULT_DEPTH, 1, MAX_DEPTH);
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_ROWS, 1, MAX_ROWS_LIMIT);
        MethodRef ref = MethodRef.parse("to", to);
        CodeIndexBuild build = CodeIndexes.of(handle);
        CodeIndex code = build.code();
        ClassIndex index = build.index();
        GraphQuery query = new GraphQuery(code, index, mode);

        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("to", to.trim());
        result.put("owner", ref.owner());
        result.put("className", ClassFileReader.toDotted(ref.owner()));
        result.put("name", ref.name());
        result.put("descriptor", ref.descriptor());
        result.put("dispatch", mode.key());
        result.put("definition", mode.definition());
        result.put("depth", depth);

        int[] roots = query.roots(ref.owner());
        if (roots.length == 0) {
            warnings.add(unknownOwner(ref.owner(), index));
            return empty(result, "not-in-index", warnings, notes, code, mode);
        }

        List<String> signatures = ref.descriptor() != null ? List.of(ref.descriptor())
                : Hierarchy.descriptorsNamed(code, ref.name());
        Map<String, Set<Integer>> wanted = new TreeMap<>();
        for (String signature : signatures) {
            Set<Integer> declarations = new TreeSet<>(
                    query.targets(ref.owner(), ref.name() + signature));
            if (!declarations.isEmpty()) {
                wanted.put(ref.name() + signature, declarations);
            }
        }
        boolean found = !wanted.isEmpty();
        result.put("known", true);
        result.put("found", found);
        if (!found) {
            notes.add("the index knows no declaration of '" + ref.name()
                    + (ref.descriptor() == null ? "" : ref.descriptor()) + "' in the closure of "
                    + ref.owner() + " - no call site can name it");
            result.put("callers", List.of());
            result.put("summary", summary(0, 0));
            result.put("counts", Map.of("declarations", 0, "rounds", 0, "sitesScanned", 0));
            result.put("coverage", DispatchSets.coverage(code, mode.key()));
            result.put("warnings", warnings);
            result.put("truncated", false);
            result.put("notes", notes);
            return result;
        }

        Set<String> outside = query.outside();
        Map<Integer, Caller> callers = new LinkedHashMap<>();
        Map<String, Set<Integer>> current = wanted;
        int sitesScanned = 0;
        int round = 0;
        while (!current.isEmpty() && round < depth) {
            round++;
            final int hop = round;
            final Map<String, Set<Integer>> source = current;
            Map<String, Set<Integer>> next = new TreeMap<>();
            for (Map.Entry<String, Set<Integer>> entry : current.entrySet()) {
                final String signature = entry.getKey();
                final Set<Integer> declarations = entry.getValue();
                sitesScanned += code.eachSiteWithSignature(signature, (methodId, siteIndex) -> {
                    CodeIndex.Site site = code.site(methodId, siteIndex);
                    if (site.owner() == null) {
                        return;
                    }
                    Dispatch dispatch = query.dispatch(site.owner(), signature);
                    if (dispatch == null) {
                        outside.add(site.owner());
                        return;
                    }
                    Set<Integer> hit = new TreeSet<>(dispatch.set(mode).keySet());
                    hit.retainAll(declarations);
                    if (hit.isEmpty()) {
                        return;
                    }
                    caller(callers, methodId, hop, siteIndex, site, hit);
                    next.computeIfAbsent(code.methodSignature(methodId), key -> new TreeSet<>())
                            .add(methodId);
                });
            }
            // A lambda body has no call site of its own: the invokedynamic that creates it is the
            // edge, so the method holding that site is the caller.
            sitesScanned += code.eachLambdaSite((methodId, siteIndex, lambda) -> {
                String owner = GraphQuery.ownerOf(lambda);
                String signature = GraphQuery.signatureOf(lambda);
                Set<Integer> declarations = source.get(signature);
                if (owner == null || declarations == null) {
                    return;
                }
                Dispatch dispatch = query.dispatch(owner, signature);
                if (dispatch == null) {
                    outside.add(owner);
                    return;
                }
                Set<Integer> hit = new TreeSet<>(dispatch.set(mode).keySet());
                hit.retainAll(declarations);
                if (hit.isEmpty()) {
                    return;
                }
                caller(callers, methodId, hop, siteIndex, code.site(methodId, siteIndex), hit);
                next.computeIfAbsent(code.methodSignature(methodId), key -> new TreeSet<>())
                        .add(methodId);
            });
            current = next;
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        boolean truncated = false;
        int matchedSites = 0;
        for (Caller caller : callers.values()) {
            matchedSites += caller.sites();
            if (rows.size() >= maxRows) {
                truncated = true;
                continue;
            }
            rows.add(caller.row(code));
        }
        if (truncated) {
            notes.add("the caller list is capped at maxRows=" + maxRows + " of " + callers.size()
                    + " methods - a lower bound");
        }
        notes.add("the search stops after depth=" + depth + " hop(s): a caller that reaches the"
                + " declaration only through more calls is not listed (raise 'depth')");
        if (!query.missing().isEmpty()) {
            warnings.add(missingWarning(query.missing()));
        }
        if (!outside.isEmpty()) {
            warnings.add(outside.size() + " called owner(s) of this signature are not in the index"
                    + " (" + Hierarchy.listed(outside) + ") - a caller there is invisible, so this"
                    + " answer is a lower bound");
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("declarations", countDeclarations(wanted));
        counts.put("rounds", round);
        counts.put("callers", callers.size());
        counts.put("sites", matchedSites);
        counts.put("sitesScanned", sitesScanned);
        result.put("callers", rows);
        result.put("summary", summary(callers.size(), matchedSites));
        result.put("counts", counts);
        result.put("coverage", DispatchSets.coverage(code, mode.key()));
        result.put("warnings", warnings);
        result.put("truncated", truncated);
        result.put("notes", notes);
        return result;
    }

    // ------------------------------------------------------------------
    // Shared pieces
    // ------------------------------------------------------------------

    /**
     * One caller found by the backward search: the method, the hop it was found at and the sites
     * that reach the wanted declaration.
     */
    private static final class Caller {

        private final int methodId;
        private final int depth;
        private final Set<Long> siteKeys = new HashSet<>();
        private final Set<Integer> lines = new TreeSet<>();
        private final Set<String> kinds = new TreeSet<>();
        private final Set<Integer> via = new TreeSet<>();

        Caller(int methodId, int depth) {
            this.methodId = methodId;
            this.depth = depth;
        }

        /**
         * @param key  the site, as {@link #siteKey}
         * @param site the call site (its line and kind are collected)
         * @param hit  the wanted declarations this call site reaches
         */
        void add(long key, CodeIndex.Site site, Set<Integer> hit) {
            siteKeys.add(key);
            lines.add(site.line());
            kinds.add(site.kind().key());
            via.addAll(hit);
        }

        /**
         * @return how many distinct call sites of this method reach the declaration
         */
        int sites() {
            return siteKeys.size();
        }

        /**
         * @param code the code index
         * @return the result row
         */
        Map<String, Object> row(CodeIndex code) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("method", Hierarchy.key(code, methodId));
            row.put("className",
                    ClassFileReader.toDotted(code.className(code.methodClassId(methodId))));
            row.put("name", code.methodName(methodId));
            row.put("descriptor", code.methodDescriptor(methodId));
            row.put("depth", depth);
            row.put("sites", siteKeys.size());
            row.put("lines", capped(lines));
            row.put("lineCount", lines.size());
            row.put("kinds", new ArrayList<>(kinds));
            List<String> keys = new ArrayList<>();
            for (int method : via) {
                keys.add(Hierarchy.key(code, method));
            }
            keys.sort(null);
            if (keys.size() > MAX_LISTED) {
                keys = new ArrayList<>(keys.subList(0, MAX_LISTED));
            }
            row.put("via", keys);
            row.put("viaCount", via.size());
            return row;
        }
    }

    /**
     * Records one call site of one caller (the accumulator is created on first sight, and its
     * {@code depth} is the first - i.e. the shortest - hop it was found at).
     *
     * @param callers   the accumulators of this answer
     * @param methodId  the calling method
     * @param depth     the hop the caller was found at
     * @param siteIndex the position of the call site in that method
     * @param site      the call site
     * @param hit       the wanted declarations it reaches
     */
    private static void caller(Map<Integer, Caller> callers, int methodId, int depth,
            int siteIndex, CodeIndex.Site site, Set<Integer> hit) {
        Caller caller = callers.computeIfAbsent(methodId, id -> new Caller(id, depth));
        caller.add(siteKey(methodId, siteIndex), site, hit);
    }

    /**
     * @param methodId  a method
     * @param siteIndex the position of one of its sites
     * @return a key that identifies the site
     */
    private static long siteKey(int methodId, int siteIndex) {
        return ((long) methodId << 32) | (siteIndex & 0xFFFFFFFFL);
    }

    /**
     * @param code        the code index
     * @param methodId    the method the site stands in
     * @param depth       the hop
     * @param edge        the resolved call site
     * @param maxTargets  the cap of the target list
     * @return the edge row
     */
    private static Map<String, Object> edgeRow(CodeIndex code, int methodId, int depth,
            GraphQuery.Edge edge, int maxTargets) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("from", Hierarchy.key(code, methodId));
        row.put("depth", depth);
        row.put("kind", edge.site().kind().key());
        row.put("opcode", edge.site().opcode().mnemonic());
        row.put("certainty", edge.certain() ? JavaXref.CERTAIN : JavaXref.POSSIBLE);
        row.put("line", edge.site().line());
        row.put("offset", edge.site().offset());
        row.put("target", edge.target());
        List<String> keys = new ArrayList<>();
        for (int declaration : edge.targets()) {
            keys.add(Hierarchy.key(code, declaration));
        }
        keys.sort(null);
        List<String> listed = keys.size() > maxTargets ? keys.subList(0, maxTargets) : keys;
        row.put("targets", new ArrayList<>(listed));
        row.put("targetsCount", edge.targetsCount());
        row.put("known", edge.known());
        if (edge.reason() != null) {
            row.put("reason", edge.reason());
        }
        return row;
    }

    /**
     * @param certain  edges whose instruction decides the target
     * @param possible edges whose target depends on the runtime type
     * @param total    all edges
     * @return the summary with the counting rule
     */
    private static Map<String, Object> summary(int certain, int possible, int total) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("certain", certain);
        summary.put("possible", possible);
        summary.put("total", total);
        summary.put("definition", "one entry per call site of the walked methods; an edge is"
                + " certain when the instruction decides its target (invokestatic, invokespecial,"
                + " a resolved lambda) and possible when the runtime type or the bootstrap does -"
                + " the target list of an edge is the dispatch width of the mode in force");
        return summary;
    }

    /**
     * @param callers number of calling methods
     * @param sites   number of their call sites that reach the declaration
     * @return the summary with the counting rule
     */
    private static Map<String, Object> summary(int callers, int sites) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("callers", callers);
        summary.put("sites", sites);
        summary.put("definition", "one row per method whose call site can reach the declaration"
                + " under the dispatch mode in force; 'sites' counts the call sites of that"
                + " method that do, so a row with several sites is several calls");
        return summary;
    }

    /**
     * @param result the result map to complete
     * @param reason why nothing can be answered
     * @param warnings the warnings of the answer
     * @param notes    the notes of the answer
     * @param code     the code index
     * @param mode     the dispatch mode in force
     * @return the result, with empty lists and the reason
     */
    private static Map<String, Object> empty(Map<String, Object> result, String reason,
            List<String> warnings, List<String> notes, CodeIndex code, DispatchMode mode) {
        result.put("known", false);
        result.put("found", false);
        result.put("reason", reason);
        result.put("methods", List.of());
        result.put("edges", List.of());
        result.put("callers", List.of());
        result.put("summary", summary(0, 0, 0));
        result.put("counts", Map.of());
        result.put("coverage", DispatchSets.coverage(code, mode.key()));
        result.put("warnings", warnings);
        result.put("truncated", false);
        result.put("notes", notes);
        return result;
    }

    /**
     * @param owner a class name that is not in the index
     * @param index the class index
     * @return the warning for it
     */
    private static String unknownOwner(String owner, ClassIndex index) {
        return "'" + owner + "' is not in the index: only classes of the walked sources can be"
                + " followed - the JDK and jars outside the analysis are invisible here. "
                + Hierarchy.nearest(index, owner);
    }

    /**
     * @param missing the types the resolution could not read
     * @return the warning for them
     */
    private static String missingWarning(Set<String> missing) {
        return missing.size() + " type(s) the resolution walks through are not in the index ("
                + Hierarchy.listed(missing) + ") - a declaration there is invisible, so this"
                + " answer is a lower bound";
    }

    /**
     * @param edges the edge rows
     * @return the sum of their {@code targetsCount}
     */
    private static int countTargets(List<Map<String, Object>> edges) {
        int count = 0;
        for (Map<String, Object> edge : edges) {
            count += ((Number) edge.get("targetsCount")).intValue();
        }
        return count;
    }

    /**
     * @param wanted the declarations per signature
     * @return how many distinct declarations are wanted
     */
    private static int countDeclarations(Map<String, Set<Integer>> wanted) {
        Set<Integer> all = new TreeSet<>();
        for (Set<Integer> declarations : wanted.values()) {
            all.addAll(declarations);
        }
        return all.size();
    }

    /**
     * @param values the lines of the caller's sites
     * @return at most {@link #MAX_LISTED} of them
     */
    private static List<Integer> capped(Set<Integer> values) {
        List<Integer> listed = new ArrayList<>();
        for (int value : values) {
            if (listed.size() >= MAX_LISTED) {
                break;
            }
            listed.add(value);
        }
        return listed;
    }
}
