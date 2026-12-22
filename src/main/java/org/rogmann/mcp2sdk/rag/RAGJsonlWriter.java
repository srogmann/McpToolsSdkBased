package org.rogmann.mcp2sdk.rag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Creates the JSONL text of a RAG source - the writing counterpart of
 * {@link RAGProviderJSONL}.
 * <p>
 * The writer lives next to the reader on purpose: the header fields, the field names, the
 * vector encoding ({@link VectorCodec}) and the meaning of the offsets are the same
 * question from two sides, and a producer that assembles its own JSONL can only get them
 * wrong. Everything this class accepts is checked against what {@link RAGProviderJSONL}
 * will later insist on, so a produced file cannot fail at load time:
 * </p>
 * <ul>
 *   <li>every vector is decoded once - an unreadable Base64 string or a dimension that does
 *       not fit the format is an error now, not at the first search,</li>
 *   <li>the model name and the dimension are the same in every chunk (the header names
 *       exactly one of each),</li>
 *   <li>an unknown field is refused (a {@code referenceID} typo would otherwise produce a
 *       chunk without provenance),</li>
 *   <li>a duplicated {@code (referenceId, offsetStart)} pair is refused - the chunk identity
 *       of the whole package.</li>
 * </ul>
 * <p>
 * What the reader only <em>warns</em> about stays a warning here: offsets that do not span
 * exactly the text (a producer may trim whitespace) and a header {@code count} that differs
 * from the number of lines written in this call (a corpus produced over several calls).
 * </p>
 *
 * <h3>What this class does not do</h3>
 * <p>
 * It does not write a file. The text goes back to the caller, which writes it with the
 * tools it already has ({@code fs.writeFile}, {@code fs.rename} for an atomic publish,
 * {@code archive.zipEntryWrite} for an archive) - and thereby inside the directories the
 * server allows for writing.
 * </p>
 */
public final class RAGJsonlWriter {

    /** Value of the header field {@code kind}. */
    public static final String KIND = "rag-jsonl";

    /** Supported header version. */
    public static final int VERSION = 1;

    /** JSON mapper for the produced lines. */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** The fields a chunk line may carry. */
    private static final Set<String> CHUNK_FIELDS = Set.of("referenceId", "offsetStart",
            "offsetEnd", "numberTokens", "model", "text", "metadata", "vector");

    private RAGJsonlWriter() {
        // utility class
    }

    /**
     * Options of one {@link #build(List, Options)} call.
     *
     * @param format   the vector format; {@code null} means "read it from the format prefix of
     *                 the first vector" (a vector without a prefix then needs an explicit
     *                 format)
     * @param model    the model name for the header; {@code null} means "take it from the
     *                 chunks" (they must all name the same one)
     * @param count    the chunk count for the header, i.e. the total of the <em>file</em>;
     *                 {@code null} means "the number of chunks passed to this call"
     * @param metadata free-form header facts ({@code language}, {@code origin}, ...);
     *                 {@code null} means "none"
     */
    public record Options(VectorCodec.Format format, String model, Integer count,
                          Map<String, String> metadata) {

        /**
         * Makes the metadata immutable and keeps its order (the file is diffed by humans).
         */
        public Options {
            metadata = metadata == null || metadata.isEmpty()
                    ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }
    }

    /**
     * The produced text.
     *
     * @param header    the header line, without line break
     * @param lines     the chunk lines, without line break, in the given order
     * @param text      header and chunk lines joined with {@code \n}, ending with one
     * @param count     the chunk count the header declares
     * @param dimension the vector dimension the header declares
     * @param model     the model name the header declares
     * @param format    the vector format the header declares
     * @param warnings  data-quality findings (offsets that do not span the text, a count that
     *                  covers more chunks than this call wrote)
     */
    public record Result(String header, List<String> lines, String text, int count, int dimension,
                         String model, VectorCodec.Format format, List<String> warnings) {
    }

    /**
     * Builds the JSONL text of a source.
     *
     * @param chunks  the chunks; the shape of {@code rag.indexEmbed()}:
     *                {@code {referenceId, offsetStart, offsetEnd, numberTokens, model, text,
     *                metadata, vector}}, where only {@code referenceId} and {@code vector} are
     *                mandatory
     * @param options the options
     * @return the header, the lines and their concatenation
     * @throws IllegalArgumentException if a chunk is unusable, the chunks contradict each
     *                                  other or the header facts cannot be determined
     */
    public static Result build(List<Map<String, Object>> chunks, Options options) {
        if (options == null) {
            throw new IllegalArgumentException("options must not be null");
        }
        if (chunks == null || chunks.isEmpty()) {
            throw new IllegalArgumentException("a JSONL source needs at least one chunk - an"
                    + " empty file would declare neither a model nor a dimension");
        }
        List<String> warnings = new ArrayList<>();
        List<String> lines = new ArrayList<>(chunks.size());
        Map<String, Boolean> seen = new LinkedHashMap<>();
        VectorCodec.Format format = options.format() != null
                ? options.format() : formatOfFirstVector(chunks);
        String model = options.model() == null ? null : options.model().trim();
        int dimension = 0;

        for (int i = 0; i < chunks.size(); i++) {
            String where = "chunk #" + (i + 1);
            Map<String, Object> chunk = chunks.get(i);
            if (chunk == null) {
                throw new IllegalArgumentException(where + ": must be an object");
            }
            requireKnownFields(chunk, where);
            String referenceId = requiredText(chunk, "referenceId", where);
            int offsetStart = intField(chunk, "offsetStart", -1, where);
            int offsetEnd = intField(chunk, "offsetEnd", -1, where);
            int numberTokens = intField(chunk, "numberTokens", 0, where);
            String text = optionalText(chunk, "text", where);
            String vectorValue = requiredText(chunk, "vector", where);
            String chunkModel = optionalText(chunk, "model", where);
            Map<String, String> metadata = scalarMap(chunk.get("metadata"),
                    where + ": metadata");

            if (offsetStart < -1 || offsetEnd < -1
                    || (offsetEnd >= 0 && offsetEnd < offsetStart)) {
                throw new IllegalArgumentException(where + " (referenceId '" + referenceId
                        + "'): invalid offsets " + offsetStart + ".." + offsetEnd);
            }
            if (numberTokens < 0) {
                throw new IllegalArgumentException(where + " (referenceId '" + referenceId
                        + "'): numberTokens must not be negative, got: " + numberTokens);
            }
            if (text != null && offsetStart >= 0 && offsetEnd >= offsetStart
                    && offsetEnd - offsetStart != text.length()) {
                // A warning, not an error: a producer may trim or normalize whitespace.
                warnings.add(where + " (referenceId '" + referenceId + "'): offsets span "
                        + (offsetEnd - offsetStart) + " characters but the text has "
                        + text.length());
            }

            float[] vector;
            try {
                vector = VectorCodec.decodeAuto(vectorValue, format);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + " (referenceId '" + referenceId
                        + "'): " + e.getMessage(), e);
            }
            if (dimension == 0) {
                dimension = vector.length;
            } else if (vector.length != dimension) {
                throw new IllegalArgumentException(where + " (referenceId '" + referenceId
                        + "'): vector dimension " + vector.length + " differs from " + dimension
                        + " - one source has one dimension");
            }

            if (chunkModel != null) {
                if (model == null) {
                    model = chunkModel;
                } else if (!model.equals(chunkModel)) {
                    throw new IllegalArgumentException(where + " (referenceId '" + referenceId
                            + "'): chunk model '" + chunkModel + "' differs from '" + model
                            + "' - one source has one model");
                }
            }
            String identity = referenceId + '\u0000' + offsetStart;
            if (seen.put(identity, Boolean.TRUE) != null) {
                throw new IllegalArgumentException(where + " (referenceId '" + referenceId
                        + "'): the pair (referenceId, offsetStart) with offset " + offsetStart
                        + " occurs twice - it is the identity of a chunk");
            }

            ObjectNode node = MAPPER.createObjectNode();
            node.put("referenceId", referenceId);
            node.put("offsetStart", offsetStart);
            node.put("offsetEnd", offsetEnd);
            node.put("numberTokens", numberTokens);
            if (model != null) {
                node.put("model", model);
            }
            if (text != null) {
                node.put("text", text);
            }
            if (!metadata.isEmpty()) {
                ObjectNode metaNode = node.putObject("metadata");
                metadata.forEach(metaNode::put);
            }
            node.put("vector", vectorValue);
            lines.add(MAPPER.writeValueAsString(node));
        }

        if (model == null) {
            throw new IllegalArgumentException("the header needs a model name - pass"
                    + " {model:'...'} or use the chunks of rag.indexEmbed(), which carry it");
        }
        VectorCodec.validateDimension(dimension, format, "rag.indexJsonl");

        int count = options.count() != null ? options.count() : lines.size();
        if (count < lines.size()) {
            throw new IllegalArgumentException("{count} is " + count + " but " + lines.size()
                    + " chunks were passed - the header count is the total of the file");
        }
        if (count > lines.size()) {
            warnings.add("header declares " + count + " chunks, this call writes "
                    + lines.size() + " - the remaining chunks have to be appended by further"
                    + " calls (the count is correct for the finished file)");
        }

        ObjectNode header = MAPPER.createObjectNode();
        header.put("kind", KIND);
        header.put("v", VERSION);
        header.put("model", model);
        header.put("dimension", dimension);
        header.put("format", format.name());
        header.put("count", count);
        if (!options.metadata().isEmpty()) {
            ObjectNode metaNode = header.putObject("metadata");
            options.metadata().forEach(metaNode::put);
        }
        String headerLine = MAPPER.writeValueAsString(header);

        StringBuilder text = new StringBuilder(headerLine.length() + lines.size() * 64);
        text.append(headerLine).append('\n');
        for (String line : lines) {
            text.append(line).append('\n');
        }
        return new Result(headerLine, List.copyOf(lines), text.toString(), count, dimension, model,
                format, List.copyOf(warnings));
    }

    /**
     * Reads the vector format from the format prefix of the first chunk's vector.
     *
     * @param chunks the chunks
     * @return the format
     * @throws IllegalArgumentException if the value carries no prefix
     */
    private static VectorCodec.Format formatOfFirstVector(List<Map<String, Object>> chunks) {
        Map<String, Object> first = chunks.get(0);
        if (first == null) {
            throw new IllegalArgumentException("chunk #1: must be an object");
        }
        String value = requiredText(first, "vector", "chunk #1");
        try {
            return VectorCodec.formatOf(value, null);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("chunk #1: " + e.getMessage()
                    + " - pass {format:'F32'} (or 'Q8_0'), or use a vector of"
                    + " rag.indexEmbed(), which carries its format prefix", e);
        }
    }

    /**
     * Refuses a field the reader would silently ignore.
     *
     * @param chunk the chunk
     * @param where description of the chunk, for the error message
     */
    private static void requireKnownFields(Map<String, Object> chunk, String where) {
        for (String key : chunk.keySet()) {
            if (!CHUNK_FIELDS.contains(key)) {
                throw new IllegalArgumentException(where + ": unknown field '" + key
                        + "' - allowed: referenceId, offsetStart, offsetEnd, numberTokens,"
                        + " model, text, metadata, vector");
            }
        }
    }

    /**
     * Reads a mandatory text field.
     *
     * @param chunk the chunk
     * @param field the field name
     * @param where description of the chunk, for the error message
     * @return the value
     * @throws IllegalArgumentException if the field is missing, blank or not a string
     */
    private static String requiredText(Map<String, Object> chunk, String field, String where) {
        Object value = chunk.get(field);
        if (value == null) {
            throw new IllegalArgumentException(where + ": field '" + field + "' is missing");
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(where + ": field '" + field
                    + "' must be a string, but was " + typeName(value));
        }
        if (text.isBlank()) {
            throw new IllegalArgumentException(where + ": field '" + field + "' is blank");
        }
        return text;
    }

    /**
     * Reads an optional text field.
     *
     * @param chunk the chunk
     * @param field the field name
     * @param where description of the chunk, for the error message
     * @return the value, or {@code null}
     * @throws IllegalArgumentException if the value is present but not a string
     */
    private static String optionalText(Map<String, Object> chunk, String field, String where) {
        Object value = chunk.get(field);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(where + ": field '" + field
                    + "' must be a string, but was " + typeName(value));
        }
        return text;
    }

    /**
     * Reads an integer field, accepting a whole number or its decimal text form.
     *
     * @param chunk    the chunk
     * @param field    the field name
     * @param fallback the value used when the field is absent
     * @param where    description of the chunk, for the error message
     * @return the value
     * @throws IllegalArgumentException if the value is not a whole number
     */
    private static int intField(Map<String, Object> chunk, String field, int fallback,
                                String where) {
        Object value = chunk.get(field);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            double asDouble = number.doubleValue();
            if (asDouble != Math.rint(asDouble)) {
                throw new IllegalArgumentException(where + ": field '" + field
                        + "' must be a whole number, but was " + number);
            }
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(where + ": field '" + field
                        + "' must be a whole number, but was '" + text + "'", e);
            }
        }
        throw new IllegalArgumentException(where + ": field '" + field
                + "' must be a number, but was " + typeName(value));
    }

    /**
     * Reads a metadata object: keys are non-blank strings, values are scalars and are rendered
     * as text (a number {@code 5} and the text {@code "5"} read back as the same value).
     * <p>
     * This is the metadata rule of a RAG source, not only of its JSONL file - the caller uses
     * it for the document metadata of an index run as well, so that a value can never arrive
     * in one place as a structure and in another as text.
     * </p>
     *
     * @param value the value of a {@code metadata} field, may be {@code null}
     * @param where description of the place, for the error message
     * @return an unmodifiable map, never {@code null}
     * @throws IllegalArgumentException if the value is not an object, a key is blank or a
     *                                  value is {@code null} or a structure
     */
    public static Map<String, String> scalarMap(Object value, String where) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(where + " must be an object, but was "
                    + typeName(value));
        }
        LinkedHashMap<String, String> result = new LinkedHashMap<>(map.size() * 2);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException(where + ": a key must be a non-blank string");
            }
            Object entryValue = entry.getValue();
            if (entryValue == null) {
                throw new IllegalArgumentException(where + ": value of '" + key + "' is null");
            }
            if (entryValue instanceof Map || entryValue instanceof Iterable
                    || entryValue.getClass().isArray()) {
                throw new IllegalArgumentException(where + ": value of '" + key
                        + "' must be a scalar (text, number or boolean), but was a structure");
            }
            result.put(key, entryValue instanceof String text
                    ? text : String.valueOf(entryValue));
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Names the type of a value for an error message.
     *
     * @param value the value, never {@code null} at the call sites
     * @return the simple type name
     */
    private static String typeName(Object value) {
        return value.getClass().getSimpleName();
    }
}
