package org.rogmann.mcp2sdk.m2;

import org.rogmann.mcp2sdk.WorkProject;
import org.rogmann.mcp2sdk.utils.Globs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Core (polyglot-free) resolver for the local Maven repository (M2).
 * <p>
 * Resolves the classpath of a {@code pom.xml} via {@code mvn dependency:build-classpath},
 * caches the result per POM (size + mtime + TTL), and provides <em>read-only</em> access
 * to the JAR files in the repository. There is deliberately no write API: JAR content is
 * opened with {@link JarFile} in read mode only. The single exception is
 * {@link #fetchSources(String, String)}, which asks Maven to download a
 * {@code -sources.jar} into the repository (can be disabled via system property
 * {@code tools.m2.allow-sources-download=false}).
 * </p>
 * <h3>Maven process gate and guard</h3>
 * <p>
 * Nothing here starts a process any more: every run goes through {@link MavenProcess}, which asks
 * {@link MavenGuard} first (a changed POM means a human decides - {@code docs/maven-guard.md}),
 * holds the one gate for the whole server (a competing caller waits up to
 * {@code tools.m2.lock-wait-seconds}, default 120, and the error names the PID of the running
 * Maven), enforces {@code tools.m2.timeout-seconds} and sends the process output to a file
 * instead of a pipe.
 * </p>
 * <p>
 * Read paths run offline by default ({@code -o -nsu}): they resolve what is already in the
 * repository and fetch nothing. Fetching is {@link #fetchSources}, and a fetch is the one case
 * the guard asks about even when no project input changed. {@code tools.m2.offline=false}
 * restores the online behaviour, {@code tools.mvn.pomGuard=warn|off} steps the guard back.
 * </p>
 * <h3>Configuration (system properties)</h3>
 * <ul>
 *   <li>{@code tools.m2.repository} - repository root (default {@code ~/.m2/repository})</li>
 *   <li>{@code tools.m2.maven-command} - Maven executable (default {@code mvn})</li>
 *   <li>{@code tools.m2.timeout-seconds} - per-process timeout (default 180)</li>
 *   <li>{@code tools.m2.lock-wait-seconds} - max wait for the Maven gate (default 120)</li>
 *   <li>{@code tools.m2.cache-ttl-seconds} - classpath cache TTL (default 300)</li>
 *   <li>{@code tools.m2.allow-sources-download} - allow fetchSources (default true)</li>
 *   <li>{@code tools.m2.offline} - read paths run with {@code -o} (default true)</li>
 *   <li>{@code tools.mvn.dependencyPluginVersion} - pin the dependency plugin's version in the
 *       goal reference (default empty: Maven decides, see {@link MavenProcess})</li>
 * </ul>
 */
public final class M2Resolver {

    private static final Logger LOGGER = LoggerFactory.getLogger(M2Resolver.class);

    /** Path to a Maven artifact inside the repository: group/path/artifactId/version/file. */
    private static final Pattern REPO_PATH_PATTERN =
            Pattern.compile("(.+)/([^/]+)/([^/]+)/([^/]+)\\.jar$");

    /** ANSI escape sequences (Maven colours its output even when redirected to a file). */
    private static final Pattern ANSI_PATTERN =
            Pattern.compile("\u001B\\[[0-9;]*m");

    /** Default maximum size of an entry returned by {@link #readEntry}. */
    public static final long DEFAULT_MAX_ENTRY_BYTES = 32L * 1024 * 1024;

    // ---------------------------------------------------------------
    // Configuration
    // ---------------------------------------------------------------

    private M2Resolver() {
        // Static utility
    }

    /** Reads a configuration property (system property, default if unset/blank). */
    public static String getProperty(String key, String defaultValue) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? defaultValue : v;
    }

    /** Root of the local M2 repository. */
    public static Path repository() {
        return Path.of(getProperty("tools.m2.repository",
                System.getProperty("user.home") + "/.m2/repository")).toAbsolutePath().normalize();
    }

    private static String mavenCommand() {
        return getProperty("tools.m2.maven-command", "mvn");
    }

    private static long processTimeoutSeconds() {
        return Long.parseLong(getProperty("tools.m2.timeout-seconds", "180"));
    }

    private static long lockWaitSeconds() {
        return Long.parseLong(getProperty("tools.m2.lock-wait-seconds", "120"));
    }

    private static long cacheTtlMillis() {
        return Long.parseLong(getProperty("tools.m2.cache-ttl-seconds", "300")) * 1000L;
    }

    /** True if {@link #fetchSources} may download into the repository. */
    public static boolean sourcesDownloadAllowed() {
        return Boolean.parseBoolean(getProperty("tools.m2.allow-sources-download", "true"));
    }

    // ---------------------------------------------------------------
    // Artifact model
    // ---------------------------------------------------------------

    /**
     * A resolved artifact on the classpath.
     *
     * @param groupId Maven group id
     * @param artifactId Maven artifact id
     * @param version Maven version
     * @param jar absolute path of the JAR file
     */
    public record Artifact(String groupId, String artifactId, String version, Path jar) {

        /** Coordinate string {@code groupId:artifactId:version}. */
        public String gav() {
            return groupId + ":" + artifactId + ":" + version;
        }

        /** Map view for JavaScript (see {@code m2.list}). */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("groupId", groupId);
            m.put("artifactId", artifactId);
            m.put("version", version);
            m.put("gav", gav());
            // The path is the handle: rendered the way every result names a path
            // (WorkProject.displayPath) - mount-prefixed when the repository is an add-on, else
            // absolute - and accepted in both spellings by resolveJar.
            m.put("jar", WorkProject.displayPath(jar));
            return m;
        }
    }

    /** One cached classpath resolution of a POM, for one scope filter. */
    private record CacheEntry(long pomSize, long pomMtime, long resolvedAtMillis,
                              List<Artifact> artifacts, List<Path> dropped) {
        boolean stillValid(long pomSize, long pomMtime, long now) {
            return pomSize == this.pomSize && pomMtime == this.pomMtime
                    && now - resolvedAtMillis < cacheTtlMillis();
        }
    }

    /**
     * What a resolution was asked for. The scope belongs in the key: "main" and "test" of one POM
     * are two different answers, and sharing one cache slot between them would let whichever came
     * first decide what the other one sees.
     */
    private record CacheKey(Path pom, String includeScope) {
    }

    private static final Map<CacheKey, CacheEntry> CACHE = new ConcurrentHashMap<>();

    // ---------------------------------------------------------------
    // Maven process (gate, budget and guard live in MavenProcess)
    // ---------------------------------------------------------------

    /**
     * Runs a read-only Maven command in the directory of {@code pomPath} and returns its merged
     * output: {@link MavenGuard} decides, {@link MavenProcess} serializes and enforces the budget.
     */
    private static String runMaven(Path pomPath, String... args) throws IOException {
        Path dir = pomPath.getParent();
        // null here means "a POM without a directory part": MavenProcess anchors the run at
        // PomWatch.projectDirectory() in that case - not at Path.of("."), which is wherever this
        // server was started and would leave Maven reading a file the guard never compared
        // (docs/open-points.md §5).
        return MavenProcess.run(new MavenProcess.Options(pomPath,
                dir, mavenCommand(), List.of(args),
                processTimeoutSeconds(), lockWaitSeconds(), false));
    }

    /**
     * Runs a Maven command that fetches into the repository. The guard is told so
     * ({@code networkRun}) and asks even when nothing of the project changed; {@code pomHint} is
     * the POM whose inputs are still worth comparing and may be null for a neutral directory.
     */
    private static String runMavenFetch(Path workingDir, Path pomHint, String... args)
            throws IOException {
        return MavenProcess.run(new MavenProcess.Options(pomHint, workingDir, mavenCommand(),
                List.of(args), processTimeoutSeconds(), lockWaitSeconds(), true));
    }

    /**
     * A {@code fetchSources} hint as an absolute path: a relative spelling is anchored at
     * {@link PomWatch#projectDirectory()} like every other Maven input of this server, so the
     * directory the process starts in and the POM the guard compares are below the same root.
     */
    private static Path anchoredHint(String raw) {
        return PomWatch.anchor(Path.of(raw)).toAbsolutePath().normalize();
    }

    /** The arguments of a dependency-plugin read: the offline flags, the goal, then the rest. */
    private static String[] readArgs(String goal, String... rest) {
        List<String> args = new ArrayList<>(MavenProcess.readFlags());
        args.add(MavenProcess.dependencyGoal(goal));
        args.addAll(List.of(rest));
        return args.toArray(new String[0]);
    }

    // ---------------------------------------------------------------
    // Classpath resolution
    // ---------------------------------------------------------------

    /**
     * A classpath resolution and how it was obtained. The way an answer arrived belongs in the
     * answer: {@code espresso.compile} reports it, so a reader can tell a 2.6 s Maven run from a
     * cache hit and can see which POM and which scope filter produced the entries.
     *
     * @param pom          the anchored POM that was resolved
     * @param includeScope the scope filter asked for (null: the unfiltered, test-scoped view)
     * @param artifacts    the entries, in Maven order
     * @param dropped      classpath entries Maven named that are not repository artifacts (a
     *                     sibling module's {@code target/classes}, a system-scoped jar) and are
     *                     therefore absent from {@code artifacts}
     * @param cached       true when no Maven process was started for this call
     * @param durationMs   wall clock of the call (0 for a cache hit)
     */
    public record Resolution(Path pom, String includeScope, List<Artifact> artifacts,
                             List<Path> dropped, boolean cached, long durationMs) {

        /** @return the operator-facing view (never a bare list, so the scope stays visible) */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pom", WorkProject.displayPath(pom));
            m.put("scope", (includeScope == null) ? "test" : includeScope);
            m.put("entries", artifacts.size());
            if (!dropped.isEmpty()) {
                m.put("droppedEntries", dropped.size());
            }
            m.put("resolution", cached ? "cached" : "mvn");
            if (!cached) {
                m.put("durationMs", durationMs);
            }
            return m;
        }
    }

    /**
     * Resolves the artifact list of a POM (cached).
     *
     * @param pomPath path of the pom.xml; a relative path is anchored at
     *        {@link PomWatch#projectDirectory()}, like every other Maven input of this server
     * @return artifacts in Maven order - the classpath of the <b>test</b> scope, see
     *         {@link #resolveClasspath(Path, String)}
     */
    public static List<Artifact> classpath(Path pomPath) throws IOException {
        return resolveClasspath(pomPath, null).artifacts();
    }

    /**
     * Resolves the artifact list of a POM with an explicit scope filter (cached).
     *
     * <p>
     * <b>Unfiltered is the test classpath.</b> Measured on this project, {@code
     * dependency:build-classpath} answers with 105 entries and {@code junit-jupiter} among them,
     * while the POM declares JUnit as {@code <scope>test</scope>}. Earlier javadoc here and
     * {@code m2.list}/{@code m2.classpath} in the JS module called that "the compile classpath";
     * the misnomer mattered, because a caller who believes it gets a "main" classpath with the test
     * libraries in it - the silent scope drift {@code docs/js/espresso.md} §2.2 names.
     * </p>
     * <p>
     * The filter is passed to the dependency plugin as {@code -DincludeScope=...}. That spelling is
     * measured, not assumed: {@code -DincludeScope=compile} returned 71 of the 105 entries on this
     * project, while {@code -Dmdep.includeScope=compile} and {@code -Dscope=compile} returned all
     * 105 - a silently ignored filter is the failure mode that would have made "main" mean "test"
     * again. Nothing here interprets the POM: which scope an artifact ends up in is what Maven's
     * own resolution says, and {@link Resolution#includeScope()} records only what was asked.
     * </p>
     *
     * @param pomPath      path of the pom.xml (relative inputs anchor at the project directory)
     * @param includeScope {@code "compile"}, {@code "runtime"}, {@code "test"} - or null for the
     *                     unfiltered answer
     * @return the resolution, never null
     */
    public static Resolution resolveClasspath(Path pomPath, String includeScope) throws IOException {
        long t0 = System.currentTimeMillis();
        // One path for the stat, the cache key, the guard and the process: a relative spelling is
        // anchored at the watched project directory before anything else looks at it, so those four
        // cannot end up talking about different files (docs/open-points.md §5).
        Path pom = PomWatch.anchor(pomPath);
        if (!Files.isRegularFile(pom)) {
            throw new IOException("pom.xml not found: " + WorkProject.displayPath(pom));
        }
        String filter = (includeScope == null || includeScope.isBlank())
                ? null : includeScope.trim().toLowerCase(Locale.ROOT);
        long size = Files.size(pom);
        long mtime = Files.getLastModifiedTime(pom).toMillis();
        long now = System.currentTimeMillis();
        CacheKey key = new CacheKey(pom, filter);
        CacheEntry cached = CACHE.get(key);
        if (cached != null && cached.stillValid(size, mtime, now)) {
            LOGGER.debug("m2: classpath cache hit for {} ({})", pom, (filter == null ? "test" : filter));
            return new Resolution(pom, filter, cached.artifacts(), cached.dropped(), true,
                    System.currentTimeMillis() - t0);
        }

        Path tempDir = Files.createTempDirectory("mcp-m2-");
        Path cpFile = tempDir.resolve("cp.txt");
        List<Artifact> artifacts;
        List<Path> dropped = new ArrayList<>();
        try {
            List<String> rest = new ArrayList<>();
            rest.add("-Dmdep.outputFile=" + cpFile);
            if (filter != null) {
                rest.add("-DincludeScope=" + filter);
            }
            rest.add("-q");
            // -N: without it a multi-module POM runs the goal once per module and every module
            // writes the same file - the last one wins, and the answer is one module's classpath
            // presented as the project's (docs/maven-guard.md §5 Nr. 1).
            rest.add("-N");
            runMaven(pom, readArgs("build-classpath", rest.toArray(new String[0])));
            if (!Files.exists(cpFile)) {
                throw new IOException("Maven did not write the classpath file");
            }
            String classpath = Files.readString(cpFile).trim();
            artifacts = parseClasspath(classpath, dropped);
            if (filter != null && artifacts.isEmpty()) {
                // An empty answer for a filtered read is almost never true and always reads as
                // "the project has no dependencies": say what was asked instead of passing it on.
                throw new IOException("the scope filter " + filter + " produced no classpath "
                        + "entries for " + pom + " - the check would compile against nothing");
            }
        } finally {
            Files.deleteIfExists(cpFile);
            Files.deleteIfExists(tempDir);
        }

        CACHE.put(key, new CacheEntry(size, mtime, System.currentTimeMillis(), artifacts,
                List.copyOf(dropped)));
        LOGGER.info("m2: resolved {} artifacts for {} (scope {}, {} entries not in repository "
                + "layout)", artifacts.size(), pom, (filter == null ? "test" : filter),
                dropped.size());
        return new Resolution(pom, filter, artifacts, List.copyOf(dropped), false,
                System.currentTimeMillis() - t0);
    }

    /**
     * Parses a path-separator separated classpath into artifacts.
     *
     * <p>
     * An entry that is not a repository artifact (a sibling module's {@code target/classes}, a
     * system-scoped jar, anything outside {@code repository()}) is <b>not</b> an artifact and used
     * to disappear into a debug line. For a classpath <em>listing</em> that is harmless; for
     * compiling against it, it is the wrong-looking-right error this SDK writes whole documents
     * about - measured on this project, 6 of the 105 entries Maven named were dropped this way.
     * They are collected and reported now.
     * </p>
     *
     * @param classpath the raw value of {@code mdep.outputFile}
     * @param dropped   collects the entries that are not repository artifacts, may be null
     * @return the artifacts, in Maven order
     */
    static List<Artifact> parseClasspath(String classpath, List<Path> dropped) {
        List<Artifact> out = new ArrayList<>();
        if (classpath.isEmpty()) {
            return out;
        }
        Path repo = repository();
        for (String entry : classpath.split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            Path jar = Path.of(entry).toAbsolutePath().normalize();
            Artifact a = artifactFromJarPath(jar, repo);
            if (a != null) {
                out.add(a);
            } else {
                LOGGER.debug("m2: classpath entry outside repository or unparsable: {}", jar);
                if (dropped != null) {
                    dropped.add(jar);
                }
            }
        }
        return out;
    }

    /**
     * Builds the artifact coordinates from a JAR path inside the repository, or {@code null}
     * if the path does not follow the repository layout.
     * <p>
     * {@code null} is the normal answer to "is this file a repository artifact?" - a caller
     * asking about a classpath of unknown origin (a sibling module's {@code target/classes},
     * a system-scoped jar) wants a no, not an error. That is why the plain misses below are not
     * logged: they are asked once per classpath entry. The one {@code null} that is an anomaly -
     * the file is there and cannot be resolved - leaves a debug line behind.
     * </p>
     */
    public static Artifact artifactFromJarPath(Path jar, Path repoRoot) {
        if (!Files.isRegularFile(jar)) {
            return null; // not a file: a directory, or an entry that no longer exists
        }
        // Containment must be checked explicitly: relativize() happily produces
        // "../elsewhere/..." for paths on the same volume, which the repository-layout
        // regex below would otherwise accept with a ".." groupId.
        Path root = repoRoot;
        Path relJar = jar;
        if (!jar.startsWith(root)) {
            // Same directory, two spellings (a symlinked ~/.m2 against a canonical add-on mount,
            // see isInsideRepository). Relativize the real paths; the artifact keeps the path it
            // was given, the caller passes it on unchanged.
            try {
                Path realJar = jar.toRealPath();
                Path realRoot = repoRoot.toRealPath();
                if (!realJar.startsWith(realRoot)) {
                    return null; // same volume, but genuinely outside the repository
                }
                root = realRoot;
                relJar = realJar;
            } catch (IOException e) {
                // The file exists but its real path cannot be resolved (an unreadable directory,
                // the file vanishing between the stat and the walk). The answer is still "not an
                // artifact", but this is the only way out of this method that had an error - it
                // gets a line of its own instead of disappearing.
                LOGGER.debug("m2: cannot resolve the real path of {} against {}: {}",
                        jar, repoRoot, e.getMessage());
                return null;
            }
        }
        String rel = root.relativize(relJar).toString().replace(File.separatorChar, '/');
        Matcher m = REPO_PATH_PATTERN.matcher(rel);
        if (!m.matches()) {
            return null; // not groupId/artifactId/version/file.jar - e.g. a .pom or a stray file
        }
        String groupId = m.group(1).replace('/', '.');
        String artifactId = m.group(2);
        String version = m.group(3);
        String fileName = m.group(4);
        if (!fileName.startsWith(artifactId + "-" + version)) {
            return null; // right directory, wrong file name - a sibling artifact's jar
        }
        return new Artifact(groupId, artifactId, version, jar);
    }

    // ---------------------------------------------------------------
    // Dependency tree (conflict view)
    // ---------------------------------------------------------------

    /**
     * Runs {@code mvn dependency:tree} and returns its output with the {@code [INFO]} prefixes
     * stripped.
     * @param pomPath path of the pom.xml (a relative one is anchored at
     *        {@link PomWatch#projectDirectory()} before the run, as in {@link #classpath})
     * @param verbose include the conflict/omitted lines (requires maven-dependency-plugin 3.2+)
     */
    public static String tree(Path pomPath, boolean verbose) throws IOException {
        // No -N here: on an aggregator POM the reactor view *is* the answer, unlike the classpath
        // file, where recursion silently overwrites the result.
        List<String> args = new ArrayList<>(MavenProcess.readFlags());
        args.add(MavenProcess.dependencyGoal("tree"));
        if (verbose) {
            args.add("-Dverbose");
        }
        String output = runMaven(pomPath, args.toArray(new String[0]));
        StringBuilder sb = new StringBuilder();
        for (String raw : output.split("\n")) {
            // Maven colourizes even when redirected to a file; the escape codes would
            // break the [INFO]-prefix handling below (the line starts with ESC, not '[').
            String s = ANSI_PATTERN.matcher(raw).replaceAll("").stripTrailing();
            if (s.contains("[WARNING]") || s.contains("[ERROR]")) {
                continue; // plugin noise is not part of the tree
            }
            int idx = s.indexOf("[INFO] ");
            if (idx >= 0) {
                s = s.substring(idx + 7);
            } else if (s.startsWith("[")) {
                continue; // other log lines
            }
            if (!s.isBlank()) {
                sb.append(s).append('\n'); // indented tree lines keep their indentation
            }
        }
        return sb.isEmpty() ? output : sb.toString();
    }

    // ---------------------------------------------------------------
    // Handle resolution (GAV or repository path) -> JAR
    // ---------------------------------------------------------------

    /**
     * Resolves an artifact handle to a JAR path inside the repository. Accepted handles:
     * <ul>
     *   <li>{@code groupId:artifactId:version}</li>
     *   <li>a {@code jar} path string previously returned by {@code m2.list} / {@code m2.findClass}
     *       (must stay inside the configured repository and end with {@code .jar}) - in both
     *       spellings this module hands out: the absolute path, and the mount-prefixed form
     *       {@code /repository/org/slf4j/...} used when the repository is an add-on directory</li>
     * </ul>
     * @param handle the GAV or path
     * @param classifier optional classifier such as {@code sources} (GAV form only), may be null
     * @return the JAR path
     * @throws IOException if the handle is invalid or the JAR does not exist
     */
    public static Path resolveJar(String handle, String classifier) throws IOException {
        if (handle == null || handle.isBlank()) {
            throw new IOException("artifact handle is required (groupId:artifactId:version or jar path)");
        }
        Path repo = repository();
        if (isCoordinateForm(handle)) {
            String[] parts = gavParts(handle);
            String groupPath = parts[0].replace('.', '/');
            String file = parts[1] + "-" + parts[2]
                    + (classifier == null || classifier.isEmpty() ? "" : "-" + classifier) + ".jar";
            Path jar = repo.resolve(groupPath).resolve(parts[1]).resolve(parts[2]).resolve(file)
                    .normalize();
            requireInsideRepository(jar, repo);
            if (!Files.isRegularFile(jar)) {
                throw new IOException("JAR not found: " + WorkProject.displayPath(jar)
                        + ("sources".equals(classifier)
                            ? " (use m2.sources('" + handle + "') to download it)" : ""));
            }
            return jar;
        }
        // Path form: must be inside the repository (containment check is the control). Both
        // spellings a result of this module carries are accepted - an answer that cannot be
        // passed back in would be a trap.
        Path jar = resolvePathHandle(handle);
        requireInsideRepository(jar, repo);
        if (!jar.getFileName().toString().endsWith(".jar") || !Files.isRegularFile(jar)) {
            throw new IOException("Not a JAR file in the repository: "
                    + WorkProject.displayPath(jar));
        }
        return jar;
    }

    /**
     * Resolves the path form of a handle: an absolute path, or the mount-prefixed form
     * {@code /mountName/...} of a configured add-on directory ({@link WorkProject}).
     * <p>
     * A prefix that names no configured mount is left alone, so the containment check afterwards
     * refuses it with its own message ("outside the configured Maven repository") instead of a
     * "not found" that would suggest the repository had been searched.
     * </p>
     * @param handle the path form of a handle
     * @return the absolute path the handle names
     */
    private static Path resolvePathHandle(String handle) {
        String h = handle.trim();
        if (h.startsWith("/")) {
            String rest = h.substring(1);
            int slash = rest.indexOf('/');
            String mountName = slash < 0 ? rest : rest.substring(0, slash);
            Path mountRoot = mountName.isEmpty() ? null : WorkProject.addonPath(mountName);
            if (mountRoot != null) {
                String relative = slash < 0 ? "" : rest.substring(slash + 1);
                return mountRoot.resolve(relative).normalize();
            }
        }
        return Path.of(h).toAbsolutePath().normalize();
    }

    /**
     * Distinguishes the coordinate form {@code groupId:artifactId:version} from a file path:
     * a path may also contain a colon (Windows drive letter, {@code C:\...}), so the
     * coordinate form is only assumed when the text before the first colon is a plain Java
     * identifier sequence (dots, no slashes/backslashes) and there are exactly three parts.
     */
    static boolean isCoordinateForm(String handle) {
        String h = handle.trim();
        String[] parts = h.split(":");
        if (parts.length != 3) {
            return false;
        }
        String group = parts[0];
        if (group.isEmpty() || group.indexOf('/') >= 0 || group.indexOf('\\') >= 0) {
            return false;
        }
        // groupId: segments of letters/digits/dot/dash, separated by dots (no path syntax)
        return group.matches("[A-Za-z0-9_\\-.]+(\\.[A-Za-z0-9_\\-]+)*");
    }

    private static void requireInsideRepository(Path jar, Path repo) throws IOException {
        if (!isInsideRepository(jar, repo)) {
            throw new IOException("Path is outside the configured Maven repository ("
                    + WorkProject.displayPath(repo) + "): " + WorkProject.displayPath(jar));
        }
    }

    /**
     * Whether a path lies inside the repository root.
     * <p>
     * The comparison is repeated after resolving symbolic links: the configured repository
     * ({@code tools.m2.repository}) is a plain normalized path while an add-on mount is canonical
     * ({@code WorkProject}) - on a system where {@code ~/.m2} is a link, the two spellings of one
     * directory differ, and a handle this module handed out must not be refused for that.
     * </p>
     * @param jar the path to check
     * @param repo the repository root
     * @return true if the path lies inside the repository
     */
    private static boolean isInsideRepository(Path jar, Path repo) {
        Path j = jar.toAbsolutePath().normalize();
        Path r = repo.toAbsolutePath().normalize();
        if (j.startsWith(r)) {
            return true;
        }
        try {
            return j.toRealPath().startsWith(r.toRealPath());
        } catch (IOException e) {
            return false;
        }
    }

    /** Resolves a JAR and, if it is a plain JAR, returns the artifact coordinates (may be null). */
    public static Artifact resolveArtifact(String handle, String classifier) throws IOException {
        Path jar = resolveJar(handle, classifier);
        return artifactFromJarPath(jar, repository());
    }

    /**
     * Splits a coordinate handle into groupId, artifactId and version.
     * @param handle {@code groupId:artifactId:version}
     * @return the three parts, none empty
     * @throws IOException if the handle is not three non-empty parts
     */
    private static String[] gavParts(String handle) throws IOException {
        String[] parts = handle.trim().split(":", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new IOException("Invalid GAV '" + handle
                    + "' (expected groupId:artifactId:version)");
        }
        return parts;
    }

    // ---------------------------------------------------------------
    // Static artifact lookup (no Maven process, no guard)
    // ---------------------------------------------------------------

    /** Default extension of the artifact lookup ({@code m2.artifact}). */
    public static final String DEFAULT_EXTENSION = "jar";

    /**
     * What an artifact handle names: the file derived from the repository layout, plus the
     * coordinates when the handle (or the path) carries them.
     */
    private record ArtifactFile(Path repo, Path file, String groupId, String artifactId,
                                String version, String extension, String classifier) {

        /** The version directory the file lies in. */
        Path versionDir() {
            return file.getParent();
        }

        /** The coordinate string, or null when the handle was a path without repository layout. */
        String gav() {
            return groupId == null ? null : groupId + ":" + artifactId + ":" + version;
        }
    }

    /**
     * Derives the file of an artifact from the repository layout - no existence check and no
     * Maven process. {@code m2.artifact} is a lookup, not a resolution: what it reports is what
     * is on disk, not what {@code mvn} would choose.
     *
     * @param handle coordinate ({@code groupId:artifactId:version}) or a repository path
     * @param extension file extension, default {@link #DEFAULT_EXTENSION}
     * @param classifier optional classifier such as {@code sources}
     * @return the derived file and coordinates
     */
    private static ArtifactFile artifactFile(String handle, String extension, String classifier)
            throws IOException {
        if (handle == null || handle.isBlank()) {
            throw new IOException("artifact handle is required"
                    + " (groupId:artifactId:version or a file path inside the repository)");
        }
        Path repo = repository();
        String ext = token(extension, "extension");
        String cls = token(classifier, "classifier");
        if (!isCoordinateForm(handle)) {
            if (ext != null || cls != null) {
                throw new IOException("options 'extension' and 'classifier' need a coordinate "
                        + "handle (groupId:artifactId:version) - a path already names the file");
            }
            Path file = resolvePathHandle(handle);
            requireInsideRepository(file, repo);
            String name = file.getFileName().toString();
            int dot = name.lastIndexOf('.');
            String extFromName = dot > 0 ? name.substring(dot + 1) : null;
            Artifact a = artifactFromJarPath(file, repo);
            if (a != null) {
                return new ArtifactFile(repo, file, a.groupId(), a.artifactId(), a.version(),
                        extFromName, null);
            }
            return new ArtifactFile(repo, file, null, null, null, extFromName, null);
        }
        String[] parts = gavParts(handle);
        String extUsed = ext == null ? DEFAULT_EXTENSION : ext;
        String fileName = parts[1] + "-" + parts[2] + (cls == null ? "" : "-" + cls) + "." + extUsed;
        Path file = repo.resolve(parts[0].replace('.', '/')).resolve(parts[1]).resolve(parts[2])
                .resolve(fileName).normalize();
        requireInsideRepository(file, repo);
        return new ArtifactFile(repo, file, parts[0], parts[1], parts[2], extUsed, cls);
    }

    /**
     * Validates an extension or a classifier: one plain path segment, so that neither can steer
     * the lookup out of the artifact's version directory.
     * @return the trimmed value, or null for a blank one
     */
    private static String token(String value, String what) throws IOException {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        if (!v.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IOException("Invalid " + what + " '" + value
                    + "' (letters, digits, '.', '_' and '-'; no path separator)");
        }
        return v;
    }

    /**
     * Reports what lies on disk for an artifact of the local repository - <b>without starting
     * Maven</b>, hence without a guard decision and without a network.
     *
     * <p>
     * Three limits are part of the answer, not a gap in it. (1) It is a statement about
     * {@link #repository()}, not about what a {@code mvn} run would resolve - a
     * {@code settings.xml} {@code <localRepository>} or a different {@code -Dmaven.repo.local}
     * points Maven somewhere else. (2) A {@code -SNAPSHOT} version whose artifact was only
     * downloaded is not named {@code a-1.0-SNAPSHOT.jar} but a timestamped file; the latter is
     * listed under {@code snapshotFiles} and no claim is made about which one Maven would use.
     * (3) "The file is there" is not "Maven will use it offline": the sidecars
     * {@code _remote.repositories} and {@code *.lastUpdated} next to it decide that, so they are
     * reported.
     * </p>
     *
     * @param handle coordinate or repository path
     * @param extension file extension, null for {@link #DEFAULT_EXTENSION}
     * @param classifier optional classifier
     * @param withSha1 compute the SHA-1 of the file (costs one read of the file)
     * @return the report
     */
    public static Map<String, Object> artifactInfo(String handle, String extension,
                                                   String classifier, boolean withSha1)
            throws IOException {
        ArtifactFile a = artifactFile(handle, extension, classifier);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("found", false);
        m.put("source", "static");
        m.put("gav", a.gav());
        m.put("extension", a.extension());
        m.put("classifier", a.classifier());
        m.put("path", WorkProject.displayPath(a.file()));
        m.put("repository", WorkProject.displayPath(a.repo()));
        boolean isSnapshot = a.version() != null && a.version().endsWith("-SNAPSHOT");
        m.put("isSnapshot", isSnapshot);

        String computedSha1 = null;
        try {
            if (Files.isRegularFile(a.file())) {
                long size = Files.size(a.file());
                String modified = Files.getLastModifiedTime(a.file()).toInstant().toString();
                if (withSha1) {
                    computedSha1 = sha1Hex(a.file());
                }
                m.put("found", true);
                m.put("size", size);
                m.put("lastModified", modified);
                if (computedSha1 != null) {
                    m.put("sha1", computedSha1);
                }
            }
        } catch (IOException e) {
            // The file vanished between the check and the stat, or cannot be read. "Not found"
            // is then the honest answer, and the reason is worth a line of its own.
            LOGGER.debug("m2: cannot read {}: {}", a.file(), e.getMessage());
        }

        Map<String, Object> sha1File = sha1File(a.file());
        if (computedSha1 != null && sha1File.get("value") instanceof String sidecar) {
            sha1File.put("matches", sidecar.equals(computedSha1));
        }
        m.put("sha1File", sha1File);

        Map<String, Object> sidecars = new LinkedHashMap<>();
        sidecars.put("_remote.repositories",
                Files.isRegularFile(a.versionDir().resolve("_remote.repositories")));
        sidecars.put("lastUpdated", Files.isRegularFile(
                a.file().resolveSibling(a.file().getFileName() + ".lastUpdated")));
        m.put("sidecars", sidecars);

        boolean found = Boolean.TRUE.equals(m.get("found"));
        if (isSnapshot && !found) {
            List<String> snapshots = snapshotFiles(a);
            if (!snapshots.isEmpty()) {
                m.put("snapshotFiles", snapshots);
                m.put("hint", "timestamped snapshot files are present; this lookup reports what "
                        + "is on disk and does not decide which of them Maven would resolve");
            }
        }
        if (!found && Boolean.TRUE.equals(sidecars.get("lastUpdated"))) {
            m.put("hint", "Maven attempted a download and recorded a failure in a .lastUpdated "
                    + "file - the artifact is not in the repository");
        }
        return m;
    }

    /**
     * Whether an artifact exists in the local repository - the cheap form of
     * {@link #artifactInfo}: no size, no timestamp, no hash.
     *
     * @param handle coordinate or repository path
     * @param extension file extension, null for {@link #DEFAULT_EXTENSION}
     * @param classifier optional classifier
     * @return {@code found} with the path, in the same form as the other results
     */
    public static Map<String, Object> artifactExists(String handle, String extension,
                                                     String classifier) throws IOException {
        ArtifactFile a = artifactFile(handle, extension, classifier);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("found", Files.isRegularFile(a.file()));
        m.put("source", "static");
        m.put("gav", a.gav());
        m.put("extension", a.extension());
        m.put("classifier", a.classifier());
        m.put("path", WorkProject.displayPath(a.file()));
        return m;
    }

    /** SHA-1 of a file as lowercase hex - the form Maven's own {@code .sha1} files carry. */
    private static String sha1Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            // SHA-1 is required of every JVM; if it is gone, this is a broken runtime, not input.
            throw new IllegalStateException("SHA-1 is not available in this JVM", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * The repository's own checksum file next to an artifact ({@code a-1.0.jar.sha1}). Maven
     * writes it when it downloads an artifact; a locally installed one usually has none. The
     * compare with the computed hash is reported as {@code matches}, never enforced - the file
     * is third-party content.
     */
    private static Map<String, Object> sha1File(Path file) {
        Path sidecar = file.resolveSibling(file.getFileName() + ".sha1");
        Map<String, Object> m = new LinkedHashMap<>();
        boolean present = Files.isRegularFile(sidecar);
        m.put("present", present);
        if (!present) {
            return m;
        }
        try {
            // Maven writes "<hex>" or "<hex>  <file name>"; the hash is the first token.
            String value = Files.readString(sidecar).trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
            m.put("value", value);
        } catch (IOException | RuntimeException e) {
            m.put("value", null);
            LOGGER.debug("m2: cannot read the checksum file next to {}: {}", file, e.getMessage());
        }
        return m;
    }

    /**
     * Timestamped snapshot files of the artifact in its version directory, e.g.
     * {@code a-1.0-20231201.123456-1.jar}. Names only, sorted - a timestamped snapshot is what a
     * download leaves behind, and deciding which one is current is Maven's business.
     */
    private static List<String> snapshotFiles(ArtifactFile a) {
        if (a.artifactId() == null || a.version() == null || a.extension() == null) {
            return List.of();
        }
        Path dir = a.versionDir();
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        String base = a.version().substring(0, a.version().length() - "-SNAPSHOT".length());
        String prefix = a.artifactId() + "-" + base + "-";
        String suffix = "." + a.extension();
        Pattern stamp = Pattern.compile("\\d{8}\\.\\d{6}-\\d+"
                + (a.classifier() == null ? "" : "-" + Pattern.quote(a.classifier())));
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                String name = p.getFileName().toString();
                if (!name.startsWith(prefix) || !name.endsWith(suffix)
                        || name.length() <= prefix.length() + suffix.length()) {
                    continue;
                }
                String middle = name.substring(prefix.length(), name.length() - suffix.length());
                if (stamp.matcher(middle).matches()) {
                    names.add(name);
                }
            }
        } catch (IOException e) {
            LOGGER.debug("m2: cannot list the version directory of {}: {}", dir, e.getMessage());
            return List.of();
        }
        names.sort(Comparator.naturalOrder());
        return List.copyOf(names);
    }

    // ---------------------------------------------------------------
    // Read-only entry access
    // ---------------------------------------------------------------

    /**
     * Reads one entry from a JAR (read-only - {@link JarFile} is never opened for writing).
     * @param handle GAV or repository JAR path (see {@link #resolveJar})
     * @param entryName entry path inside the JAR, e.g. {@code com/acme/Foo.class}
     * @param maxBytes maximum entry size, values &lt;= 0 use {@link #DEFAULT_MAX_ENTRY_BYTES}
     * @return the entry bytes
     */
    public static byte[] readEntry(String handle, String entryName, long maxBytes) throws IOException {
        Path jar = resolveJar(handle, null);
        String name = normalizeEntryName(entryName);
        long limit = maxBytes > 0 ? maxBytes : DEFAULT_MAX_ENTRY_BYTES;
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            JarEntry entry = jarFile.getJarEntry(name);
            if (entry == null) {
                throw new IOException("Entry not found in " + jar.getFileName() + ": " + name
                        + " (use m2.listEntries to list entries)");
            }
            long declared = entry.getSize();
            if (declared > limit) {
                throw new IOException("Entry " + name + " is too large (" + declared
                        + " bytes > limit " + limit + ")");
            }
            try (InputStream in = jarFile.getInputStream(entry)) {
                byte[] data = in.readNBytes((int) Math.min(limit + 1, Integer.MAX_VALUE - 8L));
                if (data.length > limit) {
                    throw new IOException("Entry " + name + " is larger than the limit of " + limit
                            + " bytes");
                }
                return data;
            }
        }
    }

    /**
     * Lists the entry names of a JAR, optionally filtered by a glob, sorted.
     * @param maxEntries maximum number of names, values &lt;= 0 default to 5000
     * @return map with {@code entries} (sorted, truncated view), {@code total}, {@code truncated}
     */
    public static Map<String, Object> listEntries(String handle, String glob, int maxEntries)
            throws IOException {
        Path jar = resolveJar(handle, null);
        int limit = maxEntries > 0 ? maxEntries : 5000;
        List<String> all = new ArrayList<>();
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            var e = jarFile.entries();
            while (e.hasMoreElements()) {
                String name = e.nextElement().getName();
                if (glob == null || glob.isEmpty() || globMatches(glob, name)) {
                    all.add(name);
                }
            }
        }
        all.sort(Comparator.naturalOrder());
        boolean truncated = all.size() > limit;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jar", WorkProject.displayPath(jar));
        result.put("entries", truncated ? all.subList(0, limit) : all);
        result.put("total", all.size());
        result.put("truncated", truncated);
        return result;
    }

    /** Simple glob for entry names: {@code *} (no slash), {@code **} (anything), {@code ?}. */
    static boolean globMatches(String glob, String name) {
        return Globs.matches(glob, name);
    }

    /** Validates an entry name: no absolute path, no traversal, no backslash. */
    static String normalizeEntryName(String entryName) throws IOException {
        if (entryName == null || entryName.isBlank()) {
            throw new IOException("entry name is required (e.g. 'com/example/Foo.class')");
        }
        String s = entryName.replace('\\', '/');
        if (s.startsWith("/") || s.contains("../") || s.equals("..") || s.contains("//")) {
            throw new IOException("Invalid entry name (must be a plain relative path inside the JAR): "
                    + entryName);
        }
        return s;
    }

    // ---------------------------------------------------------------
    // Class lookup on the classpath
    // ---------------------------------------------------------------

    /**
     * Finds the first classpath JAR containing a class (binary {@code .class} or
     * {@code .java} entry). Only the JARs of the resolved classpath are searched - the
     * repository is never walked.
     * @return map with {@code found}, and for a hit {@code artifact}, {@code jar}, {@code entry}
     */
    public static Map<String, Object> findClass(Path pomPath, String className) throws IOException {
        if (className == null || className.isBlank()) {
            throw new IOException("class name is required (fully qualified, e.g. java.util.List)");
        }
        String base = className.replace('.', '/');
        String classEntry = base + ".class";
        String sourceEntry = base + ".java";
        for (Artifact a : classpath(pomPath)) {
            try (JarFile jarFile = new JarFile(a.jar().toFile())) {
                if (jarFile.getJarEntry(classEntry) != null) {
                    return foundResult(a, classEntry);
                }
                if (jarFile.getJarEntry(sourceEntry) != null) {
                    return foundResult(a, sourceEntry);
                }
            } catch (IOException e) {
                LOGGER.debug("m2: unreadable JAR {}", a.jar(), e);
            }
        }
        Map<String, Object> miss = new LinkedHashMap<>();
        miss.put("found", false);
        miss.put("className", className);
        miss.put("message", "Class not found on the classpath of "
                + WorkProject.displayPath(PomWatch.anchor(pomPath)));
        return miss;
    }

    private static Map<String, Object> foundResult(Artifact a, String entry) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("found", true);
        m.put("artifact", a.toMap());
        m.put("entry", entry);
        return m;
    }

    // ---------------------------------------------------------------
    // Static class lookup over a candidate list (no Maven process)
    // ---------------------------------------------------------------

    /** Default and upper bound of the candidate count of the static class lookup. */
    public static final int DEFAULT_MAX_CANDIDATES = 200;
    public static final int MAX_CANDIDATES = 2000;

    /** How many files the group walk visits at most before it reports truncation. */
    private static final int MAX_WALK_FILES = 20000;

    /** How many version choices {@code chosenAmong} names before it only counts them. */
    private static final int MAX_CHOSEN_SHOWN = 20;

    /**
     * What to scan: an explicit candidate list, or one bounded subtree of the repository.
     *
     * @param jars             candidate handles (GAV or repository path), or null
     * @param group            groupId whose subtree is walked, or null
     * @param artifactId       optional exact artifactId filter (subtree mode only)
     * @param allVersions      true: every version of an artifact, false: only the newest one
     * @param includeSnapshots whether {@code -SNAPSHOT} versions take part
     * @param orderByVersion   what "newest" means: version order, or local modification time
     * @param maxJars          how many JARs are opened at most
     */
    public record FindOptions(List<String> jars, String group, String artifactId,
                              boolean allVersions, boolean includeSnapshots,
                              boolean orderByVersion, int maxJars) {
    }

    /**
     * One JAR that was selected for the scan.
     *
     * @param ga      {@code groupId:artifactId} (null for an explicit path handle outside the
     *                repository layout)
     * @param version the version, may be null
     * @param jar     the file
     */
    private record Candidate(String ga, String version, Path jar) {

        /** {@code groupId:artifactId:version}, or null if the handle carried no coordinates. */
        String gav() {
            return ga == null || version == null ? null : ga + ":" + version;
        }
    }

    /** What the subtree walk and the version selection produced. */
    private record SubtreeSelection(List<Candidate> candidates,
                                    List<Map<String, Object>> chosenAmong, int chosenTotal,
                                    int notScanned, boolean truncated, String note) {
    }

    /**
     * Looks a class up in a <b>candidate list</b> - no Maven process, no classpath resolution.
     * <p>
     * "Does JAR X contain class Y" is a lookup in the ZIP central directory
     * ({@link JarFile#getJarEntry}) - no class file is parsed, no byte of a class is read. The
     * cost is paid per <em>opened</em> JAR (a few milliseconds each), not per class, so the
     * candidates must come from a list or from one bounded subtree: a walk over the whole
     * repository (tens of thousands of JARs) is minutes of I/O for a question that is almost
     * always about a handful of artifacts.
     * </p>
     *
     * @param className fully qualified class name
     * @param o         the candidates and how to choose them (see {@link FindOptions})
     * @return the result; {@code scanned} / {@code notScanned} / {@code errors} say how far the
     *         scan really got, {@code chosenAmong} shows which versions were compared
     */
    public static Map<String, Object> findClassStatic(String className, FindOptions o)
            throws IOException {
        if (className == null || className.isBlank()) {
            throw new IOException("class name is required (fully qualified, e.g. java.util.List)");
        }
        Path repo = repository();
        List<Candidate> selected;
        Map<String, Object> selection = new LinkedHashMap<>();
        List<Map<String, Object>> chosenAmong = List.of();
        int chosenTotal = 0;
        int notScanned = 0;
        boolean truncated = false;

        if (o.jars() != null && !o.jars().isEmpty()) {
            selected = new ArrayList<>();
            for (String handle : o.jars()) {
                Path jar = resolveJar(handle, null);
                Artifact a = artifactFromJarPath(jar, repo);
                selected.add(new Candidate(
                        a == null ? null : a.groupId() + ":" + a.artifactId(),
                        a == null ? null : a.version(), jar));
            }
            selection.put("mode", "jars");
        } else if (o.group() != null && !o.group().isBlank()) {
            SubtreeSelection sub = selectSubtree(o, repo);
            selected = sub.candidates();
            chosenAmong = sub.chosenAmong();
            chosenTotal = sub.chosenTotal();
            notScanned = sub.notScanned();
            truncated = sub.truncated();
            selection.put("mode", "subtree");
            selection.put("group", o.group());
            if (o.artifactId() != null) {
                selection.put("artifactId", o.artifactId());
            }
            selection.put("versions", o.allVersions() ? "all" : "newest");
            selection.put("order", o.orderByVersion() ? "version" : "mtime");
            selection.put("includeSnapshots", o.includeSnapshots());
            if (sub.note() != null) {
                selection.put("note", sub.note());
            }
        } else {
            throw new IOException("m2.findClass needs a classpath POM, {jars:[...]} or "
                    + "{group:'...'} - the repository is never walked as a whole");
        }

        int limit = o.maxJars() > 0 ? o.maxJars() : DEFAULT_MAX_CANDIDATES;
        if (selected.size() > limit) {
            notScanned += selected.size() - limit;
            selected = new ArrayList<>(selected.subList(0, limit));
            truncated = true;
        }

        String classEntry = className.replace('.', '/') + ".class";
        String sourceEntry = className.replace('.', '/') + ".java";
        List<Map<String, Object>> hits = new ArrayList<>();
        int scanned = 0;
        int errors = 0;
        for (Candidate c : selected) {
            try (JarFile jarFile = new JarFile(c.jar().toFile())) {
                scanned++;
                String entry = jarFile.getJarEntry(classEntry) != null ? classEntry
                        : (jarFile.getJarEntry(sourceEntry) != null ? sourceEntry : null);
                if (entry != null) {
                    Map<String, Object> hit = new LinkedHashMap<>();
                    hit.put("gav", c.gav());
                    hit.put("version", c.version());
                    hit.put("jar", WorkProject.displayPath(c.jar()));
                    hit.put("entry", entry);
                    hits.add(hit);
                }
            } catch (IOException e) {
                errors++;
                LOGGER.debug("m2: unreadable JAR {}: {}", c.jar(), e.getMessage());
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", className);
        m.put("source", "static");
        m.put("found", !hits.isEmpty());
        if (!hits.isEmpty()) {
            Map<String, Object> first = hits.get(0);
            m.put("gav", first.get("gav"));
            m.put("jar", first.get("jar"));
            m.put("entry", first.get("entry"));
        }
        m.put("hits", hits);
        m.put("candidates", selected.size());
        m.put("scanned", scanned);
        m.put("notScanned", notScanned);
        m.put("errors", errors);
        m.put("selection", selection);
        if (!chosenAmong.isEmpty()) {
            m.put("chosenAmong", chosenAmong);
            m.put("chosenAmongTotal", chosenTotal);
        }
        if (truncated) {
            m.put("truncated", true);
            m.put("message", "only " + selected.size() + " of the " + (selected.size() + notScanned)
                    + " candidates were scanned (maxJars " + limit + ")");
        }
        return m;
    }

    /**
     * Collects the candidates of one group (and its subgroups) and picks the versions.
     * <p>
     * Which version is "the newest" is a decision, and it is reported: the answer names the
     * candidates it chose among ({@code chosenAmong}), so a wrong pick is visible instead of
     * silent. {@code orderByVersion} uses {@link #compareVersions}, a deliberate subset of
     * Maven's version order: numeric segments numerically, the qualifier order
     * {@code alpha < beta < milestone < rc < snapshot < release < sp}, {@code Final}/{@code GA}
     * equal to a plain release. Not covered: date-based schemes and exotic qualifiers - they
     * compare lexically, which is exactly what {@code chosenAmong} lets a reader check.
     * </p>
     */
    private static SubtreeSelection selectSubtree(FindOptions o, Path repo) throws IOException {
        Path start = repo.resolve(o.group().trim().replace('.', '/')).normalize();
        if (!start.startsWith(repo) || !Files.isDirectory(start)) {
            return new SubtreeSelection(List.of(), List.of(), 0, 0, false,
                    "no directory for group '" + o.group() + "' in the local repository");
        }
        List<Path> jars = new ArrayList<>();
        int[] visited = {0};
        boolean[] walkTruncated = {false};
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (++visited[0] > MAX_WALK_FILES) {
                    walkTruncated[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                if (file.getFileName().toString().endsWith(".jar")) {
                    jars.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                LOGGER.debug("m2: cannot visit {}: {}", file, e.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });

        Map<String, List<Candidate>> byGa = new LinkedHashMap<>();
        int skippedSnapshots = 0;
        for (Path jar : jars) {
            Artifact a = artifactFromJarPath(jar, repo);
            if (a == null) {
                continue; // not repository layout (a stray file)
            }
            String plainName = a.artifactId() + "-" + a.version() + ".jar";
            if (!jar.getFileName().toString().equals(plainName)) {
                continue; // a classifier archive (-sources, -javadoc, -tests): not the artifact
            }
            if (o.artifactId() != null && !o.artifactId().equals(a.artifactId())) {
                continue;
            }
            if (!o.includeSnapshots() && a.version().endsWith("-SNAPSHOT")) {
                skippedSnapshots++;
                continue;
            }
            // Grouped by groupId:artifactId, not by GAV: the versions of one artifact compete,
            // that is the whole point of "newest".
            String ga = a.groupId() + ":" + a.artifactId();
            byGa.computeIfAbsent(ga, k -> new ArrayList<>())
                    .add(new Candidate(ga, a.version(), jar));
        }

        List<Candidate> selected = new ArrayList<>();
        List<Map<String, Object>> chosenAmong = new ArrayList<>();
        int chosenTotal = 0;
        for (Map.Entry<String, List<Candidate>> e : byGa.entrySet()) {
            List<Candidate> group = e.getValue();
            Comparator<Candidate> cmp = o.orderByVersion()
                    ? (x, y) -> compareVersions(x.version(), y.version())
                    : Comparator.comparingLong(x -> mtime(x.jar()));
            group.sort(cmp);
            // Newest first: the first hit of a scan is then the newest one.
            Collections.reverse(group);
            if (!o.allVersions() && group.size() > 1) {
                List<String> versions = new ArrayList<>();
                for (Candidate c : group) {
                    versions.add(c.version());
                }
                chosenTotal++;
                if (chosenAmong.size() < MAX_CHOSEN_SHOWN) {
                    Map<String, Object> choice = new LinkedHashMap<>();
                    choice.put("ga", e.getKey());
                    choice.put("chosen", group.get(0).version());
                    choice.put("among", versions);
                    chosenAmong.add(choice);
                }
                selected.add(group.get(0));
            } else {
                selected.addAll(group);
            }
        }

        String note = null;
        if (walkTruncated[0]) {
            note = "the walk stopped after " + MAX_WALK_FILES + " files";
        }
        if (skippedSnapshots > 0) {
            note = (note == null ? "" : note + "; ") + skippedSnapshots
                    + " SNAPSHOT jars skipped (includeSnapshots: true to scan them)";
        }
        return new SubtreeSelection(selected, chosenAmong, chosenTotal, 0, walkTruncated[0], note);
    }

    private static long mtime(Path jar) {
        try {
            return Files.getLastModifiedTime(jar).toMillis();
        } catch (IOException e) {
            LOGGER.debug("m2: no modification time for {}: {}", jar, e.getMessage());
            return 0L;
        }
    }

    /**
     * Version order - a deliberate subset of Maven's {@code ComparableVersion}, written down so
     * that its limits are visible: numeric segments are compared numerically, the qualifier order
     * is {@code alpha < beta < milestone < rc < snapshot < release < sp} (with the usual aliases
     * {@code a, b, m, cr, final, ga, release}), a number is newer than a qualifier, and a missing
     * segment counts as {@code 0} next to a number and as "release" next to a qualifier - so
     * {@code 1.0} equals {@code 1.0.0}, and {@code 1.0-SNAPSHOT} sorts before {@code 1.0}.
     * Date-based versions and unknown qualifiers compare lexically.
     *
     * @return &lt; 0, 0 or &gt; 0 as {@code left} is older, equal or newer
     */
    static int compareVersions(String left, String right) {
        List<String> a = versionTokens(left);
        List<String> b = versionTokens(right);
        int max = Math.max(a.size(), b.size());
        for (int i = 0; i < max; i++) {
            String x = i < a.size() ? a.get(i) : null;
            String y = i < b.size() ? b.get(i) : null;
            if (x == null && y == null) {
                return 0;
            }
            if (x == null) {
                x = isNumeric(y) ? "0" : "";
            } else if (y == null) {
                y = isNumeric(x) ? "0" : "";
            }
            int c = compareToken(x, y);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /** Splits a version at {@code . - _ +} and at digit/letter boundaries, normalising aliases. */
    private static List<String> versionTokens(String version) {
        List<String> tokens = new ArrayList<>();
        if (version == null) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < version.length(); i++) {
            char c = version.charAt(i);
            if (c == '.' || c == '-' || c == '_' || c == '+') {
                if (!current.isEmpty()) {
                    tokens.add(normalizeToken(current.toString()));
                    current.setLength(0);
                }
                continue;
            }
            if (!current.isEmpty()
                    && Character.isDigit(current.charAt(current.length() - 1)) != Character.isDigit(c)) {
                tokens.add(normalizeToken(current.toString()));
                current.setLength(0);
            }
            current.append(c);
        }
        if (!current.isEmpty()) {
            tokens.add(normalizeToken(current.toString()));
        }
        return tokens;
    }

    private static String normalizeToken(String token) {
        String t = token.toLowerCase(Locale.ROOT);
        return switch (t) {
            case "a" -> "alpha";
            case "b" -> "beta";
            case "m" -> "milestone";
            case "cr" -> "rc";
            case "final", "ga", "release" -> "";
            default -> t;
        };
    }

    private static boolean isNumeric(String token) {
        if (token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            if (!Character.isDigit(token.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int compareToken(String x, String y) {
        boolean nx = isNumeric(x);
        boolean ny = isNumeric(y);
        if (nx && ny) {
            return new BigInteger(x).compareTo(new BigInteger(y));
        }
        if (nx) {
            return 1; // a number is newer than a qualifier
        }
        if (ny) {
            return -1;
        }
        int rx = qualifierRank(x);
        int ry = qualifierRank(y);
        if (rx != ry) {
            return Integer.compare(rx, ry);
        }
        return x.compareToIgnoreCase(y);
    }

    /** Maven's qualifier order; unknown qualifiers sort after the known ones. */
    private static int qualifierRank(String token) {
        return switch (token) {
            case "alpha" -> 1;
            case "beta" -> 2;
            case "milestone" -> 3;
            case "rc" -> 4;
            case "snapshot" -> 5;
            case "" -> 6;
            case "sp" -> 7;
            default -> 8;
        };
    }

    // ---------------------------------------------------------------
    // Sources download (the single write path, can be disabled)
    // ---------------------------------------------------------------

    /**
     * Downloads the {@code -sources.jar} of an artifact via {@code mvn dependency:get}
     * (idempotent - a no-op when the JAR already exists). This is the only operation that
     * writes into the repository; disable it with
     * {@code tools.m2.allow-sources-download=false}.
     * @return map with {@code jar} and {@code alreadyPresent}
     */
    public static Map<String, Object> fetchSources(String handle, String pomDirHint)
            throws IOException {
        if (!sourcesDownloadAllowed()) {
            throw new IOException("Sources download is disabled (tools.m2.allow-sources-download=false)");
        }
        Artifact a = resolveArtifact(handle, null);
        if (a == null) {
            throw new IOException("Cannot determine coordinates of " + handle);
        }
        Path sourcesJar = sourcesJarPath(a);
        boolean already = Files.isRegularFile(sourcesJar);
        if (!already) {
            // dependency:get needs no POM; run in the directory of the hint POM (settings.xml
            // context) or in a neutral temp directory.
            Path workDir;
            boolean tempDir = false;
            if (pomDirHint != null && !pomDirHint.isBlank()) {
                Path hint = anchoredHint(pomDirHint);
                Path parent = Files.isDirectory(hint) ? hint : hint.getParent();
                // A hint without a directory part means the watched project, which MavenProcess
                // anchors - not Path.of("."), the process directory of this server
                // (docs/open-points.md §5).
                workDir = parent;
            } else {
                workDir = Files.createTempDirectory("mcp-m2-get-");
                tempDir = true;
            }
            Path hint = (pomDirHint == null || pomDirHint.isBlank()) ? null : anchoredHint(pomDirHint);
            try {
                runMavenFetch(workDir, hint, MavenProcess.dependencyGoal("get"),
                        "-Dartifact=" + a.gav() + ":jar:sources", "-Dtransitive=false", "-q");
            } finally {
                if (tempDir) {
                    Files.deleteIfExists(workDir);
                }
            }
            if (!Files.isRegularFile(sourcesJar)) {
                throw new IOException("Maven reported success but "
                        + WorkProject.displayPath(sourcesJar) + " still does not exist");
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jar", WorkProject.displayPath(sourcesJar));
        m.put("alreadyPresent", already);
        return m;
    }

    /** Expected repository path of the sources JAR of an artifact. */
    public static Path sourcesJarPath(Artifact a) {
        Path repo = repository();
        return repo.resolve(a.groupId().replace('.', '/'))
                .resolve(a.artifactId())
                .resolve(a.version())
                .resolve(a.artifactId() + "-" + a.version() + "-sources.jar");
    }

    // ---------------------------------------------------------------
    // Cache control
    // ---------------------------------------------------------------

    /** Clears the classpath cache (next call re-runs Maven). */
    public static void clearCache() {
        CACHE.clear();
    }
}
