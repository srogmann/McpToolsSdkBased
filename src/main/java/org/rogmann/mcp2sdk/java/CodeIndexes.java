package org.rogmann.mcp2sdk.java;

import org.rogmann.mcp2sdk.js.JsUserRuntimeException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The door to the code index: {@link #open} builds or reuses one ({@code level: "code"} in the
 * shared {@link JavapCache}), {@link #of} hands it to a module that asks the dispatch questions, and
 * {@link #close} drops it.
 *
 * <p>
 * The cache and its payload type are package-private on purpose - the class index and the code
 * index are the substrate, not the surface. This class is the one public way in, so a namespace
 * ({@code javaxref}) can build an index and get its method tables without knowing how an index is
 * cached, keyed or evicted.
 * </p>
 */
public final class CodeIndexes {

    /** Default cap of a method list asked from an index. */
    public static final int DEFAULT_MAX_ROWS = 200;

    /** Hard cap of a method list asked from an index. */
    public static final int MAX_ROWS_LIMIT = 5000;

    private CodeIndexes() {
        // static door
    }

    /**
     * Builds the code index of one or more sources - or returns the one that is already there.
     *
     * <p>
     * The options are the ones of {@code javap.open}, because the walk is the same: the class index
     * is filled by it too, so {@code javap.rows}, {@code javap.hierarchy} and
     * {@code javap.references} keep answering on the returned handle.
     * </p>
     *
     * @param sources one source or an array - path, display path, class bytes or archive bytes
     * @param options {@code nested}, {@code nestedDepth}, {@code include}, {@code exclude},
     *                {@code maxClasses}, {@code maxClassBytes}, {@code countAll}, {@code strings},
     *                {@code refs}, {@code strict}
     * @return the handle, the identity of the sources and the counters of the index
     */
    public static Map<String, Object> open(List<Object> sources, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "nested", "nestedDepth", "include", "exclude",
                "maxClasses", "maxClassBytes", "countAll", "strings", "refs", "strict");
        List<Object> list = sources == null ? List.of() : sources;
        if (list.isEmpty()) {
            throw new IllegalArgumentException("sources must not be empty - expected a path, an"
                    + " archive display path, class or archive bytes, or an array of those");
        }
        boolean nested = opts.bool("nested", false);
        int nestedDepth = nested
                ? opts.intInRange("nestedDepth", JsJavap.DEFAULT_NESTED_DEPTH, 1,
                        JsJavap.MAX_NESTED_DEPTH)
                : 0;
        int maxClasses = opts.intInRange("maxClasses", JsJavap.DEFAULT_OPEN_CLASSES, 1,
                JsJavap.MAX_CLASSES_LIMIT);
        long maxClassBytes = opts.longInRange("maxClassBytes", JsJavap.DEFAULT_MAX_SCAN_CLASS_BYTES,
                1, Long.MAX_VALUE);
        boolean countAll = opts.bool("countAll", true);
        boolean strings = opts.bool("strings", false);
        boolean strict = opts.bool("strict", false);
        ClassIndex.Refs refs = JsJavap.refsOption(opts);
        String include = opts.string("include");
        String exclude = opts.string("exclude");

        List<JavapCache.SourceState> states = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> byteHashes = new ArrayList<>();
        for (Object source : list) {
            JavapCache.SourceState state = JsJavap.sourceState(source, strict);
            states.add(state);
            labels.add(state.label());
            if (!state.rereadable()) {
                byteHashes.add(state.sha256());
            }
        }
        ClassWalker.Options walkOpts = new ClassWalker.Options(nestedDepth, include, exclude, null,
                maxClasses, maxClassBytes, countAll);
        String shape = shapeOf(nestedDepth, include, exclude, maxClasses, maxClassBytes, countAll,
                strings, refs);
        JavapCache.IndexKey key = new JavapCache.IndexKey("code", labels, byteHashes, shape);
        JavapCache.Acquired acquired = JavapCache.instance().acquire(key, states,
                () -> build(list, walkOpts, strings, refs));
        return openResult(acquired);
    }

    /**
     * Returns the code index behind a handle.
     *
     * @param handle the handle {@code javaxref.open} returned ({@code javap:1})
     * @return the index, its class rows and the walk's findings
     * @throws JsUserRuntimeException if the handle is unknown, gone or holds a class index
     */
    public static CodeIndexBuild of(String handle) {
        JavapCache.Entry entry = JavapCache.instance().get(handle);
        if (entry.state().payload() instanceof CodeIndexBuild code) {
            return code;
        }
        throw new JsUserRuntimeException("The index " + entry.handle() + " holds a class index"
                + " (level " + entry.state().payload().level() + "), not a code index - the method"
                + " tables come from javaxref.open(sources). See javaxref.help().");
    }

    /**
     * The counters and the coverage of a code index, without walking anything.
     *
     * @param handle the handle {@code javaxref.open} returned
     * @return what the index holds
     */
    public static Map<String, Object> info(String handle) {
        JavapCache.Entry entry = JavapCache.instance().get(handle);
        CodeIndexBuild build = of(entry.handle());
        CodeIndex code = build.code();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("level", entry.state().payload().level());
        result.put("sources", build.sources());
        result.put("identity", identityRows(entry));
        result.put("archives", build.archives());
        result.put("classes", code.classCount());
        result.put("classesPresent", build.totalKnown() ? build.classEntries() : null);
        result.put("totalKnown", build.totalKnown());
        result.put("classBytes", build.classBytes());
        result.put("methods", code.methodCount());
        result.put("methodsWithCode", code.methodsWithCode());
        result.put("methodsWithoutCode", code.methodsWithoutCode());
        result.put("instructions", code.instructionCount());
        result.put("sites", code.siteCount());
        result.put("indySites", code.indySites());
        result.put("indyResolved", code.indyResolved());
        result.put("indyUnresolved", code.indyUnresolved());
        result.put("instantiatedClasses", code.instantiatedClasses());
        result.put("instantiatedTypes", code.instantiatedTypes());
        result.put("annotations", code.annotations());
        result.put("annotatedClasses", code.annotatedClasses());
        result.put("annotatedMethods", code.annotatedMethods());
        result.put("memoryBytes", entry.state().memoryBytes());
        result.put("cached", entry.state().cached());
        result.put("exceedsBudget", entry.state().exceedsBudget());
        result.put("buildMillis", entry.state().buildMillis());
        result.put("failed", build.failed());
        result.put("truncated", build.truncated());
        result.put("notes", new ArrayList<>(build.notes()));
        return result;
    }

    /**
     * Drops a code index now instead of waiting for the cache's LRU.
     *
     * @param handle the handle {@code javaxref.open} returned
     * @return the freed bytes
     * @throws JsUserRuntimeException if the handle is unknown or already gone
     */
    public static long close(String handle) {
        return JavapCache.instance().close(handle);
    }

    /**
     * Walks the sources into a code index - the builder the cache runs (once per key).
     *
     * <p>
     * One class costs one parse: the pool and the class header come from {@link ClassFileReader},
     * the method table and the bootstrap methods from {@link MethodCodeReader}, and the bodies from
     * {@link CodeScanner}. A class that cannot be read does not end the walk - the walker records it
     * as a failure, so a corrupt entry in a fat jar does not cost the whole answer.
     * </p>
     *
     * @param sources  the sources
     * @param walkOpts the walk options
     * @param strings  true to collect string constants for the class view
     * @param refs     the level of the reverse index of the class view
     * @return the built index and the walk's findings
     */
    private static CodeIndexBuild build(List<Object> sources, ClassWalker.Options walkOpts,
            boolean strings, ClassIndex.Refs refs) {
        long started = System.currentTimeMillis();
        ClassIndex classes = new ClassIndex(strings, JsJavap.MAX_DISTINCT_SCAN_STRINGS, refs);
        CodeIndex code = new CodeIndex();
        ClassWalker walker = new ClassWalker(walkOpts);
        walker.walkAll(sources, (archive, entry, data) -> {
            ClassFile file = ClassFileReader.parse(data);
            ClassCode methods = MethodCodeReader.read(data, file.pool());
            // The bodies are walked first and the class is refused here when one is broken; the
            // class index is filled after it, and if that refuses the class the method table is
            // rolled back - the two halves have to hold the same classes in the same order.
            code.add(file.internalName(), methods, data);
            try {
                classes.add(archive, entry, file);
            } catch (ClassFormatException e) {
                code.rollbackLast();
                throw e;
            }
            return true;
        });
        long walkMillis = System.currentTimeMillis() - started;
        code.finish(classes);
        if (!walkOpts.countAll() && walker.stopped()) {
            walker.note("the walk stopped at a limit (countAll: false): later answers cover the"
                    + " classes read here, not the artifact");
        }
        boolean totalKnown = !walker.truncated() || !walker.stopped();
        ClassIndexBuild classBuild = new ClassIndexBuild(classes, List.copyOf(walker.walked()),
                walker.archiveRows(), walker.failed(), walker.notes(), walker.truncated(),
                totalKnown, strings, walker.classEntries(), walker.classBytes(), walkMillis,
                classes.memoryBytesEstimate());
        return new CodeIndexBuild(classBuild, code);
    }

    /**
     * @param acquired the cache result
     * @return the summary {@code javaxref.open} reports
     */
    private static Map<String, Object> openResult(JavapCache.Acquired acquired) {
        JavapCache.Entry entry = acquired.entry();
        CodeIndexBuild build = of(entry.handle());
        CodeIndex code = build.code();
        List<String> notes = new ArrayList<>(build.notes());
        if (build.truncated()) {
            if (build.totalKnown()) {
                notes.add("a limit was reached: the index holds " + code.classCount() + " of "
                        + build.classEntries() + " classes present - later answers are a lower"
                        + " bound; raise maxClasses (max " + JsJavap.MAX_CLASSES_LIMIT + ")");
            } else {
                notes.add("a limit stopped the walk: the index holds " + code.classCount()
                        + " classes, more are present - open with {countAll: true} to count them");
            }
        }
        if (code.indyUnresolved() > 0) {
            notes.add(code.indyUnresolved() + " of " + code.indySites() + " invokedynamic sites"
                    + " have no lambda target: their bootstrap method is not a LambdaMetafactory"
                    + " recipe (string concatenation produces no call edge)");
        }
        if (code.instantiatedOutsideIndex() > 0) {
            notes.add(code.instantiatedOutsideIndex() + " of " + code.instantiatedTypes()
                    + " allocated class names are not in the index (the JDK, another jar) - a rapid"
                    + " type analysis cannot see their instantiation");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("level", entry.state().payload().level());
        result.put("sources", build.sources());
        result.put("identity", identityRows(entry));
        result.put("classes", code.classCount());
        result.put("classesPresent", build.totalKnown() ? build.classEntries() : null);
        result.put("totalKnown", build.totalKnown());
        result.put("classBytes", build.classBytes());
        result.put("parsed", code.classCount());
        result.put("failed", build.failed());
        result.put("archives", build.archives());
        result.put("hasStrings", build.strings());
        result.put("hasRefs", switch (build.index().refs()) {
            case NONE -> "false";
            case CLASS -> "class";
            case ALL -> "all";
        });
        result.put("methods", code.methodCount());
        result.put("methodsWithCode", code.methodsWithCode());
        result.put("methodsWithoutCode", code.methodsWithoutCode());
        result.put("instructions", code.instructionCount());
        result.put("sites", code.siteCount());
        result.put("indySites", code.indySites());
        result.put("indyResolved", code.indyResolved());
        result.put("indyUnresolved", code.indyUnresolved());
        result.put("instantiatedClasses", code.instantiatedClasses());
        result.put("instantiatedTypes", code.instantiatedTypes());
        result.put("annotations", code.annotations());
        result.put("annotatedClasses", code.annotatedClasses());
        result.put("annotatedMethods", code.annotatedMethods());
        result.put("memoryBytes", entry.state().memoryBytes());
        result.put("cached", entry.state().cached());
        result.put("exceedsBudget", entry.state().exceedsBudget());
        result.put("reused", acquired.outcome() == JavapCache.Outcome.REUSED);
        result.put("reparsed", acquired.outcome() == JavapCache.Outcome.REPARSED);
        result.put("walkMillis",
                acquired.outcome() == JavapCache.Outcome.REUSED ? 0L : build.walkMillis());
        result.put("buildMillis", entry.state().buildMillis());
        result.put("truncated", build.truncated());
        result.put("notes", notes);
        return result;
    }

    /**
     * @param entry a live entry
     * @return the identity of the sources it was built from, one row per source
     */
    private static List<Map<String, Object>> identityRows(JavapCache.Entry entry) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JavapCache.SourceState state : entry.state().sources()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("source", state.label());
            row.put("size", state.size());
            row.put("mtimeMillis", state.mtimeMillis());
            row.put("sha256", state.sha256());
            row.put("rereadable", state.rereadable());
            rows.add(row);
        }
        return rows;
    }

    /**
     * @return the canonical text of the options that shape a code index (part of the cache key)
     */
    private static String shapeOf(int nestedDepth, String include, String exclude, int maxClasses,
            long maxClassBytes, boolean countAll, boolean strings, ClassIndex.Refs refs) {
        return "nested=" + nestedDepth
                + ";include=" + (include == null ? "-" : include)
                + ";exclude=" + (exclude == null ? "-" : exclude)
                + ";maxClasses=" + maxClasses
                + ";maxClassBytes=" + maxClassBytes
                + ";countAll=" + countAll
                + ";strings=" + strings
                + ";refs=" + refs.name();
    }
}
