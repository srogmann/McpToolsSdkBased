package org.rogmann.mcp2sdk.js;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * YAML verification for the JavaScript sandbox (namespace {@code yaml}) - a strict
 * <em>subset</em> checker, not a full YAML tool, with <strong>JSON Schema</strong> as the
 * schema language.
 *
 * <h3>Design goal: no false green</h3>
 * <p>
 * Everything outside the declared subset (block mappings, block sequences, quoted scalars,
 * multi-line block scalars) is rejected <em>loudly</em> instead of being silently
 * interpreted - the dangerous failure mode of full YAML parsers (silent last-wins on
 * duplicate keys, silently resolved anchors/tags, flow collections) is excluded by
 * construction:
 * </p>
 * <ul>
 *   <li>a line-based pre-scan rejects anchors ({@code &amp;a}), aliases ({@code *a}), tags
 *       ({@code !t}), flow collections ({@code {...}}, {@code [...]}), YAML directives,
 *       document markers beyond a single leading {@code ---}, explicit keys ({@code ? key})
 *       and merge keys ({@code <<}) before parsing;</li>
 *   <li>parsing itself uses the snakeyaml-engine (already on the classpath via Jackson's
 *       YAML data format) with {@code allowDuplicateKeys=false}, so a duplicate mapping key
 *       is a hard error instead of a silent last-wins;</li>
 *   <li>a per-scalar hygiene pass flags replacement artifacts ({@code ""} at field edges),
 *       backslashes, escape artifacts ({@code \n} as two characters) and invisible characters
 *       (NBSP, zero-width, BOM, ...) per scalar value - not per line, which is too weak.</li>
 * </ul>
 *
 * <h3>JSON Schema (draft 2020-12) as schema language</h3>
 * <p>
 * {@code verify(path, schemaPath)} validates the parsed document against a standard
 * <em>JSON Schema</em> using the json-schema-validator that is already on the classpath
 * (transitively, via the MCP Jackson module - no new dependency). This works because every
 * valid JSON document is a valid YAML document and the parsed YAML tree is
 * JSON-compatible: maps, lists, strings, numbers, booleans, null.
 * </p>
 * <p>
 * The schema is completely application-neutral: the caller (e.g. an LLM) defines required
 * fields, enums, patterns, sizes and types with standard JSON Schema keywords - the module
 * knows no concrete register names, file names or field names. Unknown YAML keys become
 * errors through {@code additionalProperties: false}, limits through {@code maxItems}/
 * {@code maxLength}/{@code minimum} etc.
 * </p>
 * <p>
 * One small, deliberately generic extension is supported via the optional
 * <em>options</em> argument: {@code uniqueProperty} enforces that the values of a named
 * property are unique across the items of every object array in the document (core JSON
 * Schema cannot express "values of property X across array items are unique").
 * </p>
 *
 * <h3>Relative paths</h3>
 * <p>
 * All inputs and error messages use the same controlled path rules as {@code fs}
 * ({@link JsFileSystem#resolveSafePath}): paths are project-relative, add-on mounts with
 * {@code /addonName/...}, and no absolute path ever reaches the caller - not even inside
 * parser exception messages, which are sanitized against the absolute path before use.
 * </p>
 *
 * <h3>Machine-readable output</h3>
 * <p>
 * Every result contains a {@code machineLine} ({@code YAMLVERIFY file=... total=N errors=K}
 * respectively {@code YAMLDIFF old=... new=... removed=N changed=M added=K errors=...})
 * so that checks can be anchored inside review sections. Findings carry a severity:
 * {@code error} (counts towards {@code errors}), {@code warning} and {@code info}.
 * </p>
 *
 * <h3>Size limit</h3>
 * <p>
 * The parser refuses a single document above {@value #DEFAULT_CODE_POINT_LIMIT} code
 * points (the engine's own guard, which counts <em>code points</em>, not bytes). The
 * limit applies per document - to the verified document and to the schema file - and
 * can be raised with the system property {@value #PROP_CODE_POINT_LIMIT}, see
 * {@link #codePointLimit()}.
 * </p>
 */
public final class JsYaml {

    private static final Logger LOG = LoggerFactory.getLogger(JsYaml.class);

    /** Name reported in every result, so a caller can pin the checker's declared subset. */
    public static final String PARSER_NAME = "subset-v1/snakeyaml-engine";

    /**
     * System property that overrides the parser's code-point limit per YAML document
     * (default {@value #DEFAULT_CODE_POINT_LIMIT} code points, the engine's own default).
     * <p>
     * The engine refuses a single document above that limit with
     * {@code "The incoming YAML document exceeds the limit: <n> code points"}. The guard
     * is kept - it is the cheap denial-of-service protection of the scanner - but its
     * ceiling has to be adjustable: a growing register file (block mappings, block
     * sequences, one document) crosses it eventually, and the limit counts
     * <em>code points</em>, not bytes (a UTF-8 umlaut is one code point but two bytes).
     * </p>
     * <p>
     * The property is read on every call, so it can be changed without restarting the
     * server; it applies to the verified document <em>and</em> to the schema file (each
     * document has its own budget).
     * </p>
     */
    public static final String PROP_CODE_POINT_LIMIT = "mcp.js.yaml.codePointLimit";

    /** Parser default of the code-point limit per document (3 MiB, counted in code points). */
    public static final int DEFAULT_CODE_POINT_LIMIT = 3 * 1024 * 1024;

    /**
     * Shared schema registry (thread-safe; the networknt documentation recommends caching
     * it for performance). Draft 2020-12 is the default dialect for schemas without
     * {@code $schema}.
     */
    private static final SchemaRegistry SCHEMA_REGISTRY =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    /** Block-scalar indicators that may open a multi-line scalar (subset: no indentation indicators). */
    private static final Pattern BLOCK_INDICATOR = Pattern.compile("^[|>]([+-]?)(\\d([+-]|[+-]\\d)?)?(\\s+#.*)?$");

    /** Invisible characters that must never appear inside a checked scalar (copy/paste artifacts). */
    private static final String[] INVISIBLE = {
            "\u00A0", "\u00AD", "\u200B", "\u200C", "\u200D", "\u200E", "\u200F",
            "\u2028", "\u2029", "\uFEFF"
    };

    /** JSON mapper for converting the parsed YAML tree and the schema to JsonNode. */
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private JsYaml() {
        // Utility class
    }

    /**
     * Reads the code-point limit per YAML document, see {@link #PROP_CODE_POINT_LIMIT}.
     * <p>
     * A value that is not a positive integer aborts with the property name and its value
     * quoted: a typo must never be mistaken for the default, and a limit that silently
     * falls back would only be noticed by the run that hits it.
     * </p>
     *
     * @return the limit in code points (default {@value #DEFAULT_CODE_POINT_LIMIT})
     * @throws IllegalStateException if the property is set but not a positive integer
     */
    static int codePointLimit() {
        String raw = System.getProperty(PROP_CODE_POINT_LIMIT);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_CODE_POINT_LIMIT;
        }
        int limit;
        try {
            limit = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("'" + PROP_CODE_POINT_LIMIT
                    + "' is not a number (value: '" + raw
                    + "'); expected a positive number of code points", e);
        }
        if (limit <= 0) {
            throw new IllegalStateException("'" + PROP_CODE_POINT_LIMIT
                    + "' must be positive (value: '" + raw + "')");
        }
        return limit;
    }

    /**
     * Names the system property in a parser message when the code-point limit was hit -
     * the engine's text ({@code "The incoming YAML document exceeds the limit: <n> code
     * points"}) does not say how to raise it.
     *
     * @param message parser message (may be {@code null})
     * @param limit   the limit that was in effect
     * @return the message, extended by a hint if the limit was the cause
     */
    private static String withLimitHint(String message, int limit) {
        if (message == null || !message.contains("exceeds the limit")) {
            return message;
        }
        return message + " Raise it with -D" + PROP_CODE_POINT_LIMIT
                + "=<code points> (current: " + limit + ").";
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Parses a YAML file with subset enforcement and per-scalar hygiene checks only.
     * @param filePath path relative to the project base directory (or {@code /addonName/...})
     * @return result map, see {@link #help()}
     */
    public static Map<String, Object> parse(String filePath) {
        return verifyInternal(filePath, null, null);
    }

    /**
     * Parses a YAML file and additionally validates it against a JSON Schema file
     * (draft 2020-12).
     * @param filePath   path of the document to check (project-relative)
     * @param schemaPath path of the JSON Schema file (project-relative)
     * @return result map, see {@link #help()}
     */
    public static Map<String, Object> verify(String filePath, String schemaPath) {
        return verifyInternal(filePath, schemaPath, null);
    }

    /**
     * Parses a YAML file and additionally validates it against a JSON Schema file
     * (draft 2020-12), with the generic {@code uniqueProperty} extension: values of this
     * property must be unique across the items of every object array in the document.
     * @param filePath       path of the document to check (project-relative)
     * @param schemaPath     path of the JSON Schema file (project-relative)
     * @param uniqueProperty property whose values must be unique across array items, or null
     * @return result map, see {@link #help()}
     */
    public static Map<String, Object> verify(String filePath, String schemaPath, String uniqueProperty) {
        return verifyInternal(filePath, schemaPath,
                uniqueProperty == null || uniqueProperty.isBlank() ? null : uniqueProperty.trim());
    }

    /**
     * Structure diff of two YAML files of the same dialect. Removed entries are reported
     * loudly ({@code error}): a disappearing entry must never be silent. Changed and added
     * entries are listed as findings of severity {@code info}. All list-valued root
     * properties are compared; the ID field defaults to {@code "id"}.
     *
     * @param pathOld old file (project-relative)
     * @param pathNew new file (project-relative)
     * @param idField name of the entry-ID field, or {@code null} for {@code "id"}
     * @return result map, see {@link #help()}
     */
    public static Map<String, Object> diff(String pathOld, String pathNew, String idField) {
        return diffInternal(pathOld, pathNew, null, idField);
    }

    /**
     * Schema-driven structure diff: the JSON Schema file of the calling application declares
     * which root properties are entry lists ({@code type: array} with object {@code items})
     * and - via the namespaced extension keyword {@code x-jsyaml-id-field} - which property
     * identifies an entry. The module knows no concrete document format; {@code idField}
     * overrides the schema declaration.
     *
     * @param pathOld   old file (project-relative)
     * @param pathNew   new file (project-relative)
     * @param schemaPath path of the JSON Schema file (project-relative)
     * @param idField   name of the entry-ID field, or {@code null} to use the schema
     * @return result map, see {@link #help()}
     */
    public static Map<String, Object> diffWithSchema(String pathOld, String pathNew,
                                                     String schemaPath, String idField) {
        return diffInternal(pathOld, pathNew, schemaPath, idField);
    }

    private static Map<String, Object> diffInternal(String pathOld, String pathNew,
                                                    String schemaPath, String idFieldParam) {
        Map<String, Object> resOld = verifyInternal(pathOld, null, null);
        Map<String, Object> resNew = verifyInternal(pathNew, null, null);
        boolean cleanOld = "ok".equals(resOld.get("status")) && (Integer) resOld.get("errors") == 0;
        boolean cleanNew = "ok".equals(resNew.get("status")) && (Integer) resNew.get("errors") == 0;
        if (!cleanOld || !cleanNew) {
            // No false green: a diff over an unclean input would silently hide subset or
            // hygiene findings, so it is refused loudly instead.
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "parseError");
            result.put("old", resOld.get("file"));
            result.put("new", resNew.get("file"));
            result.put("message", "Diff aborted: at least one file is not clean subset YAML ("
                    + "errorsOld=" + resOld.get("errors") + ", errorsNew=" + resNew.get("errors")
                    + "); see findingsOld/findingsNew.");
            result.put("findingsOld", resOld.get("findings"));
            result.put("findingsNew", resNew.get("findings"));
            result.put("machineLine", "YAMLDIFF old=" + resOld.get("file") + " new=" + resNew.get("file")
                    + " aborted=1 errors=1");
            return result;
        }

        Object rootOld = resOld.get("data");
        Object rootNew = resNew.get("data");
        List<Map<String, Object>> findings = new ArrayList<>();

        if (!(rootOld instanceof Map) || !(rootNew instanceof Map)) {
            findings.add(finding("", null, "error", "Root must be a mapping in both files."));
            return finishDiff(resOld, resNew, findings);
        }
        Map<?, ?> mapOld = (Map<?, ?>) rootOld;
        Map<?, ?> mapNew = (Map<?, ?>) rootNew;

        Map<String, Object> schema = null;
        Set<String> entryLists = null;
        String schemaIdField = null;
        if (schemaPath != null && !schemaPath.isBlank()) {
            schema = loadSchemaDocument(resolveExistingFile(schemaPath));
            entryLists = entryListsFromSchema(schema);
            if (schema.get("x-jsyaml-id-field") != null) {
                schemaIdField = String.valueOf(schema.get("x-jsyaml-id-field")).trim();
            }
        }
        String idField;
        if (idFieldParam != null && !idFieldParam.isBlank()) {
            idField = idFieldParam.trim();
        } else if (schemaIdField != null && !schemaIdField.isBlank()) {
            idField = schemaIdField;
        } else {
            idField = "id";
        }

        int[] counters = new int[3]; // removed, added, changed
        if (entryLists != null) {
            if (entryLists.isEmpty()) {
                findings.add(finding("", null, "info",
                        "Schema declares no entry lists (array of objects) - only the root structure is compared."));
            }
            for (String key : entryLists) {
                Object oldList = mapOld.get(key);
                Object newList = mapNew.get(key);
                if (!(oldList instanceof List)) {
                    findings.add(finding(key, null, "error",
                            "List '" + key + "' is missing from the old file (declared in schema)."));
                    continue;
                }
                if (!(newList instanceof List)) {
                    findings.add(finding(key, null, "error",
                            "List '" + key + "' is missing from the new file (declared in schema)."));
                    continue;
                }
                compareEntryLists(key, (List<?>) oldList, (List<?>) newList, idField, counters, findings);
            }
        } else {
            // A list that existed in the old file but vanished entirely must be loud, too.
            for (Object key : mapOld.keySet()) {
                if (mapOld.get(key) instanceof List && !mapNew.containsKey(key)) {
                    findings.add(finding(String.valueOf(key), null, "error",
                            "List '" + key + "' has disappeared in the new file."));
                }
            }
            for (Object keyObj : mapNew.keySet()) {
                Object oldList = mapOld.get(keyObj);
                Object newList = mapNew.get(keyObj);
                if (!(oldList instanceof List) || !(newList instanceof List)) {
                    continue; // scalar root keys are not part of the entry diff
                }
                compareEntryLists(String.valueOf(keyObj), (List<?>) oldList, (List<?>) newList,
                        idField, counters, findings);
            }
        }

        Map<String, Object> result = finishDiff(resOld, resNew, findings);
        result.put("removed", counters[0]);
        result.put("added", counters[1]);
        result.put("changed", counters[2]);
        result.put("machineLine", "YAMLDIFF old=" + resOld.get("file") + " new=" + resNew.get("file")
                + " removed=" + counters[0] + " changed=" + counters[2]
                + " added=" + counters[1] + " errors=" + result.get("errors"));
        return result;
    }

    /**
     * Entry lists declared by the schema: root properties with {@code type: array} whose
     * {@code items} are object-typed. Returns an empty set if the schema declares none.
     */
    private static Set<String> entryListsFromSchema(Map<String, Object> schema) {
        Set<String> result = new LinkedHashSet<>();
        if (schema.get("properties") instanceof Map<?, ?> props) {
            for (Map.Entry<?, ?> entry : props.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> propSchema
                        && "array".equals(propSchema.get("type"))
                        && propSchema.get("items") instanceof Map<?, ?> items
                        && ("object".equals(items.get("type")) || items.containsKey("properties"))) {
                    result.add(String.valueOf(entry.getKey()));
                }
            }
        }
        return result;
    }

    /** Compares two entry lists and fills the counters [removed, added, changed]. */
    private static void compareEntryLists(String key, List<?> oldList, List<?> newList,
                                          String idField, int[] counters,
                                          List<Map<String, Object>> findings) {
        Map<String, Map<?, ?>> oldById = indexById(oldList, idField);
        Map<String, Map<?, ?>> newById = indexById(newList, idField);
        for (String id : oldById.keySet()) {
            if (!newById.containsKey(id)) {
                counters[0]++;
                findings.add(finding(key, null, "error",
                        "Entry removed: " + id + " (a disappearance must never be silent)"));
            }
        }
        for (String id : newById.keySet()) {
            Map<?, ?> oldEntry = oldById.get(id);
            Map<?, ?> newEntry = newById.get(id);
            if (oldEntry == null) {
                counters[1]++;
                findings.add(finding(key, null, "info", "Entry added: " + id));
                continue;
            }
            List<String> changed = changedFields(oldEntry, newEntry);
            if (!changed.isEmpty()) {
                counters[2]++;
                findings.add(finding(key, null, "info",
                        "Entry changed: " + id + " (" + String.join(", ", changed) + ")"));
            }
        }
    }

    // ========================================================================
    // Core check
    // ========================================================================

    private static Map<String, Object> verifyInternal(String filePath, String schemaPath, String uniqueProperty) {
        final int maxCodePoints = codePointLimit();
        Path source = resolveExistingFile(filePath);
        String rel = JsFileSystem.toRelative(source);

        String content;
        try {
            content = Files.readString(source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new JsUserRuntimeException("Cannot read '" + rel + "': " + e.getMessage(), e);
        }

        List<Map<String, Object>> findings = new ArrayList<>();

        // 1) Declared-subset pre-scan (line based, knows line numbers).
        scanSubset(content, rel, findings);

        // 2) Parse with the engine; duplicate mapping keys are hard errors.
        Object root;
        try {
            LoadSettings settings = LoadSettings.builder()
                    .setLabel(rel)
                    .setAllowDuplicateKeys(false)
                    .setCodePointLimit(maxCodePoints)
                    .build();
            root = new Load(settings).loadFromString(content);
        } catch (RuntimeException e) {
            findings.add(finding(rel, null, "error",
                    "Parse error: " + withLimitHint(sanitizeMessage(source, e.getMessage()),
                            maxCodePoints)));
            return buildResult(rel, "parseError", findings, null);
        }

        // The engine resolves YAML timestamps (e.g. 2026-09-15) to date objects; JSON
        // Schema expects plain strings, so they are converted back to ISO notation.
        root = normalizeTimestamps(root);

        // 3) Per-scalar hygiene (replacement artifacts, backslashes, invisible characters).
        hygieneWalk(root, "", findings);

        // 4) Optional JSON Schema (draft 2020-12) validation.
        if (schemaPath != null) {
            applyJsonSchema(root, resolveExistingFile(schemaPath), findings);
        }

        // 5) Optional generic uniqueness extension.
        if (uniqueProperty != null) {
            checkUniqueProperty(root, "", uniqueProperty, findings);
        }

        return buildResult(rel, "ok", findings, root);
    }

    private static Map<String, Object> buildResult(String rel, String status,
                                                   List<Map<String, Object>> findings, Object data) {
        int errors = 0;
        for (Map<String, Object> f : findings) {
            if ("error".equals(f.get("severity"))) {
                errors++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("file", rel);
        result.put("parser", PARSER_NAME);
        result.put("total", findings.size());
        result.put("errors", errors);
        result.put("findings", findings);
        if (data != null) {
            result.put("data", data);
        }
        result.put("machineLine", "YAMLVERIFY file=" + rel + " total=" + findings.size() + " errors=" + errors);
        return result;
    }

    private static Path resolveExistingFile(String filePath) {
        Path source = JsFileSystem.resolveSafePath(filePath);
        if (!Files.isRegularFile(source)) {
            throw new JsUserRuntimeException("File not found: " + JsFileSystem.toRelative(source));
        }
        return source;
    }

    /**
     * Replaces the absolute path (and its base) inside exception texts by the relative form -
     * no absolute path may ever reach the caller (same rule as in {@code JsPython}).
     */
    private static String sanitizeMessage(Path source, String message) {
        String msg = message == null ? "" : message;
        try {
            String absolute = source.toAbsolutePath().toString();
            if (msg.contains(absolute)) {
                msg = msg.replace(absolute, JsFileSystem.toRelative(source));
            }
        } catch (RuntimeException e) {
            LOG.debug("Sanitizing failed: {}", e.getMessage());
        }
        return msg;
    }

    // ========================================================================
    // JSON Schema (draft 2020-12)
    // ========================================================================

    /**
     * Loads a JSON Schema file (JSON is a valid YAML subset, so it is loaded with the same
     * duplicate-key-rejecting parser) and validates the parsed YAML document against it.
     * The validator contact surface is deliberately minimal and stable:
     * {@code SchemaRegistry.withDefaultDialect} / {@code getSchema(JsonNode)} /
     * {@code validate(JsonNode)} / {@code Error.getMessage()}.
     */
    private static void applyJsonSchema(Object root, Path schemaSource, List<Map<String, Object>> findings) {
        Map<String, Object> schemaMap = loadSchemaDocument(schemaSource);
        JsonNode schemaNode = JSON_MAPPER.valueToTree(schemaMap);
        JsonNode instanceNode = JSON_MAPPER.valueToTree(root);

        Schema schema;
        try {
            schema = SCHEMA_REGISTRY.getSchema(schemaNode);
        } catch (RuntimeException e) {
            throw new JsUserRuntimeException("Invalid schema ("
                    + JsFileSystem.toRelative(schemaSource) + "): " + e.getMessage(), e);
        }
        List<Error> violations = schema.validate(instanceNode);

        List<Error> sorted = new ArrayList<>(violations);
        sorted.sort(Comparator.comparing(Error::getMessage));
        for (Error violation : sorted) {
            String message = violation.getMessage();
            String location = canonicalLocation(String.valueOf(violation.getInstanceLocation()));
            findings.add(finding(location, null, "error", message));
        }
    }

    /**
     * Canonicalizes the validator's instance location to JSON pointer style
     * (RFC 6901, root = ""). The path style depends on the validator version and
     * configuration (legacy {@code $.a[0].b} vs. JSON pointer {@code /a/0/b}), and the
     * module's API must not depend on validator defaults. Unknown styles pass through
     * unchanged (best effort).
     */
    private static String canonicalLocation(String location) {
        if (location == null) {
            return "";
        }
        String loc = location.trim();
        if (loc.isEmpty() || "$".equals(loc) || "/".equals(loc)) {
            return "";
        }
        if (loc.startsWith("/")) {
            return loc; // already JSON pointer style
        }
        if (loc.startsWith("$")) {
            StringBuilder sb = new StringBuilder();
            int i = 1;
            while (i < loc.length()) {
                char c = loc.charAt(i);
                if (c == '.') {
                    int end = i + 1;
                    while (end < loc.length() && loc.charAt(end) != '.' && loc.charAt(end) != '[') {
                        end++;
                    }
                    sb.append('/').append(escapePointer(loc.substring(i + 1, end)));
                    i = end;
                } else if (c == '[') {
                    int end = loc.indexOf(']', i);
                    if (end < 0) {
                        break;
                    }
                    sb.append('/').append(loc.substring(i + 1, end));
                    i = end + 1;
                } else {
                    break; // unexpected format, return best effort
                }
            }
            return sb.toString();
        }
        return loc; // unknown style, pass through
    }

    /**
     * Loads a schema document with the same strict rules as the verified documents
     * (duplicate mapping keys are hard errors there, too).
     */
    private static Map<String, Object> loadSchemaDocument(Path schemaSource) {
        final int maxCodePoints = codePointLimit();
        String rel = JsFileSystem.toRelative(schemaSource);
        String content;
        try {
            content = Files.readString(schemaSource, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new JsUserRuntimeException("Cannot read schema '" + rel + "': " + e.getMessage(), e);
        }
        try {
            LoadSettings settings = LoadSettings.builder()
                    .setLabel(rel)
                    .setAllowDuplicateKeys(false)
                    .setCodePointLimit(maxCodePoints)
                    .build();
            Object root = new Load(settings).loadFromString(content);
            if (!(root instanceof Map)) {
                throw new JsUserRuntimeException("Schema '" + rel + "' must be a JSON object.");
            }
            return (Map<String, Object>) root;
        } catch (RuntimeException e) {
            if (e instanceof JsUserRuntimeException) {
                throw e;
            }
            throw new JsUserRuntimeException("Schema '" + rel + "' is invalid: "
                    + withLimitHint(sanitizeMessage(schemaSource, e.getMessage()), maxCodePoints), e);
        }
    }

    /**
     * The engine resolves YAML timestamps (e.g. {@code 2026-09-15}) to date objects;
     * JSON Schema expects plain strings, so they are converted back to their ISO
     * notation in place. Date-only scalars (midnight) are rendered as {@code JJJJ-MM-TT}.
     */
    @SuppressWarnings("unchecked")
    private static Object normalizeTimestamps(Object node) {
        if (node instanceof Map) {
            Map<Object, Object> map = (Map<Object, Object>) node;
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                map.put(entry.getKey(), normalizeTimestamps(entry.getValue()));
            }
            return node;
        }
        if (node instanceof List) {
            List<Object> list = (List<Object>) node;
            for (int i = 0; i < list.size(); i++) {
                list.set(i, normalizeTimestamps(list.get(i)));
            }
            return node;
        }
        if (node instanceof java.util.Date d) {
            java.time.ZonedDateTime zdt = d.toInstant().atZone(java.time.ZoneId.systemDefault());
            if (zdt.getHour() == 0 && zdt.getMinute() == 0 && zdt.getSecond() == 0 && zdt.getNano() == 0) {
                return zdt.toLocalDate().toString(); // date-only scalar
            }
            return zdt.toInstant().toString();
        }
        if (node instanceof java.time.LocalDate d) {
            return d.toString();
        }
        if (node instanceof java.time.LocalDateTime d) {
            return d.toString();
        }
        if (node instanceof java.time.ZonedDateTime d) {
            return d.toString();
        }
        if (node instanceof java.time.Instant d) {
            return d.toString();
        }
        return node;
    }

    /**
     * Generic uniqueness extension: the values of {@code property} must be unique across the
     * items of every object array in the document (core JSON Schema cannot express this).
     */
    private static void checkUniqueProperty(Object node, String pointer, String property,
                                            List<Map<String, Object>> findings) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                checkUniqueProperty(entry.getValue(),
                        pointer + "/" + escapePointer(String.valueOf(entry.getKey())), property, findings);
            }
        } else if (node instanceof List<?> list) {
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < list.size(); i++) {
                Object element = list.get(i);
                if (element instanceof Map<?, ?> m && m.containsKey(property)) {
                    String value = String.valueOf(m.get(property));
                    if (!seen.add(value)) {
                        findings.add(finding(pointer + "/" + i + "/" + escapePointer(property),
                                null, "error",
                                "Duplicate: value '" + value + "' of '" + property
                                + "' occurs more than once."));
                    }
                }
                checkUniqueProperty(element, pointer + "/" + i, property, findings);
            }
        }
    }

    private static String escapePointer(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    // ========================================================================
    // Declared-subset pre-scan
    // ========================================================================

    private static void scanSubset(String content, String rel, List<Map<String, Object>> findings) {
        if (content.contains("\r")) {
            findings.add(finding(rel, null, "error",
                    "CR character in document (CRLF line endings?) - the subset requires LF."));
        }
        String[] lines = content.split("\n", -1);
        boolean seenStartMarker = false;
        boolean seenFirstContent = false;
        boolean inBlockScalar = false;
        int blockIndent = -1;

        for (int i = 0; i < lines.length; i++) {
            String line = stripTrailingCr(lines[i]);
            String trimmed = line.trim();
            int indent = countIndent(line);

            if (inBlockScalar) {
                if (trimmed.isEmpty() || indent > blockIndent) {
                    continue; // raw block content: no checks
                }
                inBlockScalar = false;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }

            if (indent == 0 && (trimmed.equals("---") || trimmed.startsWith("--- "))) {
                if (seenStartMarker || seenFirstContent) {
                    findings.add(finding(rel, i + 1, "error",
                            "Second document ('---') - the subset allows exactly one document."));
                }
                seenStartMarker = true;
                continue;
            }
            if (indent == 0 && trimmed.equals("...")) {
                findings.add(finding(rel, i + 1, "error",
                        "Document end marker '...' - not part of the subset."));
                continue;
            }
            if (indent == 0 && trimmed.startsWith("%")) {
                findings.add(finding(rel, i + 1, "error",
                        "YAML directive '%" + firstToken(trimmed) + "' - not part of the subset."));
                continue;
            }
            seenFirstContent = true;

            int ws = 0;
            while (ws < line.length() && (line.charAt(ws) == ' ' || line.charAt(ws) == '\t')) {
                ws++;
            }
            if (line.substring(0, ws).indexOf('\t') >= 0) {
                findings.add(finding(rel, i + 1, "error", "Tab character in indentation."));
            }
            if (trimmed.startsWith("? ")) {
                findings.add(finding(rel, i + 1, "error",
                        "Explicit key ('? ') - not part of the subset."));
                continue;
            }

            String value = extractInlineValue(line);
            if (value == null) {
                continue;
            }
            if (value.startsWith("|") || value.startsWith(">")) {
                if (BLOCK_INDICATOR.matcher(value).matches()) {
                    inBlockScalar = true;
                    blockIndent = indent;
                }
                continue;
            }
            char first = value.charAt(0);
            switch (first) {
                case '&' -> findings.add(finding(rel, i + 1, "error",
                        "Anchor ('&...') - not part of the subset."));
                case '*' -> findings.add(finding(rel, i + 1, "error",
                        "Alias ('*...') - not part of the subset."));
                case '!' -> findings.add(finding(rel, i + 1, "error",
                        "Tag ('!...') - not part of the subset."));
                case '{', '[' -> findings.add(finding(rel, i + 1, "error",
                        "Flow collection - the subset requires block style."));
                default -> {
                    // plain or quoted scalar value: fine
                }
            }
        }
    }

    /**
     * Returns the inline value part of a block line (after an optional {@code "- "} marker and
     * the {@code key:} separator, quote-aware), or {@code null} if the line has no inline value
     * (nested block, comment or a plain scalar line inside a sequence).
     */
    private static String extractInlineValue(String line) {
        String t = line.trim();
        while (t.startsWith("- ")) {
            t = t.substring(2).trim();
        }
        if (t.isEmpty() || t.equals("-")) {
            return null;
        }
        int n = t.length();
        if (t.charAt(0) == '"') {
            int close = closingDoubleQuote(t, 1);
            if (close < 0) {
                return null; // parser will complain
            }
            return valueAfterSeparator(t, close + 1);
        }
        if (t.charAt(0) == '\'') {
            int close = closingSingleQuote(t, 1);
            if (close < 0) {
                return null;
            }
            return valueAfterSeparator(t, close + 1);
        }
        for (int i = 0; i < n; i++) {
            char c = t.charAt(i);
            if (c == '#' && i > 0 && t.charAt(i - 1) == ' ') {
                return null; // trailing comment, no value
            }
            if (c == ':' && (i + 1 == n || t.charAt(i + 1) == ' ')) {
                return valueAfterSeparator(t, i + 1);
            }
        }
        return null; // plain scalar line (e.g. inside a sequence)
    }

    private static String valueAfterSeparator(String t, int sepEnd) {
        if (sepEnd < t.length() && t.charAt(sepEnd) == ':') {
            sepEnd++; // quoted-key branch lands right before the separator
        }
        String rest = t.substring(sepEnd).trim();
        if (rest.isEmpty() || rest.startsWith("#")) {
            return null;
        }
        return rest;
    }

    /** Position of the closing double quote of a YAML double-quoted scalar ({@code \\} and {@code ""} escapes). */
    private static int closingDoubleQuote(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    /** Position of the closing single quote of a YAML single-quoted scalar ({@code ''} escape). */
    private static int closingSingleQuote(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '\'') {
                if (i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int countIndent(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    private static String stripTrailingCr(String s) {
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }

    private static String firstToken(String s) {
        int sp = s.indexOf(' ');
        return sp < 0 ? s : s.substring(0, sp);
    }

    // ========================================================================
    // Per-scalar hygiene
    // ========================================================================

    private static void hygieneWalk(Object node, String path, List<Map<String, Object>> findings) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                hygieneWalk(entry.getValue(), child(path, String.valueOf(entry.getKey())), findings);
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                hygieneWalk(list.get(i), path + "[" + i + "]", findings);
            }
        } else if (node instanceof String s) {
            checkScalar(s, path, findings);
        }
    }

    private static void checkScalar(String s, String path, List<Map<String, Object>> findings) {
        if (s.startsWith("\"\"") || s.endsWith("\"\"")) {
            findings.add(finding(path, null, "error",
                    "Replacement artifact: '\"\"' at field start/end."));
        }
        if (s.contains("\\n")) {
            findings.add(finding(path, null, "error",
                    "Escape artifact: literal '\\n' in scalar (multi-line text belongs in a block scalar)."));
        } else if (s.contains("\\")) {
            findings.add(finding(path, null, "warning",
                    "Backslash in scalar - not expected in the subset (paths are project-relative with '/')."));
        }
        for (String invisible : INVISIBLE) {
            if (s.contains(invisible)) {
                findings.add(finding(path, null, "error",
                        "Invisible character U+" + hex4(invisible.charAt(0))
                        + " in scalar (copy/paste artifact)."));
                break;
            }
        }
    }

    private static String hex4(char c) {
        return String.format("%04X", (int) c);
    }

    private static String child(String path, String key) {
        return path.isEmpty() ? key : path + "." + key;
    }

    // ========================================================================
    // Diff helpers
    // ========================================================================

    private static Map<String, Map<?, ?>> indexById(List<?> list, String idField) {
        Map<String, Map<?, ?>> byId = new LinkedHashMap<>();
        for (Object e : list) {
            if (e instanceof Map<?, ?> m && m.get(idField) != null) {
                byId.putIfAbsent(String.valueOf(m.get(idField)), m);
            }
        }
        return byId;
    }

    private static List<String> changedFields(Map<?, ?> oldEntry, Map<?, ?> newEntry) {
        List<String> changed = new ArrayList<>();
        Set<Object> keys = new LinkedHashSet<>();
        keys.addAll(oldEntry.keySet());
        keys.addAll(newEntry.keySet());
        for (Object key : keys) {
            String k = String.valueOf(key);
            Object a = oldEntry.get(key);
            Object b = newEntry.get(key);
            if (a == null && b == null) {
                continue;
            }
            if (a == null || b == null || !normalize(a).equals(normalize(b))) {
                changed.add(k);
            }
        }
        return changed;
    }

    private static String normalize(Object o) {
        return String.valueOf(o);
    }

    private static Map<String, Object> finishDiff(Map<String, Object> resOld, Map<String, Object> resNew,
                                                  List<Map<String, Object>> findings) {
        int errors = 0;
        for (Map<String, Object> f : findings) {
            if ("error".equals(f.get("severity"))) {
                errors++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "ok");
        result.put("old", resOld.get("file"));
        result.put("new", resNew.get("file"));
        result.put("total", findings.size());
        result.put("errors", errors);
        result.put("findings", findings);
        return result;
    }

    // ========================================================================
    // Small helpers
    // ========================================================================

    private static Map<String, Object> finding(String location, Integer line, String severity, String message) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("location", location);
        if (line != null) {
            f.put("line", line);
        }
        f.put("severity", severity);
        f.put("message", message);
        return f;
    }

    // ========================================================================
    // Help
    // ========================================================================

    /**
     * Returns a help text describing the JS yaml API with usage examples.
     * @return help text
     */
    public static String help() {
        return """
                JS YAML API (namespace 'yaml')
                ==============================

                Strict SUBSET verification for YAML documents, with JSON Schema
                (draft 2020-12) as the schema language. Design goal: no false green.
                Everything outside the declared subset (block mappings, block sequences,
                quoted scalars, multi-line block scalars) is rejected loudly instead of
                being silently interpreted: anchors, aliases, tags, flow collections,
                YAML directives, multiple documents, explicit/merge keys and duplicate
                mapping keys are hard errors.
                Parser: subset-v1/snakeyaml-engine (already on the classpath).
                Schema validator: networknt json-schema-validator (already on the
                classpath via the MCP Jackson module - no new dependency).

                yaml.parse(path)
                    Subset + hygiene check only. Returns
                    {status, file, parser, total, errors,
                     findings: [{location, line?, severity: error|warning|info, message}],
                     machineLine}, where machineLine is the machine line
                    "YAMLVERIFY file=... total=N errors=K".
                    status is "ok" (checks ran; look at errors) or "parseError".

                yaml.verify(path, schemaPath[, options])
                    parse() plus JSON Schema validation. schemaPath points to a standard
                    JSON Schema file (draft 2020-12) that the caller defines - the module
                    knows no concrete register, file or field names. Standard keywords
                    apply: type, required, additionalProperties: false, enum, pattern,
                    minLength/maxLength, minItems/maxItems, minimum, format (note: format
                    is annotation-only per spec - use "pattern" for dates/hashes),
                    $defs/$anchor/$ref within the same schema file, allOf/anyOf/oneOf.
                    options (optional JS object or string):
                      {uniqueProperty: "id"}   values of this property must be unique
                                               across the items of every object array
                                               (core JSON Schema cannot express this)
                    JSON Schema violations are findings of severity "error"; their
                    "location" is the JSON pointer of the instance location (e.g.
                    "$.entries[0].status").

                yaml.diff(pathOld, pathNew[, options])
                    Structure diff of two documents. options (optional JS object or
                    string): {idField: "id"} sets the entry-ID field; {schemaPath: "..."}
                    makes the diff SCHEMA-DRIVEN - the JSON Schema of the calling
                    application declares which root properties are entry lists
                    (type: array with object items) and, via the namespaced extension
                    keyword "x-jsyaml-id-field", which property identifies an entry
                    (options.idField overrides the schema). Without schema, all
                    list-valued root properties are compared with ID field "id".
                    REMOVED entries are reported as "error" (a disappearing entry must
                    never be silent); changed and added entries as "info". A declared
                    list missing from one file is an error, too. The diff refuses to
                    run over an input that already has subset/hygiene findings
                    (no false green). Result includes "machineLine":
                    "YAMLDIFF old=... new=... removed=N changed=M added=K errors=R".

                Hygiene (all methods, per scalar - not per line):
                    '\"\"' at field edges (replacement artifact), literal '\\n' escapes,
                    backslashes (warning) and invisible characters (NBSP, zero-width,
                    BOM, ...). CR line endings are rejected at document level.

                Paths follow the fs rules: project-relative (or '/addonName/...'),
                no '..' and no escaping symlinks; all messages contain relative paths
                only. Schema files themselves are parsed with duplicate-key rejection,
                too.

                Size limit (per document): the parser refuses a single document above
                3 145 728 CODE POINTS (not bytes - a UTF-8 umlaut is one code point but
                two bytes) with "The incoming YAML document exceeds the limit: 3145728
                code points". The same budget applies to the schema file. Raise it with
                the system property
                    -Dmcp.js.yaml.codePointLimit=<code points>
                e.g. -Dmcp.js.yaml.codePointLimit=8388608 for 8 MiB. The property is read
                on every call (no restart needed); an invalid value aborts with the
                property name and its value quoted. A limit hit is reported as a finding
                (parse/verify) or as a refused diff - never as a silent green.

                Limitations (deliberate): no full YAML semantics (see subset above);
                "format" assertions are not enabled (use "pattern"); external $ref files
                are not fetched (use $defs inside the schema); instance-level checks
                across different documents (e.g. "value must exist in another file") are
                not expressible in JSON Schema and therefore out of scope.

                Examples:
                    var r = yaml.parse("tmp/document.yaml");
                    console.log(r.machineLine);   // YAMLVERIFY file=... total=0 errors=0

                    var v = yaml.verify("tmp/document.yaml", "config/document.schema.json",
                                        {uniqueProperty: "id"});
                    if (v.errors > 0) { console.log(v.findings); }

                    var d = yaml.diff("tmp/old.yaml", "tmp/new.yaml",
                                      {schemaPath: "config/document.schema.json"});
                    console.log(d.machineLine);

                --- Help ---
                yaml.help()       - This help text.
                """;
    }
}
