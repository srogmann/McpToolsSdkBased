package org.rogmann.mcp2sdk.m2;

import org.rogmann.mcp2sdk.WorkProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.Attributes;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Static checks on a POM - <b>without starting Maven</b>.
 *
 * <h3>What it is, and what it is not</h3>
 * <p>
 * It reads a POM, walks its parent chain (through {@code <relativePath>}, then the local
 * repository) and answers, for every <em>declared</em> dependency, which version the declared
 * layer of this project pins and <em>where that pin comes from</em>: this POM, the
 * {@code dependencyManagement} of a parent, or an imported BOM. Every statement names the file
 * and the line it was decided at, so a reader can check it instead of believing it.
 * </p>
 * <p>
 * It is <b>not</b> an effective POM and not a resolver. Not evaluated - and said so in
 * {@link Result#notChecked()}: transitive dependencies, Maven's version mediation
 * (nearest-wins), profiles and their activation, {@code settings.xml} (mirrors, profiles,
 * {@code <localRepository>}), plugin configuration, and properties handed in with {@code -D}.
 * Those are exactly the answers a Maven run gives ({@code m2.tree} with
 * {@code {verbose: true}} <em>is</em> the conflict view) - and the reason this class exists is
 * the other side of that coin: a Maven run after a POM change needs a human decision
 * ({@code docs/maven-guard.md} §1), a lint does not.
 * </p>
 *
 * <h3>Findings are categorised, not "errors"</h3>
 * <ul>
 *   <li>{@code certain} - decidable from what was read (a well-formedness problem, a duplicate
 *       declaration, a {@code <module>} that does not exist, a relativePath that points at a
 *       different POM).</li>
 *   <li>{@code undecidable} - true for the layer that was read, but the effective model can
 *       still answer it: a version that no POM of the chain pins may come from a profile or
 *       from {@code -D}. Calling that an error is the false truth promise this class avoids.</li>
 *   <li>{@code informational} - worth knowing, nothing to fix (the POM declares profiles, so the
 *       lint cannot see everything; the POM carries a DOCTYPE).</li>
 * </ul>
 */
public final class PomLint {

    private static final Logger LOGGER = LoggerFactory.getLogger(PomLint.class);

    /** A {@code ${...}} reference. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^{}]+)}");

    /** The scopes Maven knows (see the POM reference, "Dependency Scope"). */
    private static final Set<String> SCOPES =
            Set.of("compile", "test", "provided", "runtime", "system", "import");

    /** Upper bound of the parent walk - a chain of 20 is already pathological. */
    private static final int MAX_PARENT_DEPTH = 20;

    /** How many rounds {@code ${...}} is substituted before the answer is "unresolved". */
    private static final int MAX_INTERPOLATION_ROUNDS = 10;

    /** The sentence every "undecidable" finding carries about what was not read. */
    private static final String NOT_READ =
            "read: this POM, its parent chain and .mvn/maven.config; not read: profiles, "
                    + "settings.xml, -D properties, transitive dependencies";

    private PomLint() {
        // Utility class
    }

    // ========================================================================
    // Model
    // ========================================================================

    /**
     * A dependency as written in a POM.
     *
     * @param groupId      as written (may contain {@code ${...}})
     * @param artifactId   as written
     * @param version      as written, may be null
     * @param scope        as written, may be null
     * @param type         as written, may be null
     * @param classifier   as written, may be null
     * @param optional     as written, may be null
     * @param line         1-based line of the {@code <dependency>} element
     */
    public record Dep(String groupId, String artifactId, String version, String scope, String type,
                      String classifier, String optional, int line) {

        /** {@code groupId:artifactId} as written. */
        String ga() {
            return groupId + ":" + artifactId;
        }
    }

    /** The {@code <parent>} block of a POM. */
    public record Parent(String groupId, String artifactId, String version, String relativePath,
 boolean relativePathSet, int line) {

        /** {@code groupId:artifactId:version} as written */
        public String gav() {
            return groupId + ":" + artifactId + ":" + version;
        }
    }

    /**
     * The parts of a POM this lint reads.
     *
     * @param groupId      effective groupId (from the parent when the POM does not declare one)
     * @param version      effective version (same rule)
     * @param profiles     true if the POM declares {@code <profiles>}
     * @param doctype      true if the document carried a DOCTYPE
     */
    public record RawPom(Path file, String groupId, String artifactId, String version,
                         String packaging, Parent parent, Map<String, String> properties,
                         List<String> modules, List<Dep> dependencies, List<Dep> managed,
                         boolean profiles, boolean doctype) {
    }

    /** One link of the parent chain, as it was actually found. */
    public record ParentLink(String gav, String resolvedFrom, String path, String note) {

        /** Map view for JavaScript. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("gav", gav);
            m.put("resolvedFrom", resolvedFrom);
            m.put("path", path);
            if (note != null) {
                m.put("note", note);
            }
            return m;
        }
    }

    /**
     * Where the version of a declared dependency comes from.
     *
     * @param ga          {@code groupId:artifactId}
     * @param version     the pinned version (may still contain {@code ${...}} if unresolved)
     * @param scope       the declared scope, {@code compile} when none was written
     * @param versionFrom {@code declared}, {@code managed} or {@code none}
     * @param by          the place the pin was read: file and line
     * @param property    the {@code ${...}} expression the version was written as, or null
     * @param resolved    true if no {@code ${...}} remained
     * @param line        line of the {@code <dependency>} element of this dependency
     */
    public record VersionInfo(String ga, String version, String scope, String type,
                              String classifier, String versionFrom, String by, String property,
                              boolean resolved, int line) {

        /** Map view for JavaScript. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ga", ga);
            m.put("version", version);
            m.put("scope", scope);
            if (type != null) {
                m.put("type", type);
            }
            if (classifier != null) {
                m.put("classifier", classifier);
            }
            m.put("versionFrom", versionFrom);
            m.put("by", by);
            if (property != null) {
                m.put("property", property);
            }
            m.put("resolved", resolved);
            return m;
        }
    }

    /** One finding. {@code severity} is {@code certain}, {@code undecidable} or {@code informational}. */
    public record Finding(String severity, String code, String element, Integer line, String message) {

        /** Map view for JavaScript. */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("severity", severity);
            m.put("code", code);
            if (element != null) {
                m.put("element", element);
            }
            if (line != null) {
                m.put("line", line);
            }
            m.put("message", message);
            return m;
        }
    }

    /** What the lint read and what it found. */
    public record Result(Path pom, RawPom model, List<ParentLink> parents,
                         List<VersionInfo> versions, List<Finding> findings,
                         List<String> notChecked, Map<String, String> mavenConfig,
                         boolean parsed) {
    }

    // ========================================================================
    // Entry points
    // ========================================================================

    /**
     * Lints a POM: parent chain, version provenance of every declared dependency, findings.
     *
     * @param pomFile     the POM (an absolute path; the caller resolves sandbox paths)
     * @param repo        the repository root to look parents and BOMs up in
     * @return the result - never null; an unreadable XML document is a {@code certain} finding
     * @throws IOException if the file itself cannot be read
     */
    public static Result lint(Path pomFile, Path repo) throws IOException {
        List<Finding> findings = new ArrayList<>();
        List<String> notChecked = List.of(
                "transitive dependencies and Maven's version mediation (nearest-wins)",
                "profiles and their activation (JDK, OS, property, file)",
                "settings.xml: mirrors, profiles, <localRepository>",
                "plugin configuration and the build lifecycle",
                "properties given on the command line (-D)");
        RawPom child;
        try {
            child = parse(pomFile);
        } catch (SAXParseException e) {
            // Not well-formed: that is a finding, not an exception - it is the one thing a lint
            // can say about such a file, and it is certainly true.
            findings.add(new Finding("certain", "xml_not_well_formed", "project", e.getLineNumber(),
                    "the POM is not well-formed (" + e.getMessage() + "); Maven cannot read "
                            + "it either"));
            return new Result(pomFile, null, List.of(), List.of(), findings, notChecked, Map.of(),
                    false);
        } catch (SAXException e) {
            findings.add(new Finding("certain", "xml_not_well_formed", "project", null,
                    "the POM could not be parsed (" + e.getMessage() + ")"));
            return new Result(pomFile, null, List.of(), List.of(), findings, notChecked, Map.of(),
                    false);
        }

        Map<String, String> mavenConfig = mavenConfig(pomFile);
        Chain chain = resolveChain(pomFile, child, repo, mavenConfig, findings);

        // Properties: nearest POM wins (Maven's effective-model order), then the CI-friendly
        // placeholders from .mvn/maven.config, then the built-in project.* values.
        Map<String, String> props = new LinkedHashMap<>(mavenConfig);
        for (RawPom pom : chain.poms()) {
            for (Map.Entry<String, String> e : pom.properties().entrySet()) {
                props.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        putBuiltins(props, child);

        if (child.profiles()) {
            findings.add(new Finding("informational", "pom_has_profiles", "profiles", null,
                    "the POM declares profiles: dependencies and properties inside them are not "
                            + "part of this lint"));
        }
        if (child.doctype()) {
            findings.add(new Finding("informational", "pom_has_doctype", "project", 1,
                    "the POM declares a DOCTYPE; Maven does not fetch it, and neither does this "
                            + "lint"));
        }
        checkModules(child, findings);
        checkDeclarations(child, findings);

        List<VersionInfo> versions = new ArrayList<>();
        for (Dep d : child.dependencies()) {
            versions.add(versionOf(d, child, chain, props, repo, findings));
        }
        return new Result(pomFile, child, chain.links(), versions, findings, notChecked,
                mavenConfig, true);
    }

    /**
     * The parent chain only - what {@code m2.parents} answers.
     *
     * @param pomFile the POM
     * @param repo    the repository root to look parents up in
     * @return the links, plus the findings collected while walking
     */
    public static Result parents(Path pomFile, Path repo) throws IOException {
        List<Finding> findings = new ArrayList<>();
        RawPom child;
        try {
            child = parse(pomFile);
        } catch (SAXException e) {
            findings.add(new Finding("certain", "xml_not_well_formed", "project",
                    e instanceof SAXParseException pe ? pe.getLineNumber() : null,
                    "the POM is not well-formed XML (" + e.getMessage() + ")"));
            return new Result(pomFile, null, List.of(), List.of(), findings, List.of(), Map.of(),
                    false);
        }
        Map<String, String> config = mavenConfig(pomFile);
        Chain chain = resolveChain(pomFile, child, repo, config, findings);
        return new Result(pomFile, child, chain.links(), List.of(), findings, List.of(),
                config, true);
    }

    // ========================================================================
    // Parent chain
    // ========================================================================

    /** The chain: the POMs from the child upwards, and the links describing how each was found. */
    private record Chain(List<RawPom> poms, List<ParentLink> links) {
    }

    /**
     * Walks the parent chain. Maven's order: {@code <relativePath>} first (default
     * {@code ../pom.xml}, an empty element disables it), verified by comparing the coordinates;
     * if that fails, the local repository.
     */
    private static Chain resolveChain(Path pomFile, RawPom child, Path repo,
                                      Map<String, String> mavenConfig, List<Finding> findings) {
        List<RawPom> poms = new ArrayList<>();
        List<ParentLink> links = new ArrayList<>();
        poms.add(child);
        Set<String> seen = new LinkedHashSet<>();
        RawPom current = child;
        for (int depth = 0; depth < MAX_PARENT_DEPTH && current.parent() != null; depth++) {
            Parent declared = current.parent();
            String gav = declared.gav();
            if (!seen.add(gav)) {
                findings.add(new Finding("certain", "parent_cycle", "parent", declared.line(),
                        "the parent chain loops at " + gav));
                break;
            }
            RawPom found = null;
            String from = null;
            String note = null;
            String path;

            Path relative = relativePathCandidate(current, declared);
            if (relative != null && Files.isRegularFile(relative)) {
                RawPom candidate = parseQuietly(relative);
                if (candidate != null && sameCoordinates(declared, candidate)) {
                    found = candidate;
                    from = "relativePath";
                    note = null;
                } else {
                    // Maven warns and falls back to the repository - so do we, and say that the
                    // relativePath is stale instead of silently ignoring it.
                    String declaredPath = declared.relativePathSet()
                            ? declared.relativePath() : "../pom.xml";
                    note = candidate == null
                            ? "<relativePath>" + declaredPath + "</relativePath> is not a "
                                    + "readable POM"
                            : "<relativePath>" + declaredPath + "</relativePath> declares "
                                    + candidate.groupId() + ":" + candidate.artifactId() + ":"
                                    + candidate.version() + ", not " + gav;
                    findings.add(new Finding("certain", "parent_relative_path_mismatch",
                            "parent/relativePath", declared.line(), note));
                }
            }

            if (found == null) {
                Path inRepo = repoPom(declared, repo, current, mavenConfig);
                if (inRepo == null) {
                    findings.add(new Finding("undecidable", "parent_version_unresolved", "parent",
                            declared.line(), "the parent version of " + gav + " uses a property "
                                    + "that no POM of the chain defines; an offline Maven run "
                                    + "would fail too unless the property comes from -D or a "
                                    + "profile"));
                    links.add(new ParentLink(gav, "missing", null,
                            "version could not be resolved statically"));
                    break;
                }
                if (Files.isRegularFile(inRepo)) {
                    RawPom candidate = parseQuietly(inRepo);
                    if (candidate != null) {
                        found = candidate;
                        from = "repository";
                    }
                }
                if (found == null) {
                    findings.add(new Finding("certain", "parent_not_found", "parent",
                            declared.line(), "the parent " + gav + " was found neither through "
                                    + "<relativePath> nor in the local repository ("
                                    + WorkProject.displayPath(repo) + "); an offline Maven run "
                                    + "would fail"));
                    links.add(new ParentLink(gav, "missing",
                            WorkProject.displayPath(inRepo), null));
                    break;
                }
            }
            path = WorkProject.displayPath(found.file());
            links.add(new ParentLink(gav, from, path, note));
            poms.add(found);
            current = found;
        }
        if (current.parent() != null && links.size() >= MAX_PARENT_DEPTH) {
            findings.add(new Finding("certain", "parent_chain_too_deep", "parent",
                    current.parent().line(), "the parent chain is longer than " + MAX_PARENT_DEPTH
                            + " links; the walk stopped there"));
        }
        return new Chain(poms, links);
    }

    /** The file a {@code <relativePath>} points at, or null if the element disables it. */
    private static Path relativePathCandidate(RawPom pom, Parent declared) {
        String rel;
        if (declared.relativePathSet()) {
            rel = declared.relativePath();
            if (rel == null || rel.isBlank()) {
                return null; // <relativePath/> switches the local lookup off
            }
        } else {
            rel = "../pom.xml";
        }
        Path dir = pom.file().getParent();
        Path candidate = dir.resolve(rel).normalize();
        return Files.isDirectory(candidate) ? candidate.resolve("pom.xml") : candidate;
    }

    /** Whether a candidate POM is the parent that was declared. */
    private static boolean sameCoordinates(Parent declared, RawPom candidate) {
        return declared.groupId().equals(candidate.groupId())
                && declared.artifactId().equals(candidate.artifactId())
                && (declared.version().equals(candidate.version())
                    || declared.version().contains("${"));
    }

    /**
     * The POM in the local repository, derived from the coordinates. The version may be a
     * property ({@code ${revision}}): it is substituted from the POMs read so far and the
     * CI-friendly properties of {@code .mvn/maven.config}.
     * @return the path, or null if the version could not be determined at all
     */
    private static Path repoPom(Parent declared, Path repo, RawPom current,
                                Map<String, String> mavenConfig) {
        Map<String, String> props = new LinkedHashMap<>(mavenConfig);
        for (Map.Entry<String, String> e : current.properties().entrySet()) {
            props.putIfAbsent(e.getKey(), e.getValue());
        }
        String version = interpolate(declared.version(), props, null);
        if (version.contains("${")) {
            return null;
        }
        String group = interpolate(declared.groupId(), props, null);
        String artifact = interpolate(declared.artifactId(), props, null);
        if (group.contains("${") || artifact.contains("${")) {
            return null;
        }
        return repo.resolve(group.replace('.', '/')).resolve(artifact).resolve(version)
                .resolve(artifact + "-" + version + ".pom");
    }

    // ========================================================================
    // Versions: where does the pin come from?
    // ========================================================================

    private static VersionInfo versionOf(Dep d, RawPom child, Chain chain, Map<String, String> props,
                                         Path repo, List<Finding> findings) {
        String group = interpolate(d.groupId(), props, null);
        String artifact = interpolate(d.artifactId(), props, null);
        String ga = group + ":" + artifact;
        String scope = d.scope() == null || d.scope().isBlank() ? "compile" : d.scope().trim();
        String declaredWhere = WorkProject.displayPath(child.file()) + ":" + d.line();

        if (d.version() != null && !d.version().isBlank()) {
            Set<String> unresolved = new LinkedHashSet<>();
            String version = interpolate(d.version(), props, unresolved);
            String property = d.version().contains("${") ? d.version().trim() : null;
            if (!unresolved.isEmpty()) {
                findings.add(new Finding("undecidable", "dependency_version_unresolved",
                        "dependency", d.line(), "the version of " + ga + " uses "
                                + names(unresolved) + ", which no POM of the chain defines"));
            }
            return new VersionInfo(ga, version, scope, d.type(), d.classifier(), "declared",
                    declaredWhere, property, unresolved.isEmpty(), d.line());
        }

        // No version here: the dependencyManagement of this POM, then of each parent, then the
        // BOMs imported there. Maven's order is nearest-wins (the order of chain.poms()), and
        // within one POM the import sits where it is written - so a BOM is expanded exactly at
        // the position of its import, and the first hit wins.
        for (RawPom owner : chain.poms()) {
            String ownerWhere = WorkProject.displayPath(owner.file());
            for (Dep m : owner.managed()) {
                String where = ownerWhere + ":" + m.line();
                if ("import".equals(trim(m.scope())) && "pom".equals(trim(m.type()))) {
                    VersionInfo fromBom = versionFromBom(m, where, ga, scope, d, repo, props,
                            findings);
                    if (fromBom != null) {
                        return fromBom;
                    }
                    continue;
                }
                if (!ga.equals(gaOf(m, props))) {
                    continue;
                }
                Set<String> unresolved = new LinkedHashSet<>();
                String version = interpolate(trim(m.version()), props, unresolved);
                if (version == null || version.isBlank()) {
                    continue; // a management entry without a version pins nothing
                }
                if (!unresolved.isEmpty()) {
                    findings.add(new Finding("undecidable", "dependency_version_unresolved",
                            "dependency", d.line(), "the managed version of " + ga + " ("
                                    + where + ") uses " + names(unresolved)
                                    + ", which no POM of the chain defines"));
                }
                return new VersionInfo(ga, version, scope, d.type(), d.classifier(), "managed",
                        where, trim(m.version()), unresolved.isEmpty(), d.line());
            }
        }
        findings.add(new Finding("undecidable", "dependency_without_version",
                "dependency", d.line(), "no version is declared for " + ga + " and no "
                        + "dependencyManagement entry of this POM or its parents pins one; "
                        + "Maven would take it from a place this lint does not read (a profile, "
                        + "an imported BOM it could not find, or -D)"));
        return new VersionInfo(ga, null, scope, d.type(), d.classifier(), "none", null, null,
                false, d.line());
    }

    /**
     * Looks a dependency up in an imported BOM ({@code <scope>import</scope>} +
     * {@code <type>pom</type>} in a {@code dependencyManagement}).
     *
     * @param importEntry the import declaration of the owning POM
     * @param importWhere  file and line of that declaration
     * @param ga           the dependency to look for
     * @return the version info, or null if the BOM is not here or does not manage the artifact
     */
    private static VersionInfo versionFromBom(Dep importEntry, String importWhere, String ga,
                                             String scope, Dep d, Path repo,
                                             Map<String, String> props, List<Finding> findings) {
        String bomVersion = trim(importEntry.version()) == null ? null
                : interpolate(trim(importEntry.version()), props, null);
        if (bomVersion == null || bomVersion.contains("${")) {
            return null; // an import whose version is unknown cannot be looked up
        }
        String bomGroup = interpolate(importEntry.groupId(), props, null);
        String bomArtifact = interpolate(importEntry.artifactId(), props, null);
        String bomGa = bomGroup + ":" + bomArtifact + ":" + bomVersion;
        Path bomPom = repo.resolve(bomGroup.replace('.', '/')).resolve(bomArtifact)
                .resolve(bomVersion).resolve(bomArtifact + "-" + bomVersion + ".pom");
        RawPom bom = Files.isRegularFile(bomPom) ? parseQuietly(bomPom) : null;
        if (bom == null) {
            // Not a certain finding: the BOM may exist remotely, this lint reads the local
            // repository only.
            findings.add(new Finding("undecidable", "bom_not_found",
                    "dependencyManagement/dependency", importEntry.line(),
                    "the imported BOM " + bomGa + " is not in the local repository ("
                            + WorkProject.displayPath(repo) + "); it may exist remotely"));
            return null;
        }
        for (Dep bm : bom.managed()) {
            if (!ga.equals(gaOf(bm, props))) {
                continue;
            }
            Set<String> unresolved = new LinkedHashSet<>();
            String version = interpolate(trim(bm.version()), props, unresolved);
            if (version == null || version.isBlank()) {
                continue; // the BOM manages the artifact without a version - pins nothing
            }
            if (!unresolved.isEmpty()) {
                findings.add(new Finding("undecidable", "dependency_version_unresolved",
                        "dependency", d.line(), "the version of " + ga + " comes from the BOM "
                                + bomGa + " and uses " + names(unresolved) + ", which no POM of "
                                + "the chain defines"));
            }
            return new VersionInfo(ga, version, scope, d.type(), d.classifier(), "managed",
                    "BOM " + bomGa + " (" + WorkProject.displayPath(bomPom) + ":" + bm.line()
                            + ") imported by " + importWhere,
                    trim(bm.version()), unresolved.isEmpty(), d.line());
        }
        return null;
    }

    private static String gaOf(Dep d, Map<String, String> props) {
        return interpolate(d.groupId(), props, null) + ":"
                + interpolate(d.artifactId(), props, null);
    }

    private static String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String names(Set<String> unresolved) {
        List<String> quoted = new ArrayList<>();
        for (String n : unresolved) {
            quoted.add("${" + n + "}");
        }
        return String.join(", ", quoted);
    }

    // ========================================================================
    // Checks that do not need a version
    // ========================================================================

    private static void checkModules(RawPom pom, List<Finding> findings) {
        Path dir = pom.file().getParent();
        for (String module : pom.modules()) {
            if (module == null || module.isBlank()) {
                continue;
            }
            Path candidate = dir.resolve(module.trim()).normalize();
            boolean ok = Files.isRegularFile(candidate)
                    || Files.isRegularFile(candidate.resolve("pom.xml"));
            if (!ok) {
                // The module string is what the POM writes - that is the useful part here, and
                // it names no directory of this machine.
                findings.add(new Finding("certain", "module_not_found", "modules/module", null,
                        "the module '" + module.trim() + "' has no pom.xml (neither as a "
                                + "directory nor as a file); a reactor build would fail"));
            }
        }
    }

    private static void checkDeclarations(RawPom pom, List<Finding> findings) {
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (Dep d : pom.dependencies()) {
            String ga = d.ga();
            Integer first = seen.putIfAbsent(ga, d.line());
            if (first != null) {
                findings.add(new Finding("certain", "duplicate_dependency", "dependency",
                        d.line(), ga + " is declared twice (first at line " + first + "); only "
                                + "one of them can win"));
            }
            String scope = trim(d.scope());
            if (scope != null && !SCOPES.contains(scope.toLowerCase(Locale.ROOT))) {
                findings.add(new Finding("certain", "invalid_scope", "dependency", d.line(),
                        "unknown scope '" + scope + "' for " + ga + " (Maven knows compile, "
                                + "test, provided, runtime, system)"));
            }
            if ("import".equals(trim(d.scope()))) {
                findings.add(new Finding("certain", "scope_import_in_dependencies", "dependency",
                        d.line(), ga + " uses <scope>import</scope> in <dependencies>; import is "
                                + "only allowed inside <dependencyManagement>"));
            }
        }
    }

    // ========================================================================
    // Property substitution
    // ========================================================================

    /** The built-in values a POM may reference as {@code ${project.*}}. */
    private static void putBuiltins(Map<String, String> props, RawPom pom) {
        putIfPresent(props, "project.groupId", pom.groupId());
        putIfPresent(props, "project.artifactId", pom.artifactId());
        putIfPresent(props, "project.version", pom.version());
        putIfPresent(props, "project.packaging", pom.packaging());
        // The deprecated aliases Maven still resolves.
        putIfPresent(props, "pom.groupId", pom.groupId());
        putIfPresent(props, "pom.artifactId", pom.artifactId());
        putIfPresent(props, "p.version", pom.version());
        if (pom.parent() != null) {
            putIfPresent(props, "project.parent.groupId", pom.parent().groupId());
            putIfPresent(props, "project.parent.artifactId", pom.parent().artifactId());
            putIfPresent(props, "project.parent.version", pom.parent().version());
        }
    }

    private static void putIfPresent(Map<String, String> props, String key, String value) {
        if (value != null && !value.isBlank()) {
            // An explicit <properties> entry wins over the built-in one: putIfAbsent semantics
            // are the caller's, here we only fill a gap.
            props.putIfAbsent(key, value);
        }
    }

    /**
     * Substitutes {@code ${name}} from the property map, repeating while something resolves (a
     * property may reference another).
     *
     * @param value      the text, may be null
     * @param props      the property map
     * @param unresolved collects the names that were not found, may be null
     * @return the text with every resolvable reference replaced
     */
    static String interpolate(String value, Map<String, String> props, Set<String> unresolved) {
        if (value == null) {
            return null;
        }
        String s = value;
        for (int round = 0; round < MAX_INTERPOLATION_ROUNDS; round++) {
            Matcher m = PLACEHOLDER.matcher(s);
            StringBuilder sb = new StringBuilder();
            boolean changed = false;
            while (m.find()) {
                String name = m.group(1).trim();
                String replacement = props.get(name);
                if (replacement != null) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                    changed = true;
                } else {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                    if (unresolved != null) {
                        unresolved.add(name);
                    }
                }
            }
            m.appendTail(sb);
            s = sb.toString();
            if (!changed) {
                break;
            }
        }
        return s;
    }

    // ========================================================================
    // .mvn/maven.config
    // ========================================================================

    /**
     * The {@code -Dkey=value} entries of the nearest {@code .mvn/maven.config}, if there is one.
     * Maven finds its project base directory by walking up to a directory containing
     * {@code .mvn}; this walk does the same. {@code ${revision}} and friends are usually
     * defined there.
     *
     * @param pomFile the POM
     * @return the properties, empty if there is no maven.config
     */
    static Map<String, String> mavenConfig(Path pomFile) {
        Path dir = pomFile.toAbsolutePath().normalize().getParent();
        for (int up = 0; up < MAX_PARENT_DEPTH && dir != null; up++) {
            Path config = dir.resolve(".mvn").resolve("maven.config");
            if (Files.isRegularFile(config)) {
                Map<String, String> props = new LinkedHashMap<>();
                try {
                    for (String line : Files.readAllLines(config)) {
                        for (String token : line.trim().split("\\s+")) {
                            if (token.startsWith("-D") && token.indexOf('=') > 2) {
                                int eq = token.indexOf('=');
                                props.put(token.substring(2, eq), token.substring(eq + 1));
                            }
                        }
                    }
                } catch (IOException e) {
                    LOGGER.debug("m2: cannot read {}: {}", config, e.getMessage());
                    return Map.of();
                }
                return props;
            }
            dir = dir.getParent();
        }
        return Map.of();
    }

    // ========================================================================
    // POM parsing (SAX + Locator: the line numbers are the point)
    // ========================================================================

    /**
     * Parses a POM. External entities and the DOCTYPE are never fetched - a POM is third-party
     * content, and a lint has no business opening a socket for it.
     *
     * @throws SAXException if the document is not well-formed
     */
    static RawPom parse(Path file) throws IOException, SAXException {
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        setFeatureQuietly(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true);
        setFeatureQuietly(factory, "http://xml.org/sax/features/external-general-entities", false);
        setFeatureQuietly(factory, "http://xml.org/sax/features/external-parameter-entities", false);
        setFeatureQuietly(factory,
                "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        SAXParser parser;
        try {
            parser = factory.newSAXParser();
        } catch (ParserConfigurationException e) {
            throw new IOException("cannot create an XML parser: " + e.getMessage(), e);
        }
        PomHandler handler = new PomHandler(file);
        try (InputStream in = Files.newInputStream(file)) {
            // The parser reads the encoding from the XML declaration - a Latin-1 POM is read as
            // Latin-1, not as broken UTF-8.
            parser.parse(in, handler);
        }
        handler.doctype = hasDoctype(file);
        return handler.build();
    }

    /**
     * Whether the document declares a DOCTYPE. A SAX parser reports that only through the
     * optional {@code DeclHandler}, which the JDK parser does not register by default - and for
     * the one fact we want ("the POM carries a DOCTYPE, and it was not read") looking at the
     * first bytes is the simpler, and safer, answer. The DOCTYPE sits before the root element,
     * so a small head is enough.
     */
    private static boolean hasDoctype(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(1024);
            return new String(head, java.nio.charset.StandardCharsets.ISO_8859_1)
                    .contains("<!DOCTYPE");
        } catch (IOException e) {
            LOGGER.debug("m2: cannot scan the head of {}: {}", file, e.getMessage());
            return false;
        }
    }

    /** As {@link #parse(Path)} but a broken POM yields null instead of an exception. */
    private static RawPom parseQuietly(Path file) {
        try {
            return parse(file);
        } catch (IOException | SAXException e) {
            LOGGER.debug("m2: cannot read {} as a POM: {}", file, e.getMessage());
            return null;
        }
    }

    private static void setFeatureQuietly(SAXParserFactory factory, String feature, boolean value) {
        try {
            factory.setFeature(feature, value);
        } catch (Exception e) {
            LOGGER.debug("m2: XML parser feature {} is not supported: {}", feature,
                    e.getMessage());
        }
    }

    /**
     * Collects what the lint needs, with the line of every element (SAX {@link Locator}). The
     * element paths are matched exactly, so a {@code <dependency>} inside a profile or a plugin
     * configuration is not mistaken for a project dependency.
     */
    private static final class PomHandler extends DefaultHandler {

        private final Path file;
        private final Deque<String> stack = new ArrayDeque<>();
        private final StringBuilder text = new StringBuilder();
        private final Map<String, String> properties = new LinkedHashMap<>();
        private final List<String> modules = new ArrayList<>();
        private final List<Dep> dependencies = new ArrayList<>();
        private final List<Dep> managed = new ArrayList<>();

        private Locator locator;
        private int line;
        private String groupId;
        private String artifactId;
        private String version;
        private String packaging;
        private Parent parent;
        private boolean profiles;
        private boolean doctype;

        // <parent> fields
        private String parentGroupId;
        private String parentArtifactId;
        private String parentVersion;
        private String parentRelativePath;
        private boolean parentRelativePathSet;
        private int parentLine;

        // the <dependency> currently being read
        private int currentLine;
        private String curGroupId;
        private String curArtifactId;
        private String curVersion;
        private String curScope;
        private String curType;
        private String curClassifier;
        private String curOptional;

        PomHandler(Path file) {
            this.file = file;
        }

        @Override
        public void setDocumentLocator(Locator locator) {
            this.locator = locator;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) {
            if (locator != null) {
                line = locator.getLineNumber();
            }
            stack.addLast(localName == null || localName.isEmpty() ? qName : localName);
            text.setLength(0);
            String path = path();
            if ("project/parent".equals(path)) {
                parentLine = line;
            } else if ("project/dependencies/dependency".equals(path)
                    || "project/dependencyManagement/dependencies/dependency".equals(path)) {
                currentLine = line;
                curGroupId = null;
                curArtifactId = null;
                curVersion = null;
                curScope = null;
                curType = null;
                curClassifier = null;
                curOptional = null;
            } else if (stack.size() > 1 && "profiles".equals(secondLevel())) {
                profiles = true;
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            text.append(ch, start, length);
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            String path = path();
            String value = text.toString().trim();
            switch (path) {
                case "project/groupId" -> groupId = value;
                case "project/artifactId" -> artifactId = value;
                case "project/version" -> version = value;
                case "project/packaging" -> packaging = value;
                case "project/parent/groupId" -> parentGroupId = value;
                case "project/parent/artifactId" -> parentArtifactId = value;
                case "project/parent/version" -> parentVersion = value;
                case "project/parent/relativePath" -> {
                    parentRelativePath = value;
                    parentRelativePathSet = true;
                }
                case "project/modules/module" -> modules.add(value);
                case "project/dependencies/dependency" -> dependencies.add(dep());
                case "project/dependencyManagement/dependencies/dependency" ->
                        managed.add(dep());
                case "project/dependencies/dependency/groupId" -> curGroupId = value;
                case "project/dependencies/dependency/artifactId" -> curArtifactId = value;
                case "project/dependencies/dependency/version" -> curVersion = value;
                case "project/dependencies/dependency/scope" -> curScope = value;
                case "project/dependencies/dependency/type" -> curType = value;
                case "project/dependencies/dependency/classifier" -> curClassifier = value;
                case "project/dependencies/dependency/optional" -> curOptional = value;
                case "project/dependencyManagement/dependencies/dependency/groupId" ->
                        curGroupId = value;
                case "project/dependencyManagement/dependencies/dependency/artifactId" ->
                        curArtifactId = value;
                case "project/dependencyManagement/dependencies/dependency/version" ->
                        curVersion = value;
                case "project/dependencyManagement/dependencies/dependency/scope" ->
                        curScope = value;
                case "project/dependencyManagement/dependencies/dependency/type" ->
                        curType = value;
                case "project/dependencyManagement/dependencies/dependency/classifier" ->
                        curClassifier = value;
                case "project/dependencyManagement/dependencies/dependency/optional" ->
                        curOptional = value;
                case "project/parent" -> parent = new Parent(parentGroupId, parentArtifactId,
                        parentVersion, parentRelativePath, parentRelativePathSet, parentLine);
                default -> {
                    if (path.startsWith("project/properties/")) {
                        String name = path.substring("project/properties/".length());
                        if (!name.isEmpty() && !name.contains("/")) {
                            properties.put(name, value);
                        }
                    }
                }
            }
            text.setLength(0);
            if (!stack.isEmpty()) {
                stack.removeLast();
            }
        }

        private Dep dep() {
            return new Dep(curGroupId, curArtifactId, curVersion, curScope, curType, curClassifier,
                    curOptional, currentLine);
        }

        /** The local names of the open elements, outermost first. */
        private String path() {
            return String.join("/", stack);
        }

        /** The second element of the path ({@code profiles} for anything inside {@code <profiles>}). */
        private String secondLevel() {
            int i = 0;
            for (String name : stack) {
                if (i++ == 1) {
                    return name;
                }
            }
            return null;
        }

        RawPom build() {
            // Maven: a missing groupId/version comes from the parent.
            String effectiveGroup = groupId;
            String effectiveVersion = version;
            if (parent != null) {
                if (effectiveGroup == null || effectiveGroup.isBlank()) {
                    effectiveGroup = parent.groupId();
                }
                if (effectiveVersion == null || effectiveVersion.isBlank()) {
                    effectiveVersion = parent.version();
                }
            }
            String effectivePackaging = packaging == null || packaging.isBlank() ? "jar" : packaging;
            return new RawPom(file, effectiveGroup, artifactId, effectiveVersion,
                    effectivePackaging, parent, Map.copyOf(properties), List.copyOf(modules),
                    List.copyOf(dependencies), List.copyOf(managed), profiles, doctype);
        }
    }
}
