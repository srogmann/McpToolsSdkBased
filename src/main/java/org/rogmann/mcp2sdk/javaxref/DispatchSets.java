package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassFileReader;
import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;
import org.rogmann.mcp2sdk.java.CodeIndexBuild;
import org.rogmann.mcp2sdk.java.CodeIndexes;
import org.rogmann.mcp2sdk.java.Opts;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The dispatch sets of one method: which declarations a call site can reach at all.
 *
 * <p>
 * This is the answer to "which implementations are there", asked of the code index instead of the
 * constant pool: the <em>subtype closure</em> of the declared owner (from the index's subtype
 * index), the declaration each class of that closure resolves to (own method, else up its super
 * chain, else a default method of a superinterface - {@link Hierarchy}) and - for the narrow modes -
 * what the bytecode itself says.
 * </p>
 *
 * <p>
 * Three sets are reported, always side by side, because only their difference tells whether a
 * statement hangs on the dispatch width - {@link DispatchMode} carries the one-sentence meaning of
 * each and is what a later path search will take over:
 * </p>
 * <ul>
 * <li>{@code declared} - the declaration the instruction names, resolved from the owner upwards.
 * It is what an {@code invokestatic}/{@code invokespecial} decides and a lower bound for a virtual
 * call.</li>
 * <li>{@code cha} - every declaration in the subtype closure. A call site can reach each of them
 * under <em>some</em> instantiation, which is the right modality for "could service X be
 * affected".</li>
 * <li>{@code rta} - only the declarations reached by classes the bytecode actually instantiates
 * ({@code new}). It is the narrowest set and the one that can <em>lose</em> targets: a container
 * creates its beans by reflection, and a factory method's {@code new} says nothing about which
 * bean the container hands out.</li>
 * </ul>
 *
 * <p>
 * Nothing is invented: a class the index does not contain ends the chain and is named in
 * {@code warnings}, a method without a body is listed as a declaration but not as a callable
 * target, and a static, private or final method is not widened at all - the instruction decides
 * there, which the result says in {@code notes}.
 * </p>
 */
final class DispatchSets {

    /** Default cap of one dispatch set. */
    static final int DEFAULT_MAX_ROWS = 200;

    /** Hard cap of one dispatch set. */
    static final int MAX_ROWS_LIMIT = 5000;

    /** How many classes a {@code via} list names before it is cut (the count stays exact). */
    private static final int MAX_VIA = 8;

    private DispatchSets() {
        // static query
    }

    /**
     * Answers {@code javaxref.targetsOf}.
     *
     * @param handle  the code index handle
     * @param options {@code to} (required), {@code dispatch}, {@code maxRows}
     * @return the three dispatch sets and what they are based on
     */
    static Map<String, Object> of(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javaxref", "to", "dispatch", "maxRows");
        String to = opts.string("to");
        if (to == null) {
            throw new IllegalArgumentException("Option 'to' is required: 'owner#name' or"
                    + " 'owner#name+descriptor' (for example 'com/example/Helper#load') - see"
                    + " javaxref.help().");
        }
        DispatchMode dispatch = DispatchMode.of(opts.string("dispatch"));
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_ROWS, 1, MAX_ROWS_LIMIT);
        MethodRef ref = MethodRef.parse("to", to);
        CodeIndexBuild build = CodeIndexes.of(handle);
        CodeIndex code = build.code();
        ClassIndex index = build.index();

        List<String> warnings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", handle);
        result.put("to", to.trim());
        result.put("owner", ref.owner());
        result.put("className", ClassFileReader.toDotted(ref.owner()));
        result.put("name", ref.name());
        result.put("descriptor", ref.descriptor());
        result.put("dispatch", dispatch.key());
        result.put("definition", dispatch.definition());
        String certainty = JavaXref.POSSIBLE;
        boolean everySignatureCertain = true;

        int[] roots = index.classIdsOf(ref.owner());
        if (roots.length == 0) {
            warnings.add("'" + ref.owner() + "' is not in the index: only classes of the walked"
                    + " sources can be widened - the JDK and jars outside the analysis are"
                    + " invisible here. " + Hierarchy.nearest(index, ref.owner()));
            result.put("known", false);
            result.put("found", false);
            result.put("reason", "not-in-index");
            result.put("certainty", certainty);
            result.put("signatures", List.of());
            result.put("declared", List.of());
            result.put("cha", List.of());
            result.put("instantiated", List.of());
            result.put("targets", List.of());
            result.put("counts", Map.of("subtypes", 0, "closure", 0, "declarations", 0,
                    "missingSupertypes", 0));
            putCoverage(result, code, dispatch.key(), notes);
            result.put("warnings", warnings);
            result.put("truncated", false);
            result.put("notes", notes);
            return result;
        }

        int[] closure = Hierarchy.closure(index, roots);
        Map<String, Integer> byName = Hierarchy.byName(index);
        List<String> descriptors = ref.descriptor() != null ? List.of(ref.descriptor())
                : Hierarchy.descriptorsNamed(code, ref.name());

        List<Map<String, Object>> signatureRows = new ArrayList<>();
        Map<Integer, Set<Integer>> declaredVias = new TreeMap<>();
        Map<Integer, Set<Integer>> chaVias = new TreeMap<>();
        Map<Integer, Set<Integer>> rtaVias = new TreeMap<>();
        Set<String> missing = new TreeSet<>();
        for (String descriptor : descriptors) {
            String signature = ref.name() + descriptor;
            Dispatch sets = Dispatch.of(code, index, byName, closure, roots, signature, missing);
            if (sets.isEmpty()) {
                continue;
            }
            if (!sets.wideable()) {
                notes.add("'" + signature + "' is static, private or final: the instruction decides"
                        + " the target, so declared, cha and rta are the same declaration");
            } else {
                // At least one signature can be overridden: the answer is a widening, not a
                // certainty - one widening signature is enough to say so.
                everySignatureCertain = false;
            }
            signatureRows.add(signatureRow(signature, sets.set(DispatchMode.DECLARED).size(),
                    sets.set(DispatchMode.CHA).size(), sets.set(DispatchMode.RTA).size()));
            merge(declaredVias, sets.set(DispatchMode.DECLARED));
            merge(chaVias, sets.set(DispatchMode.CHA));
            merge(rtaVias, sets.set(DispatchMode.RTA));
        }

        List<Map<String, Object>> declaredRows = rows(code, index, declaredVias, maxRows,
                "declared", notes);
        List<Map<String, Object>> chaRows = rows(code, index, chaVias, maxRows, "cha", notes);
        List<Map<String, Object>> rtaRows = rows(code, index, rtaVias, maxRows, "rta", notes);
        boolean truncated = capped(declaredVias, maxRows) || capped(chaVias, maxRows)
                || capped(rtaVias, maxRows);

        boolean found = !chaVias.isEmpty();
        if (!found) {
            notes.add("the index knows no declaration of '" + ref.name()
                    + (ref.descriptor() == null ? "" : ref.descriptor()) + "' in the closure of "
                    + ref.owner() + " (" + closure.length + " classes)");
        }
        if (closure.length == 1) {
            notes.add("the index knows no subtype of " + ref.owner()
                    + ": the widening has nothing to widen to");
        }
        if (!missing.isEmpty()) {
            warnings.add(missing.size() + " type(s) the resolution walks through are not in the"
                    + " index (" + Hierarchy.listed(missing) + ") - a declaration there is"
                    + " invisible, so these sets are a lower bound");
        }
        int subtypes = closure.length - roots.length;

        result.put("known", true);
        result.put("found", found);
        if (everySignatureCertain && !signatureRows.isEmpty()) {
            // Every answered signature is decided by the instruction - a certainty, not a widening.
            certainty = JavaXref.CERTAIN;
        }
        result.put("certainty", certainty);
        result.put("signatures", signatureRows);
        result.put("declared", declaredRows);
        result.put("cha", chaRows);
        result.put("instantiated", rtaRows);
        result.put("targets", switch (dispatch) {
            case DECLARED -> declaredRows;
            case RTA -> rtaRows;
            default -> chaRows;
        });
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("subtypes", subtypes);
        counts.put("closure", closure.length);
        counts.put("declarations", chaVias.size());
        counts.put("instantiatedClasses", Hierarchy.instantiatedIn(code, closure));
        counts.put("missingSupertypes", missing.size());
        result.put("counts", counts);
        putCoverage(result, code, dispatch.key(), notes);
        result.put("warnings", warnings);
        result.put("truncated", truncated);
        result.put("notes", notes);
        return result;
    }

    /**
     * @param target the map to extend
     * @param source the declarations to add
     */
    private static void merge(Map<Integer, Set<Integer>> target,
            Map<Integer, Set<Integer>> source) {
        for (Map.Entry<Integer, Set<Integer>> entry : source.entrySet()) {
            target.computeIfAbsent(entry.getKey(), key -> new TreeSet<>()).addAll(entry.getValue());
        }
    }

    /**
     * @param declarations a dispatch set
     * @param maxRows      the cap
     * @return true when the set is larger than the cap
     */
    private static boolean capped(Map<Integer, Set<Integer>> declarations, int maxRows) {
        return declarations.size() > maxRows;
    }

    /**
     * Turns the resolved declarations into result rows, capped and named.
     *
     * @param code     the code index
     * @param index    the class index
     * @param vias     the resolved declarations with their {@code via} sets
     * @param maxRows  the cap
     * @param set      the name of the set, for the note
     * @param notes    the notes of the answer
     * @return the rows, sorted by declaring class and method
     */
    private static List<Map<String, Object>> rows(CodeIndex code, ClassIndex index,
            Map<Integer, Set<Integer>> vias, int maxRows, String set, List<String> notes) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<Integer, Set<Integer>> entry : vias.entrySet()) {
            if (rows.size() >= maxRows) {
                notes.add("the " + set + " set is capped at maxRows=" + maxRows + " of "
                        + vias.size() + " declarations - a lower bound");
                break;
            }
            rows.add(row(code, index, entry.getKey(), entry.getValue()));
        }
        rows.sort((left, right) -> {
            int byOwner = String.valueOf(left.get("owner")).compareTo(
                    String.valueOf(right.get("owner")));
            if (byOwner != 0) {
                return byOwner;
            }
            return (String.valueOf(left.get("name")) + left.get("descriptor"))
                    .compareTo(String.valueOf(right.get("name")) + right.get("descriptor"));
        });
        return rows;
    }

    /**
     * @param code     the code index
     * @param index    the class index
     * @param methodId the resolved declaration
     * @param via      the classes resolving to it
     * @return the result row
     */
    private static Map<String, Object> row(CodeIndex code, ClassIndex index, int methodId,
            Set<Integer> via) {
        int declaring = code.methodClassId(methodId);
        String owner = code.className(declaring);
        int access = code.methodAccessFlags(methodId);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner", owner);
        row.put("className", ClassFileReader.toDotted(owner));
        row.put("name", code.methodName(methodId));
        row.put("descriptor", code.methodDescriptor(methodId));
        row.put("access", access);
        row.put("static", (access & Hierarchy.ACC_STATIC) != 0);
        row.put("abstract", (access & Hierarchy.ACC_ABSTRACT) != 0);
        row.put("native", (access & Hierarchy.ACC_NATIVE) != 0);
        row.put("hasCode", code.methodHasCode(methodId));
        row.put("instantiated", code.isInstantiated(declaring));
        List<String> names = new ArrayList<>();
        for (int classId : via) {
            if (names.size() >= MAX_VIA) {
                break;
            }
            names.add(ClassFileReader.toDotted(index.row(classId).internalName()));
        }
        row.put("via", names);
        row.put("viaCount", via.size());
        return row;
    }

    /**
     * @param signature the signature of one answer
     * @param declared  number of declarations in the declared set
     * @param cha       number of declarations in the cha set
     * @param rta       number of declarations in the rta set
     * @return the per-signature count row
     */
    private static Map<String, Object> signatureRow(String signature, int declared, int cha,
            int rta) {
        Map<String, Object> row = new LinkedHashMap<>();
        int parenthesis = signature.indexOf('(');
        row.put("descriptor", parenthesis < 0 ? signature : signature.substring(parenthesis));
        row.put("declared", declared);
        row.put("cha", cha);
        row.put("instantiated", rta);
        return row;
    }

    /**
     * @param code the code index
     * @param mode the dispatch mode in force
     * @return what the answer is based on
     */
    static Map<String, Object> coverage(CodeIndex code, String mode) {
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("classes", code.classCount());
        coverage.put("methods", code.methodCount());
        coverage.put("methodsWithCode", code.methodsWithCode());
        coverage.put("methodsWithoutCode", code.methodsWithoutCode());
        coverage.put("sites", code.siteCount());
        coverage.put("indySites", code.indySites());
        coverage.put("indyResolved", code.indyResolved());
        coverage.put("indyUnresolved", code.indyUnresolved());
        coverage.put("instantiatedClasses", code.instantiatedClasses());
        coverage.put("dispatch", mode);
        coverage.put("lowerBound", code.classesCapped());
        return coverage;
    }

    /**
     * Puts {@code coverage} into an answer and - when the index is a lower bound - the note that
     * says so.
     *
     * <p>
     * {@code javaxref.open} reports a capped walk once ({@code truncated}, {@code notes}). Every
     * answer read from that index has to repeat it: a {@code found: false} or a path that is not
     * found is a statement about the walked part of the artifact, and a caller who does not know
     * the part was cut reads it as a statement about the program.
     * </p>
     * @param result the answer
     * @param code   the code index the answer was read from
     * @param mode   the dispatch mode in force
     * @param notes  the note list of the answer
     */
    static void putCoverage(Map<String, Object> result, CodeIndex code, String mode,
            List<String> notes) {
        result.put("coverage", coverage(code, mode));
        if (code.classesCapped()) {
            notes.add("the index is a lower bound: the walk stopped at a class budget, so this"
                    + " answer covers " + code.classCount() + " classes of the artifact -"
                    + " reopen with a higher maxClasses / maxClassBytes (javaxref.open) to"
                    + " see the rest");
        }
    }
}
