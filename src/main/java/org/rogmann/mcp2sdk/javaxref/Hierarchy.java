package org.rogmann.mcp2sdk.javaxref;

import org.rogmann.mcp2sdk.java.ClassFileReader;
import org.rogmann.mcp2sdk.java.ClassIndex;
import org.rogmann.mcp2sdk.java.CodeIndex;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The hierarchy questions of the module: the subtype closure of a type, the declaration a class
 * resolves a signature to, and what the index does not contain.
 *
 * <p>
 * One place for every caller - {@code targetsOf} (the dispatch sets of one method) and the call graph
 * ({@code callsOf}/{@code callersOf}) - because they have to widen <em>the same</em> way: a second
 * copy of this rule would be a second truth about what a call can reach.
 * </p>
 *
 * <p>
 * The resolution is deliberately the JVM's shape and no more: the class's own table, then the super
 * chain, then a default method in the interface graph. What it cannot see - a super type outside the
 * index - is <em>collected</em> ({@code missing}) instead of guessed, so the answer can say that it
 * is a lower bound.
 * </p>
 */
final class Hierarchy {

    /** {@code ACC_PRIVATE}. */
    static final int ACC_PRIVATE = 0x0002;

    /** {@code ACC_STATIC}. */
    static final int ACC_STATIC = 0x0008;

    /** {@code ACC_FINAL}. */
    static final int ACC_FINAL = 0x0010;

    /** {@code ACC_NATIVE}. */
    static final int ACC_NATIVE = 0x0100;

    /** {@code ACC_ABSTRACT}. */
    static final int ACC_ABSTRACT = 0x0400;

    /** How many names an error or a warning lists. */
    private static final int MAX_LISTED_NAMES = 5;

    private Hierarchy() {
        // static helpers
    }

    /**
     * @param index the class index
     * @return internal class name to class id (the first class of that name wins; duplicates are
     *         reported by {@code javap.aggregates})
     */
    static Map<String, Integer> byName(ClassIndex index) {
        Map<String, Integer> byName = new HashMap<>(Math.max(16, index.size() * 2));
        for (int classId = 0; classId < index.size(); classId++) {
            byName.putIfAbsent(index.row(classId).internalName(), classId);
        }
        return byName;
    }

    /**
     * @param index  the class index
     * @param roots  the class ids of the owner
     * @return the owner and every subtype reachable inside the index, ascending
     */
    static int[] closure(ClassIndex index, int[] roots) {
        boolean[] seen = new boolean[index.size()];
        List<Integer> order = new ArrayList<>();
        Deque<Integer> queue = new ArrayDeque<>();
        for (int root : roots) {
            if (root >= 0 && root < seen.length && !seen[root]) {
                seen[root] = true;
                queue.add(root);
            }
        }
        while (!queue.isEmpty()) {
            int classId = queue.poll();
            order.add(classId);
            for (int subtype : index.subtypesOf(index.row(classId).internalName())) {
                if (!seen[subtype]) {
                    seen[subtype] = true;
                    queue.add(subtype);
                }
            }
        }
        int[] ids = new int[order.size()];
        for (int position = 0; position < ids.length; position++) {
            ids[position] = order.get(position);
        }
        Arrays.sort(ids);
        return ids;
    }

    /**
     * @param code    the code index
     * @param closure the classes of the closure
     * @return how many of them the bytecode instantiates
     */
    static int instantiatedIn(CodeIndex code, int[] closure) {
        int count = 0;
        for (int classId : closure) {
            if (code.isInstantiated(classId)) {
                count++;
            }
        }
        return count;
    }

    /**
     * The descriptors a name is declared with anywhere in the index.
     *
     * <p>
     * A query without a descriptor ("which implementations of {@code load} are there") has to name
     * the overloads first; the resolution then decides which of them are reached.
     * </p>
     *
     * @param code the code index
     * @param name the method name
     * @return the distinct descriptors, sorted
     */
    static List<String> descriptorsNamed(CodeIndex code, String name) {
        Set<String> descriptors = new TreeSet<>();
        for (int methodId = 0; methodId < code.methodCount(); methodId++) {
            if (name.equals(code.methodName(methodId))) {
                descriptors.add(code.methodDescriptor(methodId));
            }
        }
        return new ArrayList<>(descriptors);
    }

    /**
     * @param value a class name: internal, dotted, with {@code .class} or as {@code Lcom/x/Foo;}
     * @return the internal name
     */
    static String internalNameOf(String value) {
        String name = value.trim();
        if (name.endsWith(".class")) {
            name = name.substring(0, name.length() - ".class".length());
        }
        name = name.replace('.', '/');
        if (name.length() > 2 && name.startsWith("L") && name.endsWith(";")) {
            name = name.substring(1, name.length() - 1);
        }
        return name;
    }

    /**
     * @param code     the code index
     * @param methodId a method id
     * @return the declaration in the query language: {@code owner#name+descriptor}
     */
    static String key(CodeIndex code, int methodId) {
        return code.className(code.methodClassId(methodId)) + "#" + code.methodSignature(methodId);
    }

    /**
     * @param index  the class index
     * @param wanted the internal name that is not in the index
     * @return a hint naming classes with the same simple name
     */
    static String nearest(ClassIndex index, String wanted) {
        String simple = simpleName(wanted);
        List<String> candidates = new ArrayList<>();
        StringBuilder hint = new StringBuilder();
        for (int classId = 0; classId < index.size(); classId++) {
            String name = index.row(classId).internalName();
            if (simpleName(name).equals(simple)) {
                if (!hint.isEmpty()) {
                    hint.append(", ");
                }
                hint.append(ClassFileReader.toDotted(name));
                candidates.add(name);
                if (candidates.size() >= MAX_LISTED_NAMES) {
                    return "Nearest: " + hint + ".";
                }
            }
        }
        if (candidates.isEmpty()) {
            return "javaxref.methods(handle, {contains: ...}) lists the names the index has.";
        }
        return "Nearest: " + hint + ".";
    }

    /**
     * @param name a class name in internal form
     * @return its simple name (without package and outer class)
     */
    static String simpleName(String name) {
        String simple = name.substring(name.lastIndexOf('/') + 1);
        int dollar = simple.lastIndexOf('$');
        return dollar < 0 ? simple : simple.substring(dollar + 1);
    }

    /**
     * @param names the names a warning lists
     * @return at most {@link #MAX_LISTED_NAMES} of them, comma-separated
     */
    static String listed(Set<String> names) {
        StringBuilder text = new StringBuilder();
        int shown = 0;
        for (String name : names) {
            if (shown++ > 0) {
                text.append(", ");
            }
            text.append(name);
            if (shown >= MAX_LISTED_NAMES) {
                text.append(", …");
                break;
            }
        }
        return text.toString();
    }

    /**
     * Resolves a signature from a class upwards: its own method, else the closest declaration in the
     * super chain, else a default method of a superinterface.
     *
     * <p>
     * The result is cached per class, because a query resolves every class of a closure once per
     * signature - what a class resolves to is a property of the index, not of the query.
     * </p>
     */
    static final class Resolver {

        /** Marker of a class whose resolution has not been computed yet. */
        private static final int UNKNOWN = -2;

        private final CodeIndex code;
        private final ClassIndex index;
        private final Map<String, Integer> byName;
        private final int[] cache;

        /**
         * @param code   the code index
         * @param index  the class index
         * @param byName internal class name to class id
         */
        Resolver(CodeIndex code, ClassIndex index, Map<String, Integer> byName) {
            this.code = code;
            this.index = index;
            this.byName = byName;
            this.cache = new int[index.size()];
            Arrays.fill(this.cache, UNKNOWN);
        }

        /**
         * @param classId   the class the resolution starts at
         * @param signature {@code name+descriptor}
         * @param missing   collects the types the resolution passes through but cannot read
         * @return the method id of the declaration, or -1 when the index has none
         */
        int resolve(int classId, String signature, Set<String> missing) {
            int known = cache[classId];
            if (known != UNKNOWN) {
                return known;
            }
            int found = -1;
            int cursor = classId;
            while (cursor >= 0) {
                int methodId = code.findMethod(cursor, signature);
                if (methodId >= 0) {
                    found = methodId;
                    break;
                }
                String parent = index.row(cursor).superName();
                if (parent == null) {
                    break; // java.lang.Object: the chain ends here, nothing above is in the index
                }
                Integer parentId = byName.get(parent);
                if (parentId == null) {
                    missing.add(parent);
                    break;
                }
                cursor = parentId;
            }
            if (found < 0) {
                found = resolveInInterfaces(classId, signature, missing);
            }
            cache[classId] = found;
            return found;
        }

        /**
         * Looks for a default method in the interface graph of a class and its super chain.
         *
         * @param classId   the class the resolution starts at
         * @param signature {@code name+descriptor}
         * @param missing   collects interface names that are not in the index
         * @return the method id of a default (or, failing that, abstract) declaration, or -1
         */
        private int resolveInInterfaces(int classId, String signature, Set<String> missing) {
            Deque<Integer> queue = new ArrayDeque<>();
            Set<Integer> seen = new HashSet<>();
            int cursor = classId;
            while (cursor >= 0) {
                ClassIndex.Row row = index.row(cursor);
                for (String name : row.interfaces()) {
                    Integer id = byName.get(name);
                    if (id == null) {
                        missing.add(name);
                    } else if (seen.add(id)) {
                        queue.add(id);
                    }
                }
                String parent = row.superName();
                if (parent == null) {
                    break;
                }
                Integer parentId = byName.get(parent);
                if (parentId == null) {
                    break;
                }
                cursor = parentId;
            }
            int fallback = -1;
            while (!queue.isEmpty()) {
                int interfaceId = queue.poll();
                int methodId = code.findMethod(interfaceId, signature);
                if (methodId >= 0) {
                    if ((code.methodAccessFlags(methodId) & ACC_ABSTRACT) == 0) {
                        return methodId;
                    }
                    if (fallback < 0) {
                        fallback = methodId;
                    }
                }
                for (String name : index.row(interfaceId).interfaces()) {
                    Integer id = byName.get(name);
                    if (id == null) {
                        missing.add(name);
                    } else if (seen.add(id)) {
                        queue.add(id);
                    }
                }
            }
            return fallback;
        }
    }
}
