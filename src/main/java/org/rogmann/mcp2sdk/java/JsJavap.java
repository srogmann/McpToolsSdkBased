package org.rogmann.mcp2sdk.java;

import org.rogmann.mcp2sdk.js.JsArchive;
import org.rogmann.mcp2sdk.js.JsFileSystem;
import org.rogmann.mcp2sdk.js.JsUserRuntimeException;
import org.rogmann.mcp2sdk.utils.Globs;
import org.rogmann.mcp2sdk.watch.FileChangeWatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Java class files for JavaScript: disassembly through the {@code javap} tool of the JDK, and a
 * constant-pool reader of its own that needs no external tool.
 *
 * <p>The supplied source is either a file path relative to the project base directory, a raw
 * byte array (e.g. an entry extracted with {@code archive}) or an archive display path that walks
 * into embedded archives ({@code app.ear#admin.war#WEB-INF/lib/x.jar#com/example/Util.class}).
 * For byte arrays and display paths an intermediate {@code .class} file (output name stem) is
 * created next to the output file and kept on success, so the disassembly stays re-runnable and
 * diffable - and so that a nested archive never has to be unpacked by hand.</p>
 *
 * <h3>Commands</h3>
 * <ul>
 *   <li>{@code bytecode} (default): {@code javap -c -p -constants} — full bytecode including
 *       private members and constant values.</li>
 *   <li>{@code structure}: {@code javap -protected} — the public/protected API surface
 *       (signatures only, no bytecode).</li>
 *   <li>{@code verbose}: {@code javap -verbose -p} — constant pool, flags, StackMapTable,
 *       line number table etc.</li>
 * </ul>
 *
 * <h3>Security</h3>
 * <ul>
 *   <li>The executable is resolved from a fixed name ({@code javap} on the {@code PATH}, with a
 *       fallback to {@code java.home/bin}); the caller can never inject a command or extra
 *       arguments. The command parameter selects only from a fixed flag allow-list.</li>
 *   <li>The process is started with {@link ProcessBuilder} and an explicit argument list; no
 *       shell is involved.</li>
 *   <li>All file paths (output, intermediate class file, source file) are validated with
 *       {@link JsFileSystem#resolveSafePath(String)}: no {@code ..}, no absolute paths outside
 *       the base directory, no symbolic links leaving the base. Archive display paths are checked
 *       by {@link JsArchive} with the same rules, level by level.</li>
 *   <li>The input must start with the class magic {@code 0xCAFEBABE}.</li>
 *   <li>User-facing error messages contain only relative paths; absolute paths are logged.</li>
 * </ul>
 *
 * <h3>Constant pool and scans (no JDK tool involved)</h3>
 * <p>
 * {@link #pool(String, Map)}, {@link #scan(List, Map)} and {@link #references(String, Map)} read
 * the class file themselves (parser in {@code org.rogmann.mcp2sdk.java}): no {@code javap} process,
 * no intermediate file, no temporary archive - and they work on a plain JRE. {@code pool} answers
 * "what is in this class", {@code scan} aggregates a whole artifact (packages, referenced classes,
 * duplicate class names, missing references, string constants) and descends into embedded archives
 * as a stream, {@code references} answers "who references X". A broken class is reported in the
 * result instead of ending the call.
 * </p>
 *
 * <h3>Usage in JavaScript (via the {@code javap} namespace)</h3>
 * <pre>{@code
 * var r = javap.disassemble("classes/Foo.class", "bytecode", "Foo.bytecode.txt");
 * var r2 = javap.disassemble(classBytes, "structure", "Foo.structure.txt");
 * var r3 = javap.disassemble(classBytes, null, "Foo.default.txt");   // default: bytecode
 * // embedded jar, nothing unpacked:
 * var r4 = javap.disassemble("app.ear#admin.war#WEB-INF/lib/x.jar#com/example/Util.class",
 *                            "bytecode", "Util.bytecode.txt");
 * var list = javap.classes("spring-app.jar", { contains: "Controller" });
 * }</pre>
 */
public class JsJavap {

    private static final Logger LOG = LoggerFactory.getLogger(JsJavap.class);

    /** Upper bound for a class-file input; protects the JS engine heap. */
    public static final long MAX_INPUT_BYTES = 64L * 1024 * 1024;

    /** Timeout for a single javap invocation. */
    public static final long JAVAP_TIMEOUT_SECONDS = 60;

    /** Number of stderr bytes kept for a user-facing failure message. */
    private static final int MAX_STDERR_BYTES = 4096;

    /** Java class magic bytes ({@code 0xCAFEBABE}). */
    private static final byte[] CLASS_MAGIC = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE};

    /** ZIP local-header magic ({@code PK\x03\x04}) - an archive, not a class. */
    private static final byte[] ARCHIVE_MAGIC = {'P', 'K', 0x03, 0x04};

    /** Entry suffix of a compiled class inside an archive (shared with {@link ClassWalker}). */
    static final String CLASS_SUFFIX = ".class";

    /** Command used when the caller passes null/blank. */
    private static final String DEFAULT_COMMAND = "bytecode";

    /** Fixed allow-list of commands mapping to fixed javap flag sets. */
    private static final Map<String, List<String>> COMMAND_FLAGS = new LinkedHashMap<>();

    static {
        COMMAND_FLAGS.put("bytecode", List.of("-c", "-p", "-constants"));
        COMMAND_FLAGS.put("structure", List.of("-protected"));
        COMMAND_FLAGS.put("verbose", List.of("-verbose", "-p"));
    }

    private JsJavap() {
        // Utility class
    }

    // ========================================================================
    // Public API: disassemble
    // ========================================================================

    /**
     * Disassembles a Java class file into the requested output file.
     *
     * @param sourcePath path of the {@code .class} file, relative to the base directory, or an
     *                   archive display path that addresses the class inside embedded archives
     *                   ({@code app.zip#BOOT-INF/lib/x.jar#com/example/Util.class})
     * @param command {@code "bytecode"} (default), {@code "structure"} or {@code "verbose"}
     *                (case-insensitive; null/blank means default)
     * @param outputPath name of the generated disassembly file, relative to the base directory
     * @return a map with keys {@code outputFile}, {@code classFile}, {@code source},
     *         {@code sourceBytes}, {@code command}, {@code javap}, {@code exitCode},
     *         {@code bytesWritten} and {@code classVersion}
     * @throws JsUserRuntimeException if the source file is missing or not a Java class file, the
     *         command is unknown, javap is not available, the disassembly fails or any path is
     *         outside the base directory
     */
    public static Map<String, Object> disassemble(String sourcePath, String command, String outputPath) {
        if (sourcePath == null || sourcePath.isBlank()) {
            throw new JsUserRuntimeException("Source must not be empty - expected a .class path,"
                    + " class bytes or a display path like 'app.jar#com/example/Foo.class'.");
        }
        if (sourcePath.contains(JsArchive.ARCHIVE_SEPARATOR)) {
            // A class inside one or more archives: read it straight from the central directories,
            // no unpacking and no temporary archive - only the .class itself is materialized.
            // (A real file whose own name contains '#' still wins, see JsArchive.entryBytes.)
            byte[] data = JsArchive.entryBytes(sourcePath);
            return disassembleFromBytes(data, command, outputPath, sourcePath);
        }
        Path source = JsFileSystem.resolveSafePath(sourcePath);
        if (!Files.isRegularFile(source)) {
            throw new JsUserRuntimeException("Source file not found: " + JsFileSystem.toRelative(source)
                    + (sourcePath.contains("/") && sourcePath.endsWith(".class")
                            ? " (a class inside an archive is addressed as 'app.jar#com/example/Foo.class')"
                            : ""));
        }
        requireClassMagic(readHeader(source), JsFileSystem.toRelative(source));
        Path outputPathSafe = JsFileSystem.resolveSafePath(outputPath);
        return runJavap(source, outputPathSafe, command, false, JsFileSystem.toRelative(source));
    }

    /**
     * Disassembles Java class bytes (e.g. an entry extracted with {@code archive}) into the
     * requested output file. The bytes are written to an intermediate {@code .class} file (the
     * output name stem) which is kept on success.
     *
     * @param data Java class bytes (must start with {@code 0xCAFEBABE})
     * @param command {@code "bytecode"} (default), {@code "structure"} or {@code "verbose"}
     *                (case-insensitive; null/blank means default)
     * @param outputPath name of the generated disassembly file, relative to the base directory
     * @return a map with keys {@code outputFile}, {@code classFile}, {@code source},
     *         {@code sourceBytes}, {@code command}, {@code javap}, {@code exitCode},
     *         {@code bytesWritten} and {@code classVersion}
     * @throws IllegalArgumentException if {@code data} is null
     * @throws JsUserRuntimeException if the data is empty/too large or not a Java class file, the
     *         command is unknown, javap is not available, the disassembly fails or any path is
     *         outside the base directory
     */
    public static Map<String, Object> disassemble(byte[] data, String command, String outputPath) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        return disassembleFromBytes(data, command, outputPath, "<bytes:" + data.length + ">");
    }

    /**
     * Shared body of the byte-array and the archive-entry source: validate, materialize the
     * intermediate class file, run javap.
     *
     * @param data class bytes as they came from memory
     * @param command requested command
     * @param outputPath unresolved output path (validated here, before anything is written)
     * @param sourceName how the bytes were addressed, reported as {@code source} and used in
     *                   messages ("input bytes", a relative path or an archive display path)
     * @return the result map
     */
    private static Map<String, Object> disassembleFromBytes(byte[] data, String command, String outputPath,
            String sourceName) {
        if (data.length == 0) {
            throw new JsUserRuntimeException("Source data is empty; nothing to disassemble.");
        }
        if (data.length > MAX_INPUT_BYTES) {
            throw new JsUserRuntimeException("Source data is too large (" + data.length
                    + " bytes; limit is " + MAX_INPUT_BYTES + " bytes).");
        }
        // Validate the output direction before writing any intermediate file.
        Path outputPathSafe = JsFileSystem.resolveSafePath(outputPath);
        requireClassMagic(data, sourceName);
        Path classPath = deriveClassPath(outputPathSafe);
        writeClassFile(classPath, data);
        return runJavap(classPath, outputPathSafe, command, true, sourceName);
    }

    /**
     * Writes a byte array to an intermediate class-file path (creating parent directories).
     *
     * @param classPath target path (already validated)
     * @param data bytes to write
     * @throws JsUserRuntimeException if an I/O error occurs
     */
    private static void writeClassFile(Path classPath, byte[] data) {
        JsFileSystem.assertWritable(classPath, "javap.write");   // no directory in a ro root
        try {
            Path parent = classPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            FileChangeWatch.beforeWrite(classPath);
            Files.write(classPath, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (IOException e) {
            LOG.error("Failed to write intermediate class file: {}", classPath, e);
            throw new JsUserRuntimeException(
                    "Failed to create intermediate class file '" + JsFileSystem.toRelative(classPath) + "'.", e);
        }
    }

    // ========================================================================
    // Class discovery inside archives
    // ========================================================================

    /** Default limit of {@code javap.classes()}'s result list. */
    public static final int DEFAULT_MAX_CLASSES = 2000;

    /** Hard limit of {@code javap.classes()}'s result list - a listing, not an index. */
    public static final int MAX_CLASS_LISTING = 50000;

    /**
     * Hard limit of the classes one index or scan takes in ({@code maxClasses} of {@code open},
     * {@code scan} and {@code references}).
     * <p>
     * Measured on this project's own fat jar: 49 447 classes cost 112.5 MiB of index (about
     * 2.4 KiB per class; see {@code docs/js/javap.md}). 300 000 classes are therefore of the order
     * of 700 MiB of heap - the hard limit is the point where an index is a deliberate decision
     * (raise {@code -Dmcp.js.javap.cache.mb}), not where a walk silently stops.
     * </p>
     */
    public static final int MAX_CLASSES_LIMIT = 300000;

    /**
     * Lists the compiled classes of an archive, so that a caller can pick what to disassemble
     * without unpacking anything: a {@code .jar}/{@code .war}/{@code .ear}/{@code .zip} path, a
     * display path into embedded archives ({@code app.ear#admin.war#WEB-INF/lib/x.jar}) or archive
     * bytes.
     *
     * @param source archive path or display path into embedded archives
     *               ({@code app.ear#admin.war#WEB-INF/lib/x.jar})
     * @param options {@code maxEntries} (default {@value #DEFAULT_MAX_CLASSES}), {@code contains}
     *                (case-insensitive substring of the entry or the class name)
     * @return a map with keys {@code source}, {@code entries}, {@code total}, {@code returned},
     *         {@code truncated} and {@code classes} ({@code [{entry, className, size}]})
     * @throws JsUserRuntimeException if the archive is missing, is no ZIP or a path leaves the base
     */
    public static Map<String, Object> classes(String source, Map<String, Object> options) {
        return classesOf(JsArchive.zipEntries(source), source, options);
    }

    /** Byte-array variant of {@link #classes(String, Map)}. */
    public static Map<String, Object> classes(byte[] data, Map<String, Object> options) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        return classesOf(JsArchive.zipEntries(data), "<bytes:" + data.length + ">", options);
    }

    /**
     * Filters the {@code .class} entries of an archive listing.
     *
     * @param entries rows as returned by {@link JsArchive#zipEntries(String)}
     * @param source how the archive was addressed (reported back as {@code source})
     * @param options {@code maxEntries} (default {@value #DEFAULT_MAX_CLASSES}),
     *                {@code contains} (case-insensitive substring of the entry or class name)
     * @return the result map
     */
    private static Map<String, Object> classesOf(List<Map<String, Object>> entries, String source,
            Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "maxEntries", "contains");
        int maxEntries = opts.intInRange("maxEntries", DEFAULT_MAX_CLASSES, 1, MAX_CLASS_LISTING);
        String contains = opts.string("contains");
        String needle = contains == null ? null : contains.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> classes = new ArrayList<>();
        List<String> nested = new ArrayList<>();
        long nestedCount = 0;
        long present = 0;
        long total = 0;
        for (Map<String, Object> entry : entries) {
            Object rawName = entry.get("name");
            if (!(rawName instanceof String name)) {
                continue;
            }
            if (!name.endsWith(CLASS_SUFFIX)) {
                if (isArchiveName(name)) {
                    nestedCount++;
                    if (nested.size() < MAX_LISTED_NAMES) {
                        nested.add(name);
                    }
                }
                continue;
            }
            present++;
            String className = toClassName(name);
            if (needle != null && !name.toLowerCase(Locale.ROOT).contains(needle)
                    && !className.toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }
            total++;
            if (classes.size() < maxEntries) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("entry", name);
                row.put("className", className);
                row.put("size", entry.get("size"));
                classes.add(row);
            }
        }
        classes.sort(Comparator.comparing((Map<String, Object> row) -> String.valueOf(row.get("entry"))));
        List<String> notes = new ArrayList<>();
        if (total == 0) {
            StringBuilder note = new StringBuilder();
            if (present == 0) {
                note.append("no .class entry on this level of ").append(source);
                if (nestedCount > 0) {
                    note.append(" - ").append(nestedCount)
                            .append(" nested archive(s) present (")
                            .append(String.join(", ", nested))
                            .append("): their classes are not listed here - address one directly ('")
                            .append(source).append(JsArchive.ARCHIVE_SEPARATOR).append(nested.get(0))
                            .append("') or use javap.scan({nested: true})");
                }
            } else {
                note.append("none of the ").append(present).append(" .class entries on this level"
                        + " matches contains='").append(contains).append("'; 'contains' is"
                        + " case-insensitive");
            }
            notes.add(note.toString());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", source);
        result.put("entries", entries.size());
        result.put("total", total);
        result.put("returned", classes.size());
        result.put("truncated", total > classes.size());
        result.put("classes", classes);
        result.put("notes", notes);
        return result;
    }

    /**
     * Entry name of a compiled class ({@code com/example/Foo$Bar.class}) as class name. A name that
     * is not a class stays as it is - this is a display helper, not a converter, and inventing a
     * dotted "class name" for {@code web.xml} would be a lie.
     */
    static String toClassName(String entryName) {
        if (entryName == null || !entryName.endsWith(CLASS_SUFFIX)) {
            return entryName;
        }
        return entryName.substring(0, entryName.length() - CLASS_SUFFIX.length()).replace('/', '.');
    }

    /**
     * @param name an entry name
     * @return true if the name looks like an embedded archive ({@code .jar}/{@code .war}/
     *         {@code .ear}/{@code .zip})
     */
    private static boolean isArchiveName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jar") || lower.endsWith(".war") || lower.endsWith(".ear")
                || lower.endsWith(".zip");
    }

    // ========================================================================
    // Disassembly core
    // ========================================================================

    /**
     * Runs javap on the given class file and writes the output to the output path.
     *
     * @param classPath resolved path of the class file (genuine or generated intermediate file)
     * @param outputPath resolved path of the disassembly output
     * @param command requested command (see {@link #resolveFlags(String)})
     * @param temporaryClass whether the class path is a generated file that should be removed
     *                       together with a partial output on failure
     * @param sourceName how the class was addressed (relative path, display path or "input bytes")
     * @return the result map for the caller
     */
    private static Map<String, Object> runJavap(Path classPath, Path outputPath, String command,
            boolean temporaryClass, String sourceName) {
        boolean success = false;
        try {
            JsFileSystem.assertWritable(outputPath, "javap.output");   // the tool writes this file
            Path parent = outputPath.getParent();
            if (parent != null) {
                try {
                    Files.createDirectories(parent);
                } catch (IOException e) {
                    LOG.error("Failed to create output directory: {}", parent, e);
                    throw new JsUserRuntimeException("Failed to create output directory for '"
                            + JsFileSystem.toRelative(outputPath) + "'.", e);
                }
            }
            FileChangeWatch.beforeWrite(outputPath);
            List<String> flags = resolveFlags(command);
            String normalizedCommand = normalizeCommand(command);
            Path toolPath = findJavap();
            if (toolPath == null) {
                throw new JsUserRuntimeException("javap was not found on PATH or in java.home/bin. "
                        + "javap is part of a JDK (not a plain JRE); install a JDK or add its bin "
                        + "directory to the PATH.");
            }

            List<String> args = new ArrayList<>();
            args.add(toolPath.toString());
            args.addAll(flags);
            args.add(classPath.toString());

            runJavapProcess(args, outputPath);

            long bytesWritten;
            try {
                bytesWritten = Files.size(outputPath);
            } catch (IOException e) {
                bytesWritten = 0L;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("outputFile", JsFileSystem.toRelative(outputPath));
            result.put("classFile", JsFileSystem.toRelative(classPath));
            result.put("source", sourceName);
            result.put("sourceBytes", fileSizeOrZero(classPath));
            result.put("command", normalizedCommand);
            result.put("javap", "javap");
            result.put("exitCode", 0);
            result.put("bytesWritten", bytesWritten);
            result.put("classVersion", readClassVersion(classPath));
            success = true;
            return result;
        } finally {
            // Cleanup only on failure - in a finally block, so that even unexpected Throwables
            // (e.g. OutOfMemoryError) leave no partial output and no intermediate file behind.
            // On success the disassembly output and the generated intermediate class file are
            // kept for the caller.
            if (!success) {
                deleteQuietly(outputPath);
                if (temporaryClass) {
                    deleteQuietly(classPath);
                }
            }
        }
    }

    /**
     * Starts the javap process (argument list, no shell), redirects stdout into the output file
     * and hands a non-zero exit code or a timeout back as a {@link JsUserRuntimeException}.
     *
     * @param args explicit process arguments (command first)
     * @param outputPath output file receiving javap's stdout
     */
    private static void runJavapProcess(List<String> args, Path outputPath) {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectOutput(ProcessBuilder.Redirect.to(outputPath.toFile()));
        // stderr is kept as a pipe; javap writes little to stderr on success.
        pb.redirectErrorStream(false);
        LOG.info("Running javap: {}", args);

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            LOG.error("Failed to start javap: {}", args.get(0), e);
            throw new JsUserRuntimeException("Failed to start the javap tool '" + args.get(0) + "'.", e);
        }
        try {
            boolean finished = process.waitFor(JAVAP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new JsUserRuntimeException("javap timed out after "
                        + JAVAP_TIMEOUT_SECONDS + " seconds. The class file may be too large or "
                        + "not a file that javap can process.");
            }
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String stderr = readStderr(process, outputPath);
                LOG.error("javap failed (exit code {}) for {}: {}", exitCode, outputPath, stderr);
                String detail = stderr.isBlank() ? "" : " Details: " + stderr.trim();
                throw new JsUserRuntimeException("javap failed for '"
                        + JsFileSystem.toRelative(outputPath) + "' (exit code " + exitCode + ")."
                        + detail);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new JsUserRuntimeException("Interrupted while waiting for javap.", e);
        }
    }

    /**
     * Reads up to {@link #MAX_STDERR_BYTES} bytes from the process' stderr stream.
     *
     * @param process the finished javap process
     * @param outputPath output path (only used for logging)
     * @return stderr snippet (UTF-8), may be empty
     */
    private static String readStderr(Process process, Path outputPath) {
        try (InputStream err = process.getErrorStream()) {
            byte[] bytes = err.readNBytes(MAX_STDERR_BYTES);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("Failed to read stderr of javap for {}", outputPath, e);
            return "";
        }
    }

    // ========================================================================
    // Command mapping / tool resolution
    // ========================================================================

    /**
     * Maps a command name to the fixed javap flag set (see {@link #COMMAND_FLAGS}).
     *
     * @param command command name (case-insensitive); blank means the default command
     * @return the fixed flag list
     * @throws JsUserRuntimeException if the command is unknown
     */
    static List<String> resolveFlags(String command) {
        List<String> flags = COMMAND_FLAGS.get(normalizeCommand(command));
        if (flags == null) {
            throw new JsUserRuntimeException("Unknown command '" + command + "'. Supported commands: "
                    + String.join(", ", COMMAND_FLAGS.keySet()));
        }
        return flags;
    }

    /**
     * Normalizes a command name (null/blank maps to the default command).
     *
     * @param command command name
     * @return the normalized command name
     * @throws JsUserRuntimeException if the command is unknown
     */
    private static String normalizeCommand(String command) {
        if (command == null || command.isBlank()) {
            return DEFAULT_COMMAND;
        }
        String normalized = command.trim().toLowerCase(Locale.ROOT);
        if (!COMMAND_FLAGS.containsKey(normalized)) {
            throw new JsUserRuntimeException("Unknown command '" + command + "'. Supported commands: "
                    + String.join(", ", COMMAND_FLAGS.keySet()));
        }
        return normalized;
    }

    /**
     * Locates the {@code javap} executable: first on the {@code PATH}, then as a fallback in
     * {@code java.home/bin} (javap ships with every JDK that runs this server). Public so that a
     * caller (and a test outside this package) can ask whether a disassembly is possible here.
     *
     * @return the path of the executable, or null if not found
     */
    public static Path findJavap() {
        Path onPath = JsFileSystem.findOnPath("javap");
        if (onPath != null) {
            return onPath;
        }
        String javaHome = System.getProperty("java.home", "");
        if (!javaHome.isBlank()) {
            for (String candidate : new String[]{"javap", "javap.exe"}) {
                Path exe = Paths.get(javaHome, "bin", candidate);
                if (Files.isRegularFile(exe) && Files.isExecutable(exe)) {
                    return exe;
                }
            }
        }
        return null;
    }

    // ========================================================================
    // Class-file detection / version
    // ========================================================================

    /**
     * Verifies that the given bytes start with the Java class magic {@code 0xCAFEBABE}.
     *
     * @param header the first bytes of the input
     * @param what source description for the error message (relative path, display path or "input bytes")
     * @throws JsUserRuntimeException if the magic is missing
     */
    private static void requireClassMagic(byte[] header, String what) {
        if (header.length >= ARCHIVE_MAGIC.length && header[0] == ARCHIVE_MAGIC[0]
                && header[1] == ARCHIVE_MAGIC[1] && header[2] == ARCHIVE_MAGIC[2]) {
            // A container was addressed instead of a class inside it: say how that is done, because
            // this is the one mistake the nested workflow invites.
            throw new JsUserRuntimeException("Not a Java class file: " + what + " is a ZIP archive."
                    + " List its classes with javap.classes(source) and address one as"
                    + " 'source" + JsArchive.ARCHIVE_SEPARATOR + "com/example/Foo.class'.");
        }
        if (header.length < CLASS_MAGIC.length) {
            throw new JsUserRuntimeException("Not a valid Java class file: " + what
                    + " (too short). javap only processes .class files; use 'objdump' for native "
                    + "binaries.");
        }
        for (int i = 0; i < CLASS_MAGIC.length; i++) {
            if (header[i] != CLASS_MAGIC[i]) {
                throw new JsUserRuntimeException("Not a valid Java class file: " + what
                        + " (the class magic 0xCAFEBABE is missing). javap only processes .class "
                        + "files; use 'objdump' for native binaries.");
            }
        }
    }

    /**
     * Reads the first bytes of a file.
     *
     * @param file the resolved file path
     * @return the first bytes (at most 8)
     * @throws JsUserRuntimeException if the header cannot be read
     */
    private static byte[] readHeader(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return in.readNBytes(8);
        } catch (IOException e) {
            LOG.error("Failed to read file header: {}", file, e);
            throw new JsUserRuntimeException(
                    "Failed to read file header of " + JsFileSystem.toRelative(file) + ".", e);
        }
    }

    /**
     * Reads the class-file version ({@code major.minor}) from the given class file.
     *
     * @param classPath resolved class-file path
     * @return a formatted version string (e.g. {@code "61.0 (Java 17)"}), or null if the header
     *         is too short
     */
    private static String readClassVersion(Path classPath) {
        byte[] header = readHeader(classPath);
        if (header.length < 8) {
            return null;
        }
        int minor = readUInt16BE(header, 4);
        int major = readUInt16BE(header, 6);
        return formatClassVersion(major, minor);
    }

    /**
     * Formats a class-file version ({@code major.minor}) together with the Java release.
     * Mapping: 45..48 &rarr; Java 1.1..1.4, 49 &rarr; Java 5, 52 &rarr; Java 8, 61 &rarr; Java 17.
     *
     * @param major major version (e.g. 61 for Java 17)
     * @param minor minor version
     * @return a formatted version string (e.g. {@code "61.0 (Java 17)"})
     */
    static String formatClassVersion(int major, int minor) {
        String release;
        if (major >= 49) {
            release = "Java " + (major - 44);
        } else if (major >= 45) {
            release = "Java 1." + (major - 44);
        } else {
            release = "Java 1.0";
        }
        return major + "." + minor + " (" + release + ")";
    }

    /**
     * Reads a 16-bit unsigned big-endian value (class files are big-endian).
     *
     * @param b byte array (at least {@code offset + 2})
     * @param offset start index
     * @return the unsigned 16-bit value
     */
    private static int readUInt16BE(byte[] b, int offset) {
        return ((b[offset] & 0xFF) << 8) | (b[offset + 1] & 0xFF);
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /**
     * Derives the intermediate class-file path from the output path by replacing the extension
     * with {@code .class} (or appending {@code .class} if the name has no dot).
     *
     * @param outputPath the resolved output path
     * @return the sibling class-file path
     */
    private static Path deriveClassPath(Path outputPath) {
        String name = outputPath.getFileName().toString();
        Path parent = outputPath.getParent();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String className = stem + ".class";
        return parent != null ? parent.resolve(className) : Paths.get(className);
    }

    /**
     * Deletes a file quietly (ignoring failures; only logged).
     *
     * @param path path to delete
     */
    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOG.warn("Failed to delete {}: {}", path, e.getMessage());
        }
    }

    /**
     * Size of a file, or {@code 0} when it cannot be read (the value is informational only).
     *
     * @param path the resolved path
     * @return size in bytes
     */
    private static long fileSizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    // ========================================================================
    // Constant pool (one class)
    // ========================================================================

    /** Default number of class and member references reported per class by {@code javap.pool}. */
    private static final int DEFAULT_MAX_REFS = 4096;

    /** Hard limit of references reported per class (one reference per pool slot at most). */
    private static final int MAX_REFS_LIMIT = 65535;

    /** Default number of string constants reported per class by {@code javap.pool}. */
    private static final int DEFAULT_MAX_POOL_STRINGS = 4096;

    /** Upper bound of distinct string constants a scan collects (an ear can hold millions). */
    static final int MAX_DISTINCT_SCAN_STRINGS = 50000;

    /** Newest class-file major version this reader knows (69 = Java 25); newer ones get a note. */
    private static final int NEWEST_KNOWN_MAJOR = 69;

    /** Names of the {@code MethodHandle} reference kinds 1..9 (JVMS 4.4.8). */
    private static final String[] HANDLE_KINDS = {"getField", "getStatic", "putField", "putStatic",
            "invokeVirtual", "invokeStatic", "invokeSpecial", "newInvokeSpecial", "invokeInterface"};

    /**
     * Reads the constant pool of one class.
     *
     * @param sourcePath {@code .class} path inside the project base directory, class bytes, or a
     *                   display path into embedded archives
     * @param options    {@code utf8}, {@code strings}, {@code refs}, {@code names},
     *                   {@code decoded}, {@code maxRefs}, {@code maxStrings}
     * @return a map with the pool, resolved
     * @throws JsUserRuntimeException if the source is missing, not a class file or a pool entry
     *         cannot be read
     */
    public static Map<String, Object> pool(String sourcePath, Map<String, Object> options) {
        if (sourcePath == null || sourcePath.isBlank()) {
            throw new JsUserRuntimeException("Source must not be empty - expected a .class path,"
                    + " class bytes or a display path like 'app.jar#com/example/Foo.class'.");
        }
        return poolResult(readClassSource(sourcePath), sourcePath.trim(), options);
    }

    /**
     * Reads the constant pool of class bytes.
     *
     * @param data    Java class bytes
     * @param options see {@link #pool(String, Map)}
     * @return a map with the pool, resolved
     * @throws IllegalArgumentException if {@code data} is null
     */
    public static Map<String, Object> pool(byte[] data, Map<String, Object> options) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        return poolResult(data, "<bytes:" + data.length + ">", options);
    }

    /**
     * Runs {@link #poolOf(byte[], String, Map)} and turns a format problem into a user-facing error
     * naming the source.
     *
     * @param data    class bytes
     * @param label   how the bytes were addressed
     * @param options the caller's options
     * @return the result map
     * @throws JsUserRuntimeException if a pool entry of the class cannot be read
     */
    private static Map<String, Object> poolResult(byte[] data, String label,
            Map<String, Object> options) {
        try {
            return poolOf(data, label, options);
        } catch (ClassFormatException e) {
            throw new JsUserRuntimeException("Invalid class file " + label + ": " + e.getMessage(), e);
        }
    }

    /**
     * Shared body of both {@code pool} variants.
     *
     * @param data    class bytes
     * @param label   how the bytes were addressed (relative path, display path or {@code <bytes:N>})
     * @param options the caller's options
     * @return the result map
     * @throws ClassFormatException if a pool entry of the class cannot be read
     */
    private static Map<String, Object> poolOf(byte[] data, String label, Map<String, Object> options)
            throws ClassFormatException {
        Opts opts = new Opts(options, "javap", "utf8", "strings", "refs", "names", "decoded", "maxRefs",
                "maxStrings");
        boolean wantUtf8 = opts.bool("utf8", false);
        boolean wantStrings = opts.bool("strings", true);
        boolean wantRefs = opts.bool("refs", true);
        boolean wantNames = opts.bool("names", false);
        boolean decoded = opts.bool("decoded", false);
        int maxRefs = opts.intInRange("maxRefs", DEFAULT_MAX_REFS, 1, MAX_REFS_LIMIT);
        int maxStrings = opts.intInRange("maxStrings", DEFAULT_MAX_POOL_STRINGS, 1, MAX_REFS_LIMIT);
        if (data.length == 0) {
            throw new JsUserRuntimeException("Source data is empty; nothing to read.");
        }
        if (data.length > MAX_INPUT_BYTES) {
            throw new JsUserRuntimeException("Source data is too large (" + data.length
                    + " bytes; limit is " + MAX_INPUT_BYTES + " bytes).");
        }
        requireClassMagic(data, label);
        ClassFile file = parseClass(data, label);
        ConstantPool pool = file.pool();

        List<String> classRefs = new ArrayList<>();
        List<Map<String, Object>> memberRefs = new ArrayList<>();
        List<String> strings = new ArrayList<>();
        List<String> utf8 = new ArrayList<>();
        List<Map<String, Object>> nameAndTypes = new ArrayList<>();
        Map<String, Object> handleKinds = new LinkedHashMap<>();
        boolean truncated = false;
        for (int index = 1; index <= pool.slotCount(); index++) {
            int tag = pool.tag(index);
            if (tag == ConstantPoolTag.CLASS.tag()) {
                if (wantRefs && classRefs.size() < maxRefs) {
                    classRefs.add(pool.className(index));
                } else if (wantRefs) {
                    truncated = true;
                }
            } else if (tag == ConstantPoolTag.FIELD_REF.tag() || tag == ConstantPoolTag.METHOD_REF.tag()
                    || tag == ConstantPoolTag.INTERFACE_METHOD_REF.tag()) {
                if (wantRefs && memberRefs.size() < maxRefs) {
                    memberRefs.add(memberRefMap(pool.memberRef(index), decoded));
                } else if (wantRefs) {
                    truncated = true;
                }
            } else if (tag == ConstantPoolTag.DYNAMIC.tag()
                    || tag == ConstantPoolTag.INVOKE_DYNAMIC.tag()) {
                if (wantRefs && memberRefs.size() < maxRefs) {
                    MemberSpec spec = new MemberSpec(null, pool.dynamicName(index),
                            pool.dynamicDescriptor(index), MemberSpec.KIND_DYNAMIC);
                    memberRefs.add(memberRefMap(spec, decoded));
                } else if (wantRefs) {
                    truncated = true;
                }
            } else if (tag == ConstantPoolTag.STRING.tag() && wantStrings) {
                if (strings.size() < maxStrings) {
                    strings.add(pool.stringValue(index));
                } else {
                    truncated = true;
                }
            } else if (tag == ConstantPoolTag.UTF8.tag() && wantUtf8) {
                if (utf8.size() < maxStrings) {
                    utf8.add(pool.utf8(index));
                } else {
                    truncated = true;
                }
            } else if (tag == ConstantPoolTag.NAME_AND_TYPE.tag() && wantNames) {
                if (nameAndTypes.size() < maxRefs) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", pool.nameAndTypeName(index));
                    row.put("descriptor", pool.nameAndTypeDescriptor(index));
                    nameAndTypes.add(row);
                } else {
                    truncated = true;
                }
            } else if (tag == ConstantPoolTag.METHOD_HANDLE.tag()) {
                int kind = pool.methodHandleKind(index);
                String kindName = kind >= 1 && kind <= HANDLE_KINDS.length
                        ? HANDLE_KINDS[kind - 1] : "kind" + kind;
                handleKinds.merge(kindName, 1, (current, add) -> ((Number) current).intValue()
                        + ((Number) add).intValue());
            }
        }

        Map<String, Object> access = new LinkedHashMap<>();
        access.put("raw", file.accessFlags());
        access.put("names", file.accessFlagNames());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("entries", pool.entryCount());
        counts.put("slots", pool.slotCount());
        counts.putAll(pool.counts());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", label);
        result.put("internalName", file.internalName());
        result.put("className", file.className());
        result.put("superClass", ClassFileReader.toDotted(file.superName()));
        result.put("interfaces", dotted(file.interfaces()));
        result.put("classVersion", file.versionText());
        result.put("majorVersion", file.major());
        result.put("minorVersion", file.minor());
        result.put("accessFlags", access);
        result.put("counts", counts);
        result.put("classRefs", classRefs);
        result.put("memberRefs", memberRefs);
        result.put("strings", strings);
        if (wantUtf8) {
            result.put("utf8", utf8);
        }
        if (wantNames) {
            result.put("nameAndTypes", nameAndTypes);
        }
        if (!handleKinds.isEmpty()) {
            result.put("handleKinds", handleKinds);
        }
        result.put("truncated", truncated);
        if (file.major() > NEWEST_KNOWN_MAJOR) {
            result.put("notes", List.of("class file version " + file.versionText()
                    + " is newer than this reader knows (up to " + NEWEST_KNOWN_MAJOR
                    + "); the pool was read, but a new entry kind may be refused"));
        }
        return result;
    }

    /**
     * Reads the bytes a class source addresses - the byte-level door of this module, shared with
     * the {@code javaxref} namespace so that a path, a display path into an archive and the size
     * limit are resolved in one way (and refused in one wording).
     *
     * @param sourcePath relative path or display path
     * @return the class bytes
     * @throws JsUserRuntimeException if the path is missing, leaves the base directory or the
     *         file is too large
     */
    public static byte[] readClassSource(String sourcePath) {
        String trimmed = sourcePath.trim();
        if (trimmed.contains(JsArchive.ARCHIVE_SEPARATOR)) {
            return JsArchive.entryBytes(trimmed);
        }
        Path source = JsFileSystem.resolveSafePath(trimmed);
        if (Files.isDirectory(source)) {
            throw new JsUserRuntimeException("Not a file: " + JsFileSystem.toRelative(source)
                    + " is a directory. javap.pool reads one .class file or a display path into an"
                    + " archive; a whole archive is javap.scan, a directory listing is fs.readdir.");
        }
        if (!Files.isRegularFile(source)) {
            throw new JsUserRuntimeException("Source file not found: "
                    + JsFileSystem.toRelative(source));
        }
        long size = fileSizeOrZero(source);
        if (size > MAX_INPUT_BYTES) {
            throw new JsUserRuntimeException("Source data is too large (" + size + " bytes; limit is "
                    + MAX_INPUT_BYTES + " bytes).");
        }
        try {
            return Files.readAllBytes(source);
        } catch (IOException e) {
            LOG.error("Failed to read class file: {}", source, e);
            throw new JsUserRuntimeException("Failed to read file: "
                    + JsFileSystem.toRelative(source), e);
        }
    }

    /**
     * Parses class bytes, turning a format problem into a user-facing error naming the source.
     *
     * @param data  class bytes
     * @param label how the bytes were addressed
     * @return the parsed class file
     */
    private static ClassFile parseClass(byte[] data, String label) {
        try {
            return ClassFileReader.parse(data);
        } catch (ClassFormatException e) {
            throw new JsUserRuntimeException("Invalid class file " + label + ": " + e.getMessage(), e);
        }
    }

    /**
     * Dot form of a list of internal class names.
     *
     * @param internalNames internal names
     * @return the same names in dot form
     */
    private static List<String> dotted(List<String> internalNames) {
        List<String> out = new ArrayList<>(internalNames.size());
        for (String name : internalNames) {
            out.add(ClassFileReader.toDotted(name));
        }
        return out;
    }

    /**
     * Maps a member reference to the result shape (and optionally decodes its descriptor).
     *
     * @param spec    the reference
     * @param decoded true to add the decoded descriptor
     * @return the result row
     */
    private static Map<String, Object> memberRefMap(MemberSpec spec, boolean decoded) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner", spec.owner());
        row.put("name", spec.name());
        row.put("descriptor", spec.descriptor());
        row.put("kind", spec.kind());
        if (decoded) {
            row.put("decoded", decodedDescriptor(spec));
        }
        return row;
    }

    /**
     * Decodes a descriptor for the result, without turning a malformed one into an error: the raw
     * descriptor is already there, so the decoded form says why it is missing.
     *
     * @param spec the reference
     * @return the decoded descriptor, or a short reason
     */
    private static Object decodedDescriptor(MemberSpec spec) {
        try {
            if (MemberSpec.KIND_FIELD.equals(spec.kind())) {
                return Descriptors.decodeField(spec.descriptor());
            }
            Descriptors.MethodDescriptor method = Descriptors.decodeMethod(spec.descriptor());
            Map<String, Object> decoded = new LinkedHashMap<>();
            decoded.put("parameters", method.parameters());
            decoded.put("returns", method.returns());
            return decoded;
        } catch (ClassFormatException e) {
            return "not decodable: " + e.getMessage();
        }
    }

    // ========================================================================
    // Scan (many classes, one call)
    // ========================================================================

    /** Default number of classes one scan parses. */
    public static final int DEFAULT_SCAN_CLASSES = 5000;

    /** Default and hard limit of entries in one aggregate list. */
    public static final int DEFAULT_MAX_AGGREGATE = 200;

    /** Hard limit of entries in one aggregate list. */
    public static final int MAX_AGGREGATE_LIMIT = 5000;

    /**
     * Default budget of class bytes one scan or index reads (2 GiB).
     * <p>
     * This is a budget of bytes <em>read</em>, not of bytes kept: the walk streams one class at a
     * time, so the budget bounds the time, not the heap. It is sized so that the class count is
     * the binding limit: the class files of this project's fat jar average 4.2 KiB, so 200 000
     * classes (the default of {@code maxClasses} for an index) are ~840 MiB read.
     * </p>
     */
    public static final long DEFAULT_MAX_SCAN_CLASS_BYTES = 2048L * 1024 * 1024;

    /** Default number of nested archive levels a scan descends into (ear &rarr; war &rarr; jar). */
    public static final int DEFAULT_NESTED_DEPTH = 2;

    /** Hard limit of nested archive levels a scan descends into. */
    public static final int MAX_NESTED_DEPTH = 3;

    /**
     * Scans many classes in one call: an archive, an array of archives, class bytes or a mix.
     *
     * @param sources one source or an array of sources (strings and byte arrays)
     * @param options {@code include}, {@code exclude}, {@code contains}, {@code rows},
     *                {@code strings}, {@code refs}, {@code nested}, {@code nestedDepth},
     *                {@code missing}, {@code maxClasses}, {@code maxClassBytes},
     *                {@code maxAggregate}
     * @return the aggregates (and, on request, the rows)
     * @throws IllegalArgumentException if {@code sources} is empty or an option is unknown
     */
    public static Map<String, Object> scan(List<Object> sources, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "include", "exclude", "contains", "rows", "strings", "refs",
                "nested", "nestedDepth", "missing", "maxClasses", "maxClassBytes", "maxAggregate");
        ClassWalker.Options walkOpts = walkOptions(opts);
        boolean wantRows = opts.bool("rows", false);
        boolean wantStrings = opts.bool("strings", false);
        boolean wantRefs = opts.bool("refs", true);
        boolean wantMissing = opts.bool("missing", false);
        int maxAggregate = opts.intInRange("maxAggregate", DEFAULT_MAX_AGGREGATE, 1,
                MAX_AGGREGATE_LIMIT);
        ClassIndex index = new ClassIndex(wantStrings, MAX_DISTINCT_SCAN_STRINGS);
        ClassWalker walker = new ClassWalker(walkOpts);
        walker.walkAll(sources, (archive, entry, data) -> {
            index.add(archive, entry, ClassFileReader.parse(data));
            return true;
        });

        Aggregate packages = packageAggregate(index, maxAggregate);
        Aggregate duplicates = duplicateAggregate(index, maxAggregate);
        Map<String, Object> aggregates = new LinkedHashMap<>();
        aggregates.put("packages", packages.rows());
        aggregates.put("duplicates", duplicates.rows());
        boolean capped = packages.capped() || duplicates.capped();
        if (wantRefs) {
            Aggregate referenced = referencedAggregate(index, maxAggregate);
            aggregates.put("referencedClasses", referenced.rows());
            capped = capped || referenced.capped();
        }
        if (wantMissing) {
            Aggregate missing = missingAggregate(index, maxAggregate);
            aggregates.put("missing", missing.rows());
            capped = capped || missing.capped();
        }
        if (wantStrings) {
            Aggregate strings = stringAggregate(index, maxAggregate);
            aggregates.put("strings", strings.rows());
            capped = capped || strings.capped();
            if (index.stringsTruncated()) {
                walker.note("string constants are a lower bound: at most "
                        + MAX_DISTINCT_SCAN_STRINGS + " distinct values are collected");
            }
        }

        if (capped) {
            walker.note("aggregate lists are capped at maxAggregate=" + maxAggregate
                    + " - a shortened list is a lower bound");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sources", walker.walked());
        result.put("archives", walker.archiveRows());
        result.put("classesSeen", walker.classesSeen());
        result.put("classBytes", walker.classBytes());
        result.put("parsed", index.size());
        result.put("failed", walker.failed());
        if (wantRows) {
            result.put("rows", rowMaps(index));
        }
        result.put("aggregates", aggregates);
        result.put("truncated", walker.truncated() || capped);
        result.put("notes", walker.notes());
        return result;
    }

    /**
     * Parses the options shared by {@code javap.scan} and {@code javap.references}.
     *
     * @param opts the caller's options
     * @return the walk options
     */
    private static ClassWalker.Options walkOptions(Opts opts) {
        boolean nested = opts.bool("nested", false);
        int nestedDepth = nested
                ? opts.intInRange("nestedDepth", DEFAULT_NESTED_DEPTH, 1, MAX_NESTED_DEPTH) : 0;
        String contains = opts.string("contains");
        return new ClassWalker.Options(nestedDepth, globList(opts, "include"),
                globList(opts, "exclude"),
                contains == null ? null : contains.toLowerCase(Locale.ROOT),
                opts.intInRange("maxClasses", DEFAULT_SCAN_CLASSES, 1, MAX_CLASSES_LIMIT),
                opts.longInRange("maxClassBytes", DEFAULT_MAX_SCAN_CLASS_BYTES, 1,
                        Long.MAX_VALUE),
                false);
    }

    /**
     * Reads a scope option ({@code include}, {@code exclude}, {@code name}): one glob or an array
     * of globs, each checked against a syntax this matcher implements.
     *
     * <p>
     * An array is one scope ("any of them"). A pattern that uses the meta-characters of another
     * glob dialect ({@code {a,b}}, {@code a,b}, {@code [abc]}) is refused instead of matching
     * nothing - an empty answer must not be read as "the artifact has none of it".
     * </p>
     * @param opts the caller's options
     * @param name the option name
     * @return the patterns, empty when the option is absent
     * @throws IllegalArgumentException if a pattern uses unsupported syntax
     */
    static List<String> globList(Opts opts, String name) {
        List<String> globs = opts.strings(name);
        for (String glob : globs) {
            Globs.requireSupported(name, glob);
        }
        return globs;
    }

    /**
     * Rows of a scan, in scan order (capped by {@code maxClasses}, which bounds the walk already).
     *
     * @param index the collected index
     * @return one row per class
     */
    private static List<Map<String, Object>> rowMaps(ClassIndex index) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ClassIndex.Row row : index.rows()) {
            rows.add(rowMap(index, row));
        }
        return rows;
    }

    /**
     * One row of a scan or of {@code javap.rows}: the compact row as the caller sees it.
     *
     * @param index the index the row belongs to (for the source label)
     * @param row   the row
     * @return the result map
     */
    private static Map<String, Object> rowMap(ClassIndex index, ClassIndex.Row row) {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("classRefs", row.classRefs());
        counts.put("memberRefs", row.memberRefs());
        counts.put("strings", row.stringCount());
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("source", index.sourceOf(row.sourceId()));
        map.put("entry", row.entry());
        map.put("internalName", row.internalName());
        map.put("className", ClassFileReader.toDotted(row.internalName()));
        map.put("classVersion",
                ClassFileReader.formatVersion(row.majorVersion(), row.minorVersion()));
        map.put("access", String.join(" ", ClassFile.accessFlagNames(row.accessFlags())));
        map.put("superClass", ClassFileReader.toDotted(row.superName()));
        map.put("interfaces", dotted(row.interfaces()));
        map.put("counts", counts);
        return map;
    }

    /**
     * One aggregate list.
     *
     * @param rows   the reported entries (already capped and sorted)
     * @param capped true when the source had more entries than the cap allows
     */
    private record Aggregate(List<Map<String, Object>> rows, boolean capped) {
    }

    /**
     * Package aggregate, sorted by package name.
     *
     * @param index        the collected index
     * @param maxAggregate cap per list
     * @return the aggregate
     */
    private static Aggregate packageAggregate(ClassIndex index, int maxAggregate) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : index.packageCounts().entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            // Display form ('com.example'), like className - the internal form ('com/example') is
            // what the reference aggregates use.
            row.put("name", ClassFileReader.toDotted(entry.getKey()));
            row.put("classes", entry.getValue());
            rows.add(row);
        }
        rows.sort(Comparator.comparing((Map<String, Object> row) -> String.valueOf(row.get("name"))));
        return cap(rows, maxAggregate);
    }

    /**
     * Referenced-class aggregate, most referenced first.
     *
     * @param index        the collected index
     * @param maxAggregate cap per list
     * @return the aggregate
     */
    private static Aggregate referencedAggregate(ClassIndex index, int maxAggregate) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, int[]> entry : index.referencedClasses().entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", entry.getKey());
            row.put("refs", entry.getValue()[0]);
            row.put("classes", entry.getValue()[1]);
            rows.add(row);
        }
        rows.sort(Comparator
                .comparingInt((Map<String, Object> row) -> ((Number) row.get("refs")).intValue())
                .reversed()
                .thenComparing(row -> String.valueOf(row.get("name"))));
        return cap(rows, maxAggregate);
    }

    /**
     * Duplicate class names: the same FQCN in more than one place (the classic class-path hunt).
     *
     * @param index        the collected index
     * @param maxAggregate cap per list
     * @return the aggregate
     */
    private static Aggregate duplicateAggregate(ClassIndex index, int maxAggregate) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : index.locations().entrySet()) {
            if (entry.getValue().size() < 2) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("className", ClassFileReader.toDotted(entry.getKey()));
            row.put("count", entry.getValue().size());
            row.put("where", entry.getValue());
            rows.add(row);
        }
        rows.sort(Comparator.comparing((Map<String, Object> row) -> String.valueOf(
                row.get("className"))));
        return cap(rows, maxAggregate);
    }

    /**
     * Referenced classes that were not found in the scanned set.
     *
     * @param index        the collected index
     * @param maxAggregate cap per list
     * @return the aggregate
     */
    private static Aggregate missingAggregate(ClassIndex index, int maxAggregate) {
        // Both are views that are derived per call: build them once, not once per referenced
        // class (that would be names x references - a scan over a fat jar never returns).
        Map<String, int[]> referenced = index.referencedClasses();
        Set<String> seen = index.seenClasses();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, int[]> entry : referenced.entrySet()) {
            if (seen.contains(entry.getKey())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", entry.getKey());
            row.put("referencedBy", entry.getValue()[1]);
            rows.add(row);
        }
        rows.sort(Comparator
                .comparingInt((Map<String, Object> row) -> ((Number) row.get("referencedBy")).intValue())
                .reversed()
                .thenComparing(row -> String.valueOf(row.get("name"))));
        return cap(rows, maxAggregate);
    }

    /**
     * String-constant aggregate, most used first.
     *
     * @param index        the collected index
     * @param maxAggregate cap per list
     * @return the aggregate
     */
    private static Aggregate stringAggregate(ClassIndex index, int maxAggregate) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : index.stringClasses().entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("value", entry.getKey());
            row.put("classes", entry.getValue());
            rows.add(row);
        }
        rows.sort(Comparator
                .comparingInt((Map<String, Object> row) -> ((Number) row.get("classes")).intValue())
                .reversed()
                .thenComparing(row -> String.valueOf(row.get("value"))));
        return cap(rows, maxAggregate);
    }

    /**
     * Cuts a sorted aggregate list to the cap.
     *
     * @param rows         sorted rows
     * @param maxAggregate cap
     * @return the (possibly shortened) aggregate
     */
    private static Aggregate cap(List<Map<String, Object>> rows, int maxAggregate) {
        if (rows.size() <= maxAggregate) {
            return new Aggregate(rows, false);
        }
        return new Aggregate(new ArrayList<>(rows.subList(0, maxAggregate)), true);
    }

    // ========================================================================
    // References (reverse lookup)
    // ========================================================================

    /**
     * Finds who references a class, a member or a string constant.
     *
     * @param sourcePath a path, an archive display path or class bytes
     * @param options    {@code to} (required), {@code kind} plus the options of
     *                   {@link #scan(List, Map)}
     * @return the referencing classes and a summary
     * @throws IllegalArgumentException if {@code to} is missing or {@code kind} is unknown
     */
    public static Map<String, Object> references(String sourcePath, Map<String, Object> options) {
        if (sourcePath == null || sourcePath.isBlank()) {
            throw new JsUserRuntimeException("Source must not be empty - expected a path, an archive"
                    + " display path or class bytes.");
        }
        List<Object> sources = new ArrayList<>();
        sources.add(sourcePath);
        return referencesOf(sources, options);
    }

    /**
     * Byte-array variant of {@link #references(String, Map)}.
     *
     * @param data    class or archive bytes
     * @param options see {@link #references(String, Map)}
     * @return the referencing classes and a summary
     */
    public static Map<String, Object> references(byte[] data, Map<String, Object> options) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        List<Object> sources = new ArrayList<>();
        sources.add(data);
        return referencesOf(sources, options);
    }

    /**
     * Shared body of both {@code references} variants.
     *
     * @param sources the sources to scan
     * @param options the caller's options
     * @return the result map
     */
    private static Map<String, Object> referencesOf(List<Object> sources, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "to", "kind", "include", "exclude", "contains", "nested",
                "nestedDepth", "maxClasses", "maxClassBytes", "maxAggregate", "maxRows");
        String to = opts.string("to");
        if (to == null) {
            throw new IllegalArgumentException("Option 'to' is required: a class name"
                    + " ('javax/xml/bind/Context'), a member ('com/example/Util#add') or a string"
                    + " constant. See javap.help().");
        }
        ReferenceQuery query = ReferenceQuery.of(to, opts.string("kind"));
        // 'maxRows' is the name every other cap of this module uses (rows, aggregates, hierarchy,
        // references(handle, …)); 'maxAggregate' stays accepted as the scan-era name. When both are
        // given, 'maxRows' wins - it is the one the caller wrote for this call.
        boolean useRows = opts.value("maxRows") != null;
        String capOption = useRows ? "maxRows" : "maxAggregate";
        int maxAggregate = useRows
                ? opts.intInRange("maxRows", DEFAULT_MAX_AGGREGATE, 1, MAX_AGGREGATE_LIMIT)
                : opts.intInRange("maxAggregate", DEFAULT_MAX_AGGREGATE, 1, MAX_AGGREGATE_LIMIT);
        RefHits hits = new RefHits(maxAggregate);
        ClassWalker walker = new ClassWalker(walkOptions(opts));
        walker.walkAll(sources, (archive, entry, data) -> {
            ClassFile file = ClassFileReader.parse(data);
            hits.visit(archive, entry, file, query);
            return true;
        });

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("referencingClasses", hits.classCount());
        summary.put("byPackage", hits.byPackageRows());
        summary.put("byKind", hits.byKind());
        Map<String, Object> queryMap = new LinkedHashMap<>();
        queryMap.put("to", to);
        queryMap.put("kind", query.kind());

        if (hits.capped()) {
            walker.note("at most " + capOption + "=" + maxAggregate + " referencing classes are"
                    + " listed - the list is a lower bound");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("query", queryMap);
        result.put("matched", hits.classCount());
        result.put("totalRefs", hits.totalRefs());
        result.put("classes", hits.classRows());
        result.put("summary", summary);
        result.put("classesSeen", walker.classesSeen());
        result.put("failed", walker.failed());
        result.put("truncated", walker.truncated() || hits.capped());
        result.put("notes", walker.notes());
        return result;
    }

    /**
     * Collector for the matches of a {@code references} query.
     */
    private static final class RefHits {

        private final int maxClasses;
        private final List<Map<String, Object>> classRows = new ArrayList<>();
        private final Map<String, Integer> byPackage = new HashMap<>();
        private final Map<String, Object> byKind = new LinkedHashMap<>();
        private int totalRefs;
        private boolean capped;

        RefHits(int maxClasses) {
            this.maxClasses = maxClasses;
        }

        /**
         * Collects the matches of one class.
         *
         * @param archive the archive the class came from
         * @param entry   the entry name inside it, {@code null} for a class-file source
         * @param file    the parsed class
         * @param query   the query
         * @throws ClassFormatException if a pool entry the query touches is broken
         */
        void visit(String archive, String entry, ClassFile file, ReferenceQuery query)
                throws ClassFormatException {
            ConstantPool pool = file.pool();
            List<Map<String, Object>> refs = new ArrayList<>();
            for (int index = 1; index <= pool.slotCount(); index++) {
                int tag = pool.tag(index);
                if (tag == ConstantPoolTag.CLASS.tag()) {
                    String name = pool.className(index);
                    if (query.matchesClass(name)) {
                        Map<String, Object> ref = new LinkedHashMap<>();
                        ref.put("kind", "class");
                        ref.put("name", name);
                        refs.add(ref);
                    }
                } else if (tag == ConstantPoolTag.FIELD_REF.tag()
                        || tag == ConstantPoolTag.METHOD_REF.tag()
                        || tag == ConstantPoolTag.INTERFACE_METHOD_REF.tag()) {
                    if (!query.wantsMembers()) {
                        continue;
                    }
                    MemberSpec spec = pool.memberRef(index);
                    if (query.matchesMember(spec)) {
                        refs.add(memberRefMap(spec, false));
                    }
                } else if (tag == ConstantPoolTag.DYNAMIC.tag()
                        || tag == ConstantPoolTag.INVOKE_DYNAMIC.tag()) {
                    if (!query.wantsMembers()) {
                        continue;
                    }
                    MemberSpec spec = new MemberSpec(null, pool.dynamicName(index),
                            pool.dynamicDescriptor(index), MemberSpec.KIND_DYNAMIC);
                    if (query.matchesMember(spec)) {
                        refs.add(memberRefMap(spec, false));
                    }
                } else if (tag == ConstantPoolTag.STRING.tag() && query.wantsStrings()) {
                    String value = pool.stringValue(index);
                    if (query.matchesString(value)) {
                        Map<String, Object> ref = new LinkedHashMap<>();
                        ref.put("kind", "string");
                        ref.put("value", value);
                        refs.add(ref);
                    }
                }
            }
            if (refs.isEmpty()) {
                return;
            }
            totalRefs += refs.size();
            for (Map<String, Object> ref : refs) {
                byKind.merge(String.valueOf(ref.get("kind")), 1,
                        (current, add) -> ((Number) current).intValue() + ((Number) add).intValue());
            }
            byPackage.merge(ClassIndex.packageOf(file.internalName()), 1,
                    Integer::sum);
            if (classRows.size() >= maxClasses) {
                capped = true;
                return;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("source", archive);
            row.put("entry", entry);
            row.put("className", file.className());
            row.put("refs", refs);
            classRows.add(row);
        }

        int classCount() {
            return classRows.size();
        }

        int totalRefs() {
            return totalRefs;
        }

        List<Map<String, Object>> classRows() {
            return classRows;
        }

        Map<String, Object> byKind() {
            return byKind;
        }

        boolean capped() {
            return capped;
        }

        List<Map<String, Object>> byPackageRows() {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : byPackage.entrySet()) {
                Map<String, Object> row = new LinkedHashMap<>();
                // Display form, as in scan's package aggregate.
                row.put("name", ClassFileReader.toDotted(entry.getKey()));
                row.put("classes", entry.getValue());
                rows.add(row);
            }
            rows.sort(Comparator.comparingInt((Map<String, Object> row)
                    -> -((Number) row.get("classes")).intValue())
                    .thenComparing(row -> String.valueOf(row.get("name"))));
            return rows;
        }
    }

    // ========================================================================
    // Options
    // ========================================================================

    // ========================================================================
    // Index cache: open / rows / aggregates / cacheStatus (stage 2)
    // ========================================================================

    /** Handed to the aggregate builders to keep a list whole (they cap it themselves otherwise). */
    private static final int NO_CAP = Integer.MAX_VALUE;

    /**
     * Default of {@code open}'s {@code maxClasses}: an index claims to be the whole artifact, and
     * a large enterprise EAR of 83 500 classes is no exception - the default has to cover it, or
     * every answer needs an option to be complete.
     */
    public static final int DEFAULT_OPEN_CLASSES = 200000;

    /** The aggregates {@code javap.aggregates} knows. */
    private static final List<String> AGGREGATE_KINDS = List.of("packages", "duplicates",
            "referencedClasses", "missing", "strings");

    /** The row orders {@code javap.rows} knows. */
    private static final List<String> ROW_SORTS = List.of("entry", "className", "classRefs",
            "memberRefs", "strings", "source");

    /** How many near names an error message offers ("Class 'x' is not in javap:1. Nearest: …"). */
    private static final int MAX_LISTED_NAMES = 5;

    /**
     * Builds the index of one or more sources - or returns the one that is already there.
     *
     * <p>
     * The index is cached process-wide (see {@link JavapCache}): the same sources with the same
     * options give the same handle and cost no walk, which is what makes the second question about
     * a big artifact cheap. The sources are re-checked on every call; a changed file is re-read and
     * the handle stays valid ({@code reparsed: true}).
     * </p>
     *
     * @param sources one source or an array - path, display path, class bytes or archive bytes
     * @param options {@code nested}, {@code nestedDepth}, {@code include}, {@code exclude},
     *                {@code maxClasses}, {@code maxClassBytes}, {@code countAll}, {@code strings},
     *                {@code refs}, {@code strict}
     * @return the handle and the index summary
     */
    public static Map<String, Object> open(List<Object> sources, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "nested", "nestedDepth", "include", "exclude", "maxClasses",
                "maxClassBytes", "countAll", "strings", "refs", "strict");
        List<Object> list = requireSources(sources);
        boolean nested = opts.bool("nested", false);
        int nestedDepth = nested
                ? opts.intInRange("nestedDepth", DEFAULT_NESTED_DEPTH, 1, MAX_NESTED_DEPTH) : 0;
        int maxClasses = opts.intInRange("maxClasses", DEFAULT_OPEN_CLASSES, 1, MAX_CLASSES_LIMIT);
        long maxClassBytes = opts.longInRange("maxClassBytes", DEFAULT_MAX_SCAN_CLASS_BYTES, 1,
                Long.MAX_VALUE);
        boolean countAll = opts.bool("countAll", true);
        boolean strings = opts.bool("strings", true);
        boolean strict = opts.bool("strict", false);
        ClassIndex.Refs refs = refsOption(opts);
        List<String> include = globList(opts, "include");
        List<String> exclude = globList(opts, "exclude");

        List<JavapCache.SourceState> states = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> byteHashes = new ArrayList<>();
        for (Object source : list) {
            JavapCache.SourceState state = sourceState(source, strict);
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
        JavapCache.IndexKey key = new JavapCache.IndexKey("classes", labels, byteHashes, shape);
        JavapCache.Acquired acquired = JavapCache.instance().acquire(key, states,
                () -> buildClasses(list, walkOpts, strings, refs));
        return openResult(acquired);
    }

    /**
     * The rows of an index - no walk, no re-parse.
     *
     * @param handle the handle {@code javap.open} returned (or the result object)
     * @param options {@code contains}, {@code name}, {@code package}, {@code include},
     *                {@code exclude}, {@code sort}, {@code maxRows}
     * @return the matching rows and how many there were
     */
    public static Map<String, Object> rows(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "contains", "name", "package", "include", "exclude", "sort",
                "maxRows");
        JavapCache.Entry entry = entryOf(handle);
        ClassIndexBuild build = buildOf(entry);
        ClassIndex index = build.index();
        String contains = opts.string("contains");
        String needle = contains == null ? null : contains.toLowerCase(Locale.ROOT);
        String nameGlob = opts.string("name");
        if (nameGlob != null) {
            Globs.requireSupported("name", nameGlob);
        }
        String packagePrefix = opts.string("package");
        List<String> include = globList(opts, "include");
        List<String> exclude = globList(opts, "exclude");
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_AGGREGATE, 1, MAX_AGGREGATE_LIMIT);
        Comparator<ClassIndex.Row> order = comparatorFor(sortOption(opts), index);

        List<ClassIndex.Row> matching = new ArrayList<>();
        for (ClassIndex.Row row : index.rows()) {
            if (matchesRow(row, needle, nameGlob, packagePrefix, include, exclude)) {
                matching.add(row);
            }
        }
        matching.sort(order);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ClassIndex.Row row : matching) {
            if (rows.size() >= maxRows) {
                break;
            }
            rows.add(rowMap(index, row));
        }
        List<String> notes = new ArrayList<>();
        if (matching.isEmpty() && (needle != null || nameGlob != null || packagePrefix != null
                || !include.isEmpty() || !exclude.isEmpty())) {
            notes.add(noMatchNote(index, entry.handle(), contains, nameGlob, packagePrefix, include,
                    exclude));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("returned", rows.size());
        result.put("total", matching.size());
        result.put("truncated", rows.size() < matching.size());
        result.put("rows", rows);
        markLowerBound(result, build, notes);
        result.put("notes", notes);
        return result;
    }

    /**
     * The note of an answer that matched nothing: what was asked, what comes closest and - when
     * the index itself is a lower bound - that the class may simply lie outside it.
     *
     * @param index   the class index the answer was read from
     * @param handle  the handle, for the message
     * @param contains the {@code contains} filter, may be {@code null}
     * @param nameGlob the {@code name} glob, may be {@code null}
     * @param packagePrefix the {@code package} prefix, may be {@code null}
     * @param include the {@code include} globs, may be empty
     * @param exclude the {@code exclude} globs, may be empty
     * @return the note (a sentence, no newline)
     */
    private static String noMatchNote(ClassIndex index, String handle, String contains,
            String nameGlob, String packagePrefix, List<String> include, List<String> exclude) {
        List<String> filters = new ArrayList<>();
        if (contains != null) {
            filters.add("contains='" + contains + "'");
        }
        if (nameGlob != null) {
            filters.add("name='" + nameGlob + "'");
        }
        if (packagePrefix != null) {
            filters.add("package='" + packagePrefix + "'");
        }
        if (!include.isEmpty()) {
            filters.add("include=" + include);
        }
        if (!exclude.isEmpty()) {
            filters.add("exclude=" + exclude);
        }
        StringBuilder note = new StringBuilder("no class matches " + String.join(", ", filters)
                + " in " + handle + " (" + index.size() + " classes)");
        String wanted = contains != null ? contains : nameGlob != null ? nameGlob : packagePrefix;
        List<String> near = index.nearestNames(wanted, MAX_LISTED_NAMES);
        if (!near.isEmpty()) {
            note.append(" - near: ").append(String.join(", ", near));
        }
        note.append("; 'contains' is case-insensitive, 'name'/'package' and the globs are not, and"
                + " a glob is matched against the entry name inside the archive"
                + " ('com/example/Foo.class')");
        return note.toString();
    }

    /**
     * The note of a capped index: how far it reaches and what raises the limit.
     *
     * @param build the index
     * @param held  how many classes the index holds
     * @return the note, or {@code null} when the index is complete
     */
    static String limitNoteText(ClassIndexBuild build, int held) {
        if (!build.truncated()) {
            return null;
        }
        if (build.totalKnown()) {
            return "a limit was reached: the index holds " + held + " of " + build.classEntries()
                    + " classes present - every answer read from it is a lower bound"
                    + " (lowerBound: true); raise maxClasses (default " + DEFAULT_OPEN_CLASSES
                    + ", max " + MAX_CLASSES_LIMIT + ") or maxClassBytes, or narrow the scope"
                    + " with include/exclude (an array of globs is one scope);"
                    + " javap.scan({contains: ...}) probes a source without an index";
        }
        return "a limit stopped the walk: the index holds " + held
                + " classes, more are present - open with {countAll: true} to count them";
    }

    /**
     * Marks an answer that was computed from a capped index.
     *
     * <p>
     * {@code javap.open} says once that its index is a lower bound - an answer of a later call has
     * to say it too: a {@code total: 0} from a capped index is no proof that the class is absent,
     * and that is exactly how a capped index gets read wrong.
     * </p>
     *
     * @param result the answer (gets {@code lowerBound})
     * @param build  the index it was answered from
     * @param notes  the note list of the answer
     */
    static void markLowerBound(Map<String, Object> result, ClassIndexBuild build,
            List<String> notes) {
        result.put("lowerBound", build.truncated());
        if (build.truncated()) {
            notes.add("the index is a lower bound: " + truncationText(build));
        }
    }

    /**
     * @param build a capped index
     * @return how far the index reaches, as a phrase
     */
    static String truncationText(ClassIndexBuild build) {
        if (build.totalKnown()) {
            return "it holds " + build.index().size() + " of " + build.classEntries()
                    + " classes present (maxClasses/maxClassBytes was reached) - a class outside it"
                    + " looks absent";
        }
        return "it holds " + build.index().size() + " classes and a limit stopped the walk"
                + " (countAll: false) - a class outside it looks absent";
    }

    /**
     * The aggregates of an index - packages, duplicates, referenced classes, missing ones and (when
     * the index collected them) string constants.
     *
     * @param handle  the handle {@code javap.open} returned (or the result object)
     * @param options {@code kinds} (comma-separated, default the first four), {@code contains},
     *                {@code maxRows}
     * @return the selected aggregates
     */
    public static Map<String, Object> aggregates(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "kinds", "contains", "maxRows");
        JavapCache.Entry entry = entryOf(handle);
        ClassIndexBuild build = buildOf(entry);
        ClassIndex index = build.index();
        String contains = opts.string("contains");
        String needle = contains == null ? null : contains.toLowerCase(Locale.ROOT);
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_AGGREGATE, 1, MAX_AGGREGATE_LIMIT);
        List<String> kinds = kindsOption(opts);
        boolean capped = false;
        Map<String, Object> aggregates = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        for (String kind : kinds) {
            Aggregate aggregate;
            switch (kind) {
                case "packages" -> aggregate = filtered(packageAggregate(index, NO_CAP), needle,
                        maxRows);
                case "duplicates" -> aggregate = filtered(duplicateAggregate(index, NO_CAP), needle,
                        maxRows);
                case "referencedClasses" -> aggregate = filtered(
                        referencedAggregate(index, NO_CAP), needle, maxRows);
                case "missing" -> aggregate = filtered(missingAggregate(index, NO_CAP), needle,
                        maxRows);
                default -> {
                    if (!build.strings()) {
                        // A state the caller can fix, not a malformed argument - same class of
                        // answer as an evicted handle.
                        throw new JsUserRuntimeException("The index " + entry.handle()
                                + " was built without string constants - open the sources with"
                                + " {strings: true} (javap.open).");
                    }
                    aggregate = filtered(stringAggregate(index, NO_CAP), needle, maxRows);
                    if (index.stringsTruncated()) {
                        notes.add("string constants are a lower bound: at most "
                                + MAX_DISTINCT_SCAN_STRINGS + " distinct values are collected");
                    }
                }
            }
            aggregates.put(kind, aggregate.rows());
            capped = capped || aggregate.capped();
        }
        if (capped) {
            notes.add("aggregate lists are capped at maxRows=" + maxRows
                    + " - a shortened list is a lower bound");
        }
        if (needle != null && aggregates.values().stream()
                .allMatch(rows -> ((List<?>) rows).isEmpty())) {
            notes.add(noMatchNote(index, entry.handle(), contains, null, null, List.of(),
                    List.of()));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("aggregates", aggregates);
        result.put("truncated", capped);
        markLowerBound(result, build, notes);
        result.put("notes", notes);
        return result;
    }

    /**
     * One class of an index, re-read from its source - the detail view behind {@code javap.rows}.
     *
     * <p>
     * The entry is read through the archive module ({@code JsArchive.entryBytes}), i.e. via the
     * central directory of every level - measured 5 ms for a class inside a nested jar, where a
     * streaming walk would need seconds. The result is exactly what
     * {@code javap.pool("app.jar#com/example/Util.class")} returns, plus {@code fromIndex}.
     * </p>
     *
     * @param handle    the handle {@code javap.open} returned (or the result object)
     * @param className the class in internal or dotted form - one name, no glob (a glob is
     *                  {@code javap.rows})
     * @param options   the options of {@code javap.pool} ({@code utf8}, {@code names},
     *                  {@code decoded}, {@code strings}, {@code refs}, {@code maxRefs},
     *                  {@code maxStrings})
     * @return the pool of that class
     */
    public static Map<String, Object> pool(String handle, String className,
            Map<String, Object> options) {
        JavapCache.Entry entry = entryOf(handle);
        ClassIndex index = buildOf(entry).index();
        String internal = internalNameOf(className);
        int[] ids = index.classIdsOf(internal);
        if (ids.length == 0) {
            ClassIndexBuild build = buildOf(entry);
            String lowerBound = build.truncated()
                    ? " The index is a lower bound: " + truncationText(build) + "." : "";
            throw new JsUserRuntimeException("Class '" + className + "' is not in "
                    + entry.handle() + ". " + nearestClasses(index, internal) + lowerBound);
        }
        ClassIndex.Row row = index.row(ids[0]);
        String source = index.sourceOf(row.sourceId());
        if (source.startsWith("<bytes:")) {
            throw new JsUserRuntimeException("The index " + entry.handle() + " was built from bytes:"
                    + " a single class cannot be re-read - pass the class bytes to"
                    + " javap.pool(classBytes), or open a path.");
        }
        String displayPath = row.entry() == null ? source : source + "#" + row.entry();
        Map<String, Object> result = pool(displayPath, options);
        result.put("fromIndex", entry.handle());
        return result;
    }

    /**
     * The super chain and the known subtypes of a class, resolved inside the index.
     *
     * @param handle  the handle {@code javap.open} returned (or the result object)
     * @param options {@code className} (required), {@code up} (default true), {@code down}
     *                (default false), {@code maxRows}
     * @return the chain upwards, the direct subtypes downwards and the names the index lacks
     */
    public static Map<String, Object> hierarchy(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "className", "up", "down", "maxRows");
        String className = opts.string("className");
        if (className == null) {
            throw new IllegalArgumentException("Option 'className' is required - the class whose"
                    + " hierarchy you want, e.g. {className: 'com.example.Util'}");
        }
        boolean up = opts.bool("up", true);
        boolean down = opts.bool("down", false);
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_AGGREGATE, 1, MAX_AGGREGATE_LIMIT);
        JavapCache.Entry entry = entryOf(handle);
        ClassIndex index = buildOf(entry).index();

        List<Map<String, Object>> chain = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        boolean truncated = false;
        String current = internalNameOf(className);
        boolean first = true;
        while (current != null) {
            if (!first && !up) {
                break;
            }
            if (chain.size() >= maxRows) {
                truncated = true;
                break;
            }
            if (!seen.add(current)) {
                break; // valid bytecode has no cycle, but the index is cheap to protect
            }
            Map<String, Object> element = new LinkedHashMap<>();
            element.put("className", ClassFileReader.toDotted(current));
            int[] ids = index.classIdsOf(current);
            if (ids.length == 0) {
                element.put("found", false);
                missing.add(ClassFileReader.toDotted(current));
                chain.add(element);
                break;
            }
            ClassIndex.Row row = index.row(ids[0]);
            element.put("found", true);
            element.put("source", index.sourceOf(row.sourceId()));
            element.put("entry", row.entry());
            element.put("access", String.join(" ", ClassFile.accessFlagNames(row.accessFlags())));
            element.put("interfaces", dotted(row.interfaces()));
            chain.add(element);
            first = false;
            current = row.superName();
        }

        List<Map<String, Object>> subclasses = new ArrayList<>();
        if (down) {
            for (int classId : index.subtypesOf(internalNameOf(className))) {
                if (subclasses.size() >= maxRows) {
                    truncated = true;
                    break;
                }
                ClassIndex.Row row = index.row(classId);
                Map<String, Object> element = new LinkedHashMap<>();
                element.put("className", ClassFileReader.toDotted(row.internalName()));
                element.put("source", index.sourceOf(row.sourceId()));
                element.put("entry", row.entry());
                element.put("access", String.join(" ", ClassFile.accessFlagNames(row.accessFlags())));
                subclasses.add(element);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("className", ClassFileReader.toDotted(internalNameOf(className)));
        result.put("chain", chain);
        result.put("subclasses", subclasses);
        result.put("missing", missing);
        result.put("truncated", truncated);
        List<String> notes = new ArrayList<>();
        markLowerBound(result, buildOf(entry), notes);
        result.put("notes", notes);
        return result;
    }

    /**
     * Who references a class or a member, answered from the index (no walk).
     *
     * <p>
     * The query language is that of {@code javap.references(source, …)}: a class name or glob, or
     * {@code owner#name} / {@code owner#name:descriptor} for a member. From an index,
     * {@code totalRefs} counts (class, target) pairs - a class counts once per target it
     * references - while the stage-1 function counts constant-pool entries.
     * </p>
     *
     * @param handle  the handle {@code javap.open} returned (or the result object)
     * @param options {@code to} (required), {@code kind} ({@code class}, {@code method},
     *                {@code field}), {@code maxRows}
     * @return the referencing classes and a summary
     */
    public static Map<String, Object> referencesOfIndex(String handle, Map<String, Object> options) {
        Opts opts = new Opts(options, "javap", "to", "kind", "maxRows");
        String to = opts.string("to");
        if (to == null) {
            throw new IllegalArgumentException("Option 'to' is required - the class or member to"
                    + " look for, e.g. {to: 'javax/xml/bind/*'}");
        }
        String rawKind = opts.string("kind");
        String kind = rawKind == null ? "class" : rawKind.trim().toLowerCase(Locale.ROOT);
        if (!List.of("class", "method", "field").contains(kind)) {
            throw new IllegalArgumentException("Option 'kind' must be 'class', 'method' or 'field'"
                    + " (got '" + kind + "'). For a string constant ask"
                    + " javap.references(source, {to, kind: 'string'}).");
        }
        int maxRows = opts.intInRange("maxRows", DEFAULT_MAX_AGGREGATE, 1, MAX_AGGREGATE_LIMIT);
        JavapCache.Entry entry = entryOf(handle);
        ClassIndex index = buildOf(entry).index();

        Map<Integer, List<Map<String, Object>>> byClass = new LinkedHashMap<>();
        int totalRefs = 0;
        if ("class".equals(kind)) {
            String target = internalNameOf(to);
            List<String> targets;
            if (target.indexOf('*') >= 0 || target.indexOf('?') >= 0) {
                targets = new ArrayList<>();
                for (String candidate : index.referencedTargets()) {
                    if (Globs.matches(target, candidate)) {
                        targets.add(candidate);
                    }
                }
            } else {
                targets = List.of(target);
            }
            for (String candidate : targets) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("kind", "class");
                ref.put("name", candidate);
                totalRefs += addReferences(byClass, index.classesReferencing(candidate), ref);
            }
        } else {
            if (index.refs() != ClassIndex.Refs.ALL) {
                throw new JsUserRuntimeException("The index " + entry.handle() + " was built without"
                        + " member references - open the sources with {refs: 'all'}, or ask"
                        + " javap.references(source, {to, kind}) without an index.");
            }
            boolean methods = "method".equals(kind);
            String member = to.trim();
            int hash = member.indexOf('#');
            String wanted = hash < 0 ? member
                    : internalNameOf(member.substring(0, hash)) + member.substring(hash);
            for (String candidate : index.memberTargetNames()) {
                if (!candidate.equals(wanted) && !candidate.startsWith(wanted + ":")) {
                    continue;
                }
                if (methods != "method".equals(memberKind(candidate))) {
                    continue;
                }
                totalRefs += addReferences(byClass,
                        index.classesReferencingMember(candidate), memberRefRow(candidate));
            }
        }

        List<Integer> order = new ArrayList<>(byClass.keySet());
        order.sort(Comparator.comparing(classId -> index.row(classId).internalName()));
        List<Map<String, Object>> classes = new ArrayList<>();
        for (Integer classId : order) {
            if (classes.size() >= maxRows) {
                break;
            }
            ClassIndex.Row row = index.row(classId);
            Map<String, Object> element = new LinkedHashMap<>();
            element.put("source", index.sourceOf(row.sourceId()));
            element.put("entry", row.entry());
            element.put("className", ClassFileReader.toDotted(row.internalName()));
            element.put("refs", byClass.get(classId));
            classes.add(element);
        }

        Map<String, Integer> packages = new LinkedHashMap<>();
        Map<String, Integer> byKind = new LinkedHashMap<>();
        byKind.put("class", 0);
        byKind.put("method", 0);
        byKind.put("field", 0);
        for (Map.Entry<Integer, List<Map<String, Object>>> element : byClass.entrySet()) {
            packages.merge(ClassIndex.packageOf(index.row(element.getKey()).internalName()), 1,
                    Integer::sum);
            for (Map<String, Object> ref : element.getValue()) {
                byKind.merge(String.valueOf(ref.get("kind")), 1, Integer::sum);
            }
        }
        List<Map<String, Object>> byPackage = new ArrayList<>();
        for (Map.Entry<String, Integer> element : packages.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", ClassFileReader.toDotted(element.getKey()));
            row.put("classes", element.getValue());
            byPackage.add(row);
        }
        byPackage.sort(Comparator.comparing((Map<String, Object> row) ->
                String.valueOf(row.get("name"))));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("referencingClasses", byClass.size());
        summary.put("byPackage", byPackage);
        summary.put("byKind", byKind);

        Map<String, Object> query = new LinkedHashMap<>();
        query.put("to", to);
        query.put("kind", kind);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("query", query);
        result.put("matched", byClass.size());
        result.put("totalRefs", totalRefs);
        result.put("classes", classes);
        result.put("summary", summary);
        result.put("truncated", classes.size() < byClass.size());
        List<String> notes = new ArrayList<>();
        markLowerBound(result, buildOf(entry), notes);
        result.put("notes", notes);
        return result;
    }

    /**
     * Books the classes that reference one target.
     *
     * @param byClass  class id to the references found in that class
     * @param classIds the referencing classes
     * @param ref      the reference row to add
     * @return how many pairs were added
     */
    private static int addReferences(Map<Integer, List<Map<String, Object>>> byClass, int[] classIds,
            Map<String, Object> ref) {
        for (int classId : classIds) {
            byClass.computeIfAbsent(classId, key -> new ArrayList<>()).add(ref);
        }
        return classIds.length;
    }

    /**
     * @param memberTarget {@code owner#name:descriptor}
     * @return the member reference row
     */
    private static Map<String, Object> memberRefRow(String memberTarget) {
        int hash = memberTarget.indexOf('#');
        int colon = memberTarget.indexOf(':', hash + 1);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("owner", memberTarget.substring(0, hash));
        row.put("name", memberTarget.substring(hash + 1, colon));
        row.put("descriptor", memberTarget.substring(colon + 1));
        row.put("kind", memberKind(memberTarget));
        return row;
    }

    /**
     * @param memberTarget {@code owner#name:descriptor}
     * @return {@code method} when the descriptor is a method descriptor, else {@code field}
     */
    private static String memberKind(String memberTarget) {
        int hash = memberTarget.indexOf('#');
        int colon = hash < 0 ? -1 : memberTarget.indexOf(':', hash);
        String descriptor = colon < 0 ? "" : memberTarget.substring(colon + 1);
        return descriptor.startsWith("(") ? "method" : "field";
    }

    /**
     * @param className internal or dotted class name
     * @return the internal form
     */
    private static String internalNameOf(String className) {
        return className.trim().replace('.', '/');
    }

    /**
     * @param index   the index
     * @param wanted  the internal name that was not found
     * @return a hint naming classes with the same simple name
     */
    private static String nearestClasses(ClassIndex index, String wanted) {
        String simple = simpleName(wanted);
        List<String> candidates = new ArrayList<>();
        for (ClassIndex.Row row : index.rows()) {
            if (simpleName(row.internalName()).equals(simple)) {
                candidates.add(ClassFileReader.toDotted(row.internalName()));
                if (candidates.size() >= MAX_LISTED_NAMES) {
                    break;
                }
            }
        }
        if (candidates.isEmpty()) {
            return "javap.rows(handle, {contains: ...}) lists the names the index has.";
        }
        return "Nearest: " + String.join(", ", candidates) + ".";
    }

    /**
     * @param name a class name in internal or dotted form
     * @return its simple name (without package and outer class)
     */
    private static String simpleName(String name) {
        int cut = Math.max(name.lastIndexOf('/'),
                Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')));
        return cut < 0 ? name : name.substring(cut + 1);
    }

    /**
     * @return the cache status: budgets, counters and one row per live handle
     */
    public static Map<String, Object> cacheStatus() {
        return new LinkedHashMap<>(JavapCache.instance().status());
    }

    /**
     * Drops one index.
     *
     * @param handle the handle
     * @return the freed bytes
     */
    public static Map<String, Object> close(String handle) {
        JavapCache.Entry entry = entryOf(handle);
        long freed = JavapCache.instance().close(entry.handle());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("closed", true);
        result.put("freedBytes", freed);
        return result;
    }

    /**
     * Drops every index.
     *
     * @return how many handles were dropped and how many bytes were freed
     */
    public static Map<String, Object> clearCache() {
        Map<String, Object> before = JavapCache.instance().status();
        long freed = JavapCache.instance().clear();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handles", ((Number) before.get("handlesOpen")).longValue());
        result.put("freedBytes", freed);
        return result;
    }

    /**
     * Drops the indexes that were not retained because they exceed the cache budget. Called by the
     * tool when a JavaScript call ends - such a handle is valid for its own call only.
     *
     * <p>
     * Shared with the {@code javaxref} namespace: both open indexes in the same cache, so both have
     * to release what was not retained.
     * </p>
     *
     * @return the number of dropped indexes
     */
    public static int releaseTransientIndexes() {
        return JavapCache.instance().releaseTransient();
    }

    /**
     * @param sources the caller's sources
     * @return the same list, checked
     * @throws IllegalArgumentException if it is empty or holds something else than paths and bytes
     */
    private static List<Object> requireSources(List<Object> sources) {
        if (sources == null || sources.isEmpty()) {
            throw new IllegalArgumentException("sources must not be empty - expected a path, an"
                    + " archive display path, class or archive bytes, or an array of those");
        }
        for (Object source : sources) {
            if (source == null) {
                throw new IllegalArgumentException("sources must not contain null");
            }
            if (!(source instanceof String) && !(source instanceof byte[])) {
                throw new IllegalArgumentException("Unsupported source type "
                        + source.getClass().getSimpleName() + " - expected a path (string) or class"
                        + "/archive bytes (Uint8Array)");
            }
        }
        return sources;
    }

    /**
     * Reads the identity of one source: the size and modification time of the file the source
     * addresses (the outermost archive for a display path), plus a content hash when asked for.
     *
     * @param source a path (string) or byte array
     * @param strict true to add a sha256 of the content (a full read per call)
     * @return the identity data
     */
    static JavapCache.SourceState sourceState(Object source, boolean strict) {
        byte[] data = source instanceof byte[] ? (byte[]) source : null;
        if (data != null) {
            return JavapCache.SourceState.ofBytes("<bytes:" + data.length + ">", data.length,
                    sha256(data));
        }
        String label = ((String) source).trim();
        Path file = outerFile(label);
        if (file == null) {
            // No file to re-check (a directory, or a source that fails later): the walk says why.
            return JavapCache.SourceState.ofPath(label, 0L, 0L, null);
        }
        return JavapCache.SourceState.ofPath(label, fileSizeOrZero(file), lastModifiedMillis(file),
                strict ? sha256(file) : null);
    }

    /**
     * @param label a path or a display path ({@code app.ear#WEB-INF/lib/x.jar})
     * @return the outermost regular file the label addresses, or {@code null}
     */
    private static Path outerFile(String label) {
        Path whole;
        try {
            whole = JsFileSystem.resolveSafePath(label);
        } catch (JsUserRuntimeException | IllegalArgumentException e) {
            // Not addressable as a project file - maybe a display path, which is split below.
            whole = null;
        }
        if (whole != null && Files.isRegularFile(whole)) {
            return whole;
        }
        int separator = label.indexOf(JsArchive.ARCHIVE_SEPARATOR);
        if (separator > 0) {
            try {
                Path head = JsFileSystem.resolveSafePath(label.substring(0, separator));
                return Files.isRegularFile(head) ? head : null;
            } catch (JsUserRuntimeException | IllegalArgumentException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * @param file a file
     * @return its modification time in milliseconds, 0 when it cannot be read (logged)
     */
    private static long lastModifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            LOG.debug("Failed to read the modification time of {}: {}", file, e.getMessage());
            return 0L;
        }
    }

    /**
     * @param data bytes
     * @return the sha256 of the bytes, lower-case hex
     */
    private static String sha256(byte[] data) {
        return HexFormat.of().formatHex(newDigest().digest(data));
    }

    /**
     * @param file a file
     * @return the sha256 of its content, lower-case hex
     */
    private static String sha256(Path file) {
        MessageDigest digest = newDigest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) > 0) {
                digest.update(buffer, 0, count);
            }
        } catch (IOException e) {
            LOG.error("Failed to read {} for a content hash", file, e);
            throw new JsUserRuntimeException("Failed to read " + JsFileSystem.toRelative(file)
                    + " for the content hash: " + e.getMessage(), e);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * @return a SHA-256 digest
     */
    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available in this JVM", e);
        }
    }

    /**
     * @param opts the caller's options; {@code refs} is absent, {@code false}, {@code "class"} or
     *             {@code "all"}
     * @return the level of the reverse index
     */
    static ClassIndex.Refs refsOption(Opts opts) {
        Object value = opts.value("refs");
        if (value == null) {
            return ClassIndex.Refs.CLASS;
        }
        if (value instanceof Boolean flag) {
            return flag ? ClassIndex.Refs.CLASS : ClassIndex.Refs.NONE;
        }
        if (value instanceof String text) {
            String level = text.trim().toLowerCase(Locale.ROOT);
            switch (level) {
                case "class" -> {
                    return ClassIndex.Refs.CLASS;
                }
                case "none", "false" -> {
                    return ClassIndex.Refs.NONE;
                }
                case "all" -> {
                    return ClassIndex.Refs.ALL;
                }
            }
        }
        throw new IllegalArgumentException("Option 'refs' must be false, 'class' or 'all' (got '"
                + value + "')");
    }

    /**
     * @return the canonical text of the options that shape an index (part of the cache key)
     */
    static String shapeOf(int nestedDepth, List<String> include, List<String> exclude,
            int maxClasses, long maxClassBytes, boolean countAll, boolean strings,
            ClassIndex.Refs refs) {
        return "nested=" + nestedDepth
                + ";include=" + (include.isEmpty() ? "-" : String.join(",", include))
                + ";exclude=" + (exclude.isEmpty() ? "-" : String.join(",", exclude))
                + ";maxClasses=" + maxClasses
                + ";maxClassBytes=" + maxClassBytes
                + ";countAll=" + countAll
                + ";strings=" + strings
                + ";refs=" + refs.name();
    }

    /**
     * Walks the sources into an index - the builder the cache runs (once per key).
     *
     * @param sources   the sources
     * @param walkOpts  the walk options
     * @param strings   true to collect string constants
     * @param refs      the level of the reverse index
     * @return the built index and the walk's findings
     */
    private static ClassIndexBuild buildClasses(List<Object> sources, ClassWalker.Options walkOpts,
            boolean strings, ClassIndex.Refs refs) {
        long started = System.currentTimeMillis();
        ClassIndex index = new ClassIndex(strings, MAX_DISTINCT_SCAN_STRINGS, refs);
        ClassWalker walker = new ClassWalker(walkOpts);
        walker.walkAll(sources, (archive, entry, data) -> {
            index.add(archive, entry, ClassFileReader.parse(data));
            return true;
        });
        long walkMillis = System.currentTimeMillis() - started;
        if (strings && index.stringsTruncated()) {
            walker.note("string constants are a lower bound: at most " + MAX_DISTINCT_SCAN_STRINGS
                    + " distinct values are collected");
        }
        boolean totalKnown = !walker.truncated() || !walker.stopped();
        return new ClassIndexBuild(index, List.copyOf(walker.walked()), walker.archiveRows(),
                walker.failed(), walker.notes(), walker.truncated(), totalKnown, strings,
                walker.classEntries(), walker.classBytes(), walkMillis, index.memoryBytesEstimate());
    }

    /**
     * @param acquired the cache result
     * @return the summary {@code javap.open} reports
     */
    private static Map<String, Object> openResult(JavapCache.Acquired acquired) {
        JavapCache.Entry entry = acquired.entry();
        ClassIndexBuild build = buildOf(entry);
        ClassIndex index = build.index();
        List<String> notes = new ArrayList<>(build.notes());
        String limitNote = limitNoteText(build, index.size());
        if (limitNote != null) {
            notes.add(limitNote);
        }
        String oversize = JavapCache.oversizeNote(entry);
        if (oversize != null) {
            notes.add(oversize);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("handle", entry.handle());
        result.put("sources", build.sources());
        result.put("identity", identityRows(entry));
        result.put("classes", index.size());
        result.put("classesPresent", build.totalKnown() ? build.classEntries() : null);
        result.put("totalKnown", build.totalKnown());
        result.put("classBytes", build.classBytes());
        result.put("parsed", index.size());
        result.put("failed", build.failed());
        result.put("archives", build.archives());
        result.put("hasStrings", build.strings());
        result.put("hasRefs", switch (index.refs()) {
            case NONE -> "false";
            case CLASS -> "class";
            case ALL -> "all";
        });
        Map<String, Object> refIndex = new LinkedHashMap<>();
        refIndex.put("targets", index.referencedNameCount());
        refIndex.put("pairs", index.referencePairs());
        if (index.refs() == ClassIndex.Refs.ALL) {
            refIndex.put("memberTargets", index.memberTargetCount());
            refIndex.put("memberPairs", index.memberPairs());
        }
        result.put("refIndex", refIndex);
        result.put("memoryBytes", entry.state().memoryBytes());
        result.put("cached", entry.state().cached());
        result.put("exceedsBudget", entry.state().exceedsBudget());
        result.put("reused", acquired.outcome() == JavapCache.Outcome.REUSED);
        result.put("reparsed", acquired.outcome() == JavapCache.Outcome.REPARSED);
        // walkMillis is what THIS call spent walking (0 for a reused index); buildMillis is how
        // long the build that produced the index took (a fact about the index, not about the call).
        result.put("walkMillis",
                acquired.outcome() == JavapCache.Outcome.REUSED ? 0L : build.walkMillis());
        result.put("buildMillis", entry.state().buildMillis());
        result.put("truncated", build.truncated());
        result.put("lowerBound", build.truncated());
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
     * @param handle a handle or nothing usable
     * @return the live entry
     * @throws JsUserRuntimeException if the handle is unknown, evicted, closed or cleared
     */
    private static JavapCache.Entry entryOf(String handle) {
        return JavapCache.instance().get(handle);
    }

    /**
     * @param entry a live entry
     * @return its class-level payload (a code index answers the class questions as well)
     */
    private static ClassIndexBuild buildOf(JavapCache.Entry entry) {
        if (entry.state().payload() instanceof ClassIndexBuild build) {
            return build;
        }
        if (entry.state().payload() instanceof CodeIndexBuild code) {
            // One walk, two views: a code handle answers rows/hierarchy/references/pool too.
            return code.classBuild();
        }
        throw new IllegalStateException("The index " + entry.handle() + " holds a payload of level '"
                + entry.state().payload().level() + "', not a class index.");
    }

    /**
     * @param opts the caller's options
     * @return the row order, {@code entry} by default
     */
    private static String sortOption(Opts opts) {
        String sort = opts.string("sort");
        if (sort == null) {
            return "entry";
        }
        String key = sort.startsWith("-") ? sort.substring(1) : sort;
        if (!ROW_SORTS.contains(key)) {
            throw new IllegalArgumentException("Unknown sort '" + sort + "'. Valid: "
                    + String.join(", ", ROW_SORTS) + " (a leading '-' sorts descending).");
        }
        return sort;
    }

    /**
     * @param sort  a validated sort ({@code entry} or {@code -entry} etc.)
     * @param index the index (for the {@code source} order)
     * @return the comparator
     */
    private static Comparator<ClassIndex.Row> comparatorFor(String sort, ClassIndex index) {
        boolean descending = sort.startsWith("-");
        String key = descending ? sort.substring(1) : sort;
        Comparator<ClassIndex.Row> primary = switch (key) {
            case "className" -> Comparator.comparing(ClassIndex.Row::internalName);
            case "classRefs" -> Comparator.comparingInt(ClassIndex.Row::classRefs);
            case "memberRefs" -> Comparator.comparingInt(ClassIndex.Row::memberRefs);
            case "strings" -> Comparator.comparingInt(ClassIndex.Row::stringCount);
            case "source" -> Comparator.comparing(
                    (ClassIndex.Row row) -> index.sourceOf(row.sourceId()));
            case "entry" -> Comparator.comparing(JsJavap::entryName);
            default -> throw new IllegalStateException("Unhandled sort '" + key + "'");
        };
        if (descending) {
            primary = primary.reversed();
        }
        if ("entry".equals(key)) {
            return primary;
        }
        // The tie-break stays ascending: a descending sort is still deterministic and readable.
        return primary.thenComparing(JsJavap::entryName);
    }

    /**
     * @param row a row
     * @return its entry name, "" for a class-file source
     */
    private static String entryName(ClassIndex.Row row) {
        return row.entry() == null ? "" : row.entry();
    }

    /**
     * @param row            a row
     * @param needle         lower-case substring of the entry or class name, may be {@code null}
     * @param nameGlob       glob on the class name (internal or dotted form), may be {@code null}
     * @param packagePrefix  package prefix (internal or dotted form), may be {@code null}
     * @param include        entry-name globs a row has to match (one of them), may be empty
     * @param exclude        entry-name globs a row must not match (none of them), may be empty
     * @return true when the row passes the filters
     */
    private static boolean matchesRow(ClassIndex.Row row, String needle,
            String nameGlob, String packagePrefix, List<String> include, List<String> exclude) {
        String entry = entryName(row);
        if (!Globs.matchesAny(include, entry)) {
            return false;
        }
        if (!exclude.isEmpty() && Globs.matchesAny(exclude, entry)) {
            return false;
        }
        if (needle != null) {
            String dotted = ClassFileReader.toDotted(row.internalName());
            if (!entry.toLowerCase(Locale.ROOT).contains(needle)
                    && !row.internalName().toLowerCase(Locale.ROOT).contains(needle)
                    && !dotted.toLowerCase(Locale.ROOT).contains(needle)) {
                return false;
            }
        }
        if (nameGlob != null) {
            String dotted = ClassFileReader.toDotted(row.internalName());
            if (!Globs.matches(nameGlob, row.internalName()) && !Globs.matches(nameGlob, dotted)) {
                return false;
            }
        }
        if (packagePrefix != null) {
            String prefix = packagePrefix.replace('.', '/');
            if (!prefix.isEmpty() && !prefix.endsWith("/")) {
                prefix = prefix + "/";
            }
            if (!row.internalName().startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param opts the caller's options
     * @return the requested aggregate kinds (comma-separated string), default the first four
     */
    private static List<String> kindsOption(Opts opts) {
        String raw = opts.string("kinds");
        if (raw == null) {
            return List.of("packages", "duplicates", "referencedClasses", "missing");
        }
        List<String> kinds = new ArrayList<>();
        for (String part : raw.split(",")) {
            String kind = part.trim();
            if (kind.isEmpty()) {
                continue;
            }
            if (!AGGREGATE_KINDS.contains(kind)) {
                throw new IllegalArgumentException("Unknown aggregate kind '" + kind
                        + "'. Valid kinds: " + String.join(", ", AGGREGATE_KINDS) + ".");
            }
            if (!kinds.contains(kind)) {
                kinds.add(kind);
            }
        }
        if (kinds.isEmpty()) {
            throw new IllegalArgumentException("Option 'kinds' names no aggregate. Valid kinds: "
                    + String.join(", ", AGGREGATE_KINDS) + ".");
        }
        return kinds;
    }

    /**
     * Cuts an aggregate list to the cap after filtering it (filter first, then cap - a cap and then
     * a filter would report fewer rows than it could).
     *
     * @param full    the complete, sorted list
     * @param needle  lower-case substring of {@code name}, {@code className} or {@code value}
     * @param maxRows cap
     * @return the (possibly filtered and shortened) aggregate
     */
    private static Aggregate filtered(Aggregate full, String needle, int maxRows) {
        if (needle == null) {
            return cap(full.rows(), maxRows);
        }
        List<Map<String, Object>> matching = new ArrayList<>();
        for (Map<String, Object> row : full.rows()) {
            for (String field : List.of("name", "className", "value")) {
                Object value = row.get(field);
                if (value != null && String.valueOf(value).toLowerCase(Locale.ROOT).contains(needle)) {
                    matching.add(row);
                    break;
                }
            }
        }
        return cap(matching, maxRows);
    }

    // ========================================================================
    // Help / documentation
    // ========================================================================

    /**
     * Returns a help text describing the JS javap API with usage examples.
     *
     * @return help text as a multi-line string
     */
    public static String help() {
        return """
                JS Javap API (namespace 'javap')
                ================================

                Disassembles Java class files (.class) with the javap tool of the JDK, and reads
                their constant pool with its own parser (no process, no temporary file, works on a
                plain JRE).
                The source is a file path relative to the project base directory, a byte array
                (e.g. an entry extracted with archive.*) or an archive display path - a class
                inside one or more archives, addressed without unpacking anything.

                javap.disassemble(source, command, outputPath)
                    source       - .class file path (string), bytes (Uint8Array / array 0-255) or
                                   a display path 'outer.ear#inner.war#x.jar#com/example/Foo.class'
                                   ('#' separates the archive levels, as in search and xml).
                                   The input must start with the class magic 0xCAFEBABE; native
                                   binaries and archives are rejected (the error names the way).
                    command      - 'bytecode' (default): javap -c -p -constants (full bytecode,
                                   incl. private members and constant values)
                                   'structure'          : javap -protected (public/protected API)
                                   'verbose'            : javap -verbose -p (constant pool,
                                                          flags, StackMapTable, line numbers)
                    outputPath   - generated disassembly file (e.g. "Foo.bytecode.txt"),
                                   relative to the project base directory.

                Returns a map: {outputFile, classFile, source, sourceBytes, command, javap,
                exitCode, bytesWritten, classVersion} - 'classVersion' is e.g. "61.0 (Java 17)",
                'source' says how the class was addressed (path, display path or "<bytes:N>").
                For a byte-array or display-path source an intermediate '<stem>.class' is created
                next to the output file and kept on success; the archives themselves are never
                written out.

                javap.classes(source[, options])
                    source       - archive path, display path ('app.ear#admin.war#WEB-INF/lib
                                   /x.jar') or archive bytes (Uint8Array).
                    options      - maxEntries (default 2000, max 50000),
                                   contains  - case-insensitive substring of the entry name or
                                               the class name, e.g. 'Controller'
                Returns {source, entries, total, returned, truncated, classes:
                [{entry, className, size}], notes} - the .class entries of that archive, sorted by
                entry name, ready to feed back into javap.disassemble(source + '#' + c.entry).
                One archive LEVEL is listed: an ear whose classes sit in the war reports total: 0
                and a note names the nested archives on that level - address one as
                'app.ear#admin.war' or use javap.scan({nested: true}).

                ---- Constant pool, scans and reverse lookups (no JDK needed) ----
                The reader below parses the class file itself: no javap process, no intermediate
                file, nothing written. It works on a plain JRE, and over thousands of classes it is
                orders of magnitude faster than starting javap per class.

                javap.pool(source[, options])
                    source       - ONE .class: a path, class bytes, or a display path
                                   ('app.jar#BOOT-INF/lib/x.jar#com/example/Foo.class').
                    options      - utf8 (default false: the raw string table),
                                   strings (default true: the string constants),
                                   refs (default true: classRefs and memberRefs),
                                   names (default false: the NameAndType list),
                                   decoded (default false: add decoded descriptors),
                                   maxRefs (default 4096), maxStrings (default 4096).
                    Returns {source, internalName, className, superClass, interfaces,
                    classVersion, majorVersion, minorVersion, accessFlags: {raw, names},
                    counts: {entries, slots, utf8, class, string, integer, float, long, double,
                    fieldRef, methodRef, interfaceMethodRef, nameAndType, methodHandle,
                    methodType, dynamic, invokeDynamic, module, package},
                    classRefs: ['java/lang/Object', ...], memberRefs:
                    [{owner, name, descriptor, kind: 'method'|'interface'|'field'|'dynamic'}],
                    strings: [...], handleKinds: {invokeStatic: 2}, truncated}.
                    counts.entries is the number of stored entries, counts.slots is
                    constant_pool_count-1 (a long/double takes two slots) - exactly what
                    'javap -verbose' prints, so the two can be compared.
                    'pool' is for one class; a whole archive is javap.scan.

                javap.scan(sources[, options])
                    sources      - one source or an array of them: archive paths, display paths
                                   ('app.ear#admin.war'), class-file paths, byte arrays.
                    options      - include / exclude: entry-name globs, a string or an array
                                   (an array is ONE scope: it matches when any pattern does).
                                   '*' does not cross '/', '**' does, '?' is one character;
                                   matched against the entry name INSIDE the innermost archive
                                   ('com/example/Foo.class', no archive prefix). '{a,b}', 'a,b'
                                   and '[abc]' are refused - they are no syntax here, and taken
                                   literally they would silently match nothing in a walk whose
                                   notes then say that every entry was rejected.
                                   contains (case-insensitive substring),
                                   rows (default false: per-class rows), strings (default false:
                                   the string histogram), refs (default true: the referencedClasses
                                   aggregate; false only leaves it out of the result - the walk
                                   counts references anyway), missing (default false: referenced
                                   but not scanned classes), nested (default false: also scan
                                   embedded jars/wars/ears/zips - streamed, nothing is extracted
                                   or materialized), nestedDepth (default 2, max 3),
                                   maxClasses (default 5000, max 300000), maxClassBytes
                                   (default 2 GiB - bytes READ, not kept), maxAggregate
                                   (default 200, max 5000).
                    Returns {sources, archives: [{source, classes, classBytes}], classesSeen,
                    classBytes, parsed, failed: [{source, entry, reason}], rows (on request),
                    aggregates: {packages, referencedClasses, duplicates, missing, strings},
                    truncated, notes}.
                    'duplicates' is the class-path hunt: one FQCN in two jars. A broken class or
                    one from a newer JDK shows up in 'failed' (with the reason); it never ends the
                    call. Hitting maxClasses/maxClassBytes stops the walk and says so in 'notes'
                    and 'truncated' - a shortened scan is a lower bound.

                javap.references(source, {to, kind}[, options])
                    to           - what to look for: a class name ('javax/xml/bind/Context',
                                   'javax/xml/bind/*'), a member ('com/example/Util#add',
                                   'com/example/Util#add:(I)V'), or a string constant.
                    kind         - 'class' (default), 'method', 'field', 'string', 'any'.
                    Returns {query, matched, totalRefs, classes: [{source, entry, className,
                    refs: [{kind, name} | {owner, name, descriptor, kind} | {kind, value}]}],
                    summary: {referencingClasses, byPackage, byKind}, classesSeen, failed,
                    truncated, notes}. All scan options apply; the cap is taken as 'maxRows'
                    (both forms of references then read alike), 'maxAggregate' still works.
                    This is a DIRECT reference list: virtual dispatch is not resolved and nothing
                    is propagated.

                ---- Index cache: many questions about the same jars (one walk, then fast) ----
                A big jar costs seconds per walk. javap.open walks it once and keeps an INDEX
                (class rows, the aggregates and - on request - the reverse reference index; the
                class bytes are not kept). Every later question about the same sources is then
                answered from the index in milliseconds.

                javap.open(sources[, options])          -> {handle, ...}
                    sources      - as in javap.scan: paths, display paths, class/archive bytes,
                                   or an array of those.
                    options      - nested (default false), nestedDepth (default 2, max 3),
                                   include / exclude (entry-name globs, a string or an array -
                                   the scope of the index, same syntax as in javap.scan),
                                   maxClasses (default 200000, max 300000 - a large EAR of 83 500
                                   classes is covered without an option; a class index costs
                                   ~0.9 KiB per class, a code index ~2.4 KiB - raise
                                   -Dmcp.js.javap.cache.mb for one above 256 MiB),
                                   maxClassBytes (default 2 GiB, bytes READ not kept),
                                   countAll (default true: after a limit the walk continues and
                                   COUNTS the remaining classes, so the result can say how many
                                   are present; false stops at the limit),
                                   strings (default true: string constants),
                                   refs (default 'class': who references a class; 'all': also
                                   who references a member - much more memory; false: neither),
                                   strict (default false: a content hash instead of size+mtime).
                    Returns {handle, sources, identity: [{source, size, mtimeMillis, sha256,
                    rereadable}], classes, classesPresent, totalKnown, classBytes, parsed,
                    failed, archives, hasStrings, hasRefs, refIndex: {targets, pairs[,
                    memberTargets, memberPairs]}, memoryBytes, cached, exceedsBudget, reused,
                    reparsed, walkMillis, buildMillis, truncated, lowerBound, notes}.
                    The same sources with the same options give the SAME handle and cost no
                    walk ('reused: true'); a changed file is re-read and the handle stays valid
                    ('reparsed: true'). A source is re-checked on every access (size and
                    modification time; 'strict' adds a content hash).
                    'classes' is what the index holds, 'classesPresent' how many class entries
                    are there (equal unless a limit was hit - then the note names both numbers,
                    and every later answer carries lowerBound: true plus a note saying so: a
                    total: 0 or a found: false from a capped index is no proof of absence).
                    'truncated' and 'lowerBound' answer two questions: truncated means a LIST of
                    that answer is capped (maxRows, maxAggregate), lowerBound means the INDEX is;
                    open has no list to cap and carries both for the same fact.
                    An index above the cache budget is kept alone (or, with
                    -Dmcp.js.javap.cache.allowOversize=false, not at all) and says so in notes.

                javap.rows(handle[, options])           -> the per-class rows, no walk
                    options      - contains (case-insensitive substring of the entry or class
                                   name), name (glob on the CLASS name: 'com.example.*' or
                                   'com/example/*'), package (package prefix), include/exclude
                                   (entry-name globs), sort (entry (default), className,
                                   classRefs, memberRefs, strings, source; a leading '-' sorts
                                   descending), maxRows (default 200, max 5000).
                    Returns {handle, returned, total, truncated, rows: [{source, entry,
                    internalName, className, classVersion, access, superClass, interfaces,
                    counts: {classRefs, memberRefs, strings}}], lowerBound, notes}.
                    An empty answer says why: notes names the filters, the nearest class names
                    the index has, and that 'contains' is case-insensitive while 'name'/'package'
                    and the globs are not.
                    Sorting happens here on purpose: result arrays are read-only in JavaScript.

                javap.aggregates(handle[, options])     -> the set questions, no walk
                    options      - kinds (comma-separated: packages, duplicates,
                                   referencedClasses, missing, strings - default the first four;
                                   'strings' needs an index opened with strings: true),
                                   contains (case-insensitive filter on the produced name or
                                   value, applied BEFORE the cap), maxRows (default 200, max 5000).
                    Returns {handle, aggregates: {...}, truncated, lowerBound, notes} - the same
                    shapes as javap.scan; an empty answer names the filter it found nothing for.

                javap.hierarchy(handle, {className[, up, down, maxRows]})
                    className    - the class, internal ('com/example/Foo') or dotted form.
                    up           - default true: the super chain, resolved inside the index. A
                                   class the artifact does not contain ends the chain with
                                   found: false and is listed in 'missing' (normally
                                   java.lang.Object).
                    down         - default false: the classes that name it as their super class
                                   or as an implemented interface - DIRECTLY. A subtype of a
                                   subtype is not listed, and that is the trap: a question about
                                   "all implementations" needs the transitive closure, which is
                                   what javaxref.targetsOf / javaxref.entryPoints({interface})
                                   compute over the code index.
                    Returns {handle, className, chain: [{className, found, source, entry,
                    access, interfaces}], subclasses, missing, truncated, lowerBound, notes}.
                    found: false on a capped index is no proof: the note says the index is a
                    lower bound (javap.pool(...) on a capped index names it in the error too).

                javap.pool(handle, className[, options])
                    One class of the index, re-read from its source through the central
                    directory of every archive level (a class inside a nested jar costs
                    milliseconds instead of a walk). Same options and same result as
                    javap.pool(source#entry), plus 'fromIndex'. One name, no glob (a glob is
                    javap.rows).

                javap.references(handle, {to, kind[, maxRows]})
                    The reverse lookup, answered from the index: kind 'class' takes a class name
                    or a glob over the referenced names, 'method'/'field' a member
                    ('com/example/Util#add', optionally '...:descriptor'). Member questions need
                    an index opened with refs: 'all'.
                    Same result shape as javap.references(source, ...) - but totalRefs counts
                    (class, target) pairs here, while the source form counts constant-pool
                    entries. 'maxRows' caps the class list in both forms; an answer from an index
                    carries lowerBound and a note when the index itself is a lower bound.

                javap.cacheStatus()                     -> {budgetBytes, budgetEntries,
                                                           allowOversize, bytes, entries,
                                                           handlesOpen, hits, misses, waits,
                                                           builds, reparses, evictions, closed,
                                                           handles: [...]}
                javap.close(handle)                     -> {handle, closed, freedBytes}
                javap.clearCache()                      -> {handles, freedBytes}

                    Budgets (system properties, read per call, an invalid value is refused with
                    the property name):
                      -Dmcp.js.javap.cache.mb             byte budget (default 256, in MiB)
                      -Dmcp.js.javap.cache.entries        indexes kept (default 8)
                      -Dmcp.js.javap.cache.allowOversize  an index above the budget is kept
                                                          alone (default true); with false it
                                                          lives for the current call only
                    A handle that was evicted, closed or cleared is an error naming the sources
                    and the property - never stale data and never a silent re-walk.
                    Measured on a Spring Boot fat jar (49,423 classes, 111 archive levels):
                    open 6.8 s, a second open 2 ms, index ~43 MiB (~125 MiB with refs: 'all'),
                    rows/aggregates/hierarchy 8-45 ms, references 10-160 ms, pool(handle, name)
                    15 ms.

                Examples:
                    javap.disassemble("classes/Foo.class", "bytecode", "Foo.bytecode.txt");
                    javap.disassemble(classBytes, "structure", "Foo.structure.txt");
                    javap.disassemble(classBytes, null, "Foo.bytecode.txt");  // default: bytecode

                    // A Spring Boot fat jar: the library is an entry of the jar, and the class is
                    // an entry of that entry - no unpacking step in between.
                    var lib = "target/app.jar#BOOT-INF/lib/spring-core-7.0.8.jar";
                    var found = javap.classes(lib, { contains: 'SpringVersion' });
                    javap.disassemble(lib + '#' + found.classes[0].entry,
                                      'bytecode', 'spring-version.bytecode.txt');
                    // three levels deep, still one call:
                    javap.disassemble("src/test/resources/js/js-javap.dummy.ear#js-javap.zip"
                            + "#js-javap-test.jar#org/rogmann/mcp2sdk/js/JsJavapTest.class",
                            'bytecode', 'nested.bytecode.txt');

                    // with m2: the bytecode of a dependency, still without any unpacking
                    var c = m2.findClass('org.springframework.core.SpringVersion', 'pom.xml');
                    var b = m2.readEntry(c.artifact.gav, c.entry);      // the .class bytes
                    javap.disassemble(b, 'structure', 'spring-version.txt');

                    // constant pool of one class: who does it call, which strings does it use
                    var p = javap.pool('target/app.jar#BOOT-INF/classes/com/example/Util.class');
                    p.memberRefs.filter(m => m.owner.startsWith('javax/'));
                    p.strings.filter(s => s.indexOf('jdbc:') === 0);

                    // a whole fat jar in one call: packages, hot references, duplicate classes
                    var s = javap.scan(['target/app.jar'], { nested: true });
                    s.aggregates.referencedClasses.slice(0, 10);
                    s.aggregates.duplicates;

                    // who still uses a namespace we want to migrate away from?
                    javap.references('target/app.ear', { to: 'javax/xml/bind/*', nested: true })
                         .classes.map(c => c.className);

                    // many questions about the same jar: walk once, then answer from the index
                    var ix = javap.open(['target/app.jar'], { nested: true });
                    javap.rows(ix, { contains: 'Controller', sort: '-classRefs', maxRows: 10 });
                    javap.aggregates(ix, { kinds: 'duplicates,missing', maxRows: 10 });
                    javap.references(ix, { to: 'javax/xml/bind/*' }).classes.map(c => c.className);
                    javap.hierarchy(ix, { className: 'com.example.Util', down: true });
                    javap.pool(ix, 'com/example/Util');    // that one class, re-read in ~5 ms
                    javap.cacheStatus();                  // what is cached, and how much

                Requirements / notes:
                    disassemble needs javap, which is part of a JDK (not a plain JRE). It is
                    looked up on the PATH and, as a fallback, in java.home/bin of the running
                    server JVM. The command is started without a shell and only with fixed flags
                    (no caller arguments), and all paths are validated like in fs.* (no '..', no
                    paths outside the base).
                    pool/scan/references need no JDK at all: they read the class file themselves,
                    write nothing and start no process. Their walk streams one ZIP level at a
                    time, so a nested .ear -> .war -> .jar -> .class chain is read without
                    extracting or materializing anything; up to 3 nested levels are followed.
                    A class name can be written as the archive stores it ('com/example/Foo.class',
                    with '/') or as a FQCN ('com.example.Foo').
                    The index cache is process-wide and meant for a single user: an index holds no
                    class bytes, only rows, names and (on request) the reverse indices. Two
                    handles can be live for the same jar only if their options differ - the
                    options that shape an index are part of its identity.
                """;
    }
}
