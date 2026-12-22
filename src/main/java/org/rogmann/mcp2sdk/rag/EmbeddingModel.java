package org.rogmann.mcp2sdk.rag;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The embedding side of a RAG search: one text becomes one vector.
 * <p>
 * This is deliberately the narrowest possible seam. It is the method the search
 * calls exactly once per query, and it is the method a test replaces with a fake,
 * so that the whole search path (scope selection, merge, dedupe, scoring) can be
 * tested without a running embedding endpoint.
 * </p>
 * <p>
 * {@link EmbeddingClient} is the production implementation (an OpenAI-compatible
 * {@code /v1/embeddings} endpoint).
 * </p>
 *
 * <h3>Single text and batch</h3>
 * <p>
 * A search embeds one query; an index run embeds thousands of chunks. Both go through this
 * interface: {@link #computeEmbedding(String, String, int)} for the single text and
 * {@link #computeEmbeddings(List, int)} for a block of them. The batch is a
 * <em>default</em> method that loops over the single call, so an implementation without a
 * batch endpoint stays a valid {@code EmbeddingModel} - it just costs one request per text.
 * The <em>size</em> of a block is the caller's decision ({@link RagIndexer}), not the
 * implementation's: an endpoint that refuses more than one input per request is detected by
 * {@link EmbeddingClient} and answered one input at a time from then on.
 * </p>
 */
public interface EmbeddingModel {

    /**
     * One text of a batch call.
     *
     * @param id   a caller-defined identifier of the text (carried into the returned chunk and
     *             used in error messages, e.g. the reference id of the document)
     * @param text the text to embed; {@code null} is read as an empty text
     */
    record TextInput(String id, String text) {

        /**
         * Compact canonical constructor: an absent text is the empty text, never {@code null}
         * (an empty text still has a vector, and a chunk without text is a valid chunk).
         */
        public TextInput {
            if (text == null) {
                text = "";
            }
        }
    }

    /**
     * The result of one batch call.
     *
     * @param chunks   exactly one chunk per input, in the order of the inputs
     * @param warnings what the implementation found while answering the batch (e.g. a token
     *                 usage that does not add up); never {@code null}
     */
    record Batch(List<EmbeddingChunk> chunks, List<String> warnings) {

        /**
         * Compact canonical constructor: both parts are copies, never {@code null}.
         */
        public Batch {
            chunks = List.copyOf(chunks);
            warnings = List.copyOf(warnings);
        }
    }

    /**
     * Returns the embedding model whose vectors this implementation computes.
     * <p>
     * The search compares it with the model of the sources: vectors of two models are not
     * comparable, and equal dimensions do not make them comparable. The default is
     * {@code null} ("the implementation does not say"), which skips the check - a test
     * double needs no model name.
     * </p>
     *
     * @return the model name, or {@code null} if unknown
     */
    default String model() {
        return null;
    }

    /**
     * Computes the embedding of a text.
     *
     * @param id   a caller-defined identifier of the text, carried into the returned chunk
     *             (e.g. {@code "query"}); it has no influence on the embedding itself
     * @param text the text to embed
     * @return the chunk carrying the vector ({@link EmbeddingChunk#embeddingVector()}),
     *         the model name and the token count of the call
     * @throws IOException if the endpoint cannot be reached or answers with an error
     */
    EmbeddingChunk computeEmbedding(String id, String text) throws IOException;

    /**
     * Computes the embedding of a text with an explicit input limit.
     * <p>
     * The limit belongs to the call, not to the implementation: the query path is bounded by
     * {@code mcp.rag.maxQueryChars}, an index run by its chunk size. A client configured for
     * queries would otherwise refuse a legitimate chunk - the failure would name the query
     * limit and the wrong property.
     * </p>
     * <p>
     * The default implementation enforces the limit itself and delegates to
     * {@link #computeEmbedding(String, String)}: an implementation that cannot honour a
     * larger limit (a test double, a local model) still refuses a too long input, and one
     * that can (the production {@link EmbeddingClient}) overrides this method.
     * </p>
     *
     * @param id            a caller-defined identifier of the text, carried into the chunk
     * @param text          the text to embed
     * @param maxInputChars largest accepted input in characters, must be positive
     * @return the chunk carrying the vector, the model name and the token count of the call
     * @throws IOException if the endpoint cannot be reached or answers with an error
     * @throws IllegalArgumentException if the text is longer than {@code maxInputChars}
     */
    default EmbeddingChunk computeEmbedding(String id, String text, int maxInputChars)
            throws IOException {
        if (maxInputChars <= 0) {
            throw new IllegalArgumentException(
                    "maxInputChars must be positive, got: " + maxInputChars);
        }
        String content = text == null ? "" : text;
        if (content.length() > maxInputChars) {
            // No silent truncation: a cut text would be embedded as if it were complete.
            throw new IllegalArgumentException("embedding input has " + content.length()
                    + " characters, the limit is " + maxInputChars);
        }
        return computeEmbedding(id, content);
    }

    /**
     * Computes the embeddings of a block of texts - the batch form of
     * {@link #computeEmbedding(String, String, int)}.
     * <p>
     * The result holds exactly one chunk per input and in the order of the inputs: the
     * caller pairs them with its spans by position, so a batch that answers fewer vectors,
     * more vectors or another order would silently shift every offset of an index. That is
     * why the production implementation checks the {@code index} field of the response
     * instead of trusting its order, and why this contract is stated here.
     * </p>
     * <p>
     * The default implementation loops over the single call and reports no warnings - an
     * implementation without a batch endpoint remains usable, at one request per text.
     * </p>
     *
     * @param inputs        the texts, at least one
     * @param maxInputChars largest accepted input in characters, must be positive
     * @return one chunk per input, in input order, plus the findings of the implementation
     * @throws IOException if the endpoint cannot be reached or answers with an error
     * @throws IllegalArgumentException if the list is empty or an input is too long
     */
    default Batch computeEmbeddings(List<TextInput> inputs, int maxInputChars)
            throws IOException {
        if (inputs == null || inputs.isEmpty()) {
            throw new IllegalArgumentException("computeEmbeddings: inputs must not be empty");
        }
        List<EmbeddingChunk> chunks = new ArrayList<>(inputs.size());
        for (TextInput input : inputs) {
            chunks.add(computeEmbedding(input.id(), input.text(), maxInputChars));
        }
        return new Batch(chunks, List.of());
    }
}
