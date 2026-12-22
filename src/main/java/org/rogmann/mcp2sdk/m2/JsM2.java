package org.rogmann.mcp2sdk.m2;

import org.rogmann.mcp2sdk.Access;
import org.rogmann.mcp2sdk.WorkProject;
import org.rogmann.mcp2sdk.js.JsErrorCode;
import org.rogmann.mcp2sdk.js.JsFileSystem;
import org.rogmann.mcp2sdk.js.JsUserRuntimeException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only Maven repository (M2) access for the JavaScript sandbox
 * (namespace {@code m2}, core: {@link M2Resolver}).
 *
 * <h3>Public JavaScript API</h3>
 * <ul>
 *   <li>{@code m2.help()} - help text</li>
 *   <li>{@code m2.list(pom[, options])} - artifact list of the resolved classpath (test scope)</li>
 *   <li>{@code m2.classpath(pom)} - array of JAR paths</li>
 *   <li>{@code m2.tree(pom[, {verbose}])} - output of {@code mvn dependency:tree}</li>
 *   <li>{@code m2.artifact(handle[, options])} - static lookup in the repository (no Maven)</li>
 *   <li>{@code m2.exists(handle[, options])} - the cheap form of {@code m2.artifact}</li>
 *   <li>{@code m2.lintPom(pom[, options])} - static POM lint and version provenance (no Maven)</li>
 *   <li>{@code m2.parents(pom)} - the parent chain as it was found (no Maven)</li>
 *   <li>{@code m2.findClass(fqcn, pom)} - artifact and entry containing a class (Maven run)</li>
 *   <li>{@code m2.findClass(fqcn, {jars|group, ...})} - the same over a candidate list (static)</li>
 *   <li>{@code m2.listEntries(handle[, {glob, maxEntries}])} - entry names of a JAR</li>
 *   <li>{@code m2.readEntry(handle, entry[, {maxBytes}])} - entry bytes (Uint8Array)</li>
 *   <li>{@code m2.sources(handle[, pom])} - ensure the -sources.jar is present</li>
 *   <li>{@code m2.clearCache()}</li>
 * </ul>
 *
 * <h3>Design</h3>
 * <p>
 * Everything is <em>read-only</em>: there is no write API at all, JARs are opened with
 * {@link java.util.jar.JarFile}. The single operation that touches the repository with a
 * write is {@code m2.sources()}, which asks Maven to download a sources JAR (disable with
 * {@code tools.m2.allow-sources-download=false}).
 * </p>
 * <p>
 * JAR access takes a <em>handle</em>: either the GAV string {@code groupId:artifactId:version}
 * or the {@code jar} path returned by {@code m2.list} / {@code m2.findClass}. Both are
 * validated to stay inside the configured repository, so the module cannot be steered to
 * arbitrary files on the machine - this is the sandbox boundary in place of giving
 * {@code fs} access to the repository directory.
 * </p>
 * <p>
 * Paths are rendered by {@link WorkProject#displayPath(java.nio.file.Path)}: relative to the
 * project, or mount-prefixed ({@code /repository/org/slf4j/...}) when the repository is a
 * configured add-on directory - in which case the module also <em>accepts</em> that form as a
 * handle, so that every path it hands out can be passed back in. A repository outside every
 * configured root has no such form and is named absolutely; while absolute paths must not be
 * shown ({@code IDE_PROJECT_HIDE_BASE_PATH=true}) the module then refuses to answer
 * ({@link #requireRepositoryNameable()}) rather than quietly naming the path.
 * </p>
 * <p>
 * The point of the module is composition: the full artifact list (often hundreds of
 * entries) stays in the script, only the filtered/aggregated result travels back to the
 * caller. Entry bytes can be handed straight to {@code javap.disassemble} or
 * {@code archive.open} style consumers.
 * </p>
 */
public final class JsM2 {

    private JsM2() {
        // Utility class
    }

    /** Default and upper bound of the {@code maxEntries} option of m2.list. */
    private static final int DEFAULT_MAX_LIST_ENTRIES = 200;
    private static final int MAX_LIST_ENTRIES = 2000;

    /** How many classpath entries m2.list names as "not a repository artifact" (see dropped). */
    private static final int MAX_DROPPED_SHOWN = 10;

    // ========================================================================
    // The one policy gate (IDE_PROJECT_HIDE_BASE_PATH)
    // ========================================================================

    /**
     * Refuses to answer while absolute paths must not be shown and the repository lies outside
     * every configured root.
     * <p>
     * Every answer of this module names repository paths, and a repository that is no add-on
     * mount has no relative form: the only honest alternatives are to mount it or to allow the
     * absolute path. Silence would be the third option and the wrong one - a sandbox that
     * believes it hides the machine keeps handing out {@code /home/...}. The message therefore
     * names both ways out instead of only the refusal.
     * </p>
     * @throws JsUserRuntimeException with code {@code ACCESS_DENIED} if the gate is closed
     */
    private static void requireRepositoryNameable() {
        if (WorkProject.projectBasePathVisible()) {
            return;
        }
        if (WorkProject.isInsideAnyRoot(M2Resolver.repository())) {
            return; // the add-on mount gives every path of this module a mount-prefixed form
        }
        throw new JsUserRuntimeException(JsErrorCode.ACCESS_DENIED,
                "m2 names paths inside the local Maven repository, which lies outside every "
                + "configured root, but absolute paths must not be shown "
                + "(IDE_PROJECT_HIDE_BASE_PATH=true). Either mount the repository as an add-on "
                + "directory (-DIDE_PROJECT_ADDON_DIR.N=<repository path> "
                + "-DIDE_PROJECT_ADDON_DESC.N=<description> -DIDE_PROJECT_ADDON_ACCESS.N=ro) or "
                + "set IDE_PROJECT_HIDE_BASE_PATH=false.");
    }

    // ========================================================================
    // Public entry points (polyglot-free; the bridge only adapts values)
    // ========================================================================

    /**
     * Artifact list of the resolved classpath of a POM.
     *
     * <p>
     * "resolved" means what {@code mvn dependency:build-classpath} answers, and that is the
     * <b>test</b> classpath: measured on this project it includes {@code junit-jupiter}, which the
     * POM declares as {@code <scope>test</scope>}. Earlier text here called it "the compile
     * classpath", and a reader who believed the name would treat a list containing the test
     * libraries as the production ones - the misnomer {@code docs/js/espresso.md} §2.2 names. Ask
     * {@link M2Resolver#resolveClasspath(Path, String)} with {@code "compile"} for that view.
     * </p>
     *
     * @param pomPath POM path (sandbox-relative or absolute)
     * @param options optional: {@code contains} (case-insensitive substring of
     *                {@code groupId:artifactId:version}), {@code group} (group id prefix),
     *                {@code maxEntries} (default 200, max 2000), {@code sort}
     *                ({@code gav} default, {@code jar})
     * @return {@code { pom, repository, total, matched, truncated, entries }}
     */
    public static Map<String, Object> list(String pomPath, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Path pom = resolvePom(pomPath);
        Opts o = new Opts(options, "contains", "group", "maxEntries", "sort");
        String contains = o.string("contains");
        String group = o.string("group");
        int maxEntries = o.intInRange("maxEntries", DEFAULT_MAX_LIST_ENTRIES, 1, MAX_LIST_ENTRIES);
        String sort = o.string("sort");
        if (sort != null && !"gav".equals(sort) && !"jar".equals(sort)) {
            throw new IllegalArgumentException("Option 'sort' must be 'gav' or 'jar' (got '" + sort + "')");
        }

        M2Resolver.Resolution resolution = M2Resolver.resolveClasspath(pom, null);
        List<M2Resolver.Artifact> all = resolution.artifacts();
        List<Map<String, Object>> matched = new ArrayList<>();
        for (M2Resolver.Artifact a : all) {
            if (group != null && !a.groupId().startsWith(group)) {
                continue;
            }
            if (contains != null && !a.gav().toLowerCase().contains(contains.toLowerCase())) {
                continue;
            }
            matched.add(a.toMap());
        }
        Comparator<Map<String, Object>> by;
        if ("jar".equals(sort)) {
            by = Comparator.comparing(m -> String.valueOf(m.get("jar")));
        } else {
            // Both type arguments must be given explicitly: Java has no partial type
            // argument inference, and the chained thenComparing() has no assignment
            // target type to infer from.
            by = Comparator
                    .<Map<String, Object>, String>comparing(m -> String.valueOf(m.get("groupId")))
                    .thenComparing(m -> String.valueOf(m.get("artifactId")))
                    .thenComparing(m -> String.valueOf(m.get("version")));
        }
        matched.sort(by);

        boolean truncated = matched.size() > maxEntries;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("pom", WorkProject.displayPath(pom));
        result.put("repository", WorkProject.displayPath(M2Resolver.repository()));
        result.put("total", all.size());
        result.put("matched", matched.size());
        result.put("truncated", truncated);
        result.put("entries", truncated ? matched.subList(0, maxEntries) : matched);
        if (truncated) {
            result.put("message", "Showing " + maxEntries + " of " + matched.size()
                    + " matched artifacts; filter with {contains:'..'} or {group:'..'} or raise"
                    + " maxEntries (max " + MAX_LIST_ENTRIES + ")");
        }
        // Entries Maven named on the classpath that are not repository artifacts (a sibling
        // module's target/classes, a system-scoped jar). They are NOT in `entries`, and that is
        // exactly what a caller asking "why is something missing" needs to know - the resolution
        // measured them anyway, so this costs nothing.
        List<Path> dropped = resolution.dropped();
        if (!dropped.isEmpty()) {
            List<String> shown = new ArrayList<>();
            for (Path p : dropped) {
                if (shown.size() >= MAX_DROPPED_SHOWN) {
                    shown.add("... and " + (dropped.size() - MAX_DROPPED_SHOWN) + " more");
                    break;
                }
                shown.add(WorkProject.displayPath(p));
            }
            result.put("droppedEntries", dropped.size());
            result.put("dropped", shown);
        }
        return result;
    }

    /** JAR paths of the resolved classpath (test scope, see {@link #list}), in Maven order. */
    public static List<String> classpath(String pomPath) throws IOException {
        requireRepositoryNameable();
        List<String> out = new ArrayList<>();
        for (M2Resolver.Artifact a : M2Resolver.classpath(resolvePom(pomPath))) {
            // The value is the handle: mount-prefixed when the repository is an add-on, and
            // resolveJar accepts that spelling (m2.listEntries(m2.classpath(pom)[0]) works).
            out.add(WorkProject.displayPath(a.jar()));
        }
        return out;
    }

    /**
     * Output of {@code mvn dependency:tree} (the conflict view).
     * @param options optional: {@code verbose} (boolean), {@code maxChars} (default 40000)
     */
    public static Map<String, Object> tree(String pomPath, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "verbose", "maxChars");
        boolean verbose = o.bool("verbose", false);
        String text = M2Resolver.tree(resolvePom(pomPath), verbose);
        int maxChars = o.intInRange("maxChars", 40000, 1000, 400000);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("verbose", verbose);
        result.put("truncated", text.length() > maxChars);
        result.put("text", text.length() > maxChars ? text.substring(0, maxChars) : text);
        return result;
    }

    /**
     * What lies in the local repository for an artifact - without starting Maven, hence without a
     * guard decision. See {@link M2Resolver#artifactInfo} for the three limits that are part of
     * the answer (the repository root, snapshot naming, the sidecars).
     *
     * @param handle coordinate ({@code groupId:artifactId:version}) or a repository path
     * @param options optional: {@code extension} (default {@code jar}), {@code classifier},
     *                {@code sha1} (default true - set false to skip reading the file)
     * @return {@code { found, source, gav, extension, classifier, path, repository, isSnapshot,
     *         size, lastModified, sha1, sha1File, sidecars, snapshotFiles?, hint? }}
     */
    public static Map<String, Object> artifact(String handle, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "extension", "classifier", "sha1");
        return M2Resolver.artifactInfo(handle, o.string("extension"), o.string("classifier"),
                o.bool("sha1", true));
    }

    /**
     * Whether an artifact exists in the local repository - {@link #artifact} without size,
     * timestamp and hash. No Maven process.
     *
     * @param options optional: {@code extension} (default {@code jar}), {@code classifier}
     */
    public static Map<String, Object> exists(String handle, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "extension", "classifier");
        return M2Resolver.artifactExists(handle, o.string("extension"), o.string("classifier"));
    }

    /**
     * Static lint of a POM - no Maven process, no guard decision.
     *
     * <p>
     * It answers "which version does this project pin for a dependency, and where does that pin
     * come from" for the <b>declared</b> layer: this POM's {@code <dependencies>}, the
     * {@code dependencyManagement} of its parent chain, and imported BOMs - each with file and
     * line. What it does not evaluate (transitive dependencies, version mediation, profiles,
     * {@code settings.xml}, {@code -D}) is listed in {@code notChecked}; findings are
     * categorised {@code certain} / {@code undecidable} / {@code informational} instead of
     * being called errors ({@link PomLint}).
     * </p>
     *
     * @param pomPath sandbox-relative or absolute POM path
     * @param options optional: {@code scope} (compile|test|provided|runtime|system - filters
     *                {@code versions}), {@code maxFindings} (default 200)
     * @return {@code { pom, kind, source, model, parents, versions, findings, counts,
     *         notChecked, mavenConfig, truncated, message? }}
     */
    public static Map<String, Object> lintPom(String pomPath, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "scope", "maxFindings");
        String scope = o.string("scope");
        if (scope != null && !List.of("compile", "test", "provided", "runtime", "system")
                .contains(scope)) {
            throw new IllegalArgumentException("Option 'scope' must be one of compile, test, "
                    + "provided, runtime, system (got '" + scope + "')");
        }
        int maxFindings = o.intInRange("maxFindings", 200, 1, 2000);
        return lintToMap(PomLint.lint(resolvePom(pomPath), M2Resolver.repository()), scope,
                maxFindings);
    }

    /**
     * The parent chain of a POM: how each parent was found (through {@code <relativePath>} or
     * the local repository) and whether it is there at all. Same read, no version analysis - and
     * no Maven process.
     *
     * @param pomPath sandbox-relative or absolute POM path
     * @return {@code { pom, source, parents[], gavs[], findings, truncated, message? }}
     */
    public static Map<String, Object> parents(String pomPath, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        if (options != null && !options.isEmpty()) {
            throw new IllegalArgumentException("m2.parents takes no options (got "
                    + options.keySet() + ") - see m2.help()");
        }
        PomLint.Result r = PomLint.parents(resolvePom(pomPath), M2Resolver.repository());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pom", WorkProject.displayPath(r.pom()));
        m.put("source", "static");
        List<Map<String, Object>> parents = new ArrayList<>();
        List<String> gavs = new ArrayList<>();
        for (PomLint.ParentLink link : r.parents()) {
            parents.add(link.toMap());
            gavs.add(link.gav());
        }
        m.put("parents", parents);
        m.put("gavs", gavs);
        m.put("findings", findingsToMaps(r.findings(), 50));
        return m;
    }

    /** Renders a {@link PomLint.Result} as the map the JavaScript caller sees. */
    private static Map<String, Object> lintToMap(PomLint.Result r, String scopeFilter,
                                                 int maxFindings) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pom", WorkProject.displayPath(r.pom()));
        m.put("kind", "static-lint");
        m.put("source", "static");
        if (r.model() != null) {
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("groupId", r.model().groupId());
            model.put("artifactId", r.model().artifactId());
            model.put("version", r.model().version());
            model.put("packaging", r.model().packaging());
            model.put("parent", r.model().parent() == null ? null : r.model().parent().gav());
            model.put("modules", r.model().modules());
            m.put("model", model);
        }
        List<Map<String, Object>> parents = new ArrayList<>();
        for (PomLint.ParentLink link : r.parents()) {
            parents.add(link.toMap());
        }
        m.put("parents", parents);

        List<Map<String, Object>> versions = new ArrayList<>();
        for (PomLint.VersionInfo v : r.versions()) {
            if (scopeFilter != null && !scopeFilter.equals(v.scope())) {
                continue;
            }
            versions.add(v.toMap());
        }
        m.put("versions", versions);

        List<PomLint.Finding> findings = r.findings();
        boolean truncated = findings.size() > maxFindings;
        m.put("findings", findingsToMaps(findings, maxFindings));
        m.put("notChecked", r.notChecked());
        if (!r.mavenConfig().isEmpty()) {
            m.put("mavenConfig", r.mavenConfig());
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("dependencies", r.versions().size());
        counts.put("versionsShown", versions.size());
        counts.put("findings", findings.size());
        counts.put("certain", countSeverity(findings, "certain"));
        counts.put("undecidable", countSeverity(findings, "undecidable"));
        counts.put("informational", countSeverity(findings, "informational"));
        m.put("counts", counts);
        if (truncated) {
            m.put("truncated", true);
            m.put("message", "Showing the first " + maxFindings + " of " + findings.size()
                    + " findings - the counts above are complete");
        }
        return m;
    }

    private static List<Map<String, Object>> findingsToMaps(List<PomLint.Finding> findings,
                                                            int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (PomLint.Finding f : findings) {
            if (out.size() >= limit) {
                break;
            }
            out.add(f.toMap());
        }
        return out;
    }

    private static int countSeverity(List<PomLint.Finding> findings, String severity) {
        int n = 0;
        for (PomLint.Finding f : findings) {
            if (severity.equals(f.severity())) {
                n++;
            }
        }
        return n;
    }

    /**
     * Class lookup in a candidate list - no Maven process, no classpath resolution.
     *
     * <p>
     * "Does JAR X contain class Y" is a central-directory lookup, so the cost is paid per opened
     * JAR. The candidates come from an explicit list or from one bounded subtree of the
     * repository; the repository is never walked as a whole.
     * </p>
     *
     * @param className fully qualified class name
     * @param options   {@code jars} (array of handles) <b>or</b> {@code group} (subtree), plus
     *                  optional {@code artifactId}, {@code versions} ({@code newest} default |
     *                  {@code all}), {@code includeSnapshots} (default false), {@code order}
     *                  ({@code version} default | {@code mtime}), {@code maxJars} (default 200,
     *                  max 2000)
     * @return {@code { className, source, found, gav?, jar?, entry?, hits[], candidates,
     *         scanned, notScanned, errors, selection, chosenAmong?, chosenAmongTotal?,
     *         truncated?, message? }}
     */
    public static Map<String, Object> findClassStatic(String className, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "jars", "group", "artifactId", "versions", "includeSnapshots",
                "order", "maxJars");
        List<String> jars = null;
        Object rawJars = options == null ? null : options.get("jars");
        if (rawJars != null) {
            if (!(rawJars instanceof List<?> list)) {
                throw new IllegalArgumentException("Option 'jars' must be an array of handles "
                        + "(groupId:artifactId:version or a jar path from m2.list)");
            }
            jars = new ArrayList<>();
            for (Object entry : list) {
                if (!(entry instanceof String s) || s.isBlank()) {
                    throw new IllegalArgumentException("Option 'jars' must contain non-empty "
                            + "strings - got " + entry);
                }
                jars.add(s);
            }
        }
        String versions = o.string("versions");
        if (versions != null && !"newest".equals(versions) && !"all".equals(versions)) {
            throw new IllegalArgumentException("Option 'versions' must be 'newest' or 'all' "
                    + "(got '" + versions + "')");
        }
        String order = o.string("order");
        if (order != null && !"version".equals(order) && !"mtime".equals(order)) {
            throw new IllegalArgumentException("Option 'order' must be 'version' or 'mtime' "
                    + "(got '" + order + "')");
        }
        M2Resolver.FindOptions find = new M2Resolver.FindOptions(
                jars,
                o.string("group"),
                o.string("artifactId"),
                "all".equals(versions),
                o.bool("includeSnapshots", false),
                !"mtime".equals(order),
                o.intInRange("maxJars", M2Resolver.DEFAULT_MAX_CANDIDATES, 1,
                        M2Resolver.MAX_CANDIDATES));
        return M2Resolver.findClassStatic(className, find);
    }

    /** Artifact and entry that provide a class on the resolved (test-scope) classpath. */
    public static Map<String, Object> findClass(String className, String pomPath)
            throws IOException {
        requireRepositoryNameable();
        return M2Resolver.findClass(resolvePom(pomPath), className);
    }

    /**
     * Entry names of a JAR.
     * @param handle {@code groupId:artifactId:version} or a {@code jar} path from m2.list
     */
    public static Map<String, Object> listEntries(String handle, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "glob", "maxEntries");
        return M2Resolver.listEntries(handle, o.string("glob"),
                o.intInRange("maxEntries", 5000, 1, 50000));
    }

    /** Raw bytes of one JAR entry. */
    public static byte[] readEntry(String handle, String entryName, Map<String, Object> options)
            throws IOException {
        requireRepositoryNameable();
        Opts o = new Opts(options, "maxBytes");
        long maxBytes = o.longInRange("maxBytes", M2Resolver.DEFAULT_MAX_ENTRY_BYTES,
                1, 256L * 1024 * 1024);
        return M2Resolver.readEntry(handle, entryName, maxBytes);
    }

    /**
     * Ensures that the {@code -sources.jar} of an artifact is in the repository.
     * The only write operation of the module (see {@code m2.help()}).
     */
    public static Map<String, Object> sources(String handle, String pomPath) throws IOException {
        requireRepositoryNameable();
        String hint = pomPath == null || pomPath.isBlank() ? null : resolvePom(pomPath).toString();
        return M2Resolver.fetchSources(handle, hint);
    }

    /** Drops the cached classpath resolutions. */
    public static Map<String, Object> clearCache() {
        M2Resolver.clearCache();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cleared", true);
        return m;
    }

    /** Repository root and current configuration (read-only view). */
    public static Map<String, Object> info() {
        requireRepositoryNameable();
        Path repo = M2Resolver.repository();
        String mount = WorkProject.mountNameOf(repo);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("repository", WorkProject.displayPath(repo));
        // Which root the repository is - the answer to "is this the path a sandbox can name at
        // all": a mount gives every m2 path the form /repository/... (see the handles in help()).
        m.put("repositoryMount", mount);
        if (mount != null) {
            Access access = WorkProject.addonAccess(mount);
            m.put("repositoryAccess", access != null ? access.token() : null);
        }
        m.put("mavenCommand", M2Resolver.getProperty("tools.m2.maven-command", "mvn"));
        m.put("timeoutSeconds", M2Resolver.getProperty("tools.m2.timeout-seconds", "180"));
        m.put("lockWaitSeconds", M2Resolver.getProperty("tools.m2.lock-wait-seconds", "120"));
        m.put("cacheTtlSeconds", M2Resolver.getProperty("tools.m2.cache-ttl-seconds", "300"));
        m.put("sourcesDownloadAllowed", M2Resolver.sourcesDownloadAllowed());
        m.put("repositoryExists", Files.isDirectory(repo));
        if (mount != null && WorkProject.addonAccess(mount) == Access.RO
                && M2Resolver.sourcesDownloadAllowed()) {
            // Read-only governs the write paths of the tools, not the operating system
            // (docs/filesystem.md §7): m2.sources() runs Maven and Maven writes. Said out loud,
            // because "repository: ro" otherwise reads like a promise.
            m.put("warning", "the repository is a read-only mount, but m2.sources() still writes "
                    + "into it (Maven writes on operating-system level, docs/filesystem.md §7); "
                    + "set tools.m2.allow-sources-download=false to close that path");
        }
        // The Maven input guard, so that the operator (and a model) can see what a future mvn run
        // will be compared against: phase, mode, root count, watched file count, findings.
        m.put("pomGuard", PomWatch.summary().toMap());
        return m;
    }

    // ========================================================================
    // POM path resolution
    // ========================================================================

    /**
     * Resolves a POM path: absolute paths are used as they are (Maven itself decides),
     * relative paths go through the sandbox path rules of {@code fs}.
     */
    static Path resolvePom(String pomPath) throws IOException {
        if (pomPath == null || pomPath.isBlank()) {
            throw new IOException("pom path is required (e.g. 'pom.xml')");
        }
        Path direct = Path.of(pomPath);
        if (direct.isAbsolute()) {
            if (!Files.isRegularFile(direct)) {
                throw new IOException("pom.xml not found: " + pomPath);
            }
            return direct.toAbsolutePath().normalize();
        }
        Path resolved = JsFileSystem.resolveSafePath(pomPath);
        if (!Files.isRegularFile(resolved)) {
            throw new IOException("pom.xml not found: " + pomPath);
        }
        return resolved;
    }

    // ========================================================================
    // Options helper (strict: unknown option names are rejected)
    // ========================================================================

    /** Parsed option map with strict name checking (unknown option names are rejected). */
    private static final class Opts {
        private final Map<String, Object> raw;

        Opts(Map<String, Object> raw, String... allowed) {
            this.raw = raw == null ? Map.of() : raw;
            for (String key : this.raw.keySet()) {
                boolean ok = false;
                for (String a : allowed) {
                    if (a.equals(key)) {
                        ok = true;
                        break;
                    }
                }
                if (!ok) {
                    throw new IllegalArgumentException("Unknown m2 option '" + key
                            + "'. Valid options here: " + String.join(", ", allowed)
                            + ". See m2.help().");
                }
            }
        }

        String string(String name) {
            Object v = raw.get(name);
            if (v == null) {
                return null;
            }
            if (!(v instanceof String s)) {
                throw new IllegalArgumentException("Option '" + name + "' must be a string");
            }
            return s.isEmpty() ? null : s;
        }

        boolean bool(String name, boolean defaultValue) {
            Object v = raw.get(name);
            if (v == null) {
                return defaultValue;
            }
            if (!(v instanceof Boolean b)) {
                throw new IllegalArgumentException("Option '" + name + "' must be a boolean");
            }
            return b;
        }

        int intInRange(String name, int def, int min, int max) {
            return (int) longInRange(name, def, min, max);
        }

        long longInRange(String name, long def, long min, long max) {
            Object v = raw.get(name);
            if (v == null) {
                return def;
            }
            if (!(v instanceof Number n)) {
                throw new IllegalArgumentException("Option '" + name + "' must be a number");
            }
            long l = n.longValue();
            if (l < min || l > max) {
                throw new IllegalArgumentException("Option '" + name + "' must be between "
                        + min + " and " + max + " (got " + l + ")");
            }
            return l;
        }
    }

    // ========================================================================
    // Help
    // ========================================================================

    /** Help text of the module. */
    public static String help() {
        return """
                m2 - read-only access to the local Maven repository (M2)

                The module resolves the classpath of a pom.xml (via mvn
                dependency:build-classpath, cached) and reads JAR files inside the
                repository. It is deliberately read-only: there is no write API. JARs
                are opened read-only and every path is checked to stay inside the
                repository, so 'fs' does not need access to the repository directory.

                Paths
                  Every path this module returns is the same string you can pass back in
                  (a 'handle', see below). Its form is decided by the configured roots:
                  relative to the project, or '/mountName/...' when the repository is an
                  add-on directory (e.g. /repository/org/slf4j/slf4j-api/2.0.13/...).
                  A repository outside every configured root has no relative form and is
                  named absolutely - unless absolute paths must not be shown: with
                  IDE_PROJECT_HIDE_BASE_PATH=true the module then refuses with a message
                  naming both ways out (mount the repository as an add-on directory, a
                  read-only one is enough, or set the property to false).

                Entry points
                  m2.help()
                      this text

                  m2.list(pom[, options])
                      artifacts of the resolved classpath - which is Maven's TEST classpath:
                      a <scope>test</scope> dependency is in it (measured: junit-jupiter is).
                      Returns
                      { pom, repository, total, matched, truncated, entries[] }.
                      options: contains (substring of groupId:artifactId:version),
                               group (group id prefix), maxEntries (default 200, max 2000),
                               sort ('gav' default | 'jar')
                      An entry is { groupId, artifactId, version, gav, jar }. Filter and
                      aggregate in the script - a project with hundreds of dependencies
                      does not have to leave the sandbox as a whole.
                      Maven also names entries that are NOT repository artifacts (a sibling
                      module's target/classes, a system-scoped jar). They are not in
                      'entries'; when there are any, 'droppedEntries' counts them and
                      'dropped' shows the first ten - that is the answer to "why is the
                      class I expected not on this classpath".

                  m2.classpath(pom)
                      array of JAR paths in Maven order (test classpath, as in m2.list;
                      for the compile-scope view use espresso.compile {classpath:"main"}).

                  m2.tree(pom[, options])
                      { text, verbose, truncated } of 'mvn dependency:tree'.
                      options: verbose (also show the omitted/conflict lines), maxChars
                      (default 40000).

                  m2.findClass(fqcn, pom)
                      { found, artifact, entry } of the first classpath JAR containing the
                      class (a .class or, in sources JARs, a .java entry). Only the
                      classpath is searched, the repository is never walked. Needs a Maven
                      run, hence the guard.

                  m2.findClass(fqcn, { jars: [...] })
                  m2.findClass(fqcn, { group: 'com.acme', ... })
                      The same question against a CANDIDATE LIST - no Maven process, no guard.
                      'Does JAR X contain class Y' is a lookup in the ZIP central directory, so
                      the cost is paid per opened JAR (a few ms each), not per class; the
                      repository is never walked as a whole. Give an explicit list of handles
                      or one group subtree. Returns
                      { className, source:'static', found, gav?/jar?/entry? (the first hit),
                        hits[], candidates, scanned, notScanned, errors,
                        selection{mode, group?, artifactId?, versions, order, includeSnapshots,
                                  note?},
                        chosenAmong?, chosenAmongTotal?, truncated?, message? }
                      options: jars (array of handles) | group (subtree, subgroups included),
                               artifactId (exact filter), versions ('newest' default | 'all' -
                               'all' answers 'when was this class present'), includeSnapshots
                               (default false), order ('version' default | 'mtime'), maxJars
                               (default 200, max 2000).
                      'chosenAmong' names the versions that were compared:
                        chosenAmong: [{ ga:'org.slf4j:slf4j-api', chosen:'2.0.13',
                                        among:['1.7.36','2.0.13','2.0.14'] }]
                      because 'the newest version' is a decision: order:'version' compares by a
                      documented subset of Maven's version order (numeric segments numerically,
                      qualifier order alpha < beta < milestone < rc < snapshot < release < sp,
                      Final/GA = release; date-based versions and unknown qualifiers compare
                      lexically). A wrong pick is visible in 'chosenAmong' instead of silent.
                      -sources/-javadoc/-tests archives are never candidates, and SNAPSHOT
                      versions are skipped unless includeSnapshots:true (a SNAPSHOT directory
                      often holds only timestamped files - see m2.artifact).

                  m2.artifact(handle[, options])
                      what lies ON DISK for an artifact - no Maven process, no guard decision,
                      no network. Returns
                      { found, source:'static', gav, extension, classifier, path, repository,
                        isSnapshot, size?, lastModified?, sha1?, sha1File, sidecars,
                        snapshotFiles?, hint? }
                      options: extension (default 'jar'), classifier, sha1 (default true -
                               set false to skip reading the file).
                      Three limits are part of the answer, not a gap:
                      * it is a statement about 'repository' (m2.info().repository), not about
                        what a mvn run resolves - a settings.xml <localRepository> or
                        -Dmaven.repo.local points Maven elsewhere;
                      * a downloaded -SNAPSHOT is a timestamped file
                        (a-1.0-20231201.123456-1.jar), not a-1.0-SNAPSHOT.jar: it is listed
                        under 'snapshotFiles' and no claim is made which one Maven would use;
                      * 'the file is there' is not 'Maven will use it offline': the sidecars
                        _remote.repositories and *.lastUpdated next to it decide that, so
                        sidecars reports both.
                      sha1File compares the repository's own .sha1 sidecar with the computed
                      hash (matches: true|false); the hash is reported, never enforced.

                  m2.exists(handle[, options])
                      { found, source, gav, extension, classifier, path } - m2.artifact
                      without size, timestamp and hash. options: extension, classifier.

                  m2.lintPom(pom[, options])
                      STATIC LINT of a POM - no Maven process, no guard decision. Not an
                      effective POM: it answers "which version does this project pin for a
                      dependency, and where does that pin come from" for the DECLARED layer -
                      this POM's <dependencies>, the <dependencyManagement> of its parent chain
                      and imported BOMs - each with file and line.
                      Returns { pom, kind:'static-lint', source:'static',
                                model{groupId,artifactId,version,packaging,parent,modules},
                                parents[], versions[], findings[], counts{}, notChecked[],
                                mavenConfig?, truncated?, message? }
                      options: scope (compile|test|provided|runtime|system, filters 'versions'),
                               maxFindings (default 200).
                      A version entry is
                        { ga, version, scope, type?, classifier?, versionFrom, by, property?,
                          resolved }
                      with versionFrom 'declared' | 'managed' | 'none' and 'by' naming the file
                      and line the pin was read at (e.g. "BOM g:bom:1.2 (/repository/g/bom/…pom:88)
                      imported by pom.xml:41"). A property version is reported as written
                      (property: '${slf4j.version}') with the substituted value in 'version'.
                      findings are categorised, never called errors:
                        certain       - decidable from what was read (not well-formed XML, a
                                        duplicate declaration, a <module> without pom.xml, a
                                        <relativePath> pointing at a different POM, an unknown
                                        scope, a missing parent in the local repository)
                        undecidable   - true for what was read, but the effective model can
                                        still answer it (a version no POM of the chain pins, an
                                        unresolved ${…}, a BOM that is not local)
                        informational - worth knowing (the POM declares profiles, so this lint
                                        cannot see everything)
                      'notChecked' names what was NOT evaluated: transitive dependencies and
                      version mediation, profiles, settings.xml, plugin configuration, -D
                      properties. For those use m2.tree(pom, {verbose:true}) - which needs the
                      guard, and that is the point of having this lint.

                  m2.parents(pom)
                      { pom, source, parents[], gavs[], findings[] } - the parent chain only:
                      how each parent was found ('relativePath' | 'repository' | 'missing'), its
                      path and GAV. Cheap, static, and the GAV list is what a repository browser
                      or a Nexus lookup can work with.

                  m2.listEntries(handle[, options])
                      { jar, entries[], total, truncated } - entry names of a JAR.
                      options: glob ('*' not across '/', '**' anything, '?'), maxEntries
                      (default 5000).

                  m2.readEntry(handle, entry[, options])
                      the entry as Uint8Array (pass it on to javap.disassemble or the
                      crypto.* helpers). options: maxBytes (default 33554432).

                  m2.sources(handle[, pom])
                      ensures that the -sources.jar of the artifact is present and returns
                      { jar, alreadyPresent }. This is the ONLY operation that writes into
                      the repository (mvn dependency:get); disable it with the system
                      property tools.m2.allow-sources-download=false. It writes even when
                      the repository is a read-only add-on directory: read-only governs the
                      write paths of the tools, not the Maven process (docs/filesystem.md
                      §7). m2.info() reports that state as a warning.

                  m2.info()
                      { repository, repositoryMount, repositoryAccess?, mavenCommand,
                        timeoutSeconds, lockWaitSeconds, cacheTtlSeconds,
                        sourcesDownloadAllowed, repositoryExists, warning?, pomGuard }
                      repository is shown in the form described under "Paths";
                      repositoryMount is the add-on name the repository belongs to (null:
                      it is no mount). pomGuard is the state of the Maven input baseline
                      (phase, mode, roots, watched files, findings).

                  m2.clearCache()
                      drops the cached classpath resolutions (they also expire by TTL and
                      after a change of the pom.xml).

                Handles
                  A 'handle' addresses a JAR inside the repository: either the coordinate
                  string 'groupId:artifactId:version' or the 'jar' path returned by
                  m2.list / m2.findClass - absolute, or '/mountName/...' when the
                  repository is an add-on directory. Both spellings are accepted, so a
                  path taken from a result is always a valid handle. Whatever the form,
                  it must resolve inside the configured repository; anything else is
                  rejected.

                Maven processes
                  Resolution runs 'mvn' in a separate process. At most one such process
                  runs at a time; a competing call waits up to tools.m2.lock-wait-seconds
                  (default 120) and then reports the PID of the running Maven process, so
                  it can be terminated from a shell.

                Configuration (system properties, read on each call)
                  tools.m2.repository            default ~/.m2/repository
                  tools.m2.maven-command         default 'mvn'
                  tools.m2.timeout-seconds       default 180 (per Maven process)
                  tools.m2.lock-wait-seconds     default 120
                  tools.m2.cache-ttl-seconds     default 300
                  tools.m2.allow-sources-download default true

                Typical use
                  var l = m2.list('pom.xml', { group: 'org.springframework' });
                  var wf = l.entries.find(e => e.artifactId === 'spring-webflux');
                  var c = m2.findClass('org.springframework.web.reactive.function.server'
                          + '.RouterFunctions', 'pom.xml');
                  var bytes = m2.readEntry(c.artifact.gav, c.entry);
                  var j = javap.disassemble(bytes, 'structure', 'wf-structure.txt');
                """;
    }
}
