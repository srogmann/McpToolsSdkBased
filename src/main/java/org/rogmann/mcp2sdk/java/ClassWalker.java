package org.rogmann.mcp2sdk.java;

import org.rogmann.mcp2sdk.js.JsArchive;
import org.rogmann.mcp2sdk.js.JsFileSystem;
import org.rogmann.mcp2sdk.js.JsUserRuntimeException;
import org.rogmann.mcp2sdk.utils.Globs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Streams the class files of one or more sources: archive paths and {@code #} display paths, class
 * files and byte arrays, descending into embedded archives.
 *
 * <p>
 * Why streaming instead of the central directory: a nested archive never has to be
 * materialized, so an {@code ear -> war -> WEB-INF/lib/*.jar} walk holds no archive bytes in
 * memory and needs no temporary file. The price is that entries are inflated while passing them
 * (a ZIP stream cannot skip compressed data), which for a class scan is the work we want
 * anyway. One instance per level and a bounded nesting depth keep a ZIP bomb from turning into
 * unbounded recursion.
 * </p>
 *
 * <p>
 * The walker knows nothing about the constant pool: every class is handed to a {@link Sink}, and a
 * class that cannot be read (corrupt entry, unknown tag, bad UTF-8) is recorded as a failure with
 * its reason instead of ending the walk. Paths go through {@code JsFileSystem} and {@code JsArchive},
 * so the {@code #} display syntax, the base-directory rules and the message wording are exactly
 * those of the archive module.
 * </p>
 */
final class ClassWalker {

    private static final Logger LOG = LoggerFactory.getLogger(ClassWalker.class);

    /** Buffer size when streaming an archive. */
    private static final int STREAM_BUFFER = 64 * 1024;

    /** Number of failed classes reported before the rest is summarized as a count. */
    private static final int MAX_FAILURES = 20;

    /** Entry suffixes a walk treats as a nested archive. */
    private static final List<String> NESTED_SUFFIXES = List.of(".jar", ".war", ".ear", ".zip");

    /**
     * Settings of a walk (already validated).
     *
     * @param nestedDepth   archive levels to descend into ({@code 0} = no nesting)
     * @param include       entry-name globs a class entry has to match (one of them), empty = no
     *                      filter
     * @param exclude       entry-name globs a class entry must not match (none of them), empty =
     *                      no filter
     * @param needle        lower-case substring of the entry or class name, may be {@code null}
     * @param maxClasses    maximum number of classes to hand to the sink
     * @param maxClassBytes maximum number of class bytes to read
     * @param countAll      true to keep walking (and counting class entries, without reading them)
     *                      after a budget is used up, so the walk can name how many classes are
     *                      present; false to stop at the budget (what a scan wants)
     */
    record Options(int nestedDepth, List<String> include, List<String> exclude, String needle,
            int maxClasses, long maxClassBytes, boolean countAll) {

        Options {
            include = include == null ? List.of() : List.copyOf(include);
            exclude = exclude == null ? List.of() : List.copyOf(exclude);
        }

        /**
         * @param entryName an entry name inside an archive
         * @return true if this entry should be parsed
         */
        boolean accepts(String entryName) {
            if (!Globs.matchesAny(include, entryName)) {
                return false;
            }
            if (!exclude.isEmpty() && Globs.matchesAny(exclude, entryName)) {
                return false;
            }
            if (needle == null) {
                return true;
            }
            if (entryName.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
            return JsJavap.toClassName(entryName).toLowerCase(Locale.ROOT).contains(needle);
        }
    }

    /**
     * Receives one class of a walk.
     */
    interface Sink {

        /**
         * @param archive the archive the class came from (relative path, display path or
         *                {@code <bytes:N>})
         * @param entry   the entry name inside that archive, {@code null} when the source was a
         *                class file itself
         * @param data    the class bytes
         * @return false to stop the walk (the sink is done)
         * @throws ClassFormatException if this class cannot be used
         */
        boolean accept(String archive, String entry, byte[] data) throws ClassFormatException;
    }



    private final Options options;
    private final List<String> walked = new ArrayList<>();
    private final List<Map<String, Object>> failed = new ArrayList<>();
    private final List<String> notes = new ArrayList<>();
    private final Map<String, long[]> archives = new LinkedHashMap<>();
    private int classesSeen;
    private long classBytes;
    private long classEntries;
    private int failures;
    private boolean truncated;
    private boolean stopped;
    private boolean counting;
    private String limitReason;

    /** Class entries an {@code include}/{@code exclude} pattern rejected (an empty result has to say so). */
    private long filteredEntries;

    ClassWalker(Options options) {
        this.options = options;
    }

    /**
     * Walks all sources.
     *
     * @param sources the sources to walk
     * @param sink    receiver of every class
     */
    void walkAll(List<Object> sources, Sink sink) {
        if (sources == null || sources.isEmpty()) {
            throw new IllegalArgumentException("sources must not be empty - expected a path, an"
                    + " archive display path, class bytes or an array of those");
        }
        for (Object source : sources) {
            if (stopped) {
                break;
            }
            if (source == null) {
                throw new IllegalArgumentException("sources must not contain null");
            }
            if (source instanceof String path) {
                walked.add(path);
                walkPath(path, sink);
            } else if (source instanceof byte[] data) {
                walked.add("<bytes:" + data.length + ">");
                walkBytes(data, "<bytes:" + data.length + ">", sink);
            } else {
                throw new IllegalArgumentException("Unsupported source type "
                        + source.getClass().getSimpleName()
                        + " - expected a path (string) or class/archive bytes (Uint8Array)");
            }
        }
    }

    /**
     * Walks one source addressed by a path or display path.
     *
     * @param path the source
     * @param sink receiver of every class
     */
    private void walkPath(String path, Sink sink) {
        try (InputStream raw = open(path)) {
            walkStream(new PushbackInputStream(new BufferedInputStream(raw, STREAM_BUFFER), 8),
                    path, sink);
        } catch (IOException e) {
            throw new JsUserRuntimeException("Failed to read " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Walks one source given as bytes.
     *
     * @param data  the bytes
     * @param label how they are called in messages
     * @param sink  receiver of every class
     */
    private void walkBytes(byte[] data, String label, Sink sink) {
        if (data.length == 0) {
            fail(label, null, "the source is empty");
            return;
        }
        walkStream(new PushbackInputStream(new ByteArrayInputStream(data), 8), label, sink);
    }

    /**
     * Classifies a source stream: a class file, a ZIP archive, or neither.
     *
     * @param in    the source stream (pushback, so the header can be re-read)
     * @param label how the source is called in messages
     * @param sink  receiver of every class
     */
    private void walkStream(PushbackInputStream in, String label, Sink sink) {
        byte[] head = new byte[8];
        int read;
        try {
            read = in.readNBytes(head, 0, head.length);
            if (read > 0) {
                in.unread(head, 0, read);
            }
        } catch (IOException e) {
            fail(label, null, "failed to read the header: " + e.getMessage());
            return;
        }
        byte[] header = new byte[read];
        System.arraycopy(head, 0, header, 0, read);
        if (ClassFileReader.looksLikeClass(header)) {
            addClass(label, null, readBounded(in, label, null), sink);
        } else if (looksLikeZip(header)) {
            walkArchive(in, label, 1, sink);
        } else {
            fail(label, null, "neither a class file (magic 0xCAFEBABE) nor a ZIP archive"
                    + " (local header 'PK\\x03\\x04')");
        }
    }

    /**
     * Walks one archive level.
     *
     * @param in    the archive stream (owned by the caller)
     * @param label the archive as it is called in messages
     * @param level 1 for the outermost archive
     * @param sink  receiver of every class
     */
    private void walkArchive(InputStream in, String label, int level, Sink sink) {
        ZipInputStream zip = new ZipInputStream(in, StandardCharsets.UTF_8);
        try {
            ZipEntry entry;
            while (!stopped && (entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory()) {
                    continue;
                }
                if (name.endsWith(JsJavap.CLASS_SUFFIX)) {
                    if (!options.accepts(name)) {
                        filteredEntries++;
                        continue;
                    }
                    if (counting) {
                        classEntries++;
                        continue; // a budget is used up: count the class, do not read or parse it
                    }
                    if (limitReached()) {
                        if (!options.countAll()) {
                            stopped = true; // the previous behaviour: the walk ends at the budget
                            break;
                        }
                        counting = true;
                        classEntries++;
                        continue;
                    }
                    classEntries++;
                    addClass(label, name, readBounded(zip, label, name), sink);
                } else if (level <= options.nestedDepth() && isNestedArchive(name)) {
                    walkArchive(new NonClosingInputStream(zip),
                            label + JsArchive.ARCHIVE_SEPARATOR + name, level + 1, sink);
                    try {
                        zip.closeEntry(); // drain what the inner reader left over
                    } catch (IOException e) {
                        fail(label, name, "not fully readable: " + e.getMessage());
                        return;
                    }
                }
            }
        } catch (IOException e) {
            fail(label, null, "not a readable ZIP stream: " + e.getMessage());
        } finally {
            // Releases the inflater of this level. A nested level reads through a
            // NonClosingInputStream, so this never closes the parent archive's stream.
            try {
                zip.close();
            } catch (IOException e) {
                LOG.debug("Failed to close an archive stream of {}: {}", label, e.getMessage());
            }
        }
    }

    /**
     * Parses one class through the sink and keeps the counters.
     *
     * @param label the archive the class came from
     * @param entry the entry name, {@code null} for a class-file source
     * @param data  the class bytes ({@code null} when the entry was too large)
     * @param sink  receiver of the class
     */
    private void addClass(String label, String entry, byte[] data, Sink sink) {
        if (data == null) {
            return;
        }
        if (data.length == 0) {
            fail(label, entry, "the entry is empty");
            return;
        }
        classesSeen++;
        classBytes += data.length;
        long[] counters = archives.computeIfAbsent(label, key -> new long[2]);
        counters[0]++;
        counters[1] += data.length;
        try {
            if (!sink.accept(label, entry, data)) {
                stopped = true;
            }
        } catch (ClassFormatException e) {
            fail(label, entry, e.getMessage());
        }
    }

    /**
     * Reads an entry up to the class-file limit.
     *
     * @param in    the stream to read (exactly the current entry)
     * @param label the archive, for the failure message
     * @param entry the entry name, for the failure message
     * @return the bytes, or {@code null} if the entry is larger than the limit
     */
    private byte[] readBounded(InputStream in, String label, String entry) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[STREAM_BUFFER];
        long total = 0;
        try {
            int count;
            while ((count = in.read(buffer)) > 0) {
                total += count;
                if (total > JsJavap.MAX_INPUT_BYTES) {
                    fail(label, entry, "larger than the class-file limit of " + JsJavap.MAX_INPUT_BYTES
                            + " bytes");
                    return null;
                }
                out.write(buffer, 0, count);
            }
        } catch (IOException e) {
            fail(label, entry, "failed to read: " + e.getMessage());
            return null;
        }
        return out.toByteArray();
    }

    /**
     * Checks the class and byte budgets. The first call that finds one used up records why, but
     * does not stop the walk: the caller decides between stopping ({@code countAll=false}) and
     * counting the remaining class entries without reading them ({@code countAll=true}).
     *
     * @return true when a budget is used up
     */
    private boolean limitReached() {
        if (limitReason != null) {
            return true;
        }
        if (classesSeen >= options.maxClasses()) {
            limitReason = "maxClasses=" + options.maxClasses();
        } else if (classBytes >= options.maxClassBytes()) {
            limitReason = "maxClassBytes=" + options.maxClassBytes();
        } else {
            return false;
        }
        truncated = true;
        return true;
    }

    /**
     * Records a class that could not be used (capped, so a corrupt archive cannot flood the
     * result).
     *
     * @param label the archive
     * @param entry the entry, may be {@code null}
     * @param reason the reason, without the source
     */
    private void fail(String label, String entry, String reason) {
        failures++;
        if (failed.size() >= MAX_FAILURES) {
            return;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("source", label);
        row.put("entry", entry);
        row.put("reason", reason);
        failed.add(row);
    }

    /**
     * Adds a note (used for limits and lower bounds).
     *
     * @param message the note
     */
    void note(String message) {
        notes.add(message);
    }

    List<String> walked() {
        return walked;
    }

    List<Map<String, Object>> failed() {
        return failed;
    }

    List<String> notes() {
        List<String> all = new ArrayList<>(notes);
        if (failures > failed.size()) {
            all.add((failures - failed.size()) + " further classes could not be read");
        }
        if (stopped && limitReason != null) {
            all.add("stopped at " + limitReason + " - the result is a lower bound");
        }
        if (classEntries == 0 && filteredEntries > 0) {
            all.add("all " + filteredEntries + " class entries were rejected by the filter"
                    + (options.include().isEmpty() ? "" : " include=" + options.include())
                    + (options.exclude().isEmpty() ? "" : " exclude=" + options.exclude())
                    + ": a pattern is matched against the entry name INSIDE the innermost archive"
                    + " ('com/example/Foo.class', no archive prefix), does not cross '/', '**'"
                    + " does, '?' is one character - and {nested: true} is what reaches the classes"
                    + " of an embedded jar/war/ear");
        }
        return all;
    }

    List<Map<String, Object>> archiveRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : archives.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("source", entry.getKey());
            row.put("classes", entry.getValue()[0]);
            row.put("classBytes", entry.getValue()[1]);
            rows.add(row);
        }
        rows.sort(Comparator.comparing((Map<String, Object> row)
                -> String.valueOf(row.get("source"))));
        return rows;
    }

    int classesSeen() {
        return classesSeen;
    }

    /**
     * @return every class entry the walk found (read into the sink or only counted after a budget
     *         was used up) - the number of classes that are present
     */
    long classEntries() {
        return classEntries;
    }

    long classBytes() {
        return classBytes;
    }

    boolean truncated() {
        return truncated;
    }

    /**
     * @return true when a budget ended the walk early (so a counter is a lower bound); false when
     *         the walk saw every entry and only stopped counting what it read
     */
    boolean stopped() {
        return stopped;
    }

    /**
     * Opens a source: a display path is materialized (its last level has to be in memory to be
     * walked), a plain file is streamed.
     *
     * @param path the source as given
     * @return the stream
     * @throws IOException if the file cannot be opened
     */
    private InputStream open(String path) throws IOException {
        Path file = null;
        try {
            file = JsFileSystem.resolveSafePath(path);
        } catch (JsUserRuntimeException | IllegalArgumentException e) {
            file = null; // not addressable as a project file: maybe a display path
        }
        if (file != null && Files.isDirectory(file)) {
            // A directory exists but is no source: say what scan reads instead of "not found".
            throw new JsUserRuntimeException("Not a file: " + JsFileSystem.toRelative(file)
                    + " is a directory. javap.scan reads class files and archives (.jar/.war"
                    + "/.ear), not directories - pass one of those, or list the directory with"
                    + " fs.readdir and pass the files (or a jar built from them).");
        }
        if (file != null && Files.isRegularFile(file)) {
            return Files.newInputStream(file);
        }
        if (path.contains(JsArchive.ARCHIVE_SEPARATOR)) {
            return new ByteArrayInputStream(JsArchive.entryBytes(path));
        }
        throw new JsUserRuntimeException("Source file not found: "
                + (file != null ? JsFileSystem.toRelative(file) : path));
    }

    /**
     * @param name an entry name
     * @return true if the name looks like an embedded archive
     */
    private static boolean isNestedArchive(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String suffix : NESTED_SUFFIXES) {
            if (lower.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param header the first bytes of a source
     * @return true if the local header of a ZIP entry ({@code PK\x03\x04}) starts there
     */
    private static boolean looksLikeZip(byte[] header) {
        return header.length >= 4 && header[0] == 'P' && header[1] == 'K'
                && header[2] == 0x03 && header[3] == 0x04;
    }

    /**
     * A stream wrapper that ignores {@code close()}, so a nested {@link ZipInputStream} can be
     * closed (releasing its inflater) without closing the parent entry stream it reads from.
     */
    private static final class NonClosingInputStream extends FilterInputStream {

        NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() throws IOException {
            // The parent archive owns the stream.
        }
    }
}
