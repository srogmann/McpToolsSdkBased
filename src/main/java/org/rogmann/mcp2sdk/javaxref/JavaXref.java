package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassCode;
import org.rogmann.mcp2sdk.java.ClassFile;
import org.rogmann.mcp2sdk.java.ClassFileReader;
import org.rogmann.mcp2sdk.java.ClassFormatException;
import org.rogmann.mcp2sdk.java.CodeIndex;
import org.rogmann.mcp2sdk.java.CodeIndexBuild;
import org.rogmann.mcp2sdk.java.CodeIndexes;
import org.rogmann.mcp2sdk.java.CodeScanner;
import org.rogmann.mcp2sdk.java.InvokeSite;
import org.rogmann.mcp2sdk.java.JavaOpcode;
import org.rogmann.mcp2sdk.java.JsJavap;
import org.rogmann.mcp2sdk.java.MemberSpec;
import org.rogmann.mcp2sdk.java.MethodCode;
import org.rogmann.mcp2sdk.java.MethodCodeReader;
import org.rogmann.mcp2sdk.java.Opts;
import org.rogmann.mcp2sdk.js.JsUserRuntimeException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The {@code javaxref} module: the call sites of Java bytecode, the dispatch width of a method and
 * the call graph over an artifact.
 *
 * <p>
 * Step 3a of the module (see {@code docs/js/javaxref.md}): one class in, its methods and their
 * {@code invoke*}/{@code invokedynamic} sites out ({@link #edges}, {@link #methods}). Step 3c adds
 * the code index and the dispatch question: {@link #open} builds (or reuses) an index over an
 * artifact - the class rows and the method tables of the same walk - and {@link #targetsOf} answers
 * which declarations a call site can reach at all ({@code declared}, {@code cha},
 * {@code instantiated}). Step 3b is the graph: {@link #callsOf} (what a method calls),
 * {@link #callersOf} (who can call it) and the path search {@link #reach}/{@link #paths}, all
 * widened by the same dispatch mode.
 * </p>
 *
 * <p>
 * Every answer carries what the analysis could not see ({@code coverage}) and what it could not
 * resolve ({@code warnings}, {@code notes}), because an empty list here means "no call site found",
 * never "no call happens": an {@code invokedynamic} whose bootstrap method is not a known recipe
 * stays a site with kind {@code dynamic} and no lambda target, and it is counted as
 * {@code indyUnresolved}; a class outside the index ends a super chain and is named instead of
 * invented.
 * </p>
 */
public final class JavaXref {

    /** Default cap of the site list of one class. */
    public static final int DEFAULT_MAX_SITES = 200;

    /** Hard cap of the site list of one class. */
    public static final int MAX_SITES_LIMIT = 5000;

    /** Certainty of a site whose target is decided by the instruction itself. */
    public static final String CERTAIN = "certain";

    /** Certainty of a site whose target depends on the runtime type or the bootstrap. */
    public static final String POSSIBLE = "possible";

    /** How many near-miss class names an empty answer names. */
    private static final int NEAR_NAMES = 5;

    private JavaXref() {
        // static module API
    }

    /**
     * The methods and call sites of one class file.
     *
     * @param sourcePath a path inside the project or a display path into an archive
     * @param options    {@code method} (name or {@code name+descriptor}), {@code maxSites}
     * @return the result map (see {@code javaxref.help()})
     */
    public static Map<String, Object> edges(String sourcePath, Map<String, Object> options) {
        String label = sourcePath == null ? null : sourcePath.trim();
        if (label == null || label.isEmpty()) {
            throw new JsUserRuntimeException("Source must not be empty - expected a .class path,"
                    + " class bytes or a display path into an archive. See javaxref.help().");
        }
        return edges(JsJavap.readClassSource(label), label, options);
    }

    /**
     * The methods and call sites of class bytes.
     *
     * @param data    class bytes
     * @param options {@code method} (name or {@code name+descriptor}), {@code maxSites}
     * @return the result map (see {@code javaxref.help()})
     */
    public static Map<String, Object> edges(byte[] data, Map<String, Object> options) {
        if (data == null || data.length == 0) {
            throw new JsUserRuntimeException("Source data is empty; nothing to read.");
        }
        return edges(data, "<bytes:" + data.length + ">", options);
    }

    /**
     * The method table of one class file, without walking any bytecode.
     *
     * @param sourcePath a path inside the project or a display path into an archive
     * @param options    {@code method} (name or {@code name+descriptor})
     * @return the result map (see {@code javaxref.help()})
     */
    public static Map<String, Object> methods(String sourcePath, Map<String, Object> options) {
        String label = sourcePath == null ? null : sourcePath.trim();
        if (label == null || label.isEmpty()) {
            throw new JsUserRuntimeException("Source must not be empty - expected a .class path,"
                    + " class bytes or a display path into an archive. See javaxref.help().");
        }
        return methods(JsJavap.readClassSource(label), label, options);
    }

    /**
     * The method table of class bytes, without walking any bytecode.
     *
     * @param data    class bytes
     * @param options {@code method} (name or {@code name+descriptor})
     * @return the result map (see {@code javaxref.help()})
     */
    public static Map<String, Object> methods(byte[] data, Map<String, Object> options) {
        if (data == null || data.length == 0) {
            throw new JsUserRuntimeException("Source data is empty; nothing to read.");
        }
        return methods(data, "<bytes:" + data.length + ">", options);
    }

    /**
     * Builds the code index of one or more sources - or returns the one that is already there.
     *
     * <p>
     * The index lives in the same cache as a {@code javap} index, with the level {@code "code"}: one
     * walk fills the class rows <em>and</em> the method tables, so {@code javap.rows},
     * {@code javap.hierarchy} and {@code javap.references} answer on the returned handle too. The
     * options are the ones of {@code javap.open}, because the walk is the same; {@code dispatch} is
     * not among them - it is a query option of {@link #targetsOf}, and the index holds the facts
     * for all three modes.
     * </p>
     *
     * @param sources one source or an array - path, display path, class bytes or archive bytes
     * @param options {@code nested}, {@code nestedDepth}, {@code include}, {@code exclude},
     *                {@code maxClasses}, {@code maxClassBytes}, {@code countAll}, {@code strings},
     *                {@code refs}, {@code strict}
     * @return the handle, the identity of the sources and the counters of the index
     */
    public static Map<String, Object> open(List<Object> sources, Map<String, Object> options) {
        if (options != null && options.containsKey("dispatch")) {
            throw new IllegalArgumentException("Option 'dispatch' is a query option of"
                    + " javaxref.targetsOf (declared, cha, rta), not an index option: the index"
                    + " holds the facts for all three modes. See javaxref.help().");
        }
        return CodeIndexes.open(sources, options);
    }

    /**
     * The counters and the coverage of a code index - no walk, no parse.
     *
     * @param handle the handle {@link #open} returned
     * @return what the index holds
     */
    public static Map<String, Object> info(String handle) {
        return CodeIndexes.info(handle);
    }

    /**
     * The dispatch sets of one method: which declarations a call site can reach at all.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code to} (required), {@code dispatch}, {@code maxRows}
     * @return the three sets, the per-signature counts and what they are based on
     */
    public static Map<String, Object> targetsOf(String handle, Map<String, Object> options) {
        return DispatchSets.of(handle, options);
    }

    /**
     * What a method calls: its call sites, one entry each, with the declarations they can reach.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code from} (required), {@code depth}, {@code dispatch}, {@code maxRows},
     *                {@code maxTargets}
     * @return the edges, the reached declarations and the counting rule
     */
    public static Map<String, Object> callsOf(String handle, Map<String, Object> options) {
        return CallGraph.callsOf(handle, options);
    }

    /**
     * Who can call a method: the call sites of the index that reach it, widened by the dispatch mode.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code to} (required), {@code depth}, {@code dispatch}, {@code maxRows}
     * @return the calling methods, their sites and the counting rule
     */
    public static Map<String, Object> callersOf(String handle, Map<String, Object> options) {
        return CallGraph.callersOf(handle, options);
    }

    /**
     * Whether a call chain from one of the start methods reaches the target - and the shortest one.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code from} (required, one name or an array), {@code to} (required),
     *                {@code dispatch}, {@code maxDepth}, {@code maxMethods}, {@code onlyCertain}
     * @return the answer, the proof path, the cycles of the walked part and the basis
     */
    public static Map<String, Object> reach(String handle, Map<String, Object> options) {
        return Paths.reach(handle, options);
    }

    /**
     * The call chains from the start methods to the target, shortest first.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code from} (required), {@code to} (required), {@code dispatch},
     *                {@code maxDepth}, {@code maxMethods}, {@code maxPaths}, {@code onlyCertain}
     * @return the paths with their certainty, the cycles of the walked part and the basis
     */
    public static Map<String, Object> paths(String handle, Map<String, Object> options) {
        return Paths.paths(handle, options);
    }

    /**
     * The method table of a code index, filtered and capped - no walk.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code contains}, {@code package}, {@code maxRows}
     * @return the matching methods and how many there were
     */
    public static Map<String, Object> methodsOfIndex(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "contains", "package", "maxRows");
        String contains = opts.string("contains");
        String needle = contains == null ? null : contains.toLowerCase(Locale.ROOT);
        String packagePrefix = opts.string("package");
        int maxRows = opts.intInRange("maxRows", CodeIndexes.DEFAULT_MAX_ROWS, 1,
                CodeIndexes.MAX_ROWS_LIMIT);
        CodeIndexBuild build = CodeIndexes.of(handle);
        CodeIndex code = build.code();
        List<Map<String, Object>> rows = new ArrayList<>();
        int matching = 0;
        for (int classId = 0; classId < code.classCount(); classId++) {
            String owner = code.className(classId);
            String className = ClassFileReader.toDotted(owner);
            if (packagePrefix != null && !className.startsWith(packagePrefix)) {
                continue;
            }
            for (int index = 0; index < code.methodCount(classId); index++) {
                int methodId = code.methodId(classId, index);
                String signature = code.methodSignature(methodId);
                if (needle != null && !className.toLowerCase(Locale.ROOT).contains(needle)
                        && !signature.toLowerCase(Locale.ROOT).contains(needle)) {
                    continue;
                }
                matching++;
                if (rows.size() >= maxRows) {
                    continue;
                }
                rows.add(methodRow(code, methodId, owner, className, signature));
            }
        }
        List<String> notes = new ArrayList<>();
        if (matching == 0 && (contains != null || packagePrefix != null)) {
            StringBuilder note = new StringBuilder("no method of " + handle + " matches");
            if (contains != null) {
                note.append(" contains='").append(contains).append("'");
            }
            if (packagePrefix != null) {
                note.append(" package='").append(packagePrefix).append("'");
            }
            List<String> near = build.index().nearestNames(
                    contains != null ? contains : packagePrefix, NEAR_NAMES);
            if (!near.isEmpty()) {
                note.append(" - near: ").append(String.join(", ", near));
            }
            note.append("; 'contains' is case-insensitive, 'package' is a prefix and is not")
                    .append(" - and a class outside the index is not in the list");
            notes.add(note.toString());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("returned", rows.size());
        result.put("total", matching);
        result.put("truncated", rows.size() < matching);
        result.put("methods", rows);
        result.put("lowerBound", build.truncated());
        if (build.truncated()) {
            notes.add("the index is a lower bound: the walk stopped at a class budget, so this"
                    + " table covers " + code.classCount() + " classes of the artifact -"
                    + " reopen with a higher maxClasses / maxClassBytes (javaxref.open)");
        }
        result.put("notes", notes);
        return result;
    }

    /**
     * Advisory entry-point candidates: where a path search could start.
     *
     * @param handle  the handle {@link #open} returned
     * @param options {@code anno}, {@code interface}, {@code publicOnly}, {@code package},
     *                {@code kinds}, {@code maxRows} - at least one criterion is required
     * @return the candidates, the start set and the counting rule
     */
    public static Map<String, Object> entryPoints(String handle, Map<String, Object> options) {
        return EntryPoints.of(handle, options);
    }

    /**
     * Drops a code index now instead of waiting for the cache's LRU.
     *
     * @param handle the handle {@link #open} returned
     * @return the handle, what was done and the freed bytes
     */
    public static Map<String, Object> close(String handle) {
        long freed = CodeIndexes.close(handle);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("closed", true);
        result.put("freedBytes", freed);
        return result;
    }

    /**
     * @param code      the code index
     * @param methodId  the method
     * @param owner     internal name of the declaring class
     * @param className dotted name of the declaring class
     * @param signature {@code name+descriptor}
     * @return one row of {@link #methodsOfIndex}
     */
    private static Map<String, Object> methodRow(CodeIndex code, int methodId, String owner,
            String className, String signature) {
        int parenthesis = signature.indexOf('(');
        int access = code.methodAccessFlags(methodId);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner", owner);
        row.put("className", className);
        row.put("name", parenthesis < 0 ? signature : signature.substring(0, parenthesis));
        row.put("descriptor", parenthesis < 0 ? "" : signature.substring(parenthesis));
        row.put("access", access);
        row.put("static", (access & 0x0008) != 0);
        row.put("abstract", (access & 0x0400) != 0);
        row.put("native", (access & 0x0100) != 0);
        row.put("hasCode", code.methodHasCode(methodId));
        row.put("codeLength", code.methodCodeLength(methodId));
        row.put("annotations", code.methodAnnotations(methodId));
        row.put("sites", code.siteCount(methodId));
        return row;
    }

    /**
     * Builds the edge result for one class.
     *
     * @param data    class bytes
     * @param label   how the bytes were addressed
     * @param options the caller's options
     * @return the result map
     */
    private static Map<String, Object> edges(byte[] data, String label,
            Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "method", "maxSites");
        String methodFilter = opts.string("method");
        int maxSites = opts.intInRange("maxSites", DEFAULT_MAX_SITES, 1, MAX_SITES_LIMIT);
        ClassFile file = parse(data, label);
        ClassCode code = code(data, file, label);

        int instructions = 0;
        int totalSites = 0;
        int listedSites = 0;
        int indySites = 0;
        int indyResolved = 0;
        int methodsWalked = 0;
        int methodsWithCode = 0;
        int methodsWithoutCode = 0;
        List<Map<String, Object>> methodRows = new ArrayList<>();
        for (MethodCode method : code.methods()) {
            if (methodFilter != null && !matches(method, methodFilter)) {
                continue;
            }
            methodsWalked++;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", method.name());
            row.put("descriptor", method.descriptor());
            row.put("access", method.accessFlags());
            row.put("static", method.isStatic());
            row.put("annotations", method.annotations());
            row.put("hasCode", method.hasCode());
            if (!method.hasCode()) {
                methodsWithoutCode++;
                row.put("instructions", 0);
                row.put("sites", List.of());
                methodRows.add(row);
                continue;
            }
            methodsWithCode++;
            List<InvokeSite> sites = new ArrayList<>();
            int methodInstructions;
            try {
                methodInstructions = CodeScanner.scan(data, code, method, sites::add);
            } catch (ClassFormatException e) {
                throw new JsUserRuntimeException("Invalid class file " + label + ": "
                        + e.getMessage(), e);
            }
            instructions += methodInstructions;
            totalSites += sites.size();
            List<Map<String, Object>> siteRows = new ArrayList<>();
            for (InvokeSite site : sites) {
                if (site.opcode() == JavaOpcode.INVOKEDYNAMIC) {
                    indySites++;
                    if (site.lambdaTarget() != null) {
                        indyResolved++;
                    }
                }
                if (listedSites < maxSites) {
                    siteRows.add(siteMap(site));
                    listedSites++;
                }
            }
            row.put("instructions", methodInstructions);
            row.put("sites", siteRows);
            methodRows.add(row);
        }

        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("methods", code.methods().size());
        coverage.put("methodsWalked", methodsWalked);
        coverage.put("methodsWithCode", methodsWithCode);
        coverage.put("methodsWithoutCode", methodsWithoutCode);
        coverage.put("instructions", instructions);
        coverage.put("sites", totalSites);
        coverage.put("indySites", indySites);
        coverage.put("indyResolved", indyResolved);
        coverage.put("indyUnresolved", indySites - indyResolved);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", label);
        result.put("internalName", file.internalName());
        result.put("className", file.className());
        result.put("classVersion", file.versionText());
        result.put("annotations", code.annotations());
        result.put("coverage", coverage);
        result.put("methods", methodRows);
        List<String> notes = new ArrayList<>();
        if (totalSites > maxSites) {
            notes.add("the site list is capped at maxSites=" + maxSites + " of " + totalSites
                    + " sites in this class - a lower bound");
        }
        if (indySites > indyResolved) {
            notes.add((indySites - indyResolved) + " of " + indySites + " invokedynamic sites have"
                    + " no lambda target: their bootstrap method is not a LambdaMetafactory recipe"
                    + " (string concatenation produces no call edge)");
        }
        result.put("truncated", totalSites > maxSites);
        result.put("notes", notes);
        return result;
    }

    /**
     * Builds the method-table result for one class.
     *
     * @param data    class bytes
     * @param label   how the bytes were addressed
     * @param options the caller's options
     * @return the result map
     */
    private static Map<String, Object> methods(byte[] data, String label,
            Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "method");
        String methodFilter = opts.string("method");
        ClassFile file = parse(data, label);
        ClassCode code = code(data, file, label);
        List<Map<String, Object>> rows = new ArrayList<>();
        int withCode = 0;
        for (MethodCode method : code.methods()) {
            if (methodFilter != null && !matches(method, methodFilter)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", method.name());
            row.put("descriptor", method.descriptor());
            row.put("access", method.accessFlags());
            row.put("static", method.isStatic());
            row.put("abstract", method.isAbstract());
            row.put("native", method.isNative());
            row.put("annotations", method.annotations());
            row.put("hasCode", method.hasCode());
            row.put("codeLength", method.codeLength());
            row.put("maxStack", method.maxStack());
            row.put("maxLocals", method.maxLocals());
            rows.add(row);
            if (method.hasCode()) {
                withCode++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", label);
        result.put("internalName", file.internalName());
        result.put("className", file.className());
        result.put("classVersion", file.versionText());
        result.put("annotations", code.annotations());
        result.put("returned", rows.size());
        result.put("total", code.methods().size());
        result.put("methodsWithCode", withCode);
        result.put("methods", rows);
        return result;
    }

    /**
     * Returns the help text of the module.
     *
     * @return help text as a multi-line string
     */
    public static String help() {
        return """
                JS Javaxref API (namespace 'javaxref')
                ======================================

                Answers questions about Java BYTECODE: which method calls which (and on which line),
                and which declarations a call can reach at all. The classes are parsed in place - no
                javap process, no temporary file, no JDK needed.

                Two halves, one vocabulary:
                  * one class in, its call sites out - javaxref.edges, javaxref.methods.
                  * an artifact in, an index with the method tables out - javaxref.open; the
                    dispatch question javaxref.targetsOf, the two graph directions
                    javaxref.callsOf / javaxref.callersOf and the path search javaxref.reach /
                    javaxref.paths answer on that index.

                javaxref.edges(source[, options])
                    source       - ONE .class: a path inside the project, class bytes, or a
                                   display path ('app.jar#BOOT-INF/lib/x.jar#com/example/Foo.class').
                    options      - method (a method name or 'name+descriptor'),
                                   maxSites (default 200, max 5000).
                    Returns {source, internalName, className, classVersion, annotations,
                    coverage: {methods, methodsWalked, methodsWithCode, methodsWithoutCode,
                               instructions, sites,
                               indySites, indyResolved, indyUnresolved},
                    methods: [{name, descriptor, access, static, annotations, hasCode,
                               instructions, sites: [{offset, kind, opcode, owner, name,
                                        descriptor, certainty, line, lambda?}]}],
                    truncated, notes}.
                    'annotations' holds the internal names of the annotation types on the class
                    and on each method - both retentions, values not kept (see entryPoints).
                    'kind' is the edge category: static, special, virtual, interface, lambda (a
                    resolved invokedynamic) or dynamic (its bootstrap is not a lambda recipe).
                    'certainty' is 'certain' when the instruction decides the target
                    (static/special/lambda) and 'possible' when the runtime type or the bootstrap
                    does (virtual/interface/dynamic).
                    'line' comes from the LineNumberTable, -1 when the class has none.
                    A capped site list is reported as truncated and named in notes: a lower bound.

                javaxref.methods(source[, options])
                    The method table of ONE class without walking any bytecode: {source,
                    internalName, className, classVersion, annotations, returned, total,
                    methodsWithCode, methods: [{name, descriptor, access, static, abstract,
                    native, annotations, hasCode, codeLength, maxStack maxLocals}]}.
                    A method without a body (abstract, native) has hasCode false - that is the
                    'no-code' stop of the later call graph.

                javaxref.open(sources[, options])   -> {handle, level: "code", ...}
                    Builds the code index of an artifact (or reuses it: the same sources and
                    options give the same handle and cost no walk). One walk fills the class rows
                    AND the method tables, so javap.rows/hierarchy/references answer on this handle
                    too, and a changed file is re-read under the same handle (reparsed: true).
                    sources      - a path, a display path, class or archive bytes, or an array. A DIRECTORY is
                   no source: pass its class files (walk it with fs.readdir) or a jar made of them.
                    options      - nested, nestedDepth (max 3), include/exclude (entry-name
                                   globs, a string or an array - an array is ONE scope, e.g.
                                   {include: ['com/acme/**', 'com/other/**']}; '{a,b}', 'a,b' and
                                   '[abc]' are refused, and a pattern is matched against the
                                   entry name inside the innermost archive), maxClasses
                                   (default 200000, max 300000), maxClassBytes (default 2 GiB),
                                   countAll, strings, refs, strict - as in javap.open.
                                   'dispatch' is NOT an index option (see targetsOf).
                    Returns the identity of the sources, classes, methods, methodsWithCode,
                    methodsWithoutCode, instructions, sites, indySites, indyResolved,
                    indyUnresolved, instantiatedClasses, instantiatedTypes, annotations,
                    annotatedClasses, annotatedMethods, archives, failed,
                    memoryBytes, cached, reused, walkMillis, buildMillis, truncated, lowerBound,
                    notes.
                    A capped index is a lower bound, and every answer read from it says so
                    (coverage.lowerBound: true plus a note) - a found: false from a capped index is
                    no proof that nothing reaches the target. 'truncated' and 'lowerBound' answer
                    two questions: truncated means a LIST of that answer is capped (maxRows,
                    maxPaths, maxMethods), lowerBound means the INDEX is; open and info have no
                    list to cap and carry both for the same fact.
                    For a Spring artifact: {nested: true, nestedDepth: 2} - the implementations
                    usually live in BOOT-INF/lib or WEB-INF/lib, not in the classes folder.

                javaxref.info(handle)
                    The counters and the coverage of an index, no walk: classes, methods,
                    instructions, sites, indy counters, instantiatedClasses, annotations,
                    annotatedClasses, annotatedMethods, memoryBytes, cached, buildMillis, failed,
                    truncated, lowerBound, notes.

                javaxref.methods(handle[, options])
                    The method table of the WHOLE index (a source argument selects the single-class
                    form above): options contains (a CASE-INSENSITIVE substring of the class name
                    or of 'name+descriptor'), package (a case-sensitive prefix of the dotted class
                    name), maxRows (default 200, max 5000). Returns {handle, returned, total,
                    truncated, methods: [{owner, className, name, descriptor, access, static,
                    abstract, native, annotations, hasCode, codeLength, sites}], lowerBound,
                    notes}. An empty answer names its filters and the nearest class names the
                    index has - 'contains' is one substring, not a class filter: it also matches
                    an interface, an inner class or a lambda of the same name.

                javaxref.targetsOf(handle, {to[, dispatch][, maxRows]})
                    WHICH DECLARATIONS CAN A CALL REACH - the dispatch question. 'to' is
                    'owner#name' or 'owner#name+descriptor' (also accepted: 'owner#name:descriptor'
                    and 'owner#name descriptor'; the owner internal or dotted, with .class or as
                    'Lcom/x/Foo;'). Without a descriptor every overload of that name is answered,
                    one row per signature in 'signatures'.
                    'dispatch' (default 'cha') decides which set is echoed in 'targets':
                      declared - the declaration the instruction names (resolved from the owner up
                                 its super chain). A lower bound for a virtual call.
                      cha      - every declaration in the SUBTYPE CLOSURE of the owner inside the
                                 index. A call can reach each of them under SOME instantiation -
                                 the right question for "could service X be affected", and the
                                 default because a container creates its beans itself.
                      rta      - only declarations reached by classes the bytecode instantiates
                                 with 'new'. The narrowest set, and the one that can LOSE targets
                                 (reflection, the container, jars outside the analysis).
                    All three sets are always reported side by side; 'targets' is the chosen one.
                    Returns {handle, to, owner, className, name, descriptor, dispatch, definition,
                    certainty, known, found, signatures: [{descriptor, declared, cha, instantiated}],
                    declared: [row], cha: [row], instantiated: [row], targets: [row],
                    counts: {subtypes, closure, declarations, instantiatedClasses,
                             missingSupertypes},
                    coverage: {classes, methods, ..., instantiatedClasses, dispatch},
                    warnings, truncated, notes}.
                    row = {owner, className, name, descriptor, access, static, abstract, native,
                           hasCode, instantiated, via: [className], viaCount} - 'via' names the
                    classes of the closure that resolve to this declaration.
                    known: false + reason 'not-in-index' means the owner itself is not in the
                    index - never "nothing is called". A method without a body is listed
                    (hasCode false) but is no callable target; a static, private or final method is
                    not widened at all (the instruction decides, certainty 'certain').
                    The honesty block says what the sets are a lower bound of: a super type outside
                    the index ends the resolution (warnings names it), reflection and container
                    wiring are invisible by construction, and a capped list says so. A capped
                    INDEX (maxClasses/maxClassBytes at open) is a lower bound as well: every
                    answer read from it carries coverage.lowerBound: true and a note saying how
                    far the index reaches.

                javaxref.reach(handle, {from, to[, dispatch][, maxDepth][, maxMethods][, onlyCertain]})
                    IS THERE A CALL CHAIN from one of the start methods to that method? 'from' is a
                    method reference, a class name (all methods it declares, widened by the mode),
                    or an array of those; 'to' as in targetsOf. 'maxDepth' (default 8, max 20) and
                    'maxMethods' (default 2000, max 20000) bound the walk.
                    Returns {known, found, path: {from, hops, certainty, edges: [{from, to, kind,
                    opcode, certainty, line, offset, declared}]} | [], summary: {certain, possible,
                    total, definition}, cycles: [{size, methods}], counts: {startMethods,
                    targetDeclarations, methodsReached, methodsExpanded, edgesWalked, paths,
                    cycles}, coverage, warnings, truncated, notes}.
                    'found: false' is a statement about the walk (N methods, D hops), never about
                    the program: what the index cannot see - a called owner outside it, a super
                    type it cannot read, a cap - is named in warnings, and 'truncated' says that a
                    cap was hit.
                    'cycles' are the strongly connected components of the walked part: a recursive
                    cluster is named instead of pretending the graph were a tree. A cycle neither
                    proves nor forbids a path; every method of it is visited once.

                javaxref.paths(handle, {from, to[, dispatch][, maxDepth][, maxPaths][, onlyCertain]})
                    WHICH CHAINS are there - up to 'maxPaths' (default 10, max 100). Returns
                    {paths: [{from, hops, certainty, edges}], summary, cycles, counts, coverage,
                    warnings, truncated, notes}.
                    Each path is the SHORTEST chain from its start method: the search knows the
                    distance of every walked method to the target and only follows hops that lower
                    it - a longer detour that also reaches the target is not enumerated (the
                    shortest chains are the proofs). A path ends at the target and is simple (no
                    method twice), so a cycle cannot make the enumeration endless.
                    A path is 'certain' when EVERY edge on it is certain; one virtual or interface
                    edge makes the whole chain 'possible' - that is what 'summary' counts, and its
                    'definition' says so.
                    'onlyCertain: true' follows certain edges only - and when it finds nothing, the
                    answer says whether a path exists without the filter (and how long it is),
                    because a filter that hides what it dropped invites the wrong conclusion.

                javaxref.entryPoints(handle[, options])
                    WHERE A PATH SEARCH COULD START - the one function that PROPOSES names instead
                    of answering a question about the bytecode. At least one criterion is required;
                    everything given has to hold ('and', not 'or'):
                      anno       - a class or method annotation: a simple name ('Controller') or a
                                   full name ('org.springframework.stereotype.Controller'). A simple
                                   name hits every annotation type of that name - the types hit
                                   are named in notes. Both retentions are read, so a
                                   CLASS-retained annotation counts like a RUNTIME-retained one.
                      annoDepth  - how many annotation levels are followed (default 3, max 8; 1 =
                                   only the annotation on the candidate itself). The levels above
                                   it are META-annotations: a class annotated @RestController is
                                   found by anno 'Component' because @RestController carries
                                   @Controller, which carries @Component. The carriers are named in
                                   notes ('@JsonEndpoint carries @WebEndpoint'), so a widened match
                                   is never silent.
                      interface  - the implementations of a type: the classes of its subtype
                                   closure and the methods that declare one of its signatures.
                      publicOnly - true: only public classes and methods.
                      package    - a prefix of the dotted class name ('com.example.web').
                    kinds       - 'class', 'method' or an array of those (default both).
                    maxRows     - default 200, max 5000.
                    Returns {handle, criteria, definition, known, found,
                    candidates: [{kind: 'class', owner, className, access, public, interface,
                                  annotations, why} | {kind: 'method', owner, className, name,
                                  descriptor, access, public, static, annotations, why, sites}],
                    from: [method reference | class name], counts: {classes, methods,
                    examinedClasses, examinedMethods, candidates, bodilessMethods,
                    annotationTypes, interfaceClosure, interfaceSignatures}, coverage, warnings,
                    truncated, notes}.
                    Matching annotation types are counted in counts.annotationTypes but never
                    proposed (a path search cannot start in an annotation type). A chain type the
                    index does not contain ends the meta walk and is named in notes.
                    'why' names the criteria that hold for a row ('annotated', 'implementation',
                    'public', 'package'), while 'annotations' is EVERY annotation of that row (not
                    only the one that matched - and not the meta-annotations, which the filter
                    follows but the row does not list); 'from' is the proposed start set in the
                    form javaxref.reach/javaxref.paths accept.
                    A candidate is a PROPOSAL, never a fact: which of these really runs is decided
                    by the container, the framework and the deployment - 'definition' says so and
                    belongs with every number from this function. A method without a body is never
                    proposed (a path search cannot start there); how many were skipped is counted
                    in counts.bodilessMethods and named in notes.

                javaxref.close(handle)
                    Drops an index now instead of waiting for the cache's LRU:
                    {handle, closed: true, freedBytes}. javap.cacheStatus() lists the open handles,
                    javap.close(handle) and javap.clearCache() work on a code handle as well.

                javaxref.callsOf(handle, {from[, depth][, dispatch][, maxRows][, maxTargets]})
                    WHAT DOES A METHOD CALL. 'from' as in targetsOf ('owner#name' or
                    'owner#name+descriptor'; every overload without one; a name inherited from a
                    super class walks the declaring body) - a CLASS name is refused here: an edge
                    list is a statement about one method's sites. When the question is 'anything of
                    this class', reach/paths take a class as 'from'. One entry per call site of the walked
                    methods:
                      edges: [{from, depth, kind, opcode, certainty, line, offset,
                               target, targets, targetsCount, known, reason?}]
                    'target' is the declared target the instruction names, 'targets' the
                    declarations it can reach under the dispatch mode (a capped list, targetsCount
                    exact), 'known: false' with reason 'not-in-index' or 'no-target' says that the
                    target could not be resolved (a java.util call, a string concatenation).
                    'depth' (default 1, max 10) walks the reached declarations one hop further.
                    'maxTargets' (default 20, max 200) caps one target list, 'maxRows' (default
                    200) the edge list. summary = {certain, possible, total, definition}: certain
                    when the instruction decides the target (invokestatic, invokespecial, a
                    resolved lambda), possible when the runtime type or the bootstrap does.

                javaxref.callersOf(handle, {to[, depth][, dispatch][, maxRows]})
                    WHO CAN CALL A METHOD - the reverse direction. 'to' as above. The wanted
                    declarations are the dispatch set of 'to' under the mode, and a call site
                    counts when ITS dispatch set intersects it - so a call to the interface is
                    found for an implementation (cha) and a call to a different hierarchy with the
                    same signature is not. A lambda body is found too: the invokedynamic that
                    creates it is its call site.
                      callers: [{method, className, name, descriptor, depth, sites, lines,
                                 lineCount, kinds, via, viaCount}]
                    'sites' counts the call sites of that method that reach the declaration (so a
                    row with several sites is several calls), 'via' the declarations they hit.
                    'depth' (default 1, max 10) adds the callers of the callers.
                    summary = {callers, sites, definition}; counts.sitesScanned says how many
                    sites the scans looked at. Both answers name what they cannot see: a called
                    owner outside the index (java/util/List) and a super type the resolution cannot
                    read are warnings, and both make the answer a lower bound - "not found" here
                    means "no call site in the index", never "nobody calls it".

                javaxref.help()
                    THIS TEXT. Every answer of the module carries the same honesty blocks
                    (coverage, warnings, notes) and a 'definition' sentence for every counting rule
                    it applies - a number from here is quotable only together with that sentence.

                Honesty: an empty 'sites' list means "no call site found", never "no call
                happens". An invokedynamic whose bootstrap method is not LambdaMetafactory stays a
                site of kind 'dynamic' without a lambda target and is counted as
                'indyUnresolved' - a string concatenation, for example, produces no call edge at
                all. javaxref.edges resolves nothing across classes: a virtual call names the
                declared target, not the implementation - that is what targetsOf is for.
                Outside by construction, and to be said with every answer: reflection,
                MethodHandles assembled at runtime, classes that are not in the index, and the
                container's own wiring (a proxy, an injected field, a self-invocation).

                Examples:
                    var e = javaxref.edges("target/classes/com/example/Service.class");
                    e.coverage.sites;                        // call sites in this class
                    e.methods.filter(m => m.name === 'run')[0].sites;

                    var x = javaxref.open(["target/app.jar"], {nested: true, nestedDepth: 2});
                    javaxref.info(x).methods;                // 373266 on this project's fat jar
                    javaxref.methods(x, {contains: "Controller", maxRows: 20});
                    var t = javaxref.targetsOf(x, {to: "com/example/Helper#load"});
                    t.signatures;                            // which overloads exist
                    t.cha.map(r => r.className);             // every implementation in the index
                    t.instantiated.map(r => r.className);    // only what someone actually 'new's
                    javaxref.targetsOf(x, {to: "com/example/Helper#load(Lcom/x/Dao;)V",
                                           dispatch: "declared"}).targets;
                    javaxref.callsOf(x, {from: "com/example/Service#run", maxRows: 50})
                           .edges.filter(e => !e.known);    // calls into jars we do not have
                    javaxref.callersOf(x, {to: "com/example/Helper#load", depth: 2}).callers;
                    var p = javaxref.open([classBytes]);
                    javaxref.targetsOf(p, {to: "com/example/A#f()V"}).warnings;
                    javaxref.close(x);
                """;
    }

    /**
     * Maps one site to the result shape.
     *
     * @param site the site
     * @return the row
     */
    private static Map<String, Object> siteMap(InvokeSite site) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("offset", site.offset());
        row.put("kind", site.kind().key());
        row.put("opcode", site.opcode().mnemonic());
        row.put("owner", site.target().owner());
        row.put("name", site.target().name());
        row.put("descriptor", site.target().descriptor());
        row.put("certainty", certainty(site));
        row.put("line", site.line());
        if (site.lambdaTarget() != null) {
            MemberSpec lambda = site.lambdaTarget();
            row.put("lambda", lambda.owner() + "#" + lambda.name() + lambda.descriptor());
        }
        return row;
    }

    /**
     * @param site one call site
     * @return {@link #CERTAIN} when the instruction decides the target, {@link #POSSIBLE} otherwise
     */
    private static String certainty(InvokeSite site) {
        return site.kind().certain() ? CERTAIN : POSSIBLE;
    }

    /**
     * Matches a method against the {@code method} option.
     *
     * @param method the method
     * @param filter a method name or {@code name+descriptor}
     * @return true when the method is wanted
     */
    private static boolean matches(MethodCode method, String filter) {
        return filter.equals(method.name()) || filter.equals(method.signature());
    }

    /**
     * Parses the class header and pool.
     *
     * @param data  class bytes
     * @param label how the bytes were addressed
     * @return the parsed class
     */
    private static ClassFile parse(byte[] data, String label) {
        try {
            return ClassFileReader.parse(data);
        } catch (ClassFormatException e) {
            throw new JsUserRuntimeException("Invalid class file " + label + ": " + e.getMessage(), e);
        }
    }

    /**
     * Reads the method table of a parsed class.
     *
     * @param data  class bytes
     * @param file  the parsed class (its pool is the offset the reader starts from)
     * @param label how the bytes were addressed
     * @return methods and bootstrap methods
     */
    private static ClassCode code(byte[] data, ClassFile file, String label) {
        try {
            return MethodCodeReader.read(data, file.pool());
        } catch (ClassFormatException e) {
            throw new JsUserRuntimeException("Invalid class file " + label + ": " + e.getMessage(), e);
        }
    }
}
