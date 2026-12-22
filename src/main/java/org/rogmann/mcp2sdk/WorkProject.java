package org.rogmann.mcp2sdk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Serial;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Represents a validated work project with base directory and project directory.
 * Provides a static lookup method to validate and resolve project directories.
 *
 * <p>There are three cases:</p>
 * <ul>
 *     <li>projectBaseDir == projectDir, projectName is the name of the projectBaseDir</li>
 *     <li>projectDir is a subdirectory of projectBaseDir, projectName is the name of projectDir</li>
 *     <li>projectDir is an add-on directory (see {@code IDE_PROJECT_ADDON_DIR.N}),
 *         projectBaseDir == projectDir, projectName is the add-on folder name</li>
 * </ul>
 *
 * <h3>Add-on directories ({@code IDE_PROJECT_ADDON_DIR.N})</h3>
 * <p>
 * Optionally, additional roots can be configured by numbered system properties,
 * e.g. {@code -DIDE_PROJECT_ADDON_DIR.1=/path/to/.m2/repository}
 * together with a mandatory description
 * {@code -DIDE_PROJECT_ADDON_DESC.1=local m2-repository ...}.
 * The add-on folder name (basename of the configured path) is used as the project/mount name.
 * A description is required for every add-on directory so that <em>no absolute path is exposed
 * to the LLM</em>. The numbering starts at 1 and has no gaps.
 * </p>
 *
 * <h3>Access mode of a root ({@code IDE_PROJECT_ADDON_ACCESS.N}, {@code IDE_PROJECT_ACCESS})</h3>
 * <p>
 * A mount is readable and writable unless {@code -DIDE_PROJECT_ADDON_ACCESS.N=ro} says
 * otherwise ({@link Access#RW} is the default, so existing installations keep working).
 * {@code -DIDE_PROJECT_ACCESS=ro} switches <em>every</em> root to read-only, including the
 * project base directory; a per-mount {@code rw} cannot re-open it (otherwise "analysis only"
 * would be a setting one takes back oneself), and a {@code ro} of an enclosing root beats a more
 * specific {@code rw} below it for the same reason. Both are read once at startup and are binding
 * from then on. {@link #accessOf(Path)} answers the question for a resolved path,
 * {@link #assertWritable(Path, String)} refuses a write - see {@code docs/filesystem.md}.
 * </p>
 * <p>Resolution order of {@link #lookupProject(String, Map)} is fixed, independent of any filter:</p>
 * <ol>
 *     <li>blank name and no {@code IDE_PROJECT_FILTER} &rarr; the project base directory itself</li>
 *     <li>blank name and a filter &rarr; error ("Project name is required")</li>
 *     <li>name equals an add-on folder name &rarr; the add-on directory</li>
 *     <li>otherwise &rarr; the usual project logic (filter + {@code IDE_PROJECT_DIR/name})</li>
 * </ol>
 *
 * <h3>Paths in results ({@code IDE_PROJECT_HIDE_BASE_PATH})</h3>
 * <p>
 * A tool result or an error message names a path in the form {@link #displayPath(Path)} decides:
 * relative to the root it belongs to, or with the mount prefix for an add-on
 * ({@code /repository/org/slf4j}). That is the working currency - it is what the caller writes
 * back into the next call, and it is what keeps a script independent of where the project
 * happens to lie.
 * </p>
 * <p>
 * <b>Additionally</b> absolute, where the relative form carries no information: the anchor
 * {@code get_info} names ({@link #projectBasePath()}), and paths outside every configured root -
 * a local Maven repository that is not an add-on mount, for instance - for which there is nothing
 * to be relative to. {@link #projectBasePathVisible()} is the switch: a sandbox deployment whose
 * environment must not be named sets {@code IDE_PROJECT_HIDE_BASE_PATH=true}. A module that
 * cannot answer without naming such a path then <em>refuses</em> with a message naming the
 * setting and the ways out, instead of quietly showing the path ({@code docs/filesystem.md} §9).
 * </p>
 * <p>
 * What the switch does not do: it removes the automatic mention, it is not a boundary against a
 * caller that asks - {@code fs.baseDir()} answers regardless ({@code docs/filesystem.md} §7).
 * </p>
 *
 * @param projectBaseDir base directory
 * @param projectDir project directory (may be an add-on directory)
 * @param projectName project name
 * @param access access mode of {@code projectDir} (an add-on mount may be read-only)
 */
public record WorkProject(Path projectBaseDir, Path projectDir, String projectName, Access access) {

    private static final Logger LOGGER = LoggerFactory.getLogger(WorkProject.class);

    /** Property prefix for add-on directories: {@code IDE_PROJECT_ADDON_DIR.<index>}. */
    static final String PROP_ADDON_DIR_PREFIX = "IDE_PROJECT_ADDON_DIR.";
    /** Property prefix for add-on descriptions: {@code IDE_PROJECT_ADDON_DESC.<index>}. */
    static final String PROP_ADDON_DESC_PREFIX = "IDE_PROJECT_ADDON_DESC.";
    /**
     * Property prefix for the access mode of an add-on mount:
     * {@code IDE_PROJECT_ADDON_ACCESS.<index>} ({@code ro}/{@code rw}, default {@code rw}).
     */
    static final String PROP_ADDON_ACCESS_PREFIX = "IDE_PROJECT_ADDON_ACCESS.";

    /** System property naming the project base directory - the root every file tool works in. */
    static final String PROP_PROJECT_DIR = "IDE_PROJECT_DIR";
    /** System property holding the regex of the allowed project sub-directories. */
    static final String PROP_PROJECT_FILTER = "IDE_PROJECT_FILTER";
    /**
     * System property that switches <em>every</em> root to read-only ({@code ro}/{@code rw},
     * default {@code rw}), see {@link #accessOf(Path)}.
     */
    static final String PROP_PROJECT_ACCESS = "IDE_PROJECT_ACCESS";
    /**
     * System property that keeps the absolute project path out of tool results
     * ({@code true}/{@code false}, default {@code false}), see
     * {@link #projectBasePathVisible()}.
     */
    static final String PROP_HIDE_BASE_PATH = "IDE_PROJECT_HIDE_BASE_PATH";

    /**
     * An add-on directory: folder name (mount / project name), canonical path,
     * a description for the LLM (never an absolute path) and the access mode of the mount.
     * @param name folder name (basename of the configured path)
     * @param path canonical absolute path of the add-on directory
     * @param description free-text description for the LLM
     * @param access effective access mode (per-mount value, raised to {@code ro} by the
     *        global mode)
     */
    private record AddonDir(String name, Path path, String description, Access access) {}

    /** Parsed add-on configuration (name -&gt; addon), lazily initialized. */
    private static volatile Map<String, AddonDir> addonDirByName;

    /** Parsed, sorted add-on names (for stable output). */
    private static volatile List<String> addonNamesOrdered;

    /**
     * The global access mode ({@code IDE_PROJECT_ACCESS}), parsed together with the add-on
     * configuration so that it is read once and validated at startup. Read <em>before</em>
     * {@link #addonDirByName} is published, so a concurrent reader never sees a snapshot whose
     * mode is still unset.
     */
    private static volatile Access globalAccessMode;

    /**
     * Signals a fatal misconfiguration of the add-on directories (e.g. a missing
     * description or a duplicate folder name). Thrown during startup validation.
     */
    public static class InvalidAddonConfiguration extends RuntimeException {
        /**
         * Creates the exception.
         * @param message error message
         */
        public InvalidAddonConfiguration(String message) {
            super(message);
        }
    }

    /**
     * Looks up the base directory.
     * Validates system properties, directory existence and path traversal.
     *
     * @param result a map to store error messages if validation fails
     * @return a WorkProject instance if validation succeeds, null otherwise
     */
    public static WorkProject lookupProject(Map<String, Object> result) {
        return lookupProject(null, result);
    }

    /**
     * Determines whether a caller-supplied project name is required to identify the project.
     * <p>
     * This is the case when {@code IDE_PROJECT_DIR} points to a container directory with
     * several possible projects, i.e. when an {@code IDE_PROJECT_FILTER} is configured:
     * in that configuration {@link #lookupProject(Map)} fails without a name.
     * In a single-project setup ({@code IDE_PROJECT_DIR} set directly to the project
     * directory and no filter) no project name is needed.
     * </p>
     * @return true if an explicit project name must be supplied by the caller
     */
    public static boolean needsProjectName() {
        String projectFilterProp = System.getProperty(PROP_PROJECT_FILTER);
        return projectFilterProp != null && !projectFilterProp.isBlank();
    }

    /**
     * The configured project base directory as an absolute, normalized path.
     * <p>
     * This is the anchor every file tool resolves its relative paths against, read from
     * {@value #PROP_PROJECT_DIR} and normalized the same way {@link #lookupProject(Map)} does
     * it. Deliberately <em>without</em> the further checks of that method (existence, project
     * filter, add-on resolution): a caller that only wants to name the directory must get the
     * value the tools would use, and must be able to name it even while the configuration has a
     * problem - reporting the misconfiguration is then the caller's job, not a silent omission.
     * </p>
     * @return the normalized absolute base directory, or null if the property is unset or blank
     * @throws IllegalStateException if the configured value is not a valid path (the message
     *         names the property and quotes the value - like the other configuration errors)
     */
    public static Path projectBasePath() {
        String configured = System.getProperty(PROP_PROJECT_DIR);
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            return Paths.get(configured).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new IllegalStateException("Invalid value for system property '"
                    + PROP_PROJECT_DIR + "': \"" + configured + "\"", e);
        }
    }

    /**
     * Whether an absolute project path may be named in a tool result.
     * <p>
     * Results and error messages of the tools carry paths <em>relative</em> to the project base
     * directory on purpose - with one exception: {@code get_info} names the base directory once,
     * so that a caller knows what those relative paths are relative to (an anchor it cannot
     * guess; without it, models spend rounds on {@code fs.readdirSync('.')} and on guessed
     * absolute paths). On a developer's own machine that line is desirable.
     * </p>
     * <p>
     * In a sandbox - where the environment is not relevant and must not be named - it is not.
     * {@value #PROP_HIDE_BASE_PATH} switches it off. Strictly validated like the other
     * configuration properties: an unrecognized value throws with the property name and the
     * value in quotes, so a deployment that believes it hides the path never silently keeps
     * showing it.
     * </p>
     * @return true unless {@value #PROP_HIDE_BASE_PATH} is {@code true}
     * @throws IllegalStateException if the property is neither {@code true} nor {@code false}
     */
    public static boolean projectBasePathVisible() {
        String value = System.getProperty(PROP_HIDE_BASE_PATH);
        if (value == null || value.isBlank()) {
            return true;
        }
        String normalized = value.trim();
        if ("true".equalsIgnoreCase(normalized)) {
            return false;
        }
        if ("false".equalsIgnoreCase(normalized)) {
            return true;
        }
        throw new IllegalStateException("Invalid value for system property '"
                + PROP_HIDE_BASE_PATH + "': \"" + value + "\" (expected: true or false)");
    }

    /**
     * Determines whether at least one add-on directory is configured
     * ({@code IDE_PROJECT_ADDON_DIR.N}).
     * <p>
     * If true, a project name may (optionally) be supplied to select an add-on
     * directory, in addition to the usual project directories.
     * </p>
     * @return true if add-on directories are configured
     */
    public static boolean hasAddonDirectories() {
        parseAddonConfiguration();
        return !addonDirByName.isEmpty();
    }

    /**
     * Returns the sorted names of the configured add-on directories (folder names).
     * @return sorted add-on names (empty if none configured)
     */
    public static List<String> addonNames() {
        parseAddonConfiguration();
        return addonNamesOrdered;
    }

    /**
     * Returns the canonical absolute path of an add-on directory by name.
     * @param name add-on folder name
     * @return canonical path, or null if not configured
     */
    public static Path addonPath(String name) {
        parseAddonConfiguration();
        AddonDir addon = addonDirByName.get(name);
        return addon != null ? addon.path() : null;
    }

    /**
     * Returns the configured add-on directories as {@code name -&gt; description}.
     * <p>
     * Descriptions are supplied by the administrator ({@code IDE_PROJECT_ADDON_DESC.N})
     * and never contain absolute paths, so that the map can safely be handed to an LLM.
     * </p>
     * @return add-on names with their descriptions (empty if none configured)
     */
    public static Map<String, String> listAddons() {
        parseAddonConfiguration();
        Map<String, String> result = new LinkedHashMap<>();
        for (String name : addonNamesOrdered) {
            result.put(name, addonDirByName.get(name).description());
        }
        return result;
    }

    /**
     * Returns the access mode of a configured add-on mount.
     * @param name add-on folder name
     * @return the effective mode (per-mount value, raised to {@code ro} by the global mode), or
     *         null if no such add-on is configured
     */
    public static Access addonAccess(String name) {
        parseAddonConfiguration();
        AddonDir addon = addonDirByName.get(name);
        return addon != null ? addon.access() : null;
    }

    /**
     * Returns all caller-selectable targets as {@code name -&gt; short description}.
     * <p>
     * In a single-project setup (no {@code IDE_PROJECT_FILTER}) this includes the main
     * project (base directory) plus all add-on directories. If a filter is configured the
     * project sub-directories cannot be enumerated without scanning the base directory,
     * so only the add-on directories are returned.
     * </p>
     * @return selectable target names with descriptions (never absolute paths)
     */
    public static Map<String, String> listProjects() {
        parseAddonConfiguration();
        Map<String, String> result = new LinkedHashMap<>();
        String baseProjectName = projectBaseName();
        if (baseProjectName != null && !needsProjectName()) {
            result.put(baseProjectName, "Main project directory");
        }
        result.putAll(listAddons());
        return result;
    }

    /**
     * Builds a short description of the available targets for tool schema parameter
     * descriptions (e.g. the {@code projectName} parameter). Never contains absolute paths.
     * <p>
     * A read-only target carries {@code read-only} in its parenthesis. That is what keeps a
     * model from choosing a mount it cannot write to: the write tools refuse it anyway
     * ({@link #assertWritable(Path, String)}), but a refusal after the attempt costs a round,
     * and the description is where the choice is made.
     * </p>
     * @return description text
     */
    public static String projectNameDescription() {
        Map<String, String> projects = listProjects();
        if (projects.isEmpty()) {
            return "Name of the project";
        }
        StringBuilder sb = new StringBuilder("Name of the project or add-on directory. Available targets: ");
        boolean first = true;
        for (Map.Entry<String, String> entry : projects.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            sb.append(entry.getKey());
            String description = entry.getValue();
            boolean readOnly = accessOfTarget(entry.getKey()) == Access.RO;
            boolean hasDescription = description != null && !description.isBlank();
            if (hasDescription || readOnly) {
                sb.append(" (");
                if (hasDescription) {
                    sb.append(description);
                }
                if (readOnly) {
                    sb.append(hasDescription ? ", read-only" : "read-only");
                }
                sb.append(")");
            }
            first = false;
        }
        return sb.toString();
    }

    /**
     * The access mode of a target named in the tool schema - a project name (the base
     * directory) or an add-on folder name.
     * @param targetName the name as the caller would pass it as {@code projectName}
     * @return the mode, {@link Access#RW} for an unknown name
     */
    private static Access accessOfTarget(String targetName) {
        Access addon = addonAccess(targetName);
        if (addon != null) {
            return addon;
        }
        Path base = projectBasePath();
        if (base != null && targetName.equals(base.getFileName().toString())) {
            return accessOf(base);
        }
        return Access.RW;
    }

    // ------------------------------------------------------------------
    // Access mode of a root (docs/filesystem.md §2, §4)
    // ------------------------------------------------------------------

    /**
     * Directory names inside a root that the model may read but never change - wherever they
     * appear, because a submodule carries its own metadata directory as well.
     * <p>
     * Looking into {@code .git} is legitimate (HEAD, refs, config and the logs are the reference
     * material a caller may need to understand a checkout). Changing it is not: the repository
     * metadata belongs to {@code git}, and a written {@code .git/hooks/*} would be an execution
     * path rather than a data change ({@code docs/filesystem.md} §10.1).
     * </p>
     */
    private static final List<String> RESERVED_DIRS = List.of(".git");

    /**
     * A configured root with its access mode: the project base directory (name {@code null})
     * or an add-on mount.
     */
    private record Root(String name, Path path, Access access) {}

    /**
     * The access mode of the given path, decided on the <em>resolved</em> path.
     * <p>
     * The decision is made against every configured root, with the <b>longest matching
     * prefix</b>, and not against the name the caller used: an add-on may lie inside the
     * project directory (or contain it), and then the same file has two names. Deciding on
     * the name would make {@code fs.writeFile("repository/x", ...)} pass while
     * {@code fs.writeFile("/repository/x", ...)} is refused.
     * </p>
     * <p>
     * A path that lies outside every root yields {@link Access#RO}: fail closed, because the
     * question "may I write here" must never be answered with "yes" for a path this class
     * does not know. A {@code ro} of an enclosing root wins against any more specific
     * {@code rw} below it - a read-only mount is not escaped by pointing the project directory
     * into it (the same rule as the global mode in §2.3, applied per root).
     * </p>
     * @param absolutePath the resolved path (a path that does not exist yet is allowed: the
     *        nearest existing ancestor is canonicalized, so that creating a file can be judged)
     * @return the access mode of the root the path belongs to (never null)
     */
    public static Access accessOf(Path absolutePath) {
        Root root = rootOf(absolutePath);
        return root != null ? root.access() : Access.RO;
    }

    /**
     * Refuses a write into a read-only root.
     * <p>
     * Called <em>before</em> the side effect (and before missing parent directories are
     * created, otherwise empty directories would appear in a read-only root). The operation
     * name is part of the message so that a caller can see what was refused
     * ({@code fs.writeFile}, {@code poi.save}, ...).
     * </p>
     * <p>
     * A writable root still has one place that belongs to another program: the repository
     * metadata directory (see {@link #RESERVED_DIRS}). The model may look into it - HEAD, refs,
     * config, logs are useful reference material - but changing it is the job of {@code git},
     * and a written {@code .git/hooks/*} would be an execution path, not a data change
     * ({@code docs/filesystem.md} §10.1). {@code git} itself is unaffected: it runs as a process,
     * and the git module has no command that writes (it is read-only).
     * </p>
     * @param absolutePath the resolved path that is about to be written
     * @param operation the name of the refusing call, e.g. {@code fs.writeFile}
     * @throws ReadOnlyAccessException if the path lies in a read-only root, in no root at all, or
     *         in a reserved directory of its root
     */
    public static void assertWritable(Path absolutePath, String operation) {
        Root root = rootOf(absolutePath);
        if (root == null) {
            throw new ReadOnlyAccessException(operation, null, null, null);
        }
        if (root.access() == Access.RO) {
            throw new ReadOnlyAccessException(operation, root.name(),
                    displayPath(root, absolutePath), null);
        }
        String reserved = reservedSegment(canonicalize(absolutePath), root);
        if (reserved != null) {
            throw new ReadOnlyAccessException(operation, root.name(),
                    displayPath(root, absolutePath), reserved);
        }
    }

    /**
     * Finds a reserved directory name on the way from the root down to the path.
     * @param canonical the canonicalized path
     * @param root the root the path belongs to
     * @return the reserved segment's name, or null if there is none
     */
    private static String reservedSegment(Path canonical, Root root) {
        for (Path segment : root.path().relativize(canonical)) {
            String name = segment.toString();
            for (String reserved : RESERVED_DIRS) {
                if (reserved.equals(name)) {
                    return reserved;
                }
            }
        }
        return null;
    }

    /**
     * Resolves the root the access decision is based on.
     * <p>
     * Two rules, both fail-closed:
     * </p>
     * <ul>
     *   <li>The <b>longest matching prefix</b> decides which root the path belongs to (and
     *       therefore how it is rendered in a message).</li>
     *   <li>A {@code ro} of <em>any</em> matching root wins against a more specific
     *       {@code rw} below it. Otherwise a read-only mount could be escaped by pointing the
     *       project directory into it - the same reasoning that makes the global mode beat a
     *       per-mount {@code rw} (§2.3): a restriction one takes back oneself is no
     *       restriction.</li>
     * </ul>
     * @param absolutePath the path, may be null
     * @return the deciding root, or null if the path lies outside every configured root
     */
    private static Root rootOf(Path absolutePath) {
        if (absolutePath == null) {
            return null;
        }
        parseAddonConfiguration();
        Path canonical = canonicalize(absolutePath);
        Root best = null;
        Root readOnlyRoot = null;
        Path base = projectBaseRealPath();
        if (base != null && canonical.startsWith(base)) {
            best = new Root(null, base, globalAccessMode);
            if (globalAccessMode == Access.RO) {
                readOnlyRoot = best;
            }
        }
        for (AddonDir addon : addonDirByName.values()) {
            if (!canonical.startsWith(addon.path())) {
                continue;
            }
            int length = addon.path().getNameCount();
            Root candidate = new Root(addon.name(), addon.path(), addon.access());
            if (best == null || length > best.path().getNameCount()) {
                best = candidate;
            }
            if (addon.access() == Access.RO
                    && (readOnlyRoot == null || length >= readOnlyRoot.path().getNameCount())) {
                readOnlyRoot = candidate;
            }
        }
        return readOnlyRoot != null ? readOnlyRoot : best;
    }

    /**
     * The canonical path of the root a path belongs to: the project base directory or an
     * add-on mount, decided by the longest matching prefix.
     * <p>
     * This answers "which root is this", not "may I write here" (that is {@link #accessOf(Path)},
     * which lets a {@code ro} of an enclosing root win). Two paths with equal root paths lie in
     * the same mount - which is the question a move has to ask, because a move across mounts is a
     * copy plus a delete ({@code docs/filesystem.md} §4.3).
     * </p>
     * @param absolutePath the resolved path, may be null
     * @return the canonical root path, or null if the path lies outside every configured root
     */
    public static Path rootPathOf(Path absolutePath) {
        if (absolutePath == null) {
            return null;
        }
        parseAddonConfiguration();
        Root root = containingRoot(canonicalize(absolutePath));
        return root != null ? root.path() : null;
    }

    /**
     * Whether the path <em>is</em> a configured root (the project base directory or a mount
     * itself, not something below it).
     * <p>
     * A root is created by the configuration and removed by the configuration: deleting or
     * creating it through a tool would be a write that hits the mount, not a file in it.
     * </p>
     * @param absolutePath the resolved path, may be null
     * @return true if the path is exactly a configured root
     */
    public static boolean isRoot(Path absolutePath) {
        if (absolutePath == null) {
            return false;
        }
        parseAddonConfiguration();
        Path canonical = canonicalize(absolutePath);
        Root root = containingRoot(canonical);
        return root != null && canonical.equals(root.path());
    }

    /**
     * Renders a path for a tool result: relative to the root it belongs to, with the mount prefix
     * for an add-on ({@code /repository/org/slf4j}) and without one for the project base directory.
     * <p>
     * This is the one rule for "which form does a path have in an answer", and its three cases are
     * the whole of it: inside the project base directory, inside an add-on mount, or (the third)
     * outside every configured root. In the third case the path is returned absolute - the caller
     * decides whether that may be shown ({@link #projectBasePathVisible()}). This method hides
     * nothing; it only decides which form carries the information. {@code JsFileSystem.toRelative}
     * is the same rule for paths that came through {@code resolveSafePath} - those are always
     * inside a root, so the third case cannot occur there.
     * </p>
     * @param absolutePath the path, may be null
     * @return the relative or mount-prefixed form; the normalized absolute path for a path outside
     *         every configured root; {@code "."} for a root itself
     */
    public static String displayPath(Path absolutePath) {
        if (absolutePath == null) {
            return ".";
        }
        parseAddonConfiguration();
        Root root = containingRoot(canonicalize(absolutePath));
        if (root != null) {
            return displayPath(root, absolutePath);
        }
        return absolutePath.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    /**
     * Whether the path lies inside a configured root (the project base directory or an add-on
     * mount).
     * <p>
     * The question a module asks when it has to name a path but absolute paths must not be shown
     * ({@code IDE_PROJECT_HIDE_BASE_PATH=true}): a path inside a root has a relative form, one
     * outside has none. It answers about the configuration only, not about access
     * ({@link #accessOf(Path)} does that).
     * </p>
     * @param absolutePath the path, may be null
     * @return true if the path lies inside a configured root
     */
    public static boolean isInsideAnyRoot(Path absolutePath) {
        if (absolutePath == null) {
            return false;
        }
        parseAddonConfiguration();
        return containingRoot(canonicalize(absolutePath)) != null;
    }

    /**
     * The name of the add-on mount a path belongs to.
     * @param absolutePath the path, may be null
     * @return the mount name, or null if the path lies inside the project base directory or
     *         outside every configured root
     */
    public static String mountNameOf(Path absolutePath) {
        if (absolutePath == null) {
            return null;
        }
        parseAddonConfiguration();
        Root root = containingRoot(canonicalize(absolutePath));
        return root != null ? root.name() : null;
    }

    /**
     * The root a canonical path belongs to, by longest matching prefix, without the access
     * decision.
     * @param canonical a canonicalized path
     * @return the containing root, or null if there is none
     */
    private static Root containingRoot(Path canonical) {
        Root best = null;
        Path base = projectBaseRealPath();
        if (base != null && canonical.startsWith(base)) {
            best = new Root(null, base, globalAccessMode);
        }
        for (AddonDir addon : addonDirByName.values()) {
            if (canonical.startsWith(addon.path())
                    && (best == null || addon.path().getNameCount() > best.path().getNameCount())) {
                best = new Root(addon.name(), addon.path(), addon.access());
            }
        }
        return best;
    }

    /**
     * Renders a path relative to its root for an error message, with the mount prefix for an
     * add-on ({@code /repository/org/slf4j}) and without one for the project base directory.
     * Never an absolute path: messages are read by the model.
     * @param root the root the path belongs to
     * @param absolutePath the path to render
     * @return the relative path, {@code .} for the root itself
     */
    private static String displayPath(Root root, Path absolutePath) {
        String relative = root.path().relativize(canonicalize(absolutePath)).toString().replace('\\', '/');
        if (root.name() == null) {
            return relative.isEmpty() ? "." : relative;
        }
        return relative.isEmpty() ? "/" + root.name() : "/" + root.name() + "/" + relative;
    }

    /**
     * The real (symbolic links resolved) path of the given path or of its nearest existing
     * ancestor, with the not yet existing rest appended. The same walk
     * {@code JsFileSystem.resolveSafePath} performs - a path that is about to be created has
     * to be judged by the directory it will land in.
     * @param absolutePath an absolute path
     * @return the canonicalized path
     */
    private static Path canonicalize(Path absolutePath) {
        Path normalized = absolutePath.toAbsolutePath().normalize();
        Path existing = normalized;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return normalized;
        }
        try {
            Path real = existing.toRealPath();
            Path rest = existing.relativize(normalized);
            return rest.toString().isEmpty() ? real : real.resolve(rest);
        } catch (IOException e) {
            LOGGER.debug("Couldn't canonicalize {}: {}", existing, e.getMessage());
            return normalized;
        }
    }

    /**
     * The canonical project base directory.
     * @return the real path of {@code IDE_PROJECT_DIR}, or null if it is not configured
     */
    private static Path projectBaseRealPath() {
        Path base = projectBasePath();
        if (base == null) {
            return null;
        }
        try {
            return base.toRealPath();
        } catch (IOException e) {
            LOGGER.debug("Couldn't resolve the project base directory: {}", e.getMessage());
            return base;
        }
    }

    /**
     * Signals a write into a read-only root (or into a path outside every root).
     * <p>
     * Deliberately <em>not</em> a {@code JsUserRuntimeException}: that exception belongs to the
     * JavaScript modules, while this one is thrown by the one place every tool shares. Each
     * layer translates it into its own error type and its own code (the js layer into
     * {@code JsErrorCode#READ_ONLY}), so that a script can branch on the kind of failure.
     * </p>
     */
    public static class ReadOnlyAccessException extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 20261220L;

        /** The refusing call, e.g. {@code fs.writeFile}. */
        private final String operation;

        /** The add-on mount name, or null for the project base directory or no root at all. */
        private final String rootName;

        /** The path relative to its root, or null if the path lies outside every root. */
        private final String displayPath;

        /** The reserved directory that caused the refusal, or null for a read-only root. */
        private final String reservedDir;

        /**
         * Creates the exception.
         * @param operation the refusing call
         * @param rootName the add-on mount name, null for the project base directory
         * @param displayPath the path relative to its root, null if outside every root
         * @param reservedDir the reserved directory (e.g. {@code .git}) that refuses the write,
         *        or null when the root's mode is the reason
         */
        ReadOnlyAccessException(String operation, String rootName, String displayPath, String reservedDir) {
            super(buildMessage(operation, rootName, displayPath, reservedDir));
            this.operation = operation;
            this.rootName = rootName;
            this.displayPath = displayPath;
            this.reservedDir = reservedDir;
        }

        /**
         * Builds the message. It names the mount and a relative path - never an absolute one.
         * @param operation the refusing call
         * @param rootName the add-on mount name, null for the project base directory
         * @param displayPath the path relative to its root
         * @param reservedDir the reserved directory that caused the refusal, or null
         * @return the message for the model
         */
        private static String buildMessage(String operation, String rootName, String displayPath,
                String reservedDir) {
            if (displayPath == null) {
                return "Access denied: the path is not within a permitted directory (" + operation + ").";
            }
            if (reservedDir != null) {
                return "Access denied: '" + displayPath + "' is inside '" + reservedDir + "' ("
                        + operation + "). The repository metadata can be read, but only git changes"
                        + " it - write into the work tree instead.";
            }
            if (rootName != null) {
                return "Access denied: '" + displayPath + "' is inside the read-only add-on directory '"
                        + rootName + "' (" + operation + "). Write into the project directory instead.";
            }
            return "Access denied: '" + displayPath + "' is inside the read-only project directory ("
                    + operation + ", " + PROP_PROJECT_ACCESS + "=ro).";
        }

        /**
         * The reserved directory that caused the refusal ({@code .git}).
         * @return the directory name, or null when the root's access mode is the reason
         */
        public String reservedDir() {
            return reservedDir;
        }

        /**
         * The refusing call.
         * @return e.g. {@code fs.writeFile}
         */
        public String operation() {
            return operation;
        }

        /**
         * The add-on mount name the refused path belongs to.
         * @return the mount name, or null for the project base directory (and for a path
         *         outside every root)
         */
        public String rootName() {
            return rootName;
        }

        /**
         * The refused path, relative to its root ({@code /repository/x.txt} for a mount,
         * {@code src/a.txt} for the project base directory).
         * @return the relative path, or null if the path lies outside every root
         */
        public String displayPath() {
            return displayPath;
        }
    }

    /**
     * Validates the add-on configuration (called once at server startup).
     * <p>
     * Throws {@link InvalidAddonConfiguration} if an add-on directory is missing, is
     * not a directory, has an empty/or duplicate folder name or lacks a mandatory
     * description ({@code IDE_PROJECT_ADDON_DESC.N}). Logs warnings for names that
     * conflict with a potential project sub-directory or with the project base directory.
     * </p>
     */
    public static void validateAddonConfiguration() {
        parseAddonConfiguration();
        Path base = projectBasePath();
        String baseText = base != null ? base.toString() : "(" + PROP_PROJECT_DIR + " not set)";
        String baseAccess = base != null ? accessOf(base).token() : "-";
        LOGGER.info("File-system roots: project={} ({}), global={}",
                baseText, baseAccess, globalAccessMode.token());
        for (String name : addonNamesOrdered) {
            AddonDir addon = addonDirByName.get(name);
            LOGGER.info("  add-on '{}' ({}) - {}", name, addon.access().token(), addon.description());
        }
        LOGGER.debug("Validated add-on configuration: {}", addonNamesOrdered);
    }

    /**
     * Clears the cached add-on configuration so that the numbered system properties
     * ({@code IDE_PROJECT_ADDON_DIR.N}, {@code IDE_PROJECT_ADDON_DESC.N},
     * {@code IDE_PROJECT_ADDON_ACCESS.N}, {@code IDE_PROJECT_ACCESS}) are re-read on
     * the next access.
     * <p>
     * Mainly intended for tests and administrative configuration reloads.
     * </p>
     */
    public static synchronized void resetAddonConfiguration() {
        addonDirByName = null;
        addonNamesOrdered = null;
        globalAccessMode = null;
    }

    /**
     * Looks up and validates a project by name.
     * Validates system properties, project filter, directory existence and path traversal.
     * <p>
     * Resolution order (see class javadoc): blank name &rarr; base/no-filter handling;
     * add-on folder name &rarr; add-on directory; otherwise the project logic
     * ({@code IDE_PROJECT_DIR/name} plus filter).
     * </p>
     *
     * @param projectName the name of the project or add-on folder to look up
     * @param result a map to store error messages if validation fails
     * @return a WorkProject instance if validation succeeds, null otherwise
     */
    public static WorkProject lookupProject(String projectName, Map<String, Object> result) {
        String projectDirProp = System.getProperty(PROP_PROJECT_DIR);
        if (projectDirProp == null || projectDirProp.isBlank()) {
            result.put("error", "System property IDE_PROJECT_DIR is not set");
            LOGGER.error("IDE_PROJECT_DIR system property is not defined.");
            return null;
        }

        Path projectBaseDir = Paths.get(projectDirProp).toAbsolutePath().normalize();
        if (!Files.exists(projectBaseDir)) {
            result.put("error", "Project base directory does not exist.");
            LOGGER.error("Project base directory does not exist: {}", projectBaseDir);
            return null;
        }

        String projectFilterProp = System.getProperty(PROP_PROJECT_FILTER);
        Pattern projectFilterPattern = compileProjectFilter(result);
        if (projectFilterPattern == null && result.containsKey("error")) {
            return null;
        }

        // 1) Blank name: no filter -> the base directory itself; with filter -> error.
        if (projectName == null || projectName.isBlank()) {
            if (projectFilterPattern != null) {
                result.put("error", "Project name is required.");
                LOGGER.warn("Project name is missing but IDE_PROJECT_FILTER ({}) is set.", projectFilterProp);
                return null;
            }
            return new WorkProject(projectBaseDir, projectBaseDir,
                    projectBaseDir.getFileName().toString(), accessOf(projectBaseDir));
        }

        // 2) Add-on folder name (independent of any filter).
        AddonDir addon = addonByName(projectName);
        if (addon != null) {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Resolved project '{}' to add-on directory.", projectName);
            }
            return new WorkProject(addon.path(), addon.path(), addon.name(), addon.access());
        }

        // 3) Filter check for project sub-directories.
        if (projectFilterPattern != null && !projectFilterPattern.matcher(projectName).matches()) {
            result.put("error", "Project name '" + projectName + "' is not allowed by filter");
            LOGGER.warn("Access denied to project '{}' due to filter.", projectName);
            return null;
        }

        // 4) Base directory itself (no filter, name equals the base folder name).
        if (projectFilterPattern == null && projectName.equals(projectBaseDir.getFileName().toString())) {
            return new WorkProject(projectBaseDir, projectBaseDir,
                    projectBaseDir.getFileName().toString(), accessOf(projectBaseDir));
        }

        // 5) Project sub-directory.
        Path projectDir = projectBaseDir.resolve(projectName).normalize();
        if (!projectDir.startsWith(projectBaseDir)) {
            result.put("error", "Project directory is outside base directory, access denied");
            LOGGER.warn("Attempted directory traversal in project name: {}", projectName);
            return null;
        }

        if (!Files.exists(projectDir)) {
            result.put("error", "Project directory does not exist: " + projectBaseDir.relativize(projectDir));
            LOGGER.error("Project directory does not exist: {}", projectDir);
            return null;
        }

        return new WorkProject(projectBaseDir, projectDir, projectName, accessOf(projectDir));
    }

    /**
     * Compiles the project filter regex, if configured.
     * @param result result map (an "error" entry is added on invalid syntax)
     * @return the compiled pattern, or null if none configured or on error
     */
    private static Pattern compileProjectFilter(Map<String, Object> result) {
        String projectFilterProp = System.getProperty(PROP_PROJECT_FILTER);
        if (projectFilterProp == null || projectFilterProp.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(projectFilterProp);
        } catch (PatternSyntaxException e) {
            result.put("error", "Invalid regex in IDE_PROJECT_FILTER");
            LOGGER.error("Invalid regex in IDE_PROJECT_FILTER: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Returns the folder name of the project base directory, or null if not configured.
     * @return base folder name
     */
    private static String projectBaseName() {
        String projectDirProp = System.getProperty(PROP_PROJECT_DIR);
        if (projectDirProp == null || projectDirProp.isBlank()) {
            return null;
        }
        try {
            return Paths.get(projectDirProp).toAbsolutePath().normalize().getFileName().toString();
        } catch (RuntimeException e) {
            LOGGER.debug("Couldn't determine project base folder name: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Returns the add-on directory with the given folder name.
     * @param name add-on folder name
     * @return add-on, or null if not configured
     */
    private static AddonDir addonByName(String name) {
        parseAddonConfiguration();
        return addonDirByName.get(name);
    }

    /**
     * Parses and validates the add-on configuration from the numbered system properties
     * {@code IDE_PROJECT_ADDON_DIR.N}, {@code IDE_PROJECT_ADDON_DESC.N} and
     * {@code IDE_PROJECT_ADDON_ACCESS.N}, plus the global {@code IDE_PROJECT_ACCESS}.
     * <p>
     * Runs once (lazily); throws {@link InvalidAddonConfiguration} on a fatal
     * misconfiguration (missing description, inaccessible path, duplicate name, access mode
     * without a directory, gap in the numbering, unknown access value) and
     * {@link IllegalStateException} for an invalid global mode. Values are validated strictly:
     * an unrecognized value aborts with the property name and the value in quotes instead of
     * falling back to a default - a {@code ro} the operator believes in and does not get is the
     * one failure mode this class must not have.
     * </p>
     */
    private static synchronized void parseAddonConfiguration() {
        if (addonDirByName != null) {
            return;
        }
        Access globalAccess = globalAccessFromProperty();
        Map<String, AddonDir> addons = new LinkedHashMap<>();
        TreeMap<Integer, Boolean> indices = new TreeMap<>();
        for (String propertyName : System.getProperties().stringPropertyNames()) {
            if (propertyName.startsWith(PROP_ADDON_DIR_PREFIX)) {
                String indexString = propertyName.substring(PROP_ADDON_DIR_PREFIX.length());
                try {
                    indices.put(Integer.parseInt(indexString), Boolean.TRUE);
                } catch (NumberFormatException e) {
                    LOGGER.warn("Ignoring property with invalid add-on index: {}", propertyName);
                }
            }
        }
        checkAddonAccessProperties(indices);
        checkAddonNumbering(indices);

        for (int index : indices.keySet()) {
            String dirProperty = PROP_ADDON_DIR_PREFIX + index;
            String dirValue = System.getProperty(dirProperty);
            if (dirValue == null || dirValue.isBlank()) {
                String msg = dirProperty + " is blank/not set. Each add-on directory property must have a value.";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
            String descProperty = PROP_ADDON_DESC_PREFIX + index;
            String description = System.getProperty(descProperty);
            if (description == null || description.isBlank()) {
                String msg = descProperty + " is missing/blank for " + dirProperty
                        + ". A description is mandatory so that no absolute path is exposed to the LLM; "
                        + "configure it explicitly if the LLM should know the location.";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }

            Path rawPath = expandHome(dirValue);
            Path path;
            try {
                path = rawPath.toAbsolutePath().normalize().toRealPath();
            } catch (IOException e) {
                String msg = dirProperty + " is not accessible: " + rawPath + " (" + e.getMessage() + ")";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
            if (!Files.isDirectory(path)) {
                String msg = dirProperty + " is not a directory: " + rawPath;
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }

            String name = path.getFileName().toString();
            if (name.isEmpty() || name.isBlank()) {
                String msg = dirProperty + " has no folder name: " + rawPath;
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
            if (addons.containsKey(name)) {
                String msg = "Duplicate add-on folder name '" + name + "' (" + dirProperty + "); "
                        + "add-on names must be unique.";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
            addons.put(name, new AddonDir(name, path, description.trim(), addonAccess(index, globalAccess)));
        }

        warnAboutConflicts(addons);

        // The mode is published before the map: a concurrent reader that sees the map must not
        // see a snapshot whose global mode is still null.
        globalAccessMode = globalAccess;
        addonDirByName = Collections.unmodifiableMap(addons);
        List<String> names = new ArrayList<>(addons.keySet());
        Collections.sort(names);
        addonNamesOrdered = Collections.unmodifiableList(names);
    }

    /**
     * Reads the global access mode from {@code IDE_PROJECT_ACCESS}.
     * @return the mode, {@link Access#RW} if the property is unset
     * @throws IllegalStateException if the value is neither {@code ro} nor {@code rw}
     */
    private static Access globalAccessFromProperty() {
        String value = System.getProperty(PROP_PROJECT_ACCESS);
        if (value == null || value.isBlank()) {
            return Access.RW;
        }
        Access access = Access.parse(value);
        if (access == null) {
            throw new IllegalStateException("Invalid value for system property '"
                    + PROP_PROJECT_ACCESS + "': \"" + value + "\" (expected: ro or rw)");
        }
        return access;
    }

    /**
     * Reads the effective access mode of one add-on mount.
     * <p>
     * {@code IDE_PROJECT_ADDON_ACCESS.N} is optional ({@link Access#RW} is the default).
     * A global {@code ro} wins: a mount cannot re-open what the global mode closed.
     * </p>
     * @param index the add-on index
     * @param globalAccess the global mode
     * @return the effective mode of the mount
     * @throws InvalidAddonConfiguration if the configured value is neither {@code ro} nor {@code rw}
     */
    private static Access addonAccess(int index, Access globalAccess) {
        String propertyName = PROP_ADDON_ACCESS_PREFIX + index;
        String value = System.getProperty(propertyName);
        Access declared = Access.RW;
        if (value != null && !value.isBlank()) {
            declared = Access.parse(value);
            if (declared == null) {
                String msg = "Invalid value for " + propertyName + ": \"" + value
                        + "\" (expected: ro or rw)";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
        }
        return globalAccess == Access.RO ? Access.RO : declared;
    }

    /**
     * Checks that every {@code IDE_PROJECT_ADDON_ACCESS.N} belongs to a configured directory.
     * <p>
     * An access mode without a mount is a typo that would silently lose the restriction (the
     * mount it was meant for keeps {@code rw}), so it aborts like the other misconfigurations.
     * </p>
     * @param dirIndices the indices of the configured {@code IDE_PROJECT_ADDON_DIR.N} properties
     * @throws InvalidAddonConfiguration if an access property has no directory or an unusable index
     */
    private static void checkAddonAccessProperties(TreeMap<Integer, Boolean> dirIndices) {
        for (String propertyName : System.getProperties().stringPropertyNames()) {
            if (!propertyName.startsWith(PROP_ADDON_ACCESS_PREFIX)) {
                continue;
            }
            String indexString = propertyName.substring(PROP_ADDON_ACCESS_PREFIX.length());
            int index;
            try {
                index = Integer.parseInt(indexString);
            } catch (NumberFormatException e) {
                String msg = "Invalid add-on index in " + propertyName + " ('" + indexString + "')";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
            if (!dirIndices.containsKey(index)) {
                String msg = propertyName + " is set but " + PROP_ADDON_DIR_PREFIX + index
                        + " is not - an access mode without an add-on directory is a configuration error";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
        }
    }

    /**
     * Checks that the add-on directories are numbered 1..n without a gap.
     * @param dirIndices the indices of the configured {@code IDE_PROJECT_ADDON_DIR.N} properties
     * @throws InvalidAddonConfiguration if an index is missing
     */
    private static void checkAddonNumbering(TreeMap<Integer, Boolean> dirIndices) {
        if (dirIndices.isEmpty()) {
            return;
        }
        int expected = 1;
        for (int index : dirIndices.keySet()) {
            if (index != expected) {
                String msg = "Add-on directory numbering has a gap: " + PROP_ADDON_DIR_PREFIX
                        + expected + " is missing (configured indices: " + dirIndices.keySet() + ")";
                LOGGER.error(msg);
                throw new InvalidAddonConfiguration(msg);
            }
            expected++;
        }
    }

    /**
     * Logs warnings for add-on directories that conflict with the project base directory
     * or with potential project sub-directories.
     * @param addons the parsed add-on directories
     */
    private static void warnAboutConflicts(Map<String, AddonDir> addons) {
        String projectDirProp = System.getProperty(PROP_PROJECT_DIR);
        if (projectDirProp == null || projectDirProp.isBlank()) {
            return;
        }
        Path base;
        try {
            base = Paths.get(projectDirProp).toAbsolutePath().normalize().toRealPath();
        } catch (IOException e) {
            LOGGER.debug("Couldn't resolve project directory for add-on conflict check: {}", e.getMessage());
            return;
        }
        for (AddonDir addon : addons.values()) {
            Path addonPath = addon.path();
            if (addonPath.equals(base)) {
                LOGGER.warn("Add-on directory '{}' is identical to the project directory (IDE_PROJECT_DIR).",
                        addon.name());
            } else if (addonPath.startsWith(base)) {
                Path relative = base.relativize(addonPath);
                if (relative.getNameCount() == 1 && relative.getName(0).toString().equals(addon.name())) {
                    LOGGER.warn("Add-on directory '{}' is a direct subdirectory of the project directory; "
                            + "the add-on name shadows a potential project sub-directory (the add-on wins).",
                            addon.name());
                } else {
                    LOGGER.warn("Add-on directory '{}' is located inside the project directory.", addon.name());
                }
            } else if (base.startsWith(addonPath)) {
                LOGGER.warn("Add-on directory '{}' contains the project directory (IDE_PROJECT_DIR).",
                        addon.name());
            }
        }
    }

    /**
     * Expands a leading {@code ~} to the user's home directory.
     * @param value path expression
     * @return a Path with {@code ~} expanded (not yet normalized)
     */
    private static Path expandHome(String value) {
        if (value.equals("~") || value.startsWith("~/") || value.startsWith("~\\")) {
            return Paths.get(System.getProperty("user.home"), value.substring(1));
        }
        return Paths.get(value);
    }
}
