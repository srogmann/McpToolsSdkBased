package org.rogmann.mcp2sdk.rag;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lexical search in the chunk texts of RAG sources - the exact counterpart of the semantic
 * search of {@link EmbeddingDb}.
 * <p>
 * A JSONL source carries the text of every chunk, so a question can be asked of the corpus
 * without embedding anything: does the text contain this word, this phrase, this pattern?
 * That is not a second opinion to the vector search but a different question - the vector
 * search answers "what is this about", the lexical search answers "is this word in there".
 * A word that appears verbatim in a chunk ("Bildschirmschoner") is found at once, and the
 * whole thing costs no endpoint call, no network and no model.
 * </p>
 *
 * <h3>What is searched</h3>
 * <p>
 * Only the text a chunk <em>carries</em> ({@link EmbeddingChunk#text()}). A source whose
 * chunks resolve their text on demand (the CSV store reads the referenced file) is not
 * searched: a lexical scan reads every chunk of a corpus, and a file read per chunk would
 * be a different operation with a different budget. Such chunks are counted
 * ({@link Result#chunksWithoutText()}) and reported in one warning per source.
 * </p>
 *
 * <h3>The pattern</h3>
 * <p>
 * The pattern is a {@link TextMatcher} - a span search inside one chunk text. The module
 * itself stays polyglot-free and free of regular-expression dialects; the JavaScript bridge
 * supplies a matcher built from the caller's {@code RegExp} (or string), so what a script
 * writes is what gets matched (ECMAScript semantics), and a test can pass a plain Java
 * matcher.
 * </p>
 */
public final class RagTextSearch {

    /** Logger instance. */
    private static final Logger LOG = LoggerFactory.getLogger(RagTextSearch.class);

    private RagTextSearch() {
        // utility class
    }

    /**
     * Finds the pattern in a text - the seam between this engine and the caller's pattern
     * dialect (in the sandbox: a JavaScript {@code RegExp}).
     */
    @FunctionalInterface
    public interface TextMatcher {

        /**
         * Finds the next match at or after {@code from}.
         *
         * @param text the chunk text
         * @param from the index to start at (0-based); a caller that returns a match before
         *             this index breaks the scan
         * @return the match, or {@code null} if there is none
         */
        Span find(String text, int from);
    }

    /**
     * A match inside a chunk text: start inclusive, end exclusive, in UTF-16 code units
     * (the same unit as the chunk offsets of the whole package).
     *
     * @param start first character of the match
     * @param end   first character after the match ({@code > start} for a real match)
     */
    public record Span(int start, int end) {

        /**
         * Compact canonical constructor: a span cannot be negative or reversed.
         */
        public Span {
            if (start < 0) {
                throw new IllegalArgumentException("match start must not be negative, got: "
                        + start);
            }
            if (end < start) {
                throw new IllegalArgumentException("match end " + end + " is before its start "
                        + start);
            }
        }

        /**
         * Returns the length of the match.
         *
         * @return the number of characters
         */
        public int length() {
            return end - start;
        }
    }

    /**
     * The knobs of one lexical search.
     *
     * @param maxHits      largest number of chunks reported
     * @param snippetChars characters of context on each side of the first match ({@code 0}:
     *                     no snippet)
     * @param withText     {@code true} to carry the whole chunk text in the hit as well
     */
    public record Options(int maxHits, int snippetChars, boolean withText) {

        /**
         * Compact canonical constructor: the limits are checked, so a caller cannot ask for
         * "no hits" or a negative snippet.
         */
        public Options {
            if (maxHits < 1) {
                throw new IllegalArgumentException("maxHits must be at least 1, got: " + maxHits);
            }
            if (snippetChars < 0) {
                throw new IllegalArgumentException("snippetChars must not be negative, got: "
                        + snippetChars);
            }
        }

        /**
         * The defaults of a lexical search: 8 hits, 120 characters of context, snippet only.
         *
         * @return the default options
         */
        public static Options defaults() {
            return new Options(8, 120, false);
        }
    }

    /**
     * One hit: a chunk that contains the pattern at least once.
     *
     * @param provider   the source the chunk belongs to
     * @param chunk      the chunk
     * @param matches    number of matches in the chunk
     * @param matchStart start of the first match, inside the chunk text
     * @param matchEnd   end of the first match (exclusive)
     * @param snippet    the text around the first match, or {@code ""} if not requested
     */
    public record Hit(RAGProvider provider, EmbeddingChunk chunk, int matches, int matchStart,
                      int matchEnd, String snippet) {

        /**
         * Returns the name of the source the hit comes from.
         *
         * @return the source name ({@code topic/name} is the address, this is the name)
         */
        public String providerName() {
            return provider.name();
        }
    }

    /**
     * The result of one lexical search.
     *
     * @param hits             the hits, most matches first, then in corpus order
     * @param providersSearched number of sources the scope selected
     * @param chunksScanned    number of chunks the scan looked at
     * @param chunksWithoutText number of chunks that carry no text and were therefore not
     *                         searched
     * @param truncated        {@code true} if more chunks matched than were returned
     * @param warnings         one entry per source whose texts could not be searched
     * @param elapsedMillis    the wall-clock time of this call
     */
    public record Result(List<Hit> hits, int providersSearched, long chunksScanned,
                         long chunksWithoutText, boolean truncated, List<String> warnings,
                         long elapsedMillis) {
    }

    /**
     * Searches the chunk texts of the sources in the scope.
     *
     * @param providers all registered sources
     * @param scope     the sources to search
     * @param matcher   the pattern
     * @param options   the knobs of this call
     * @return the hits, most matches first
     * @throws IOException          if a source cannot be read
     * @throws RagScopeException    if no source matches the scope
     * @throws IllegalArgumentException if the options or the sources are unusable
     */
    public static Result find(List<RAGProvider> providers, RAGScope scope, TextMatcher matcher,
                              Options options) throws IOException {
        if (providers == null) {
            throw new IllegalArgumentException("find: providers must not be null");
        }
        if (matcher == null) {
            throw new IllegalArgumentException("find: the pattern (matcher) must not be null");
        }
        Options effective = options != null ? options : Options.defaults();
        List<RAGProvider> selected = EmbeddingDb.selectProviders(providers,
                scope != null ? scope : RAGScope.ALL);

        long started = System.nanoTime();
        List<String> warnings = new ArrayList<>();
        List<Hit> hits = new ArrayList<>();
        long chunksScanned = 0;
        long chunksWithoutText = 0;

        for (RAGProvider provider : selected) {
            List<EmbeddingChunk> chunks = provider.embeddings();
            warnings.addAll(provider.warnings());
            long withoutText = 0;
            for (EmbeddingChunk chunk : chunks) {
                chunksScanned++;
                String text = chunk.text();
                if (text == null) {
                    withoutText++;
                    continue;
                }
                if (text.isEmpty()) {
                    continue;
                }
                Hit hit = findInChunk(provider, chunk, text, matcher, effective);
                if (hit != null) {
                    hits.add(hit);
                }
            }
            chunksWithoutText += withoutText;
            if (withoutText > 0) {
                // One message per source: a CSV corpus would otherwise produce one per chunk.
                warnings.add("source '" + provider.topic() + "/" + provider.name() + "': "
                        + withoutText + " chunk(s) carry no text and were not searched -"
                        + " rag.find searches the texts a source stores (JSONL built with"
                        + " withText:true)");
            }
        }

        hits.sort(MOST_MATCHES_FIRST);
        boolean truncated = hits.size() > effective.maxHits();
        List<Hit> limited = truncated
                ? List.copyOf(hits.subList(0, effective.maxHits()))
                : List.copyOf(hits);

        long elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
        LOG.debug("RAG find in {}: {} sources, {} chunks, {} matching chunks, {} hits, {} ms",
                scope != null ? scope.describe() : RAGScope.ALL.describe(), selected.size(),
                chunksScanned, hits.size(), limited.size(), elapsedMillis);
        return new Result(limited, selected.size(), chunksScanned, chunksWithoutText, truncated,
                List.copyOf(warnings), elapsedMillis);
    }

    /**
     * Searches one chunk text for all matches of the pattern.
     *
     * @param provider the source
     * @param chunk    the chunk
     * @param text     its text
     * @param matcher  the pattern
     * @param options  the options
     * @return the hit, or {@code null} if the pattern does not occur
     */
    private static Hit findInChunk(RAGProvider provider, EmbeddingChunk chunk, String text,
                                   TextMatcher matcher, Options options) {
        int matches = 0;
        int firstStart = -1;
        int firstEnd = -1;
        int from = 0;
        while (from <= text.length()) {
            Span span = matcher.find(text, from);
            if (span == null) {
                break;
            }
            if (span.length() == 0) {
                // An empty match would be found again at the same place: step over it. The
                // engine never counts it - a pattern that only matches nothing is no hit.
                from = span.start() + 1;
                continue;
            }
            if (span.start() < from) {
                // A matcher that does not honour `from` would loop forever; refuse instead.
                throw new IllegalStateException("the pattern matcher finds a match at "
                        + span.start() + " although the search continued at " + from
                        + " - it must not search before the given index");
            }
            matches++;
            if (firstStart < 0) {
                firstStart = span.start();
                firstEnd = span.end();
            }
            from = span.end();
        }
        if (matches == 0) {
            return null;
        }
        return new Hit(provider, chunk, matches, firstStart, firstEnd,
                snippet(text, firstStart, firstEnd, options.snippetChars()));
    }

    /**
     * Cuts the context around the first match out of the chunk text.
     *
     * @param text         the chunk text
     * @param matchStart   start of the match
     * @param matchEnd     end of the match
     * @param snippetChars characters of context on each side
     * @return the snippet, or {@code ""} if no context was asked for
     */
    private static String snippet(String text, int matchStart, int matchEnd, int snippetChars) {
        if (snippetChars <= 0) {
            return "";
        }
        int from = Math.max(0, matchStart - snippetChars);
        int to = Math.min(text.length(), matchEnd + snippetChars);
        return text.substring(from, to);
    }

    /**
     * Order of the hits: most matches first, then corpus order, so that repeated calls give
     * the same list (a tie must not depend on the loading order of a source).
     */
    private static final Comparator<Hit> MOST_MATCHES_FIRST =
            Comparator.comparingInt(Hit::matches).reversed()
                    .thenComparing(hit -> hit.provider().topic())
                    .thenComparing(hit -> hit.provider().name())
                    .thenComparing(hit -> hit.chunk().referenceId())
                    .thenComparingInt(hit -> hit.chunk().offsetStart());
}
