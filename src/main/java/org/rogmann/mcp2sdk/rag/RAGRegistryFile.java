package org.rogmann.mcp2sdk.rag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The source registry file of the server: read it, add an entry, remove an entry - without
 * losing what a human wrote into it.
 * <p>
 * This is the persistence side of {@link RAGRegistry} (which owns the <em>live</em> sources).
 * The file is edited as a JSON tree, so unknown fields at the root and inside an entry survive
 * a write; the layout is emitted entry-per-line by this class (a diff of the file shows one
 * changed source, not the whole document).
 * </p>
 * <p>
 * The write is guarded twice:
 * </p>
 * <ul>
 *   <li><b>Drift</b>: the caller passes the SHA-256 the file had when it was read. If the file
 *       has changed since (a human edited it, another server wrote it), the write is refused -
 *       overwriting a concurrent edit is exactly the kind of silent data loss this project does
 *       not accept.</li>
 *   <li><b>Atomicity</b>: the new content goes to a temporary file next to the target and is
 *       moved over it, so a reader never sees half a registry.</li>
 * </ul>
 *
 * <h3>Format</h3>
 * <pre>
 * {
 *   "sources": [
 *     {"type":"jsonl","path":"corpus/dlf.jsonl","topic":"News","name":"DLF-News",
 *      "description":"Deutschlandfunk news articles"},
 *     {"type":"csv","path":"corpus/java.csv","topic":"Java","name":"Spring",
 *      "model":"nomic-embed-text-v1.5"}
 *   ]
 * }
 * </pre>
 * <p>
 * A relative {@code path} is resolved against the directory of the registry file (the rule of
 * {@link RAGRegistry#loadSources(Path)}), which is what {@link #add} writes: a target under that
 * directory becomes relative, everything else stays absolute.
 * </p>
 */
public final class RAGRegistryFile {

    /** Logger instance. */
    private static final Logger LOG = LoggerFactory.getLogger(RAGRegistryFile.class);

    /** JSON mapper for the registry file. */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** Suffix of the temporary file of the atomic rewrite. */
    private static final String TMP_SUFFIX = ".tmp";

    private RAGRegistryFile() {
        // utility class
    }

    /**
     * One entry of the file.
     *
     * @param type        {@code jsonl} or {@code csv} (lower case)
     * @param path        the corpus file, as written in the file (relative or absolute)
     * @param topic       the topic (the shelf)
     * @param name        the name of the source, unique within the topic
     * @param description one-line description, or {@code null}
     * @param model       embedding model of a CSV source, or {@code null}
     */
    public record Entry(String type, String path, String topic, String name, String description,
                        String model) {

        /**
         * Validates the entry.
         */
        public Entry {
            type = requireText(type, "type").toLowerCase(Locale.ROOT);
            if (!"jsonl".equals(type) && !"csv".equals(type)) {
                throw new IllegalArgumentException("unknown source type '" + type
                        + "' - expected 'jsonl' or 'csv'");
            }
            path = requireText(path, "path");
            topic = requireText(topic, "topic");
            name = requireText(name, "name");
            description = description == null || description.isBlank() ? null : description.trim();
            model = model == null || model.isBlank() ? null : model.trim();
            if ("csv".equals(type) && model == null) {
                throw new IllegalArgumentException("a csv source carries no model name -"
                        + " the entry needs one");
            }
        }
    }

    /**
     * The state of a registry file.
     *
     * @param file    the file
     * @param hash    SHA-256 (hex) of the content that was read or written
     * @param entries the entries, in file order
     */
    public record State(Path file, String hash, List<Entry> entries) {
    }

    /**
     * Reads a registry file.
     *
     * @param file the file
     * @return the state with the hash of the content
     * @throws IOException if the file cannot be read or is not a registry
     */
    public static State read(Path file) throws IOException {
        String content = readContent(file);
        ObjectNode root = parse(content, file);
        ArrayNode sources = sourcesNode(root, file);
        return new State(file, hash(content), entriesOf(sources, file));
    }

    /**
     * Adds an entry and writes the file atomically.
     *
     * @param file         the registry file; a missing file is created
     * @param entry        the entry to add
     * @param replace      {@code true} to replace an entry with the same topic and name
     * @param expectedHash the SHA-256 the file had when the caller read it, or {@code null} to
     *                     skip the drift check (a file that is created right now)
     * @return the new state
     * @throws IOException if the file cannot be read or written, or it changed since it was read
     * @throws IllegalArgumentException if an entry with the same topic and name exists already
     *                                  and {@code replace} is {@code false}
     */
    public static State add(Path file, Entry entry, boolean replace, String expectedHash)
            throws IOException {
        if (entry == null) {
            throw new IllegalArgumentException("no entry given");
        }
        boolean exists = Files.exists(file);
        String content = exists ? readContent(file) : null;
        ObjectNode root = content == null ? MAPPER.createObjectNode() : parse(content, file);
        if (expectedHash != null && content != null) {
            requireUnchanged(file, content, expectedHash);
        }
        ArrayNode sources = content == null ? root.putArray("sources") : sourcesNode(root, file);
        ObjectNode node = toNode(entry, file);
        int index = indexOf(sources, entry.topic(), entry.name());
        if (index >= 0) {
            if (!replace) {
                throw new IllegalArgumentException(file + ": the source '" + entry.name()
                        + "' in topic '" + entry.topic() + "' is already in the file - pass"
                        + " replace to change it");
            }
            sources.set(index, node);
            LOG.info("Replaced the source '{}/{}' in {}", entry.topic(), entry.name(), file);
        } else {
            sources.add(node);
            LOG.info("Added the source '{}/{}' to {}", entry.topic(), entry.name(), file);
        }
        String text = render(root);
        write(file, text);
        return new State(file, hash(text), entriesOf(sources, file));
    }

    /**
     * Removes an entry and writes the file atomically.
     *
     * @param file         the registry file
     * @param topic        the topic of the source
     * @param name         the name of the source
     * @param expectedHash the SHA-256 the file had when the caller read it, or {@code null}
     * @return the new state
     * @throws IOException if the file cannot be read or written, or it changed since it was read
     * @throws IllegalArgumentException if the file holds no such source
     */
    public static State remove(Path file, String topic, String name, String expectedHash)
            throws IOException {
        String content = readContent(file);
        ObjectNode root = parse(content, file);
        if (expectedHash != null) {
            requireUnchanged(file, content, expectedHash);
        }
        ArrayNode sources = sourcesNode(root, file);
        int index = indexOf(sources, topic, name);
        if (index < 0) {
            throw new IllegalArgumentException(file + ": no source '" + name + "' in topic '"
                    + topic + "'");
        }
        sources.remove(index);
        String text = render(root);
        write(file, text);
        LOG.info("Removed the source '{}/{}' from {}", topic, name, file);
        return new State(file, hash(text), entriesOf(sources, file));
    }

    /**
     * Reads the content of the file.
     *
     * @param file the file
     * @return the content
     * @throws IOException if the file does not exist or cannot be read
     */
    private static String readContent(Path file) throws IOException {
        if (!Files.exists(file)) {
            throw new IOException(file + ": the registry file does not exist");
        }
        if (Files.isDirectory(file)) {
            throw new IOException(file + ": is a directory, not a registry file");
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /**
     * Parses the content into an object node.
     *
     * @param content the content
     * @param file    the file, for the error message
     * @return the root node
     * @throws IOException if the content is not a JSON object
     */
    private static ObjectNode parse(String content, Path file) throws IOException {
        JsonNode root;
        try {
            root = MAPPER.readTree(content);
        } catch (RuntimeException e) {
            throw new IOException(file + ": not valid JSON: " + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new IOException(file + ": expected a JSON object with an array 'sources'");
        }
        return (ObjectNode) root;
    }

    /**
     * Returns the {@code sources} array of the root.
     *
     * @param root the root node
     * @param file the file, for the error message
     * @return the array
     * @throws IOException if the field is missing or not an array
     */
    private static ArrayNode sourcesNode(ObjectNode root, Path file) throws IOException {
        JsonNode sources = root.get("sources");
        if (sources == null || !sources.isArray()) {
            throw new IOException(file + ": expected an object with an array 'sources'");
        }
        return (ArrayNode) sources;
    }

    /**
     * Reads the entries of an array.
     *
     * @param sources the array
     * @param file    the file, for the error messages
     * @return the entries
     * @throws IOException if an entry is unusable
     */
    private static List<Entry> entriesOf(ArrayNode sources, Path file) throws IOException {
        List<Entry> entries = new ArrayList<>(sources.size());
        int index = 0;
        for (JsonNode source : sources) {
            index++;
            String where = file + ": source #" + index;
            try {
                entries.add(new Entry(requiredText(source, "type", where),
                        requiredText(source, "path", where),
                        requiredText(source, "topic", where),
                        requiredText(source, "name", where),
                        optionalText(source, "description"),
                        optionalText(source, "model")));
            } catch (IllegalArgumentException e) {
                throw new IOException(where + ": " + e.getMessage(), e);
            }
        }
        return List.copyOf(entries);
    }

    /**
     * Builds the JSON node of an entry, with the path made relative to the registry file.
     *
     * @param entry the entry
     * @param file  the registry file
     * @return the node
     */
    private static ObjectNode toNode(Entry entry, Path file) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", entry.type());
        node.put("path", relativeToFile(file, entry.path()));
        node.put("topic", entry.topic());
        node.put("name", entry.name());
        if (entry.description() != null) {
            node.put("description", entry.description());
        }
        if (entry.model() != null) {
            node.put("model", entry.model());
        }
        return node;
    }

    /**
     * Returns the index of the entry with the given address, or {@code -1}.
     *
     * @param sources the array
     * @param topic   the topic
     * @param name    the name
     * @return the index, or {@code -1}
     */
    private static int indexOf(ArrayNode sources, String topic, String name) {
        for (int i = 0; i < sources.size(); i++) {
            JsonNode node = sources.get(i);
            String nodeTopic = optionalText(node, "topic");
            String nodeName = optionalText(node, "name");
            if (nodeTopic != null && nodeName != null
                    && nodeTopic.equalsIgnoreCase(topic) && nodeName.equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Makes a path relative to the directory of the registry file when it lies below it.
     *
     * @param file   the registry file
     * @param target the path (absolute or relative to the working directory)
     * @return the text to write
     */
    private static String relativeToFile(Path file, String target) {
        Path base = file.toAbsolutePath().normalize().getParent();
        Path path = Path.of(target);
        if (base == null || !path.isAbsolute()) {
            return target.replace('\\', '/');
        }
        Path absolute = path.normalize();
        if (absolute.startsWith(base)) {
            return base.relativize(absolute).toString().replace('\\', '/');
        }
        return absolute.toString().replace('\\', '/');
    }

    /**
     * Renders the tree: {@code sources} first, one entry per line, everything else compact.
     * <p>
     * The layout is built here instead of by a pretty printer for one reason: it must be stable
     * and diffable, and unknown fields of the root (a human's note, a future version field) have
     * to survive unchanged.
     * </p>
     *
     * @param root the root node
     * @return the file content, ending with a newline
     */
    private static String render(ObjectNode root) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        boolean first = true;
        for (Map.Entry<String, JsonNode> field : root.properties()) {
            if (!first) {
                sb.append(",\n");
            }
            first = false;
            sb.append("  ").append(MAPPER.writeValueAsString(field.getKey())).append(": ");
            JsonNode value = field.getValue();
            if ("sources".equals(field.getKey()) && value.isArray()) {
                ArrayNode array = (ArrayNode) value;
                sb.append("[\n");
                for (int i = 0; i < array.size(); i++) {
                    sb.append("    ").append(MAPPER.writeValueAsString(array.get(i)));
                    if (i < array.size() - 1) {
                        sb.append(',');
                    }
                    sb.append('\n');
                }
                sb.append("  ]");
            } else {
                sb.append(MAPPER.writeValueAsString(value));
            }
        }
        sb.append("\n}\n");
        return sb.toString();
    }

    /**
     * Writes the content atomically (temporary file plus move).
     *
     * @param file the target
     * @param text the content
     * @throws IOException if the file cannot be written
     */
    private static void write(Path file, String text) throws IOException {
        Path absolute = file.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = absolute.resolveSibling(absolute.getFileName() + TMP_SUFFIX);
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            LOG.warn("Atomic move is not supported for {}, falling back to a plain move", absolute);
            Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Refuses a write when the file is no longer the version the caller read.
     *
     * @param file         the file
     * @param content      the content that was just read
     * @param expectedHash the hash the caller knows
     * @throws IOException if the hashes differ
     */
    private static void requireUnchanged(Path file, String content, String expectedHash)
            throws IOException {
        String actual = hash(content);
        if (!actual.equals(expectedHash)) {
            throw new IOException(file + ": the file changed since it was read (expected "
                    + abbreviate(expectedHash) + ", found " + abbreviate(actual) + ") - refusing"
                    + " to overwrite that change; read the file again (rag.registryStatus()) and"
                    + " decide");
        }
    }

    /**
     * Returns the SHA-256 of a content as hex.
     *
     * @param content the content
     * @return the hex digest
     */
    static String hash(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Shortens a hash for a message.
     *
     * @param digest the hash
     * @return the first 12 characters plus an ellipsis
     */
    private static String abbreviate(String digest) {
        return digest.length() <= 12 ? digest : digest.substring(0, 12) + "...";
    }

    /**
     * Reads a mandatory text field.
     *
     * @param node  the entry
     * @param field the field name
     * @param where description of the place, for the error message
     * @return the value
     * @throws IOException if the field is missing or blank
     */
    private static String requiredText(JsonNode node, String field, String where)
            throws IOException {
        String value = optionalText(node, field);
        if (value == null || value.isBlank()) {
            throw new IOException(where + ": field '" + field + "' is missing");
        }
        return value;
    }

    /**
     * Reads an optional text field.
     *
     * @param node  the entry
     * @param field the field name
     * @return the value, or {@code null}
     */
    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /**
     * Validates a required entry attribute.
     *
     * @param value the value
     * @param field the field name
     * @return the trimmed value
     */
    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("field '" + field + "' must not be null or blank");
        }
        return value.trim();
    }
}
