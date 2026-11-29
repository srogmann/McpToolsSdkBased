package org.rogmann.mcp2sdk.js;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Read-only ASN.1 reader behind the JavaScript namespace {@code asn1}.
 * <p>
 * The module answers the question "what is in these bytes?" - the same question
 * {@code openssl asn1parse} and {@code dumpasn1} answer. It reads the <em>encoding</em> of
 * ITU-T X.690 (BER, with the DER and CER restrictions reported as findings), not the
 * <em>notation</em> of X.680: no schema is needed, and none is consulted. Every element is
 * shown with its offset, its length, its tag and - where the type allows - its value; an
 * OID is resolved against a built-in name table.
 * </p>
 * <p>
 * Design rules, taken from the other modules of this tool:
 * </p>
 * <ul>
 *   <li><strong>No false green.</strong> A BER quirk that DER forbids is a finding with an
 *       offset and a stable code, never a silent repair. What cannot be decoded (a
 *       {@code REAL}, a T.61 string) is marked as such instead of being guessed.</li>
 *   <li><strong>Hostile input is the normal case.</strong> A TLV walker is a classic fuzz
 *       target: length octets promise bytes that are not there, tags nest without end,
 *       indefinite lengths never terminate. Depth and element budgets are mandatory
 *       ({@link JsAsn1Limits}), every length is checked against the bytes that are really
 *       left, and the dump result has a hard character ceiling.</li>
 *   <li><strong>Two shapes of the same answer.</strong> {@code dump()} is for the eye (text in
 *       the dumpasn1/openssl style), {@code tree()}/{@code at()}/{@code value()} are for a
 *       script - the same split as {@code search.grep()} vs {@code search.find()} and
 *       {@code pdf.outlines()} vs {@code pdf.placement()}.</li>
 * </ul>
 *
 * <h3>Usage in JavaScript</h3>
 * <pre>{@code
 * var i = asn1.info("certs/x.pem");         // DER? how many elements? which findings?
 * var t = asn1.dump("certs/x.pem");         // the usual formatted form
 * var e = asn1.at("certs/x.pem", "0.1.2");  // one element, structured
 * var o = asn1.value("certs/x.pem", "0.1"); // the decoded value (OID as dotted string)
 * var n = asn1.oid("1.2.840.113549.1.1.11");// => sha256WithRSAEncryption
 * }</pre>
 */
public final class JsAsn1 {

    private static final Logger LOG = LoggerFactory.getLogger(JsAsn1.class);

    /** Classpath location of the built-in OID name table. */
    static final String OID_RESOURCE = "/asn1/oids.tsv";

    /** First line of a PEM block (RFC 7468). */
    private static final String PEM_BEGIN = "-----BEGIN ";

    /** Marker of the end of a PEM block. */
    private static final String PEM_END = "-----END";

    /** Characters of a text value that are shown before it is cut. */
    private static final int MAX_TEXT_VALUE = 200;

    /** Width of the header-hex column of the dump, in characters. */
    private static final int HEADER_COLUMN = 15;

    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    /** Universal tag numbers (X.680 Table 1) with the ASN.1 type name. */
    private static final Map<Integer, String> UNIVERSAL = universalNames();

    /** Universal types that DER requires to be constructed. */
    private static final Set<Integer> CONSTRUCTED_ONLY = Set.of(8,
            11, 16, 17, 29);

    /** Universal string types that BER may split into constructed chunks (X.690 8.21). */
    private static final Set<Integer> STRING_TYPES = Set.of(4, 12,
            18, 19, 20, 21,
            22, 25, 26, 27,
            28, 30);

    /** Universal types that are primitive in DER. */
    private static final Set<Integer> PRIMITIVE_ONLY = Set.of(1, 2,
            3, 4, 5, 6,
            9, 10, 12, 13,
            14, 18, 19, 20,
            21, 22, 23, 24,
            25, 26, 27, 28,
            30);

    /** The built-in OID table, read once (a classpath resource cannot change at runtime). */
    private static final AtomicReference<OidTable> BUILTIN = new AtomicReference<>();

    private JsAsn1() {
        // Utility class
    }

    // ========================================================================
    // Value types
    // ========================================================================

    /**
     * A resolved source.
     *
     * @param data the encoding bytes (the PEM payload for a PEM source)
     * @param display the name used in messages (a path, an archive display path or
     *        {@code "&lt;pem text&gt;"}), never an absolute path
     * @param pemBlocks number of PEM blocks found (0 for binary input)
     */
    public record Source(byte[] data, String display, int pemBlocks) {
    }

    /**
     * The options of one call, parsed strictly by {@link JsAsn1Args}.
     *
     * @param style {@code "dump"} (dumpasn1-like) or {@code "openssl"} (asn1parse-like)
     * @param strict fail on the first DER violation instead of reporting it
     * @param oids resolve object identifiers against the name table
     * @param hex {@code "first"} (maxValueBytes), {@code "none"} or {@code "all"}
     * @param times {@code "iso"} (ISO-8601 where the value is a time) or {@code "raw"}
     * @param maxDepth largest accepted nesting depth
     * @param maxElements largest accepted number of elements
     * @param maxValueBytes how many value bytes a dump line shows
     * @param oidTable optional project path of an additional {@code oid<TAB>name} table
     */
    public record Options(String style, boolean strict, boolean oids, String hex, String times,
            int maxDepth, int maxElements, int maxValueBytes, String oidTable) {

        /**
         * The defaults: dumpasn1 style, BER tolerated, OIDs named, 16 value bytes shown.
         *
         * @return the default options
         */
        static Options defaults() {
            return new Options("dump", false, true, "first", "iso",
                    JsAsn1Limits.DEFAULT_MAX_DEPTH, JsAsn1Limits.DEFAULT_MAX_ELEMENTS,
                    JsAsn1Limits.DEFAULT_MAX_VALUE_BYTES, null);
        }
    }

    /**
     * One finding of the parse.
     *
     * @param offset byte offset of the element the finding belongs to
     * @param code stable code, e.g. {@code "indefinite-length"} or {@code "set-not-sorted"}
     * @param message readable explanation
     * @param der true if the finding means "this is not DER"
     */
    public record Note(int offset, String code, String message, boolean der) {
    }

    /**
     * One TLV element. Offsets refer to the byte array the node was parsed from; the fields are
     * package-private for the dumpers and the tests of this package.
     */
    static final class Node {

        /** The bytes this node was read from. */
        final byte[] data;

        /** Offset of the first tag octet. */
        final int offset;

        /** Number of octets of tag plus length. */
        int headerLength;

        /** Offset of the first content octet. */
        int contentOffset;

        /** Number of content octets (without the end-of-contents marker). */
        int contentLength;

        /** Number of octets of the whole element, header and content. */
        int totalLength;

        /** 0 = universal, 1 = application, 2 = context-specific, 3 = private. */
        int tagClass;

        /** Tag number within the class. */
        int tagNumber;

        /** Whether the constructed bit is set. */
        boolean constructed;

        /** Whether the length was the indefinite form (BER). */
        boolean indefinite;

        /** Nesting depth, 0 for the top-level element. */
        int depth;

        /** Child elements of a constructed element (empty otherwise). */
        List<Node> children = List.of();

        /** The ASN.1 type name, e.g. {@code "SEQUENCE"} or {@code "CONTEXT [3]"}. */
        String name = "";

        /** The printable value, e.g. {@code "1.2.840.113549.1.1.11 (rsaEncryption)"}. */
        String text = "";

        /** The dotted OID, if this element is an OBJECT IDENTIFIER. */
        String oid;

        /** The OID's name from the table, if known. */
        String oidName;

        /** The number of unused bits of a BIT STRING. */
        Integer unusedBits;

        /** The decoded value: String, Long, Boolean or byte[]. */
        Object value;

        Node(byte[] data, int offset) {
            this.data = data;
            this.offset = offset;
        }

        /**
         * @return the offset behind the last octet of this element
         */
        int end() {
            return offset + totalLength;
        }

        /**
         * @return the offset behind the last content octet
         */
        int contentEnd() {
            return contentOffset + contentLength;
        }
    }

    /**
     * The result of one parse: the tree, the findings and the counters.
     */
    static final class Doc {

        final Node root;
        final List<Note> notes;
        final int elements;
        final int depth;
        final int trailingBytes;

        Doc(Node root, List<Note> notes, int elements, int depth, int trailingBytes) {
            this.root = root;
            this.notes = notes;
            this.elements = elements;
            this.depth = depth;
            this.trailingBytes = trailingBytes;
        }

        /**
         * @return true if nothing the parse saw breaks DER
         */
        boolean der() {
            for (Note note : notes) {
                if (note.der()) {
                    return false;
                }
            }
            return true;
        }
    }

    // ========================================================================
    // Sources
    // ========================================================================

    /**
     * Reads a source given as a project path, an archive display path or inline PEM text.
     * <p>
     * A string that starts with {@code -----BEGIN } is PEM <em>text</em>, everything else is a
     * path resolved with the rules of {@code fs} (no traversal, no absolute path outside the
     * project base, archive levels read from memory).
     * </p>
     *
     * @param pathOrPem the path or the PEM text
     * @return the source
     */
    static Source source(String pathOrPem) {
        if (pathOrPem == null || pathOrPem.isBlank()) {
            throw new JsUserRuntimeException("asn1: the source must not be empty - expected a path"
                    + " ('certs/x.der', 'app.ear#cert.der') or inline PEM text starting with"
                    + " '-----BEGIN '");
        }
        String trimmed = pathOrPem.trim();
        if (trimmed.regionMatches(true, 0, PEM_BEGIN, 0, PEM_BEGIN.length())) {
            return source(trimmed.getBytes(StandardCharsets.UTF_8), "<pem text>");
        }
        byte[] data = JsArchive.entryBytes(trimmed);
        return source(data, trimmed);
    }

    /**
     * Wraps raw bytes into a source, decoding PEM armour when the bytes carry it.
     *
     * @param raw the bytes
     * @param display the name used in messages
     * @return the source
     */
    static Source source(byte[] raw, String display) {
        if (raw == null) {
            throw new JsUserRuntimeException("asn1: the source of '" + display + "' is null");
        }
        if (raw.length > JsAsn1Limits.MAX_BYTES) {
            throw new JsUserRuntimeException("asn1: '" + display + "' has " + raw.length
                    + " bytes, exceeding the limit of " + JsAsn1Limits.MAX_BYTES
                    + " bytes (property " + JsAsn1Limits.PROP_PREFIX + "maxBytes)");
        }
        Source pem = fromPem(raw, display);
        if (pem != null) {
            return pem;
        }
        return new Source(raw, display, 0);
    }

    /**
     * Decodes PEM armour (RFC 7468). Only the first block is parsed; the number of blocks is
     * reported so a caller can see that it did not get all of them.
     *
     * @param raw the bytes, possibly PEM text
     * @param display the name used in messages
     * @return the decoded source, or null if the bytes are not PEM
     */
    private static Source fromPem(byte[] raw, String display) {
        if (raw.length < PEM_BEGIN.length()) {
            return null;
        }
        String head = new String(raw, 0, Math.min(raw.length, 512), StandardCharsets.ISO_8859_1);
        if (head.indexOf(PEM_BEGIN) < 0) {
            return null;
        }
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        List<byte[]> blocks = new ArrayList<>();
        int from = 0;
        while (true) {
            int begin = text.indexOf(PEM_BEGIN, from);
            if (begin < 0) {
                break;
            }
            int labelEnd = text.indexOf("-----", begin + PEM_BEGIN.length());
            if (labelEnd < 0) {
                throw new JsUserRuntimeException("asn1: the PEM block in '" + display
                        + "' has a broken '-----BEGIN' line");
            }
            String label = text.substring(begin + PEM_BEGIN.length(), labelEnd).trim();
            int end = text.indexOf(PEM_END, labelEnd + 5);
            if (end < 0) {
                throw new JsUserRuntimeException("asn1: the PEM block '" + label + "' in '"
                        + display + "' has no '-----END' line");
            }
            String body = text.substring(labelEnd + 5, end);
            try {
                blocks.add(Base64.getMimeDecoder().decode(body));
            } catch (IllegalArgumentException e) {
                throw new JsUserRuntimeException("asn1: the base64 payload of the PEM block '"
                        + label + "' in '" + display + "' is invalid: " + e.getMessage(), e);
            }
            from = end + PEM_END.length();
        }
        if (blocks.isEmpty()) {
            return null;
        }
        byte[] first = blocks.get(0);
        if (first.length > JsAsn1Limits.MAX_BYTES) {
            throw new JsUserRuntimeException("asn1: the PEM payload of '" + display + "' has "
                    + first.length + " bytes, exceeding the limit of " + JsAsn1Limits.MAX_BYTES
                    + " bytes (property " + JsAsn1Limits.PROP_PREFIX + "maxBytes)");
        }
        return new Source(first, display, blocks.size());
    }

    // ========================================================================
    // Parsing
    // ========================================================================

    /**
     * A read cursor over a slice of the source bytes.
     */
    private static final class Cursor {

        final byte[] data;
        int pos;
        final int end;

        Cursor(byte[] data, int pos, int end) {
            this.data = data;
            this.pos = pos;
            this.end = end;
        }

        /**
         * @return true if at least one byte is left
         */
        boolean has() {
            return pos < end;
        }

        /**
         * @return the number of bytes left
         */
        int remaining() {
            return end - pos;
        }

        /**
         * Reads one octet.
         *
         * @param what what was expected there (for the error message)
         * @return the octet, 0-255
         */
        int u8(String what) {
            if (pos >= end) {
                throw truncated(pos, what);
            }
            return data[pos++] & 0xff;
        }
    }

    /**
     * The state of one parse: options, findings and budgets.
     */
    private static final class Ctx {

        final Options options;
        final OidTable oids;
        final List<Note> notes = new ArrayList<>();
        int elements;
        int depth;

        Ctx(Options options, OidTable oids) {
            this.options = options;
            this.oids = oids;
        }

        /**
         * Records a finding.
         *
         * @param offset where it was seen
         * @param code stable code
         * @param message readable explanation
         * @param der whether it means "not DER"
         */
        void note(int offset, String code, String message, boolean der) {
            notes.add(new Note(offset, code, message, der));
        }

        /**
         * Records a DER violation, or fails when the caller asked for {@code strict}.
         *
         * @param offset where it was seen
         * @param code stable code
         * @param message readable explanation
         */
        void violation(int offset, String code, String message) {
            if (options.strict()) {
                throw new JsUserRuntimeException("asn1: DER violation at offset " + offset
                        + " (" + code + "): " + message + " - read it as BER by dropping"
                        + " {strict: true} instead");
            }
            note(offset, code, message, true);
        }
    }

    /**
     * Parses a source into a tree.
     *
     * @param source the bytes to read
     * @param options the options of the call
     * @return the document
     */
    static Doc parse(Source source, Options options) {
        byte[] data = source.data();
        if (data.length == 0) {
            throw new JsUserRuntimeException("asn1: '" + source.display() + "' is empty - there"
                    + " is no element to read (is this really DER?)");
        }
        Ctx ctx = new Ctx(options, oidTable(options));
        Node root = parseElement(new Cursor(data, 0, data.length), 0, ctx);
        int trailing = data.length - root.end();
        if (trailing > 0) {
            ctx.note(root.end(), "trailing-bytes", trailing + " byte(s) follow the top-level"
                    + " element and are ignored (concatenated structure or padding?)", false);
        }
        return new Doc(root, Collections.unmodifiableList(ctx.notes), ctx.elements, ctx.depth,
                trailing);
    }

    /**
     * Parses one element starting at the cursor position.
     *
     * @param c the cursor (advanced to the end of the element)
     * @param depth nesting depth of this element
     * @param ctx the parse state
     * @return the element
     */
    private static Node parseElement(Cursor c, int depth, Ctx ctx) {
        Options options = ctx.options;
        if (depth > options.maxDepth()) {
            throw new JsUserRuntimeException("asn1: nesting deeper than maxDepth="
                    + options.maxDepth() + " at offset " + c.pos + " - raise {maxDepth} up to "
                    + JsAsn1Limits.MAX_DEPTH);
        }
        ctx.elements++;
        if (ctx.elements > options.maxElements()) {
            throw new JsUserRuntimeException("asn1: more than maxElements=" + options.maxElements()
                    + " elements (at offset " + c.pos + ") - raise {maxElements} up to "
                    + JsAsn1Limits.MAX_ELEMENTS);
        }
        if (depth > ctx.depth) {
            ctx.depth = depth;
        }

        Node n = new Node(c.data, c.pos);
        n.depth = depth;
        int tagByte = c.u8("a tag");
        n.tagClass = (tagByte >> 6) & 0x03;
        n.constructed = (tagByte & 0x20) != 0;
        int tag = tagByte & 0x1f;
        if (tag == 0x1f) {
            tag = readHighTag(c, n);
        }
        n.tagNumber = tag;
        if (n.tagClass == 0 && tag == 0) {
            throw new JsUserRuntimeException("asn1: unexpected end-of-contents marker at offset "
                    + n.offset + " - it is only legal inside an indefinite-length element"
                    + " (X.690 8.1.5)");
        }
        n.name = nameOf(n);

        int lengthByte = c.u8("a length");
        int length = -1;
        if (lengthByte == 0x80) {
            n.indefinite = true;
        } else if (lengthByte == 0xff) {
            throw new JsUserRuntimeException("asn1: reserved length octet 0xFF at offset "
                    + (c.pos - 1) + " (X.690 8.1.3.5)");
        } else if ((lengthByte & 0x80) != 0) {
            int count = lengthByte & 0x7f;
            if (count > 4) {
                throw new JsUserRuntimeException("asn1: the length field at offset " + (c.pos - 1)
                        + " uses " + count + " octets - more than 4 is not supported (the value"
                        + " would exceed 2 GiB)");
            }
            if (c.remaining() < count) {
                throw truncated(c.pos, "the " + count + " length octets");
            }
            long value = 0;
            for (int i = 0; i < count; i++) {
                value = (value << 8) | (c.data[c.pos + i] & 0xff);
            }
            int firstOctet = c.data[c.pos] & 0xff;
            c.pos += count;
            if (value > Integer.MAX_VALUE - 8) {
                throw new JsUserRuntimeException("asn1: the length " + value + " at offset "
                        + n.offset + " exceeds the supported size");
            }
            if (count > 1 && firstOctet == 0x00) {
                ctx.violation(n.offset, "length-non-minimal",
                        "long-form length with a leading 0x00 octet");
            } else if (value < 0x80) {
                ctx.violation(n.offset, "length-non-minimal",
                        "long-form length for a value below 128 - DER requires the short form"
                        + " (X.690 10.1)");
            }
            length = (int) value;
        } else {
            length = lengthByte;
        }
        n.headerLength = c.pos - n.offset;

        if (n.indefinite) {
            parseIndefinite(c, n, depth, ctx);
        } else {
            if (c.remaining() < length) {
                throw new JsUserRuntimeException("asn1: the element at offset " + n.offset
                        + " declares " + length + " content octets, but only " + c.remaining()
                        + " byte(s) follow - is the file complete?");
            }
            n.contentOffset = c.pos;
            n.contentLength = length;
            n.totalLength = n.headerLength + length;
            if (n.constructed) {
                n.children = parseChildren(new Cursor(c.data, n.contentOffset, n.contentEnd()),
                        depth, ctx);
            }
            c.pos += length;
        }
        checkConstruction(n, ctx);
        decode(n, ctx);
        derChecks(n, ctx);
        return n;
    }

    /**
     * Reads the tag number of the high-tag-number form (X.690 8.1.2.4).
     *
     * @param c the cursor, positioned at the first subsequent octet
     * @param n the element the tag belongs to
     * @return the tag number
     */
    private static int readHighTag(Cursor c, Node n) {
        int tag = 0;
        int count = 0;
        while (true) {
            int b = c.u8("a tag number octet");
            if (count == 0 && b == 0x80) {
                throw new JsUserRuntimeException("asn1: the high-tag-number form at offset "
                        + n.offset + " starts with 0x80, which X.690 8.1.2.4.2 forbids (the tag"
                        + " number would have a leading zero)");
            }
            if (tag > (Integer.MAX_VALUE >> 7)) {
                throw new JsUserRuntimeException("asn1: the tag number at offset " + n.offset
                        + " is too large to read");
            }
            tag = (tag << 7) | (b & 0x7f);
            count++;
            if ((b & 0x80) == 0) {
                return tag;
            }
            if (count > 5) {
                throw new JsUserRuntimeException("asn1: the tag number at offset " + n.offset
                        + " uses more than 5 octets");
            }
        }
    }

    /**
     * Reads the children of an indefinite-length element until the end-of-contents marker.
     *
     * @param c the cursor, positioned at the first content octet
     * @param n the element
     * @param depth nesting depth of the element
     * @param ctx the parse state
     */
    private static void parseIndefinite(Cursor c, Node n, int depth, Ctx ctx) {
        if (!n.constructed) {
            throw new JsUserRuntimeException("asn1: indefinite length on the primitive element"
                    + " at offset " + n.offset + " - X.690 8.1.3.2 requires the constructed form");
        }
        ctx.note(n.offset, "indefinite-length",
                "indefinite length (BER, X.690 8.1.3.2) - DER requires a definite length", true);
        n.contentOffset = c.pos;
        List<Node> children = new ArrayList<>();
        while (true) {
            if (c.remaining() >= 2 && c.data[c.pos] == 0 && c.data[c.pos + 1] == 0) {
                c.pos += 2;
                break;
            }
            if (!c.has()) {
                throw new JsUserRuntimeException("asn1: the indefinite-length element at offset "
                        + n.offset + " is not terminated by an end-of-contents marker"
                        + " (00 00) - is the file complete?");
            }
            Node child = parseElement(c, depth + 1, ctx);
            children.add(child);
            if (child.totalLength <= 0) {
                throw new JsUserRuntimeException("asn1: no progress at offset " + child.offset
                        + " (length 0 inside an indefinite-length element)");
            }
        }
        n.children = Collections.unmodifiableList(children);
        n.contentLength = c.pos - 2 - n.contentOffset;
        n.totalLength = c.pos - n.offset;
    }

    /**
     * Parses the children of a constructed element with a definite length.
     *
     * @param c the cursor over the content octets
     * @param depth nesting depth of the parent
     * @param ctx the parse state
     * @return the children
     */
    private static List<Node> parseChildren(Cursor c, int depth, Ctx ctx) {
        List<Node> children = new ArrayList<>();
        while (c.has()) {
            Node child = parseElement(c, depth + 1, ctx);
            children.add(child);
            if (child.totalLength <= 0) {
                throw new JsUserRuntimeException("asn1: no progress offset " + child.offset);
            }
        }
        return Collections.unmodifiableList(children);
    }

    // ========================================================================
    // Decoding
    // ========================================================================

    /**
     * Decodes the value of a primitive element into {@link Node#value} and {@link Node#text}.
     *
     * @param n the element
     * @param ctx the parse state (options and OID table)
     */
    private static void decode(Node n, Ctx ctx) {
        if (n.constructed) {
            return;
        }
        Options options = ctx.options;
        byte[] data = n.data;
        int start = n.contentOffset;
        int length = n.contentLength;
        int tag = n.tagClass == 0 ? n.tagNumber : -1;

        if (tag == 1) {
            boolean value = length == 1 && data[start] != 0;
            n.value = value;
            n.text = value ? "TRUE" : "FALSE";
            return;
        }
        if (tag == 2 || tag == 10) {
            if (length == 0) {
                n.text = "";
                return;
            }
            BigInteger number = new BigInteger(Arrays.copyOfRange(data, start, start + length));
            String decimal = number.toString();
            n.text = decimal;
            n.value = number.bitLength() < 63 ? Long.valueOf(number.longValue()) : decimal;
            return;
        }
        if (tag == 3) {
            if (length == 0) {
                n.text = "";
                return;
            }
            int unused = data[start] & 0xff;
            n.unusedBits = unused;
            int payload = length - 1;
            n.value = payload > 0
                    ? Arrays.copyOfRange(data, start + 1, start + 1 + payload) : new byte[0];
            n.text = payload > 0 ? preview(data, start + 1, payload, options) : "(no bits)";
            if (unused != 0) {
                n.text = n.text + " (" + unused + " unused bit" + (unused == 1 ? "" : "s") + ")";
            }
            return;
        }
        if (tag == 4) {
            n.value = Arrays.copyOfRange(data, start, start + length);
            n.text = preview(data, start, length, options);
            return;
        }
        if (tag == 5) {
            n.text = "";
            return;
        }
        if (tag == 6 || tag == 13) {
            String dotted = decodeOid(data, start, length, tag == 13);
            if (dotted == null) {
                n.text = preview(data, start, length, options);
                return;
            }
            n.oid = dotted;
            n.value = dotted;
            String name = tag == 6 && options.oids() ? ctx.oids.name(dotted) : null;
            if (name != null) {
                n.oidName = name;
                n.text = dotted + " (" + name + ")";
            } else {
                n.text = dotted;
            }
            return;
        }
        if (tag == 12) {
            String text = new String(data, start, length, StandardCharsets.UTF_8);
            n.value = text;
            n.text = quote(text);
            return;
        }
        if (tag == 18 || tag == 19 || tag == 22 || tag == 26) {
            String text = new String(data, start, length, StandardCharsets.ISO_8859_1);
            n.value = text;
            n.text = quote(text);
            return;
        }
        if (tag == 20 || tag == 7 || tag == 21 || tag == 25 || tag == 27) {
            String text = new String(data, start, length, StandardCharsets.ISO_8859_1);
            n.value = text;
            n.text = quote(text);
            if (tag == 20) {
                n.text = n.text + " (T.61 read as latin-1)";
            }
            return;
        }
        if (tag == 28) {
            String text = utf32be(data, start, length);
            if (text != null) {
                n.value = text;
                n.text = quote(text);
                return;
            }
            n.text = preview(data, start, length, options);
            return;
        }
        if (tag == 30) {
            String text = new String(data, start, length, StandardCharsets.UTF_16BE);
            n.value = text;
            n.text = quote(text);
            return;
        }
        if (tag == 23 || tag == 24) {
            String raw = new String(data, start, length, StandardCharsets.ISO_8859_1);
            String iso = "iso".equals(options.times()) ? isoTime(raw) : null;
            n.value = iso != null ? iso : raw;
            n.text = iso != null ? iso : quote(raw);
            return;
        }
        if (tag == 9) {
            n.value = Arrays.copyOfRange(data, start, start + length);
            n.text = preview(data, start, length, options) + " (REAL is not decoded)";
            return;
        }
        n.value = Arrays.copyOfRange(data, start, start + length);
        n.text = preview(data, start, length, options);
    }

    /**
     * Decodes an OBJECT IDENTIFIER (X.690 8.19) into its dotted form.
     *
     * @param data the bytes
     * @param start first content octet
     * @param length number of content octets
     * @param relative true for a RELATIVE-OID (no folding of the first two arcs)
     * @return the dotted form, or null if the encoding is not a sequence of sub-identifiers
     */
    private static String decodeOid(byte[] data, int start, int length, boolean relative) {
        if (length == 0) {
            return null;
        }
        List<Long> arcs = new ArrayList<>();
        long value = 0;
        boolean pending = false;
        for (int i = 0; i < length; i++) {
            int b = data[start + i] & 0xff;
            if (value > (Long.MAX_VALUE >> 7)) {
                return null;
            }
            value = (value << 7) | (b & 0x7f);
            pending = (b & 0x80) != 0;
            if (!pending) {
                if (!relative && arcs.isEmpty()) {
                    long first = value < 40 ? 0 : (value < 80 ? 1 : 2);
                    arcs.add(first);
                    arcs.add(value - first * 40);
                } else {
                    arcs.add(value);
                }
                value = 0;
            }
        }
        if (pending) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arcs.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(arcs.get(i).longValue());
        }
        return sb.toString();
    }

    /**
     * Decodes a UTF-32BE string (UniversalString).
     *
     * @param data the bytes
     * @param start first content octet
     * @param length number of content octets
     * @return the text, or null if the length is not a multiple of four
     */
    private static String utf32be(byte[] data, int start, int length) {
        if (length % 4 != 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder(length / 4);
        for (int i = start; i + 3 < start + length; i += 4) {
            int codePoint = ((data[i] & 0xff) << 24) | ((data[i + 1] & 0xff) << 16)
                    | ((data[i + 2] & 0xff) << 8) | (data[i + 3] & 0xff);
            if (codePoint < 0 || codePoint > Character.MAX_CODE_POINT) {
                return null;
            }
            sb.appendCodePoint(codePoint);
        }
        return sb.toString();
    }

    /**
     * Rewrites a UTCTime/GeneralizedTime value as ISO-8601 (best effort, no calendar checks).
     *
     * @param raw the encoded value
     * @return the ISO form, or null if the value does not have the expected shape
     */
    private static String isoTime(String raw) {
        String text = raw.trim();
        String zone = "";
        if (text.endsWith("Z")) {
            zone = "Z";
            text = text.substring(0, text.length() - 1);
        } else {
            int at = Math.max(text.indexOf('+'), text.indexOf('-'));
            if (at > 0) {
                zone = text.substring(at);
                text = text.substring(0, at);
            }
        }
        String fraction = "";
        int dot = text.indexOf('.');
        if (dot >= 0) {
            fraction = text.substring(dot + 1);
            text = text.substring(0, dot);
        }
        if (text.isEmpty() || !text.chars().allMatch(Character::isDigit)) {
            return null;
        }
        int year;
        String rest;
        if (text.length() == 12) {
            int yy = Integer.parseInt(text.substring(0, 2));
            year = yy < 50 ? 2000 + yy : 1900 + yy;
            rest = text.substring(2);
        } else if (text.length() >= 14) {
            year = Integer.parseInt(text.substring(0, 4));
            rest = text.substring(4);
        } else {
            return null;
        }
        if (rest.length() < 10) {
            return null;
        }
        StringBuilder sb = new StringBuilder(24);
        sb.append(String.format(Locale.ROOT, "%04d", year));
        sb.append('-').append(rest, 0, 2);
        sb.append('-').append(rest, 2, 4);
        sb.append('T').append(rest, 4, 6);
        sb.append(':').append(rest, 6, 8);
        sb.append(':').append(rest, 8, 10);
        if (!fraction.isEmpty()) {
            sb.append('.').append(fraction);
        }
        sb.append(zone);
        return sb.toString();
    }

    // ========================================================================
    // DER checks
    // ========================================================================

    /**
     * Checks the form requirements that DER adds to BER (X.690 clause 11) and reports the
     * deviations as findings.
     *
     * @param n the element
     * @param ctx the parse state
     */
    private static void derChecks(Node n, Ctx ctx) {
        if (n.tagClass != 0) {
            return;
        }
        if (n.tagNumber == 17 && n.constructed) {
            checkSetOrder(n, ctx);
        }
        if (n.constructed) {
            return;
        }
        byte[] data = n.data;
        int start = n.contentOffset;
        int length = n.contentLength;
        if (n.tagNumber == 1) {
            if (length != 1) {
                ctx.violation(n.offset, "boolean-length", "BOOLEAN with " + length
                        + " content octet(s), DER requires exactly 1");
            } else {
                int value = data[start] & 0xff;
                if (value != 0x00 && value != 0xff) {
                    ctx.violation(n.offset, "boolean-value", "BOOLEAN value 0x" + hex(data, start, 1)
                            + " - BER allows any non-zero octet, DER requires 0xFF for TRUE");
                }
            }
        } else if (n.tagNumber == 2 || n.tagNumber == 10) {
            if (length == 0) {
                ctx.violation(n.offset, "integer-empty", n.name + " without content octets");
            } else if (length > 1) {
                int first = data[start] & 0xff;
                int second = data[start + 1] & 0xff;
                if ((first == 0x00 && (second & 0x80) == 0)
                        || (first == 0xff && (second & 0x80) != 0)) {
                    ctx.violation(n.offset, "integer-non-minimal", n.name + " with a redundant"
                            + " leading octet 0x" + hex(data, start, 1)
                            + " - DER requires the shortest form (X.690 8.3.2)");
                }
            }
        } else if (n.tagNumber == 3) {
            if (length == 0) {
                ctx.violation(n.offset, "bit-string-empty", "BIT STRING without the unused-bits"
                        + " octet");
            } else {
                int unused = data[start] & 0xff;
                if (unused > 7) {
                    ctx.violation(n.offset, "bit-string-unused", "BIT STRING declares " + unused
                            + " unused bits, more than 7");
                } else if (unused > 0 && length > 1) {
                    int last = data[start + length - 1] & 0xff;
                    if ((last & ((1 << unused) - 1)) != 0) {
                        ctx.violation(n.offset, "bit-string-padding", "BIT STRING has non-zero"
                                + " padding bits (X.690 11.2.1)");
                    }
                }
            }
        } else if (n.tagNumber == 5) {
            if (length != 0) {
                ctx.violation(n.offset, "null-content", "NULL with " + length + " content octet(s)");
            }
        } else if (n.tagNumber == 23) {
            String raw = new String(data, start, length, StandardCharsets.ISO_8859_1);
            if (!raw.matches("\\d{12}Z")) {
                ctx.violation(n.offset, "utctime-form", "UTCTime '" + raw + "' - DER requires"
                        + " YYMMDDHHMMSSZ (seconds, no offset, X.690 11.8)");
            }
        } else if (n.tagNumber == 24) {
            String raw = new String(data, start, length, StandardCharsets.ISO_8859_1);
            if (!raw.matches("\\d{14}(\\.\\d*[1-9])?Z")) {
                ctx.violation(n.offset, "generalizedtime-form", "GeneralizedTime '" + raw + "' -"
                        + " DER requires YYYYMMDDHHMMSS[.fraction]Z, fraction without trailing"
                        + " zeros (X.690 11.7)");
            }
        }
    }

    /**
     * Checks whether the children of a SET / SET OF are sorted as DER requires (X.690 11.6).
     *
     * @param n the SET element
     * @param ctx the parse state
     */
    private static void checkSetOrder(Node n, Ctx ctx) {
        for (int i = 1; i < n.children.size(); i++) {
            if (compareEncoding(n.children.get(i - 1), n.children.get(i)) > 0) {
                ctx.violation(n.offset, "set-not-sorted", "SET/SET OF is not sorted ascending at"
                        + " child " + i + " (offset " + n.children.get(i).offset + ") - DER"
                        + " requires the encoded elements in ascending order (X.690 11.6)");
            }
        }
    }

    /**
     * Compares the encodings of two elements octet by octet, unsigned.
     *
     * @param a first element
     * @param b second element
     * @return negative, zero or positive as a sorts before, equal to or after b
     */
    private static int compareEncoding(Node a, Node b) {
        int shared = Math.min(a.totalLength, b.totalLength);
        for (int i = 0; i < shared; i++) {
            int x = a.data[a.offset + i] & 0xff;
            int y = b.data[b.offset + i] & 0xff;
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        return Integer.compare(a.totalLength, b.totalLength);
    }

    /**
     * Reports a constructed/primitive form that DER forbids.
     * <p>
     * The rule set is the universal one (X.690 clause 8 and 10): which form a type must take is
     * only defined for the universal class. An application, context-specific or private tag says
     * nothing here - {@code CONTEXT [3]} shares its number with {@code BIT STRING}, and an
     * explicit tag is constructed by definition. Applying the universal table without this guard
     * turns the {@code [3]} extension of every real certificate into a false finding.
     * </p>
     *
     * @param n the element
     * @param ctx the parse state
     */
    private static void checkConstruction(Node n, Ctx ctx) {
        if (n.tagClass != 0) {
            return;
        }
        if (n.constructed && STRING_TYPES.contains(n.tagNumber)) {
            ctx.violation(n.offset, "constructed-string", "a primitive string type in the"
                    + " constructed form (BER chunking, X.690 8.21) - DER requires the primitive"
                    + " form");
        } else if (n.constructed && PRIMITIVE_ONLY.contains(n.tagNumber)) {
            ctx.violation(n.offset, "constructed-primitive", n.name + " is primitive in DER but"
                    + " was encoded as constructed");
        } else if (!n.constructed && CONSTRUCTED_ONLY.contains(n.tagNumber)) {
            ctx.violation(n.offset, "primitive-constructed", n.name + " is constructed in DER but"
                    + " was encoded as primitive");
        }
    }

    // ========================================================================
    // The JS API
    // ========================================================================

    /**
     * @return the help text of {@code asn1.help()}
     */
    static String help() {
        return """
                JS ASN.1 API (namespace 'asn1')
                ===============================

                Read-only ASN.1: what is in these bytes? The module reads the ENCODING of
                ITU-T X.690 (BER, with the DER/CER restrictions reported as findings) - not
                the NOTATION of X.680. No schema is needed and none is consulted, so no
                field is named; a schema-driven decoder would be a different module.

                asn1.info(source[, options])
                    What is it? Returns {source, bytes, format: DER|BER|PEM, der, elements,
                    maxDepth, trailingBytes, top: {name, constructed, length, indefinite},
                    notes: [{offset, code, message, der}], oidNames}.
                    der is false as soon as one finding breaks DER (indefinite length,
                    non-minimal length, unsorted SET, ...). Start here: an object that only
                    LOOKS like DER is the dangerous case, and info answers it in one call.

                asn1.dump(source[, options])
                    The usual formatted form as text - one line per element with its byte
                    offset, the tag, the length and the value. style: 'dump' (dumpasn1-like,
                    default) or 'openssl' (asn1parse-like columns). The header line says how
                    many bytes and elements were read and whether the result is DER; the
                    findings follow as '# note @offset code: message' lines.

                asn1.tree(source[, options])
                    The same data structured: one object per element with offset,
                    headerLength, contentLength, totalLength, depth, path, tag {class, number,
                    name, constructed}, indefinite, text, oid, oidName, unusedBits and a
                    children array. This is what a script loops over.

                asn1.at(source, path[, options])
                    One element of the tree, addressed by
                      '0.1.2'   child indices (the top-level element is '0')
                      '@33'     byte offset, decimal; '@0x21' is hex
                      '' or '.' the top-level element
                    Returns the tree() object of that element, with path.

                asn1.value(source, path[, options])
                    The decoded value of a PRIMITIVE element: INTEGER/ENUMERATED as a number
                    (a decimal string when it does not fit into 53 bits), OBJECT IDENTIFIER
                    as a dotted string, BOOLEAN as true/false, OCTET STRING and BIT STRING as
                    a Uint8Array (the unused-bits octet is dropped), strings as text,
                    UTCTime/GeneralizedTime as text (ISO-8601 unless {times: 'raw'}).
                    A constructed element has no value - at()/tree() show its children.

                asn1.bytes(source, path[, options])
                    The content octets of a primitive element as a Uint8Array - e.g. the
                    SubjectPublicKeyInfo inside a certificate's BIT STRING. Same rule for
                    BIT STRING: the unused-bits octet is dropped.

                asn1.oid(dotted)          one OID: {oid, name, known}
                asn1.oids(prefix[, max])  entries of the name table starting with prefix

                --- source ---
                A path ('certs/x.der'), an archive display path
                ('app.ear#cert.der', nothing is extracted), a Uint8Array, or PEM TEXT: a
                string that starts with '-----BEGIN ' is decoded as PEM (RFC 7468), and a
                PEM FILE is recognised by its first bytes. Of several PEM blocks the first
                is read; info() reports how many there were.

                --- options (all optional; unknown keys are rejected) ---
                  style:         'dump' (default) | 'openssl'
                  strict:        false (default) - read BER and report the DER violations;
                                 true - fail on the first violation
                  oids:          true (default) - resolve OIDs to names
                  hex:           'first' (default, maxValueBytes per value) | 'none' | 'all'
                  times:         'iso' (default) | 'raw'
                  maxDepth:      32 (default), at most 512
                  maxElements:   20000 (default), at most 1000000
                  maxValueBytes: 16 (default) - value bytes shown per dump line
                  oidTable:      project path of extra lines 'oid<TAB>name' (merged over the
                                 built-in table, e.g. for a vendor's own OIDs)

                --- what is decoded, and what is not ---
                Decoded: BOOLEAN, INTEGER, ENUMERATED, BIT STRING, OCTET STRING, NULL,
                OBJECT IDENTIFIER, RELATIVE-OID, UTF8String, PrintableString, IA5String,
                VisibleString, NumericString, BMPString, UniversalString, UTCTime,
                GeneralizedTime, and the latin-1 string types (T.61 is read as latin-1 and
                says so). NOT decoded on purpose: REAL (shown as octets and marked), EXTERNAL,
                EMBEDDED PDV and CHARACTER STRING (children only). A constructed OCTET STRING
                (BER chunking) is reported as such and its chunks are shown as children.

                --- findings (notes) ---
                Stable codes, each with an offset: indefinite-length, length-non-minimal,
                boolean-length, boolean-value, integer-empty, integer-non-minimal,
                bit-string-empty, bit-string-unused, bit-string-padding, null-content,
                utctime-form, generalizedtime-form, set-not-sorted, constructed-string,
                constructed-primitive, primitive-constructed, trailing-bytes. A finding that
                breaks DER carries der: true - and nothing is repaired silently.

                --- limits ---
                Properties (start-up, invalid values abort): mcp.js.asn1.maxBytes (16 MiB),
                mcp.js.asn1.maxElements (1000000), mcp.js.asn1.maxDepth (512),
                mcp.js.asn1.maxTextChars (1 MiB - the ceiling of one dump result).
                Hostile input is the normal case for a TLV reader: the length octets are
                always checked against the bytes that are really there, the depth and the
                element count are counted, and the dump result is cut with a note instead of
                growing unbounded.

                --- examples ---
                  asn1.info("certs/x.pem");
                  asn1.dump("certs/x.pem", {style: 'openssl'});
                  asn1.value("certs/x.der", "0.1");          // signature algorithm OID
                  asn1.at("certs/x.der", "@0x21");           // the element at byte 33
                  asn1.bytes("certs/x.der", "0.6.1");        // a BIT STRING's payload
                  asn1.oids("1.2.840.113549.1.1");           // the PKCS#1 OIDs
                """;
    }

    /**
     * Implements {@code asn1.info(source, options)}.
     *
     * @param source the bytes
     * @param options the options
     * @return the summary as a map
     */
    static Map<String, Object> info(Source source, Options options) {
        Doc doc = parse(source, options);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", source.display());
        result.put("bytes", source.data().length);
        result.put("format", source.pemBlocks() > 0 ? "PEM" : (doc.der() ? "DER" : "BER"));
        result.put("der", doc.der());
        result.put("elements", doc.elements);
        result.put("maxDepth", doc.depth);
        result.put("trailingBytes", doc.trailingBytes);
        Map<String, Object> top = new LinkedHashMap<>();
        top.put("name", doc.root.name);
        top.put("constructed", doc.root.constructed);
        top.put("indefinite", doc.root.indefinite);
        top.put("length", doc.root.contentLength);
        result.put("top", top);
        if (source.pemBlocks() > 0) {
            result.put("pemBlocks", source.pemBlocks());
        }
        OidTable table = oidTable(options);
        result.put("oidNames", table.size());
        if (!table.ok()) {
            result.put("oidTableError", table.error());
        }
        List<Object> notes = new ArrayList<>();
        for (Note note : doc.notes) {
            notes.add(noteMap(note));
        }
        result.put("notes", notes);
        return result;
    }

    /**
     * Implements {@code asn1.dump(source, options)}.
     *
     * @param source the bytes
     * @param options the options
     * @return the formatted text
     */
    static String dump(Source source, Options options) {
        Doc doc = parse(source, options);
        StringBuilder sb = new StringBuilder(8192);
        sb.append("# asn1.dump ").append(source.display()).append(", ")
                .append(source.data().length).append(" bytes, ")
                .append(doc.der() ? "DER" : "BER").append(", ")
                .append(doc.elements).append(" element(s), depth ").append(doc.depth);
        if (source.pemBlocks() > 0) {
            sb.append(", ").append(source.pemBlocks()).append(" PEM block(s), first shown");
        }
        sb.append('\n');
        if ("openssl".equals(options.style())) {
            appendOpensslLines(doc, sb);
        } else {
            appendDumpLines(doc, sb, source);
        }
        for (Note note : doc.notes) {
            if (!appendLine(sb, "# " + (note.der() ? "not DER " : "note ") + "@" + note.offset()
                    + " " + note.code() + ": " + note.message())) {
                break;
            }
        }
        if (sb.length() > JsAsn1Limits.MAX_TEXT_CHARS) {
            sb.setLength(JsAsn1Limits.MAX_TEXT_CHARS);
            sb.append("\n# ... output truncated at ").append(JsAsn1Limits.MAX_TEXT_CHARS)
                    .append(" characters (property ").append(JsAsn1Limits.PROP_PREFIX)
                    .append("maxTextChars)\n");
        }
        return sb.toString();
    }

    /**
     * Appends one line of a dump, honouring the output ceiling.
     *
     * @param sb the target
     * @param line the line (without the newline)
     * @return false when the ceiling is reached (stop appending)
     */
    private static boolean appendLine(StringBuilder sb, String line) {
        if (sb.length() > JsAsn1Limits.MAX_TEXT_CHARS) {
            return false;
        }
        sb.append(line).append('\n');
        return true;
    }

    /**
     * Appends the dumpasn1-like lines.
     *
     * @param doc the document
     * @param sb the target
     * @param source the source (for the element count in the header)
     */
    private static void appendDumpLines(Doc doc, StringBuilder sb, Source source) {
        int width = Math.max(4, Integer.toString(source.data().length).length());
        List<Node> flat = new ArrayList<>();
        flatten(doc.root, flat);
        for (Node n : flat) {
            StringBuilder line = new StringBuilder(64);
            line.append(String.format(Locale.ROOT, "%" + width + "d %-" + HEADER_COLUMN + "s ",
                    n.offset, headerHex(n)));
            for (int i = 0; i < n.depth; i++) {
                line.append("  ");
            }
            line.append(n.name);
            if (n.indefinite) {
                line.append(" (indefinite)");
            } else if (n.constructed) {
                int count = n.children.size();
                line.append(" (").append(count).append(count == 1 ? " element)" : " elements)");
            } else if (!n.text.isEmpty()) {
                line.append(' ').append(n.text);
            }
            if (!appendLine(sb, line.toString())) {
                return;
            }
        }
    }

    /**
     * Appends the asn1parse-like lines: {@code offset:d=depth hl=len l=length cons|prim: NAME}.
     *
     * @param doc the document
     * @param sb the target
     */
    private static void appendOpensslLines(Doc doc, StringBuilder sb) {
        List<Node> flat = new ArrayList<>();
        flatten(doc.root, flat);
        for (Node n : flat) {
            String length = n.indefinite ? "indef" : Integer.toString(n.contentLength);
            StringBuilder line = new StringBuilder(72);
            line.append(String.format(Locale.ROOT, "%5d:d=%d  hl=%d l=%4s %s: %-17s",
                    n.offset, n.depth,
                    n.headerLength, length,
                    n.constructed ? "cons" : "prim", n.name));
            if (!n.constructed && !n.text.isEmpty()) {
                line.append(':').append(n.text);
            }
            if (!appendLine(sb, line.toString())) {
                return;
            }
        }
    }

    /**
     * Collects the elements of a subtree in document order.
     *
     * @param node the root of the subtree
     * @param out the target list
     */
    private static void flatten(Node node, List<Node> out) {
        out.add(node);
        for (Node child : node.children) {
            flatten(child, out);
        }
    }

    /**
     * Implements {@code asn1.tree(source, options)}.
     *
     * @param source the bytes
     * @param options the options
     * @return a one-element list holding the top-level element (with its children)
     */
    static List<Map<String, Object>> tree(Source source, Options options) {
        Doc doc = parse(source, options);
        List<Map<String, Object>> result = new ArrayList<>(1);
        result.add(nodeMap(doc.root, "0"));
        return result;
    }

    /**
     * Implements {@code asn1.at(source, path, options)}.
     *
     * @param source the bytes
     * @param path the element path
     * @param options the options
     * @return the element as a map
     */
    static Map<String, Object> at(Source source, String path, Options options) {
        Doc doc = parse(source, options);
        Selection selection = select(doc, path);
        return nodeMap(selection.node(), selection.path());
    }

    /**
     * Implements {@code asn1.value(source, path, options)}.
     *
     * @param source the bytes
     * @param path the element path
     * @param options the options
     * @return the decoded value (String, Long, Boolean, byte[] or null)
     */
    static Object value(Source source, String path, Options options) {
        Doc doc = parse(source, options);
        Selection selection = select(doc, path);
        Node n = selection.node();
        if (n.constructed) {
            throw new JsUserRuntimeException("asn1.value: the element at '" + selection.path()
                    + "' is " + n.name + " with " + n.children.size() + " child element(s) and"
                    + " has no value of its own - use asn1.at() or asn1.tree()");
        }
        return n.value;
    }

    /**
     * Implements {@code asn1.bytes(source, path, options)}.
     *
     * @param source the bytes
     * @param path the element path
     * @param options the options
     * @return the content octets (a BIT STRING without its unused-bits octet)
     */
    static byte[] contentBytes(Source source, String path, Options options) {
        Doc doc = parse(source, options);
        Selection selection = select(doc, path);
        Node n = selection.node();
        if (n.constructed) {
            throw new JsUserRuntimeException("asn1.bytes: the element at '" + selection.path()
                    + "' is " + n.name + " (constructed) and has no content octets of its own -"
                    + " address a child instead");
        }
        int skip = n.tagClass == 0 && n.tagNumber == 3 && n.contentLength > 0 ? 1 : 0;
        return Arrays.copyOfRange(n.data, n.contentOffset + skip, n.contentEnd());
    }

    /**
     * Implements {@code asn1.oid(dotted)}.
     *
     * @param dotted the object identifier
     * @return what the name table knows about it
     */
    static Map<String, Object> oid(String dotted) {
        String text = dotted == null ? "" : dotted.trim();
        if (!text.matches("[0-9]+(\\.[0-9]+)*")) {
            throw new IllegalArgumentException("asn1.oid(dotted): '" + dotted + "' is not an"
                    + " object identifier - expected a dotted form like '1.2.840.113549.1.1.11'");
        }
        String name = oidTable(Options.defaults()).name(text);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("oid", text);
        result.put("name", name);
        result.put("known", name != null);
        return result;
    }

    /**
     * Implements {@code asn1.oids(prefix, max)}.
     *
     * @param prefix the prefix of the OIDs to list (null or empty for all)
     * @param max the maximum number of hits
     * @return the matching table entries in table order
     */
    static List<Map<String, Object>> oids(String prefix, int max) {
        String wanted = prefix == null ? "" : prefix.trim();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, String> entry : oidTable(Options.defaults()).entries().entrySet()) {
            if (!wanted.isEmpty() && !entry.getKey().startsWith(wanted)) {
                continue;
            }
            if (result.size() >= max) {
                break;
            }
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("oid", entry.getKey());
            hit.put("name", entry.getValue());
            result.add(hit);
        }
        return result;
    }

    /**
     * Converts a node (and recursively its children) into the JS-facing map shape.
     *
     * @param n the element
     * @param path the element path
     * @return the map
     */
    private static Map<String, Object> nodeMap(Node n, String path) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("path", path);
        map.put("offset", n.offset);
        map.put("headerLength", n.headerLength);
        map.put("contentLength", n.contentLength);
        map.put("totalLength", n.totalLength);
        map.put("depth", n.depth);
        map.put("indefinite", n.indefinite);
        Map<String, Object> tag = new LinkedHashMap<>();
        tag.put("class", className(n.tagClass));
        tag.put("number", n.tagNumber);
        tag.put("name", n.name);
        tag.put("constructed", n.constructed);
        map.put("tag", tag);
        if (n.oid != null) {
            map.put("oid", n.oid);
        }
        if (n.oidName != null) {
            map.put("oidName", n.oidName);
        }
        if (n.unusedBits != null) {
            map.put("unusedBits", n.unusedBits);
        }
        if (!n.text.isEmpty()) {
            map.put("text", n.text);
        }
        if (n.value instanceof byte[] bytes) {
            map.put("valueBytes", bytes.length);
        }
        if (!n.children.isEmpty()) {
            List<Object> children = new ArrayList<>(n.children.size());
            for (int i = 0; i < n.children.size(); i++) {
                children.add(nodeMap(n.children.get(i), path + "." + i));
            }
            map.put("children", children);
        }
        return map;
    }

    /**
     * Converts a finding into the JS-facing map shape.
     *
     * @param note the finding
     * @return the map
     */
    private static Map<String, Object> noteMap(Note note) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("offset", note.offset());
        map.put("code", note.code());
        map.put("message", note.message());
        map.put("der", note.der());
        return map;
    }

    // ========================================================================
    // Element selection
    // ========================================================================

    /**
     * An addressed element and the canonical path it was reached by.
     *
     * @param node the element
     * @param path the canonical path (e.g. {@code "0.1.2"})
     */
    private record Selection(Node node, String path) {
    }

    /**
     * Resolves an element path.
     *
     * @param doc the parsed document
     * @param path {@code "0.1.2"}, {@code "@33"}, {@code "@0x21"} or empty for the top level
     * @return the selection
     */
    private static Selection select(Doc doc, String path) {
        if (path == null || path.isBlank()) {
            return new Selection(doc.root, "0");
        }
        String text = path.trim();
        if (".".equals(text) || "/".equals(text) || "$".equals(text)) {
            return new Selection(doc.root, "0");
        }
        if (text.startsWith("@")) {
            int offset = parseOffset(text.substring(1));
            Node found = findByOffset(doc.root, offset);
            if (found == null) {
                throw new JsUserRuntimeException("asn1: no element begins at byte offset " + offset
                        + " - asn1.dump() shows the offsets, or address a child path like '0.1.2'");
            }
            return new Selection(found, "0" + pathOf(doc.root, found));
        }
        Node node = doc.root;
        StringBuilder canonical = new StringBuilder("0");
        List<String> parts = new ArrayList<>();
        for (String part : text.replace('/', '.').split("\\.")) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        if (parts.isEmpty()) {
            return new Selection(doc.root, "0");
        }
        if (!"0".equals(parts.get(0))) {
            throw new JsUserRuntimeException("asn1: '" + path + "' must start at the top-level"
                    + " element '0' - paths look like '0' (the top level), '0.1.2' (child"
                    + " indices) or '@<byte offset>'");
        }
        for (int i = 1; i < parts.size(); i++) {
            String part = parts.get(i);
            int index;
            try {
                index = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                throw new JsUserRuntimeException("asn1: '" + path + "' is not an element path -"
                        + " use child indices like '0.1.2', '@<byte offset>' or '' for the"
                        + " top-level element", e);
            }
            if (index < 0 || index >= node.children.size()) {
                throw new JsUserRuntimeException("asn1: '" + path + "' does not exist: " + node.name
                        + " at offset " + node.offset + " has " + node.children.size()
                        + " child element(s)");
            }
            node = node.children.get(index);
            canonical.append('.').append(index);
        }
        return new Selection(node, canonical.toString());
    }

    /**
     * Builds the canonical child path of an element inside a tree.
     *
     * @param node the node to start at
     * @param target the element to address
     * @return the path suffix ({@code ""} for the start node itself), or null if not contained
     */
    private static String pathOf(Node node, Node target) {
        if (node == target) {
            return "";
        }
        for (int i = 0; i < node.children.size(); i++) {
            String sub = pathOf(node.children.get(i), target);
            if (sub != null) {
                return "." + i + sub;
            }
        }
        return null;
    }

    /**
     * Finds the element that starts at a byte offset.
     *
     * @param node the subtree to search
     * @param offset the byte offset
     * @return the element, or null if no element starts there
     */
    private static Node findByOffset(Node node, int offset) {
        if (node.offset == offset) {
            return node;
        }
        for (Node child : node.children) {
            Node hit = findByOffset(child, offset);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    /**
     * Parses a byte offset as given in an {@code @}-path.
     *
     * @param text decimal or {@code 0x}-prefixed hexadecimal
     * @return the offset
     */
    private static int parseOffset(String text) {
        String trimmed = text.trim();
        try {
            if (trimmed.regionMatches(true, 0, "0x", 0, 2)) {
                return Integer.parseInt(trimmed.substring(2), 16);
            }
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            throw new JsUserRuntimeException("asn1: '@" + text + "' is not a byte offset - use"
                    + " '@33' (decimal) or '@0x21' (hex)", e);
        }
    }

    // ========================================================================
    // Formatting helpers
    // ========================================================================

    /**
     * @param tagClass 0-3
     * @return the class name as used in {@code tree()}
     */
    private static String className(int tagClass) {
        return switch (tagClass) {
            case 0 -> "universal";
            case 1 -> "application";
            case 2 -> "context";
            case 3 -> "private";
            default -> "unknown";
        };
    }

    /**
     * @param n the element
     * @return the ASN.1 type name of the element
     */
    private static String nameOf(Node n) {
        if (n.tagClass == 0) {
            String name = UNIVERSAL.get(n.tagNumber);
            return name != null ? name : "UNIVERSAL " + n.tagNumber;
        }
        String cls = switch (n.tagClass) {
            case 1 -> "APPLICATION";
            case 2 -> "CONTEXT";
            default -> "PRIVATE";
        };
        return cls + " [" + n.tagNumber + "]";
    }

    /**
     * @param n the element
     * @return the tag and length octets as hex pairs (at most four octets, then {@code ..})
     */
    private static String headerHex(Node n) {
        int shown = Math.min(n.headerLength, 4);
        String hex = hex(n.data, n.offset, shown);
        return n.headerLength > shown ? hex + " .." : hex;
    }

    /**
     * @param data the bytes
     * @param offset first octet
     * @param length number of octets
     * @return the octets as space-separated hex pairs
     */
    private static String hex(byte[] data, int offset, int length) {
        StringBuilder sb = new StringBuilder(length * 3);
        for (int i = 0; i < length; i++) {
            int b = data[offset + i] & 0xff;
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(HEX_DIGITS[b >> 4]).append(HEX_DIGITS[b & 0x0f]);
        }
        return sb.toString();
    }

    /**
     * Renders the value octets of an element according to the {@code hex} option.
     *
     * @param data the bytes
     * @param start first octet
     * @param length number of octets
     * @param options the options
     * @return the preview
     */
    private static String preview(byte[] data, int start, int length, Options options) {
        if (length <= 0) {
            return "";
        }
        int limit;
        switch (options.hex()) {
            case "all":
                limit = length;
                break;
            case "none":
                limit = 0;
                break;
            default:
                limit = Math.min(length, options.maxValueBytes());
                break;
        }
        if (limit == 0) {
            return "(" + length + " bytes, not shown)";
        }
        String hex = hex(data, start, limit);
        return length > limit ? hex + " .. (" + length + " bytes)" : hex;
    }

    /**
     * Quotes a text value for the dump, cutting it after {@link #MAX_TEXT_VALUE} characters.
     *
     * @param text the text
     * @return the quoted text
     */
    private static String quote(String text) {
        int length = Math.min(text.length(), MAX_TEXT_VALUE);
        StringBuilder sb = new StringBuilder(length + 8);
        sb.append('"');
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c < 0x20) {
                sb.append('?');
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
        if (text.length() > length) {
            sb.append(" (").append(text.length()).append(" characters)");
        }
        return sb.toString();
    }

    /**
     * @param offset where the bytes ended too early
     * @param what what was expected there
     * @return the exception to throw
     */
    private static JsUserRuntimeException truncated(int offset, String what) {
        return new JsUserRuntimeException("asn1: truncated data at offset " + offset
                + " (expected " + what + ") - the length octets promise more bytes than are"
                + " there; is the file complete?");
    }

    // ========================================================================
    // OID table
    // ========================================================================

    /**
     * The OID name table: object identifier to short name. The data lives in a resource
     * ({@code /asn1/oids.tsv}), so adding a name is a line in a text file and not a code
     * change; a caller may merge its own table over it with the {@code oidTable} option.
     */
    static final class OidTable {

        private final Map<String, String> names;
        private final String error;

        private OidTable(Map<String, String> names, String error) {
            this.names = names;
            this.error = error;
        }

        /**
         * @param oid the dotted identifier
         * @return the name, or null if the table does not know the identifier
         */
        String name(String oid) {
            return names.get(oid);
        }

        /**
         * @return the entries in file order
         */
        Map<String, String> entries() {
            return names;
        }

        /**
         * @return the number of names
         */
        int size() {
            return names.size();
        }

        /**
         * @return true if the table was read completely
         */
        boolean ok() {
            return error == null;
        }

        /**
         * @return why the table is incomplete, or null
         */
        String error() {
            return error;
        }

        /**
         * Reads a table from the classpath.
         *
         * @param resource classpath location
         * @return the table (empty and with {@link #error()} set when it is not there)
         */
        static OidTable fromResource(String resource) {
            try (InputStream in = JsAsn1.class.getResourceAsStream(resource)) {
                if (in == null) {
                    LOG.warn("asn1: the OID table {} is not in the runtime - OIDs are shown"
                            + " without names", resource);
                    return new OidTable(Map.of(), "the OID table " + resource + " is not in the"
                            + " runtime: OIDs are shown without names");
                }
                return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), resource);
            } catch (IOException e) {
                LOG.warn("asn1: the OID table {} could not be read", resource, e);
                return new OidTable(Map.of(), "the OID table " + resource + " could not be read ("
                        + e.getMessage() + "): OIDs are shown without names");
            }
        }

        /**
         * Parses lines of the form {@code oid<TAB>name} ({@code #} starts a comment).
         *
         * @param text the file content
         * @param origin the name used in messages
         * @return the table
         */
        static OidTable parse(String text, String origin) {
            Map<String, String> names = new LinkedHashMap<>();
            int rejected = 0;
            for (String line : text.split("\n")) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int separator = trimmed.indexOf('\t');
                if (separator < 0) {
                    separator = trimmed.indexOf(' ');
                }
                if (separator <= 0) {
                    rejected++;
                    continue;
                }
                String oid = trimmed.substring(0, separator).strip();
                String name = trimmed.substring(separator + 1).strip();
                if (name.isEmpty() || !oid.matches("[0-9]+(\\.[0-9]+)*")) {
                    rejected++;
                    continue;
                }
                names.putIfAbsent(oid, name);
            }
            String error = rejected == 0 ? null : rejected + " line(s) of " + origin
                    + " are not 'oid<TAB>name'";
            if (error != null) {
                LOG.warn("asn1: {}", error);
            }
            return new OidTable(Collections.unmodifiableMap(names), error);
        }
    }

    /**
     * @return the built-in OID table, read on first use
     */
    private static OidTable builtinTable() {
        OidTable table = BUILTIN.get();
        if (table == null) {
            table = OidTable.fromResource(OID_RESOURCE);
            BUILTIN.compareAndSet(null, table);
            table = BUILTIN.get();
        }
        return table;
    }

    /**
     * Resolves the table of one call: the built-in one, extended by the caller's file.
     *
     * @param options the options of the call
     * @return the table
     */
    private static OidTable oidTable(Options options) {
        OidTable builtin = builtinTable();
        String path = options.oidTable();
        if (path == null || path.isBlank()) {
            return builtin;
        }
        byte[] data = JsArchive.entryBytes(path.strip());
        OidTable custom = OidTable.parse(new String(data, StandardCharsets.UTF_8), "'" + path + "'");
        Map<String, String> merged = new LinkedHashMap<>(builtin.entries());
        merged.putAll(custom.entries());
        String error = custom.error() != null ? custom.error() : builtin.error();
        return new OidTable(Collections.unmodifiableMap(merged), error);
    }

    /**
     * @return the universal tag names of X.680 Table 1 plus the X.690 additions
     */
    private static Map<Integer, String> universalNames() {
        Map<Integer, String> names = new HashMap<>();
        names.put(0, "END-OF-CONTENTS");
        names.put(1, "BOOLEAN");
        names.put(2, "INTEGER");
        names.put(3, "BIT STRING");
        names.put(4, "OCTET STRING");
        names.put(5, "NULL");
        names.put(6, "OBJECT IDENTIFIER");
        names.put(7, "ObjectDescriptor");
        names.put(8, "EXTERNAL");
        names.put(9, "REAL");
        names.put(10, "ENUMERATED");
        names.put(11, "EMBEDDED PDV");
        names.put(12, "UTF8String");
        names.put(13, "RELATIVE-OID");
        names.put(14, "TIME");
        names.put(16, "SEQUENCE");
        names.put(17, "SET");
        names.put(18, "NumericString");
        names.put(19, "PrintableString");
        names.put(20, "T61String");
        names.put(21, "VideotexString");
        names.put(22, "IA5String");
        names.put(23, "UTCTime");
        names.put(24, "GeneralizedTime");
        names.put(25, "GraphicString");
        names.put(26, "VisibleString");
        names.put(27, "GeneralString");
        names.put(28, "UniversalString");
        names.put(29, "CHARACTER STRING");
        names.put(30, "BMPString");
        return Collections.unmodifiableMap(names);
    }
}
