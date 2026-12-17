package org.rogmann.mcp2sdk.java;

import java.util.List;
import java.util.Map;

/**
 * One built class index together with what the walk found on the way - the payload the cache keeps
 * and the data {@code javap.open} reports.
 *
 * <p>
 * It holds no class bytes (see {@link ClassIndex}), so it is what a cache can keep; the maps and
 * lists are the walker's result rows, exactly as {@code javap.scan} returns them.
 * </p>
 *
 * @param index        the classes, their aggregates and (on request) the reverse indices
 * @param sources      the sources as they were walked
 * @param archives     one row per archive level ({@code source}, {@code classes}, {@code classBytes})
 * @param failed       classes that could not be read ({@code source}, {@code entry}, {@code reason})
 * @param notes        limit and lower-bound notes of the walk
 * @param truncated    true when a budget was hit
 * @param totalKnown   true when {@code classEntries} is the exact number of classes present
 * @param strings      true when string constants were collected
 * @param classEntries every class entry the walk saw, read or only counted
 * @param classBytes   the class bytes that were read (a lower bound when classes were only counted)
 * @param walkMillis   how long the walk took
 * @param memoryBytes  estimated retained bytes of the index
 */
record ClassIndexBuild(ClassIndex index, List<String> sources, List<Map<String, Object>> archives,
        List<Map<String, Object>> failed, List<String> notes, boolean truncated,
        boolean totalKnown, boolean strings, long classEntries, long classBytes, long walkMillis,
        long memoryBytes) implements JavapCache.Payload {

    /**
     * {@inheritDoc}
     *
     * @return {@code "classes"}
     */
    @Override
    public String level() {
        return "classes";
    }
}
