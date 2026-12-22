package org.rogmann.mcp2sdk.js;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.rogmann.mcp2sdk.WorkProject;
import org.rogmann.mcp2sdk.rag.ChunkOptions;
import org.rogmann.mcp2sdk.rag.EmbeddingChunk;
import org.rogmann.mcp2sdk.rag.EmbeddingDb;
import org.rogmann.mcp2sdk.rag.EmbeddingModel;
import org.rogmann.mcp2sdk.rag.IndexDoc;
import org.rogmann.mcp2sdk.rag.RAGHit;
import org.rogmann.mcp2sdk.rag.RAGJsonlWriter;
import org.rogmann.mcp2sdk.rag.RAGOptions;
import org.rogmann.mcp2sdk.rag.RAGProvider;
import org.rogmann.mcp2sdk.rag.RAGProviderCSV;
import org.rogmann.mcp2sdk.rag.RAGProviderJSONL;
import org.rogmann.mcp2sdk.rag.RAGRegistry;
import org.rogmann.mcp2sdk.rag.RAGRegistryFile;
import org.rogmann.mcp2sdk.rag.RAGResult;
import org.rogmann.mcp2sdk.rag.RAGScope;
import org.rogmann.mcp2sdk.rag.RagConfiguration;
import org.rogmann.mcp2sdk.rag.RagEmbeddingException;
import org.rogmann.mcp2sdk.rag.RagIndexer;
import org.rogmann.mcp2sdk.rag.RagLimits;
import org.rogmann.mcp2sdk.rag.RagScopeException;
import org.rogmann.mcp2sdk.rag.RagTextSearch;
import org.rogmann.mcp2sdk.rag.VectorCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The logic behind the {@code rag} JavaScript module: semantic search in the RAG
 * sources registered in {@link RAGRegistry} ({@link #search(String, Map)}) and lexical
 * search in their chunk texts ({@link #find(RagTextSearch.TextMatcher, Map)}).
 * <p>
 * Every method returns plain Maps and Lists ({@link GraalProxies} turns them into
 * JavaScript objects), and every failure is a {@link JsUserRuntimeException} with a
 * stable code - a script can branch on the code instead of matching a message.
 * </p>
 * <p>
 * Nothing here loads a source: the first {@code rag.search()} does, so a server start
 * does not depend on the size of the corpora.
 * </p>
 */
public final class JsRag {

    /** Logger instance. */
    private static final Logger LOG = LoggerFactory.getLogger(JsRag.class);

    /** Default number of hits when the caller does not ask for a number. */
    private static final int DEFAULT_HITS = 8;

    /** Default of the {@code snippetChars} option of {@code rag.find}. */
    private static final int DEFAULT_SNIPPET_CHARS = 120;

    /** Default of the {@code withText} option of {@code rag.indexEmbed}. */
    private static final boolean DEFAULT_INDEX_WITH_TEXT = true;

    /**
     * Default vector format of an index run: Q8_0 stores 34 bytes per 32 values instead of
     * 128, i.e. the vector part of a chunk is about a quarter of its F32 size.
     */
    private static final VectorCodec.Format DEFAULT_INDEX_FORMAT = VectorCodec.Format.Q8_0;

    /** The fields a document of {@code rag.indexPlan}/{@code rag.indexEmbed} may carry. */
    private static final Set<String> DOC_FIELDS = Set.of("referenceId", "text", "metadata");

    private JsRag() {
        // utility class
    }

    /**
     * Returns the help text of the module, including the available sources. Sources
     * that share a description are listed together - the description is explained once.
     *
     * @return the help text
     */
    public static String help() {
        RagLimits limits = RagLimits.current();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("""
                rag - semantic search in the RAG sources of this server

                The query is embedded once and compared with the chunk vectors of the
                registered sources. The score is the dot product of the unit query vector
                and the chunk vector - the cosine for sources with normalized embeddings.
                A source is addressed by its topic (the shelf, e.g. "News") and its name
                (e.g. "DLF-News").

                Entry points
                  rag.help()
                      this text

                  rag.sources()
                      [{topic, name, description, model, dimension, chunks, metadata}]

                  rag.topics()
                      distinct topics, e.g. ["Java", "News"]; a writable array, so sort() works
                      in place

                  rag.status()
                      {enabled, embeddingModelConfigured, registryFile, registryWritable,
                       limits, sources}

                  rag.indexHelp()
                      building a source instead of reading one: documents in, JSONL out, and how
                      a source becomes reachable (registerSource, registryAdd)
                      (rag.indexOptions, rag.indexPlan, rag.indexEmbed, rag.indexJsonl)

                  rag.search(query[, options])
                      { hits: [{provider, referenceId, title, source, score,
                               textStatus, text, startOffset, endOffset,
                               numberTokens, metadata}],
                        model, elapsedMillis,
                        counts: {providersSearched, chunksScanned, hits},
                        warnings: [] }
                      options:
                        topic          only sources of this topic
                        source         only this source (name)
                        n              number of hits (default %d, max %d)
                        maxPerSource   largest contribution of one source
                                       (default 0 = unlimited)
                        minScore       drop hits below this score, e.g. 0.6
                        maxChars       longest text per hit (default %d)
                        withText       false: do not resolve missing texts
                                       (no network access of the sources)

                  rag.find(pattern[, options])
                      the same corpus, searched LEXICALLY: does a chunk TEXT contain this
                      word, this phrase, this pattern? No embedding call, no network -
                      only sources whose chunks carry their text are searched (a JSONL
                      source built with withText:true).
                      { hits: [{provider, referenceId, title, source, startOffset,
                                endOffset, numberTokens, matches, matchStart, matchEnd,
                                snippet, metadata}],
                        counts: {providersSearched, chunksScanned, chunksWithoutText, hits},
                        elapsedMillis, truncated, warnings }
                      'matches' counts the occurrences in the chunk, 'matchStart'/'matchEnd'
                      are offsets INSIDE the chunk text, 'snippet' is the text around the
                      first match. Hits are ordered by matches, then in corpus order.
                      Only sources that CARRY their chunk texts can be searched: a corpus
                      without a text dump (a CSV of vectors, a JSONL built with
                      withText:false) yields no hit. counts.chunksWithoutText says how
                      many chunks were skipped, and a warning names the source.
                      options:
                        topic          only sources of this topic
                        source         only this source (name)
                        n              number of chunks (default %d, max %d)
                        snippetChars   context characters around the first match
                                       (default %d, 0 = no snippet)
                        withText       also carry the whole chunk text (default false)
                        flags          RegExp flags for a string pattern, e.g. 'i'
                        caseInsensitive
                                       default true for a string pattern; a RegExp keeps
                                       its own flags
                      pattern: a string (regular expression source) or a RegExp object
                        rag.find('Zeitlimit|Timeout', {topic: 'Docs', n: 5})
                        rag.find(/maxChars\\s*=\\s*\\d+/, {topic: 'Docs'})
                        rag.find('install', {caseInsensitive: false, snippetChars: 60})
                      Use it for "is this word in the corpus" and rag.search for "what is
                      this about"; the two results are comparable (same hit fields).

                A hit may carry no text: textStatus says why.
                  AVAILABLE     the text is complete
                  TRUNCATED     cut at maxChars
                  UNAVAILABLE   the source could not deliver it (timeout, error)
                  NOT_PROVIDED  the source carries no text
                The 'source' field points at the original document in every case.
                """.formatted(DEFAULT_HITS, limits.maxHits(), limits.maxCharsPerHit(),
                DEFAULT_HITS, limits.maxHits(), DEFAULT_SNIPPET_CHARS));
        appendSources(sb);
        return sb.toString();
    }

    /**
     * Appends the available sources to a text; sources sharing a description are
     * grouped so that the description appears once.
     *
     * @param sb the target
     */
    private static void appendSources(StringBuilder sb) {
        List<RAGProvider> providers = RAGRegistry.get().providers();
        sb.append('\n').append("Sources\n");
        if (providers.isEmpty()) {
            sb.append("  (none registered)\n");
            return;
        }
        Map<String, List<String>> byDescription = new LinkedHashMap<>();
        for (RAGProvider provider : providers) {
            String description = provider.shortDescription() == null
                    ? "" : provider.shortDescription().trim();
            byDescription.computeIfAbsent(description, key -> new ArrayList<>())
                    .add(provider.topic() + "/" + provider.name());
        }
        for (Map.Entry<String, List<String>> entry : byDescription.entrySet()) {
            sb.append("  ").append(String.join(", ", entry.getValue())).append('\n');
            if (!entry.getKey().isEmpty()) {
                sb.append("      ").append(entry.getKey()).append('\n');
            }
        }
    }

    /**
     * Returns the registered sources.
     *
     * @return one map per source
     */
    public static List<Map<String, Object>> sources() {
        return sourceInfos();
    }

    /**
     * Returns the registered sources with their metadata.
     * <p>
     * The values are handed over as the source reports them, <em>unless</em> absolute paths
     * must not be shown ({@code WorkProject.projectBasePathVisible()} is {@code false}): then a
     * path-valued value is rendered relative to the project base directory. The switch is the
     * difference between "the caller wants to open the corpus in a viewer" (the full path is
     * the only useful form) and "the deployment must not name the environment".
     * </p>
     *
     * @return one map per source
     */
    private static List<Map<String, Object>> sourceInfos() {
        boolean hidePaths = !WorkProject.projectBasePathVisible();
        List<Map<String, Object>> infos = RAGRegistry.get().sourceInfos();
        List<Map<String, Object>> result = new ArrayList<>(infos.size());
        for (Map<String, Object> info : infos) {
            Map<String, Object> copy = new LinkedHashMap<>(info);
            Object metadata = info.get("metadata");
            if (hidePaths && metadata instanceof Map<?, ?> map) {
                Map<String, Object> relative = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    Object value = entry.getValue();
                    relative.put(String.valueOf(entry.getKey()), value instanceof String text
                            ? messagePath(text) : value);
                }
                copy.put("metadata", relative);
            }
            result.add(copy);
        }
        return result;
    }

    /**
     * Returns the distinct topics of the registered sources.
     *
     * @return the topics, sorted
     */
    public static List<String> topics() {
        return RAGRegistry.get().topics();
    }

    /**
     * Returns the state of the module.
     *
     * @return a map with the sources and the effective limits
     */
    public static Map<String, Object> status() {
        RAGRegistry registry = RAGRegistry.get();
        RagLimits limits = RagLimits.current();
        Map<String, Object> limitMap = new LinkedHashMap<>();
        limitMap.put("embedTimeoutMillis", limits.embedTimeoutMillis());
        limitMap.put("embedBatchSize", limits.embedBatchSize());
        limitMap.put("textTimeoutMillis", limits.textTimeoutMillis());
        limitMap.put("textBudgetMillis", limits.textBudgetMillis());
        limitMap.put("maxHits", limits.maxHits());
        limitMap.put("maxCharsPerHit", limits.maxCharsPerHit());
        limitMap.put("maxWarnings", limits.maxWarnings());

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", Boolean.parseBoolean(
                System.getProperty(JsRagBridge.PROP_ENABLED, "true")));
        status.put("embeddingModelConfigured", registry.hasEmbeddingModel());
        status.put("registryFile", registry.registryFile() == null
                ? "" : JsFileSystem.toRelative(registry.registryFile()));
        status.put("registryWritable", registry.registryWritable());
        status.put("limits", limitMap);
        status.put("sources", sourceInfos());
        return status;
    }

    /**
     * Returns the help text of the indexing part of the module.
     * <p>
     * Kept apart from {@link #help()} on purpose: the search is what most callers need, and a
     * second page of text about producing sources would bury it. Numbers are concatenated
     * instead of using format placeholders, so a limit can never collide with a {@code %} in
     * the prose.
     * </p>
     *
     * @return the help text
     */
    public static String indexHelp() {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("""
                rag.indexHelp() - building a RAG source: documents in, JSONL out

                A source is produced on the server side: the chunking (TextChunker), the vector
                encoding (VectorCodec) and the JSONL format (RAGJsonlWriter) live in the rag
                package, so a produced file is exactly what the loader expects. The writer checks
                what the reader will insist on (one model, one dimension, known fields, unique
                (referenceId, offsetStart)) - a produced source cannot fail at load time.

                Entry points
                  rag.indexOptions()
                      {embeddingModel, embeddingModelConfigured, chunk, format, formats,
                       withText, batchSize, limits} - the effective defaults

                  rag.indexPlan(docs[, options])
                      {docs: [{referenceId, chunks, chars}], chunks, chars, model}
                      how many chunks the documents would yield: no embedding, no network

                  rag.indexEmbed(docs[, options])
                      {chunks: [{referenceId, offsetStart, offsetEnd, numberTokens, model,
                                 text, metadata, vector: '<FORMAT>:<base64>'}],
                       count, model, dimension, format, done, nextIndex, elapsedMillis,
                       warnings}

                  rag.indexJsonl(chunks[, options])
                      {header, lines, text, count, dimension, model, format, bytes, warnings}
                      'text' is the ready file content, 'lines' the chunk lines alone

                docs: [{referenceId, text, metadata}]
                  The unit is the DOCUMENT (a PDF page, an HTML file, a wiki page), not the
                  chunk: the server splits it, so the offsets of every chunk refer to the text
                  that was handed over and no caller can disagree with the index. A document
                  with empty text yields no chunk (warning).
                  referenceId names the document, e.g. 'handbuch.pdf#p12' or 'docs/a.html'.
                  metadata: values are scalars (text, number, boolean). The keys 'title' and
                  'source' are reserved: they become the title and the URL/path of a hit.

                options of indexPlan / indexEmbed
                  maxChars    chunk size in characters (default mcp.rag.chunk.maxChars, 6000)
                  overlap     characters shared with the previous chunk (default 480)
                  lookback    characters searched backwards for a sentence end (default 240)
                  format      'Q8_0' (default: 34 bytes per 32 values instead of 128, i.e. the
                              vector part of a chunk is about a quarter of its F32 size; needs
                              a dimension divisible by 256) or 'F32' (lossless). There is no
                              fallback: a dimension that Q8_0 cannot store (384, 32, ...) is
                              refused with a message asking for {format:'F32'}.
                  withText    keep the chunk text in the chunk (default true); false stores the
                              vector and the offsets only, a hit then has no text and rag.find
                              cannot search the chunk
                  maxChunks   stop after this many chunks, at a document boundary
                              (default and maximum: the limit of rag.indexOptions())
                  batchSize   chunk texts per embedding request (default
                              mcp.rag.embedding.batchSize, 16; 1 = one request per chunk).
                              The order of a batch answer is taken from its 'index' fields,
                              not from its position; an endpoint that cannot answer a batch
                              is used one text per request from then on, with a warning in
                              the result. Bigger is faster, but a block that fails is a
                              failed call: 16 is one round trip of a local model, not a
                              throughput record.

                options of indexJsonl
                  format      vector format of the header; default: the prefix of the first
                              vector (rag.indexEmbed writes it)
                  model       model name of the header; default: the model of the chunks
                  count       total chunk count of the FILE, for a corpus built by several
                              calls (default: the number of chunks passed in this call)
                  metadata    header facts, e.g. {language:'de'}

                A run that reached maxChunks answers done:false and nextIndex: the index of the
                first document NOT processed. Call again with docs.slice(nextIndex) - the stop
                is always at a document boundary, so no text is split across two calls.

                Writing is not part of this module: the text goes back to the script, which
                writes it where the server allows writing (fs):
                    var jsonl = rag.indexJsonl(chunks, {count: plan.chunks});
                    fs.writeFile('corpus/handbuch.jsonl.part', jsonl.text);
                    fs.rename('corpus/handbuch.jsonl.part', 'corpus/handbuch.jsonl');
                The '.part' name plus the rename is what keeps a half-written corpus invisible:
                a partially written JSONL file is perfectly valid JSONL, and a search would read
                it without noticing.

                Example
                    var docs = [{referenceId: 'handbuch.pdf#p1', text: seite1,
                                 metadata: {title: 'Kapitel 1', source: 'handbuch.pdf#p1'}}];
                    var plan = rag.indexPlan(docs);
                    var run = rag.indexEmbed(docs, {format: 'Q8_0'});
                    var jsonl = rag.indexJsonl(run.chunks, {count: plan.chunks,
                                                            metadata: {language: 'de'}});
                    fs.writeFile('corpus/handbuch.jsonl', jsonl.text);

                Reaching a search: a written source does not register itself
                  rag.registerSource(path, {topic, name[, description][, replace]})
                      reads the header (model, dimension), refuses a model that differs from the
                      one this server embeds with, and registers the source - the next
                      rag.search() sees it. replace:true replaces an existing source of that
                      address. This is runtime only: gone after a restart.
                  rag.unregisterSource({topic, name})
                      removes the source and closes it (for this process).
                  rag.registryStatus()
                      {configured, writable, file, loaded, changedOnDisk, hash, entries}
                      the source registry file of this server: its entries, which of them are
                      live, and whether the file changed since it was loaded.
                  rag.registryAdd({path, topic, name[, type][, description][, model][, replace]})
                      writes the entry into that file and reloads the sources, so it survives a
                      restart. Needs -Dmcp.rag.registry.write=true; a file this server does not
                      read is reported as such (rag.registerSource is then the way for now).
                  rag.registryRemove({topic, name})
                      removes the entry and reloads.
                The type follows the extension (.jsonl/.csv); topic and name are always given,
                never derived from a file name.
                """);
        sb.append("\nLimits of one call: ").append(RagIndexer.MAX_DOCS)
                .append(" documents, ").append(RagIndexer.MAX_CHUNKS)
                .append(" chunks and ").append(RagIndexer.MAX_TOTAL_CHARS)
                .append(" characters; one embedding request carries at most ")
                .append(RagIndexer.MAX_BATCH_SIZE).append(" chunk texts.\n");
        return sb.toString();
    }

    /**
     * Returns the effective defaults and limits of an index run.
     *
     * @return a map with the model, the chunk parameters, the formats and the limits
     */
    public static Map<String, Object> indexOptions() {
        ChunkOptions chunk = chunkOptions(Map.of(), "rag.indexOptions");
        Map<String, Object> chunkMap = new LinkedHashMap<>();
        chunkMap.put("maxChars", chunk.maxChars());
        chunkMap.put("overlap", chunk.overlap());
        chunkMap.put("lookback", chunk.lookback());

        Map<String, Object> limitMap = new LinkedHashMap<>();
        limitMap.put("maxDocs", RagIndexer.MAX_DOCS);
        limitMap.put("maxChunks", RagIndexer.MAX_CHUNKS);
        limitMap.put("maxTotalChars", RagIndexer.MAX_TOTAL_CHARS);
        limitMap.put("maxBatchSize", RagIndexer.MAX_BATCH_SIZE);

        EmbeddingModel model = RAGRegistry.get().embeddingModel();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("embeddingModelConfigured", model != null);
        map.put("embeddingModel", model == null || model.model() == null ? "" : model.model());
        map.put("chunk", chunkMap);
        map.put("format", DEFAULT_INDEX_FORMAT.name());
        map.put("formats", List.of(VectorCodec.Format.Q8_0.name(), VectorCodec.Format.F32.name()));
        map.put("withText", DEFAULT_INDEX_WITH_TEXT);
        map.put("batchSize", RagLimits.current().embedBatchSize());
        map.put("limits", limitMap);
        return map;
    }

    // ---- Sources at runtime and the registry file ----

    /**
     * Registers a source for this process - the step that makes a built index searchable
     * without a restart.
     * <p>
     * The path is resolved like an {@code fs} path (project base, {@code /addonName/...}, no
     * {@code ..}), the type follows the extension, and the source is validated where it can be:
     * a JSONL header is read (model and dimension are known at once), and a model that differs
     * from the one this server embeds with is refused - that mismatch is a start problem, not a
     * search surprise.
     * </p>
     *
     * @param path    the corpus file ({@code .jsonl} or {@code .csv})
     * @param options {@code {topic, name, description, model, replace}}, may be {@code null}
     * @return {@code {source, replaced, path, note}}
     */
    public static Map<String, Object> registerSource(String path, Map<String, Object> options) {
        String where = "rag.registerSource";
        if (path == null || path.isBlank()) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": a path is required - rag.registerSource(path[, {topic, name,"
                    + " description, model, replace}])");
        }
        Map<String, Object> opts = options == null ? Map.of() : options;
        String topic = stringOption(opts, "topic");
        String name = stringOption(opts, "name");
        if (topic == null || name == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": options 'topic' and 'name' are required - a source is addressed by them,"
                    + " and a name derived from the file name would be a guess");
        }
        boolean replace = booleanOption(opts, "replace", false, where);
        Path file = safePath(path, where);
        RAGProvider provider = null;
        RAGRegistry registry = RAGRegistry.get();
        try {
            provider = createProvider(file, path, topic, name, stringOption(opts, "description"),
                    stringOption(opts, "model"), where);
            EmbeddingModel configured = registry.embeddingModel();
            String configuredModel = configured == null ? null : configured.model();
            if (configuredModel != null && !configuredModel.equals(provider.model())) {
                throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                        + ": the source was built with the model '" + provider.model()
                        + "', this server embeds queries with '" + configuredModel
                        + "' - the vectors are not comparable");
            }
            boolean exists = registry.isRegistered(topic, name);
            if (exists && !replace) {
                throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                        + ": the source '" + name + "' in topic '" + topic + "' is registered"
                        + " already - pass {replace:true} to replace it");
            }
            if (exists) {
                registry.replace(provider);
            } else {
                registry.register(provider);
            }
            registry.markRuntime(provider);
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("source", registry.sourceInfo(provider));
            map.put("replaced", exists);
            map.put("path", JsFileSystem.toRelative(file));
            map.put("note", "registered for this process only - rag.registryAdd() writes the"
                    + " entry into the registry file, so it survives a restart");
            return map;
        } catch (JsUserRuntimeException e) {
            closeQuietly(provider);
            throw e;
        } catch (IllegalArgumentException e) {
            closeQuietly(provider);
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Removes a source from this process and closes it.
     *
     * @param options {@code {topic, name}}
     * @return {@code {removed: {topic, name}, note}}
     */
    public static Map<String, Object> unregisterSource(Map<String, Object> options) {
        String where = "rag.unregisterSource";
        Map<String, Object> opts = options == null ? Map.of() : options;
        String topic = stringOption(opts, "topic");
        String name = stringOption(opts, "name");
        if (topic == null || name == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": options 'topic' and 'name' are required");
        }
        RAGRegistry registry = RAGRegistry.get();
        if (!registry.unregister(topic, name)) {
            throw new JsUserRuntimeException(JsErrorCode.NOT_FOUND, where + ": no source '"
                    + name + "' in topic '" + topic + "' - registered: "
                    + availableSources(registry));
        }
        Map<String, Object> removed = new LinkedHashMap<>();
        removed.put("topic", topic);
        removed.put("name", name);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("removed", removed);
        map.put("note", "removed for this process only - an entry in the registry file stays"
                + " there (rag.registryRemove())");
        return map;
    }

    /**
     * Reports the source registry file of the configuration: whether it is configured and
     * writable, its entries and whether the file changed since it was loaded.
     *
     * @return {@code {configured, writable, readProperty, writeProperty, file, loaded,
     *         changedOnDisk, hash, entries}}
     */
    public static Map<String, Object> registryStatus() {
        RAGRegistry registry = RAGRegistry.get();
        Map<String, Object> map = new LinkedHashMap<>();
        Path file = registry.registryFile();
        map.put("configured", file != null);
        map.put("writable", registry.registryWritable());
        map.put("readProperty", RagConfiguration.PROP_SOURCES);
        map.put("writeProperty", RagConfiguration.PROP_REGISTRY_WRITE);
        if (file == null) {
            map.put("file", "");
            map.put("loaded", false);
            map.put("changedOnDisk", false);
            map.put("hash", "");
            map.put("entries", List.of());
            return map;
        }
        try {
            RAGRegistryFile.State state = RAGRegistryFile.read(file);
            String loadedHash = registry.registryHash();
            map.put("file", JsFileSystem.toRelative(file));
            map.put("loaded", loadedHash != null);
            map.put("changedOnDisk", loadedHash != null && !loadedHash.equals(state.hash()));
            map.put("hash", state.hash());
            map.put("entries", entryMaps(state, registry));
            return map;
        } catch (IOException e) {
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    "rag.registryStatus: " + e.getMessage(), e);
        }
    }

    /**
     * Adds a source to the registry file and - for the configured file - reloads the sources,
     * so a search sees it immediately.
     *
     * @param options {@code {file, type, path, topic, name, description, model, replace}}
     * @return {@code {file, written, reloaded, entries, warnings}}
     */
    public static Map<String, Object> registryAdd(Map<String, Object> options) {
        String where = "rag.registryAdd";
        RAGRegistry registry = RAGRegistry.get();
        Map<String, Object> opts = options == null ? Map.of() : options;
        requireRegistryWritable(registry, where);
        Path file = registryFileFor(opts, registry, where);
        boolean configured = isConfiguredFile(registry, file);
        String topic = stringOption(opts, "topic");
        String name = stringOption(opts, "name");
        if (topic == null || name == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": options 'topic' and 'name' are required");
        }
        String pathText = stringOption(opts, "path");
        if (pathText == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": option 'path' is required (the corpus file the entry points at)");
        }
        Path corpus = safePath(pathText, where);
        String type = stringOption(opts, "type");
        String derived = typeOf(pathText);
        if (type == null) {
            type = derived;
        } else if (derived != null && !type.equalsIgnoreCase(derived)) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": option 'type' is '" + type + "' but the path is a ." + derived + " file");
        }
        if (type == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": cannot tell the type - pass {type:'jsonl'} or {type:'csv'}");
        }
        boolean replace = booleanOption(opts, "replace", false, where);
        String model = stringOption(opts, "model");
        if ("jsonl".equalsIgnoreCase(type) && model != null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": a jsonl source carries its model in its header - do not pass {model}");
        }
        if ("csv".equalsIgnoreCase(type) && model == null) {
            EmbeddingModel configuredModel = registry.embeddingModel();
            model = configuredModel == null ? null : configuredModel.model();
            if (model == null) {
                throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                        + ": a CSV source carries no model name - pass {model:'...'} or configure"
                        + " mcp.rag.embedding.model");
            }
        }
        try {
            RAGRegistryFile.Entry entry = new RAGRegistryFile.Entry(type,
                    corpus.toAbsolutePath().normalize().toString(), topic, name,
                    stringOption(opts, "description"), model);
            RAGRegistryFile.State state = RAGRegistryFile.add(file, entry, replace,
                    configured ? registry.registryHash() : null);
            boolean reloaded = false;
            if (configured) {
                registry.reloadSources(file);
                reloaded = true;
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("file", JsFileSystem.toRelative(file));
            map.put("written", true);
            map.put("reloaded", reloaded);
            map.put("entries", entryMaps(state, registry));
            if (!configured) {
                map.put("warnings", List.of("the file is not the registry of this server"
                        + " (mcp.rag.sources is not set or points elsewhere) - the entry is not"
                        + " used until the server starts with -D" + RagConfiguration.PROP_SOURCES
                        + "=<that file>; rag.registerSource(path) makes a single index usable"
                        + " right now"));
            }
            return map;
        } catch (IOException e) {
            // The registry file of the server cannot be written: not a caller argument.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    where + ": " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Removes a source from the registry file and - for the configured file - reloads the
     * sources.
     *
     * @param options {@code {file, topic, name}}
     * @return {@code {file, written, removed, reloaded, entries}}
     */
    public static Map<String, Object> registryRemove(Map<String, Object> options) {
        String where = "rag.registryRemove";
        RAGRegistry registry = RAGRegistry.get();
        Map<String, Object> opts = options == null ? Map.of() : options;
        requireRegistryWritable(registry, where);
        Path file = registryFileFor(opts, registry, where);
        boolean configured = isConfiguredFile(registry, file);
        String topic = stringOption(opts, "topic");
        String name = stringOption(opts, "name");
        if (topic == null || name == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                    + ": options 'topic' and 'name' are required");
        }
        try {
            RAGRegistryFile.State state = RAGRegistryFile.remove(file, topic, name,
                    configured ? registry.registryHash() : null);
            boolean reloaded = false;
            if (configured) {
                registry.reloadSources(file);
                reloaded = true;
            }
            Map<String, Object> removed = new LinkedHashMap<>();
            removed.put("topic", topic);
            removed.put("name", name);
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("file", JsFileSystem.toRelative(file));
            map.put("written", true);
            map.put("removed", removed);
            map.put("reloaded", reloaded);
            map.put("entries", entryMaps(state, registry));
            return map;
        } catch (IOException e) {
            // The registry file of the server cannot be written: not a caller argument.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    where + ": " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Builds a provider for a corpus file, by the extension of the path it was named with.
     *
     * @param file        the resolved file
     * @param givenPath   the path as the caller wrote it, for the type decision and messages
     * @param topic       the topic
     * @param name        the name
     * @param description the description, may be {@code null}
     * @param model       the model of a CSV source, may be {@code null} to take the configured one
     * @param where       the calling method, for the error messages
     * @return the provider
     */
    private static RAGProvider createProvider(Path file, String givenPath, String topic,
                                              String name, String description, String model,
                                              String where) {
        String type = typeOf(givenPath);
        try {
            if ("jsonl".equals(type)) {
                return new RAGProviderJSONL(file, topic, name, description == null ? "" : description);
            }
            if ("csv".equals(type)) {
                String csvModel = model;
                if (csvModel == null) {
                    EmbeddingModel configured = RAGRegistry.get().embeddingModel();
                    csvModel = configured == null ? null : configured.model();
                }
                if (csvModel == null) {
                    throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                            + ": a CSV source carries no model name - pass {model:'...'} or"
                            + " configure mcp.rag.embedding.model");
                }
                return new RAGProviderCSV(file, topic, name, description == null ? "" : description,
                        csvModel);
            }
        } catch (IOException e) {
            // The path of the source is the caller's argument here, so a file that cannot be
            // opened stays a USER_ERROR (in contrast to a registered corpus that cannot be
            // read: that is a SERVER_ERROR, see rag.search/rag.find).
            throw new JsUserRuntimeException(JsErrorCode.USER_ERROR,
                    where + ": " + e.getMessage(), e);
        }
        throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where + ": the path must"
                + " end with .jsonl or .csv, got '" + givenPath + "'");
    }

    /**
     * Resolves a path with the rules of the {@code fs} module.
     *
     * @param path  the path as the caller wrote it
     * @param where the calling method, for the error message
     * @return the absolute path
     */
    private static Path safePath(String path, String where) {
        try {
            return JsFileSystem.resolveSafePath(path);
        } catch (JsUserRuntimeException e) {
            throw new JsUserRuntimeException(JsErrorCode.ACCESS_DENIED,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Returns the source type a path names, or {@code null}.
     *
     * @param path the path
     * @return {@code jsonl}, {@code csv} or {@code null}
     */
    private static String typeOf(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jsonl")) {
            return "jsonl";
        }
        if (lower.endsWith(".csv")) {
            return "csv";
        }
        return null;
    }

    /**
     * Lists the registered sources for a "not found" message.
     *
     * @param registry the registry
     * @return a comma-separated list, or "(none)"
     */
    private static String availableSources(RAGRegistry registry) {
        List<String> names = new ArrayList<>();
        for (RAGProvider provider : registry.providers()) {
            names.add(provider.topic() + "/" + provider.name());
        }
        return names.isEmpty() ? "(none)" : String.join(", ", names);
    }

    /**
     * Refuses a registry write when the gate is closed.
     *
     * @param registry the registry
     * @param where    the calling method, for the error message
     */
    private static void requireRegistryWritable(RAGRegistry registry, String where) {
        if (!registry.registryWritable()) {
            throw new JsUserRuntimeException(JsErrorCode.ACCESS_DENIED, where
                    + ": writing the source registry file is switched off - start the server with"
                    + " -D" + RagConfiguration.PROP_REGISTRY_WRITE + "=true");
        }
    }

    /**
     * Returns the registry file to write: the given one, else the configured one.
     *
     * @param opts     the options of the call
     * @param registry the registry
     * @param where    the calling method, for the error message
     * @return the file
     */
    private static Path registryFileFor(Map<String, Object> opts, RAGRegistry registry,
                                        String where) {
        String fileOption = stringOption(opts, "file");
        if (fileOption != null) {
            return safePath(fileOption, where);
        }
        Path configured = registry.registryFile();
        if (configured != null) {
            return configured;
        }
        throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, where
                + ": no registry file - configure -D" + RagConfiguration.PROP_SOURCES
                + "=<file> or pass {file:'corpus/registry.json'}");
    }

    /**
     * Indicates whether a file is the registry file of the configuration.
     *
     * @param registry the registry
     * @param file     the file
     * @return true if the server reads its sources from that file
     */
    private static boolean isConfiguredFile(RAGRegistry registry, Path file) {
        Path configured = registry.registryFile();
        return configured != null && configured.toAbsolutePath().normalize()
                .equals(file.toAbsolutePath().normalize());
    }

    /**
     * Builds the entry maps of a registry state, marking the entries that are live.
     *
     * @param state    the state
     * @param registry the registry
     * @return one map per entry
     */
    private static List<Object> entryMaps(RAGRegistryFile.State state, RAGRegistry registry) {
        List<Object> list = new ArrayList<>(state.entries().size());
        for (RAGRegistryFile.Entry entry : state.entries()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("type", entry.type());
            map.put("path", entry.path());
            map.put("topic", entry.topic());
            map.put("name", entry.name());
            map.put("description", entry.description() == null ? "" : entry.description());
            map.put("model", entry.model() == null ? "" : entry.model());
            map.put("registered", registry.isRegistered(entry.topic(), entry.name()));
            list.add(map);
        }
        return list;
    }

    /**
     * Closes a provider that never became reachable (a failed registration), logging a failure
     * instead of hiding the original error.
     *
     * @param provider the provider, may be {@code null}
     */
    private static void closeQuietly(RAGProvider provider) {
        if (provider == null) {
            return;
        }
        try {
            provider.close();
        } catch (IOException e) {
            LOG.warn("Closing the unused RAG source '{}/{}' failed: {}",
                    provider.topic(), provider.name(), e.getMessage());
        }
    }

    /**
     * Counts the chunks the documents would yield, without embedding anything.
     *
     * @param docs    the documents ({@code {referenceId, text, metadata}})
     * @param options the chunk options, may be {@code null}
     * @return {@code {docs, chunks, chars, model}}
     */
    public static Map<String, Object> indexPlan(List<Map<String, Object>> docs,
                                                Map<String, Object> options) {
        String where = "rag.indexPlan";
        Map<String, Object> opts = options == null ? Map.of() : options;
        try {
            RagIndexer.Plan plan = RagIndexer.plan(toDocs(docs, where), chunkOptions(opts, where));
            List<Object> docMaps = new ArrayList<>(plan.docs().size());
            for (RagIndexer.DocPlan docPlan : plan.docs()) {
                Map<String, Object> docMap = new LinkedHashMap<>();
                docMap.put("referenceId", docPlan.referenceId());
                docMap.put("chunks", docPlan.chunks());
                docMap.put("chars", docPlan.chars());
                docMaps.add(docMap);
            }
            EmbeddingModel model = RAGRegistry.get().embeddingModel();
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("docs", docMaps);
            map.put("chunks", plan.chunks());
            map.put("chars", plan.chars());
            map.put("model", model == null || model.model() == null ? "" : model.model());
            return map;
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Splits and embeds the documents; the result is the input of {@code rag.indexJsonl}.
     *
     * @param docs    the documents ({@code {referenceId, text, metadata}})
     * @param options the chunk and format options, may be {@code null}
     * @return {@code {chunks, count, model, dimension, format, done, nextIndex, elapsedMillis,
     *         warnings}}
     */
    public static Map<String, Object> indexEmbed(List<Map<String, Object>> docs,
                                                 Map<String, Object> options) {
        String where = "rag.indexEmbed";
        EmbeddingModel model = RAGRegistry.get().embeddingModel();
        if (model == null) {
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR, where
                    + ": no embedding model configured - set mcp.rag.embedding.url and"
                    + " mcp.rag.embedding.model (a server configuration, not an argument)");
        }
        Map<String, Object> opts = options == null ? Map.of() : options;
        try {
            ChunkOptions chunk = chunkOptions(opts, where);
            boolean withText = booleanOption(opts, "withText", DEFAULT_INDEX_WITH_TEXT, where);
            int maxChunks = intOption(opts, "maxChunks", RagIndexer.MAX_CHUNKS, 1,
                    RagIndexer.MAX_CHUNKS, where);
            int batchSize = intOption(opts, "batchSize", RagLimits.current().embedBatchSize(), 1,
                    RagIndexer.MAX_BATCH_SIZE, where);
            VectorCodec.Format requested = formatOption(opts, null, where);
            RagIndexer.EmbedResult result = new RagIndexer(model, chunk).embed(
                    toDocs(docs, where),
                    new RagIndexer.EmbedOptions(withText, maxChunks, batchSize));

            VectorCodec.Format format = chooseFormat(requested, result.dimension());

            List<Object> chunkMaps = new ArrayList<>(result.chunks().size());
            for (EmbeddingChunk embedded : result.chunks()) {
                Map<String, Object> chunkMap = new LinkedHashMap<>();
                chunkMap.put("referenceId", embedded.referenceId());
                chunkMap.put("offsetStart", embedded.offsetStart());
                chunkMap.put("offsetEnd", embedded.offsetEnd());
                chunkMap.put("numberTokens", embedded.numberTokens());
                chunkMap.put("model", embedded.model());
                if (embedded.text() != null) {
                    chunkMap.put("text", embedded.text());
                }
                chunkMap.put("metadata", new LinkedHashMap<>(embedded.metadata()));
                // The prefixed value names its format, so rag.indexJsonl can derive the
                // header from the chunks alone.
                chunkMap.put("vector", VectorCodec.encodePrefixed(embedded.embeddingVector(),
                        format));
                chunkMaps.add(chunkMap);
            }

            Map<String, Object> map = new LinkedHashMap<>();
            map.put("chunks", chunkMaps);
            map.put("count", chunkMaps.size());
            map.put("model", result.model() == null ? "" : result.model());
            map.put("dimension", result.dimension());
            map.put("format", format.name());
            map.put("done", result.done());
            map.put("nextIndex", result.nextIndex());
            map.put("elapsedMillis", result.elapsedMillis());
            map.put("warnings", result.warnings());
            return map;
        } catch (IOException e) {
            throw new JsUserRuntimeException(JsErrorCode.NETWORK_ERROR,
                    where + ": " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Turns chunks into the text of a JSONL source.
     *
     * @param chunks  the chunks, in the shape {@code rag.indexEmbed} returns them
     * @param options the header options, may be {@code null}
     * @return {@code {header, lines, text, count, dimension, model, format, bytes, warnings}}
     */
    public static Map<String, Object> indexJsonl(List<Map<String, Object>> chunks,
                                                 Map<String, Object> options) {
        String where = "rag.indexJsonl";
        Map<String, Object> opts = options == null ? Map.of() : options;
        try {
            VectorCodec.Format format = opts.get("format") == null
                    ? null : formatOption(opts, null, where);
            Integer count = opts.get("count") == null
                    ? null : intOption(opts, "count", -1, 1, 10_000_000, where);
            String model = stringOption(opts, "model");
            RAGJsonlWriter.Result result = RAGJsonlWriter.build(chunks,
                    new RAGJsonlWriter.Options(format, model, count,
                            RAGJsonlWriter.scalarMap(opts.get("metadata"),
                                    where + ": option 'metadata'")));

            Map<String, Object> map = new LinkedHashMap<>();
            map.put("header", result.header());
            map.put("lines", result.lines());
            map.put("text", result.text());
            map.put("count", result.count());
            map.put("dimension", result.dimension());
            map.put("model", result.model());
            map.put("format", result.format().name());
            map.put("bytes", result.text().getBytes(StandardCharsets.UTF_8).length);
            map.put("warnings", result.warnings());
            return map;
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Converts the document maps of a script into the indexing model, refusing unknown fields.
     *
     * @param docs  the documents
     * @param where the calling method, for the error messages
     * @return the documents
     * @throws IllegalArgumentException if a document is unusable
     */
    private static List<IndexDoc> toDocs(List<Map<String, Object>> docs, String where) {
        if (docs == null || docs.isEmpty()) {
            throw new IllegalArgumentException("'docs' must be a non-empty array of"
                    + " {referenceId, text, metadata}");
        }
        List<IndexDoc> parsed = new ArrayList<>(docs.size());
        for (int i = 0; i < docs.size(); i++) {
            Map<String, Object> doc = docs.get(i);
            String at = "docs[" + i + "]";
            if (doc == null) {
                throw new IllegalArgumentException(at + " must be an object");
            }
            for (String field : doc.keySet()) {
                if (!DOC_FIELDS.contains(field)) {
                    throw new IllegalArgumentException(at + ": unknown field '" + field
                            + "' - allowed: referenceId, text, metadata");
                }
            }
            Object referenceId = doc.get("referenceId");
            if (referenceId == null || String.valueOf(referenceId).isBlank()) {
                throw new IllegalArgumentException(at + ": field 'referenceId' is missing");
            }
            Object text = doc.get("text");
            if (text != null && !(text instanceof String)) {
                throw new IllegalArgumentException(at + ": field 'text' must be a string,"
                        + " but was " + text.getClass().getSimpleName());
            }
            parsed.add(new IndexDoc(String.valueOf(referenceId),
                    text == null ? "" : (String) text,
                    RAGJsonlWriter.scalarMap(doc.get("metadata"), at + ": metadata")));
        }
        return parsed;
    }

    /**
     * Builds the chunk options: the defaults of {@code mcp.rag.chunk.*}, overridden by the
     * options of the call.
     *
     * @param options the options of the call
     * @param where   the calling method, for the error messages
     * @return the validated options
     */
    private static ChunkOptions chunkOptions(Map<String, Object> options, String where) {
        ChunkOptions defaults;
        try {
            defaults = ChunkOptions.from(System::getProperty);
        } catch (IllegalArgumentException e) {
            // An invalid mcp.rag.chunk.* property is server configuration.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    where + ": " + e.getMessage(), e);
        }
        int maxChars = intOption(options, "maxChars", defaults.maxChars(), 1, 1_000_000, where);
        int overlap = intOption(options, "overlap", defaults.overlap(), 0, 1_000_000, where);
        int lookback = intOption(options, "lookback", defaults.lookback(), 0, 1_000_000, where);
        try {
            return new ChunkOptions(maxChars, overlap, lookback);
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Reads the {@code format} option strictly.
     *
     * @param options  the options
     * @param fallback the value used when the option is absent, may be {@code null}
     * @param where    the calling method, for the error message
     * @return the format
     */
    private static VectorCodec.Format formatOption(Map<String, Object> options,
                                                   VectorCodec.Format fallback, String where) {
        Object value = options.get("format");
        if (value == null) {
            return fallback;
        }
        try {
            return VectorCodec.Format.parse(String.valueOf(value), where + ": option 'format'");
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": " + e.getMessage(), e);
        }
    }

    /**
     * Chooses the vector format of an index run.
     * <p>
     * There is no fallback: a dimension that Q8_0 cannot store is reported as an error that
     * names the way out, whether the format was requested or is the default. A silent switch
     * to F32 would surprise exactly the caller who is watching the file size.
     * </p>
     *
     * @param requested the format the caller asked for, or {@code null} for the default
     * @param dimension the dimension of the embedded vectors
     * @return the format to write
     * @throws IllegalArgumentException if the dimension cannot be stored in the format
     */
    private static VectorCodec.Format chooseFormat(VectorCodec.Format requested, int dimension) {
        if (requested != null) {
            VectorCodec.validateDimension(dimension, requested, "option 'format'");
            return requested;
        }
        if (!VectorCodec.fitsFormat(dimension, DEFAULT_INDEX_FORMAT)) {
            throw new IllegalArgumentException("the model's vector dimension " + dimension
                    + " is not divisible by 256, so the default format "
                    + DEFAULT_INDEX_FORMAT.name() + " cannot store it - pass {format:'F32'}"
                    + " (the vectors are then about 4 times larger)");
        }
        return DEFAULT_INDEX_FORMAT;
    }

    /**
     * Searches the registered sources.
     *
     * @param query   the query text
     * @param options the options ({@code topic}, {@code source}, {@code n},
     *                {@code maxPerSource}, {@code minScore}, {@code maxChars},
     *                {@code withText}); plain Java values, may be {@code null}
     * @return {@code {hits, counts, warnings}}
     */
    public static Map<String, Object> search(String query, Map<String, Object> options) {
        if (query == null || query.isBlank()) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "rag.search: query must not be empty");
        }
        Map<String, Object> opts = options != null ? options : Map.of();
        RagLimits limits = RagLimits.current();

        int n = intOption(opts, "n", DEFAULT_HITS, 1, limits.maxHits(), "rag.search");
        int maxPerSource = intOption(opts, "maxPerSource", 0, 0, limits.maxHits(), "rag.search");
        int maxChars = intOption(opts, "maxChars", limits.maxCharsPerHit(), 1, 1000000,
                "rag.search");
        double minScore = doubleOption(opts, "minScore", Double.NEGATIVE_INFINITY);
        boolean withText = booleanOption(opts, "withText", true, "rag.search");
        RAGScope scope = new RAGScope(stringOption(opts, "topic"), stringOption(opts, "source"));

        RAGOptions searchOptions = new RAGOptions(n, maxPerSource, minScore, maxChars, withText);

        try {
            EmbeddingDb db = RAGRegistry.get().db();
            RAGResult result = db.search(query, scope, searchOptions);
            return toMap(result);
        } catch (RagEmbeddingException e) {
            throw new JsUserRuntimeException(JsErrorCode.NETWORK_ERROR,
                    "rag.search: " + e.getMessage(), e);
        } catch (RagScopeException e) {
            throw new JsUserRuntimeException(JsErrorCode.NOT_FOUND,
                    "rag.search: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "rag.search: " + e.getMessage(), e);
        } catch (IllegalStateException e) {
            // The source or the model contradicts itself (a model without a name, a vector
            // that does not fit) - the caller cannot fix that.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    "rag.search: " + e.getMessage(), e);
        } catch (IOException e) {
            // A registered corpus cannot be read: server data, not a caller argument.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    "rag.search: " + describeIoFailure(e), e);
        }
    }

    /**
     * Converts a search result into the JavaScript shape.
     *
     * @param result the result
     * @return the map
     */
    private static Map<String, Object> toMap(RAGResult result) {
        List<Object> hits = new ArrayList<>(result.hits().size());
        for (RAGHit hit : result.hits()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("provider", hit.provider());
            map.put("referenceId", hit.referenceId());
            map.put("title", hit.title());
            map.put("source", hit.source());
            map.put("score", Math.round(hit.score() * 10000.0) / 10000.0);
            map.put("startOffset", hit.startOffset());
            map.put("endOffset", hit.endOffset());
            map.put("numberTokens", hit.numberTokens());
            map.put("textStatus", hit.textStatus().name());
            map.put("text", hit.text());
            map.put("metadata", new LinkedHashMap<>(hit.metadata()));
            hits.add(map);
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("providersSearched", result.providersSearched());
        counts.put("chunksScanned", result.chunksScanned());
        counts.put("hits", hits.size());

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("hits", hits);
        map.put("model", result.model());
        map.put("elapsedMillis", result.elapsedMillis());
        map.put("counts", counts);
        map.put("warnings", JsFileSystem.hideBasePaths(result.warnings()));
        return map;
    }

    /**
     * Searches the chunk <em>texts</em> of the registered sources - the lexical counterpart
     * of {@link #search(String, Map)}.
     *
     * @param matcher the pattern, supplied by the bridge (a JavaScript {@code RegExp})
     * @param options the options ({@code topic}, {@code source}, {@code n},
     *                {@code snippetChars}, {@code withText}); plain Java values, may be
     *                {@code null}
     * @return {@code {hits, counts, truncated, elapsedMillis, warnings}}
     */
    public static Map<String, Object> find(RagTextSearch.TextMatcher matcher,
                                           Map<String, Object> options) {
        if (matcher == null) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "rag.find: a pattern is required (a string or a RegExp)");
        }
        Map<String, Object> opts = options != null ? options : Map.of();
        RagLimits limits = RagLimits.current();

        int n = intOption(opts, "n", DEFAULT_HITS, 1, limits.maxHits(), "rag.find");
        int snippetChars = intOption(opts, "snippetChars", DEFAULT_SNIPPET_CHARS, 0, 10000,
                "rag.find");
        boolean withText = booleanOption(opts, "withText", false, "rag.find");
        RAGScope scope = new RAGScope(stringOption(opts, "topic"), stringOption(opts, "source"));

        try {
            RagTextSearch.Result result = RagTextSearch.find(RAGRegistry.get().providers(), scope,
                    matcher, new RagTextSearch.Options(n, snippetChars, withText));
            return toMap(result, withText);
        } catch (RagScopeException e) {
            throw new JsUserRuntimeException(JsErrorCode.NOT_FOUND,
                    "rag.find: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "rag.find: " + e.getMessage(), e);
        } catch (IllegalStateException e) {
            // The pattern matcher or a source contradicts the contract - not an argument the
            // caller could correct.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    "rag.find: " + e.getMessage(), e);
        } catch (IOException e) {
            // A registered corpus cannot be read: server data, not a caller argument.
            throw new JsUserRuntimeException(JsErrorCode.SERVER_ERROR,
                    "rag.find: " + describeIoFailure(e), e);
        }
    }

    /**
     * Converts a lexical search result into the JavaScript shape. The hit is shaped like a
     * {@code rag.search()} hit, so a caller can treat both alike: it carries the provenance
     * of the chunk plus the first match and a snippet instead of a score.
     *
     * @param result   the result
     * @param withText whether the chunk text was requested
     * @return the map
     */
    private static Map<String, Object> toMap(RagTextSearch.Result result, boolean withText) {
        List<Object> hits = new ArrayList<>(result.hits().size());
        for (RagTextSearch.Hit hit : result.hits()) {
            EmbeddingChunk chunk = hit.chunk();
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("provider", hit.providerName());
            map.put("referenceId", chunk.referenceId());
            map.put("title", chunk.metadata().getOrDefault(EmbeddingChunk.META_TITLE, ""));
            map.put("source", chunk.metadata().getOrDefault(EmbeddingChunk.META_SOURCE, ""));
            map.put("startOffset", chunk.offsetStart());
            map.put("endOffset", chunk.offsetEnd());
            map.put("numberTokens", chunk.numberTokens());
            map.put("matches", hit.matches());
            map.put("matchStart", hit.matchStart());
            map.put("matchEnd", hit.matchEnd());
            map.put("snippet", hit.snippet());
            if (withText) {
                map.put("text", chunk.text());
            }
            map.put("metadata", new LinkedHashMap<>(chunk.metadata()));
            hits.add(map);
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("providersSearched", result.providersSearched());
        counts.put("chunksScanned", result.chunksScanned());
        counts.put("chunksWithoutText", result.chunksWithoutText());
        counts.put("hits", hits.size());

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("hits", hits);
        map.put("counts", counts);
        map.put("elapsedMillis", result.elapsedMillis());
        map.put("truncated", result.truncated());
        map.put("warnings", JsFileSystem.hideBasePaths(result.warnings()));
        return map;
    }

    /**
     * Describes an I/O failure of a source so that the message says what happened.
     * <p>
     * {@link NoSuchFileException} carries nothing but the path as its message, so a caller
     * would read "rag.find: /path/corpus.jsonl" and learn nothing about the reason.
     * </p>
     *
     * @param e the failure of a source
     * @return the message for the user
     */
    /**
     * Renders a path-valued text of this module for a result or a message: relative to the
     * project base directory (no absolute path in a tool result, see
     * {@link org.rogmann.mcp2sdk.WorkProject}), abbreviated when it is implausibly long.
     * <p>
     * A text that is no path at all (a metadata value like {@code "de"}) is returned as it is;
     * a path outside the project base can only be expressed relative to it ({@code ../…}).
     * </p>
     *
     * @param path the path, or a text that may be one
     * @return the relative path for the message
     */
    private static String messagePath(String path) {
        if (path == null || path.isBlank()) {
            return "(unknown)";
        }
        try {
            return JsFileSystem.toRelativeForMessage(Path.of(path));
        } catch (RuntimeException e) {
            // Not a resolvable path: keep the text, but never the absolute base directory.
            return JsFileSystem.hideBasePath(path);
        }
    }

    private static String describeIoFailure(IOException e) {
        if (e instanceof NoSuchFileException) {
            return "the corpus file '" + messagePath(e.getMessage()) + "' does not exist";
        }
        if (e instanceof AccessDeniedException) {
            return "the corpus file '" + messagePath(e.getMessage())
                    + "' cannot be read (access denied)";
        }
        String message = e.getMessage();
        // Any other source failure: keep its text, but never the absolute base directory.
        return JsFileSystem.hideBasePath(
                (message == null || message.isBlank()) ? e.getClass().getSimpleName() : message);
    }

    /**
     * Reads an integer option with a range check.
     *
     * @param options the options
     * @param key     the key
     * @param fallback the default
     * @param min     the smallest accepted value
     * @param max     the largest accepted value
     * @param where   the calling method, for the error message
     * @return the value
     */
    private static int intOption(Map<String, Object> options, String key, int fallback,
                                 int min, int max, String where) {
        Object value = options.get(key);
        if (value == null) {
            return fallback;
        }
        int parsed;
        if (value instanceof Number number) {
            parsed = number.intValue();
        } else {
            try {
                parsed = Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException e) {
                throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                        where + ": option '" + key + "' must be a number, got: '" + value + "'");
            }
        }
        if (parsed < min || parsed > max) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    where + ": option '" + key + "' must be between " + min + " and " + max
                            + ", got: " + parsed);
        }
        return parsed;
    }

    /**
     * Reads a double option.
     *
     * @param options  the options
     * @param key      the key
     * @param fallback the default
     * @return the value
     */
    private static double doubleOption(Map<String, Object> options, String key, double fallback) {
        Object value = options.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "rag.search: option '" + key + "' must be a number, got: '" + value + "'");
        }
    }

    /**
     * Reads a boolean option.
     *
     * @param options  the options
     * @param key      the key
     * @param fallback the default
     * @param where    the calling method, for the error message
     * @return the value
     */
    private static boolean booleanOption(Map<String, Object> options, String key, boolean fallback,
                                         String where) {
        Object value = options.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text)) {
            return false;
        }
        throw new JsUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                where + ": option '" + key + "' must be true or false, got: '" + value + "'");
    }

    /**
     * Reads a string option.
     *
     * @param options the options
     * @param key     the key
     * @return the value, or {@code null}
     */
    private static String stringOption(Map<String, Object> options, String key) {
        Object value = options.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
