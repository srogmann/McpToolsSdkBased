package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassFileReader;
import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;
import org.rogmann.mcp2sdk.java.CodeIndexBuild;
import org.rogmann.mcp2sdk.java.CodeIndexes;
import org.rogmann.mcp2sdk.java.Opts;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Advisory entry-point candidates: the classes and methods a caller may start a path search from.
 *
 * <p>
 * This is the one function of the module that does not answer a question about the bytecode but
 * <em>proposes</em> the question: a caller who asks "can service X be affected by a bug in helper
 * y" knows {@code y} but not the callers, and a caller who knows neither needs names first. The
 * candidates come from four criteria, all read off the index:
 * </p>
 * <ul>
 * <li>{@code anno} - a class or method annotation ({@code Controller}, {@code RestController},
 * {@code Bean}, {@code Scheduled}, …). Both retentions are in the index, so a CLASS-retained
 * annotation counts as well as a RUNTIME-retained one.</li>
 * <li>{@code interface} - the implementations of a type: every class in its subtype closure and
 * every method of those classes that declares one of its signatures.</li>
 * <li>{@code publicOnly} - the public surface.</li>
 * <li>{@code package} - a prefix of the dotted class name.</li>
 * </ul>
 *
 * <p>
 * Everything given has to hold (and, not or): {@code {anno: "RestController", publicOnly: true}}
 * is "annotated <em>and</em> public". The answer is a proposal and says so - which of these really
 * runs is decided by the container, the framework and the deployment, none of which this analysis
 * can see.
 * </p>
 *
 * <p>
 * A method without a body is never proposed: a path search cannot start in an {@code abstract} or
 * {@code native} declaration. The count of those is reported instead of silently dropped.
 * </p>
 */
final class EntryPoints {

    /** Default cap of the candidate list. */
    static final int DEFAULT_MAX_ROWS = 200;

    /** Hard cap of the candidate list. */
    static final int MAX_ROWS_LIMIT = 5000;

    /** Default depth of the meta-annotation chain (the candidate's own annotation is level 1). */
    static final int DEFAULT_ANNO_DEPTH = 3;

    /** Hard cap of the meta-annotation depth. */
    static final int MAX_ANNO_DEPTH = 8;

    /** How many carrier types the note about meta-annotations lists. */
    private static final int MAX_LISTED_META = 5;

    /** {@code ACC_PUBLIC}. */
    private static final int ACC_PUBLIC = 0x0001;

    /** {@code ACC_ANNOTATION} - an annotation type is a class, and no entry point. */
    private static final int ACC_ANNOTATION = 0x2000;

    /** The sentence that makes a candidate list quotable - reported as {@code definition}. */
    static final String DEFINITION = "an entry point is a CANDIDATE, never a fact about the"
            + " application: a class or method a criterion picked out (an annotation, an"
            + " implementation of a type, public visibility, a package), proposed so that a caller"
            + " without names can start reach/paths there - the container, the framework and the"
            + " deployment decide which of them really runs";

    private EntryPoints() {
        // static query
    }

    /**
     * Answers {@code javaxref.entryPoints}.
     *
     * @param handle  the code index handle
     * @param options {@code anno}, {@code interface}, {@code publicOnly}, {@code package},
     *                {@code kinds}, {@code maxRows} - at least one criterion is required
     * @return the candidates, the start set {@code reach} takes and what the answer is based on
     */
    static Map<String, Object> of(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "anno", "annoDepth", "interface", "publicOnly",
                "package", "kinds", "maxRows");
        List<String> interfaceOption = opts.strings("interface");
        boolean publicOnly = opts.bool("publicOnly", false);
        String packageOption = opts.string("package");
        List<String> kinds = kinds(opts.strings("kinds"));
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_ROWS, 1, MAX_ROWS_LIMIT);
        int annoDepth = opts.intInRange("annoDepth", DEFAULT_ANNO_DEPTH, 1, MAX_ANNO_DEPTH);

        CodeIndexBuild build = CodeIndexes.of(handle);
        CodeIndex code = build.code();
        ClassIndex index = build.index();
        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Set<String> missingMeta = new TreeSet<>();
        AnnotationFilter annotations = AnnotationFilter.of(opts.strings("anno"),
                new MetaAnnotations(code, index, annoDepth, missingMeta));
        if (annotations.isEmpty() && interfaceOption.isEmpty() && !publicOnly
                && packageOption == null) {
            throw new IllegalArgumentException("javaxref.entryPoints needs at least one criterion:"
                    + " 'anno' (a class or method annotation), 'interface' (implementations of a"
                    + " type), 'publicOnly: true' or 'package'. Without one the answer would be all "
                    + code.classCount() + " classes and " + code.methodCount() + " methods of this"
                    + " index - a list, not a proposal. See javaxref.help().");
        }

        Set<Integer> roots = new LinkedHashSet<>();
        Map<Integer, Set<String>> implementationsFor = new HashMap<>();
        Set<String> interfaceSignatures = new TreeSet<>();
        Set<String> missingSupertypes = new TreeSet<>();
        boolean known = true;
        for (String name : interfaceOption) {
            String internalName = Hierarchy.internalNameOf(name);
            int[] ids = index.classIdsOf(internalName);
            if (ids.length == 0) {
                known = false;
                warnings.add("'" + internalName + "' is not in the index, so its implementations"
                        + " cannot be listed - only classes of the walked sources are visible here."
                        + " " + Hierarchy.nearest(index, internalName));
                continue;
            }
            for (int id : ids) {
                roots.add(id);
            }
            interfaceSignatures.addAll(declaredSignatures(code, index, ids, missingSupertypes));
            int[] closure = Hierarchy.closure(index, ids);
            for (int classId : closure) {
                if (roots.contains(classId)) {
                    continue; // the queried type is the question, not an implementation of itself
                }
                implementationsFor.computeIfAbsent(classId, key -> new TreeSet<>())
                        .add(ClassFileReader.toDotted(internalName));
            }
            if (closure.length <= ids.length) {
                notes.add("the index knows no subtype of " + ClassFileReader.toDotted(internalName)
                        + ": the proposal covers its own declarations only");
            }
        }
        if (!missingSupertypes.isEmpty()) {
            warnings.add(missingSupertypes.size() + " super type(s) of the queried interface are"
                    + " not in the index (" + Hierarchy.listed(missingSupertypes) + ") - the"
                    + " signature list is a lower bound");
        }

        boolean wantClasses = kinds.contains("class");
        boolean wantMethods = kinds.contains("method");
        String packagePrefix = packageOption == null ? null
                : packageOption.trim().replace('.', '/');
        List<Map<String, Object>> candidates = new ArrayList<>();
        List<String> from = new ArrayList<>();
        int matching = 0;
        int bodiless = 0;
        int annotationTypes = 0;
        int examinedClasses = 0;
        int examinedMethods = 0;
        for (int classId = 0; classId < code.classCount(); classId++) {
            String owner = code.className(classId);
            if (packagePrefix != null && !owner.startsWith(packagePrefix)) {
                continue;
            }
            examinedClasses++;
            ClassIndex.Row row = index.row(classId);
            int classAccess = row.accessFlags();
            String className = ClassFileReader.toDotted(owner);
            List<String> classAnnotations = code.classAnnotations(classId);
            boolean classAnnotated = !annotations.isEmpty() && annotations.matches(classAnnotations);
            Set<String> forTypes = implementationsFor.get(classId);
            boolean classImplements = forTypes != null;
            boolean annotationType = (classAccess & ACC_ANNOTATION) != 0;
            if (wantClasses && annotationType
                    && (annotations.isEmpty() || classAnnotated)
                    && (interfaceOption.isEmpty() || classImplements)
                    && (!publicOnly || (classAccess & ACC_PUBLIC) != 0)) {
                // An annotation type carries its own meta-annotations, so it matches an anno
                // query like any class - but a path search cannot start in one: @Component's
                // carriers (@RestController, @Controller) are the annotation hierarchy, not code.
                annotationTypes++;
            } else if (wantClasses
                    && (annotations.isEmpty() || classAnnotated)
                    && (interfaceOption.isEmpty() || classImplements)
                    && (!publicOnly || (classAccess & ACC_PUBLIC) != 0)) {
                matching++;
                if (candidates.size() < maxRows) {
                    candidates.add(classRow(owner, className, classAccess, classAnnotations,
                            why(annotations, classAnnotated, forTypes, packagePrefix, publicOnly,
                                    (classAccess & ACC_PUBLIC) != 0)));
                    from.add(className);
                }
            }
            for (int position = 0; wantMethods && position < code.methodCount(classId); position++) {
                int methodId = code.methodId(classId, position);
                examinedMethods++;
                String signature = code.methodSignature(methodId);
                int access = code.methodAccessFlags(methodId);
                List<String> methodAnnotations = code.methodAnnotations(methodId);
                boolean methodAnnotated = !annotations.isEmpty()
                        && annotations.matches(methodAnnotations);
                // The closure decides, not the signature: a class outside it may declare the very
                // same signature without implementing anything (live find: a jar's own
                // JarUrlConnection#getContentType turned up in the implementations of Spring's View).
                boolean methodImplements = forTypes != null
                        && interfaceSignatures.contains(signature);
                if (!wantMethods
                        || (!annotations.isEmpty() && !methodAnnotated)
                        || (!interfaceOption.isEmpty() && !methodImplements)
                        || (publicOnly && (access & ACC_PUBLIC) == 0)) {
                    continue;
                }
                if (!code.methodHasCode(methodId)) {
                    bodiless++;
                    continue;
                }
                matching++;
                if (candidates.size() < maxRows) {
                    candidates.add(methodRow(code, methodId, owner, className, signature,
                            methodAnnotations,
                            why(annotations, methodAnnotated, methodImplements ? forTypes : null,
                                    packagePrefix, publicOnly, (access & ACC_PUBLIC) != 0)));
                    from.add(owner + "#" + signature);
                }
            }
        }

        boolean truncated = matching > candidates.size();
        if (truncated) {
            notes.add("the candidate list is capped at maxRows=" + maxRows + " of " + matching
                    + " candidates - a lower bound, raise maxRows (max " + MAX_ROWS_LIMIT + ")");
        }
        if (bodiless > 0) {
            notes.add(bodiless + " matching method(s) have no body (abstract or native) and are not"
                    + " proposed: a path search cannot start there");
        }
        if (annotationTypes > 0) {
            notes.add(annotationTypes + " matching annotation type(s) are not proposed: an"
                    + " annotation type is a class and carries its own meta-annotations, but no path"
                    + " search can start in one (these are the annotation hierarchy, not code)");
        }
        if (!annotations.isEmpty()) {
            if (annotations.matchedTypes().isEmpty()) {
                notes.add("no class or method of the index carries an annotation matching "
                        + annotations.givenText() + " - check the spelling; a simple name hits every"
                        + " annotation type of that name, a name with a package hits exactly one");
            } else {
                notes.add("matched annotation types: " + annotations.matchedTypesText());
                if (annotations.hasMeta()) {
                    notes.add("reached through meta-annotations (annoDepth=" + annoDepth + "): "
                            + annotations.metaTypesText());
                }
            }
            if (!missingMeta.isEmpty()) {
                notes.add(missingMeta.size() + " annotation type(s) of a meta chain are not in the"
                        + " index (" + Hierarchy.listed(missingMeta) + ") - the chain ends there, so"
                        + " a match one level further would be invisible; the annotation types of"
                        + " the JDK are never in the index");
            }
        }
        if (matching == 0) {
            notes.add("no candidate matches every criterion - the criteria are combined with 'and',"
                    + " so a narrower set of them widens the proposal");
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("classes", code.classCount());
        counts.put("methods", code.methodCount());
        counts.put("examinedClasses", examinedClasses);
        counts.put("examinedMethods", examinedMethods);
        counts.put("candidates", matching);
        counts.put("bodilessMethods", bodiless);
        counts.put("annotationTypes", annotationTypes);
        counts.put("interfaceClosure", implementationsFor.size());
        counts.put("interfaceSignatures", interfaceSignatures.size());

        Map<String, Object> criteria = new LinkedHashMap<>();
        criteria.put("anno", annotations.given());
        criteria.put("annoDepth", annoDepth);
        criteria.put("interface", interfaceOption);
        criteria.put("publicOnly", publicOnly);
        criteria.put("package", packageOption);
        criteria.put("kinds", kinds);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("criteria", criteria);
        result.put("definition", DEFINITION);
        result.put("known", known);
        result.put("found", matching > 0);
        result.put("candidates", candidates);
        result.put("from", from);
        result.put("counts", counts);
        if (code.classesCapped()) {
            notes.add("the index is a lower bound: the walk stopped at a class budget, so"
                    + " this proposal covers " + code.classCount() + " classes of the"
                    + " artifact - a candidate outside it is invisible (open with a higher"
                    + " maxClasses)");
        }
        result.put("coverage", coverage(code));
        result.put("warnings", warnings);
        result.put("truncated", truncated);
        result.put("notes", notes);
        return result;
    }

    /**
     * Collects the signatures a type and its super-interfaces declare.
     *
     * <p>
     * That is the list an implementation has to declare to be one: a class's own method table is
     * compared against it, so a method inherited from a base class counts for the base class (which
     * is in the subtype closure itself) and never twice for its subclasses.
     * </p>
     *
     * @param code    the code index
     * @param index   the class index
     * @param roots   the class ids of the queried type
     * @param missing collects super types the walk cannot read
     * @return the signatures (static, private and initialiser signatures are not part of an
     *         interface contract and are left out)
     */
    private static Set<String> declaredSignatures(CodeIndex code, ClassIndex index, int[] roots,
            Set<String> missing) {
        Set<String> signatures = new TreeSet<>();
        Deque<Integer> queue = new ArrayDeque<>();
        Set<Integer> seen = new LinkedHashSet<>();
        for (int root : roots) {
            if (seen.add(root)) {
                queue.add(root);
            }
        }
        while (!queue.isEmpty()) {
            int typeId = queue.poll();
            for (int position = 0; position < code.methodCount(typeId); position++) {
                int methodId = code.methodId(typeId, position);
                int access = code.methodAccessFlags(methodId);
                String signature = code.methodSignature(methodId);
                if ((access & (Hierarchy.ACC_STATIC | Hierarchy.ACC_PRIVATE)) != 0
                        || signature.startsWith("<")) {
                    continue;
                }
                signatures.add(signature);
            }
            for (String superInterface : index.row(typeId).interfaces()) {
                int[] ids = index.classIdsOf(superInterface);
                if (ids.length == 0) {
                    missing.add(superInterface);
                } else if (seen.add(ids[0])) {
                    queue.add(ids[0]);
                }
            }
        }
        return signatures;
    }

    /**
     * @param annotations   the annotation criterion, empty when it was not given
     * @param annotated     true when the row carries a matching annotation
     * @param forTypes      the queried types the row implements, {@code null} when the interface
     *                      criterion did not fire
     * @param packagePrefix the package criterion, {@code null} when it was not given
     * @param publicOnly    true when the public criterion was given
     * @param isPublic      true when the row is public
     * @return the criteria that hold for this row, in the order they are checked
     */
    private static List<String> why(AnnotationFilter annotations, boolean annotated,
            Set<String> forTypes, String packagePrefix, boolean publicOnly, boolean isPublic) {
        List<String> why = new ArrayList<>(4);
        if (!annotations.isEmpty() && annotated) {
            why.add("annotated");
        }
        if (forTypes != null) {
            why.add("implementation");
        }
        if (publicOnly && isPublic) {
            why.add("public");
        }
        if (packagePrefix != null) {
            why.add("package");
        }
        return why;
    }

    /**
     * @param owner            internal name of the class
     * @param className        dotted name of the class
     * @param access           the class's {@code access_flags}
     * @param classAnnotations its annotation types
     * @param why              the criteria that hold
     * @return the candidate row of a class
     */
    private static Map<String, Object> classRow(String owner, String className, int access,
            List<String> classAnnotations, List<String> why) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kind", "class");
        row.put("owner", owner);
        row.put("className", className);
        row.put("access", access);
        row.put("public", (access & ACC_PUBLIC) != 0);
        row.put("interface", (access & 0x0200) != 0);
        row.put("annotations", dotted(classAnnotations));
        row.put("why", why);
        return row;
    }

    /**
     * @param code           the code index
     * @param methodId       the method
     * @param owner          internal name of the declaring class
     * @param className      dotted name of the declaring class
     * @param signature      {@code name+descriptor}
     * @param methodAnnotations the method's annotation types
     * @param why            the criteria that hold
     * @return the candidate row of a method
     */
    private static Map<String, Object> methodRow(CodeIndex code, int methodId, String owner,
            String className, String signature, List<String> methodAnnotations, List<String> why) {
        int parenthesis = signature.indexOf('(');
        int access = code.methodAccessFlags(methodId);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kind", "method");
        row.put("owner", owner);
        row.put("className", className);
        row.put("name", parenthesis < 0 ? signature : signature.substring(0, parenthesis));
        row.put("descriptor", parenthesis < 0 ? "" : signature.substring(parenthesis));
        row.put("access", access);
        row.put("public", (access & ACC_PUBLIC) != 0);
        row.put("static", (access & Hierarchy.ACC_STATIC) != 0);
        row.put("annotations", dotted(methodAnnotations));
        row.put("why", why);
        row.put("sites", code.siteCount(methodId));
        return row;
    }

    /**
     * @param names internal names of annotation types
     * @return the same names in the dotted form a caller writes in an option
     */
    private static List<String> dotted(List<String> names) {
        List<String> dotted = new ArrayList<>(names.size());
        for (String name : names) {
            dotted.add(ClassFileReader.toDotted(name));
        }
        return dotted;
    }

    /**
     * @param code the code index
     * @return what the answer is based on - no dispatch mode, this query does not widen anything
     */
    private static Map<String, Object> coverage(CodeIndex code) {
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("classes", code.classCount());
        coverage.put("methods", code.methodCount());
        coverage.put("methodsWithCode", code.methodsWithCode());
        coverage.put("methodsWithoutCode", code.methodsWithoutCode());
        coverage.put("annotations", code.annotations());
        coverage.put("annotatedClasses", code.annotatedClasses());
        coverage.put("annotatedMethods", code.annotatedMethods());
        coverage.put("sites", code.siteCount());
        coverage.put("lowerBound", code.classesCapped());
        return coverage;
    }

    /**
     * @param values the {@code kinds} option as given
     * @return the kinds to propose, both when the option was absent
     * @throws IllegalArgumentException if a kind is neither {@code class} nor {@code method}
     */
    private static List<String> kinds(List<String> values) {
        if (values.isEmpty()) {
            return List.of("class", "method");
        }
        List<String> kinds = new ArrayList<>(values.size());
        for (String value : values) {
            String kind = value.trim().toLowerCase(Locale.ROOT);
            if (!"class".equals(kind) && !"method".equals(kind)) {
                throw new IllegalArgumentException("Option 'kinds' accepts 'class' and 'method' (got"
                        + " '" + value + "') - it decides which kind of candidate is proposed, not"
                        + " the criterion. See javaxref.help().");
            }
            if (!kinds.contains(kind)) {
                kinds.add(kind);
            }
        }
        return kinds;
    }

    /**
     * The annotation criterion: full internal names and simple names, which types they hit, and the
     * meta-annotation chain behind a candidate's own annotation.
     *
     * <p>
     * A name with a package ({@code org.springframework.stereotype.Controller}) matches exactly; a
     * bare simple name ({@code Controller}) matches every annotation type of that simple name - the
     * form a caller types from memory, and the one that can hit more than one type, which the answer
     * then names.
     * </p>
     *
     * <p>
     * A candidate matches when one of <em>its</em> annotations carries the wanted one: a
     * {@code @RestController} class is found by {@code anno: "Component"} because
     * {@code @RestController} carries {@code @Controller}, which carries {@code @Component} - at
     * {@code annoDepth: 3}, not at {@code annoDepth: 1}. The chain is walked upwards from the
     * candidate's annotation ({@link MetaAnnotations}), and the answer names the carrier it went
     * through, so a widened match is never silent.
     * </p>
     */
    private static final class AnnotationFilter {

        /** The names that carry a package, as internal names. */
        private final Set<String> fullNames = new LinkedHashSet<>();

        /** The names without a package. */
        private final Set<String> simpleNames = new LinkedHashSet<>();

        /** The annotation types of the index that a name hit (directly or through the chain). */
        private final Set<String> matchedTypes = new TreeSet<>();

        /** Per carrier type: the requested types that only its meta-annotation chain reached. */
        private final Map<String, Set<String>> viaMeta = new TreeMap<>();

        /** The option as the caller wrote it, for the notes. */
        private final List<String> given = new ArrayList<>();

        /** The resolver of the meta chains; with {@code annoDepth: 1} it is never asked. */
        private final MetaAnnotations meta;

        /**
         * @param meta the resolver of the meta chains
         */
        private AnnotationFilter(MetaAnnotations meta) {
            this.meta = meta;
        }

        /**
         * @param values the {@code anno} option
         * @param meta   the resolver of the meta chains (its depth decides how far a match may go)
         * @return the filter
         */
        static AnnotationFilter of(List<String> values, MetaAnnotations meta) {
            AnnotationFilter filter = new AnnotationFilter(meta);
            for (String value : values) {
                String internal = Hierarchy.internalNameOf(value);
                filter.given.add(value.trim());
                if (internal.indexOf('/') < 0) {
                    filter.simpleNames.add(internal);
                } else {
                    filter.fullNames.add(internal);
                }
            }
            return filter;
        }

        /**
         * @return true when no annotation was asked for
         */
        boolean isEmpty() {
            return fullNames.isEmpty() && simpleNames.isEmpty();
        }

        /**
         * @param annotations the annotation types of one class or method
         * @return true when one of them matches, directly or as the carrier of a matching one
         */
        boolean matches(List<String> annotations) {
            boolean hit = false;
            for (String annotation : annotations) {
                if (requested(annotation)) {
                    matchedTypes.add(annotation);
                    hit = true;
                } else if (meta.depth() > 1) {
                    for (String reached : meta.of(annotation)) {
                        if (requested(reached)) {
                            matchedTypes.add(annotation);
                            viaMeta.computeIfAbsent(annotation, key -> new TreeSet<>()).add(reached);
                            hit = true;
                        }
                    }
                }
            }
            return hit;
        }

        /**
         * @param name an internal annotation type name
         * @return true when the caller asked for that type (by full or by simple name)
         */
        private boolean requested(String name) {
            return fullNames.contains(name) || simpleNames.contains(Hierarchy.simpleName(name));
        }

        /**
         * @return the option as the caller wrote it, one entry per name
         */
        List<String> given() {
            return List.copyOf(given);
        }

        /**
         * @return the option as one comma-separated line, for the notes
         */
        String givenText() {
            return String.join(", ", given);
        }

        /**
         * @return true when at least one match came through a meta-annotation
         */
        boolean hasMeta() {
            return !viaMeta.isEmpty();
        }

        /**
         * @return the annotation types of the index that were hit
         */
        Set<String> matchedTypes() {
            return matchedTypes;
        }

        /**
         * @return the hit types, bounded, dotted and comma-separated
         */
        String matchedTypesText() {
            return dottedList(matchedTypes);
        }

        /**
         * @return the carrier types and the requested types they carry, bounded and comma-separated
         */
        String metaTypesText() {
            StringBuilder text = new StringBuilder();
            int shown = 0;
            for (Map.Entry<String, Set<String>> entry : viaMeta.entrySet()) {
                if (shown++ >= MAX_LISTED_META) {
                    text.append(", …");
                    break;
                }
                if (text.length() > 0) {
                    text.append(", ");
                }
                text.append(ClassFileReader.toDotted(entry.getKey())).append(" carries ")
                        .append(dottedList(entry.getValue()));
            }
            return text.toString();
        }
    }

    /**
     * @param internalNames internal class names
     * @return the same names dotted, bounded and comma-separated
     */
    private static String dottedList(Set<String> internalNames) {
        List<String> names = new ArrayList<>(internalNames.size());
        for (String name : internalNames) {
            names.add(ClassFileReader.toDotted(name));
        }
        return Hierarchy.listed(new TreeSet<>(names));
    }

    /**
     * The meta-annotation chain of one annotation type, read from the index.
     *
     * <p>
     * An annotation type is a class, so its own annotations are in the code index like any others:
     * {@code @RestController} carries {@code @Controller}, which carries {@code @Component}. This
     * class walks that chain upwards from a candidate's annotation - one level per round, bounded by
     * the caller's {@code annoDepth} (the candidate's own annotation is level 1) and cached per
     * type, so a query over a whole artifact asks each type once.
     * </p>
     *
     * <p>
     * Nothing is guessed: a type of the chain the index does not contain ends the walk and is
     * collected in {@code missing} - the annotation types of the JDK and of jars outside the
     * analysis are invisible here, which makes the proposal a lower bound and is said as such.
     * </p>
     */
    private static final class MetaAnnotations {

        private final CodeIndex code;
        private final ClassIndex index;
        private final int depth;
        private final Set<String> missing;
        private final Map<String, Set<String>> cache = new HashMap<>();

        /**
         * @param code    the code index
         * @param index   the class index
         * @param depth   how many annotation levels are followed (1 = the annotation itself)
         * @param missing collects chain types the index cannot read
         */
        MetaAnnotations(CodeIndex code, ClassIndex index, int depth, Set<String> missing) {
            this.code = code;
            this.index = index;
            this.depth = depth;
            this.missing = missing;
        }

        /**
         * @return how many annotation levels are followed
         */
        int depth() {
            return depth;
        }

        /**
         * @param annotationName internal name of a candidate's annotation type
         * @return that type and every annotation type its chain reaches within the depth
         */
        Set<String> of(String annotationName) {
            Set<String> known = cache.get(annotationName);
            if (known != null) {
                return known;
            }
            Set<String> reached = new LinkedHashSet<>();
            reached.add(annotationName);
            List<String> frontier = List.of(annotationName);
            for (int level = 1; level < depth && !frontier.isEmpty(); level++) {
                List<String> next = new ArrayList<>();
                for (String type : frontier) {
                    int[] ids = index.classIdsOf(type);
                    if (ids.length == 0) {
                        missing.add(type);
                        continue;
                    }
                    for (String meta : code.classAnnotations(ids[0])) {
                        if (reached.add(meta)) {
                            next.add(meta);
                        }
                    }
                }
                frontier = next;
            }
            Set<String> result = Set.copyOf(reached);
            cache.put(annotationName, result);
            return result;
        }
    }
}
