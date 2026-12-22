package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Collector for the results of a walk over many class files: one compact row per class, the
 * aggregates a caller actually asks for (packages, referenced classes, duplicate class names,
 * string constants) and - on request - a reverse reference index and a subtype index.
 *
 * <p>
 * The index keeps what a later question needs and nothing else: <em>no</em> {@link ClassFile} and
 * no {@link ConstantPool}. A row used to hold the pool, and the pool holds the class bytes (the
 * parse shares the array), so a scan over a fat jar kept its whole 200 MB alive. A row is now a
 * handful of numbers plus references to interned strings, and it survives the parse of its class.
 * </p>
 *
 * <p>
 * Names are <strong>interned</strong> ({@link #name(int)}): one instance per distinct class name,
 * shared by every row and by the index maps. That is what makes the reverse index affordable - it
 * stores name ids, not strings.
 * </p>
 *
 * <p>
 * The class is a plain in-memory collector: no I/O, no paths, no JavaScript. Sorting and capping
 * (the presentation) belong to the caller.
 * </p>
 */
public final class ClassIndex {

    /** How many characters a near-miss name may be off ({@link #nearestNames}). */
    private static final int MAX_TYPO_DISTANCE = 2;

    /**
     * Which reverse index the index builds, i.e. what a query can ask beyond the counters.
     */
    public enum Refs {

        /** No reverse index: rows and counters only (what a scan needs). */
        NONE,

        /**
         * Referenced class name to the classes referencing it ({@link #classesReferencing}): one
         * {@code int} per (class, referenced class) pair - measured 2.3 MB for a fat jar with
         * 49,407 classes.
         */
        CLASS,

        /**
         * {@link #CLASS} plus member references ({@link #classesReferencingMember}): the target is
         * {@code owner#name:descriptor}. Costs one {@code int} per (class, member) pair plus the
         * interned target names - the fat jar has 905,148 member references.
         */
        ALL
    }

    /**
     * One scanned class, compact on purpose.
     *
     * @param sourceId      id of the source the class came from, see {@link #sourceOf(int)}
     * @param entry         the entry name inside that archive, {@code null} when the source was a
     *                      class file itself
     * @param internalName  internal name of the class ({@code com/example/Foo}), interned
     * @param superName     internal name of the super class, {@code null} for
     *                      {@code java/lang/Object} and for {@code module-info}, interned
     * @param interfaces    internal names of the implemented interfaces, interned, in declaration
     *                      order ({@link List#of()} for the common case)
     * @param accessFlags   the class access flags ({@code ACC_PUBLIC} etc.)
     * @param majorVersion  class-file major version (61 for Java 17)
     * @param minorVersion  class-file minor version
     * @param classRefs     number of distinct classes referenced by this class
     * @param memberRefs    number of field/method references
     * @param stringCount   number of string constants (0 unless collection was enabled)
     */
    public record Row(int sourceId, String entry, String internalName, String superName,
            List<String> interfaces, int accessFlags, int majorVersion, int minorVersion,
            int classRefs, int memberRefs, int stringCount) {
    }

    /** Size a freshly created array starts with. */
    private static final int INITIAL_CAPACITY = 64;

    /** Whether string constants are collected at all. */
    private final boolean collectStrings;

    /** Upper bound for distinct string constants (a scan can hold millions otherwise). */
    private final int maxDistinctStrings;

    /** Which reverse index is built. */
    private final Refs refs;

    /** Interned names: name to id. */
    private final Map<String, Integer> nameIds = new HashMap<>();

    /** Interned names: id to name (the canonical instance). */
    private final List<String> names = new ArrayList<>();

    /** Per name id: number of constant-pool {@code Class} entries naming it. */
    private int[] nameOccurrences = new int[INITIAL_CAPACITY];

    /** Per name id: number of classes referencing it. */
    private int[] nameClasses = new int[INITIAL_CAPACITY];

    /** Per name id: the class during whose scan the name was last counted (deduplication). */
    private int[] seenGeneration = new int[INITIAL_CAPACITY];

    /** Per name id: the class during whose scan the name was last counted as a member target. */
    private int[] memberSeen = new int[INITIAL_CAPACITY];

    /** Per name id: true when it is a member target ({@code owner#name:descriptor}). */
    private boolean[] memberTargets = new boolean[INITIAL_CAPACITY];

    /** Per name id: true when it is the name of a scanned class. */
    private boolean[] classNames = new boolean[INITIAL_CAPACITY];

    /** Counter for the per-class deduplication of references. */
    private int generation;

    /** Source labels as they were addressed, one entry per distinct label. */
    private final List<String> sources = new ArrayList<>();

    /** Source label to its id. */
    private final Map<String, Integer> sourceIds = new HashMap<>();

    /** One row per class, in walk order; the position is the class id. */
    private final List<Row> rows = new ArrayList<>();

    /** Distinct referenced name ids, class by class (a slice of it per class). */
    private final IntList refTargets = new IntList();

    /** Offset of the references of class {@code c} in {@link #refTargets}. */
    private final IntList refStarts = new IntList();

    /** Number of references of class {@code c}. */
    private final IntList refCounts = new IntList();

    /** Distinct referenced member name ids, class by class (a slice per class). */
    private final IntList memberTargetIds = new IntList();

    /** Offset of the member references of class {@code c} in {@link #memberTargetIds}. */
    private final IntList memberStarts = new IntList();

    /** Number of member references of class {@code c}. */
    private final IntList memberCounts = new IntList();

    /** Super class or interface name id to the classes naming it (filled while walking). */
    private final Map<Integer, IntList> subtypeIds = new HashMap<>();

    /** The subtype index as plain arrays, built by {@link #finish()}. */
    private Map<Integer, int[]> subtypes;

    /** Reverse reference index: offset per name id (length {@code names.size() + 1}). */
    private int[] refOffsets = new int[0];

    /** Reverse reference index: class ids, grouped by referenced name id. */
    private int[] refClassIds = new int[0];

    /** Reverse member index: offset per member target name id (length {@code names.size() + 1}). */
    private int[] memberOffsets = new int[0];

    /** Reverse member index: class ids, grouped by member target name id. */
    private int[] memberClassIds = new int[0];

    /** True once {@link #finish()} has run (or an accessor needed it). */
    private boolean finished;

    private final Map<String, Integer> packageCounts = new HashMap<>();
    private final Map<String, List<String>> locations = new HashMap<>();
    private final Map<String, Integer> stringClasses = new HashMap<>();
    private boolean stringsTruncated;

    /**
     * @param collectStrings     true to collect string constants (costs memory)
     * @param maxDistinctStrings upper bound for distinct string constants
     */
    public ClassIndex(boolean collectStrings, int maxDistinctStrings) {
        this(collectStrings, maxDistinctStrings, Refs.NONE);
    }

    /**
     * @param collectStrings     true to collect string constants (costs memory)
     * @param maxDistinctStrings upper bound for distinct string constants
     * @param refs               which reverse index to build
     */
    public ClassIndex(boolean collectStrings, int maxDistinctStrings, Refs refs) {
        this.collectStrings = collectStrings;
        this.maxDistinctStrings = Math.max(1, maxDistinctStrings);
        this.refs = refs == null ? Refs.NONE : refs;
    }

    /**
     * Adds one parsed class to the index.
     *
     * <p>
     * The constant pool is read once, and only what the index keeps is taken from it: the distinct
     * referenced class names, the member-reference count and - on request - the string constants.
     * The pool (and with it the class bytes) is not retained.
     * </p>
     *
     * @param source the archive it came from
     * @param entry  the entry name inside that archive, {@code null} for a class-file source
     * @param file   the parsed class file
     * @return the row describing the class
     * @throws ClassFormatException if a pool entry this index touches is broken
     * @throws IllegalStateException if the index has already been finished
     */
    public Row add(String source, String entry, ClassFile file) throws ClassFormatException {
        if (finished) {
            throw new IllegalStateException("This index is finished - a class added now would be"
                    + " invisible to the reverse indices built by finish().");
        }
        ConstantPool pool = file.pool();
        int classId = rows.size();
        int sourceId = internSource(source);
        int ownNameId = nameId(file.internalName());
        classNames[ownNameId] = true;

        generation++;
        int start = refTargets.size();
        int memberStart = memberTargetIds.size();
        int memberRefs = 0;
        int stringCount = 0;
        for (int index = 1; index <= pool.slotCount(); index++) {
            int tag = pool.tag(index);
            if (tag == ConstantPoolTag.CLASS.tag()) {
                int targetId = nameId(pool.className(index));
                if (seenGeneration[targetId] != generation) {
                    seenGeneration[targetId] = generation;
                    refTargets.add(targetId);
                    nameClasses[targetId]++;
                }
                nameOccurrences[targetId]++;
            } else if (tag == ConstantPoolTag.FIELD_REF.tag()
                    || tag == ConstantPoolTag.METHOD_REF.tag()
                    || tag == ConstantPoolTag.INTERFACE_METHOD_REF.tag()) {
                MemberSpec spec = pool.memberRef(index); // validates the entry and its NameAndType
                memberRefs++;
                if (refs == Refs.ALL) {
                    int targetId = nameId(spec.owner() + "#" + spec.name() + ":" + spec.descriptor());
                    memberTargets[targetId] = true;
                    if (memberSeen[targetId] != generation) {
                        memberSeen[targetId] = generation;
                        memberTargetIds.add(targetId);
                    }
                }
            } else if (collectStrings && tag == ConstantPoolTag.STRING.tag()) {
                stringCount++;
                countString(pool.stringValue(index));
            }
        }
        int classRefs = refTargets.size() - start;
        refStarts.add(start);
        refCounts.add(classRefs);
        memberStarts.add(memberStart);
        memberCounts.add(memberTargetIds.size() - memberStart);

        String internalName = names.get(ownNameId);
        String superName = file.superName() == null ? null : intern(file.superName());
        if (superName != null) {
            subtypeIds.computeIfAbsent(nameId(superName), key -> new IntList()).add(classId);
        }
        List<String> interfaces;
        if (file.interfaces().isEmpty()) {
            interfaces = List.of();
        } else {
            List<String> interned = new ArrayList<>(file.interfaces().size());
            for (String itf : file.interfaces()) {
                interned.add(intern(itf));
            }
            interfaces = List.copyOf(interned);
            for (String itf : interfaces) {
                subtypeIds.computeIfAbsent(nameId(itf), key -> new IntList()).add(classId);
            }
        }

        locations.computeIfAbsent(internalName, key -> new ArrayList<>()).add(
                entry == null ? source : source + "#" + entry);
        packageCounts.merge(packageOf(internalName), 1, Integer::sum);
        Row row = new Row(sourceId, entry, internalName, superName, interfaces, file.accessFlags(),
                file.major(), file.minor(), classRefs, memberRefs, stringCount);
        rows.add(row);
        return row;
    }

    /**
     * Interns a class name and returns the canonical instance.
     *
     * @param name internal name or descriptor of a class
     * @return the interned instance (equal to {@code name}, shared with every other user of it)
     */
    public String intern(String name) {
        return names.get(nameId(name));
    }

    /**
     * Interns a name and returns its id.
     *
     * @param name the name
     * @return the id, usable with {@link #name(int)}
     */
    private int nameId(String name) {
        Integer known = nameIds.get(name);
        if (known != null) {
            return known;
        }
        int id = names.size();
        ensureNameCapacity(id + 1);
        names.add(name);
        nameIds.put(name, id);
        return id;
    }

    /**
     * Grows the per-name arrays so that an index of {@code size} is addressable.
     *
     * @param size number of name ids needed
     */
    private void ensureNameCapacity(int size) {
        if (size <= nameOccurrences.length) {
            return;
        }
        int capacity = Math.max(size, nameOccurrences.length * 2);
        nameOccurrences = Arrays.copyOf(nameOccurrences, capacity);
        nameClasses = Arrays.copyOf(nameClasses, capacity);
        seenGeneration = Arrays.copyOf(seenGeneration, capacity);
        memberSeen = Arrays.copyOf(memberSeen, capacity);
        memberTargets = Arrays.copyOf(memberTargets, capacity);
        classNames = Arrays.copyOf(classNames, capacity);
    }

    /**
     * @param nameId an interned name id
     * @return the canonical name instance
     */
    public String name(int nameId) {
        return names.get(nameId);
    }

    /**
     * @return the number of interned names
     */
    public int nameCount() {
        return names.size();
    }

    /**
     * Source label of a row.
     *
     * @param sourceId the id from {@link Row#sourceId()}
     * @return the label as it was addressed ({@code app.jar}, a display path or {@code <bytes:N>})
     */
    public String sourceOf(int sourceId) {
        return sources.get(sourceId);
    }

    /**
     * Interns the label of a source.
     *
     * @param source the label
     * @return its id
     */
    private int internSource(String source) {
        Integer known = sourceIds.get(source);
        if (known != null) {
            return known;
        }
        int id = sources.size();
        sources.add(source);
        sourceIds.put(source, id);
        return id;
    }

    /**
     * Counts one string constant, ignoring values beyond the distinct-value limit.
     *
     * @param value the constant
     */
    private void countString(String value) {
        Integer known = stringClasses.get(value);
        if (known != null) {
            stringClasses.put(value, known + 1);
            return;
        }
        if (stringClasses.size() >= maxDistinctStrings) {
            stringsTruncated = true;
            return;
        }
        stringClasses.put(value, 1);
    }

    /**
     * Package part of an internal class name.
     *
     * @param internalName internal name ({@code com/example/Foo})
     * @return the package in internal form ({@code com/example}), empty for the default package
     */
    public static String packageOf(String internalName) {
        int slash = internalName == null ? -1 : internalName.lastIndexOf('/');
        return slash < 0 ? "" : internalName.substring(0, slash);
    }

    /**
     * Builds the reverse indices that are not maintained while walking.
     *
     * <p>
     * Called implicitly by the accessors that need them; calling it explicitly after the last
     * {@link #add} is the honest way (an index that is still growing cannot answer a reverse
     * question consistently). After this call the index is closed for {@code add}.
     * </p>
     *
     * @return this index
     */
    public ClassIndex finish() {
        if (finished) {
            return this;
        }
        finished = true;
        if (refs != Refs.NONE) {
            ReverseIndex built = buildReverse(refTargets, refStarts, refCounts);
            refOffsets = built.offsets();
            refClassIds = built.classIds();
        }
        if (refs == Refs.ALL) {
            ReverseIndex built = buildReverse(memberTargetIds, memberStarts, memberCounts);
            memberOffsets = built.offsets();
            memberClassIds = built.classIds();
        }
        Map<Integer, int[]> arrays = new HashMap<>(subtypeIds.size() * 2);
        for (Map.Entry<Integer, IntList> entry : subtypeIds.entrySet()) {
            arrays.put(entry.getKey(), entry.getValue().toArray());
        }
        subtypes = arrays;
        return this;
    }

    /**
     * A reverse index: where the class ids of each target sit.
     *
     * @param offsets offsets per name id ({@code names.size() + 1} entries)
     * @param classIds the class ids, grouped by target
     */
    private record ReverseIndex(int[] offsets, int[] classIds) {
    }

    /**
     * Turns per-class target lists into "target -> classes" in two passes: count the pairs per
     * target, turn the counts into offsets, then fill one flat {@code int[]}.
     *
     * @param targets the target name ids, class by class
     * @param starts  where the slice of class {@code c} begins
     * @param counts  how many targets class {@code c} has
     * @return the offsets and the class ids
     */
    private ReverseIndex buildReverse(IntList targets, IntList starts, IntList counts) {
        int nameCount = names.size();
        int[] offsets = new int[nameCount + 1];
        for (int i = 0; i < targets.size(); i++) {
            offsets[targets.get(i) + 1]++;
        }
        for (int id = 0; id < nameCount; id++) {
            offsets[id + 1] += offsets[id];
        }
        int[] classIds = new int[offsets[nameCount]];
        int[] fill = Arrays.copyOf(offsets, nameCount);
        for (int classId = 0; classId < rows.size(); classId++) {
            int start = starts.get(classId);
            int end = start + counts.get(classId);
            for (int i = start; i < end; i++) {
                classIds[fill[targets.get(i)]++] = classId;
            }
        }
        return new ReverseIndex(offsets, classIds);
    }

    /**
     * @return which reverse index this index builds
     */
    public Refs refs() {
        return refs;
    }

    /**
     * The classes that reference a class name (reverse lookup inside the index).
     *
     * @param internalName referenced class name in internal form ({@code com/example/Foo})
     * @return the class ids (positions in {@link #rows()}), sorted ascending, never null
     * @throws IllegalStateException if the index was built without {@link Refs#CLASS}
     */
    public int[] classesReferencing(String internalName) {
        requireRefs();
        finish();
        Integer id = nameIds.get(internalName);
        if (id == null) {
            return new int[0];
        }
        return Arrays.copyOfRange(refClassIds, refOffsets[id], refOffsets[id + 1]);
    }

    /**
     * The classes that reference a member, given as {@code owner#name:descriptor}.
     *
     * @param memberTarget the member target in its index form
     * @return the class ids (positions in {@link #rows()}), sorted ascending, never null
     * @throws IllegalStateException if the index was built without {@link Refs#ALL}
     */
    public int[] classesReferencingMember(String memberTarget) {
        if (refs != Refs.ALL) {
            throw new IllegalStateException("This index was built without member references"
                    + " (Refs.CLASS or Refs.NONE) - a member lookup needs Refs.ALL.");
        }
        finish();
        Integer id = nameIds.get(memberTarget);
        if (id == null || !memberTargets[id]) {
            return new int[0];
        }
        return Arrays.copyOfRange(memberClassIds, memberOffsets[id], memberOffsets[id + 1]);
    }

    /**
     * The class ids of a class name (a name can be there more than once: the duplicate case).
     *
     * @param internalName the class name in internal form
     * @return the class ids, sorted ascending, never null
     */
    public int[] classIdsOf(String internalName) {
        Integer id = nameIds.get(internalName);
        if (id == null || !classNames[id]) {
            return new int[0];
        }
        int[] found = new int[rows.size()];
        int count = 0;
        for (int classId = 0; classId < rows.size(); classId++) {
            if (rows.get(classId).internalName().equals(names.get(id))) {
                found[count++] = classId;
            }
        }
        return Arrays.copyOf(found, count);
    }

    /**
     * The referenced class names (the targets of the reference counters).
     *
     * <p>
     * A view derived from the interned names, allocated per call - build it once per query.
     * </p>
     *
     * @return the referenced names in internal form
     */
    public List<String> referencedTargets() {
        List<String> targets = new ArrayList<>();
        for (int id = 0; id < names.size(); id++) {
            if (nameClasses[id] > 0) {
                targets.add(names.get(id));
            }
        }
        return targets;
    }

    /**
     * The member targets ({@code owner#name:descriptor}), sorted by nothing in particular.
     *
     * <p>
     * A view derived from the interned names, allocated per call - build it once per query.
     * </p>
     *
     * @return the member targets, empty when the index was built without {@link Refs#ALL}
     */
    public List<String> memberTargetNames() {
        List<String> targets = new ArrayList<>();
        for (int id = 0; id < names.size(); id++) {
            if (memberTargets[id]) {
                targets.add(names.get(id));
            }
        }
        return targets;
    }

    /**
     * @return the number of distinct member targets, 0 when the index has no member references
     */
    public int memberTargetCount() {
        int count = 0;
        for (int id = 0; id < names.size(); id++) {
            if (memberTargets[id]) {
                count++;
            }
        }
        return count;
    }

    /**
     * @return the number of (class, member) pairs, empty index or not
     */
    public long memberPairs() {
        return memberTargetIds.size();
    }

    /**
     * @throws IllegalStateException if no reverse index was built
     */
    private void requireRefs() {
        if (refs == Refs.NONE) {
            throw new IllegalStateException("This index was built without a reference index"
                    + " (Refs.NONE) - a reverse lookup needs Refs.CLASS or Refs.ALL.");
        }
    }

    /**
     * The classes that name {@code name} as their super class or as an implemented interface.
     *
     * @param internalName the class or interface name in internal form
     * @return the class ids (positions in {@link #rows()}), sorted ascending, never null
     */
    public int[] subtypesOf(String internalName) {
        finish();
        int[] found = subtypes.get(nameIds.get(internalName));
        return found == null ? new int[0] : Arrays.copyOf(found, found.length);
    }

    /**
     * @param classId position in {@link #rows()}
     * @return the row of that class
     */
    public Row row(int classId) {
        return rows.get(classId);
    }

    /**
     * @return the rows, in walk order
     */
    public List<Row> rows() {
        return List.copyOf(rows);
    }

    /**
     * @return the number of indexed classes
     */
    public int size() {
        return rows.size();
    }

    /**
     * Class names of this index that come closest to what a filter looked for.
     *
     * <p>
     * An empty answer has several causes that look alike from outside: a typo, a difference in
     * case (the globs and the {@code package} prefix are matched exactly, {@code contains} is not)
     * or a class outside the indexed part. This names the near misses so that the first two can be
     * told from the third - "no row matches, but the index has
     * {@code com.example.WebController}" is a usable answer, an empty list is not.
     * </p>
     *
     * <p>
     * Two passes: names that contain the wanted text in <em>another</em> case or spelling, and -
     * when there are none - names that are a typo away (edit distance up to 2, on the full or on
     * the simple name). Only called on an empty answer, so the linear scan costs nothing on the
     * normal path.
     * </p>
     *
     * @param wanted what the caller looked for: a class name, a package prefix or a substring
     * @param limit  how many names to return at most
     * @return dotted class names, best first; empty when nothing is close
     */
    public List<String> nearestNames(String wanted, int limit) {
        List<String> found = new ArrayList<>();
        if (wanted == null || wanted.isBlank() || limit <= 0 || rows.isEmpty()) {
            return found;
        }
        String needle = wanted.trim().toLowerCase(Locale.ROOT).replace('/', '.');
        for (Row row : rows) {
            String dotted = ClassFileReader.toDotted(row.internalName());
            if (dotted.toLowerCase(Locale.ROOT).contains(needle)) {
                found.add(dotted);
                if (found.size() >= limit) {
                    return found;
                }
            }
        }
        if (!found.isEmpty()) {
            return found;
        }
        String simpleNeedle = dottedSimpleName(needle);
        String innerNeedle = innerName(simpleNeedle);
        List<String> names = new ArrayList<>();
        List<Integer> distances = new ArrayList<>();
        for (Row row : rows) {
            String dotted = ClassFileReader.toDotted(row.internalName());
            String lower = dotted.toLowerCase(Locale.ROOT);
            String simple = dottedSimpleName(lower);
            int distance = Math.min(editDistance(needle, lower),
                    Math.min(editDistance(simpleNeedle, simple),
                            editDistance(innerNeedle, innerName(simple))));
            if (distance <= MAX_TYPO_DISTANCE) {
                names.add(dotted);
                distances.add(distance);
            }
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.<Integer>comparingInt(distances::get).thenComparing(names::get));
        for (int i = 0; i < order.size() && found.size() < limit; i++) {
            found.add(names.get(order.get(i)));
        }
        return found;
    }

    /**
     * @param dotted a class name in dotted form
     * @return the part after the last {@code .}
     */
    private static String dottedSimpleName(String dotted) {
        return dotted.substring(dotted.lastIndexOf('.') + 1);
    }

    /**
     * @param simple a simple class name ({@code Outer$Inner})
     * @return the name after the last {@code $}, or the name itself
     */
    private static String innerName(String simple) {
        int dollar = simple.lastIndexOf('$');
        return dollar < 0 ? simple : simple.substring(dollar + 1);
    }

    /**
     * Levenshtein edit distance of two names (case not folded - the caller folds).
     *
     * @param left  one name
     * @param right the other name
     * @return the number of insertions, deletions and substitutions
     */
    private static int editDistance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        int[] current = new int[right.length() + 1];
        for (int j = 0; j <= right.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= right.length(); j++) {
                int substitution = previous[j - 1]
                        + (left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j] + 1, current[j - 1] + 1));
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[right.length()];
    }

    /**
     * @return package (internal form, empty for the default package) to number of classes
     */
    public Map<String, Integer> packageCounts() {
        return packageCounts;
    }

    /**
     * Referenced classes and how often they were referenced.
     *
     * <p>
     * Derived from the interned counters, so the map is allocated per call - it is a view for the
     * presentation, not a stored structure.
     * </p>
     *
     * @return internal class name to {@code [occurrences, referencingClasses]}
     */
    public Map<String, int[]> referencedClasses() {
        Map<String, int[]> referenced = new HashMap<>(Math.max(16, names.size()));
        for (int id = 0; id < names.size(); id++) {
            if (nameClasses[id] > 0) {
                referenced.put(names.get(id), new int[] {nameOccurrences[id], nameClasses[id]});
            }
        }
        return referenced;
    }

    /**
     * @return the number of distinct referenced class names (the size of the reference relation's
     *         target side)
     */
    public int referencedNameCount() {
        int count = 0;
        for (int id = 0; id < names.size(); id++) {
            if (nameClasses[id] > 0) {
                count++;
            }
        }
        return count;
    }

    /**
     * @return the number of (class, referenced name) pairs - what the reverse index is built from
     */
    public long referencePairs() {
        return refTargets.size();
    }

    /**
     * @return internal class name to every location it was found at ({@code source#entry})
     */
    public Map<String, List<String>> locations() {
        return locations;
    }

    /**
     * @return string constant to number of classes that use it
     */
    public Map<String, Integer> stringClasses() {
        return stringClasses;
    }

    /**
     * @return true when the distinct-string limit was hit (the string aggregate is a lower bound)
     */
    public boolean stringsTruncated() {
        return stringsTruncated;
    }

    /**
     * The internal names of all scanned classes.
     *
     * <p>
     * A view derived from the interned names, so it is allocated per call: build it once per query
     * and not inside a loop over the references (that would be names x references).
     * </p>
     *
     * @return the internal names of all scanned classes
     */
    public Set<String> seenClasses() {
        Set<String> seen = new HashSet<>(Math.max(16, rows.size() * 2));
        for (int id = 0; id < names.size(); id++) {
            if (classNames[id]) {
                seen.add(names.get(id));
            }
        }
        return seen;
    }

    /**
     * Estimate of the bytes this index retains - the constants are the estimator's, not
     * measurements: rows, interned names, the per-name counters, the aggregates and - when built -
     * the reverse indices. Class bytes are <em>not</em> part of it: none are kept.
     *
     * @return estimated retained bytes
     */
    public long memoryBytesEstimate() {
        long bytes = 0;
        for (Row row : rows) {
            bytes += 96 + length(row.entry()) + length(row.internalName()) + length(row.superName())
                    + 8L * row.interfaces().size();
        }
        for (String name : names) {
            bytes += 48 + length(name);
        }
        for (String source : sources) {
            bytes += 48 + length(source);
        }
        bytes += 24L * names.size();                  // counters, generation marks, class/member flags
        bytes += 8L * refTargets.size();              // per-class reference lists
        bytes += 8L * memberTargetIds.size();         // per-class member reference lists
        bytes += 16L * rows.size();                   // refStarts/refCounts, memberStarts/memberCounts
        bytes += 4L * (refClassIds.length + refOffsets.length);
        bytes += 4L * (memberClassIds.length + memberOffsets.length);
        for (Map.Entry<String, Integer> entry : packageCounts.entrySet()) {
            bytes += 48 + length(entry.getKey());
        }
        for (Map.Entry<String, List<String>> entry : locations.entrySet()) {
            bytes += 48 + length(entry.getKey());
            for (String where : entry.getValue()) {
                bytes += 16 + length(where);
            }
        }
        for (Map.Entry<String, Integer> entry : stringClasses.entrySet()) {
            bytes += 48 + length(entry.getKey());
        }
        if (subtypes != null) {
            bytes += 32L * subtypes.size();
            for (int[] classes : subtypes.values()) {
                bytes += 4L * classes.length;
            }
        }
        return bytes;
    }

    /**
     * @param text a string, may be {@code null}
     * @return its length, 0 for {@code null}
     */
    private static int length(String text) {
        return text == null ? 0 : text.length();
    }

    /**
     * Minimal growable {@code int} list: reference lists and their offsets are stored as primitives,
     * an {@code ArrayList<Integer>} per class would cost more than the data.
     */
    private static final class IntList {

        private int[] values = new int[INITIAL_CAPACITY];
        private int size;

        void add(int value) {
            if (size == values.length) {
                values = Arrays.copyOf(values, values.length * 2);
            }
            values[size++] = value;
        }

        int get(int index) {
            return values[index];
        }

        int size() {
            return size;
        }

        int[] toArray() {
            return Arrays.copyOf(values, size);
        }
    }
}
