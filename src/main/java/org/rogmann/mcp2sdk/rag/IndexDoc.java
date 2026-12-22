package org.rogmann.mcp2sdk.rag;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One document handed to the index: a reference id, its text and its metadata.
 * <p>
 * The unit of indexing is the <strong>document</strong>, not the chunk: a PDF page, an HTML
 * file, a wiki page. The chunking happens on the server side ({@link TextChunker}), so that
 * the offsets of every chunk refer to the text this object carries and two indexes of the
 * same text cannot disagree about their boundaries.
 * </p>
 * <p>
 * The reference id is what a hit later names as its provenance: it should identify the
 * document and, if the source is one big file, its part - e.g. {@code handbuch.pdf#p12} or
 * {@code docs/foo.html}. The metadata is carried into every chunk of the document; the keys
 * {@link EmbeddingChunk#META_TITLE} ({@code title}) and
 * {@link EmbeddingChunk#META_SOURCE} ({@code source}) are reserved: they become
 * {@link RAGHit#title()} and {@link RAGHit#source()}.
 * </p>
 *
 * @param referenceId identifier of the document, unique within one index run; never
 *                    {@code null} or blank
 * @param text        the text of the document; {@code null} is read as the empty text
 * @param metadata    free-form per-document data, values are scalars (rendered as text);
 *                    {@code null} is read as "no metadata"
 */
public record IndexDoc(String referenceId, String text, Map<String, String> metadata) {

    /**
     * Validates the required parts, makes the metadata immutable and trims the reference id.
     * <p>
     * A leading or trailing blank in the reference id is a producer bug (it would neither be
     * found by a later lookup nor look wrong in a hit), so it is trimmed here instead of being
     * carried into the file.
     * </p>
     */
    public IndexDoc {
        if (referenceId == null || referenceId.isBlank()) {
            throw new IllegalArgumentException(
                    "IndexDoc: referenceId must not be null or blank");
        }
        referenceId = referenceId.trim();
        text = (text == null) ? "" : text;
        metadata = immutableMetadata(metadata, referenceId);
    }

    /**
     * Returns the length of the text in characters (UTF-16 code units, the offset unit of
     * {@link TextChunker} and {@link EmbeddingChunk}).
     *
     * @return the length
     */
    public int length() {
        return text.length();
    }

    /**
     * Copies a metadata map into an unmodifiable insertion-ordered map.
     *
     * @param metadata the map, may be {@code null}
     * @param ref      the reference id, for the error message
     * @return an unmodifiable map, never {@code null}
     * @throws IllegalArgumentException if a key is blank or a value is {@code null}
     */
    private static Map<String, String> immutableMetadata(Map<String, String> metadata,
                                                         String ref) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>(metadata.size() * 2);
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException(
                        "IndexDoc " + ref + ": metadata key must not be null or blank");
            }
            if (value == null) {
                throw new IllegalArgumentException(
                        "IndexDoc " + ref + ": metadata value of '" + key + "' is null");
            }
            copy.put(key, value);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Returns a short representation that never prints the text (a log line stays a log line).
     *
     * @return a short description
     */
    @Override
    public String toString() {
        return "IndexDoc{" + referenceId + ", " + text.length() + " chars, metadata="
                + metadata.keySet() + "}";
    }
}
