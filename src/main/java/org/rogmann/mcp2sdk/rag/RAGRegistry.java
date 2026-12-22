package org.rogmann.mcp2sdk.rag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The registered RAG sources of this server and the search built over them.
 * <p>
 * The registry is the single place a source becomes reachable: the {@code rag}
 * JavaScript module binds to it, and a source is registered either programmatically
 * ({@link #register(RAGProvider)}, e.g. {@code rag.registerSource} at runtime) or through a
 * source registry file ({@link #loadSources(Path)}), which keeps the start-up configuration
 * reviewable outside the code.
 * </p>
 * <p>
 * Three states live here that a caller can ask for: the <strong>live</strong> providers
 * ({@link #providers()}), whether a source is <strong>runtime-only</strong>
 * ({@link #isRuntime(String, String)} - it does not survive a restart) and the
 * <strong>registry file</strong> of the configuration with its write gate and the hash of the
 * content that was read ({@link #registryFile()}, {@link #registryWritable()},
 * {@link #registryHash()}). {@link #reloadSources(Path)} replaces the live set from the file
 * and keeps the embedding model; {@link #clear()} drops both (tests, configuration reset).
 * </p>
 * <p>
 * {@link #db()} is built lazily and cached; registering, replacing or removing a source or
 * replacing the embedding model invalidates it. Nothing here loads vectors - a provider loads
 * its chunks on its first search.
 * </p>
 */
public final class RAGRegistry {

    /** Logger instance. */
    private static final Logger LOG = LoggerFactory.getLogger(RAGRegistry.class);

    /** JSON mapper for the source registry file. */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** The one registry of this process. */
    private static final RAGRegistry INSTANCE = new RAGRegistry();

    /** The registered sources, in registration order. */
    private final CopyOnWriteArrayList<RAGProvider> providers = new CopyOnWriteArrayList<>();

    /** The model that embeds the query, empty until configured. */
    private final AtomicReference<EmbeddingModel> embedder = new AtomicReference<>();

    /** The cached search, empty when it has to be rebuilt. */
    private final AtomicReference<EmbeddingDb> db = new AtomicReference<>();

    /** Guards the rebuild of {@link #db}. */
    private final ReentrantLock dbLock = new ReentrantLock();

    /** The source registry file of the configuration, empty when none is configured. */
    private final AtomicReference<Path> registryFile = new AtomicReference<>();

    /** Whether the registry file may be written ({@code mcp.rag.registry.write}). */
    private final AtomicBoolean registryWritable = new AtomicBoolean(false);

    /** SHA-256 of the registry file content as last read or written, empty until then. */
    private final AtomicReference<String> registryHash = new AtomicReference<>();

    /**
     * Addresses ({@code topic\u0000name}, lower case) of the sources registered at runtime by
     * {@code rag.registerSource} - they do not survive a restart, and {@code rag.sources()}
     * says so.
     */
    private final Set<String> runtimeSources = ConcurrentHashMap.newKeySet();

    /**
     * Returns the registry of this process.
     *
     * @return the singleton
     */
    public static RAGRegistry get() {
        return INSTANCE;
    }

    /**
     * Registers a source. A second source with the same topic and name is refused -
     * the scope would otherwise address two sources at once.
     *
     * @param provider the source
     */
    public void register(RAGProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("RAGRegistry: provider must not be null");
        }
        for (RAGProvider existing : providers) {
            if (existing.topic().equalsIgnoreCase(provider.topic())
                    && existing.name().equalsIgnoreCase(provider.name())) {
                throw new IllegalArgumentException("RAGRegistry: source '" + provider.name()
                        + "' in topic '" + provider.topic() + "' is already registered");
            }
        }
        providers.add(provider);
        db.set(null);
        LOG.info("Registered RAG source '{}' ({}), model={}, dimension={}",
                provider.name(), provider.topic(), provider.model(), provider.dimension());
    }

    /**
     * Returns the registered sources.
     *
     * @return the sources, unmodifiable, in registration order
     */
    public List<RAGProvider> providers() {
        return List.copyOf(providers);
    }

    /**
     * Removes a source (topic and name, case-insensitive), closes it and invalidates the search.
     * <p>
     * Closing matters: a provider may hold an open file or a connection, and a re-registered
     * source must not leave the old one behind (the stale-reference case of docs/js/rag.md).
     * </p>
     *
     * @param topic the topic of the source
     * @param name  the name of the source
     * @return true if a source was removed
     */
    public boolean unregister(String topic, String name) {
        if (topic == null || name == null) {
            return false;
        }
        boolean removed = false;
        for (RAGProvider provider : List.copyOf(providers)) {
            if (provider.topic().equalsIgnoreCase(topic)
                    && provider.name().equalsIgnoreCase(name)
                    && providers.remove(provider)) {
                closeQuietly(provider);
                removed = true;
            }
        }
        if (removed) {
            runtimeSources.remove(address(topic, name));
            db.set(null);
            LOG.info("Unregistered RAG source '{}' ({})", name, topic);
        }
        return removed;
    }

    /**
     * Replaces a source: the old provider with the same topic and name is unregistered and
     * closed, then the new one is registered.
     *
     * @param provider the new provider
     */
    public void replace(RAGProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("RAGRegistry: provider must not be null");
        }
        unregister(provider.topic(), provider.name());
        register(provider);
    }

    /**
     * Marks a source as registered at runtime (not read from the registry file).
     *
     * @param provider the provider
     */
    public void markRuntime(RAGProvider provider) {
        runtimeSources.add(address(provider.topic(), provider.name()));
    }

    /**
     * Indicates whether a source was registered at runtime.
     *
     * @param topic the topic
     * @param name  the name
     * @return true if the source does not survive a restart
     */
    public boolean isRuntime(String topic, String name) {
        return runtimeSources.contains(address(topic, name));
    }

    /**
     * Returns the address key of a source - the form the duplicate check and the runtime
     * bookkeeping use (case-insensitive).
     *
     * @param topic the topic
     * @param name  the name
     * @return the key
     */
    private static String address(String topic, String name) {
        return (topic + '\u0000' + name).toLowerCase(Locale.ROOT);
    }

    /**
     * Sets the source registry file of the configuration and whether it may be written.
     *
     * @param file     the file, or {@code null} if none is configured
     * @param writable whether {@code rag.registryAdd/Remove} may change it
     */
    public void setRegistryFile(Path file, boolean writable) {
        registryFile.set(file);
        registryWritable.set(writable);
        registryHash.set(null);
    }

    /**
     * Returns the configured source registry file.
     *
     * @return the file, or {@code null}
     */
    public Path registryFile() {
        return registryFile.get();
    }

    /**
     * Indicates whether the registry file may be written
     * ({@code -Dmcp.rag.registry.write=true}).
     *
     * @return true if the write is allowed
     */
    public boolean registryWritable() {
        return registryWritable.get();
    }

    /**
     * Returns the SHA-256 of the registry file content as last read or written.
     *
     * @return the hex digest, or {@code null} if the file was not read in this process
     */
    public String registryHash() {
        return registryHash.get();
    }

    /**
     * Removes all sources, the configured embedding model and the cached search (for
     * tests and for a configuration reload).
     * <p>
     * The model is part of the configuration, not of the sources: a reload that keeps a
     * stale model would answer searches for a corpus that is no longer registered - and
     * a test that only clears the sources would silently inherit the model of the test
     * before.
     * </p>
     */
    public void clear() {
        providers.clear();
        runtimeSources.clear();
        registryHash.set(null);
        embedder.set(null);
        db.set(null);
    }

    /**
     * Sets the model that embeds the query.
     *
     * @param model the model, or {@code null} to clear it
     */
    public void setEmbeddingModel(EmbeddingModel model) {
        embedder.set(model);
        db.set(null);
    }

    /**
     * Indicates whether an embedding model is configured.
     *
     * @return true if a search can embed its query
     */
    public boolean hasEmbeddingModel() {
        return embedder.get() != null;
    }

    /**
     * Returns the configured embedding model - the one a search embeds its query with and the
     * one an index run embeds its chunks with.
     *
     * @return the model, or {@code null} if none is configured
     */
    public EmbeddingModel embeddingModel() {
        return embedder.get();
    }

    /**
     * Returns the search over the registered sources, building it on first use.
     *
     * @return the search
     * @throws IllegalStateException if no embedding model is configured
     */
    public EmbeddingDb db() {
        EmbeddingDb current = db.get();
        if (current != null) {
            return current;
        }
        dbLock.lock();
        try {
            current = db.get();
            if (current == null) {
                EmbeddingModel model = embedder.get();
                if (model == null) {
                    throw new IllegalStateException("rag: no embedding model configured"
                            + " - set mcp.rag.embedding.url and mcp.rag.embedding.model");
                }
                current = new EmbeddingDb(providers(), model, RagLimits.current());
                db.set(current);
            }
            return current;
        } finally {
            dbLock.unlock();
        }
    }

    /**
     * Returns the distinct topics of the registered sources, sorted.
     *
     * @return the topics
     */
    public List<String> topics() {
        Set<String> topics = new LinkedHashSet<>();
        providers.forEach(provider -> topics.add(provider.topic()));
        List<String> sorted = new ArrayList<>(topics);
        sorted.sort(String.CASE_INSENSITIVE_ORDER);
        return sorted;
    }

    /**
     * Registers the sources of a source registry file (JSON).
     * <p>
     * Format:
     * </p>
     * <pre>
     * {
     *   "sources": [
     *     { "type": "jsonl", "path": "corpus/dlf.jsonl", "topic": "News",
     *       "name": "DLF-News", "description": "Deutschlandfunk news articles" },
     *     { "type": "csv", "path": "corpus/java.csv", "topic": "Java",
     *       "name": "Spring Documentation", "model": "nomic-embed-text-v1.5" }
     *   ]
     * }
     * </pre>
     * <p>
     * A relative {@code path} is resolved against the directory of the registry file.
     * An unknown type, a missing field or an unreadable header aborts with the file
     * and the entry that caused it - a source that silently does not exist is worse
     * than a start that fails.
     * </p>
     *
     * @param registryFile the registry file
     * @throws IOException if the file cannot be read or a source cannot be opened
     */
    public void loadSources(Path registryFile) throws IOException {
        List<RAGProvider> loaded = readSources(registryFile);
        for (RAGProvider provider : loaded) {
            register(provider);
        }
        LOG.info("Loaded {} RAG source(s) from {}", loaded.size(), registryFile);
    }

    /**
     * Replaces the sources of the registry file, keeping the sources that were registered at
     * runtime.
     * <p>
     * The file is read <em>before</em> anything is closed: a broken file must not leave the
     * server without sources. Then only the file-based providers are closed - a source that
     * {@code rag.registerSource} added lives until it is unregistered or the server stops.
     * Where a file entry and a runtime source share the address, the file wins (it is the
     * persisted statement).
     * </p>
     *
     * @param registryFile the registry file
     * @throws IOException if the file cannot be read or a source cannot be opened
     */
    public void reloadSources(Path registryFile) throws IOException {
        List<RAGProvider> loaded = readSources(registryFile);
        int closed = closeFileProviders();
        for (RAGProvider provider : loaded) {
            if (isRegistered(provider.topic(), provider.name())) {
                replace(provider);
            } else {
                register(provider);
            }
        }
        LOG.info("Reloaded {} RAG source(s) from {} ({} provider(s) closed)",
                loaded.size(), registryFile, closed);
    }

    /**
     * Indicates whether a source with that address is registered (case-insensitive).
     *
     * @param topic the topic
     * @param name  the name
     * @return true if it is registered
     */
    public boolean isRegistered(String topic, String name) {
        if (topic == null || name == null) {
            return false;
        }
        for (RAGProvider provider : providers) {
            if (provider.topic().equalsIgnoreCase(topic) && provider.name().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads the entries of a registry file into providers - without registering them.
     * <p>
     * Also remembers the SHA-256 of the content, which is what the write guard of
     * {@link RAGRegistryFile} compares against before it changes the file.
     * </p>
     *
     * @param registryFile the registry file
     * @return the providers in file order
     * @throws IOException if the file cannot be read or an entry is unusable
     */
    private List<RAGProvider> readSources(Path registryFile) throws IOException {
        String content = Files.readString(registryFile, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = MAPPER.readTree(content);
        } catch (RuntimeException e) {
            throw new IOException(registryFile + ": not valid JSON: " + e.getMessage(), e);
        }
        JsonNode sources = root == null ? null : root.get("sources");
        if (sources == null || !sources.isArray()) {
            throw new IOException(registryFile + ": expected an object with an array 'sources'");
        }
        Path baseDir = registryFile.toAbsolutePath().getParent();
        List<RAGProvider> loaded = new ArrayList<>();
        try {
            int index = 0;
            for (JsonNode source : sources) {
                index++;
                String where = registryFile + ": source #" + index;
                String type = requiredText(source, "type", where);
                String topic = requiredText(source, "topic", where);
                String name = requiredText(source, "name", where);
                String description = optionalText(source, "description");
                String pathText = requiredText(source, "path", where);
                Path path = Path.of(pathText);
                if (!path.isAbsolute() && baseDir != null) {
                    path = baseDir.resolve(path);
                }
                switch (type.toLowerCase(Locale.ROOT)) {
                    case "jsonl" -> loaded.add(new RAGProviderJSONL(path, topic, name,
                            description));
                    case "csv" -> {
                        String model = requiredText(source, "model", where);
                        loaded.add(new RAGProviderCSV(path, topic, name, description, model));
                    }
                    default -> throw new IOException(where + ": unknown type '" + type
                            + "' - expected 'jsonl' or 'csv'");
                }
            }
        } catch (IOException | RuntimeException e) {
            // A half-read file must not leak providers.
            loaded.forEach(RAGRegistry::closeQuietly);
            throw e;
        }
        registryHash.set(RAGRegistryFile.hash(content));
        return loaded;
    }

    /**
     * Removes and closes the providers that came from the registry file; runtime sources stay.
     *
     * @return the number of closed providers
     */
    private int closeFileProviders() {
        int closed = 0;
        for (RAGProvider provider : List.copyOf(providers)) {
            if (isRuntime(provider.topic(), provider.name())) {
                continue;
            }
            if (providers.remove(provider)) {
                closeQuietly(provider);
                closed++;
            }
        }
        db.set(null);
        return closed;
    }

    /**
     * Closes a provider, logging instead of failing: a close failure must not abort a reload or
     * a replacement.
     *
     * @param provider the provider to close
     */
    private static void closeQuietly(RAGProvider provider) {
        try {
            provider.close();
        } catch (IOException e) {
            LOG.warn("Closing the RAG source '{}/{}' failed",
                    provider.topic(), provider.name(), e);
        }
    }

    /**
     * Reads a mandatory string field.
     *
     * @param node  the entry
     * @param field the field name
     * @param where description for the error message
     * @return the value
     * @throws IOException if the field is missing or blank
     */
    private static String requiredText(JsonNode node, String field, String where) throws IOException {
        String value = optionalText(node, field);
        if (value == null || value.isBlank()) {
            throw new IOException(where + ": field '" + field + "' is missing");
        }
        return value;
    }

    /**
     * Reads an optional string field.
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
     * Returns a map of the registered sources for {@code rag.status()}.
     *
     * @return one entry per source
     */
    public List<Map<String, Object>> sourceInfos() {
        List<Map<String, Object>> infos = new ArrayList<>(providers.size());
        for (RAGProvider provider : providers) {
            infos.add(sourceInfo(provider));
        }
        return infos;
    }

    /**
     * Returns the facts of one source - the shape {@code rag.sources()} and
     * {@code rag.registerSource()} report.
     *
     * @param provider the provider
     * @return the map (topic, name, description, model, dimension, chunks, metadata, runtime)
     */
    public Map<String, Object> sourceInfo(RAGProvider provider) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("topic", provider.topic());
        info.put("name", provider.name());
        info.put("description", provider.shortDescription());
        info.put("model", provider.model());
        info.put("dimension", provider.dimension());
        info.put("chunks", provider.chunkCount());
        info.put("metadata", new LinkedHashMap<>(provider.metadata()));
        info.put("runtime", isRuntime(provider.topic(), provider.name()));
        return info;
    }
}
