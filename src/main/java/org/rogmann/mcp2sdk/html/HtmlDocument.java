package org.rogmann.mcp2sdk.html;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One parsed HTML document: the jsoup DOM plus the facts a caller needs to judge it.
 *
 * <p>
 * The class does no I/O of its own - it takes bytes or text and never opens a file, an archive
 * entry or a connection. The source rules (project path, {@code archive.zip#entry}, bytes) stay
 * with the JavaScript bridge, which resolves them exactly like the {@code fs}, {@code xml} and
 * {@code search} modules do.
 * </p>
 *
 * <h3>The charset is decided, not guessed silently</h3>
 * <p>
 * The order is: the caller's {@code charset} argument, then a byte order mark, then a
 * {@code <meta>} declaration in the first 64 KiB, then UTF-8. Which one won is reported
 * ({@link #charsetSource()}), because "the umlauts are broken" is otherwise a mystery. Bytes that
 * do not decode are replaced with U+FFFD and reported as {@link #decodeReplaced()} - a hard error
 * would make a single broken byte in a large page unreadable, and UTF-8 is the wrong answer often
 * enough to be worth naming.
 * </p>
 *
 * <h3>Source positions</h3>
 * <p>
 * The parser runs with jsoup's position tracking, so every element knows the line it starts on
 * ({@link #lineOf(Element)}). Note what the statistics then show: on minified
 * or server-rendered pages a single line can carry hundreds of kilobytes, which is why the outline
 * reports line spans only when they are useful and addresses nodes by reference otherwise.
 * </p>
 */
public final class HtmlDocument {

    /** Bytes read for the {@code <meta>} charset sniff. */
    private static final int CHARSET_SNIFF_BYTES = 64 * 1024;

    /** {@code <meta charset=…>} or {@code <meta http-equiv=content-type content="…charset=…">}. */
    private static final Pattern META_CHARSET = Pattern.compile(
            "<meta[^>]*?charset\\s*=\\s*[\"']?\\s*([A-Za-z0-9._:\\-]+)", Pattern.CASE_INSENSITIVE);

    /** The parsed DOM. */
    private final Document document;

    /** Display name of the source ({@code page.html}, {@code <bytes>}, {@code <text>}). */
    private final String display;

    /** The decoded source text (the DOM is built from exactly this text). */
    private final String source;

    /** Name of the charset the source was decoded with. */
    private final String charsetName;

    /** Where the charset came from: {@code argument}, {@code bom}, {@code meta} or {@code default}. */
    private final String charsetSource;

    /** True if at least one byte sequence did not decode and became U+FFFD. */
    private final boolean decodeReplaced;

    /** Size of the source in bytes. */
    private final long sourceBytes;

    /** Base URI the document was parsed with (may be empty). */
    private final String baseUri;

    /** Start offset of every line (lazily built, only for line-range reads). */
    private List<Integer> lineStarts;

    private HtmlDocument(Document document, String display, String source, String charsetName,
            String charsetSource, boolean decodeReplaced, long sourceBytes, String baseUri) {
        this.document = document;
        this.display = display;
        this.source = source;
        this.charsetName = charsetName;
        this.charsetSource = charsetSource;
        this.decodeReplaced = decodeReplaced;
        this.sourceBytes = sourceBytes;
        this.baseUri = baseUri;
    }

    /**
     * Parses HTML bytes.
     *
     * @param data        the source bytes
     * @param display     display name of the source for messages
     * @param charset     charset given by the caller, or {@code null} to detect it
     * @param baseUri     base URI for relative links, or {@code null}
     * @return the parsed document
     * @throws IllegalArgumentException if the input exceeds the size limit or the charset is unknown
     */
    public static HtmlDocument parse(byte[] data, String display, String charset, String baseUri) {
        if (data == null) {
            throw new IllegalArgumentException("source bytes must not be null");
        }
        if (data.length > HtmlLimits.MAX_INPUT_BYTES) {
            throw new IllegalArgumentException("The HTML source '" + display + "' has "
                    + data.length + " bytes, which exceeds the limit of "
                    + HtmlLimits.MAX_INPUT_BYTES + " bytes (property mcp.js.html.maxBytes)."
                    + " Use html.stats/outline on a smaller extract, or raise the property.");
        }
        String chosen;
        String origin;
        if (charset != null && !charset.isBlank()) {
            chosen = requireCharset(charset.trim(), "the 'charset' option");
            origin = "argument";
        } else {
            String fromBom = charsetFromBom(data);
            if (fromBom != null) {
                chosen = fromBom;
                origin = "bom";
            } else {
                String fromMeta = charsetFromMeta(data);
                if (fromMeta != null) {
                    chosen = fromMeta;
                    origin = "meta";
                } else {
                    chosen = StandardCharsets.UTF_8.name();
                    origin = "default";
                }
            }
        }
        Charset cs = Charset.forName(chosen);
        String text;
        boolean replaced = false;
        try {
            text = decodeStrict(data, cs);
        } catch (CharacterCodingException e) {
            text = decodeReplacing(data, cs);
            replaced = true;
        }
        return parseText(text, display, cs.name(), origin, replaced, data.length, baseUri);
    }

    /**
     * Parses an HTML string.
     *
     * @param text    the HTML text
     * @param display display name of the source for messages
     * @param baseUri base URI for relative links, or {@code null}
     * @return the parsed document
     */
    public static HtmlDocument parseText(String text, String display, String baseUri) {
        if (text == null) {
            throw new IllegalArgumentException("HTML text must not be null");
        }
        return parseText(text, display, StandardCharsets.UTF_8.name(), "argument", false,
                text.getBytes(StandardCharsets.UTF_8).length, baseUri);
    }

    private static HtmlDocument parseText(String text, String display, String charsetName,
            String charsetSource, boolean decodeReplaced, long sourceBytes, String baseUri) {
        Parser parser = Parser.htmlParser();
        parser.setTrackPosition(true);
        String base = (baseUri == null) ? "" : baseUri;
        Document doc = Jsoup.parse(text, base, parser);
        return new HtmlDocument(doc, display, text, charsetName, charsetSource, decodeReplaced,
                sourceBytes, base);
    }

    /** The parsed DOM. */
    public Document document() {
        return document;
    }

    /** Display name of the source. */
    public String display() {
        return display;
    }

    /** The decoded source text. */
    public String source() {
        return source;
    }

    /** Name of the charset the source was decoded with. */
    public String charsetName() {
        return charsetName;
    }

    /** Where the charset came from: {@code argument}, {@code bom}, {@code meta} or {@code default}. */
    public String charsetSource() {
        return charsetSource;
    }

    /** True if undecodable bytes were replaced by U+FFFD. */
    public boolean decodeReplaced() {
        return decodeReplaced;
    }

    /** Size of the source in bytes. */
    public long sourceBytes() {
        return sourceBytes;
    }

    /** Base URI the document was parsed with (empty when none was given). */
    public String baseUri() {
        return baseUri;
    }

    /** Value of {@code <base href>} resolved against the base URI, or {@code null}. */
    public String baseHref() {
        Element base = document.selectFirst("base[href]");
        if (base == null) {
            return null;
        }
        String abs = base.absUrl("href");
        return abs.isEmpty() ? base.attr("href") : abs;
    }

    /** Document title ({@code <title>}), empty when absent. */
    public String title() {
        return document.title();
    }

    /** Language from {@code <html lang>}, empty when absent. */
    public String lang() {
        Element html = document.selectFirst("html");
        if (html == null) {
            return "";
        }
        String lang = html.attr("lang");
        return lang.trim();
    }

    /** Number of lines in the source. */
    public int lineCount() {
        return lineStarts().size();
    }

    /** Length of the longest source line (characters). */
    public int maxLineLength() {
        int max = 0;
        for (int i = 0; i < lineStarts().size(); i++) {
            max = Math.max(max, lineLength(i));
        }
        return max;
    }

    /**
     * The 1-based source line on which an element starts, or {@code 0} when the parser did not
     * record a position.
     *
     * <p>
     * Only the start is reported on purpose: the end of an element is the end of a subtree, and
     * what a caller does with the number is jump into the file - which is the start. Note that the
     * number is only useful when the source has sane lines; the statistics report the longest line
     * ({@link #maxLineLength()}) for exactly that judgement.
     * </p>
     *
     * @param element the element
     * @return the line, or {@code 0}
     */
    public int lineOf(Element element) {
        if (element == null) {
            return 0;
        }
        var start = element.sourceRange().start();
        return Math.max(0, start.lineNumber());
    }

    /**
     * Reads a 1-based, inclusive line range of the source.
     *
     * <p>
     * With {@code numbered} every line is prefixed by its line number, right-aligned to the width
     * of the last line of the range. The number is what makes the result usable: a caller who
     * reads lines of a 32 kB script has to jump, and counting the lines himself is exactly the
     * work the number saves. The prefix can be switched off for output that is copied verbatim.
     * </p>
     *
     * @param from     first line
     * @param to       last line
     * @param numbered true to prefix every line with its number
     * @return the lines joined with {@code \n}
     */
    public String sourceLines(int from, int to, boolean numbered) {
        List<Integer> starts = lineStarts();
        int first = Math.max(1, from);
        int last = Math.min(starts.size(), to);
        if (first > last) {
            return "";
        }
        int width = String.valueOf(last).length();
        StringBuilder sb = new StringBuilder();
        for (int line = first; line <= last; line++) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            if (numbered) {
                sb.append(String.format(Locale.ROOT, "%" + width + "d  ", line));
            }
            sb.append(source, starts.get(line - 1), starts.get(line - 1) + lineLength(line - 1));
        }
        return sb.toString();
    }

    private int lineLength(int index) {
        List<Integer> starts = lineStarts();
        int begin = starts.get(index);
        int end = (index + 1 < starts.size()) ? starts.get(index + 1) - 1 : source.length();
        return Math.max(0, end - begin);
    }

    private List<Integer> lineStarts() {
        if (lineStarts == null) {
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < source.length(); i++) {
                if (source.charAt(i) == '\n') {
                    starts.add(i + 1);
                }
            }
            lineStarts = starts;
        }
        return lineStarts;
    }

    // ========================================================================
    // Charset handling
    // ========================================================================

    private static String requireCharset(String name, String where) {
        try {
            return Charset.forName(name).name();
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            throw new IllegalArgumentException("Unknown charset '" + name + "' in " + where
                    + "; use a Java charset name such as UTF-8, ISO-8859-1 or windows-1252");
        }
    }

    private static String charsetFromBom(byte[] data) {
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB
                && (data[2] & 0xFF) == 0xBF) {
            return StandardCharsets.UTF_8.name();
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            return StandardCharsets.UTF_16LE.name();
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
            return StandardCharsets.UTF_16BE.name();
        }
        return null;
    }

    /**
     * Sniffs a {@code <meta>} charset declaration. Only ASCII-compatible bytes are searched, so a
     * UTF-16 document without BOM is not misread here (its {@code <meta>} would be invisible).
     */
    private static String charsetFromMeta(byte[] data) {
        int length = Math.min(data.length, CHARSET_SNIFF_BYTES);
        String head = new String(data, 0, length, StandardCharsets.ISO_8859_1);
        Matcher matcher = META_CHARSET.matcher(head);
        if (!matcher.find()) {
            return null;
        }
        String name = matcher.group(1).toLowerCase(Locale.ROOT);
        try {
            return Charset.forName(name).name();
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            // A page may name a charset this JVM does not know; UTF-8 is then the honest default
            // and the caller sees charsetSource=default.
            return null;
        }
    }

    private static String decodeStrict(byte[] data, Charset cs) throws CharacterCodingException {
        CharsetDecoder decoder = cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(data)).toString();
    }

    private static String decodeReplacing(byte[] data, Charset cs) {
        CharsetDecoder decoder = cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try {
            return decoder.decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            // CodingErrorAction.REPLACE cannot fail; keep the compiler and the caller calm
            return new String(data, cs);
        }
    }
}
