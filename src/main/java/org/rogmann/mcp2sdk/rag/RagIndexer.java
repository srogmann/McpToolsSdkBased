package org.rogmann.mcp2sdk.rag;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The indexing side of the RAG package: documents in, chunks with vectors out.
 * <p>
 * This is the counterpart of {@link EmbeddingDb} - one implementation of "how a text
 * becomes chunks", not a second one. The split points come from {@link TextChunker} (the
 * only chunking algorithm of the project), the vectors from the {@link EmbeddingModel}
 * seam, and the chunks are {@link EmbeddingChunk} - the same data model a search reads.
 * A caller must not split on its own: two indexes of the same text would otherwise
 * disagree about their boundaries and offsets.
 * </p>
 * <p>
 * Nothing here touches the file system: the format of a written source is
 * {@link RAGJsonlWriter}, and the writing itself is the caller's job (the {@code fs} module
 * in the sandbox, where the allowed roots are checked).
 * </p>
 *
 * <h3>Limits</h3>
 * <p>
 * One run is bounded by {@link #MAX_DOCS}, {@link #MAX_CHUNKS} and {@link #MAX_TOTAL_CHARS}:
 * indexing is the one operation that reads a whole corpus, and a runaway script must fail
 * with a clear message instead of filling the heap or the disk. The chunk limit stops at a
 * document boundary, so a stopped run can be resumed by document index without splitting a
 * text into two calls.
 * </p>
 *
 * <h3>Batches</h3>
 * <p>
 * The span texts of a run are embedded in blocks ({@link EmbedOptions#batchSize()}): one
 * request per block instead of one per chunk, which is what makes a corpus of a few thousand
 * chunks a matter of minutes instead of hours. The block is only an optimisation of the
 * transport - the chunks, their offsets and their order do not depend on it, and a model
 * without a batch endpoint answers the block text by text.
 * </p>
 */
public final class RagIndexer {

    /** Logger instance. */
    private static final Logger LOG = LoggerFactory.getLogger(RagIndexer.class);

    /** Largest number of documents one run accepts. */
    public static final int MAX_DOCS = 10_000;

    /** Largest number of chunks one run accepts (and the default of {@code maxChunks}). */
    public static final int MAX_CHUNKS = 20_000;

    /** Largest total number of characters one run accepts. */
    public static final long MAX_TOTAL_CHARS = 64L * 1024 * 1024;

    /**
     * Largest number of chunk texts one request may carry (the upper bound of
     * {@code mcp.rag.embedding.batchSize}). A batch is about the size of one HTTP round trip,
     * not about throughput at any price: a request that times out would lose a whole block.
     */
    public static final int MAX_BATCH_SIZE = 256;

    /** The model that embeds the chunks. */
    private final EmbeddingModel model;

    /** The chunking parameters. */
    private final ChunkOptions chunkOptions;

    /**
     * Creates an indexer.
     *
     * @param model        the embedding model
     * @param chunkOptions the chunking parameters
     */
    public RagIndexer(EmbeddingModel model, ChunkOptions chunkOptions) {
        if (model == null) {
            throw new IllegalArgumentException("RagIndexer: model must not be null");
        }
        if (chunkOptions == null) {
            throw new IllegalArgumentException("RagIndexer: chunkOptions must not be null");
        }
        this.model = model;
        this.chunkOptions = chunkOptions;
    }

    /**
     * Returns the chunking parameters of this indexer.
     *
     * @return the options
     */
    public ChunkOptions chunkOptions() {
        return chunkOptions;
    }

    /**
     * Counts the chunks each document would produce - without embedding anything.
     * <p>
     * This is the cost preview of an index run: it needs no endpoint (chunking is pure
     * text work), and its chunk total is the {@code count} a JSONL header declares.
     * </p>
     *
     * @param docs         the documents
     * @param chunkOptions the chunking parameters
     * @return the plan, per document and in total
     * @throws IllegalArgumentException if the document list is unusable (too many, duplicate
     *                                  reference id, too many characters)
     */
    public static Plan plan(List<IndexDoc> docs, ChunkOptions chunkOptions) {
        if (chunkOptions == null) {
            throw new IllegalArgumentException("RagIndexer: chunkOptions must not be null");
        }
        List<IndexDoc> checked = check(docs);
        TextChunker chunker = new TextChunker(chunkOptions);
        List<DocPlan> plans = new ArrayList<>(checked.size());
        int totalChunks = 0;
        long totalChars = 0;
        for (IndexDoc doc : checked) {
            int chunks = chunker.split(doc.text()).size();
            plans.add(new DocPlan(doc.referenceId(), chunks, doc.length()));
            totalChunks += chunks;
            totalChars += doc.length();
        }
        return new Plan(List.copyOf(plans), totalChunks, totalChars);
    }

    /**
     * Splits every document, embeds every chunk and returns the chunks in reading order.
     * <p>
     * The returned chunks carry the real offsets of their span, the token count of their own
     * embedding call (the context budget of a later hit) and the metadata of their document.
     * A document whose text is empty yields no chunk and a warning - an empty text has no
     * vector, and a chunk without a vector is not a chunk.
     * </p>
     * <p>
     * The span texts are embedded in blocks of {@link EmbedOptions#batchSize()} (one request
     * per block, see {@link EmbeddingModel#computeEmbeddings(List, int)}); the order of the
     * block is the reading order, so the offsets stay those of the document. What the model
     * reports about a block (e.g. a token usage that does not add up) is added to the
     * warnings of the run.
     * </p>
     *
     * @param docs    the documents
     * @param options whether to keep the chunk texts, where to stop and how many texts one
     *                request carries
     * @return the chunks, the warnings and whether all documents were processed
     * @throws IOException          if an embedding call fails (the whole run fails: a corpus
     *                              missing a block is not written)
     * @throws IllegalArgumentException if the document list or the options are unusable
     * @throws IllegalStateException if the model changes its name or the vector dimension
     *                               during the run
     */
    public EmbedResult embed(List<IndexDoc> docs, EmbedOptions options) throws IOException {
        if (options == null) {
            throw new IllegalArgumentException("embed: options must not be null");
        }
        List<IndexDoc> checked = check(docs);
        TextChunker chunker = new TextChunker(chunkOptions);
        List<String> warnings = new ArrayList<>();
        long started = System.nanoTime();

        // Pass 1: the spans of every document up to the stop point. No text is copied here -
        // a span knows its offsets, and the text is cut out when its block is sent.
        List<Pending> pending = new ArrayList<>();
        int nextIndex = 0;
        boolean done = true;
        for (int i = 0; i < checked.size(); i++) {
            if (pending.size() >= options.maxChunks()) {
                // Stop before the document, never inside it: the next call can start here.
                done = false;
                nextIndex = i;
                break;
            }
            IndexDoc doc = checked.get(i);
            List<TextChunker.Span> spans = chunker.split(doc.text());
            if (spans.isEmpty()) {
                warnings.add("document '" + doc.referenceId()
                        + "' has no text - it yields no chunk");
            }
            for (TextChunker.Span span : spans) {
                pending.add(new Pending(doc, span));
            }
            nextIndex = i + 1;
        }

        // Pass 2: embed block by block.
        List<EmbeddingChunk> chunks = new ArrayList<>(pending.size());
        String chunkModel = null;
        int dimension = 0;
        int blocks = 0;
        for (int from = 0; from < pending.size(); from += options.batchSize()) {
            int to = Math.min(pending.size(), from + options.batchSize());
            List<EmbeddingModel.TextInput> inputs = new ArrayList<>(to - from);
            for (int i = from; i < to; i++) {
                Pending item = pending.get(i);
                inputs.add(new EmbeddingModel.TextInput(item.doc().referenceId(),
                        item.span().text(item.doc().text())));
            }
            EmbeddingModel.Batch batch = model.computeEmbeddings(List.copyOf(inputs),
                    chunkOptions.maxChars());
            blocks++;
            if (batch.chunks().size() != inputs.size()) {
                throw new IllegalStateException("the embedding model answered " + batch.chunks().size()
                        + " vector(s) for " + inputs.size() + " text(s) - a block must answer"
                        + " one vector per text, or the offsets of the index would shift");
            }
            warnings.addAll(batch.warnings());
            for (int i = 0; i < inputs.size(); i++) {
                Pending item = pending.get(from + i);
                EmbeddingChunk embedded = batch.chunks().get(i);
                String modelOfCall = embedded.model() != null ? embedded.model() : model.model();
                if (modelOfCall == null || modelOfCall.isBlank()) {
                    throw new IllegalStateException("the embedding model does not name itself -"
                            + " a RAG source needs the model name in its header (see"
                            + " EmbeddingModel.model())");
                }
                if (chunkModel == null) {
                    chunkModel = modelOfCall;
                } else if (!chunkModel.equals(modelOfCall)) {
                    throw new IllegalStateException("the embedding model changed during the run ('"
                            + chunkModel + "' -> '" + modelOfCall
                            + "') - refusing to mix two models in one source");
                }
                int dim = embedded.dimension();
                if (dimension == 0) {
                    dimension = dim;
                } else if (dim != dimension) {
                    throw new IllegalStateException("the vector dimension changed during the run ("
                            + dimension + " -> " + dim + ") - refusing to mix two dimensions in"
                            + " one source");
                }
                chunks.add(new EmbeddingChunk(item.doc().referenceId(), item.span().start(),
                        item.span().end(), embedded.numberTokens(), chunkModel,
                        embedded.embeddingVector(),
                        options.withText() ? inputs.get(i).text() : null,
                        item.doc().metadata()));
            }
        }

        long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
        LOG.info("Embedded {} chunk(s) of {} document(s) with model '{}' (dimension {}) in {}"
                        + " block(s) of at most {}, done={}, {} ms", chunks.size(), nextIndex,
                chunkModel == null ? "(none)" : chunkModel, dimension, blocks,
                options.batchSize(), done, elapsedMillis);
        return new EmbedResult(List.copyOf(chunks), List.copyOf(warnings), done, nextIndex,
                chunkModel, dimension, elapsedMillis);
    }

    /**
     * One span waiting for its vector: the document (for its text and metadata) and the span
     * (for its offsets).
     *
     * @param doc  the document
     * @param span the span inside the document's text
     */
    private record Pending(IndexDoc doc, TextChunker.Span span) {
    }

    /**
     * Validates a document list and rejects the cases a JSONL source cannot carry.
     *
     * @param docs the documents
     * @return the same documents as an immutable list
     * @throws IllegalArgumentException if the list is too large, a document is {@code null},
     *                                  a reference id is duplicated or the total text is too
     *                                  long
     */
    private static List<IndexDoc> check(List<IndexDoc> docs) {
        if (docs == null) {
            throw new IllegalArgumentException("docs must not be null");
        }
        if (docs.size() > MAX_DOCS) {
            throw new IllegalArgumentException("only " + MAX_DOCS + " documents are accepted per"
                    + " run, got: " + docs.size());
        }
        List<IndexDoc> checked = new ArrayList<>(docs.size());
        Map<String, Boolean> seen = new LinkedHashMap<>();
        long totalChars = 0;
        for (IndexDoc doc : docs) {
            if (doc == null) {
                throw new IllegalArgumentException("a document must not be null");
            }
            // Identity of a chunk is (referenceId, offsetStart): two documents with one
            // reference id would produce duplicates that only the loader notices.
            if (seen.put(doc.referenceId(), Boolean.TRUE) != null) {
                throw new IllegalArgumentException("duplicate referenceId '" + doc.referenceId()
                        + "' - the reference id identifies the document, and a chunk is"
                        + " identified by (referenceId, offsetStart)");
            }
            totalChars += doc.length();
            checked.add(doc);
        }
        if (totalChars > MAX_TOTAL_CHARS) {
            throw new IllegalArgumentException("only " + MAX_TOTAL_CHARS + " characters are"
                    + " accepted per run, got: " + totalChars);
        }
        return checked;
    }

    /**
     * What one {@link #embed(List, EmbedOptions)} run should do: keep the texts, where to
     * stop, and how many texts one embedding request carries.
     *
     * <p>A record instead of three parameters on purpose: two of them are numbers, and a
     * caller that swaps them would get an index that stops after 16 chunks instead of
     * sending 16 per request - a mistake that shows up as a corpus of 16 chunks, not as an
     * error. Further knobs of the run (a time budget) belong here, not in a fourth
     * parameter.</p>
     *
     * @param withText  {@code true} keeps the chunk text in the chunk; {@code false} stores
     *                  only the vector and the offsets (the text is then resolved from the
     *                  referenced document, if it exists)
     * @param maxChunks largest number of chunks this call starts a new document with, {@code
     *                  1..MAX_CHUNKS}; the stop is at a document boundary, so the result can
     *                  hold the chunks of one document more than asked for
     * @param batchSize largest number of chunk texts one embedding request carries,
     *                  {@code 1..MAX_BATCH_SIZE}; {@code 1} means one request per chunk
     */
    public record EmbedOptions(boolean withText, int maxChunks, int batchSize) {

        /**
         * Compact canonical constructor: validates the two limits (the messages name the
         * property a caller sets, not the field of a record).
         */
        public EmbedOptions {
            if (maxChunks <= 0 || maxChunks > MAX_CHUNKS) {
                throw new IllegalArgumentException("maxChunks must be between 1 and "
                        + MAX_CHUNKS + ", got: " + maxChunks);
            }
            if (batchSize <= 0 || batchSize > MAX_BATCH_SIZE) {
                throw new IllegalArgumentException("batchSize must be between 1 and "
                        + MAX_BATCH_SIZE + " (see mcp.rag.embedding.batchSize), got: "
                        + batchSize);
            }
        }

        /**
         * The options of a run that keeps the texts, embeds every chunk and sends one text
         * per request.
         *
         * @return the default options
         */
        public static EmbedOptions defaults() {
            return new EmbedOptions(true, MAX_CHUNKS, 1);
        }
    }

    /**
     * One document of a plan: how many chunks it would yield.
     *
     * @param referenceId the reference id
     * @param chunks      the number of chunks
     * @param chars       the length of the text in characters
     */
    public record DocPlan(String referenceId, int chunks, int chars) {
    }

    /**
     * The result of {@link #plan(List, ChunkOptions)}.
     *
     * @param docs   one entry per document, in the given order
     * @param chunks the total number of chunks
     * @param chars  the total number of characters
     */
    public record Plan(List<DocPlan> docs, int chunks, long chars) {
    }

    /**
     * The result of {@link #embed(List, EmbedOptions)}.
     *
     * @param chunks        the chunks in reading order
     * @param warnings      data-quality findings (a document without text, ...)
     * @param done          {@code true} if all documents were processed
     * @param nextIndex     the index of the first document <em>not</em> processed; equals
     *                      {@code docs.size()} when {@code done} is {@code true}
     * @param model         the model name all chunks carry, or {@code null} if none was embedded
     * @param dimension     the vector dimension, or {@code 0} if nothing was embedded
     * @param elapsedMillis the wall-clock time of this call
     */
    public record EmbedResult(List<EmbeddingChunk> chunks, List<String> warnings, boolean done,
                              int nextIndex, String model, int dimension, long elapsedMillis) {
    }
}
