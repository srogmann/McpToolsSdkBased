package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassFileReader;
import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;
import org.rogmann.mcp2sdk.java.CodeIndexBuild;
import org.rogmann.mcp2sdk.java.CodeIndexes;
import org.rogmann.mcp2sdk.java.Opts;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The path search over a code index: is there a way from these methods to that method
 * ({@code reach}), and which ways are there ({@code paths}).
 *
 * <p>
 * The graph is walked forward from the caller's start set, over the edges {@link GraphQuery}
 * resolves under the dispatch mode - so "a path" means a chain of call sites that can really reach
 * the following declaration, not a chain of names. The search itself is a breadth-first walk with a
 * visited set (which is what makes a recursive graph terminate); the strongly connected components
 * of the walked part are computed afterwards ({@link #cycles}) so the answer can <em>name</em> the
 * recursion instead of pretending the graph were a tree.
 * </p>
 *
 * <p>
 * Paths are enumerated down the distance ladder: the search computes how many hops each walked
 * method is away from the target and follows a hop only when it lowers that distance, so every path
 * found is the shortest chain from its start method (all of them, up to {@code maxPaths}). A longer
 * detour is deliberately not enumerated - the shortest chains are the proofs, and an exhaustive
 * enumeration of every detour would cost minutes for an answer nobody reads. A path stops at the
 * target and is simple (no method twice). A path is {@code certain} when every edge on it is - a
 * chain of {@code possible} edges proves nothing more than a chain of {@code possible} edges, which
 * is exactly why the per-edge certainty travels with the path.
 * </p>
 *
 * <p>
 * What the answer cannot know is named: a target owner outside the index, a super type the
 * resolution cannot read, a start set the index does not contain, and every cap ({@code maxDepth},
 * {@code maxMethods}, {@code maxPaths}) - each makes the answer a lower bound, and the answer says
 * so.
 * </p>
 */
final class Paths {

    /** Default number of hops the search follows. */
    static final int DEFAULT_MAX_DEPTH = 8;

    /** Hard number of hops. */
    static final int MAX_DEPTH = 20;

    /** Default cap of methods the search walks. */
    static final int DEFAULT_MAX_METHODS = 2000;

    /** Hard cap of methods the search walks. */
    static final int MAX_METHODS = 20000;

    /** Default cap of the paths {@code paths} reports. */
    static final int DEFAULT_MAX_PATHS = 10;

    /** Hard cap of the paths {@code paths} reports. */
    static final int MAX_PATHS = 100;

    /** Steps the path enumeration may take before it stops and says so. */
    private static final int MAX_DFS_STEPS = 200_000;

    /** How many methods a cycle row lists before it is cut (the size stays exact). */
    private static final int MAX_LISTED = 8;

    /** How many cycles the answer lists. */
    private static final int MAX_CYCLES = 10;

    private Paths() {
        // static queries
    }

    /**
     * Answers {@code javaxref.reach}: does a call chain from one of the start methods reach the
     * target?
     *
     * @param handle  the code index handle
     * @param options {@code from} (required), {@code to} (required), {@code dispatch},
     *                {@code maxDepth}, {@code maxMethods}, {@code onlyCertain}
     * @return the answer, the shortest proof path and what it is based on
     */
    static Map<String, Object> reach(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "from", "to", "dispatch", "maxDepth", "maxMethods",
                "onlyCertain");
        return answer(handle, opts, false);
    }

    /**
     * Answers {@code javaxref.paths}: up to {@code maxPaths} call chains from the start methods to
     * the target, each the shortest chain from its start.
     *
     * @param handle  the code index handle
     * @param options {@code from} (required), {@code to} (required), {@code dispatch},
     *                {@code maxDepth}, {@code maxMethods}, {@code maxPaths}, {@code onlyCertain}
     * @return the paths, their certainty and what they are based on
     */
    static Map<String, Object> paths(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "from", "to", "dispatch", "maxDepth", "maxMethods",
                "maxPaths", "onlyCertain");
        return answer(handle, opts, true);
    }

    /**
     * The common body of both functions.
     *
     * @param handle    the code index handle
     * @param opts      the parsed options
     * @param withPaths true for {@code paths} (a list), false for {@code reach} (one path)
     * @return the result map
     */
    private static Map<String, Object> answer(String handle, Opts opts, boolean withPaths) {
        List<String> froms = opts.strings("from");
        if (froms.isEmpty()) {
            throw new IllegalArgumentException("Option 'from' is required: a method reference"
                    + " ('owner#name' or 'owner#name+descriptor'), a class name, or an array of"
                    + " those - see javaxref.help().");
        }
        String to = opts.string("to");
        if (to == null) {
            throw new IllegalArgumentException("Option 'to' is required: 'owner#name' or"
                    + " 'owner#name+descriptor' (for example 'com/example/Helper#load') - see"
                    + " javaxref.help().");
        }
        DispatchMode mode = DispatchMode.of(opts.string("dispatch"));
        int maxDepth = opts.intInRange("maxDepth", DEFAULT_MAX_DEPTH, 1, MAX_DEPTH);
        int maxMethods = opts.intInRange("maxMethods", DEFAULT_MAX_METHODS, 1, MAX_METHODS);
        boolean onlyCertain = opts.bool("onlyCertain", false);
        int maxPaths = withPaths ? opts.intInRange("maxPaths", DEFAULT_MAX_PATHS, 1, MAX_PATHS) : 1;
        MethodRef target = MethodRef.parse("to", to);
        CodeIndexBuild build = CodeIndexes.of(handle);
        CodeIndex code = build.code();
        ClassIndex index = build.index();
        GraphQuery query = new GraphQuery(code, index, mode);

        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("from", froms);
        result.put("to", to.trim());
        result.put("owner", target.owner());
        result.put("className", ClassFileReader.toDotted(target.owner()));
        result.put("name", target.name());
        result.put("descriptor", target.descriptor());
        result.put("dispatch", mode.key());
        result.put("definition", mode.definition());
        result.put("maxDepth", maxDepth);
        result.put("onlyCertain", onlyCertain);

        int[] targetRoots = query.roots(target.owner());
        if (targetRoots.length == 0) {
            warnings.add(unknownOwner("to", target.owner(), index));
            return empty(result, "not-in-index", warnings, notes, code, mode, withPaths);
        }
        Set<Integer> wanted = new TreeSet<>();
        for (String signature : signaturesOf(code, target)) {
            wanted.addAll(query.targets(target.owner(), target.name() + signature));
        }
        if (wanted.isEmpty()) {
            notes.add("the index knows no declaration of '" + target.name()
                    + (target.descriptor() == null ? "" : target.descriptor()) + "' in the closure of "
                    + target.owner() + " - no call site can name it");
            return empty(result, "not-a-known-method", warnings, notes, code, mode, withPaths);
        }

        Set<Integer> starts = new TreeSet<>();
        List<String> unknownStarts = new ArrayList<>();
        for (String value : froms) {
            if (value.indexOf('#') < 0) {
                String owner = Hierarchy.internalNameOf(value);
                if (query.roots(owner).length == 0) {
                    unknownStarts.add(owner);
                    continue;
                }
                starts.addAll(classMethods(query, code, owner));
            } else {
                MethodRef ref = MethodRef.parse("from", value);
                if (query.roots(ref.owner()).length == 0) {
                    unknownStarts.add(ref.owner());
                    continue;
                }
                for (String signature : signaturesOf(code, ref)) {
                    starts.addAll(query.targets(ref.owner(), ref.name() + signature));
                }
            }
        }
        if (!unknownStarts.isEmpty()) {
            warnings.add(unknownStarts.size() + " start owner(s) are not in the index ("
                    + Hierarchy.listed(new TreeSet<>(unknownStarts)) + ") - a path that begins there"
                    + " is invisible, so this answer is a lower bound");
        }
        if (starts.isEmpty()) {
            warnings.add("no start method is in the index: " + String.join(", ", froms));
            return empty(result, "not-in-index", warnings, notes, code, mode, withPaths);
        }

        Search search = new Search(query, code, starts, wanted, maxDepth, maxMethods, onlyCertain);
        // "is there a path" needs the shortest one - "which paths" needs the neighbourhood.
        search.explore(!withPaths);
        List<Path> found = search.enumerate(withPaths ? maxPaths + 1 : 1);
        boolean pathCapHit = withPaths && found.size() > maxPaths;
        if (pathCapHit) {
            found = new ArrayList<>(found.subList(0, maxPaths));
        }
        boolean foundPath = !found.isEmpty();
        result.put("known", true);
        result.put("found", foundPath);

        if (!foundPath) {
            notes.add("no call chain reaches '" + target.name()
                    + (target.descriptor() == null ? "" : target.descriptor()) + "' within "
                    + maxDepth + " hop(s): the walk filled " + search.level().size()
                    + " methods and " + search.edgesWalked() + " followable call sites");
            if (search.methodCapHit()) {
                warnings.add("the walk hit maxMethods=" + maxMethods + ": the reached set is a"
                        + " lower bound, so 'not found' is not a proof - raise maxMethods");
            }
            if (search.stepCapHit()) {
                warnings.add("the path enumeration hit its step cap - 'not found' is a lower bound");
            }
            if (onlyCertain) {
                // A filter that hides a path must name it: run the same search without it once.
                Search unfiltered = new Search(query, code, starts, wanted, maxDepth, maxMethods,
                        false);
                unfiltered.explore(true);
                List<Path> alternative = unfiltered.enumerate(1);
                if (alternative.isEmpty()) {
                    notes.add("onlyCertain: true changed nothing: there is no path even without the"
                            + " filter");
                } else {
                    notes.add("onlyCertain: true dropped a path of " + alternative.get(0).steps().size()
                            + " hop(s) because it contains a possible edge - run without"
                            + " onlyCertain to see it");
                }
            }
        }

        List<Map<String, Object>> pathRows = new ArrayList<>();
        int certainPaths = 0;
        int possiblePaths = 0;
        for (Path path : found) {
            boolean certain = path.certain();
            if (certain) {
                certainPaths++;
            } else {
                possiblePaths++;
            }
            pathRows.add(pathRow(code, path));
        }
        if (withPaths) {
            result.put("paths", pathRows);
        } else {
            result.put("path", foundPath ? pathRows.get(0) : List.of());
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("certain", certainPaths);
        summary.put("possible", possiblePaths);
        summary.put("total", found.size());
        summary.put("definition", "one entry per path, each the SHORTEST chain from its start"
                + " method (a longer detour is not enumerated); a path is certain when EVERY edge"
                + " on it is certain (invokestatic, invokespecial, a resolved lambda), possible as"
                + " soon as one edge depends on the runtime type or the bootstrap; 'total' is the"
                + " number of paths reported, not the number that exists");
        result.put("summary", summary);

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("startMethods", starts.size());
        counts.put("targetDeclarations", wanted.size());
        counts.put("methodsReached", search.level().size());
        counts.put("methodsExpanded", search.expanded().size());
        counts.put("edgesWalked", search.edgesWalked());
        counts.put("paths", found.size());
        List<Map<String, Object>> cycles = search.cycleRows();
        counts.put("cycles", search.cycleCount());
        result.put("cycles", cycles);
        result.put("counts", counts);
        result.put("coverage", DispatchSets.coverage(code, mode.key()));
        if (!query.missing().isEmpty()) {
            warnings.add(missingWarning(query.missing()));
        }
        if (!query.outside().isEmpty()) {
            warnings.add(query.outside().size() + " called owner(s) are not in the index ("
                    + Hierarchy.listed(query.outside()) + ") - a path through them is invisible, so"
                    + " this answer is a lower bound");
        }
        if (search.stoppedAtTarget()) {
            notes.add("the walk stopped as soon as the target was reached (breadth first: the first"
                    + " hit is the shortest chain), so 'counts' and 'cycles' describe that part"
                    + " only");
        }
        if (search.cycleCount() > 0) {
            notes.add(search.cycleCount() + " cycle(s) in the walked part: a recursive cluster"
                    + " neither proves nor forbids a path - the search visited every method of it"
                    + " once");
        }
        if (search.cycleCount() > MAX_CYCLES) {
            notes.add("'cycles' lists the first " + MAX_CYCLES + " of " + search.cycleCount()
                    + " cycles");
        }
        if (foundPath) {
            notes.add("each path is the shortest chain from its start method: a hop is only taken"
                    + " when it lowers the distance to the target, so a longer detour that also"
                    + " reaches it is not enumerated");
        }
        if (search.stepCapHit()) {
            notes.add("the path enumeration stopped after " + MAX_DFS_STEPS + " steps - the path"
                    + " list is a lower bound");
        }
        if (pathCapHit) {
            notes.add("the path list is capped at maxPaths=" + maxPaths + " - there are more paths,"
                    + " so the list is a lower bound");
        }
        result.put("warnings", warnings);
        result.put("truncated", search.methodCapHit() || search.stepCapHit() || pathCapHit);
        result.put("notes", notes);
        return result;
    }

    /**
     * The declarations of a class, each widened by the dispatch mode - the class form of a
     * {@code from} entry.
     *
     * @param query the graph query
     * @param code  the code index
     * @param owner the class name in internal form
     * @return the method ids the class (and its subtypes' overrides) declare
     */
    private static List<Integer> classMethods(GraphQuery query, CodeIndex code, String owner) {
        List<Integer> methods = new ArrayList<>();
        for (int classId : query.roots(owner)) {
            for (int index = 0; index < code.methodCount(classId); index++) {
                int methodId = code.methodId(classId, index);
                String signature = code.methodSignature(methodId);
                methods.addAll(query.targets(code.className(classId), signature));
            }
        }
        return methods;
    }

    /**
     * @param code the code index
     * @param ref  a method reference
     * @return the descriptors to answer (one, or every overload the index declares)
     */
    private static List<String> signaturesOf(CodeIndex code, MethodRef ref) {
        return ref.descriptor() != null ? List.of(ref.descriptor())
                : Hierarchy.descriptorsNamed(code, ref.name());
    }

    /**
     * @param code the code index
     * @param path one path
     * @return its result row: the hops with their edges, and the certainty of the whole chain
     */
    private static Map<String, Object> pathRow(CodeIndex code, Path path) {
        List<Map<String, Object>> edges = new ArrayList<>();
        int from = path.start();
        for (Step step : path.steps()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("from", Hierarchy.key(code, from));
            row.put("to", Hierarchy.key(code, step.target()));
            row.put("kind", step.edge().site().kind().key());
            row.put("opcode", step.edge().site().opcode().mnemonic());
            row.put("certainty", step.edge().certain() ? JavaXref.CERTAIN : JavaXref.POSSIBLE);
            row.put("line", step.edge().site().line());
            row.put("offset", step.edge().site().offset());
            row.put("declared", step.edge().target());
            edges.add(row);
            from = step.target();
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("from", Hierarchy.key(code, path.start()));
        row.put("hops", path.steps().size());
        row.put("certainty", path.certain() ? JavaXref.CERTAIN : JavaXref.POSSIBLE);
        row.put("edges", edges);
        return row;
    }

    /**
     * @param result the result map to complete
     * @param reason why nothing can be answered
     * @param warnings the warnings of the answer
     * @param notes    the notes of the answer
     * @param code     the code index
     * @param mode     the dispatch mode in force
     * @param withPaths true for {@code paths}, false for {@code reach}
     * @return the result with empty lists
     */
    private static Map<String, Object> empty(Map<String, Object> result, String reason,
            List<String> warnings, List<String> notes, CodeIndex code, DispatchMode mode,
            boolean withPaths) {
        result.put("known", false);
        result.put("found", false);
        result.put("reason", reason);
        if (withPaths) {
            result.put("paths", List.of());
        } else {
            result.put("path", List.of());
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("certain", 0);
        summary.put("possible", 0);
        summary.put("total", 0);
        summary.put("definition", "no path was computed, so there is nothing to count");
        result.put("summary", summary);
        result.put("cycles", List.of());
        result.put("counts", Map.of());
        result.put("coverage", DispatchSets.coverage(code, mode.key()));
        result.put("warnings", warnings);
        result.put("truncated", false);
        result.put("notes", notes);
        return result;
    }

    /**
     * @param option the option that carried the name ({@code to}, {@code from})
     * @param owner  the class name that is not in the index
     * @param index  the class index
     * @return the warning for it
     */
    private static String unknownOwner(String option, String owner, ClassIndex index) {
        return "'" + owner + "' (option '" + option + "') is not in the index: only classes of the"
                + " walked sources can be followed - the JDK and jars outside the analysis are"
                + " invisible here. " + Hierarchy.nearest(index, owner);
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

    /** One hop of a path: the edge and the declaration it takes. */
    record Step(GraphQuery.Edge edge, int target) {
    }

    /**
     * One path: the start method and the hops taken.
     *
     * @param start the start method
     * @param steps the hops, in order
     */
    record Path(int start, List<Step> steps) {

        /**
         * @return true when every edge of the path decides its target
         */
        boolean certain() {
            for (Step step : steps) {
                if (!step.edge().certain()) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * The walk of one query: what is reachable from the starts within the depth, and which paths
     * lead to the target.
     */
    private static final class Search {

        private final GraphQuery query;
        private final CodeIndex code;
        private final int[] starts;
        private final Set<Integer> wanted;
        private final int maxDepth;
        private final int maxMethods;
        private final boolean certainOnly;
        private final Map<Integer, Integer> level = new LinkedHashMap<>();
        private final Set<Integer> expanded = new HashSet<>();

        /** Hops from each walked method to the target, -absent for a method that cannot reach it. */
        private Map<Integer, Integer> distance;
        private int edgesWalked;
        private int dfsSteps;
        private boolean methodCapHit;
        private boolean stepCapHit;
        private boolean stoppedAtTarget;
        private List<int[]> cycles;

        Search(GraphQuery query, CodeIndex code, Set<Integer> starts, Set<Integer> wanted,
                int maxDepth, int maxMethods, boolean certainOnly) {
            this.query = query;
            this.code = code;
            this.starts = new int[starts.size()];
            int position = 0;
            for (int start : starts) {
                this.starts[position++] = start;
            }
            this.wanted = wanted;
            this.maxDepth = maxDepth;
            this.maxMethods = maxMethods;
            this.certainOnly = certainOnly;
        }

        /**
         * Walks the graph from the starts up to {@code maxDepth}, collecting the reached methods.
         *
         * <p>
         * With {@code stopAtTarget} the walk ends as soon as a wanted declaration is discovered. A
         * breadth-first walk discovers by distance, so the first hit is the shortest chain - and for
         * "is there a path" nothing else is needed: a depth-8 walk over {@code cha} touches thousands
         * of methods, while the answer is usually one or two hops away.
         * </p>
         *
         * @param stopAtTarget true to end the walk at the first discovered target
         */
        void explore(boolean stopAtTarget) {
            Deque<Integer> queue = new ArrayDeque<>();
            for (int start : starts) {
                level.put(start, 0);
                if (stopAtTarget && wanted.contains(start)) {
                    stoppedAtTarget = true;
                    return;
                }
                queue.add(start);
            }
            while (!queue.isEmpty()) {
                int node = queue.poll();
                int depth = level.get(node);
                if (depth >= maxDepth || !expanded.add(node)) {
                    continue;
                }
                if (expanded.size() > maxMethods) {
                    methodCapHit = true;
                    break;
                }
                for (GraphQuery.Edge edge : query.successors(node)) {
                    if (!followable(edge)) {
                        continue;
                    }
                    edgesWalked++;
                    for (int target : edge.targets()) {
                        if (!level.containsKey(target)) {
                            level.put(target, depth + 1);
                            if (stopAtTarget && wanted.contains(target)) {
                                stoppedAtTarget = true;
                                return;
                            }
                            queue.add(target);
                        }
                    }
                }
            }
        }

        /**
         * @param edge a call site
         * @return true when the search may follow it
         */
        private boolean followable(GraphQuery.Edge edge) {
            return edge.known() && (!certainOnly || edge.certain());
        }

        /**
         * Computes, for every walked method, how many hops it is away from the target - the basis
         * of the path enumeration, and the reason it does not have to try every hop budget.
         *
         * <p>
         * A backward breadth-first walk over the walked subgraph: from the wanted declarations
         * (distance 0) back over the call sites that reach them. What the walk cannot reach has no
         * distance, so no path search ever enters it.
         * </p>
         */
        private void computeDistance() {
            if (distance != null) {
                return;
            }
            distance = new HashMap<>();
            Map<Integer, List<Integer>> predecessors = new HashMap<>();
            for (int node : expanded) {
                for (GraphQuery.Edge edge : query.successors(node)) {
                    if (!followable(edge)) {
                        continue;
                    }
                    for (int target : edge.targets()) {
                        predecessors.computeIfAbsent(target, key -> new ArrayList<>()).add(node);
                    }
                }
            }
            Deque<Integer> queue = new ArrayDeque<>();
            // A target may be discovered but not expanded (the early stop of 'reach', or a target at
            // maxDepth): it has no outgoing edges to walk, but it is the end of the ladder.
            for (int node : level.keySet()) {
                if (wanted.contains(node)) {
                    distance.put(node, 0);
                    queue.add(node);
                }
            }
            while (!queue.isEmpty()) {
                int node = queue.poll();
                int steps = distance.get(node);
                for (int predecessor : predecessors.getOrDefault(node, List.of())) {
                    if (!distance.containsKey(predecessor)) {
                        distance.put(predecessor, steps + 1);
                        queue.add(predecessor);
                    }
                }
            }
        }

        /**
         * Enumerates the shortest paths, all of them up to {@code maxPaths}.
         *
         * <p>
         * A hop is followed only if it lowers the distance to the target, so every path found has
         * exactly the length of the shortest chain and no branch is walked twice for nothing. A
         * longer chain is deliberately not enumerated: the question is "how can this be reached",
         * and the shortest chains are the proofs - an exhaustive enumeration of every detour would
         * cost minutes for an answer nobody reads.
         * </p>
         *
         * @param maxPaths the cap
         * @return the paths found
         */
        List<Path> enumerate(int maxPaths) {
            computeDistance();
            List<Path> found = new ArrayList<>();
            for (int start : starts) {
                if (wanted.contains(start)) {
                    found.add(new Path(start, List.of()));
                    break;
                }
            }
            for (int start : starts) {
                if (found.size() >= maxPaths || stepCapHit) {
                    break;
                }
                if (distance.getOrDefault(start, -1) <= 0) {
                    continue;
                }
                List<Step> path = new ArrayList<>();
                Set<Integer> onPath = new HashSet<>();
                onPath.add(start);
                descend(start, start, path, onPath, found, maxPaths);
            }
            return found;
        }

        /**
         * Depth-first enumeration of the shortest chains: a hop is taken only when it lowers the
         * distance to the target, and the target ends the path.
         *
         * @param start    the start method of the current path
         * @param node     the current method
         * @param path     the hops taken so far
         * @param onPath   the methods on the current path (a path is simple)
         * @param found    the paths found so far
         * @param maxPaths the cap
         */
        private void descend(int start, int node, List<Step> path, Set<Integer> onPath,
                List<Path> found, int maxPaths) {
            if (stepCapHit || found.size() >= maxPaths) {
                return;
            }
            if (++dfsSteps > MAX_DFS_STEPS) {
                stepCapHit = true;
                return;
            }
            if (wanted.contains(node)) {
                found.add(new Path(start, new ArrayList<>(path)));
                return;
            }
            int here = distance.getOrDefault(node, -1);
            if (here <= 0) {
                return;
            }
            for (GraphQuery.Edge edge : query.successors(node)) {
                if (!followable(edge)) {
                    continue;
                }
                for (int target : edge.targets()) {
                    if (onPath.contains(target) || distance.getOrDefault(target, -1) != here - 1) {
                        continue;
                    }
                    path.add(new Step(edge, target));
                    onPath.add(target);
                    descend(start, target, path, onPath, found, maxPaths);
                    onPath.remove(target);
                    path.remove(path.size() - 1);
                    if (found.size() >= maxPaths || stepCapHit) {
                        return;
                    }
                }
            }
        }

        /**
         * @return the methods the walk filled
         */
        Map<Integer, Integer> level() {
            return level;
        }

        /**
         * @return the methods the walk expanded
         */
        Set<Integer> expanded() {
            return expanded;
        }

        /**
         * @return how many followable call sites the walk passed
         */
        int edgesWalked() {
            return edgesWalked;
        }

        /**
         * @return true when the walk stopped as soon as the target was reached
         */
        boolean stoppedAtTarget() {
            return stoppedAtTarget;
        }

        /**
         * @return true when the method cap stopped the walk
         */
        boolean methodCapHit() {
            return methodCapHit;
        }

        /**
         * @return true when the step cap stopped the enumeration
         */
        boolean stepCapHit() {
            return stepCapHit;
        }

        /**
         * @return the strongly connected components of the walked part that form a cycle
         */
        List<int[]> cycles() {
            if (cycles == null) {
                cycles = computeCycles();
            }
            return cycles;
        }

        /**
         * @return how many cycles the walked part has
         */
        int cycleCount() {
            return cycles().size();
        }

        /**
         * @return the cycle rows of the answer
         */
        List<Map<String, Object>> cycleRows() {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (int[] component : cycles()) {
                if (rows.size() >= MAX_CYCLES) {
                    break;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                List<String> methods = new ArrayList<>();
                for (int methodId : component) {
                    if (methods.size() >= MAX_LISTED) {
                        break;
                    }
                    methods.add(Hierarchy.key(code, methodId));
                }
                row.put("size", component.length);
                row.put("methods", methods);
                rows.add(row);
            }
            return rows;
        }

        /**
         * Tarjan's algorithm over the walked subgraph, iteratively - a recursive call graph can be
         * thousands of methods deep, and a stack overflow in an analysis tool is a bug, not a limit.
         *
         * @return the components with more than one method or with a self-loop
         */
        private List<int[]> computeCycles() {
            Map<Integer, List<Integer>> adjacency = new HashMap<>();
            for (int node : expanded) {
                List<Integer> successors = new ArrayList<>();
                for (GraphQuery.Edge edge : query.successors(node)) {
                    if (!followable(edge)) {
                        continue;
                    }
                    for (int target : edge.targets()) {
                        if (expanded.contains(target)) {
                            successors.add(target);
                        }
                    }
                }
                adjacency.put(node, successors);
            }
            Map<Integer, Integer> index = new HashMap<>();
            Map<Integer, Integer> low = new HashMap<>();
            Set<Integer> onStack = new HashSet<>();
            Deque<Integer> stack = new ArrayDeque<>();
            List<int[]> components = new ArrayList<>();
            int next = 0;
            for (int root : expanded) {
                if (index.containsKey(root)) {
                    continue;
                }
                Deque<Integer> work = new ArrayDeque<>();
                Deque<Integer> pointers = new ArrayDeque<>();
                index.put(root, next);
                low.put(root, next);
                next++;
                stack.push(root);
                onStack.add(root);
                work.push(root);
                pointers.push(0);
                while (!work.isEmpty()) {
                    int node = work.peek();
                    List<Integer> successors = adjacency.getOrDefault(node, List.of());
                    int pointer = pointers.pop();
                    if (pointer < successors.size()) {
                        pointers.push(pointer + 1);
                        int successor = successors.get(pointer);
                        if (!index.containsKey(successor)) {
                            index.put(successor, next);
                            low.put(successor, next);
                            next++;
                            stack.push(successor);
                            onStack.add(successor);
                            work.push(successor);
                            pointers.push(0);
                        } else if (onStack.contains(successor)) {
                            low.put(node, Math.min(low.get(node), index.get(successor)));
                        }
                        continue;
                    }
                    work.pop();
                    if (!work.isEmpty()) {
                        int parent = work.peek();
                        low.put(parent, Math.min(low.get(parent), low.get(node)));
                    }
                    if (low.get(node).equals(index.get(node))) {
                        List<Integer> component = new ArrayList<>();
                        int member;
                        do {
                            member = stack.pop();
                            onStack.remove(member);
                            component.add(member);
                        } while (member != node);
                        if (component.size() > 1 || adjacency.getOrDefault(node, List.of())
                                .contains(node)) {
                            int[] ids = new int[component.size()];
                            for (int position = 0; position < ids.length; position++) {
                                ids[position] = component.get(position);
                            }
                            Arrays.sort(ids);
                            components.add(ids);
                        }
                    }
                }
            }
            return components;
        }
    }
}
