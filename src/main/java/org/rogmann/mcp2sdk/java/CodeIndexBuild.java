package org.rogmann.mcp2sdk.java;

import java.util.List;
import java.util.Map;

/**
 * One built code index together with the walk that produced it - the payload the cache keeps under
 * {@code level: "code"}.
 *
 * <p>
 * It holds both halves of the same walk: the {@link ClassIndex} (rows, aggregates, the subtype
 * index) and the {@link CodeIndex} (method tables, call sites, allocations). That is what makes
 * "one walk, two views" work: {@code javap.rows}, {@code javap.hierarchy} and
 * {@code javap.references} answer on a code handle as they do on a class handle, while the
 * {@code javaxref} namespace asks the method tables of the same handle.
 * </p>
 *
 * <p>
 * It keeps no class bytes (see {@link ClassIndex} and {@link CodeIndex}), so it is what a cache can
 * retain; a class can be re-read from its source only when the source is a path (a byte source
 * cannot, and the error says so).
 * </p>
 */
public final class CodeIndexBuild implements JavapCache.Payload {

    /** The class-level half of the walk. */
    private final ClassIndexBuild classes;

    /** The code-level half of the walk. */
    private final CodeIndex code;

    /**
     * @param classes the class-level half
     * @param code    the code-level half, finished against {@code classes.index()}
     */
    CodeIndexBuild(ClassIndexBuild classes, CodeIndex code) {
        this.classes = classes;
        this.code = code;
    }

    /**
     * @return the method tables and call sites of the artifact
     */
    public CodeIndex code() {
        return code;
    }

    /**
     * @return the class rows of the artifact (the hierarchy this index was built with)
     */
    public ClassIndex index() {
        return classes.index();
    }

    /**
     * @return the sources as they were walked
     */
    public List<String> sources() {
        return classes.sources();
    }

    /**
     * @return one row per archive level that contributed a class
     */
    public List<Map<String, Object>> archives() {
        return classes.archives();
    }

    /**
     * @return the classes that could not be read, with their reason
     */
    public List<Map<String, Object>> failed() {
        return classes.failed();
    }

    /**
     * @return the limit and lower-bound notes of the walk
     */
    public List<String> notes() {
        return classes.notes();
    }

    /**
     * @return true when a budget of the walk was hit (every answer is a lower bound then)
     */
    public boolean truncated() {
        return classes.truncated();
    }

    /**
     * @return true when the class count of the walk is exact
     */
    public boolean totalKnown() {
        return classes.totalKnown();
    }

    /**
     * @return how many class entries the walk saw
     */
    public long classEntries() {
        return classes.classEntries();
    }

    /**
     * @return the class bytes the walk read
     */
    public long classBytes() {
        return classes.classBytes();
    }

    /**
     * @return how long the walk took, in milliseconds
     */
    public long walkMillis() {
        return classes.walkMillis();
    }

    /**
     * @return true when string constants were collected for the class view
     */
    public boolean strings() {
        return classes.strings();
    }

    /**
     * @return the class-level half, for the {@code javap} views of a code handle
     */
    ClassIndexBuild classBuild() {
        return classes;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code "code"}
     */
    @Override
    public String level() {
        return "code";
    }

    /**
     * {@inheritDoc}
     *
     * @return the class rows plus the method and site tables
     */
    @Override
    public long memoryBytes() {
        return classes.memoryBytes() + code.memoryBytesEstimate();
    }
}
