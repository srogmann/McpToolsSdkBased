package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The code index of an artifact: the method table of every class and the call sites of their
 * bodies, in compact primitive tables.
 *
 * <p>
 * It is the second kind of index in the shared {@link JavapCache} ({@code level: "code"},
 * {@link CodeIndexBuild}) and answers the questions a class index cannot: which method a call
 * reaches at all (dispatch over the hierarchy) and, in a later step, which method calls which. The
 * class-level facts - packages, duplicates, references, the subtype index - stay in the
 * {@link ClassIndex} that is filled by the same walk, so one walk serves both views.
 * </p>
 *
 * <p>
 * Nothing is kept per method as an object: a method is a slice of parallel {@code int} arrays, a
 * call site one row of five of them, and every name is interned once ({@link #textId(String)}).
 * Measured on this project's fat jar (47,806 classes, 373,266 methods with a body, 1,336,949 call
 * sites) the estimate of {@link #memoryBytesEstimate()} is of the order of the class index itself,
 * which is what makes a code index affordable next to the class rows.
 * </p>
 *
 * <p>
 * What the index holds is what the bytecode <em>says</em>: the declared target of an {@code invoke}
 * instruction and, for an {@code invokedynamic} whose bootstrap is a lambda recipe, the synthetic
 * body behind it. Which implementation a virtual call reaches is computed from these tables by the
 * caller (the {@code javaxref} module does it in {@code targetsOf}); the index only guarantees that
 * the facts are there and correct.
 * </p>
 */
public final class CodeIndex {

    /** Ordinals of {@link InvokeKind}, so that a site can store its kind as a number. */
    private static final InvokeKind[] KINDS = InvokeKind.values();

    /** Ordinals of {@link JavaOpcode}, for the same reason. */
    private static final JavaOpcode[] OPCODES = JavaOpcode.values();

    /** Initial capacity of the growable tables. */
    private static final int INITIAL_CAPACITY = 256;

    /** One call site, as the index reports it. */
    public record Site(int offset, InvokeKind kind, JavaOpcode opcode, String owner, String name,
            String descriptor, int line, String lambda) {
    }

    /** Interned texts: name to id. */
    private final Map<String, Integer> textIds = new HashMap<>();

    /** Interned texts: id to the canonical instance. */
    private final List<String> texts = new ArrayList<>();

    /** Internal name of the class of each class id, in walk order. */
    private final List<String> classNames = new ArrayList<>();

    /** Per class: id of its first method (methods of a class are contiguous). */
    private final IntArray methodStart = new IntArray();

    /** Per class: number of its methods. */
    private final IntArray methodsPerClass = new IntArray();

    /** Per method: the class it belongs to. */
    private final IntArray methodClass = new IntArray();

    /** Per method: interned {@code name+descriptor}. */
    private final IntArray methodSignature = new IntArray();

    /** Per method: its {@code access_flags}. */
    private final IntArray methodAccess = new IntArray();

    /** Per method: {@code code_length}, 0 without a body. */
    private final IntArray methodCodeLength = new IntArray();

    /** Per method: id of its first call site. */
    private final IntArray methodSiteStart = new IntArray();

    /** Per method: number of its call sites. */
    private final IntArray methodSiteCount = new IntArray();

    /** Per site: the bytecode offset (as {@code javap} prints it). */
    private final IntArray siteOffset = new IntArray();

    /** Per site: {@code kind ordinal << 16 | opcode ordinal}. */
    private final IntArray siteKindOpcode = new IntArray();

    /** Per site: interned owner name, -1 for an {@code invokedynamic} (it has no owner). */
    private final IntArray siteOwner = new IntArray();

    /** Per site: interned {@code name+descriptor} of the declared target. */
    private final IntArray siteSignature = new IntArray();

    /** Per site: source line from the {@code LineNumberTable}, -1 when unknown. */
    private final IntArray siteLine = new IntArray();

    /** Site ids of the resolved {@code invokedynamic} sites, ascending (binary-searched). */
    private final IntArray lambdaSites = new IntArray();

    /** Per entry of {@link #lambdaSites}: interned {@code owner#name+descriptor} of the body. */
    private final IntArray lambdaTargets = new IntArray();

    /** Per class: id of its first annotation in {@link #annotationIds}. */
    private final IntArray classAnnotationStart = new IntArray();

    /** Per class: number of its annotations. */
    private final IntArray classAnnotationCount = new IntArray();

    /** Per method: id of its first annotation in {@link #annotationIds}. */
    private final IntArray methodAnnotationStart = new IntArray();

    /** Per method: number of its annotations. */
    private final IntArray methodAnnotationCount = new IntArray();

    /** Interned internal names of the annotation types on classes and methods. */
    private final IntArray annotationIds = new IntArray();

    /** Internal names of the classes an instruction allocates ({@code new}), deduplicated. */
    private final Set<String> instantiatedNames = new HashSet<>();

    /** Allocations of the class currently being added (merged when its slice is complete). */
    private final Set<String> pendingAllocations = new HashSet<>();

    /** Class id of the class currently being added, -1 when none ({@link #rollbackLast()}). */
    private int markClassId = -1;

    /** Size of the method tables before the class currently being added. */
    private int markMethod;

    /** Size of the site tables before the class currently being added. */
    private int markSite;

    /** Size of the lambda tables before the class currently being added. */
    private int markLambda;

    /** Instruction counter before the class currently being added. */
    private long markInstructions;

    /** {@code invokedynamic} counter before the class currently being added. */
    private long markIndySites;

    /** Resolved-lambda counter before the class currently being added. */
    private long markIndyResolved;

    /** Methods-with-code counter before the class currently being added. */
    private int markMethodsWithCode;

    /** Size of the annotation tables before the class currently being added. */
    private int markAnnotation;

    /** Counter of annotated classes before the class currently being added. */
    private int markAnnotatedClasses;

    /** Counter of annotated methods before the class currently being added. */
    private int markAnnotatedMethods;

    /** Instructions walked over all method bodies. */
    private long instructions;

    /** {@code invokedynamic} sites seen. */
    private long indySites;

    /** {@code invokedynamic} sites whose bootstrap resolved to a lambda body. */
    private long indyResolved;

    /** Methods with a {@code Code} attribute. */
    private int methodsWithCode;

    /** Classes that carry at least one annotation. */
    private int annotatedClasses;

    /** Methods that carry at least one annotation. */
    private int annotatedMethods;

    /** Per class id: true when the bytecode of the index allocates it ({@code new}). */
    private boolean[] instantiated = new boolean[0];

    /** Distinct allocated class names. */
    private int instantiatedTypes;

    /** Allocated class names the index does not contain. */
    private int instantiatedOutsideIndex;

    /** True once {@link #finish(ClassIndex)} has run. */
    private boolean finished;

    /** True when the walk stopped at a class budget: this index is a lower bound. */
    private boolean classesCapped;

    /**
     * Adds one parsed class: its method table and the call sites of every body.
     *
     * <p>
     * The class id is the position in the walk, i.e. exactly the class id of the
     * {@link ClassIndex} that the same walk fills - {@link #finish(ClassIndex)} checks that instead
     * of trusting it. A class whose body cannot be walked leaves nothing behind
     * ({@link #rollbackLast()}): a half-filled slice would shift the class ids of every following
     * class and answer with the wrong method.
     * </p>
     *
     * @param internalName internal name of the class ({@code com/example/Foo})
     * @param code         the method table of the class
     * @param data         the class bytes the method bodies are read from
     * @return the class id
     * @throws ClassFormatException if a method body is broken
     * @throws IllegalStateException if the index has already been finished
     */
    public int add(String internalName, ClassCode code, byte[] data) throws ClassFormatException {
        if (finished) {
            throw new IllegalStateException("This code index is finished - a class added now would"
                    + " be invisible to every table built by finish().");
        }
        int classId = classNames.size();
        markClassId = classId;
        markMethod = methodClass.size();
        markSite = siteOffset.size();
        markLambda = lambdaSites.size();
        markInstructions = instructions;
        markIndySites = indySites;
        markIndyResolved = indyResolved;
        markMethodsWithCode = methodsWithCode;
        markAnnotation = annotationIds.size();
        markAnnotatedClasses = annotatedClasses;
        markAnnotatedMethods = annotatedMethods;
        classNames.add(internalName);
        methodStart.add(methodClass.size());
        int classAnnotations = addAnnotations(code.annotations());
        classAnnotationStart.add(annotationIds.size() - classAnnotations);
        classAnnotationCount.add(classAnnotations);
        if (classAnnotations > 0) {
            annotatedClasses++;
        }
        try {
            int count = 0;
            for (MethodCode method : code.methods()) {
                int methodId = methodClass.size();
                methodClass.add(classId);
                methodSignature.add(textId(method.signature()));
                methodAccess.add(method.accessFlags());
                methodCodeLength.add(method.codeLength());
                methodSiteStart.add(siteOffset.size());
                int annotations = addAnnotations(method.annotations());
                methodAnnotationStart.add(annotationIds.size() - annotations);
                methodAnnotationCount.add(annotations);
                if (annotations > 0) {
                    annotatedMethods++;
                }
                if (method.hasCode()) {
                    methodsWithCode++;
                    instructions += CodeScanner.scan(data, code, method, this::addSite,
                            this::addAllocation);
                }
                methodSiteCount.add(siteOffset.size() - methodSiteStart.get(methodId));
                count++;
            }
            methodsPerClass.add(count);
            instantiatedNames.addAll(pendingAllocations);
            return classId;
        } catch (ClassFormatException | RuntimeException e) {
            rollbackLast();
            throw e;
        } finally {
            pendingAllocations.clear();
        }
    }

    /**
     * Removes the last added class again, so that a walk can refuse a class without leaving a
     * half-filled slice behind.
     *
     * <p>
     * Called when the class index of the same walk refused the class after its bodies were scanned:
     * both halves have to hold the same classes in the same order, and a class the class index does
     * not have must not be in the method tables either.
     * </p>
     *
     * @throws IllegalStateException if no class was added
     */
    void rollbackLast() {
        if (classNames.isEmpty() || markClassId != classNames.size() - 1) {
            throw new IllegalStateException("No class of this code index can be rolled back.");
        }
        truncateTo(markMethod, methodClass, methodSignature, methodAccess, methodCodeLength,
                methodSiteStart, methodSiteCount, methodAnnotationStart, methodAnnotationCount);
        truncateTo(markSite, siteOffset, siteKindOpcode, siteOwner, siteSignature, siteLine);
        truncateTo(markLambda, lambdaSites, lambdaTargets);
        truncateTo(markAnnotation, annotationIds);
        methodStart.truncate(classNames.size() - 1);
        methodsPerClass.truncate(classNames.size() - 1);
        classAnnotationStart.truncate(classNames.size() - 1);
        classAnnotationCount.truncate(classNames.size() - 1);
        classNames.remove(classNames.size() - 1);
        instructions = markInstructions;
        indySites = markIndySites;
        indyResolved = markIndyResolved;
        methodsWithCode = markMethodsWithCode;
        annotatedClasses = markAnnotatedClasses;
        annotatedMethods = markAnnotatedMethods;
        markClassId = -1;
    }

    /**
     * Truncates each table to a size - the way a refused class is taken out again.
     *
     * @param size   the size to restore
     * @param tables the tables to truncate
     */
    private static void truncateTo(int size, IntArray... tables) {
        for (IntArray table : tables) {
            table.truncate(size);
        }
    }

    /**
     * Interns a text and returns its id.
     *
     * @param text the text (a class name, a signature, a lambda target)
     * @return its id, usable with {@link #text(int)}
     */
    private int textId(String text) {
        Integer known = textIds.get(text);
        if (known != null) {
            return known;
        }
        int id = texts.size();
        texts.add(text);
        textIds.put(text, id);
        return id;
    }

    /**
     * @param id an interned text id
     * @return the canonical instance
     */
    public String text(int id) {
        return texts.get(id);
    }

    /**
     * @return the number of interned texts (class names, signatures, lambda targets)
     */
    public int textCount() {
        return texts.size();
    }

    /**
     * Receives one call site of a body.
     *
     * @param site the site, in bytecode order
     */
    private void addSite(InvokeSite site) {
        int siteId = siteOffset.size();
        siteOffset.add(site.offset());
        siteKindOpcode.add((site.kind().ordinal() << 16) | site.opcode().ordinal());
        String owner = site.target().owner();
        siteOwner.add(owner == null ? -1 : textId(owner));
        siteSignature.add(textId(site.target().name() + site.target().descriptor()));
        siteLine.add(site.line());
        if (site.opcode() == JavaOpcode.INVOKEDYNAMIC) {
            indySites++;
            MemberSpec lambda = site.lambdaTarget();
            if (lambda != null) {
                indyResolved++;
                lambdaSites.add(siteId);
                lambdaTargets.add(textId(lambda.owner() + "#" + lambda.name()
                        + lambda.descriptor()));
            }
        }
    }

    /**
     * Records an allocation of a body.
     *
     * @param typeName internal name of the class the instruction allocates
     */
    private void addAllocation(String typeName) {
        pendingAllocations.add(typeName);
    }

    /**
     * Builds the derived tables and compacts the growable ones.
     *
     * <p>
     * The class ids of this index and of the class index built by the same walk have to be the
     * same, because both are addressed by them: this method checks that instead of assuming it, so
     * a walk that ever fills the two in another order fails loudly instead of answering with the
     * wrong class.
     * </p>
     *
     * @param classes the class index of the same walk
     * @return this index
     * @throws IllegalStateException if the two indexes were not filled by the same walk
     */
    public CodeIndex finish(ClassIndex classes) {
        if (finished) {
            return this;
        }
        finished = true;
        int classCount = classNames.size();
        if (classes.size() != classCount) {
            throw new IllegalStateException("The code index holds " + classCount + " classes, the"
                    + " class index " + classes.size() + " - they have to come from one walk.");
        }
        for (int classId = 0; classId < classCount; classId++) {
            if (!classes.row(classId).internalName().equals(classNames.get(classId))) {
                throw new IllegalStateException("class id " + classId + " is "
                        + classNames.get(classId) + " in the code index but "
                        + classes.row(classId).internalName() + " in the class index - the two"
                        + " indexes have to be filled in the same order.");
            }
        }
        instantiatedTypes = instantiatedNames.size();
        boolean[] flags = new boolean[classCount];
        Set<String> matched = new HashSet<>();
        for (int classId = 0; classId < classCount; classId++) {
            String name = classNames.get(classId);
            if (instantiatedNames.contains(name)) {
                flags[classId] = true;
                matched.add(name);
            }
        }
        instantiatedOutsideIndex = instantiatedNames.size() - matched.size();
        instantiated = flags;
        instantiatedNames.clear();

        compact(methodStart, methodsPerClass, methodClass, methodSignature, methodAccess,
                methodCodeLength, methodSiteStart, methodSiteCount, siteOffset, siteKindOpcode,
                siteOwner, siteSignature, siteLine, lambdaSites, lambdaTargets,
                classAnnotationStart, classAnnotationCount, methodAnnotationStart,
                methodAnnotationCount, annotationIds);
        return this;
    }

    /**
     * Compacts the given tables to their exact size.
     *
     * @param tables the growable tables of this index
     */
    private static void compact(IntArray... tables) {
        for (IntArray table : tables) {
            table.compact();
        }
    }

    /**
     * @return the number of indexed classes
     */
    public int classCount() {
        return classNames.size();
    }

    /**
     * @param classId a class id (the position in the walk, as in {@link ClassIndex})
     * @return the internal name of that class
     */
    public String className(int classId) {
        return classNames.get(classId);
    }

    /**
     * @return the number of methods over all classes
     */
    public int methodCount() {
        return methodClass.size();
    }

    /**
     * @param classId a class id
     * @return the number of methods the class declares
     */
    public int methodCount(int classId) {
        return methodsPerClass.get(classId);
    }

    /**
     * @param classId a class id
     * @param index   position inside the class's method table
     * @return the method id
     */
    public int methodId(int classId, int index) {
        return methodStart.get(classId) + index;
    }

    /**
     * @param methodId a method id
     * @return the class that declares the method
     */
    public int methodClassId(int methodId) {
        return methodClass.get(methodId);
    }

    /**
     * @param methodId a method id
     * @return {@code name+descriptor}
     */
    public String methodSignature(int methodId) {
        return texts.get(methodSignature.get(methodId));
    }

    /**
     * @param methodId a method id
     * @return the method's name
     */
    public String methodName(int methodId) {
        String signature = methodSignature(methodId);
        int parenthesis = signature.indexOf('(');
        return parenthesis < 0 ? signature : signature.substring(0, parenthesis);
    }

    /**
     * @param methodId a method id
     * @return the method's descriptor
     */
    public String methodDescriptor(int methodId) {
        String signature = methodSignature(methodId);
        int parenthesis = signature.indexOf('(');
        return parenthesis < 0 ? "" : signature.substring(parenthesis);
    }

    /**
     * @param methodId a method id
     * @return the method's {@code access_flags}
     */
    public int methodAccessFlags(int methodId) {
        return methodAccess.get(methodId);
    }

    /**
     * @param methodId a method id
     * @return {@code code_length}, 0 for a method without a body
     */
    public int methodCodeLength(int methodId) {
        return methodCodeLength.get(methodId);
    }

    /**
     * @param methodId a method id
     * @return true when the method has a {@code Code} attribute
     */
    public boolean methodHasCode(int methodId) {
        return methodCodeLength.get(methodId) > 0;
    }

    /**
     * The annotation types of a class, in class-file attribute order.
     *
     * <p>
     * Both retentions are read ({@code RuntimeVisibleAnnotations} and
     * {@code RuntimeInvisibleAnnotations}): the analysis reads the file, never a loaded class, so a
     * CLASS-retained annotation is as visible here as a RUNTIME-retained one. Reported are the type
     * names only - the values (and the annotation types nested inside them) are not kept.
     * </p>
     *
     * @param classId a class id
     * @return the internal names of the annotation types, empty when the class carries none
     */
    public List<String> classAnnotations(int classId) {
        return annotationNames(classAnnotationStart, classAnnotationCount, classId);
    }

    /**
     * The annotation types of a method, in class-file attribute order.
     *
     * @param methodId a method id
     * @return the internal names of the annotation types, empty when the method carries none
     */
    public List<String> methodAnnotations(int methodId) {
        return annotationNames(methodAnnotationStart, methodAnnotationCount, methodId);
    }

    /**
     * @return the number of annotation entries (on classes and on methods) in this index
     */
    public long annotations() {
        return annotationIds.size();
    }

    /**
     * @return the number of classes that carry at least one annotation
     */
    public int annotatedClasses() {
        return annotatedClasses;
    }

    /**
     * @return the number of methods that carry at least one annotation
     */
    public int annotatedMethods() {
        return annotatedMethods;
    }

    /**
     * @param start the table of the slice starts
     * @param count the table of the slice lengths
     * @param id    the class or method id
     * @return the annotation names of that slice
     */
    private List<String> annotationNames(IntArray start, IntArray count, int id) {
        int size = count.get(id);
        if (size == 0) {
            return List.of();
        }
        int first = start.get(id);
        List<String> names = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            names.add(texts.get(annotationIds.get(first + index)));
        }
        return List.copyOf(names);
    }

    /**
     * Records the annotation types of one class or method.
     *
     * @param names the internal names, in class-file order
     * @return how many entries were added
     */
    private int addAnnotations(List<String> names) {
        for (String name : names) {
            annotationIds.add(textId(name));
        }
        return names.size();
    }

    /**
     * Finds a declaration of one signature in a class's own method table.
     *
     * @param classId   a class id
     * @param signature {@code name+descriptor}
     * @return the method id, or -1 when the class does not declare that signature
     */
    public int findMethod(int classId, String signature) {
        Integer wanted = textIds.get(signature);
        if (wanted == null) {
            return -1;
        }
        int start = methodStart.get(classId);
        int end = start + methodsPerClass.get(classId);
        for (int methodId = start; methodId < end; methodId++) {
            if (methodSignature.get(methodId) == wanted) {
                return methodId;
            }
        }
        return -1;
    }

    /**
     * @param methodId a method id
     * @return the number of call sites in that method
     */
    public int siteCount(int methodId) {
        return methodSiteCount.get(methodId);
    }

    /**
     * Receives one site that names a given signature, together with the method it stands in.
     */
    @FunctionalInterface
    public interface SiteRefSink {

        /**
         * @param methodId  the method whose body holds the site
         * @param siteIndex the site's position inside that method's site list
         */
        void accept(int methodId, int siteIndex);
    }

    /**
     * Calls the sink for every site whose declared signature is {@code signature}.
     *
     * <p>
     * This is the reverse question's pre-filter: a call site can only reach a declaration of the
     * signature it names, so one scan over the interned signature table (an {@code int} comparison
     * per site) narrows a whole artifact to the few sites worth resolving. Nothing is resolved here -
     * the caller decides what a site reaches.
     * </p>
     *
     * @param signature {@code name+descriptor}
     * @param sink      receiver of every matching site
     * @return how many sites were reported (0 when the index does not know the signature)
     */
    public int eachSiteWithSignature(String signature, SiteRefSink sink) {
        Integer wanted = textIds.get(signature);
        if (wanted == null) {
            return 0;
        }
        int visited = 0;
        int count = siteSignature.size();
        for (int siteId = 0; siteId < count; siteId++) {
            if (siteSignature.get(siteId) == wanted) {
                int methodId = methodOfSite(siteId);
                sink.accept(methodId, siteId - methodSiteStart.get(methodId));
                visited++;
            }
        }
        return visited;
    }

    /**
     * Receives one resolved {@code invokedynamic} site.
     */
    @FunctionalInterface
    public interface LambdaSink {

        /**
         * @param methodId  the method whose body holds the site
         * @param siteIndex the site's position inside that method's site list
         * @param lambda    the lambda body the site calls ({@code owner#name+descriptor})
         */
        void accept(int methodId, int siteIndex, String lambda);
    }

    /**
     * Calls the sink for every {@code invokedynamic} site resolved to a lambda body.
     *
     * <p>
     * A lambda body has no ordinary call site of its own: what creates it is the
     * {@code invokedynamic} in the method that builds the lambda. So "who calls this body" is only
     * answerable over this table - the signature scan cannot see an indy, whose declared signature
     * is the factory's.
     * </p>
     *
     * @param sink receiver of every resolved lambda site
     * @return how many sites were reported
     */
    public int eachLambdaSite(LambdaSink sink) {
        int count = lambdaSites.size();
        for (int position = 0; position < count; position++) {
            int siteId = lambdaSites.get(position);
            int methodId = methodOfSite(siteId);
            sink.accept(methodId, siteId - methodSiteStart.get(methodId),
                    texts.get(lambdaTargets.get(position)));
        }
        return count;
    }

    /**
     * @param siteId a site id
     * @return the method whose body holds that site (site ids are allocated in method order)
     */
    private int methodOfSite(int siteId) {
        int low = 0;
        int high = methodCount() - 1;
        int found = 0;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (methodSiteStart.get(middle) <= siteId) {
                found = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return found;
    }

    /**
     * @param methodId a method id
     * @return the method's call sites, in bytecode order
     */
    public List<Site> sites(int methodId) {
        int count = siteCount(methodId);
        List<Site> sites = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            sites.add(site(methodId, index));
        }
        return sites;
    }

    /**
     * @param methodId a method id
     * @param index    position inside the method's site list
     * @return the site
     */
    public Site site(int methodId, int index) {
        int siteId = methodSiteStart.get(methodId) + index;
        int packed = siteKindOpcode.get(siteId);
        int ownerId = siteOwner.get(siteId);
        String signature = texts.get(siteSignature.get(siteId));
        int parenthesis = signature.indexOf('(');
        if (parenthesis < 0) {
            parenthesis = signature.length();
        }
        return new Site(siteOffset.get(siteId), KINDS[packed >>> 16], OPCODES[packed & 0xFFFF],
                ownerId < 0 ? null : texts.get(ownerId), signature.substring(0, parenthesis),
                signature.substring(parenthesis), siteLine.get(siteId), lambdaTarget(siteId));
    }

    /**
     * @param siteId a site id
     * @return the lambda body the site calls ({@code owner#name+descriptor}), or {@code null}
     */
    private String lambdaTarget(int siteId) {
        int low = 0;
        int high = lambdaSites.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            int candidate = lambdaSites.get(middle);
            if (candidate == siteId) {
                return texts.get(lambdaTargets.get(middle));
            }
            if (candidate < siteId) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return null;
    }

    /**
     * @return the number of instructions walked over all bodies
     */
    public long instructionCount() {
        return instructions;
    }

    /**
     * @return the number of call sites over all bodies
     */
    public long siteCount() {
        return siteOffset.size();
    }

    /**
     * @return the number of {@code invokedynamic} sites
     */
    public long indySites() {
        return indySites;
    }

    /**
     * @return the number of {@code invokedynamic} sites resolved to a lambda body
     */
    public long indyResolved() {
        return indyResolved;
    }

    /**
     * @return the number of {@code invokedynamic} sites without a known recipe
     */
    public long indyUnresolved() {
        return indySites - indyResolved;
    }

    /**
     * @return the number of methods with a body
     */
    public int methodsWithCode() {
        return methodsWithCode;
    }

    /**
     * @return the number of methods without a body ({@code abstract}, {@code native})
     */
    public int methodsWithoutCode() {
        return methodCount() - methodsWithCode;
    }

    /**
     * @param classId a class id
     * @return true when the bytecode of this index allocates that class ({@code new})
     */
    public boolean isInstantiated(int classId) {
        return classId >= 0 && classId < instantiated.length && instantiated[classId];
    }

    /**
     * @return the number of classes of this index that are instantiated
     */
    public int instantiatedClasses() {
        int count = 0;
        for (boolean flag : instantiated) {
            if (flag) {
                count++;
            }
        }
        return count;
    }

    /**
     * @return the number of distinct class names the bytecode allocates
     */
    public int instantiatedTypes() {
        return instantiatedTypes;
    }

    /**
     * @return how many of the allocated class names are not in the index (the JDK, another jar)
     */
    public int instantiatedOutsideIndex() {
        return instantiatedOutsideIndex;
    }

    /**
     * Marks the index as a lower bound (the walk stopped at {@code maxClasses} or
     * {@code maxClassBytes}). Every answer read from it says so: a {@code found: false} from a
     * capped index is no proof that the method is unreachable.
     *
     * @param capped true when a class budget ended the walk
     */
    void markClassesCapped(boolean capped) {
        this.classesCapped = capped;
    }

    /**
     * @return true when the walk stopped at a class budget, so this index is a lower bound
     */
    public boolean classesCapped() {
        return classesCapped;
    }

    /**
     * Estimate of the bytes this index retains - the constants are the estimator's, not
     * measurements: primitive tables, interned texts and the per-class flags. Class bytes are not
     * kept.
     *
     * @return estimated retained bytes
     */
    public long memoryBytesEstimate() {
        long bytes = 0;
        for (String text : texts) {
            bytes += 48L + text.length();
        }
        for (String name : classNames) {
            bytes += 16L; // reference only, the name itself is interned
        }
        bytes += 4L * methodClass.size();
        bytes += 4L * methodSignature.size();
        bytes += 4L * methodAccess.size();
        bytes += 4L * methodCodeLength.size();
        bytes += 4L * methodSiteStart.size();
        bytes += 4L * methodSiteCount.size();
        bytes += 8L * (methodStart.size() + methodsPerClass.size());
        bytes += 4L * siteOffset.size();
        bytes += 4L * siteKindOpcode.size();
        bytes += 4L * siteOwner.size();
        bytes += 4L * siteSignature.size();
        bytes += 4L * siteLine.size();
        bytes += 8L * lambdaSites.size();
        bytes += 4L * annotationIds.size();
        bytes += 4L * (classAnnotationStart.size() + classAnnotationCount.size());
        bytes += 4L * (methodAnnotationStart.size() + methodAnnotationCount.size());
        bytes += instantiated.length;
        return bytes;
    }

    /**
     * Minimal growable {@code int} array: every per-method and per-site table is one, so the tables
     * cost the data and not an object per entry.
     */
    private static final class IntArray {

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

        void compact() {
            if (values.length != size) {
                values = Arrays.copyOf(values, size);
            }
        }

        /**
         * Drops the entries above a size (the way a refused class is taken out again).
         *
         * @param newSize the size to restore
         * @throws IllegalArgumentException if the size is not one this table had
         */
        void truncate(int newSize) {
            if (newSize < 0 || newSize > size) {
                throw new IllegalArgumentException("Cannot truncate a table of " + size
                        + " entries to " + newSize + ".");
            }
            size = newSize;
        }
    }
}
