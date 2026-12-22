package org.rogmann.mcp2sdk.rag;

import java.io.File;
import java.io.IOException;
import java.io.Serial;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Client for managing text embeddings with support for F32 and Q8_0 quantization formats.
 *
 * <p>This client provides methods to compute embeddings for text files via an OpenAI-compatible
 * embedding API, store them in a CSV-based database, and perform similarity searches against
 * the stored embeddings. Embeddings can be stored either as full-precision 32-bit floats (F32)
 * or in the Q8_0 quantized format (8-bit with block-wise float16 scale factors).
 *
 * <p>The CSV format is owned by {@link CsvEmbeddingStore} (reading and writing go through
 * the same code); this class keeps the legacy CLI methods {@code load}/{@code save} on top of
 * it. The search of this project is {@link EmbeddingDb} - there is no second one here.</p>
 *
 * <p>The CSV database format uses the following columns:
 * <ul>
 *   <li><b>Key</b> - unique identifier for the entry (e.g. file path)</li>
 *   <li><b>modTs</b> - last modification timestamp of the source file</li>
 *   <li><b>size</b> - file size in bytes</li>
 *   <li><b>promptTokens</b> - total prompt tokens used for all chunks</li>
 *   <li><b>totalTokens</b> - total tokens (prompt + completion) for all chunks</li>
 *   <li><b>Format</b> - storage format: {@code "F32"} or {@code "Q8_0"}</li>
 *   <li><b>numEmbeddings</b> - number of embedding vectors</li>
 *   <li><b>Intervals and Embeddings</b> - for each embedding: start offset, end offset, and Base64-encoded vector data</li>
 * </ul>
 *
 * <p>For F32 format, the vector data is stored as Base64-encoded raw 32-bit floats (4 bytes per element).
 * For Q8_0 format, the vector data is stored as Base64-encoded Q8_0 quantized blocks using
 * {@link Q8_0Vector}.
 *
 * <p>Text files larger than the configured chunk size are automatically split into overlapping
 * chunks using a sliding window approach. Each chunk is embedded separately, and all resulting
 * vectors are stored along with their character offset intervals.
 *
 * <p>A request may carry more than one text ({@link #computeEmbeddings(List, int)}, the batch
 * form, OpenAI-compatible {@code input: [...]}). An index run is the caller that uses it: a
 * chunk costs one vector, and a page-long chunk per request is what makes a corpus of a few
 * thousand chunks slow. The order of a batch answer is taken from its {@code index} fields and
 * never from its position; an endpoint that cannot be ordered that way is answered one input at
 * a time from then on, with a warning instead of a silently shifted index.</p>
 */
public class EmbeddingClient implements EmbeddingModel {

    /** Logger instance. */
    private static final Logger LOG = LoggerFactory.getLogger(EmbeddingClient.class);

    /** Map of keys to embedding entries, preserving insertion order. */
    private final Map<String, CsvEmbeddingStore.Entry> entries = new LinkedHashMap<>();

    /** URL of the OpenAI-compatible embedding API endpoint. */
    private final String url;

    /** Model name to use for embedding computation. */
    private final String model;

    /** Optional bearer token sent to the endpoint ({@code null}: a placeholder is sent). */
    private final String apiKey;

    /** Connect and read timeout of the embedding calls. */
    private final Duration requestTimeout;

    /** Shared HTTP client for API calls. */
    private final HttpClient httpClient;

    /**
     * The chunking parameters - the only place they live (see {@link ChunkOptions}); the
     * chunker itself is {@link TextChunker}, so indexing has no second implementation.
     */
    private ChunkOptions chunkOptions = ChunkOptions.defaults();

    /**
     * Largest accepted input of one embedding call that does not pass its own limit;
     * {@code Integer.MAX_VALUE} means "no guard of its own". The query path sets it to
     * {@code mcp.rag.maxQueryChars}. The indexing path does not use it: a chunk is bounded by
     * its own size, so {@link #computeChunks} and {@link RagIndexer} pass
     * {@code mcp.rag.chunk.maxChars} to {@link #computeEmbedding(String, int)} - a too long
     * input is refused, never truncated silently.
     */
    private int maxInputChars = Integer.MAX_VALUE;

    /**
     * Whether the endpoint still may be asked for more than one input per request. It starts
     * as {@code true} and is cleared for good once the endpoint answered a batch in a shape
     * that cannot be ordered (a missing or duplicated {@code index}, a wrong number of
     * vectors) or refused the array form itself - a batch whose order cannot be verified
     * would shift every offset of an index, so one input per request is the safe answer.
     * Cleared under {@link AtomicBoolean} because an index run and a search may share one
     * client.
     */
    private final AtomicBoolean batchUsable = new AtomicBoolean(true);

    /** JSON mapper for the request body and the response of the embedding endpoint. */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /**
     * Constructs a new EmbeddingClient with the specified API endpoint and model.
     *
     * @param url   the URL of the OpenAI-compatible embedding API (e.g. {@code http://localhost:8080/v1/embeddings})
     * @param model the model name to use for embedding computation (e.g. {@code "nomic-embed-text-v1.5"})
     */
    public EmbeddingClient(String url, String model) {
        this(url, model, null, Duration.ofSeconds(20));
    }

    /**
     * Constructs a client with an explicit API key and timeout.
     *
     * @param url            the URL of the OpenAI-compatible embedding API
     * @param model          the model name
     * @param apiKey         the bearer token, or {@code null}
     * @param requestTimeout connect and read timeout of the calls
     */
    public EmbeddingClient(String url, String model, String apiKey, Duration requestTimeout) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("EmbeddingClient: url must not be null or blank");
        }
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("EmbeddingClient: model must not be null or blank");
        }
        this.url = url.trim();
        this.model = model.trim();
        this.apiKey = (apiKey == null || apiKey.isBlank()) ? null : apiKey.trim();
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(20);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.requestTimeout)
                .build();
    }

    // ---- Configuration ----

    /**
     * Sets the chunking parameters (the one place they live, see {@link ChunkOptions}).
     *
     * @param options the validated chunk options
     */
    public void setChunkOptions(ChunkOptions options) {
        if (options == null) {
            throw new IllegalArgumentException("setChunkOptions: options must not be null");
        }
        this.chunkOptions = options;
    }

    /**
     * Returns the chunking parameters of this client.
     *
     * @return the options
     */
    public ChunkOptions chunkOptions() {
        return chunkOptions;
    }

    /**
     * Sets the largest accepted input of one embedding call.
     *
     * @param maxInputChars the limit in characters, {@code Integer.MAX_VALUE} for none
     */
    public void setMaxInputChars(int maxInputChars) {
        if (maxInputChars <= 0) {
            throw new IllegalArgumentException(
                    "maxInputChars must be positive, got: " + maxInputChars);
        }
        this.maxInputChars = maxInputChars;
    }

    // ---- Public API ----

    /**
     * Loads embedding entries from a CSV file.
     *
     * <p>Existing entries in this client are replaced with the data from the file.
     * If the file does not exist, this method returns without loading anything.
     * The format itself lives in {@link CsvEmbeddingStore}, which is strict: a malformed
     * line aborts with file and line number instead of being skipped.
     *
     * @param embedCsv the CSV file containing embedding data
     * @throws IOException if an I/O error occurs while reading the file, or a line is malformed
     */
    public void load(File embedCsv) throws IOException {
        if (!embedCsv.exists()) {
            LOG.info("Embedding CSV file does not exist, skipping load: {}", embedCsv.getAbsolutePath());
            return;
        }

        entries.clear();
        // The format lives in CsvEmbeddingStore - one code path for reading and writing,
        // strict on a malformed line (file and line number) instead of skipping it.
        for (CsvEmbeddingStore.Entry entry : CsvEmbeddingStore.read(embedCsv.toPath())) {
            entries.put(entry.key(), entry);
        }
        LOG.info("Loaded {} embedding entries from CSV file: {}", entries.size(),
                embedCsv.getAbsolutePath());
    }

    /**
     * Saves all embedding entries to a CSV file.
     *
     * <p>If {@code useQ8} is {@code true}, embeddings are stored in the Q8_0 quantized format;
     * otherwise, they are stored as full-precision 32-bit floats (F32).
     *
     * @param embedCsv the CSV file to write to
     * @param useQ8    {@code true} to use Q8_0 quantization, {@code false} to use F32
     * @throws IOException if an I/O error occurs while writing the file
     */
    public void save(File embedCsv, boolean useQ8) throws IOException {
        VectorCodec.Format format = useQ8 ? VectorCodec.Format.Q8_0 : VectorCodec.Format.F32;
        CsvEmbeddingStore.write(embedCsv.toPath(), entries.values(), format);
        LOG.info("Saved {} embedding entries to CSV file (format={}): {}",
                entries.size(), format, embedCsv.getAbsolutePath());
    }

    /**
     * Computes embedding vectors for the content of the given file and adds them to the database.
     *
     * <p>The file content is read as UTF-8 text. If the file is larger than the configured chunk size,
     * it is split into overlapping chunks using a sliding window approach. Each chunk is sent to the
     * embedding API separately.
     *
     * <p>If an entry with the same key already exists and its modification timestamp and file size
     * match, the existing entry is kept unchanged.
     *
     * @param key  the index key to use for this entry in the embedding database
     * @param data the file whose content should be embedded
     * @throws IOException if an I/O error occurs while reading the file or calling the API
     */
    public void addFile(String key, File data) throws IOException {
        if (!data.exists()) {
            LOG.warn("File does not exist, skipping: {}", data.getAbsolutePath());
            return;
        }

        long modTs = data.lastModified();
        long size = data.length();

        // Check if an up-to-date entry already exists.
        CsvEmbeddingStore.Entry existing = entries.get(key);
        if (existing != null && existing.modTs() == modTs && existing.size() == size) {
            LOG.info("Entry '{}' is up to date (modTs={}, size={}), skipping.", key, modTs, size);
            return;
        }

        LOG.info("Computing embeddings for file '{}' (key={})...", data.getAbsolutePath(), key);
        String content = Files.readString(data.toPath(), StandardCharsets.UTF_8);

        List<float[]> embeddings = new ArrayList<>();
        List<int[]> intervals = new ArrayList<>();
        int promptTokensSum = 0;
        int totalTokensSum = 0;

        for (TextChunker.Span span : chunker().split(content)) {
            EmbeddingResult emb = computeEmbedding(span.text(content));
            embeddings.add(emb.embedding());
            intervals.add(new int[]{span.start(), span.end()});
            promptTokensSum += emb.promptTokens();
            totalTokensSum += emb.totalTokens();
        }

        CsvEmbeddingStore.Entry newEntry = new CsvEmbeddingStore.Entry(key, modTs, size,
                promptTokensSum, totalTokensSum, List.copyOf(embeddings), List.copyOf(intervals));
        entries.put(key, newEntry);

        LOG.info("Added entry '{}': {} chunks, {} prompt tokens, {} total tokens, vector size={}",
                key, embeddings.size(), promptTokensSum, totalTokensSum,
                embeddings.isEmpty() ? 0 : embeddings.get(0).length);
    }

    /**
     * Splits a text with this client's {@link ChunkOptions} and embeds every chunk - the
     * per-document path of the CLI.
     * <p>
     * Each chunk gets the real character offsets of its span (UTF-16 code units of the
     * decoded text) and the token count of its own embedding call, so that a hit can be
     * resolved and budgeted later. The chunking itself is {@link TextChunker}: a caller must
     * not split on its own, or two indexes of the same text would disagree.
     * </p>
     * <p>
     * The calls are one text per request; a run over a whole corpus uses {@link RagIndexer},
     * which splits many documents and embeds their spans in blocks
     * ({@link #computeEmbeddings(List, int)}).
     * </p>
     *
     * @param id   the reference id of the text (e.g. the file path); carried by all chunks
     * @param text the text to split and embed
     * @return the chunks in reading order
     * @throws IOException if an embedding call fails
     */
    public List<EmbeddingChunk> computeChunks(String id, String text) throws IOException {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("computeChunks: id must not be null or blank");
        }
        String content = text == null ? "" : text;
        List<EmbeddingChunk> chunks = new ArrayList<>();
        for (TextChunker.Span span : chunker().split(content)) {
            EmbeddingResult emb = computeEmbedding(span.text(content), chunkOptions.maxChars());
            chunks.add(new EmbeddingChunk(id, span.start(), span.end(), emb.promptTokens(), model,
                    emb.embedding(), null, Map.of()));
        }
        return List.copyOf(chunks);
    }

    /**
     * Returns a chunker for the current options.
     *
     * @return a chunker (cheap; it only holds the options)
     */
    private TextChunker chunker() {
        return new TextChunker(chunkOptions);
    }

    // ---- Internal helpers ----

    /**
     * Returns the model this client embeds with.
     *
     * @return the model name
     */
    @Override
    public String model() {
        return model;
    }

    @Override
    public EmbeddingChunk computeEmbedding(String id, String text) throws IOException {
        String chunkId = (id == null || id.isBlank()) ? "embedding" : id;
        String content = text == null ? "" : text;
        EmbeddingResult result = computeEmbedding(content);
        return new EmbeddingChunk(chunkId, 0, content.length(), result.promptTokens(), model,
                result.embedding(), null, Map.of());
    }

    /**
     * Computes the embedding of a text chunk with the input limit of the indexing path.
     * <p>
     * The limit is the caller's: {@code mcp.rag.chunk.maxChars} for an index run, not
     * {@code mcp.rag.maxQueryChars} - otherwise a chunk larger than the query limit would be
     * refused with a message naming the wrong property.
     * </p>
     *
     * @param id            identifier of the text, carried into the chunk
     * @param text          the text to embed
     * @param maxInputChars largest accepted input in characters
     * @return the chunk with the vector, the model name and the prompt token count
     * @throws IOException if an I/O error occurs during the API call
     */
    @Override
    public EmbeddingChunk computeEmbedding(String id, String text, int maxInputChars)
            throws IOException {
        String chunkId = (id == null || id.isBlank()) ? "embedding" : id;
        String content = text == null ? "" : text;
        EmbeddingResult result = computeEmbedding(content, maxInputChars);
        return new EmbeddingChunk(chunkId, 0, content.length(), result.promptTokens(), model,
                result.embedding(), null, Map.of());
    }

    /**
     * Computes an embedding vector for the given text by calling the OpenAI-compatible API.
     * <p>
     * This is the method the indexing path ({@code addFile}, the CLI's stdin mode) uses when
     * it needs both token counts of the call. The request body and the response are handled
     * with Jackson: a text containing quotes, control characters or a newline is escaped by
     * the mapper, and a response with a nested structure ({@code data[0].embedding}) is
     * parsed instead of matched by a regular expression.
     * </p>
     *
     * @param text the input text to embed
     * @return the embedding result containing token counts and the vector
     * @throws IOException if an I/O error occurs during the API call
     */
    public EmbeddingResult computeEmbedding(String text) throws IOException {
        return computeEmbedding(text, maxInputChars);
    }

    /**
     * Computes an embedding vector for the given text with an explicit input limit.
     * <p>
     * The limit is a parameter because it belongs to the call: the query path passes
     * {@code mcp.rag.maxQueryChars}, an index run passes its chunk size
     * ({@link ChunkOptions#maxChars()}). The client keeps no second state for it, so two
     * callers with different limits cannot interfere.
     * </p>
     *
     * @param text          the input text to embed
     * @param maxInputChars largest accepted input in characters, must be positive
     * @return the embedding result containing token counts and the vector
     * @throws IOException if an I/O error occurs during the API call
     * @throws IllegalArgumentException if the text is longer than {@code maxInputChars}
     */
    public EmbeddingResult computeEmbedding(String text, int maxInputChars) throws IOException {
        String content = checkInput(text, maxInputChars);
        ObjectNode requestBody = MAPPER.createObjectNode();
        requestBody.put("input", content);
        requestBody.put("model", model);
        requestBody.put("encoding_format", "float");

        EmbeddingResult result = parseResponse(post(requestBody));

        LOG.debug("Computed embedding: promptTokens={}, totalTokens={}, vectorSize={}",
                result.promptTokens(), result.totalTokens(), result.embedding().length);

        return result;
    }

    /**
     * Computes the embeddings of a block of texts in one request - the batch form of
     * {@link #computeEmbedding(String, String, int)}.
     * <p>
     * The request carries {@code input: [...]}, and the answer is ordered by the
     * {@code index} field of every entry, not by its position: a batch whose order is only
     * the order of the response would shift the offsets of an index without any error
     * showing up. What cannot be ordered is therefore not used:
     * </p>
     * <ul>
     *   <li>a wrong number of vectors, a missing or duplicated {@code index} → a warning and
     *       the texts are sent one per request from now on (the client remembers it),</li>
     *   <li>a client error of the endpoint (HTTP 400/413/422 - the array form may be what it
     *       refuses) → the block is sent one per request; if that works, the client stops
     *       batching.</li>
     * </ul>
     * <p>
     * The token count of a chunk is the endpoint's per-item {@code usage} when it reports
     * one; otherwise the prompt tokens of the whole request are apportioned by text length,
     * so the counts of one batch add up to what the endpoint billed. Both are an estimate of
     * a chunk's context budget - the endpoint is the only one who can count tokens.
     * </p>
     *
     * @param inputs        the texts, at least one
     * @param maxInputChars largest accepted input in characters
     * @return one chunk per input, in input order, plus the findings about the endpoint
     * @throws IOException if the endpoint cannot be reached or answers with an error
     */
    @Override
    public Batch computeEmbeddings(List<TextInput> inputs, int maxInputChars) throws IOException {
        if (inputs == null || inputs.isEmpty()) {
            throw new IllegalArgumentException("computeEmbeddings: inputs must not be empty");
        }
        for (TextInput input : inputs) {
            checkInput(input.text(), maxInputChars);
        }
        if (inputs.size() == 1 || !batchUsable.get()) {
            // One text needs no batch, and an endpoint that could not be ordered is asked
            // one input at a time for the rest of its life.
            return new Batch(callOneByOne(inputs, maxInputChars), List.of());
        }

        ObjectNode requestBody = MAPPER.createObjectNode();
        ArrayNode array = requestBody.putArray("input");
        for (TextInput input : inputs) {
            array.add(input.text());
        }
        requestBody.put("model", model);
        requestBody.put("encoding_format", "float");

        try {
            return parseBatchResponse(post(requestBody), inputs);
        } catch (BatchShapeException e) {
            batchUsable.set(false);
            return new Batch(callOneByOne(inputs, maxInputChars),
                    List.of(batchUnusable(inputs.size(), e.getMessage())));
        } catch (HttpStatusException e) {
            if (!e.isRetryableAsSingle()) {
                throw e;
            }
            // The endpoint may refuse the array form itself. One input per request settles
            // it: if that works, the batch is what it did not want.
            List<EmbeddingChunk> chunks = callOneByOne(inputs, maxInputChars);
            batchUsable.set(false);
            return new Batch(chunks, List.of(batchUnusable(inputs.size(), e.getMessage())));
        }
    }

    /**
     * Builds the warning of a batch that could not be used.
     *
     * @param size   the number of inputs of the rejected batch
     * @param reason what was wrong with the answer
     * @return the warning text
     */
    private static String batchUnusable(int size, String reason) {
        String warning = "the embedding endpoint does not answer a batch of " + size
                + " inputs usable (" + reason + ") - this client sends one input per request"
                + " from now on, which is correct but slow (see mcp.rag.embedding.batchSize)";
        LOG.warn(warning);
        return warning;
    }

    /**
     * Embeds every input with its own request.
     *
     * @param inputs        the texts
     * @param maxInputChars largest accepted input in characters
     * @return one chunk per input, in input order
     * @throws IOException if a call fails; the message names the input's id
     */
    private List<EmbeddingChunk> callOneByOne(List<TextInput> inputs, int maxInputChars)
            throws IOException {
        List<EmbeddingChunk> chunks = new ArrayList<>(inputs.size());
        for (TextInput input : inputs) {
            try {
                chunks.add(computeEmbedding(input.id(), input.text(), maxInputChars));
            } catch (IOException e) {
                throw new IOException("embedding of '" + input.id() + "' failed: "
                        + e.getMessage(), e);
            }
        }
        return chunks;
    }

    /**
     * Sends one request to the endpoint.
     * <p>
     * The request body is written with Jackson (a text with quotes, control characters or a
     * newline is escaped by the mapper) and the answer is returned as it came - the caller
     * parses it.
     * </p>
     *
     * @param requestBody the JSON body
     * @return the response body of an HTTP 200 answer
     * @throws HttpStatusException if the endpoint answers with another status
     * @throws IOException         if the call itself fails
     */
    private String post(ObjectNode requestBody) throws IOException {
        String jsonBody = MAPPER.writeValueAsString(requestBody);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + (apiKey != null ? apiKey : "no-key"))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                LOG.error("Embedding API returned HTTP {}: {}", response.statusCode(),
                        response.body());
                throw new HttpStatusException(response.statusCode(),
                        "Failed to compute embedding: HTTP " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Embedding API call was interrupted", e);
        }
    }

    /**
     * Validates one input against the limit of the call.
     *
     * @param text          the text, {@code null} is read as empty
     * @param maxInputChars largest accepted input in characters, must be positive
     * @return the text as it will be sent
     * @throws IllegalArgumentException if the limit is not positive or the text is too long
     */
    private static String checkInput(String text, int maxInputChars) {
        if (maxInputChars <= 0) {
            throw new IllegalArgumentException(
                    "maxInputChars must be positive, got: " + maxInputChars);
        }
        String content = text == null ? "" : text;
        if (content.length() > maxInputChars) {
            // No silent truncation: a cut text would be embedded as if it were complete.
            throw new IllegalArgumentException("embedding input has " + content.length()
                    + " characters, the limit is " + maxInputChars
                    + " (see mcp.rag.maxQueryChars for a query, mcp.rag.chunk.maxChars for"
                    + " an index run)");
        }
        return content;
    }

    /**
     * Parses the response of an OpenAI-compatible embedding endpoint.
     *
     * @param body the JSON response
     * @return the embedding result
     * @throws IOException if the response carries no usable embedding
     */
    private static EmbeddingResult parseResponse(String body) throws IOException {
        JsonNode root = parseTree(body);
        JsonNode data = root.path("data");
        if (!data.isArray() || data.size() == 0) {
            throw new IOException("Embedding API response has no 'data' array");
        }
        float[] embedding = parseEmbedding(data.get(0), "data[0]");
        JsonNode usage = root.path("usage");
        return new EmbeddingResult(usage.path("prompt_tokens").asInt(0),
                usage.path("total_tokens").asInt(0), embedding);
    }

    /**
     * Parses a batch response and pairs the vectors with the inputs.
     * <p>
     * The pairing follows {@code data[].index}: the response order is not trusted, and an
     * answer that cannot be ordered raises {@link BatchShapeException} instead of producing
     * chunks with the wrong text.
     * </p>
     *
     * @param body   the JSON response
     * @param inputs the inputs of the request, in request order
     * @return one chunk per input, in input order, plus the warnings about the token usage
     * @throws IOException if the response is not a usable batch
     */
    private Batch parseBatchResponse(String body, List<TextInput> inputs) throws IOException {
        JsonNode root = parseTree(body);
        JsonNode data = root.path("data");
        int expected = inputs.size();
        if (!data.isArray() || data.size() != expected) {
            throw new BatchShapeException("the answer carries "
                    + (data.isArray() ? data.size() : 0) + " vector(s) for " + expected
                    + " input(s)");
        }
        float[][] vectors = new float[expected][];
        int[] itemTokens = new int[expected];
        boolean perItemUsage = true;
        for (int i = 0; i < expected; i++) {
            JsonNode entry = data.get(i);
            JsonNode indexNode = entry.path("index");
            if (!indexNode.isNumber()) {
                throw new BatchShapeException("data[" + i + "] carries no 'index' - the order"
                        + " of a batch cannot be verified without it");
            }
            int index = indexNode.asInt();
            if (index < 0 || index >= expected) {
                throw new BatchShapeException("data[" + i + "] names index " + index
                        + ", expected 0.." + (expected - 1));
            }
            if (vectors[index] != null) {
                throw new BatchShapeException("index " + index + " appears twice");
            }
            vectors[index] = parseEmbedding(entry, "data[" + i + "]");
            JsonNode itemUsage = entry.path("usage").path("prompt_tokens");
            if (itemUsage.isNumber()) {
                itemTokens[index] = itemUsage.asInt();
            } else {
                perItemUsage = false;
            }
        }

        int[] tokens;
        List<String> warnings = new ArrayList<>();
        if (perItemUsage) {
            int sum = 0;
            for (int token : itemTokens) {
                sum += token;
            }
            int billed = root.path("usage").path("prompt_tokens").asInt(0);
            if (billed > 0 && sum != billed) {
                warnings.add("the embedding endpoint billed " + billed + " prompt token(s) for the"
                        + " batch but reported " + sum + " for its items - the chunk token counts"
                        + " follow the items");
            }
            tokens = itemTokens;
        } else {
            tokens = apportion(root.path("usage").path("prompt_tokens").asInt(0), inputs);
        }

        List<EmbeddingChunk> chunks = new ArrayList<>(expected);
        for (int i = 0; i < expected; i++) {
            TextInput input = inputs.get(i);
            chunks.add(new EmbeddingChunk(input.id(), 0, input.text().length(), tokens[i], model,
                    vectors[i], null, Map.of()));
        }
        return new Batch(chunks, warnings);
    }

    /**
     * Splits a token total over the inputs by their length.
     * <p>
     * The endpoint bills one total for the request; the chunk needs a number per text. The
     * shares are apportioned by character count and the remainder goes to the last input, so
     * the counts of one batch add up to the reported total exactly.
     * </p>
     *
     * @param totalTokens the prompt tokens of the request, {@code 0} if the endpoint says nothing
     * @param inputs      the inputs of the request
     * @return one token count per input
     */
    private static int[] apportion(int totalTokens, List<TextInput> inputs) {
        int[] share = new int[inputs.size()];
        long lengths = 0;
        for (TextInput input : inputs) {
            lengths += input.text().length();
        }
        if (totalTokens <= 0 || lengths == 0) {
            return share;
        }
        int assigned = 0;
        for (int i = 0; i < share.length - 1; i++) {
            share[i] = (int) (totalTokens * (long) inputs.get(i).text().length() / lengths);
            assigned += share[i];
        }
        share[share.length - 1] = totalTokens - assigned;
        return share;
    }

    /**
     * Reads the {@code embedding} array of one response entry.
     *
     * @param entry the entry ({@code data[i]})
     * @param where the position for the error message
     * @return the vector
     * @throws IOException if the entry carries no numeric vector
     */
    private static float[] parseEmbedding(JsonNode entry, String where) throws IOException {
        JsonNode vectorNode = entry.path("embedding");
        if (!vectorNode.isArray() || vectorNode.isEmpty()) {
            throw new IOException("Embedding API response has no 'embedding' array in " + where);
        }
        float[] embedding = new float[vectorNode.size()];
        for (int i = 0; i < embedding.length; i++) {
            JsonNode value = vectorNode.get(i);
            if (!value.isNumber()) {
                throw new IOException("Embedding API response has a non-numeric value at index "
                        + i + " in " + where);
            }
            embedding[i] = (float) value.asDouble();
        }
        return embedding;
    }

    /**
     * Parses a JSON response body.
     *
     * @param body the body
     * @return the tree
     * @throws IOException if the body is not JSON
     */
    private static JsonNode parseTree(String body) throws IOException {
        try {
            return MAPPER.readTree(body);
        } catch (RuntimeException e) {
            throw new IOException("Embedding API answered with invalid JSON: " + e.getMessage(), e);
        }
    }

    // ---- Inner types ----

    /**
     * Signals that the endpoint answered a batch in a shape that cannot be ordered - a wrong
     * number of vectors, a missing or a duplicated {@code index}. The caller answers such a
     * block one input at a time instead of guessing an order.
     */
    private static final class BatchShapeException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         *
         * @param message what was wrong with the answer
         */
        BatchShapeException(String message) {
            super(message);
        }
    }

    /**
     * Signals a non-200 answer of the embedding endpoint, with the status kept so that a
     * caller can tell "this request was refused" (400, 413, 422) from "the service is
     * broken" (5xx).
     */
    private static final class HttpStatusException extends IOException {

        @Serial
        private static final long serialVersionUID = 1L;

        /** The HTTP status of the answer. */
        private final int status;

        /**
         * Creates the exception.
         *
         * @param status  the HTTP status
         * @param message the message
         */
        HttpStatusException(int status, String message) {
            super(message);
            this.status = status;
        }

        /**
         * Says whether the request itself may be the problem, so that sending its texts one
         * per request can still succeed.
         *
         * @return {@code true} for the statuses that refuse a request body
         */
        boolean isRetryableAsSingle() {
            return status == 400 || status == 413 || status == 422;
        }
    }

    /**
     * Internal record holding the result of a single embedding API call.
     *
     * @param promptTokens  number of prompt tokens used
     * @param totalTokens   total number of tokens
     * @param embedding     the embedding vector as a float array
     */
    public record EmbeddingResult(int promptTokens, int totalTokens, float[] embedding) {
    }
}
