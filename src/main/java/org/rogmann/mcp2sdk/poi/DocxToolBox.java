package org.rogmann.mcp2sdk.poi;

import org.apache.poi.ooxml.POIXMLTypeLoader;
import org.apache.poi.ooxml.util.DocumentHelper;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.LineSpacingRule;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.TableRowAlign;
import org.apache.poi.xwpf.usermodel.TableRowHeightRule;
import org.apache.poi.xwpf.usermodel.XWPFAbstractNum;
import org.apache.poi.xwpf.usermodel.XWPFComment;
import org.apache.poi.xwpf.usermodel.XWPFComments;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFHeaderFooter;
import org.apache.poi.xwpf.usermodel.XWPFNumbering;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFSDT;
import org.apache.poi.xwpf.usermodel.XWPFSettings;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.xmlbeans.XmlCursor;
import org.apache.xmlbeans.XmlException;
import org.apache.xmlbeans.XmlObject;
import org.apache.xmlbeans.XmlToken;
import org.rogmann.mcp2sdk.js.JsErrorCode;
import org.openxmlformats.schemas.drawingml.x2006.main.CTNonVisualDrawingProps;
import org.openxmlformats.schemas.drawingml.x2006.main.CTPositiveSize2D;
import org.openxmlformats.schemas.drawingml.x2006.wordprocessingDrawing.CTInline;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHeight;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTP;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblBorders;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGrid;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcBorders;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTVMerge;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STLineSpacingRule;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STNumberFormat;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblLayoutType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STVerticalJc;

import javax.imageio.ImageIO;
import javax.xml.namespace.QName;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.rogmann.mcp2sdk.watch.FileChangeWatch;
import org.slf4j.LoggerFactory;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Toolbox for accessing Word {@code .docx} files via Apache POI (XWPF).
 * <p>
 * Like the xlsx-{@link PoiToolBox}, this class provides a handle-based API that can be
 * exposed to JavaScript via GraalVM ProxyExecutable bindings. A Word document is
 * modelled as an ordered sequence of body-level paragraphs; each paragraph contains
 * runs (text units with a uniform formatting).
 * </p>
 *
 * <h3>Handle system</h3>
 * <ul>
 *   <li>{@code doc-&lt;n&gt;} – handle for an {@link XWPFDocument}</li>
 *   <li>{@code p-&lt;n&gt;} – handle for an {@link XWPFParagraph}</li>
 *   <li>{@code r-&lt;n&gt;} – handle for an {@link XWPFRun}</li>
 *   <li>{@code t-&lt;n&gt;} – handle for an {@link XWPFTable} (from createTable/getTables)</li>
 *   <li>{@code tc-&lt;n&gt;} – handle for an {@link XWPFTableCell} (from getCellProps)</li>
 *   <li>{@code dwg-&lt;n&gt;} – handle for an inline drawing (the canvas of a sketch)</li>
 *   <li>{@code shp-&lt;n&gt;} – handle for a shape or a nested group inside a drawing</li>
 * </ul>
 *
 * <h3>Instance / concurrency</h3>
 * <p>
 * All handle state lives at instance level. The bridge creates a fresh instance per
 * JavaScript tool-call, so parallel users/calls are isolated. Workbooks are released
 * via {@link #closeAllDocuments()}.
 * </p>
 *
 * <h3>Error handling</h3>
 * <p>
 * On errors a {@link PoiUserRuntimeException} is thrown with a user-friendly message;
 * detailed information goes to the SLF4J log.
 * </p>
 */
public class DocxToolBox {

    private static final Logger LOG = LoggerFactory.getLogger(DocxToolBox.class);

    /** Smallest font size (pt) accepted by {@link #setRunFontSize(String, double)}. */
    public static final double MIN_FONT_PT = 1.0;

    /** Largest font size (pt) accepted by {@link #setRunFontSize(String, double)}. */
    public static final double MAX_FONT_PT = 4000.0;

    /** OOXML: twips per centimetre (1440 twips per inch). */
    private static final double TWIPS_PER_CM = 1440.0 / 2.54;

    /** OOXML: twips per point. */
    private static final double TWIPS_PER_PT = 20.0;

    /** Largest table {@link #createTable(String, int, int, Map)} will build. */
    public static final int MAX_TABLE_ROWS = 5000;

    /** OOXML allows up to 63 columns per table. */
    public static final int MAX_TABLE_COLS = 63;

    /** OOXML: EMU per centimetre - the unit every drawing setter converts to. */
    public static final double EMU_PER_CM = 360_000.0;

    /** OOXML: EMU per point (line widths are given in pt, like in pptx). */
    public static final double EMU_PER_PT = 12_700.0;

    /** Largest drawing/shape length (cm) accepted by {@link #createDrawing(String, Map)}. */
    public static final double MAX_DRAWING_CM = 500.0;

    /** Largest |offset| (cm) a shape or group may be placed at. */
    public static final double MAX_OFFSET_CM = 500.0;

    /** Largest line width (pt), same ceiling as pptx. */
    public static final double MAX_LINE_WIDTH_PT = 500.0;

    /** Largest rotation (degrees) accepted by the shape setters. */
    public static final double MAX_ROTATION_DEG = 3600.0;

    /**
     * Preset geometries a shape may use (values of {@code a:prstGeom/@prst}). This is the
     * OOXML vocabulary, not the pptx one: {@code ellipse} here, {@code OVAL} in
     * {@code pptx.setShapeGeometry(...)} - and {@link #getShapes(String)} reports exactly
     * these strings back (round-trip identity, docs/js/docx.md §4 D1).
     */
    public static final List<String> SHAPE_GEOMETRIES = List.of(
            "ellipse", "rect", "roundRect", "line", "triangle", "rightTriangle", "diamond",
            "parallelogram", "trapezoid", "pentagon", "hexagon", "octagon", "star4", "star5",
            "heart", "smileyFace", "pie", "blockArc", "arc", "donut", "plus", "minus",
            "leftArrow", "rightArrow", "upArrow", "downArrow", "leftRightArrow", "cloud");

    /** Dash patterns for {@code a:prstDash/@val}. */
    public static final List<String> LINE_DASHES = List.of(
            "solid", "dot", "dash", "lgDash", "dashDot", "sysDot", "sysDash");

    /** {@code a:} - DrawingML main (xfrm, prstGeom, solidFill, ln). */
    private static final String NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main";

    /** {@code wps:} - WordProcessingShape (one shape). Neither schema class is in
     *  poi-ooxml-lite <em>or</em> poi-ooxml-full, so these elements are written as raw XML. */
    private static final String NS_WPS =
            "http://schemas.microsoft.com/office/word/2010/wordprocessingShape";

    /** {@code wpg:} - WordProcessingGroup (see {@link #NS_WPS}). */
    private static final String NS_WPG =
            "http://schemas.microsoft.com/office/word/2010/wordprocessingGroup";

    /** Map: document-handle -> XWPFDocument */
    private final Map<String, XWPFDocument> documents = new ConcurrentHashMap<>();

    /** Map: paragraph-handle -> XWPFParagraph */
    private final Map<String, XWPFParagraph> paragraphs = new ConcurrentHashMap<>();

    /** Map: run-handle -> XWPFRun */
    private final Map<String, XWPFRun> runs = new ConcurrentHashMap<>();

    /** Map: table-handle -> XWPFTable */
    private final Map<String, XWPFTable> tables = new ConcurrentHashMap<>();

    /** Map: cell-handle -> XWPFTableCell */
    private final Map<String, XWPFTableCell> cells = new ConcurrentHashMap<>();

    /** Map: table-handle -> document-handle (for cleanup on close) */
    private final Map<String, String> tableDoc = new ConcurrentHashMap<>();

    /** Map: cell-handle -> document-handle (for cleanup on close) */
    private final Map<String, String> cellDoc = new ConcurrentHashMap<>();

    /** Map: paragraph-handle -> document-handle (for cleanup on close) */
    private final Map<String, String> paragraphDoc = new ConcurrentHashMap<>();

    /** Map: run-handle -> document-handle (for cleanup on close) */
    private final Map<String, String> runDoc = new ConcurrentHashMap<>();

    /** Map: drawing-handle ("dwg-n") -> the canvas model of {@link #createDrawing}. */
    private final Map<String, Drawing> drawings = new ConcurrentHashMap<>();

    /** Map: shape/group-handle ("shp-n") -> node of a drawing model. */
    private final Map<String, ShapeNode> shapes = new ConcurrentHashMap<>();

    /** Map: drawing-handle -> document-handle (for cleanup on close) */
    private final Map<String, String> drawingDoc = new ConcurrentHashMap<>();

    /**
     * Map: document-handle -> highest drawing id handed out so far. Word insists that
     * {@code wp:docPr/@id} and the ids inside a group are unique per document.
     */
    private final Map<String, Long> shapeIdHighWater = new ConcurrentHashMap<>();

    /** Counter for generating unique handles */
    private final AtomicLong handleCounter = new AtomicLong();

    /**
     * Creates a DocxToolBox with isolated handle state (one per tool-call).
     */
    public DocxToolBox() {
        // Per-call instance
    }

    // ========================================================================
    // Document-level operations
    // ========================================================================

    /**
     * Opens an existing .docx file and returns a document handle.
     * @param filePath path relative to the base directory
     * @return document handle (e.g. "doc-1")
     */
    public String openFile(String filePath) {
        Path path = PoiPaths.resolveSafePath(filePath);
        if (!Files.exists(path)) {
            throw notFound("File not found: " + filePath);
        }
        if (!Files.isRegularFile(path)) {
            throw notFound("Not a file: " + filePath);
        }
        try (FileInputStream fis = new FileInputStream(path.toFile())) {
            XWPFDocument doc = new XWPFDocument(fis);
            String handle = generateHandle("doc");
            documents.put(handle, doc);
            LOG.info("Opened docx: {} -> {}", filePath, handle);
            return handle;
        } catch (IOException e) {
            LOG.error("Failed to open docx: " + filePath, e);
            throw new PoiUserRuntimeException("Failed to open file: " + filePath, e);
        }
    }

    /**
     * Creates a new empty document and returns a handle.
     * @return document handle (e.g. "doc-2")
     */
    public String createDocument() {
        XWPFDocument doc = new XWPFDocument();
        String handle = generateHandle("doc");
        documents.put(handle, doc);
        LOG.info("Created new docx -> {}", handle);
        return handle;
    }

    /**
     * Saves a document to the given file path.
     * @param docHandle document handle
     * @param filePath target path relative to the base directory
     */
    public void save(String docHandle, String filePath) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        Path path = PoiPaths.resolveSafePath(filePath);
        PoiPaths.assertWritable(path, "docx.save");   // before createDirectories: no dir in a ro root
        try {
            Path parent = path.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            FileChangeWatch.beforeWrite(path);
            try (FileOutputStream fos = new FileOutputStream(path.toFile())) {
                doc.write(fos);
            }
            LOG.info("Saved docx {} to {}", docHandle, filePath);
        } catch (IOException e) {
            LOG.error("Failed to save docx " + docHandle + " to " + filePath, e);
            throw new PoiUserRuntimeException("Failed to save document to: " + filePath, e);
        }
    }

    /**
     * Closes a document and releases resources (also invalidates its paragraph/run handles).
     * @param docHandle document handle
     */
    public void close(String docHandle) {
        XWPFDocument doc = documents.remove(docHandle);
        if (doc == null) {
            LOG.warn("Document not found (already closed?): {}", docHandle);
            return;
        }
        // Remove paragraphs belonging to this document
        Set<String> paraHandles = new HashSet<>();
        paragraphDoc.entrySet().removeIf(e -> {
            if (docHandle.equals(e.getValue())) {
                paraHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        paragraphs.keySet().removeAll(paraHandles);
        // Remove runs belonging to this document
        Set<String> runHandles = new HashSet<>();
        runDoc.entrySet().removeIf(e -> {
            if (docHandle.equals(e.getValue())) {
                runHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        runs.keySet().removeAll(runHandles);
        // Remove tables and cells belonging to this document
        Set<String> tableHandles = new HashSet<>();
        tableDoc.entrySet().removeIf(e -> {
            if (docHandle.equals(e.getValue())) {
                tableHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        tables.keySet().removeAll(tableHandles);
        Set<String> cellHandles = new HashSet<>();
        cellDoc.entrySet().removeIf(e -> {
            if (docHandle.equals(e.getValue())) {
                cellHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        cells.keySet().removeAll(cellHandles);
        // Remove drawings and their shape nodes; the id counter is per document as well
        Set<String> drawingHandles = new HashSet<>();
        drawingDoc.entrySet().removeIf(e -> {
            if (docHandle.equals(e.getValue())) {
                drawingHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        drawings.keySet().removeAll(drawingHandles);
        shapes.entrySet().removeIf(e -> !drawings.containsKey(e.getValue().owner.handle));
        shapeIdHighWater.remove(docHandle);
        try {
            doc.close();
        } catch (IOException e) {
            LOG.warn("Error closing document " + docHandle, e);
        }
        LOG.info("Closed docx: {}", docHandle);
    }

    /**
     * Closes all open documents of this instance.
     * <p>
     * Called automatically at the end of a JavaScript tool-call. Documents that were
     * modified but not saved via {@link #save(String, String)} lose their changes.
     * </p>
     */
    public void closeAllDocuments() {
        for (String handle : Set.copyOf(documents.keySet())) {
            close(handle);
        }
    }

    // ========================================================================
    // Paragraph / run operations
    // ========================================================================

    /**
     * Enumerates the body-level paragraphs of a document with their runs.
     * <p>
     * Each paragraph entry contains {@code h} (paragraph handle) and {@code runs}
     * (list of run entries with {@code h} and {@code text}). Tables and content
     * controls (SDT) are not paragraphs - use {@link #getBodyElements(String)} for them.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "paragraphs"
     */
    public Map<String, Object> getParagraphs(String docHandle) {
        return getParagraphs(docHandle, false);
    }

    /**
     * Enumerates the body-level paragraphs, optionally with {@link #getParagraphProps(String)}
     * inline (style name, alignment, indents, numbering, page break).
     * @param docHandle document handle
     * @param includeProps add the paragraph properties to every entry
     * @return JSON-compatible Map with key "paragraphs"
     */
    public Map<String, Object> getParagraphs(String docHandle, boolean includeProps) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        List<Map<String, Object>> parasList = new ArrayList<>();
        for (XWPFParagraph p : doc.getParagraphs()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            String ph = registerParagraph(p, docHandle);
            pm.put("h", ph);
            pm.put("text", p.getText());
            List<Map<String, Object>> runList = new ArrayList<>();
            for (XWPFRun run : p.getRuns()) {
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("h", registerRun(run, docHandle));
                rm.put("text", run.text());
                runList.add(rm);
            }
            pm.put("runs", runList);
            if (includeProps) {
                Map<String, Object> props = getParagraphProps(ph);
                props.remove("h");
                props.remove("text");
                props.remove("runs");
                pm.put("props", props);
            }
            parasList.add(pm);
        }
        result.put("paragraphs", parasList);
        return result;
    }

    /**
     * Returns the full text of a document (paragraph texts joined with newlines).
     * @param docHandle document handle
     * @return document text
     */
    public String getDocumentText(String docHandle) {
        return getDocumentText(docHandle, false, false);
    }

    /**
     * Returns the text of a document.
     * <p>
     * By default only body paragraphs are concatenated - which silently leaves out table
     * cells and content controls such as a table of contents. Both can be switched on.
     * List numbers never appear: they come from the numbering definition, not from the text.
     * </p>
     * @param docHandle document handle
     * @param includeTables append table text (marked {@code [table n]})
     * @param includeSdt append SDT/text of content controls (marked {@code [sdt n]})
     * @return document text
     */
    public String getDocumentText(String docHandle, boolean includeTables, boolean includeSdt) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        if (!includeTables && !includeSdt) {
            StringBuilder sb = new StringBuilder();
            for (XWPFParagraph p : doc.getParagraphs()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(p.getText());
            }
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder();
        int tableNo = 0;
        int sdtNo = 0;
        for (IBodyElement be : doc.getBodyElements()) {
            String text;
            if (be instanceof XWPFParagraph p) {
                text = p.getText();
            } else if (be instanceof XWPFTable table) {
                if (!includeTables) {
                    continue;
                }
                text = "[table " + (tableNo++) + "] " + table.getText();
            } else if (be instanceof XWPFSDT sdt) {
                if (!includeSdt) {
                    continue;
                }
                text = "[sdt " + (sdtNo++) + "] " + (sdt.getContent() == null ? "" : sdt.getContent().getText());
            } else {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(text);
        }
        return sb.toString();
    }

    /**
     * Creates a new paragraph at the end of the document containing a single run.
     * @param docHandle document handle
     * @param text initial text
     * @return paragraph handle
     */
    public String createParagraph(String docHandle, String text) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        XWPFParagraph p = doc.createParagraph();
        XWPFRun run = p.createRun();
        run.setText(text == null ? "" : text);
        String ph = generateHandle("p");
        paragraphs.put(ph, p);
        paragraphDoc.put(ph, docHandle);
        String rh = generateHandle("r");
        runs.put(rh, run);
        runDoc.put(rh, docHandle);
        return ph;
    }

    /**
     * Creates a new paragraph at the end of the document and gives it a style in the same call.
     * <p>
     * The shortcut for {@link #createParagraph(String, String)} plus
     * {@link #setParagraphStyle(String, String)} - which is what a heading is: not bold and
     * bigger, but a paragraph with a style. The style is resolved before the paragraph is
     * created, so a misspelt style leaves no empty paragraph behind.
     * </p>
     * @param docHandle document handle
     * @param text initial text
     * @param options {@code style} - style id or name, e.g. {@code "Heading 1"} (see
     *                {@link #listStyleKeys(String)})
     * @return paragraph handle
     */
    public String createParagraph(String docHandle, String text, Map<String, Object> options) {
        requireKnownOptions("createParagraph", options, "style");
        String style = optString("createParagraph", options, "style", null);
        if (style != null) {
            resolveStyleId("createParagraph", requireDocument(docHandle), style);
        }
        String ph = createParagraph(docHandle, text);
        if (style != null) {
            setParagraphStyle(ph, style);
        }
        return ph;
    }

    /**
     * Appends a list: one paragraph per entry, all carrying the same list definition.
     * <p>
     * This is the counterpart of typing "• " or "1." into the text: the bullets/numbers then come
     * from {@code numbering.xml}, Word renumbers them itself, and
     * {@link #getParagraphProps(String)} can read the list back ({@code numId}, {@code ilvl},
     * {@code numFmt}). The definition is allocated once ({@link #ensureNumbering(String)}) and
     * reused for every entry, so the result is one list and not one list per line.
     * </p>
     * @param docHandle document handle
     * @param items the entries, one paragraph each (an empty string is an empty list item)
     * @param options {@code type} ({@code bullet}|{@code decimal}|{@code multilevel}, default
     *                {@code bullet}), {@code level} 0..8 (default 0), optional {@code style}
     *                applied to every paragraph (e.g. {@code "ListParagraph"})
     * @return JSON-compatible Map with {@code numId}, {@code ilvl}, {@code type},
     *         {@code abstractId}, {@code reused}, {@code style}, {@code count} and
     *         {@code paragraphs} (the paragraph handles in order)
     */
    public Map<String, Object> createList(String docHandle, List<String> items,
                                          Map<String, Object> options) {
        requireKnownOptions("createList", options, "type", "level", "style");
        if (items == null || items.isEmpty()) {
            throw new PoiUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "createList: argument 'items' must contain at least one string, but was empty.");
        }
        XWPFDocument doc = requireDocument(docHandle);
        String kind = optString("createList", options, "type", "bullet").toLowerCase(Locale.ROOT);
        if (!LIST_KINDS.contains(kind)) {
            throw new PoiUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                    "createList: option 'type' must be one of " + String.join(", ", LIST_KINDS)
                            + ", but was: '" + kind + "'");
        }
        Double levelValue = optNumber("createList", options, "level", 0, 8, 0.0);
        String style = optString("createList", options, "style", null);
        if (style != null) {
            // Resolved before the first paragraph exists: half a list must not survive an error.
            resolveStyleId("createList", doc, style);
        }
        Map<String, Object> numberingOptions = new LinkedHashMap<>();
        numberingOptions.put("type", kind);
        numberingOptions.put("level", levelValue);
        List<String> handles = new ArrayList<>();
        Map<String, Object> numbering = null;
        for (String item : items) {
            if (item == null) {
                throw new PoiUserRuntimeException(JsErrorCode.ARGUMENT_INVALID,
                        "createList: argument 'items' must not contain null (use an empty string"
                                + " for an empty list item).");
            }
            String ph = createParagraph(docHandle, item);
            if (style != null) {
                setParagraphStyle(ph, style);
            }
            numbering = setParagraphNumbering(ph, numberingOptions);
            handles.add(ph);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (numbering != null) {
            out.putAll(numbering);
        }
        out.put("style", style);
        out.put("count", handles.size());
        out.put("paragraphs", handles);
        return out;
    }

    /**
     * Returns the tables of a document (top-level body tables).
     * <p>
     * Each table entry contains {@code index}, {@code h} (table handle), {@code rowCount},
     * {@code colCount} (cells of the first row), {@code colCountMax}, {@code gridCols}
     * (columns of {@code w:tblGrid}), {@code rows} (texts, as before), {@code cellBorders}
     * and {@code cells} - one object per cell with {@code h}, {@code text}, {@code colSpan},
     * {@code vMerge}, {@code merged}, {@code shading} and {@code align}. A row that spans
     * cells is therefore visible instead of looking like a row with missing cells.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "tables"
     */
    public Map<String, Object> getTables(String docHandle) {
        XWPFDocument doc = requireDocument(docHandle);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        List<Map<String, Object>> tablesList = new ArrayList<>();
        List<XWPFTable> docTables = doc.getTables();
        for (int ti = 0; ti < docTables.size(); ti++) {
            XWPFTable table = docTables.get(ti);
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("index", ti);
            tm.put("h", registerTable(table, docHandle));
            List<List<String>> rowsList = new ArrayList<>();
            List<List<String>> bordersList = new ArrayList<>();
            List<List<Map<String, Object>>> cellsList = new ArrayList<>();
            int maxCells = 0;
            for (XWPFTableRow row : table.getRows()) {
                List<String> cellTexts = new ArrayList<>();
                List<String> cellBorders = new ArrayList<>();
                List<Map<String, Object>> cellInfos = new ArrayList<>();
                for (XWPFTableCell cell : row.getTableCells()) {
                    cellTexts.add(cell.getText());
                    cellBorders.add(cellBorders(cell));
                    cellInfos.add(cellInfo(cell, docHandle, false));
                }
                maxCells = Math.max(maxCells, cellTexts.size());
                rowsList.add(cellTexts);
                bordersList.add(cellBorders);
                cellsList.add(cellInfos);
            }
            tm.put("rowCount", table.getRows().size());
            tm.put("colCount", table.getRows().isEmpty() ? 0
                    : table.getRows().get(0).getTableCells().size());
            tm.put("colCountMax", maxCells);
            // alignment, width, layout, borders, rowHeights, repeatHeaderRows, gridCols,
            // gridColCm (§9.8) - the same keys every table setter answers with
            tm.putAll(tableProps(table));
            tm.put("style", table.getStyleID());
            tm.put("rows", rowsList);
            tm.put("cellBorders", bordersList);
            tm.put("cells", cellsList);
            tablesList.add(tm);
        }
        result.put("count", tablesList.size());
        result.put("tables", tablesList);
        return result;
    }

    /**
     * Appends a row to a table of the document.
     * <p>
     * The formatting of the new cells is taken from the <b>first row without merged cells</b>
     * (previously the last row was cloned, so a merged summary row spread {@code gridSpan}
     * and shading over every appended row). {@code gridSpan}, {@code vMerge}, {@code hMerge}
     * and {@code shd} are never copied. More cell texts than columns is an error instead of
     * silently dropping the extra values.
     * </p>
     * @param docHandle document handle
     * @param tableIndex 0-based index of the table (from {@link #getTables(String)})
     * @param cellTexts texts for the new row's cells (may be shorter than the column count)
     */
    public void addRow(String docHandle, int tableIndex, String[] cellTexts) {
        addRowInternal(requireTable(docHandle, tableIndex), cellTexts);
    }

    /** Overload of {@link #addRow(String, int, String[])} by table handle. */
    public void addRow(String docHandle, String tableHandle, String[] cellTexts) {
        addRowInternal(requireTableByHandle(tableHandle), cellTexts);
    }

    /**
     * Removes a row from a table of the document.
     * @param docHandle document handle
     * @param tableIndex 0-based index of the table
     * @param rowIndex 0-based index of the row to remove
     */
    public void removeRow(String docHandle, int tableIndex, int rowIndex) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        List<XWPFTable> tables = doc.getTables();
        if (tableIndex < 0 || tableIndex >= tables.size()) {
            throw new PoiUserRuntimeException("Table index out of range: " + tableIndex
                    + " (valid range: 0.." + (tables.size() - 1) + ")");
        }
        XWPFTable table = tables.get(tableIndex);
        int n = table.getRows().size();
        if (rowIndex < 0 || rowIndex >= n) {
            throw new PoiUserRuntimeException("Row index out of range: " + rowIndex
                    + " (valid range: 0.." + (n - 1) + ")");
        }
        table.removeRow(rowIndex);
    }

    /**
     * Sets the font color of all runs in a table row (e.g. to color a header).
     * @param docHandle document handle
     * @param tableIndex 0-based index of the table
     * @param rowIndex 0-based index of the row
     * @param hexColor hex color (e.g. "FF0000" or "#FF0000")
     */
    public void setRowFontColor(String docHandle, int tableIndex, int rowIndex, String hexColor) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        List<XWPFTable> tables = doc.getTables();
        if (tableIndex < 0 || tableIndex >= tables.size()) {
            throw new PoiUserRuntimeException("Table index out of range: " + tableIndex
                    + " (valid range: 0.." + (tables.size() - 1) + ")");
        }
        XWPFTable table = tables.get(tableIndex);
        int n = table.getRows().size();
        if (rowIndex < 0 || rowIndex >= n) {
            throw new PoiUserRuntimeException("Row index out of range: " + rowIndex
                    + " (valid range: 0.." + (n - 1) + ")");
        }
        String hex = PoiColorUtil.stripHash(hexColor);
        if (hex == null || hex.length() != 6) {
            throw new PoiUserRuntimeException(
                    "Invalid color: '" + hexColor + "' (expected 6 hex digits, e.g. 'FF0000').");
        }
        XWPFTableRow row = table.getRow(rowIndex);
        for (XWPFTableCell cell : row.getTableCells()) {
            for (XWPFParagraph p : cell.getParagraphs()) {
                for (XWPFRun run : p.getRuns()) {
                    run.setColor(hex);
                }
            }
        }
    }

    /**
     * Sets the font color of all runs in a single table cell.
     * @param docHandle document handle
     * @param tableIndex 0-based table index
     * @param rowIndex 0-based row index
     * @param colIndex 0-based column index
     * @param hexColor hex color (e.g. "FF0000" or "#FF0000")
     */
    public void setCellFontColor(String docHandle, int tableIndex, int rowIndex, int colIndex, String hexColor) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        List<XWPFTable> tables = doc.getTables();
        if (tableIndex < 0 || tableIndex >= tables.size()) {
            throw new PoiUserRuntimeException("Table index out of range: " + tableIndex
                    + " (valid range: 0.." + (tables.size() - 1) + ")");
        }
        XWPFTable table = tables.get(tableIndex);
        int n = table.getRows().size();
        if (rowIndex < 0 || rowIndex >= n) {
            throw new PoiUserRuntimeException("Row index out of range: " + rowIndex
                    + " (valid range: 0.." + (n - 1) + ")");
        }
        XWPFTableRow row = table.getRow(rowIndex);
        if (colIndex < 0 || colIndex >= row.getTableCells().size()) {
            throw new PoiUserRuntimeException("Column index out of range: " + colIndex
                    + " (valid range: 0.." + (row.getTableCells().size() - 1) + ")");
        }
        String hex = PoiColorUtil.stripHash(hexColor);
        if (hex == null || hex.length() != 6) {
            throw new PoiUserRuntimeException(
                    "Invalid color: '" + hexColor + "' (expected 6 hex digits, e.g. 'FF0000').");
        }
        XWPFTableCell cell = row.getCell(colIndex);
        for (XWPFParagraph p : cell.getParagraphs()) {
            for (XWPFRun run : p.getRuns()) {
                run.setColor(hex);
            }
        }
    }

    /**
     * Appends a new run to a paragraph.
     * @param paragraphHandle paragraph handle
     * @param text run text
     * @return run handle
     */
    public String addRun(String paragraphHandle, String text) {
        XWPFParagraph p = paragraphs.get(paragraphHandle);
        if (p == null) {
            throw notFound("Paragraph not found (invalid handle): " + paragraphHandle);
        }
        XWPFRun run = p.createRun();
        run.setText(text == null ? "" : text);
        String rh = generateHandle("r");
        runs.put(rh, run);
        runDoc.put(rh, paragraphDoc.get(paragraphHandle));
        return rh;
    }

    /**
     * Returns the text of a paragraph.
     * @param paragraphHandle paragraph handle
     * @return paragraph text
     */
    public String getParagraphText(String paragraphHandle) {
        XWPFParagraph p = paragraphs.get(paragraphHandle);
        if (p == null) {
            throw notFound("Paragraph not found (invalid handle): " + paragraphHandle);
        }
        return p.getText();
    }

    // ========================================================================
    // Run formatting
    // ========================================================================

    /**
     * Sets the text of a run.
     * @param runHandle run handle
     * @param text new text
     */
    public void setRunText(String runHandle, String text) {
        XWPFRun run = getRun(runHandle);
        run.setText(text);
    }

    /**
     * Sets the bold property of a run.
     * @param runHandle run handle
     * @param bold true for bold
     */
    public void setRunBold(String runHandle, boolean bold) {
        XWPFRun run = getRun(runHandle);
        run.setBold(bold);
    }

    /**
     * Sets the italic property of a run.
     * @param runHandle run handle
     * @param italic true for italic
     */
    public void setRunItalic(String runHandle, boolean italic) {
        XWPFRun run = getRun(runHandle);
        run.setItalic(italic);
    }

    /**
     * Sets the font size of a run (in points, half-point steps allowed).
     * <p>
     * POI stores the size internally in half-points, so {@code 9.5} is a valid value and
     * is written as {@code w:sz w:val="19"}.
     * </p>
     * @param runHandle run handle
     * @param sizePoints font size in points, 1.0 .. 4000.0
     */
    public void setRunFontSize(String runHandle, double sizePoints) {
        XWPFRun run = getRun(runHandle);
        if (Double.isNaN(sizePoints) || Double.isInfinite(sizePoints)) {
            throw new PoiUserRuntimeException("Invalid font size: '" + sizePoints
                    + "' (expected a number between " + MIN_FONT_PT + " and " + MAX_FONT_PT + " pt).");
        }
        if (sizePoints < MIN_FONT_PT || sizePoints > MAX_FONT_PT) {
            throw new PoiUserRuntimeException("Invalid font size: '" + sizePoints
                    + "' (valid range: " + MIN_FONT_PT + " - " + MAX_FONT_PT + " pt, half-point steps are kept).");
        }
        run.setFontSize(sizePoints);
    }

    /**
     * Sets the font name of a run (e.g. "Arial", "Calibri").
     * @param runHandle run handle
     * @param fontName font name
     */
    public void setRunFontName(String runHandle, String fontName) {
        XWPFRun run = getRun(runHandle);
        run.setFontFamily(fontName);
    }

    /**
     * Sets the font color of a run.
     * @param runHandle run handle
     * @param hexColor hex color (e.g. "FF0000" or "#FF0000")
     */
    public void setRunFontColor(String runHandle, String hexColor) {
        XWPFRun run = getRun(runHandle);
        String hex = PoiColorUtil.stripHash(hexColor);
        if (hex == null || hex.length() != 6) {
            throw new PoiUserRuntimeException(
                    "Invalid color: '" + hexColor + "' (expected 6 hex digits, e.g. 'FF0000').");
        }
        run.setColor(hex);
    }

    // ========================================================================
    // Inspection (M0: read what a document really contains)
    // ========================================================================

    /**
     * Describes one run: text plus its direct character formatting.
     * <p>
     * Sizes are reported in points ({@code w:sz} is stored in half-points), colours as
     * 6 hex digits or {@code "auto"}. Values that the document does not set are
     * reported as {@code null} rather than guessed from styles.
     * </p>
     * @param runHandle run handle
     * @return JSON-compatible Map
     */
    public Map<String, Object> getRunProps(String runHandle) {
        XWPFRun run = getRun(runHandle);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("h", runHandle);
        m.put("text", run.text());
        m.put("bold", run.isBold());
        m.put("italic", run.isItalic());
        m.put("fontSizePt", run.getFontSizeAsDouble());
        m.put("fontName", run.getFontFamily());
        m.put("color", run.getColor());
        m.put("underline", run.getUnderline() == null ? null : run.getUnderline().name().toLowerCase(Locale.ROOT));
        m.put("style", emptyToNull(run.getStyle()));
        var ctr = run.getCTR();
        var rPr = ctr.isSetRPr() ? ctr.getRPr() : null;
        if (rPr != null) {
            // CTRPr models its content group as lists: first entry wins, no isSetX()/getShd()
            var shd = firstOf(rPr.getShdList());
            if (shd != null) {
                m.put("shading", PoiColorUtil.hexOf(shd.getFill()));   // XmlBeans: byte[]
            }
            var highlight = firstOf(rPr.getHighlightList());
            if (highlight != null && highlight.getVal() != null) {
                m.put("highlight", highlight.getVal().toString());
            }
        }
        List<String> breaks = new ArrayList<>();
        for (var br : ctr.getBrList()) {
            breaks.add(br.isSetType() && br.getType() != null ? br.getType().toString() : "line");
        }
        if (!breaks.isEmpty()) {
            m.put("breaks", breaks);
        }
        int drawings = countDescendants(ctr, "drawing");
        int shapes = countDescendants(ctr, "pict");
        if (drawings > 0) {
            m.put("drawings", drawings);
        }
        if (shapes > 0) {
            m.put("vmlShapes", shapes);
        }
        return m;
    }

    /**
     * Lists the run handles of a paragraph (the run created by
     * {@link #createParagraph(String, String)} is only reachable this way).
     * @param paragraphHandle paragraph handle
     * @return JSON-compatible Map with key "runs"
     */
    public Map<String, Object> getRuns(String paragraphHandle) {
        XWPFParagraph p = paragraphs.get(paragraphHandle);
        if (p == null) {
            throw notFound("Paragraph not found (invalid handle): " + paragraphHandle);
        }
        List<Map<String, Object>> runsList = new ArrayList<>();
        for (XWPFRun run : p.getRuns()) {
            String rh = registerRun(run, paragraphDoc.get(paragraphHandle));
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("h", rh);
            rm.put("text", run.text());
            runsList.add(rm);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("paragraph", paragraphHandle);
        result.put("runs", runsList);
        return result;
    }

    /**
     * Describes a paragraph: style (id <em>and</em> display name), alignment, indents
     * (cm), spacing (pt), numbering, page breaks and the structures the paragraph
     * contains (hyperlinks, fields, pictures).
     * <p>
     * Numbering may be set on the paragraph or inherited from its style;
     * {@code numIdSource} tells the two apart. {@code numId: 0} is LibreOffice's way of
     * switching an inherited numbering off.
     * </p>
     * @param paragraphHandle paragraph handle
     * @return JSON-compatible Map
     */
    public Map<String, Object> getParagraphProps(String paragraphHandle) {
        XWPFParagraph p = paragraphs.get(paragraphHandle);
        if (p == null) {
            throw notFound("Paragraph not found (invalid handle): " + paragraphHandle);
        }
        String docHandle = paragraphDoc.get(paragraphHandle);
        XWPFDocument doc = docHandle == null ? null : documents.get(docHandle);
        CTP ctp = p.getCTP();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("h", paragraphHandle);
        m.put("text", p.getText());
        String styleId = p.getStyleID();
        m.put("style", styleId);
        m.put("styleName", styleName(doc, styleId));
        m.put("outlineLvl", outlineLevelOfStyle(doc, styleId));
        m.put("alignment", p.getAlignment() == null ? null : p.getAlignment().name().toLowerCase(Locale.ROOT));
        m.put("alignmentSet", p.isAlignmentSet());

        Map<String, Object> indent = new LinkedHashMap<>();
        // POI uses -1 for "not set" on indents and spacing - that must not become -0.05 pt
        indent.put("leftCm", cmOrNull(p.getIndentationLeft()));
        indent.put("rightCm", cmOrNull(p.getIndentationRight()));
        indent.put("firstLineCm", cmOrNull(p.getIndentationFirstLine()));
        indent.put("hangingCm", cmOrNull(p.getIndentationHanging()));
        m.put("indent", indent);

        Map<String, Object> spacing = new LinkedHashMap<>();
        spacing.put("beforePt", ptOrNull(p.getSpacingBefore()));
        spacing.put("afterPt", ptOrNull(p.getSpacingAfter()));
        double lineValue = p.getSpacingBetween();      // -1 when the paragraph sets no line rule
        spacing.put("line", lineValue < 0 ? null : lineValue);
        spacing.put("lineRule", p.getSpacingLineRule() == null
                ? null : p.getSpacingLineRule().name().toLowerCase(Locale.ROOT));
        m.put("spacing", spacing);

        // POI's getNumID()/getNumIlvl() already resolve the style chain, so they cannot tell
        // an own numPr from an inherited one. Read the paragraph's own pPr first, then the style.
        CTPPr pPr = ctp.isSetPPr() ? ctp.getPPr() : null;
        var ownNumPr = pPr != null && pPr.isSetNumPr() ? pPr.getNumPr() : null;
        BigInteger numId = null;
        Integer ilvl = null;
        String numIdSource = "none";
        if (ownNumPr != null) {
            if (ownNumPr.isSetNumId()) {
                numId = bigOf(ownNumPr.getNumId().getVal());
            }
            if (ownNumPr.isSetIlvl()) {
                ilvl = intOf(ownNumPr.getIlvl().getVal());
            }
            numIdSource = "paragraph";
        } else {
            var inherited = styleNumbering(doc, styleId);
            if (inherited != null) {
                numId = inherited[0];
                ilvl = inherited[1] == null ? null : inherited[1].intValue();
                numIdSource = "style";
            }
        }
        m.put("numId", numId == null ? null : numId.toString());
        m.put("ilvl", ilvl);
        m.put("numIdSource", numIdSource);
        m.put("numFmt", numFmtOf(doc, numId, ilvl));
        m.put("lvlText", lvlTextOf(doc, numId, ilvl));

        m.put("pageBreak", p.isPageBreak());
        m.put("pageBreakBefore", pPr != null && pPr.isSetPageBreakBefore());
        m.put("keepNext", p.isKeepNext());
        m.put("sectionEnd", pPr != null && pPr.isSetSectPr());
        // comment ids anchored here (range start/end, reference) - empty list when none
        m.put("commentIds", commentIdsOf(ctp));
        m.put("runs", p.getRuns().size());
        m.put("hyperlinks", ctp.getHyperlinkList().size());
        List<String> breaks = breaksOf(ctp);
        if (!breaks.isEmpty()) {
            m.put("breaks", breaks);
        }
        String linkText = hyperlinkTextOf(ctp);
        if (!linkText.isEmpty()) {
            m.put("hyperlinkText", linkText);   // not part of getText() for foreign documents
        }
        m.put("fields", collectFields(ctp));
        int[] markers = countFieldMarkers(ctp);
        if (markers[0] + markers[1] + markers[2] > 0) {
            Map<String, Object> mk = new LinkedHashMap<>();
            mk.put("begin", markers[0]);
            mk.put("separate", markers[1]);
            mk.put("end", markers[2]);
            m.put("fieldMarkers", mk);         // begin>end: the field runs into the next paragraph
        }
        int drawings = countDescendants(ctp, "drawing");
        int shapes = countDescendants(ctp, "pict");
        if (drawings > 0) {
            m.put("drawings", drawings);
        }
        if (shapes > 0) {
            m.put("vmlShapes", shapes);        // reported, not silently dropped
        }
        return m;
    }

    /**
     * Returns the true body flow of a document: paragraphs, tables and content controls
     * (SDT blocks such as a LibreOffice/Word table of contents) in document order.
     * <p>
     * {@link #getParagraphs(String)} alone loses both tables and SDT blocks. POI exposes
     * only the text of an SDT block, so such an element is marked {@code opaque} and is
     * never a target of the editing functions.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "elements"
     */
    public Map<String, Object> getBodyElements(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        var sdtBlocks = doc.getDocument().getBody().getSdtList();
        int sdtSeen = 0;
        List<Map<String, Object>> elements = new ArrayList<>();
        for (IBodyElement be : doc.getBodyElements()) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("pos", elements.size());
            if (be instanceof XWPFParagraph para) {
                em.put("type", "paragraph");
                String ph = registerParagraph(para, docHandle);
                em.put("h", ph);
                em.put("text", para.getText());
                em.put("style", para.getStyleID());
            } else if (be instanceof XWPFTable table) {
                em.put("type", "table");
                em.put("rowCount", table.getRows().size());
                em.put("colCount", table.getRows().isEmpty() ? 0 : table.getRows().get(0).getTableCells().size());
                em.put("text", table.getText());
            } else if (be instanceof XWPFSDT sdt) {
                em.put("type", "sdt");
                em.put("text", sdt.getContent() == null ? "" : sdt.getContent().getText());
                em.put("title", sdt.getTitle());
                em.put("tag", sdt.getTag());
                em.put("gallery", sdtSeen < sdtBlocks.size() ? galleryOf(sdtBlocks.get(sdtSeen)) : null);
                em.put("opaque", true);         // text only - not editable through this API
                sdtSeen++;
            } else {
                em.put("type", "other");
                em.put("text", "");
            }
            elements.add(em);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("count", elements.size());
        result.put("elements", elements);
        return result;
    }

    /**
     * Lists the styles of a document: style id, display name, base style, outline level, size
     * and the vertical distance the style carries ({@code beforePt}, {@code afterPt},
     * {@code line}, {@code lineRule}).
     * <p>
     * Id and name are both needed because LibreOffice and Word disagree about which of
     * {@code w:styleId} and {@code w:name} carries the readable name. The spacing is read from
     * the style itself - it is the value that separates a heading from the text above it, and it
     * is where OOXML keeps it (a document from {@code createDocument()} has no defaults at all).
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "styles"
     */
    public Map<String, Object> getStylesInfo(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        List<Map<String, Object>> stylesList = new ArrayList<>();
        var styles = doc.getStyles();
        if (styles != null) {
            for (var style : styles.getStyles()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("styleId", style.getStyleId());
                sm.put("name", style.getName());
                sm.put("type", style.getType() == null ? null : style.getType().toString());
                sm.put("basedOn", style.getBasisStyleID());
                var ct = style.getCTStyle();
                var pPr = ct != null && ct.isSetPPr() ? ct.getPPr() : null;
                sm.put("outlineLvl", pPr != null && pPr.isSetOutlineLvl() ? intOf(pPr.getOutlineLvl().getVal()) : null);
                var rPr = ct != null && ct.isSetRPr() ? ct.getRPr() : null;
                var sz = rPr == null ? null : firstOf(rPr.getSzList());
                // w:sz counts half-points, w:spacing/w:ind count twips - two different scales
                sm.put("fontSizePt", sz == null ? null : halfPointsToPt(intOf(sz.getVal())));
                // The vertical distances live in the style (see BUILT_IN_STYLES): without them a
                // heading sits flush on the paragraph above.
                var spacing = pPr == null ? null : pPr.getSpacing();
                // An attribute that is NOT in the file reads as its schema default (0, "auto"), so
                // "0 pt after" and "no w:after at all" would look the same; isSetX() separates
                // them, and that difference is the answer to "does this style carry the distance
                // itself or inherit it?".
                boolean hasSpacing = spacing != null;
                // w:line is a factor in 240ths with lineRule "auto", and points otherwise
                Integer line = !hasSpacing || !spacing.isSetLine() ? null : intOf(spacing.getLine());
                String lineRule = !hasSpacing || !spacing.isSetLineRule()
                        ? (line == null ? null : "auto") : String.valueOf(spacing.getLineRule());
                // The attributes have anonymous simple types, so XmlBeans hands them out as
                // Object - intOf() is the converter for exactly that case.
                sm.put("beforePt", !hasSpacing || !spacing.isSetBefore()
                        ? null : pt(intOf(spacing.getBefore())));
                sm.put("afterPt", !hasSpacing || !spacing.isSetAfter()
                        ? null : pt(intOf(spacing.getAfter())));
                sm.put("lineRule", lineRule);
                sm.put("line", line == null ? null
                        : ("auto".equalsIgnoreCase(lineRule)
                        ? Math.round(line / 240.0 * 100.0) / 100.0
                        : pt(line)));
                stylesList.add(sm);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("present", styles != null);
        result.put("count", stylesList.size());
        result.put("styles", stylesList);
        return result;
    }

    /**
     * Lists the numbering definitions: every {@code numId} with its abstract definition
     * and the format of each level. Ids are already taken in foreign documents, which is
     * why new lists must allocate a free id instead of claiming a fixed one.
     * @param docHandle document handle
     * @return JSON-compatible Map with key "numberings"
     */
    public Map<String, Object> getNumberingInfo(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        var numbering = doc.getNumbering();
        List<Map<String, Object>> nums = new ArrayList<>();
        if (numbering != null) {
            for (var num : numbering.getNums()) {
                var ctNum = num.getCTNum();
                Map<String, Object> nm = new LinkedHashMap<>();
                nm.put("numId", ctNum.getNumId() == null ? null : ctNum.getNumId().toString());
                BigInteger abstractId = ctNum.getAbstractNumId() == null
                        ? null : bigOf(ctNum.getAbstractNumId().getVal());
                nm.put("abstractId", abstractId == null ? null : abstractId.toString());
                nm.put("levels", levelsOf(numbering, abstractId));
                nums.add(nm);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("present", numbering != null);
        result.put("count", nums.size());
        result.put("numberings", nums);
        return result;
    }

    /**
     * Reads headers and footers, including their fields.
     * <p>
     * Which header/footer part is used by which section is stored in the section
     * properties, not in the part itself - POI has no {@code getType()} on a header.
     * Parts that exist but are not referenced are still reported, with the section
     * margins alongside ({@code headerMarginCm: 0} means a header would be invisible).
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "headersFooters"
     */
    public Map<String, Object> getHeadersFooters(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        Map<String, XWPFHeaderFooter> headers = partsByName(doc.getHeaderList(), "header");
        Map<String, XWPFHeaderFooter> footers = partsByName(doc.getFooterList(), "footer");
        List<Map<String, Object>> entries = new ArrayList<>();
        Set<String> referenced = new HashSet<>();
        List<CTSectPr> sectPrs = sectPrsOf(doc);
        for (CTSectPr sectPr : sectPrs) {
            for (var ref : sectPr.getHeaderReferenceList()) {
                Map<String, Object> entry = refEntry("header", ref, headers, doc);
                entries.add(entry);
                if (entry.get("part") != null) {
                    referenced.add(String.valueOf(entry.get("part")));
                }
            }
            for (var ref : sectPr.getFooterReferenceList()) {
                Map<String, Object> entry = refEntry("footer", ref, footers, doc);
                entries.add(entry);
                if (entry.get("part") != null) {
                    referenced.add(String.valueOf(entry.get("part")));
                }
            }
        }
        // Parts nobody references (LibreOffice writes first/even variants unconditionally)
        for (Map.Entry<String, XWPFHeaderFooter> e : headers.entrySet()) {
            if (!referenced.contains(e.getKey())) {
                entries.add(unreferencedEntry("header", e.getKey(), e.getValue()));
            }
        }
        for (Map.Entry<String, XWPFHeaderFooter> e : footers.entrySet()) {
            if (!referenced.contains(e.getKey())) {
                entries.add(unreferencedEntry("footer", e.getKey(), e.getValue()));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("count", entries.size());
        result.put("headersFooters", entries);
        var settings = settingsIfPresent(doc);
        result.put("evenAndOddHeaders", settings != null && settings.getEvenAndOddHeadings());
        return result;
    }

    /**
     * Lists the pictures of a document and how often they are placed.
     * <p>
     * {@code inline}/{@code anchor} count the placements found in the body: POI writes
     * {@code wp:inline} while LibreOffice often anchors pictures - both forms have to be
     * readable. VML fallback shapes ({@code w:pict}) are counted as {@code vmlShapes};
     * their geometry is not parsed.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "pictures"
     */
    public Map<String, Object> getPictures(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        List<Map<String, Object>> pics = new ArrayList<>();
        for (var pic : doc.getAllPictures()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("fileName", pic.getFileName());
            pm.put("extension", pic.suggestFileExtension());
            pm.put("bytes", pic.getData() == null ? 0 : pic.getData().length);
            var size = pixelSize(pic.getData());
            if (size != null) {
                pm.put("widthPx", size[0]);
                pm.put("heightPx", size[1]);
            }
            pics.add(pm);
        }
        // Counted over the whole document tree: drawings and VML hide inside
        // mc:AlternateContent (mc:Choice / mc:Fallback), so run-level child accessors
        // would report nothing for anchored shapes.
        var documentElement = doc.getDocument();
        int inline = countDescendants(documentElement, "inline");
        int anchor = countDescendants(documentElement, "anchor");
        int vml = countDescendants(documentElement, "pict");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("count", pics.size());
        result.put("pictures", pics);
        result.put("inlinePlacements", inline);
        result.put("anchorPlacements", anchor);
        result.put("vmlShapes", vml);
        return result;
    }

    /**
     * Lists the hyperlinks of the body: internal anchors ({@code w:anchor}) and external
     * targets (resolved over the document relationships).
     * @param docHandle document handle
     * @return JSON-compatible Map with key "hyperlinks"
     */
    public Map<String, Object> getHyperlinks(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        Map<String, String> urlById = new LinkedHashMap<>();
        for (var link : doc.getHyperlinks()) {
            if (link != null && link.getId() != null) {
                urlById.put(link.getId(), link.getURL());
            }
        }
        List<Map<String, Object>> links = new ArrayList<>();
        for (XWPFParagraph p : doc.getParagraphs()) {
            for (var hlink : p.getCTP().getHyperlinkList()) {
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("paragraphText", p.getText());
                lm.put("text", textOfRuns(hlink.getRList()));
                String anchor = hlink.getAnchor();
                lm.put("anchor", anchor == null || anchor.isEmpty() ? null : anchor);
                lm.put("url", hlink.getId() == null ? null : urlById.get(hlink.getId()));
                links.add(lm);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("count", links.size());
        result.put("hyperlinks", links);
        return result;
    }

    /**
     * Summary of a document: what kind of elements it holds, how its sections are set up
     * and what the core properties say. The starting point for "what am I looking at?".
     * @param docHandle document handle
     * @return JSON-compatible Map
     */
    public Map<String, Object> getDocumentInfo(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        int paragraphs = 0;
        int tables = 0;
        int sdts = 0;
        for (IBodyElement be : doc.getBodyElements()) {
            if (be instanceof XWPFParagraph) {
                paragraphs++;
            } else if (be instanceof XWPFTable) {
                tables++;
            } else if (be instanceof XWPFSDT) {
                sdts++;
            }
        }
        List<Map<String, Object>> sections = new ArrayList<>();
        List<CTSectPr> sectPrs = sectPrsOf(doc);
        for (CTSectPr sectPr : sectPrs) {
            sections.add(sectionInfo(sectPr));
        }
        Map<String, Object> core = new LinkedHashMap<>();
        var coreProps = doc.getProperties().getCoreProperties();
        core.put("title", coreProps.getTitle());
        core.put("author", coreProps.getCreator());
        core.put("subject", coreProps.getSubject());
        core.put("keywords", coreProps.getKeywords());
        core.put("comments", coreProps.getDescription());
        var styles = doc.getStyles();
        var numbering = doc.getNumbering();
        var settings = settingsIfPresent(doc);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("bodyElementCount", doc.getBodyElements().size());
        result.put("paragraphCount", paragraphs);
        result.put("tableCount", tables);
        result.put("sdtCount", sdts);
        result.put("sectionCount", sections.size());
        XWPFComments commentsPart = commentsPartOf(doc);
        result.put("commentCount", commentsPart == null ? 0 : commentsPart.getComments().size());
        result.put("commentsPartPresent", commentsPart != null);
        result.put("sections", sections);
        result.put("stylesPresent", styles != null);
        result.put("styleCount", styles == null ? 0 : styles.getNumberOfStyles());
        result.put("numberingPresent", numbering != null);
        result.put("evenAndOddHeaders", settings != null && settings.getEvenAndOddHeadings());
        result.put("core", core);
        return result;
    }

    /**
     * Fields of one paragraph, both spellings normalised to instruction and cached value:
     * the complex form ({@code w:fldChar} begin/separate/end, what LibreOffice writes) and
     * the simple form ({@code w:fldSimple}, what POI's {@code createFieldRun()} writes).
     * @param paragraphHandle paragraph handle
     * @return JSON-compatible Map with key "fields"
     */
    public Map<String, Object> getFields(String paragraphHandle) {
        XWPFParagraph p = paragraphs.get(paragraphHandle);
        if (p == null) {
            throw notFound("Paragraph not found (invalid handle): " + paragraphHandle);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("paragraph", paragraphHandle);
        result.put("fields", collectFields(p.getCTP()));
        return result;
    }

    // ------------------------------------------------------------------------
    // Reading helpers
    // ------------------------------------------------------------------------

    /** Registers a paragraph under a fresh handle (used by every read method). */
    private String registerParagraph(XWPFParagraph p, String docHandle) {
        String ph = generateHandle("p");
        paragraphs.put(ph, p);
        paragraphDoc.put(ph, docHandle);
        return ph;
    }

    /** Registers a run under a fresh handle (used by every read method). */
    private String registerRun(XWPFRun run, String docHandle) {
        String rh = generateHandle("r");
        runs.put(rh, run);
        runDoc.put(rh, docHandle);
        return rh;
    }

    /**
     * XmlBeans exposes the content groups of {@code CTRPr} (and friends) as one list per
     * child type instead of singular getters - the first entry is the one in effect.
     */
    private static <T> T firstOf(List<T> values) {
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    /**
     * Counts descendant elements by local name with an {@link XmlCursor}.
     * <p>
     * Needed for {@code w:drawing}/{@code w:pict}: LibreOffice wraps them in
     * {@code mc:AlternateContent} with a {@code mc:Choice} and a {@code mc:Fallback}, so
     * they are not direct children of {@code w:r} and the generated child accessors of
     * {@code CTR} do not reach them. Counting by local name (not by type) keeps the XPath
     * engines out of the picture.
     * </p>
     */
    private static int countDescendants(XmlObject root, String localName) {
        if (root == null) {
            return 0;
        }
        int count = 0;
        XmlCursor cursor = root.newCursor();
        try {
            // The cursor walks tokens; depth keeps the END tokens of nested elements apart
            // from the one that closes the root's content.
            int depth = 0;
            XmlCursor.TokenType token = cursor.toFirstContentToken();
            while (token != null && !token.isNone()) {
                if (token.isStart()) {
                    depth++;
                    if (cursor.getName() != null && localName.equals(cursor.getName().getLocalPart())) {
                        count++;
                    }
                } else if (token.isEnd()) {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                }
                token = cursor.toNextToken();
            }
        } finally {
            cursor.dispose();
        }
        return count;
    }

    /** Empty strings that XmlBeans/POI use for "not set" become null. */
    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** Display name of a style id, or null when the style does not exist. */
    private static String styleName(XWPFDocument doc, String styleId) {
        if (doc == null || doc.getStyles() == null || styleId == null) {
            return null;
        }
        var style = doc.getStyles().getStyle(styleId);
        return style == null ? null : style.getName();
    }

    /** Outline level of a style, following {@code basedOn} (a paragraph inherits it), or null. */
    private static Integer outlineLevelOfStyle(XWPFDocument doc, String styleId) {
        if (doc == null || doc.getStyles() == null) {
            return null;
        }
        Set<String> seen = new HashSet<>();
        String id = styleId;
        for (int depth = 0; id != null && depth < 10 && seen.add(id); depth++) {
            var style = doc.getStyles().getStyle(id);
            if (style == null) {
                return null;
            }
            var ct = style.getCTStyle();
            if (ct != null && ct.isSetPPr() && ct.getPPr().isSetOutlineLvl()) {
                return intOf(ct.getPPr().getOutlineLvl().getVal());
            }
            id = style.getBasisStyleID();
        }
        return null;
    }

    /**
     * {@code numId}/{@code ilvl} a paragraph inherits from its style, or null.
     * Follows the {@code basedOn} chain (LibreOffice puts numbering on the parent style,
     * Word often on the concrete heading style), bounded to survive a cyclic definition.
     */
    private static BigInteger[] styleNumbering(XWPFDocument doc, String styleId) {
        if (doc == null || doc.getStyles() == null) {
            return null;
        }
        Set<String> seen = new HashSet<>();
        String id = styleId;
        for (int depth = 0; id != null && depth < 10 && seen.add(id); depth++) {
            var style = doc.getStyles().getStyle(id);
            if (style == null) {
                return null;
            }
            var ct = style.getCTStyle();
            if (ct != null && ct.isSetPPr() && ct.getPPr().isSetNumPr() && ct.getPPr().getNumPr() != null) {
                var numPr = ct.getPPr().getNumPr();
                BigInteger numId = numPr.isSetNumId() ? bigOf(numPr.getNumId().getVal()) : null;
                BigInteger ilvl = numPr.isSetIlvl() ? bigOf(numPr.getIlvl().getVal()) : null;
                return numId == null ? null : new BigInteger[]{numId, ilvl};
            }
            id = style.getBasisStyleID();
        }
        return null;
    }

    /** Number format of a list level ("bullet", "decimal", "none", ...), or null. */
    private String numFmtOf(XWPFDocument doc, BigInteger numId, Integer ilvl) {
        var lvl = lvlOf(doc == null ? null : doc.getNumbering(), numId, ilvl);
        return lvl == null || !lvl.isSetNumFmt() || lvl.getNumFmt().getVal() == null
                ? null : lvl.getNumFmt().getVal().toString();
    }

    /** Level text of a list level ("${bullet}", "%1.", ...), or null. */
    private String lvlTextOf(XWPFDocument doc, BigInteger numId, Integer ilvl) {
        var lvl = lvlOf(doc == null ? null : doc.getNumbering(), numId, ilvl);
        return lvl == null || !lvl.isSetLvlText() ? null : strOf(lvl.getLvlText().getVal());
    }

    private static org.openxmlformats.schemas.wordprocessingml.x2006.main.CTLvl
            lvlOf(XWPFNumbering numbering, BigInteger numId, Integer ilvl) {
        if (numbering == null || numId == null) {
            return null;
        }
        var num = numbering.getNum(numId);
        if (num == null || num.getCTNum() == null || num.getCTNum().getAbstractNumId() == null) {
            return null;
        }
        var abstractNum = numbering.getAbstractNum(bigOf(num.getCTNum().getAbstractNumId().getVal()));
        if (abstractNum == null || abstractNum.getCTAbstractNum() == null) {
            return null;
        }
        int wanted = ilvl == null ? 0 : ilvl;
        for (var lvl : abstractNum.getCTAbstractNum().getLvlList()) {
            Integer level = lvl.getIlvl() == null ? null : intOf(lvl.getIlvl());
            if (level != null && level == wanted) {
                return lvl;
            }
        }
        return null;
    }

    /** Level definitions of one abstract numbering. */
    private static List<Map<String, Object>> levelsOf(XWPFNumbering numbering, BigInteger abstractId) {
        List<Map<String, Object>> levels = new ArrayList<>();
        if (abstractId == null) {
            return levels;
        }
        var abstractNum = numbering.getAbstractNum(abstractId);
        if (abstractNum == null || abstractNum.getCTAbstractNum() == null) {
            return levels;
        }
        for (var lvl : abstractNum.getCTAbstractNum().getLvlList()) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("ilvl", lvl.getIlvl() == null ? null : intOf(lvl.getIlvl()));
            lm.put("numFmt", lvl.isSetNumFmt() && lvl.getNumFmt().getVal() != null
                    ? lvl.getNumFmt().getVal().toString() : null);
            lm.put("lvlText", lvl.isSetLvlText() ? lvl.getLvlText().getVal() : null);
            lm.put("start", lvl.isSetStart() ? intOf(lvl.getStart().getVal()) : null);
            levels.add(lm);
        }
        return levels;
    }

    /** Breaks of all runs of a paragraph: "page" for a page break, "line" otherwise. */
    private static List<String> breaksOf(CTP ctp) {
        List<String> breaks = new ArrayList<>();
        for (var ctr : ctp.getRList()) {
            for (var br : ctr.getBrList()) {
                breaks.add(br.isSetType() && br.getType() != null ? br.getType().toString() : "line");
            }
        }
        return breaks;
    }

    /** Text of {@code w:t} children of the given runs. */
    private static String textOfRuns(List<? extends org.openxmlformats.schemas.wordprocessingml.x2006.main.CTR> ctrs) {
        StringBuilder sb = new StringBuilder();
        for (var ctr : ctrs) {
            for (var t : ctr.getTList()) {
                String v = t.getStringValue();
                if (v != null) {
                    sb.append(v);
                }
            }
        }
        return sb.toString();
    }

    /** Text inside the hyperlinks of a paragraph (not covered by {@code getText()}). */
    private static String hyperlinkTextOf(CTP ctp) {
        StringBuilder sb = new StringBuilder();
        for (var hlink : ctp.getHyperlinkList()) {
            sb.append(textOfRuns(hlink.getRList()));
        }
        return sb.toString();
    }

    /**
     * Reads the fields of a paragraph, complex ({@code w:fldChar}) and simple
     * ({@code w:fldSimple}) alike. A field that is opened but not closed in this
     * paragraph is reported with {@code unterminated: true} - LibreOffice lets a TOC
     * field run across paragraphs.
     */
    private static List<Map<String, Object>> collectFields(CTP ctp) {
        List<Map<String, Object>> fields = new ArrayList<>();
        StringBuilder instr = new StringBuilder();
        StringBuilder cache = new StringBuilder();
        boolean inField = false;
        boolean inCache = false;
        for (var ctr : ctp.getRList()) {
            for (var fldChar : ctr.getFldCharList()) {
                String type = fldChar.getFldCharType() == null ? "" : fldChar.getFldCharType().toString();
                if (type.contains("begin")) {
                    if (inField) {
                        fields.add(fieldEntry(instr.toString(), cache.toString(), true));
                    }
                    inField = true;
                    inCache = false;
                    instr.setLength(0);
                    cache.setLength(0);
                } else if (type.contains("separate")) {
                    inCache = true;
                } else if (type.contains("end")) {
                    fields.add(fieldEntry(instr.toString(), cache.toString(), false));
                    inField = false;
                    inCache = false;
                    instr.setLength(0);
                    cache.setLength(0);
                }
            }
            for (var it : ctr.getInstrTextList()) {
                String v = it.getStringValue();
                if (v == null) {
                    continue;
                }
                if (inCache) {
                    cache.append(v);
                } else if (inField) {
                    instr.append(v);
                }
            }
            if (inCache) {
                for (var t : ctr.getTList()) {
                    String v = t.getStringValue();
                    if (v != null) {
                        cache.append(v);
                    }
                }
            }
        }
        if (inField) {
            fields.add(fieldEntry(instr.toString(), cache.toString(), true));
        }
        for (var simple : ctp.getFldSimpleList()) {
            fields.add(fieldEntry(simple.getInstr(), textOfRuns(simple.getRList()), false));
        }
        return fields;
    }

    private static Map<String, Object> fieldEntry(String instr, String cached, boolean unterminated) {
        Map<String, Object> fm = new LinkedHashMap<>();
        fm.put("instr", instr == null ? "" : instr.trim());
        fm.put("cached", cached == null ? "" : cached.trim());
        if (unterminated) {
            fm.put("unterminated", true);
        }
        return fm;
    }

    /** Counts fldChar markers of a paragraph (begin, separate, end). */
    private static int[] countFieldMarkers(CTP ctp) {
        int[] counts = new int[3];
        for (var ctr : ctp.getRList()) {
            for (var fldChar : ctr.getFldCharList()) {
                String type = fldChar.getFldCharType() == null ? "" : fldChar.getFldCharType().toString();
                if (type.contains("begin")) {
                    counts[0]++;
                } else if (type.contains("separate")) {
                    counts[1]++;
                } else if (type.contains("end")) {
                    counts[2]++;
                }
            }
        }
        return counts;
    }

    /** The settings part of a document - read only, never created as a side effect. */
    private static XWPFSettings settingsIfPresent(XWPFDocument doc) {
        for (var part : doc.getRelations()) {
            if (part instanceof XWPFSettings settings) {
                return settings;
            }
        }
        return null;
    }

    /** docPartGallery of an SDT block (e.g. "Table of Contents"), or null. */
    private static String galleryOf(
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSdtBlock block) {
        if (block == null || !block.isSetSdtPr() || block.getSdtPr() == null) {
            return null;
        }
        var sdtPr = block.getSdtPr();
        if (!sdtPr.isSetDocPartObj() || sdtPr.getDocPartObj() == null
                || !sdtPr.getDocPartObj().isSetDocPartGallery()) {
            return null;
        }
        return strOf(sdtPr.getDocPartObj().getDocPartGallery().getVal());
    }

    /** Section properties of a document: the body-level one plus every paragraph-level one. */
    private static List<CTSectPr> sectPrsOf(XWPFDocument doc) {
        List<CTSectPr> sectPrs = new ArrayList<>();
        var body = doc.getDocument().getBody();
        if (body != null && body.isSetSectPr() && body.getSectPr() != null) {
            sectPrs.add(body.getSectPr());
        }
        for (XWPFParagraph p : doc.getParagraphs()) {
            var ctp = p.getCTP();
            if (ctp.isSetPPr() && ctp.getPPr() != null && ctp.getPPr().isSetSectPr()
                    && ctp.getPPr().getSectPr() != null) {
                sectPrs.add(ctp.getPPr().getSectPr());
            }
        }
        return sectPrs;
    }

    /** Page setup of one section: orientation, page and margins in cm, header/footer refs. */
    private static Map<String, Object> sectionInfo(CTSectPr sectPr) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", sectPr.isSetType() && sectPr.getType().getVal() != null
                ? sectPr.getType().getVal().toString() : "nextPage");
        Double widthCm = null;
        Double heightCm = null;
        if (sectPr.isSetPgSz() && sectPr.getPgSz() != null) {
            var pgSz = sectPr.getPgSz();
            widthCm = pgSz.isSetW() ? cm(intOf(pgSz.getW())) : null;
            heightCm = pgSz.isSetH() ? cm(intOf(pgSz.getH())) : null;
            if (pgSz.isSetOrient() && pgSz.getOrient() != null) {
                s.put("orientation", pgSz.getOrient().toString());
            } else if (widthCm != null && heightCm != null) {
                s.put("orientation", widthCm > heightCm ? "landscape" : "portrait");
                s.put("orientationInferred", true);   // LibreOffice omits w:orient
            }
        }
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("widthCm", widthCm);
        page.put("heightCm", heightCm);
        s.put("page", page);
        if (sectPr.isSetPgMar() && sectPr.getPgMar() != null) {
            var mar = sectPr.getPgMar();
            Map<String, Object> margins = new LinkedHashMap<>();
            // CTPageMar offers plain getters only (unset attributes come back as null)
            margins.put("topCm", cm(intOf(mar.getTop())));
            margins.put("bottomCm", cm(intOf(mar.getBottom())));
            margins.put("leftCm", cm(intOf(mar.getLeft())));
            margins.put("rightCm", cm(intOf(mar.getRight())));
            margins.put("headerCm", cm(intOf(mar.getHeader())));
            margins.put("footerCm", cm(intOf(mar.getFooter())));
            s.put("margins", margins);
        }
        List<String> headerTypes = new ArrayList<>();
        for (var ref : sectPr.getHeaderReferenceList()) {
            headerTypes.add(ref.getType() == null ? "default" : ref.getType().toString());
        }
        List<String> footerTypes = new ArrayList<>();
        for (var ref : sectPr.getFooterReferenceList()) {
            footerTypes.add(ref.getType() == null ? "default" : ref.getType().toString());
        }
        s.put("headerTypes", headerTypes);
        s.put("footerTypes", footerTypes);
        s.put("titlePg", sectPr.isSetTitlePg());
        return s;
    }

    // ========================================================================
    // Document attachments: page setup and core properties (docs/js/docx.md §9.2/§9.3)
    // ========================================================================

    /** Option keys of {@link #setPageSetup(String, Map)} - all optional, only given keys are written. */
    private static final String[] PAGE_SETUP_KEYS = {
            "pageWidthCm", "pageHeightCm", "marginTopCm", "marginBottomCm",
            "marginLeftCm", "marginRightCm", "headerCm", "footerCm", "gutterCm", "orientation"};

    /** Option keys of {@link #setDocumentMeta(String, Map)} - all optional. */
    private static final String[] DOCUMENT_META_KEYS = {"title", "author", "subject", "keywords", "comments"};

    /** Smallest/largest page dimension {@link #setPageSetup(String, Map)} accepts (cm). */
    private static final double MIN_PAGE_CM = 1.0;
    private static final double MAX_PAGE_CM = 200.0;

    /** Largest page margin {@link #setPageSetup(String, Map)} accepts (cm). */
    private static final double MAX_MARGIN_CM = 25.0;

    /**
     * cm -> twips as {@code BigInteger}. {@code w:pgSz/@w} and the {@code w:pgMar} attributes
     * are union attribute types, so XmlBeans exposes them as {@code setW(Object)} - the value
     * type of the members is {@code BigInteger} (measured on poi-ooxml-lite 5.5.1).
     */
    private static BigInteger twipsOf(double cm) {
        return BigInteger.valueOf(Math.round(cm * TWIPS_PER_CM));
    }

    private static STPageOrientation.Enum orientationEnum(String fn, String value) {
        if ("landscape".equalsIgnoreCase(value)) {
            return STPageOrientation.LANDSCAPE;
        }
        if ("portrait".equalsIgnoreCase(value)) {
            return STPageOrientation.PORTRAIT;
        }
        throw new PoiUserRuntimeException(fn + ": option 'orientation' must be \"portrait\" or "
                + "\"landscape\", but was: '" + value + "'");
    }

    /**
     * Page size and page margins of the document's body section - created when the document
     * has none, which is the case for <em>every</em> document built by
     * {@link #createDocument(String)}: without a {@code w:sectPr} the paper format is not a
     * property of the file at all, and Word/LibreOffice substitute their own defaults
     * (measured 2026-10-17: the same A4 sketch printed as Letter on a US-default Word).
     * <p>
     * Partial update: only the keys that are given are written, everything else keeps its
     * value. Lengths are in cm like everywhere else in this toolbox and land as twips.
     * {@code orientation} writes {@code w:pgSz/@w:orient} explicitly; left out, the attribute
     * stays away and the reader reports {@code orientationInferred} - the LibreOffice form.
     * </p>
     * @param docHandle document handle
     * @param options   {@code pageWidthCm, pageHeightCm, marginTopCm, marginBottomCm,
     *                  marginLeftCm, marginRightCm, headerCm, footerCm, gutterCm,
     *                  orientation:"portrait"|"landscape"} - at least one of them
     * @return the section in exactly the shape {@link #getDocumentInfo(String)} reports,
     *         so the caller can verify the values without reopening the file
     */
    public Map<String, Object> setPageSetup(String docHandle, Map<String, Object> options) {
        String fn = "setPageSetup";
        XWPFDocument doc = requireDocument(docHandle);
        requireKnownOptions(fn, options, PAGE_SETUP_KEYS);
        if (options == null || options.isEmpty()) {
            throw new PoiUserRuntimeException(fn + ": at least one option is needed (known: "
                    + String.join(", ", PAGE_SETUP_KEYS) + "). See docx.help().");
        }
        var body = doc.getDocument().getBody();
        if (body == null) {
            throw new PoiUserRuntimeException(fn + ": document has no body element.");
        }
        CTSectPr sect = body.isSetSectPr() && body.getSectPr() != null
                ? body.getSectPr() : body.addNewSectPr();

        Double pageWidth = optNumber(fn, options, "pageWidthCm", MIN_PAGE_CM, MAX_PAGE_CM, null);
        Double pageHeight = optNumber(fn, options, "pageHeightCm", MIN_PAGE_CM, MAX_PAGE_CM, null);
        boolean orientGiven = options.containsKey("orientation");
        if (pageWidth != null || pageHeight != null || orientGiven) {
            var pgSz = sect.isSetPgSz() && sect.getPgSz() != null ? sect.getPgSz() : sect.addNewPgSz();
            if (pageWidth != null) {
                pgSz.setW(twipsOf(pageWidth));
            }
            if (pageHeight != null) {
                pgSz.setH(twipsOf(pageHeight));
            }
            if (orientGiven) {
                pgSz.setOrient(orientationEnum(fn, optString(fn, options, "orientation", "portrait")));
            }
        }

        String[] marginKeys = {"marginTopCm", "marginBottomCm", "marginLeftCm", "marginRightCm",
                "headerCm", "footerCm", "gutterCm"};
        for (String key : marginKeys) {
            if (!options.containsKey(key)) {
                continue;
            }
            Double value = optNumber(fn, options, key, 0.0, MAX_MARGIN_CM, null);
            var pgMar = sect.isSetPgMar() && sect.getPgMar() != null
                    ? sect.getPgMar() : sect.addNewPgMar();
            BigInteger twips = twipsOf(value);
            switch (key) {
                case "marginTopCm" -> pgMar.setTop(twips);
                case "marginBottomCm" -> pgMar.setBottom(twips);
                case "marginLeftCm" -> pgMar.setLeft(twips);
                case "marginRightCm" -> pgMar.setRight(twips);
                case "headerCm" -> pgMar.setHeader(twips);
                case "footerCm" -> pgMar.setFooter(twips);
                default -> pgMar.setGutter(twips);
            }
        }
        return sectionInfo(sect);
    }

    /**
     * Core properties of a document (title, author, subject, keywords, comments) - a document
     * built by {@link #createDocument()} otherwise keeps the library defaults (author
     * "Apache POI", everything else empty).
     * <p>
     * Partial update as in {@link #setPageSetup(String, Map)}. Note the spelling of the
     * subject setter: POI's {@code CoreProperties} offers {@code getSubject()} but writes via
     * {@code setSubjectProperty()} - there is no {@code setSubject()} (measured on
     * poi-ooxml 5.5.1). {@code comments} is the {@code dc:description} field, which is what
     * Word labels „Kommentar"; the German UI calls {@code dc:subject} „Zusammenfassung".
     * </p>
     * @return all five keys as they stand afterwards, in the shape of {@code getDocumentInfo().core}
     */
    public Map<String, Object> setDocumentMeta(String docHandle, Map<String, Object> options) {
        String fn = "setDocumentMeta";
        XWPFDocument doc = requireDocument(docHandle);
        requireKnownOptions(fn, options, DOCUMENT_META_KEYS);
        if (options == null || options.isEmpty()) {
            throw new PoiUserRuntimeException(fn + ": at least one option is needed (known: "
                    + String.join(", ", DOCUMENT_META_KEYS) + "). See docx.help().");
        }
        var core = doc.getProperties().getCoreProperties();
        String title = optString(fn, options, "title", null);
        if (title != null) {
            core.setTitle(title);
        }
        String author = optString(fn, options, "author", null);
        if (author != null) {
            core.setCreator(author);
        }
        String subject = optString(fn, options, "subject", null);
        if (subject != null) {
            core.setSubjectProperty(subject);
        }
        String keywords = optString(fn, options, "keywords", null);
        if (keywords != null) {
            core.setKeywords(keywords);
        }
        String comments = optString(fn, options, "comments", null);
        if (comments != null) {
            core.setDescription(comments);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("title", core.getTitle());
        result.put("author", core.getCreator());
        result.put("subject", core.getSubject());
        result.put("keywords", core.getKeywords());
        result.put("comments", core.getDescription());
        return result;
    }

    // ========================================================================
    // Word comments (w:comment): lesen und entfernen - neue anlegen ist offen,
    // docs/js/docx.md §9.7
    // ========================================================================

    /** The {@code w:id} attribute of comment markup - qualified, unlike {@code wp:docPr/@id}. */
    private static final QName QNAME_W_ID = new QName(
            "http://schemas.openxmlformats.org/wordprocessingml/2006/main", "id");

    /** The three markup elements that anchor a comment in the document. */
    private static final List<String> COMMENT_MARKUP =
            List.of("commentRangeStart", "commentRangeEnd", "commentReference");

    /** Areas an anchor is found in - the values of {@code anchorScopes}. */
    private static final String SCOPE_BODY = "body";
    private static final String SCOPE_TABLE = "table";
    private static final String SCOPE_HEADER_FOOTER = "headerFooter";

    /**
     * Places where Word may anchor a comment and this toolbox does not reach: the footnote and
     * endnote parts, and text inside shapes ({@code wps:txbx}, which is not even readable -
     * docs/js/docx.md §1.4). {@link #getComments(String)} reports them as {@code scopesNotScanned},
     * so that "found no anchor" never quietly means "there is no anchor".
     */
    private static final List<String> SCOPES_NOT_SCANNED = List.of("footnotes", "endnotes", "shapeText");

    /** One paragraph's XML, the area it belongs to, and its position in the body flow (or null). */
    private record ScannedParagraph(CTP ctp, String scope, Integer bodyPos) { }

    /** The anchors of a document: the areas each id appears in, and its first body position. */
    private record CommentAnchors(Map<String, List<String>> scopesById,
                                  Map<String, Integer> bodyPosById) {
        List<String> scopesOf(String id) {
            List<String> scopes = scopesById.get(id);
            return scopes == null ? List.of() : scopes;
        }

        Integer bodyPosOf(String id) {
            return bodyPosById.get(id);
        }

        Set<String> ids() {
            return scopesById.keySet();
        }
    }

    /**
     * The comments part when the document has one - taken from the relations exactly like
     * {@link #settingsIfPresent(XWPFDocument)}, because "this document has no comments" must
     * answer with null and not with an exception on the way.
     */
    private static XWPFComments commentsPartOf(XWPFDocument doc) {
        for (var part : doc.getRelations()) {
            if (part instanceof XWPFComments comments) {
                return comments;
            }
        }
        return null;
    }

    /**
     * The ids anchored in one paragraph - {@code w:commentRangeStart}, {@code w:commentRangeEnd}
     * and the {@code w:commentReference} inside its runs, in document order, free of duplicates.
     * POI models none of the three range elements (no {@code XWPFCommentRangeStart} in 5.5.1,
     * measured), so this walks tokens the way {@link #drawingNodes(XmlObject)} walks shapes.
     */
    private static List<String> commentIdsOf(CTP ctp) {
        List<String> ids = new ArrayList<>();
        if (ctp == null) {
            return ids;
        }
        XmlCursor cursor = ctp.newCursor();
        try {
            int depth = 0;
            XmlCursor.TokenType token = cursor.toFirstContentToken();
            while (token != null && !token.isNone()) {
                if (token.isStart()) {
                    depth++;
                    QName name = cursor.getName();
                    if (name != null && COMMENT_MARKUP.contains(name.getLocalPart())) {
                        String id = trimOf(cursor.getAttributeText(QNAME_W_ID));
                        if (id != null && !ids.contains(id)) {
                            ids.add(id);
                        }
                    }
                } else if (token.isEnd()) {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                }
                token = cursor.toNextToken();
            }
        } finally {
            cursor.dispose();
        }
        return ids;
    }

    private static String trimOf(String value) {
        return value == null ? null : value.trim();
    }

    /**
     * Every paragraph the comment machinery can reach, in document order: body-level paragraphs
     * (whose position counts all body elements, so it matches {@code getBodyElements()}'s "pos"),
     * the paragraphs of table cells including tables nested in cells, and the paragraphs of every
     * header and footer part. The parts are walked through {@code getBodyElements()} on purpose:
     * POI's {@code XWPFHeaderFooter.getTables()} declares ArrayIndexOutOfBoundsException (measured
     * on 5.5.1), the body-element list does not.
     */
    private static List<ScannedParagraph> commentScan(XWPFDocument doc) {
        List<ScannedParagraph> scan = new ArrayList<>();
        int pos = 0;
        for (IBodyElement element : doc.getBodyElements()) {
            if (element instanceof XWPFParagraph paragraph) {
                scan.add(new ScannedParagraph(paragraph.getCTP(), SCOPE_BODY, pos));
            } else if (element instanceof XWPFTable table) {
                collectTable(table, SCOPE_TABLE, scan);
            }
            pos++;
        }
        for (XWPFHeader header : doc.getHeaderList()) {
            collectBodyElements(header.getBodyElements(), scan);
        }
        for (XWPFFooter footer : doc.getFooterList()) {
            collectBodyElements(footer.getBodyElements(), scan);
        }
        return scan;
    }

    /** Body elements of a header or footer part - a table there is still header/footer area. */
    private static void collectBodyElements(List<IBodyElement> elements, List<ScannedParagraph> into) {
        for (IBodyElement element : elements) {
            if (element instanceof XWPFParagraph paragraph) {
                into.add(new ScannedParagraph(paragraph.getCTP(), SCOPE_HEADER_FOOTER, null));
            } else if (element instanceof XWPFTable table) {
                collectTable(table, SCOPE_HEADER_FOOTER, into);
            }
        }
    }

    /** The cell paragraphs of a table, then the same for every table nested in those cells. */
    private static void collectTable(XWPFTable table, String scope, List<ScannedParagraph> into) {
        for (XWPFTableRow row : table.getRows()) {
            for (XWPFTableCell cell : row.getTableCells()) {
                for (XWPFParagraph paragraph : cell.getParagraphs()) {
                    into.add(new ScannedParagraph(paragraph.getCTP(), scope, null));
                }
                for (XWPFTable nested : cell.getTables()) {
                    collectTable(nested, scope, into);
                }
            }
        }
    }

    /** Scans once and folds the paragraph ids into "id to areas" plus "id to first body position". */
    private static CommentAnchors scanCommentAnchors(XWPFDocument doc) {
        Map<String, List<String>> scopesById = new LinkedHashMap<>();
        Map<String, Integer> bodyPosById = new LinkedHashMap<>();
        for (ScannedParagraph sp : commentScan(doc)) {
            for (String id : commentIdsOf(sp.ctp())) {
                List<String> scopes = scopesById.get(id);
                if (scopes == null) {
                    scopes = new ArrayList<>();
                    scopesById.put(id, scopes);
                }
                if (!scopes.contains(sp.scope())) {
                    scopes.add(sp.scope());
                }
                if (sp.bodyPos() != null && !bodyPosById.containsKey(id)) {
                    bodyPosById.put(id, sp.bodyPos());
                }
            }
        }
        return new CommentAnchors(scopesById, bodyPosById);
    }

    /**
     * Every Word comment of the document: author, initials, date and text of the comment body,
     * plus where it is anchored. Anchors are looked for in body paragraphs, table cells (nested
     * tables included) and header/footer parts; {@code scopesNotScanned} names what stays out of
     * reach, so an empty {@code anchorScopes} means "not in the scanned areas", never "none".
     * Both half states are reported instead of dropped: a body without anchor and an anchor
     * without body ({@code anchorsWithoutComment}) - the latter is what a partial deletion leaves.
     *
     * @param docHandle document handle
     * @return JSON-compatible Map with "count", "comments", "anchorsWithoutComment",
     *         "scopesNotScanned"
     */
    public Map<String, Object> getComments(String docHandle) {
        XWPFDocument doc = requireDocument(docHandle);
        XWPFComments part = commentsPartOf(doc);
        CommentAnchors anchors = scanCommentAnchors(doc);
        List<Map<String, Object>> items = new ArrayList<>();
        List<String> withBody = new ArrayList<>();
        if (part != null) {
            for (XWPFComment comment : part.getComments()) {
                Map<String, Object> cm = new LinkedHashMap<>();
                String id = comment.getId();
                Calendar date = comment.getDate();
                cm.put("id", id);
                cm.put("author", comment.getAuthor());
                cm.put("initials", comment.getInitials());
                cm.put("date", date == null ? null
                        : java.time.format.DateTimeFormatter.ISO_INSTANT.format(date.toInstant()));
                cm.put("text", comment.getText());
                cm.put("paragraphPos", id == null ? null : anchors.bodyPosOf(id));
                cm.put("anchorScopes", id == null ? List.of() : anchors.scopesOf(id));
                items.add(cm);
                if (id != null) {
                    withBody.add(id);
                }
            }
        }
        List<String> orphanAnchors = new ArrayList<>();
        for (String id : anchors.ids()) {
            if (!withBody.contains(id)) {
                orphanAnchors.add(id);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("count", items.size());
        result.put("comments", items);
        result.put("anchorsWithoutComment", orphanAnchors);
        result.put("scopesNotScanned", SCOPES_NOT_SCANNED);
        return result;
    }

    /**
     * Removes one comment and its markup - in every area the scan reaches, so a comment anchored
     * in a table cell loses its {@code w:commentRangeStart}, its {@code w:commentRangeEnd} and its
     * reference run just like one in the body. Leaving those behind is the failure mode this whole
     * method is about: Word keeps showing the marker of a comment that no longer exists, and the
     * scan would not have seen it. POI only manages the comment part itself and indexes by list
     * position while this API speaks {@code w:id} - both translations happen here.
     * <p>
     * The emptied {@code word/comments.xml} stays in the package (a {@code w:comments} without
     * children); dropping the part would mean rewriting the relationship graph for nothing gained.
     * Markup in {@code scopesNotScanned} cannot be cleaned here - {@code getComments} reports it.
     * </p>
     * @param docHandle document handle
     * @param commentId the {@code w:id} as a string - {@link #getComments(String)} lists them
     * @return where the comment was anchored, what was removed, and what is left
     */
    public Map<String, Object> removeComment(String docHandle, String commentId) {
        String fn = "removeComment";
        XWPFDocument doc = requireDocument(docHandle);
        String id = commentId == null ? "" : commentId.trim();
        if (id.isEmpty()) {
            throw new PoiUserRuntimeException(fn + ": argument 'commentId' must be the w:id of an "
                    + "existing comment (getComments lists them), but was: '" + commentId + "'");
        }
        XWPFComments part = commentsPartOf(doc);
        List<XWPFComment> all = part == null ? List.of() : part.getComments();
        int index = -1;
        for (int i = 0; i < all.size(); i++) {
            if (id.equals(all.get(i).getId())) {
                index = i;
                break;
            }
        }
        if (part == null) {
            throw new PoiUserRuntimeException(fn + ": this document has no comments part at all, "
                    + "so w:id '" + id + "' cannot be removed (getComments reports 0).");
        }
        if (index < 0) {
            throw new PoiUserRuntimeException(fn + ": this document has no comment with w:id '" + id
                    + "' - its comments part holds " + all.size() + " (getComments lists them).");
        }
        List<String> anchoredIn = scanCommentAnchors(doc).scopesOf(id);
        boolean removedFromPart = part.removeComment(index);
        List<String> scopesCleaned = new ArrayList<>();
        int markupRemoved = removeCommentMarkup(doc, id, scopesCleaned);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("removedId", id);
        result.put("removedFromPart", removedFromPart);
        result.put("anchorScopes", anchoredIn);
        result.put("markupElementsRemoved", markupRemoved);
        result.put("scopesCleaned", scopesCleaned);
        result.put("remaining", part.getComments().size());
        result.put("anchorsWithoutComment", getComments(docHandle).get("anchorsWithoutComment"));
        return result;
    }

    /**
     * Removes every markup element carrying this id. The scan is rebuilt before each single
     * removal, and one removal restarts the loop: a cursor that lives on across the deletion under
     * it loses its footing (docs/js/docx.md §8, where exactly this broke drawingNodes()), and a
     * comment has three elements - the restart is not a performance question here.
     */
    private static int removeCommentMarkup(XWPFDocument doc, String id, List<String> scopesCleaned) {
        int removed = 0;
        boolean again = true;
        while (again) {
            again = false;
            for (ScannedParagraph sp : commentScan(doc)) {
                if (removeMarkupIn(sp.ctp(), id) > 0) {
                    removed++;
                    if (!scopesCleaned.contains(sp.scope())) {
                        scopesCleaned.add(sp.scope());
                    }
                    again = true;
                    break;
                }
            }
        }
        return removed;
    }

    /** Removes the first markup element of this paragraph that carries the id (0 or 1). */
    private static int removeMarkupIn(CTP ctp, String id) {
        XmlCursor cursor = ctp.newCursor();
        try {
            int depth = 0;
            XmlCursor.TokenType token = cursor.toFirstContentToken();
            while (token != null && !token.isNone()) {
                if (token.isStart()) {
                    depth++;
                    QName name = cursor.getName();
                    if (name != null && COMMENT_MARKUP.contains(name.getLocalPart())
                            && id.equals(trimOf(cursor.getAttributeText(QNAME_W_ID)))) {
                        boolean reference = "commentReference".equals(name.getLocalPart());
                        cursor.removeXml();
                        if (reference) {
                            dropRunWithoutContent(cursor);
                        }
                        return 1;
                    }
                } else if (token.isEnd()) {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                }
                token = cursor.toNextToken();
            }
        } finally {
            cursor.dispose();
        }
        return 0;
    }

    /**
     * A run whose only content was the reference would stay behind as an empty run and show up in
     * {@code getRuns()} forever, so it goes with the reference. Formatting ({@code w:rPr}) is not
     * content, and anything else (text, break, picture, field) keeps the run alive.
     */
    private static void dropRunWithoutContent(XmlCursor whereMarkupWas) {
        try {
            if (!whereMarkupWas.toParent()) {
                return;
            }
            QName at = whereMarkupWas.getName();
            if (at == null || !"r".equals(at.getLocalPart())) {
                return;
            }
            XmlCursor probe = whereMarkupWas.newCursor();
            boolean hasContent = false;
            try {
                int depth = 0;
                XmlCursor.TokenType token = probe.toFirstContentToken();
                while (token != null && !token.isNone()) {
                    if (token.isStart()) {
                        depth++;
                        QName child = probe.getName();
                        if (child != null && !"rPr".equals(child.getLocalPart())) {
                            hasContent = true;
                            break;
                        }
                    } else if (token.isEnd()) {
                        if (depth == 0) {
                            break;
                        }
                        depth--;
                    } else if (token.isText() && !probe.getTextValue().trim().isEmpty()) {
                        hasContent = true;
                        break;
                    }
                    token = probe.toNextToken();
                }
            } finally {
                probe.dispose();
            }
            if (!hasContent) {
                whereMarkupWas.removeXml();
            }
        } catch (RuntimeException ignored) {
            // the comment is gone already; a leftover empty run is cosmetic, not damage
        }
    }

    /** Header/footer parts of one kind, keyed by part name (/word/footer2.xml). */
    private static Map<String, XWPFHeaderFooter> partsByName(
            List<? extends XWPFHeaderFooter> parts, String kind) {
        Map<String, XWPFHeaderFooter> byName = new LinkedHashMap<>();
        for (XWPFHeaderFooter part : parts) {
            String name = partNameOf(part);
            if (name != null) {
                byName.put(name, part);
            }
        }
        return byName;
    }

    private static String partNameOf(XWPFHeaderFooter part) {
        try {
            return part == null || part.getPackagePart() == null || part.getPackagePart().getPartName() == null
                    ? null : part.getPackagePart().getPartName().getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** One header/footer entry, described through the section reference that uses it. */
    private Map<String, Object> refEntry(String kind,
                                         org.openxmlformats.schemas.wordprocessingml.x2006.main.CTHdrFtrRef ref,
                                         Map<String, XWPFHeaderFooter> parts, XWPFDocument doc) {
        Map<String, Object> em = new LinkedHashMap<>();
        em.put("kind", kind);
        em.put("type", ref.getType() == null ? "default" : ref.getType().toString());
        String partName = null;
        try {
            var pkg = doc.getPartById(ref.getId());
            partName = pkg == null || pkg.getPartName() == null ? null : pkg.getPartName().getName();
        } catch (RuntimeException e) {
            // unresolvable relationship: reported as resolved=false below
        }
        em.put("part", partName);
        XWPFHeaderFooter part = partName == null ? null : parts.get(partName);
        if (part == null) {
            em.put("resolved", false);
            return em;
        }
        em.put("text", part.getText());
        List<Map<String, Object>> fields = new ArrayList<>();
        for (XWPFParagraph p : part.getParagraphs()) {
            fields.addAll(collectFields(p.getCTP()));
        }
        em.put("fields", fields);
        em.put("paragraphCount", part.getParagraphs().size());
        return em;
    }

    private Map<String, Object> unreferencedEntry(String kind, String partName, XWPFHeaderFooter part) {
        Map<String, Object> em = new LinkedHashMap<>();
        em.put("kind", kind);
        em.put("type", "unreferenced");
        em.put("part", partName);
        em.put("text", part.getText());
        List<Map<String, Object>> fields = new ArrayList<>();
        for (XWPFParagraph p : part.getParagraphs()) {
            fields.addAll(collectFields(p.getCTP()));
        }
        em.put("fields", fields);
        em.put("paragraphCount", part.getParagraphs().size());
        return em;
    }

    /** Pixel size of an embedded image, or null when the format cannot be read. */
    private static int[] pixelSize(byte[] data) {
        if (data == null || data.length < 24) {
            return null;
        }
        try (ByteArrayInputStream in = new ByteArrayInputStream(data)) {
            BufferedImage image = ImageIO.read(in);
            return image == null ? null : new int[]{image.getWidth(), image.getHeight()};
        } catch (IOException | RuntimeException e) {
            return null;
        }
     }

    /** half-points (w:sz) -> pt; deliberately not {@link #pt(Integer)}, that one is twips. */
    private static Double halfPointsToPt(Integer halfPoints) {
        if (halfPoints == null) {
            return null;
        }
        return Math.round(halfPoints / 2.0 * 20.0) / 20.0;   // keep the 0.05 pt resolution
    }

    /** twips -> cm, with POI's {@code -1} ("not set") becoming null. */
    private static Double cmOrNull(int twips) {
        return twips < 0 ? null : cm(twips);
    }

    /** twips -> pt, with POI's {@code -1} ("not set") becoming null. */
    private static Double ptOrNull(int twips) {
        return twips < 0 ? null : pt(twips);
    }

    /** twips -> cm, rounded to 0.01 cm. */
    private static Double cm(Integer twips) {        if (twips == null) {
            return null;
        }
        return Math.round(twips / TWIPS_PER_CM * 100.0) / 100.0;
    }

    /** twips -> pt, rounded to 0.05 pt. */
    private static Double pt(Integer twips) {
        if (twips == null) {
            return null;
        }
        return Math.round(twips / TWIPS_PER_PT * 20.0) / 20.0;
    }

    /**
     * XMLBeans returns measure and count values either as {@code BigInteger} or as
     * {@code Object} (attribute types built on anonymous simpleTypes), so the readers go
     * through this converter instead of assuming a static type.
     */
    private static Integer intOf(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return new BigInteger(String.valueOf(value).trim()).intValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Same as {@link #intOf(Object)} for the places that keep the {@code BigInteger}. */
    private static BigInteger bigOf(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigInteger big) {
            return big;
        }
        if (value instanceof Number number) {
            return BigInteger.valueOf(number.longValue());
        }
        try {
            return new BigInteger(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Any XMLBeans simple value as text (hex colours, level text, gallery names). */
    private static String strOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    // ========================================================================
    // Writing: tables (M1, Aufgabe 1) and paragraph formatting (Aufgabe 2)
    // ========================================================================

    /**
     * Creates a table at the end of the body and returns its handle.
     * <p>
     * Options (all optional, unknown keys are an error):
     * </p>
     * <ul>
     *   <li>{@code style} – style id or name of a table style that already exists</li>
     *   <li>{@code borders} – {@code "single"} (default) or {@code "none"}; borders are set
     *       directly on the table so that a document without a styles part still shows a grid</li>
     *   <li>{@code widths} – per column: {@code "4.5cm"}, {@code "25%"} or {@code "auto"}</li>
     *   <li>{@code header} – texts for the first row</li>
     *   <li>{@code align} – per column: {@code "left"|"right"|"center"|"both"}</li>
     * </ul>
     *
     * @param docHandle document handle
     * @param rows row count, at least 1
     * @param cols column count, 1..63
     * @param options optional settings, may be null
     * @return table handle (e.g. "t-3")
     */
    public String createTable(String docHandle, int rows, int cols, Map<String, Object> options) {
        XWPFDocument doc = requireDocument(docHandle);
        requireKnownOptions("createTable", options, "style", "borders", "widths", "header", "align");
        if (rows < 1 || rows > MAX_TABLE_ROWS) {
            throw new PoiUserRuntimeException("createTable: argument 'rows' must be between 1 and "
                    + MAX_TABLE_ROWS + ", but was: " + rows);
        }
        if (cols < 1 || cols > MAX_TABLE_COLS) {
            throw new PoiUserRuntimeException("createTable: argument 'cols' must be between 1 and "
                    + MAX_TABLE_COLS + ", but was: " + cols);
        }
        XWPFTable table = doc.createTable(rows, cols);
        // POI's createEmptyTable writes a tblW and six single tblBorders, and the tblGrid it
        // would add is commented out in its source (XWPFTable.java:191-216, measured in the
        // file): a created table has no column grid at all. Every width and every gridSpan is
        // measured on that grid, so a table of this toolbox always gets one.
        ensureGrid(table, cols);

        String style = optString("createTable", options, "style", null);
        if (style != null) {
            table.setStyleID(resolveStyleId("createTable", doc, style));
        }
        String borders = optString("createTable", options, "borders", "single");
        if ("none".equalsIgnoreCase(borders)) {
            // "none" has to silence the table-level grid POI wrote as well, or the option stays
            // a lie and the file shows lines anyway (§1.2: "still wirkungslos")
            Map<String, Object> silent = new LinkedHashMap<>();
            for (String edge : TABLE_BORDER_EDGES) {
                silent.put(edge, "none");
            }
            setTableBorders(table, silent);
        } else {
            STBorder.Enum borderStyle;
            if ("single".equalsIgnoreCase(borders)) {
                borderStyle = STBorder.SINGLE;
            } else if ("double".equalsIgnoreCase(borders)) {
                borderStyle = STBorder.DOUBLE;
            } else {
                throw new PoiUserRuntimeException("createTable: option 'borders' must be \"single\", "
                        + "\"double\" or \"none\", but was: '" + borders + "'");
            }
            for (int i = 0; i < table.getRows().size(); i++) {
                for (XWPFTableCell cell : table.getRows().get(i).getTableCells()) {
                    applyCellBorderStyle(cell, borderStyle);
                }
            }
        }
        List<String> widths = optStringList("createTable", options, "widths");
        if (widths != null) {
            applyWidths(table, widths);
        }
        List<String> aligns = optStringList("createTable", options, "align");
        if (aligns != null) {
            applyColumnAlignment(table, aligns);
        }
        List<String> header = optStringList("createTable", options, "header");
        if (header != null) {
            if (header.size() > cols) {
                throw new PoiUserRuntimeException("createTable: option 'header' has " + header.size()
                        + " entries, the table has " + cols + " columns");
            }
            XWPFTableRow first = table.getRows().get(0);
            for (int c = 0; c < header.size(); c++) {
                XWPFTableCell headerCell = first.getCell(c);
                writeCellText(headerCell, header.get(c));
                for (XWPFParagraph p : headerCell.getParagraphs()) {
                    for (XWPFRun run : p.getRuns()) {
                        run.setBold(true);
                    }
                }
            }
        }
        String handle = registerTable(table, docHandle);
        LOG.info("Created table {}x{} in {} -> {}", rows, cols, docHandle, handle);
        return handle;
    }

    /**
     * Writes text into one cell and applies direct character formatting.
     * <p>
     * The cell keeps a single paragraph; existing runs are replaced. Options:
     * {@code bold}, {@code italic}, {@code fontSizePt}, {@code fontName}, {@code color},
     * {@code align}, {@code valign}, {@code shading}.
     * </p>
     * @param docHandle document handle
     * @param tableIndex 0-based table index
     * @param rowIndex 0-based row index
     * @param colIndex 0-based column index
     * @param text new cell text
     * @param options optional formatting, may be null
     */
    public void setCellText(String docHandle, int tableIndex, int rowIndex, int colIndex,
                            String text, Map<String, Object> options) {
        setCellText(requireTable(docHandle, tableIndex), rowIndex, colIndex, text, options);
    }

    /** Overload of {@link #setCellText(String, int, int, int, String, Map)} by table handle. */
    public void setCellTextByHandle(String docHandle, String tableHandle, int rowIndex, int colIndex,
                                    String text, Map<String, Object> options) {
        setCellText(requireTableByHandle(tableHandle), rowIndex, colIndex, text, options);
    }

    private void setCellText(XWPFTable table, int rowIndex, int colIndex,
                             String text, Map<String, Object> options) {
        requireKnownOptions("setCellText", options, "bold", "italic", "fontSizePt", "fontName",
                "color", "align", "valign", "shading");
        XWPFTableCell cell = requireCell(table, rowIndex, colIndex);
        writeCellText(cell, text);
        Boolean bold = optBoolean("setCellText", options, "bold", null);
        Boolean italic = optBoolean("setCellText", options, "italic", null);
        Double sizePt = optNumber("setCellText", options, "fontSizePt", DocxToolBox.MIN_FONT_PT,
                DocxToolBox.MAX_FONT_PT, null);
        String fontName = optString("setCellText", options, "fontName", null);
        String color = optString("setCellText", options, "color", null);
        String align = optString("setCellText", options, "align", null);
        String valign = optString("setCellText", options, "valign", null);
        String shading = optString("setCellText", options, "shading", null);
        for (XWPFParagraph p : cell.getParagraphs()) {
            if (align != null) {
                p.setAlignment(parseAlignment("setCellText", align));
            }
            for (XWPFRun run : p.getRuns()) {
                if (bold != null) {
                    run.setBold(bold);
                }
                if (italic != null) {
                    run.setItalic(italic);
                }
                if (sizePt != null) {
                    run.setFontSize(sizePt);
                }
                if (fontName != null) {
                    run.setFontFamily(fontName);
                }
                if (color != null) {
                    run.setColor(requireHex("setCellText", "color", color));
                }
            }
        }
        if (valign != null) {
            cell.setVerticalAlignment(parseVertAlign("setCellText", valign));
        }
        if (shading != null) {
            cell.setColor(requireHex("setCellText", "shading", shading));
        }
    }

    /**
     * Describes one cell: text, merge state, shading and width.
     * @param docHandle document handle
     * @param tableIndex 0-based table index
     * @param rowIndex 0-based row index
     * @param colIndex 0-based column index
     * @return JSON-compatible Map
     */
    public Map<String, Object> getCellProps(String docHandle, int tableIndex, int rowIndex, int colIndex) {
        return cellInfo(requireCell(requireTable(docHandle, tableIndex), rowIndex, colIndex),
                docHandle, true);
    }

    /** Overload of {@link #getCellProps(String, int, int, int)} by table handle. */
    public Map<String, Object> getCellPropsByHandle(String docHandle, String tableHandle,
                                                    int rowIndex, int colIndex) {
        return cellInfo(requireCell(requireTableByHandle(tableHandle), rowIndex, colIndex),
                docHandle, true);
    }

    /**
     * Sets the paragraph style of an existing paragraph (D4: id, display name or canonical
     * match). The style must exist - a reference to a missing style renders as "Normal"
     * in Word and would fail silently, so this throws and lists the available styles.
     * <p>
     * The keys are the ones the file carries: {@code Heading1}, {@code heading 1} or
     * {@code "Heading 1"}. A localized label such as Word's "Überschrift 1" is <em>not</em> a key
     * - OOXML stores the English built-in name in every language ({@code w:name="heading 1"}),
     * the translation happens only in the user interface.
     * </p>
     * @param paragraphHandle paragraph handle
     * @param style style id or name, e.g. "Heading1" or "heading 1"
     */
    public void setParagraphStyle(String paragraphHandle, String style) {
        XWPFParagraph p = requireParagraph(paragraphHandle);
        XWPFDocument doc = documents.get(paragraphDoc.get(paragraphHandle));
        p.setStyle(resolveStyleId("setParagraphStyle", doc, style));
    }

    /**
     * Aligns a paragraph: "left", "right", "center" or "both" (justified).
     * @param paragraphHandle paragraph handle
     * @param alignment alignment name
     */
    public void setParagraphAlignment(String paragraphHandle, String alignment) {
        requireParagraph(paragraphHandle).setAlignment(parseAlignment("setParagraphAlignment", alignment));
    }

    /**
     * Sets indents of a paragraph in centimetres (unchanged keys stay untouched):
     * {@code leftCm}, {@code rightCm}, {@code firstLineCm}, {@code hangingCm}.
     * @param paragraphHandle paragraph handle
     * @param options indent values in cm
     */
    public void setParagraphIndent(String paragraphHandle, Map<String, Object> options) {
        requireKnownOptions("setParagraphIndent", options, "leftCm", "rightCm", "firstLineCm", "hangingCm");
        XWPFParagraph p = requireParagraph(paragraphHandle);
        Double left = optNumber("setParagraphIndent", options, "leftCm", -100.0, 100.0, null);
        Double right = optNumber("setParagraphIndent", options, "rightCm", -100.0, 100.0, null);
        Double first = optNumber("setParagraphIndent", options, "firstLineCm", -100.0, 100.0, null);
        Double hanging = optNumber("setParagraphIndent", options, "hangingCm", -100.0, 100.0, null);
        if (left != null) {
            p.setIndentationLeft(toTwips(left));
        }
        if (right != null) {
            p.setIndentationRight(toTwips(right));
        }
        if (first != null) {
            p.setIndentationFirstLine(toTwips(first));
        }
        if (hanging != null) {
            p.setIndentationHanging(toTwips(hanging));
        }
    }

    /**
     * Sets paragraph spacing: {@code beforePt}, {@code afterPt} (points) and {@code line}
     * (factor, 1.0 = single, or absolute points together with {@code lineRule}).
     * @param paragraphHandle paragraph handle
     * @param options spacing values
     */
    public void setParagraphSpacing(String paragraphHandle, Map<String, Object> options) {
        requireKnownOptions("setParagraphSpacing", options, "beforePt", "afterPt", "line", "lineRule");
        XWPFParagraph p = requireParagraph(paragraphHandle);
        Double before = optNumber("setParagraphSpacing", options, "beforePt", 0.0, 5000.0, null);
        Double after = optNumber("setParagraphSpacing", options, "afterPt", 0.0, 5000.0, null);
        Double line = optNumber("setParagraphSpacing", options, "line", 0.1, 500.0, null);
        String lineRule = optString("setParagraphSpacing", options, "lineRule", null);
        if (before != null) {
            p.setSpacingBefore((int) Math.round(before * TWIPS_PER_PT));
        }
        if (after != null) {
            p.setSpacingAfter((int) Math.round(after * TWIPS_PER_PT));
        }
        if (line != null) {
            if (lineRule == null || "auto".equalsIgnoreCase(lineRule)) {
                p.setSpacingBetween(line);
            } else {
                p.setSpacingBetween(line, parseLineRule("setParagraphSpacing", lineRule));
            }
        }
    }

    /**
     * Lists the styles of a document in the order Word would show them, with the keys that
     * resolve (D4). Errors from the style setters refer to this list.
     * <p>
     * A document created by {@code docx.createDocument()} has no {@code styles.xml} yet:
     * {@link #setParagraphStyle(String, String)} builds it on demand ({@link #ensureStyles(String)}).
     * Answering with an empty list would read as "this document has no styles" and sends the
     * caller back to hand-formatted runs - the mistake {@code docs/js/docx.md} §7.2 warns about -
     * so for such a document the list shows what that first style write would create, each entry
     * marked {@code pending: true}. Once the part exists the entries carry no {@code pending} key.
     * </p>
     * @param docHandle document handle
     * @return list of {@code {styleId, name, canonical}} (plus {@code pending: true} for the
     *         styles a new document would get)
     */
    public List<Map<String, Object>> listStyleKeys(String docHandle) {
        XWPFDocument doc = requireDocument(docHandle);
        List<Map<String, Object>> out = new ArrayList<>();
        var styles = doc.getStyles();
        if (styles == null) {
            for (BuiltInStyle style : BUILT_IN_STYLES) {
                out.add(styleKeyEntry(style.id(), style.name(), true));
            }
            out.add(styleKeyEntry("TableGrid", "Table Grid", true));
            return out;
        }
        for (var style : styles.getStyles()) {
            out.add(styleKeyEntry(style.getStyleId(), style.getName(), false));
        }
        return out;
    }

    /**
     * One entry of {@link #listStyleKeys(String)}.
     * @param styleId the style id
     * @param name the stored name
     * @param pending true if the style does not exist yet and the first style write would create it
     * @return JSON-compatible Map
     */
    private static Map<String, Object> styleKeyEntry(String styleId, String name, boolean pending) {
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("styleId", styleId);
        sm.put("name", name);
        sm.put("canonical", styleKeys(styleId).toString());
        if (pending) {
            sm.put("pending", true);
        }
        return sm;
    }

    // ------------------------------------------------------------------------
    // Table / style helpers
    // ------------------------------------------------------------------------

    /**
     * A user error of the kind {@link JsErrorCode#NOT_FOUND}: a handle that names nothing, or a
     * file that is not there. The code lets a caller tell "your handle is stale" from "your
     * arguments are wrong" without reading the message.
     * @param message the message for the caller
     * @return the exception to throw
     */
    private static PoiUserRuntimeException notFound(String message) {
        return new PoiUserRuntimeException(JsErrorCode.NOT_FOUND, message);
    }

    private XWPFDocument requireDocument(String docHandle) {
        XWPFDocument doc = documents.get(docHandle);
        if (doc == null) {
            throw notFound("Document not found (invalid handle): " + docHandle);
        }
        return doc;
    }

    private XWPFParagraph requireParagraph(String paragraphHandle) {
        XWPFParagraph p = paragraphs.get(paragraphHandle);
        if (p == null) {
            throw notFound("Paragraph not found (invalid handle): " + paragraphHandle);
        }
        return p;
    }

    private XWPFTable requireTable(String docHandle, int tableIndex) {
        XWPFDocument doc = requireDocument(docHandle);
        List<XWPFTable> found = doc.getTables();
        if (found.isEmpty()) {
            throw new PoiUserRuntimeException("This document contains no tables "
                    + "(use docx.createTable(doc, rows, cols) first).");
        }
        if (tableIndex < 0 || tableIndex >= found.size()) {
            throw new PoiUserRuntimeException("Table index out of range: " + tableIndex
                    + " (valid range: 0.." + (found.size() - 1) + ")");
        }
        return found.get(tableIndex);
    }

    private XWPFTable requireTableByHandle(String tableHandle) {
        XWPFTable table = tables.get(tableHandle);
        if (table == null) {
            throw notFound("Table not found (invalid handle): " + tableHandle
                    + ". Table handles come from docx.createTable(...) or docx.getTables(...).");
        }
        return table;
    }

    private XWPFTableCell requireCell(XWPFTable table, int rowIndex, int colIndex) {
        List<XWPFTableRow> rows = table.getRows();
        if (rowIndex < 0 || rowIndex >= rows.size()) {
            throw new PoiUserRuntimeException("Row index out of range: " + rowIndex
                    + " (valid range: 0.." + (rows.size() - 1) + ")");
        }
        XWPFTableRow row = rows.get(rowIndex);
        List<XWPFTableCell> rowCells = row.getTableCells();
        if (colIndex < 0 || colIndex >= rowCells.size()) {
            throw new PoiUserRuntimeException("Column index out of range: " + colIndex
                    + " (valid range: 0.." + (rowCells.size() - 1)
                    + " in this row; merged rows can have fewer cells)");
        }
        return rowCells.get(colIndex);
    }

    private String registerTable(XWPFTable table, String docHandle) {
        String th = generateHandle("t");
        tables.put(th, table);
        tableDoc.put(th, docHandle);
        return th;
    }

    /** One cell as the reader reports it: text, merge state, shading, width. */
    private Map<String, Object> cellInfo(XWPFTableCell cell, String docHandle, boolean withHandle) {
        Map<String, Object> cm = new LinkedHashMap<>();
        if (withHandle) {
            String ch = generateHandle("tc");
            cells.put(ch, cell);
            cellDoc.put(ch, docHandle);
            cm.put("h", ch);
            // Cell text is not reachable through getParagraphs() (body flow only), so the
            // run handles come with the cell - this is the read partner of setCellText.
            List<Map<String, Object>> cellRuns = new ArrayList<>();
            for (XWPFParagraph p : cell.getParagraphs()) {
                for (XWPFRun r : p.getRuns()) {
                    cellRuns.add(getRunProps(registerRun(r, docHandle)));
                }
            }
            cm.put("runs", cellRuns);
        }
        cm.put("text", cell.getText());
        var tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr() : null;
        int colSpan = 1;
        if (tcPr != null && tcPr.isSetGridSpan() && tcPr.getGridSpan() != null) {
            Integer span = intOf(tcPr.getGridSpan().getVal());
            if (span != null && span > 1) {
                colSpan = span;
            }
        }
        cm.put("colSpan", colSpan);
        if (tcPr != null && tcPr.isSetVMerge()) {
            var val = tcPr.getVMerge() == null ? null : tcPr.getVMerge().getVal();
            cm.put("vMerge", val == null ? "continue" : strOf(val));
        }
        cm.put("merged", colSpan > 1 || (tcPr != null && tcPr.isSetVMerge()));
        if (cell.getColor() != null) {
            cm.put("shading", cell.getColor());
        }
        // Width, vertical alignment and the four edges: the read side of the setters of §9.8.
        // Read from w:tcPr directly - POI's getWidth() dereferences the w:tcW union and its
        // getVerticalAlignment() the w:vAlign value, both of which can be absent (§1.3).
        Measure cellWidth = measureOf(tcPr == null || !tcPr.isSetTcW() ? null : tcPr.getTcW());
        cm.put("widthCm", cellWidth.cm());
        cm.put("widthPct", cellWidth.pct());
        cm.put("widthType", cellWidth.type());
        cm.put("valign", tcPr == null || !tcPr.isSetVAlign() || tcPr.getVAlign() == null
                || tcPr.getVAlign().getVal() == null
                ? null : strOf(tcPr.getVAlign().getVal()));
        cm.put("borders", cellBordersOf(tcPr));
        if (!cell.getParagraphs().isEmpty()) {
            var alignment = cell.getParagraphs().get(0).getAlignment();
            cm.put("align", alignment == null ? null : alignment.name().toLowerCase(Locale.ROOT));
        }
        return cm;
    }

    /** Writes a cell's text into its first paragraph, replacing what was there. */
    private void writeCellText(XWPFTableCell cell, String text) {
        String safe = text == null ? "" : text;
        while (cell.getParagraphs().size() > 1) {
            cell.removeParagraph(cell.getParagraphs().size() - 1);
        }
        XWPFParagraph paragraph;
        if (cell.getParagraphs().isEmpty()) {
            paragraph = cell.addParagraph();
        } else {
            paragraph = cell.getParagraphs().get(0);
            for (int i = paragraph.getRuns().size() - 1; i >= 0; i--) {
                paragraph.removeRun(i);
            }
        }
        // A cell paragraph inherits the body spacing of Normal (7 pt after, 1.15 line). That is
        // right for a report paragraph and wrong for a cell: every row would grow by the gap and a
        // table drawn with three-millimetre rows would stop being one. The reset is direct
        // formatting on purpose - it is a property of the cell, not of the text style.
        paragraph.setSpacingBefore(0);
        paragraph.setSpacingAfter(0);
        paragraph.setSpacingBetween(1.0);
        paragraph.createRun().setText(safe);
    }

    /** D6: never clone a merged cell - first row without gridSpan/vMerge is the template. */
    private void addRowInternal(XWPFTable table, String[] cellTexts) {
        List<XWPFTableRow> rows = table.getRows();
        XWPFTableRow template = null;
        for (XWPFTableRow candidate : rows) {
            if (!hasMergedCell(candidate)) {
                template = candidate;
                break;
            }
        }
        XWPFTableRow row = table.createRow();
        int cols = row.getTableCells().size();
        if (cellTexts != null && cellTexts.length > cols) {
            throw new PoiUserRuntimeException("addRow: " + cellTexts.length + " cell texts for a table"
                    + " with " + cols + " columns - the extra values would be dropped");
        }
        for (int i = 0; i < cols; i++) {
            XWPFTableCell cell = row.getCell(i);
            if (cell == null) {
                cell = row.addNewTableCell();
            }
            if (template != null && i < template.getTableCells().size()) {
                copyCellFormat(template.getTableCells().get(i), cell);
            }
            writeCellText(cell, cellTexts == null || i >= cellTexts.length ? "" : cellTexts[i]);
        }
    }

    /**
     * Number of columns of a table: the {@code w:tblGrid} entries, falling back to the widest
     * row (POI has no {@code getNumberOfColumns()}).
     */
    private static int columnCount(XWPFTable table) {
        var ctTbl = table.getCTTbl();
        var grid = ctTbl == null ? null : ctTbl.getTblGrid();
        if (grid != null && grid.sizeOfGridColArray() > 0) {
            return grid.sizeOfGridColArray();
        }
        int max = 0;
        for (XWPFTableRow row : table.getRows()) {
            max = Math.max(max, row.getTableCells().size());
        }
        return max;
    }

    private static boolean hasMergedCell(XWPFTableRow row) {
        for (XWPFTableCell cell : row.getTableCells()) {
            var tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr() : null;
            if (tcPr == null) {
                continue;
            }
            if (tcPr.isSetGridSpan() && tcPr.getGridSpan() != null) {
                Integer span = intOf(tcPr.getGridSpan().getVal());
                if (span != null && span > 1) {
                    return true;
                }
            }
            if (tcPr.isSetVMerge()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Copies the printable formatting of a template cell (width, borders, margins) but never
     * the merge or shading flags - those made every appended row of a merged table wrong.
     */
    private static void copyCellFormat(XWPFTableCell from, XWPFTableCell to) {
        if (!from.getCTTc().isSetTcPr() || from.getCTTc().getTcPr() == null) {
            return;
        }
        CTTcPr copy = (CTTcPr) from.getCTTc().getTcPr().copy();
        if (copy.isSetGridSpan()) {
            copy.unsetGridSpan();
        }
        if (copy.isSetVMerge()) {
            copy.unsetVMerge();
        }
        if (copy.isSetHMerge()) {
            copy.unsetHMerge();
        }
        if (copy.isSetShd()) {
            copy.unsetShd();
        }
        to.getCTTc().setTcPr(copy);
    }

    /**
     * Sets the four borders of a cell. {@link XWPFTable.XWPFBorderType} is deliberately not
     * used here: its {@code toString()} is not a valid {@code ST_Border} value, and handing
     * that to {@code forString()} yields null, which XmlBeans then stores as an empty string
     * (and rejects with XmlValueOutOfRange the moment the document is written).
     */
    private static void applyCellBorderStyle(XWPFTableCell cell, STBorder.Enum style) {
        CTTcPr tcPr = tcPrOf(cell);
        CTTcBorders borders = tcPr.isSetTcBorders() ? tcPr.getTcBorders() : tcPr.addNewTcBorders();
        applyBorder(borders.isSetTop() ? borders.getTop() : borders.addNewTop(), style);
        applyBorder(borders.isSetBottom() ? borders.getBottom() : borders.addNewBottom(), style);
        applyBorder(borders.isSetLeft() ? borders.getLeft() : borders.addNewLeft(), style);
        applyBorder(borders.isSetRight() ? borders.getRight() : borders.addNewRight(), style);
    }

    private static void applyBorder(CTBorder border, STBorder.Enum style) {
        border.setVal(style);
        border.setSz(BigInteger.valueOf(4));      // 0.5 pt, eighth-of-a-point units
        border.setSpace(BigInteger.valueOf(0));
    }

    /**
     * The column grid of a table, created with {@code cols} width-less columns when the table
     * has none (POI writes none, see {@link #createTable}). Callers that only count columns go
     * through {@link #columnCount(XWPFTable)} and never create anything.
     */
    private static CTTblGrid ensureGrid(XWPFTable table, int cols) {
        var ctTbl = table.getCTTbl();
        var grid = ctTbl.getTblGrid() != null ? ctTbl.getTblGrid() : ctTbl.addNewTblGrid();
        while (grid.sizeOfGridColArray() < cols) {
            grid.addNewGridCol();
        }
        while (grid.sizeOfGridColArray() > cols) {
            grid.removeGridCol(grid.sizeOfGridColArray() - 1);
        }
        return grid;
    }

    /** Sets the column grid and every cell width from entries like "4.5cm", "25%", "auto". */
    private void applyWidths(XWPFTable table, List<String> widths) {
        int cols = columnCount(table);
        if (widths.size() != cols) {
            throw new PoiUserRuntimeException("createTable: option 'widths' has " + widths.size()
                    + " entries, the table has " + cols + " columns");
        }
        var grid = ensureGrid(table, cols);
        for (int c = 0; c < cols; c++) {
            String spec = widths.get(c);
            if (spec == null || "auto".equalsIgnoreCase(spec)) {
                continue;
            }
            if (spec.trim().endsWith("%")) {
                // Percentage widths belong on the cells only; the grid keeps its column widths
                int pct = parsePercent("createTable", "widths", spec);
                for (XWPFTableRow row : table.getRows()) {
                    List<XWPFTableCell> rowCells = row.getTableCells();
                    if (c < rowCells.size()) {
                        rowCells.get(c).setWidth(pct + "%");
                    }
                }
            } else {
                int twips = toTwips(parseCm("createTable", "widths", spec));
                grid.getGridColArray(c).setW(BigInteger.valueOf(twips));
                for (XWPFTableRow row : table.getRows()) {
                    List<XWPFTableCell> rowCells = row.getTableCells();
                    if (c < rowCells.size()) {
                        rowCells.get(c).setWidth(String.valueOf(twips));
                    }
                }
            }
        }
    }

    private void applyColumnAlignment(XWPFTable table, List<String> aligns) {
        int cols = columnCount(table);
        if (aligns.size() != cols) {
            throw new PoiUserRuntimeException("createTable: option 'align' has " + aligns.size()
                    + " entries, the table has " + cols + " columns");
        }
        for (int c = 0; c < cols; c++) {
            ParagraphAlignment alignment = parseAlignment("createTable", aligns.get(c));
            for (XWPFTableRow row : table.getRows()) {
                List<XWPFTableCell> rowCells = row.getTableCells();
                if (c < rowCells.size()) {
                    for (XWPFParagraph p : rowCells.get(c).getParagraphs()) {
                        p.setAlignment(alignment);
                    }
                }
            }
        }
    }

    // ========================================================================
    // Writing: table fine-tuning (M2, Aufgabe 7 - docs/js/docx.md §9.8)
    // ========================================================================
    //
    // Every write below goes through a typed XmlBeans accessor or a POI setter, never through
    // an index insert. Where the schema is a sequence - w:tblPr (tblStyle, tblW, jc,
    // tblCellSpacing, tblInd, tblBorders, shd, tblLayout, tblCellMar, tblLook) and w:tcPr (tcW,
    // gridSpan, hMerge, vMerge, tcBorders, shd, vAlign) - XmlBeans puts the children in schema
    // order by itself, whatever order the calls came in (measured: written tcW, gridSpan, vMerge,
    // vAlign, shd - read back as tcW, gridSpan, vMerge, shd, vAlign). w:trPr is the exception:
    // CT_TrPrBase is an xsd:choice with maxOccurs unbounded (that is why the generated interface
    // has getTrHeightList() and insertNewTrHeight(int) at all), so there the call order decides
    // the file order - valid OOXML either way, but no promise a reader may rely on (§10.7).
    //
    // Reading is the other way round. The measures and colours of this area are XmlBeans
    // *unions* (w:tblW/@w, w:tcW/@w, w:trHeight/@val, w:tblHeader/@val, border/@color): their
    // typed getter hands back an Object and POI's own readers meet the missing union member
    // with a NullPointerException (measured, §1.3), so every one of them is read here as the
    // literal attribute text through an XmlCursor - what the file actually says.

    /** Border edges of a table ({@code w:tblBorders}); a cell knows only the four outer ones. */
    private static final String[] TABLE_BORDER_EDGES = {"top", "left", "bottom", "right",
            "insideH", "insideV"};

    /** Border edges of one cell ({@code w:tcPr/w:tcBorders}). */
    private static final String[] CELL_BORDER_EDGES = {"top", "left", "bottom", "right"};

    /** Option keys of a single border. */
    private static final String[] BORDER_KEYS = {"style", "widthPt", "spacePt", "color"};

    /** Styles the border setters accept; each maps onto an {@code STBorder} constant (§1.3). */
    private static final String[] BORDER_STYLES = {"none", "single", "thick", "double", "dotted",
            "dashed", "dotDash", "dotDotDash", "triple", "wave", "inset", "outset"};

    /** Values of {@code w:tblPr/w:jc}; "none" drops the own value and lets the style decide. */
    private static final String[] TABLE_ALIGNMENTS = {"left", "start", "center", "right", "end",
            "none"};

    /** Option keys of {@link #setRowHeight(String, int, int, Map)}. */
    private static final String[] ROW_HEIGHT_KEYS = {"heightCm", "rule"};

    /** w:sz of a border counts eighth-points; Word accepts 1..158 of them (0.125..19.75 pt). */
    private static final double MIN_BORDER_PT = 0.125;
    private static final double MAX_BORDER_PT = 19.75;

    /** Width the border setters write when the caller names none (the 0.5 pt grid line). */
    private static final double DEFAULT_BORDER_PT = 0.5;

    /** Largest gap a border asks for - w:space is measured in points, not eighth-points. */
    private static final double MAX_BORDER_SPACE_PT = 31.0;

    /** Widths and row heights the table setters accept, in cm. */
    private static final double MIN_TABLE_CM = 0.01;
    private static final double MAX_TABLE_CM = 60.0;

    /** A width element as the file has it: centimetres for dxa, percent for pct, plus the type. */
    private record Measure(Double cm, Double pct, String type) { }

    /** The measure of a width element that is not there - no key may claim a number for it. */
    private static final Measure MEASURE_NONE = new Measure(null, null, null);

    /**
     * Table-level properties in one map: the read partner of the setters of this section and
     * the shape they answer with. Every key is present; something the file does not carry is
     * null, never a number (§9.4).
     */
    private Map<String, Object> tableProps(XWPFTable table) {
        Map<String, Object> m = new LinkedHashMap<>();
        var ctTbl = table.getCTTbl();
        var tblPr = ctTbl == null ? null : ctTbl.getTblPr();
        m.put("rowCount", table.getRows().size());
        m.put("alignment", alignmentOf(tblPr));
        Measure width = measureOf(tblPr == null || !tblPr.isSetTblW() ? null : tblPr.getTblW());
        m.put("widthCm", width.cm());
        m.put("widthPct", width.pct());
        m.put("widthType", width.type());
        m.put("layout", tblPr != null && tblPr.isSetTblLayout() && tblPr.getTblLayout() != null
                ? strOf(tblPr.getTblLayout().getType()) : null);
        m.put("borders", tableBordersOf(tblPr));
        m.put("rowHeights", rowHeightsOf(table));
        m.put("repeatHeaderRows", repeatHeaderRowsOf(table));
        m.put("cantSplitRows", cantSplitRowsOf(table));
        var grid = ctTbl == null ? null : ctTbl.getTblGrid();   // CTTbl has no isSetTblGrid()
        m.put("gridCols", grid == null ? null : grid.sizeOfGridColArray());
        m.put("gridColCm", gridColWidthsOf(ctTbl));
        return m;
    }

    /**
     * Describes one table the way {@link #getTables(String)} does, but without the cell text:
     * alignment, width, layout, borders, row heights, repeated header rows and the grid.
     * @param docHandle document handle
     * @param tableIndex 0-based table index
     * @return JSON-compatible Map
     */
    public Map<String, Object> getTableProps(String docHandle, int tableIndex) {
        return tableProps(requireTable(docHandle, tableIndex));
    }

    /** Overload of {@link #getTableProps(String, int)} by table handle. */
    public Map<String, Object> getTablePropsByHandle(String docHandle, String tableHandle) {
        return tableProps(requireTableByHandle(tableHandle));
    }

    /**
     * Horizontal alignment of a whole table ({@code w:tblPr/w:jc}) - written by POI's own
     * setter, which maps the value onto {@code ST_JcTable} (the paragraph spelling
     * {@code ST_Jc} is a different simpleType and would be rejected on save).
     *
     * @param docHandle document handle
     * @param tableIndex 0-based table index
     * @param alignment {@code "left"|"start"|"center"|"right"|"end"}; {@code "none"} removes
     *                  the own value, so the table style decides again
     * @return the table properties as they stand now
     */
    public Map<String, Object> setTableAlignment(String docHandle, int tableIndex,
                                                 String alignment) {
        return setTableAlignment(requireTable(docHandle, tableIndex), alignment);
    }

    /** Overload of {@link #setTableAlignment(String, int, String)} by table handle. */
    public Map<String, Object> setTableAlignmentByHandle(String docHandle, String tableHandle,
                                                         String alignment) {
        return setTableAlignment(requireTableByHandle(tableHandle), alignment);
    }

    private Map<String, Object> setTableAlignment(XWPFTable table, String alignment) {
        TableRowAlign value = tableAlign("setTableAlignment", alignment);
        if (value == null) {
            table.removeTableAlignment();
        } else {
            table.setTableAlignment(value);
        }
        return tableProps(table);
    }

    /**
     * Alignment name -> POI's {@code TableRowAlign}, which carries the {@code ST_JcTable}
     * numbers and not the paragraph ones (that mapping is POI's own, measured in its source).
     * {@code "none"} becomes null: no own value, so the table style's alignment counts (D1).
     */
    private static TableRowAlign tableAlign(String fn, String value) {
        if (value == null) {
            throw new PoiUserRuntimeException(fn + ": argument 'alignment' must be one of "
                    + String.join(", ", TABLE_ALIGNMENTS) + ", but was: null. See docx.help().");
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "left" -> TableRowAlign.LEFT;
            case "start" -> TableRowAlign.START;
            case "center", "centre", "mitte" -> TableRowAlign.CENTER;
            case "right" -> TableRowAlign.RIGHT;
            case "end" -> TableRowAlign.END;
            case "none", "auto" -> null;
            default -> throw new PoiUserRuntimeException(fn + ": unknown alignment '" + value
                    + "' (valid: " + String.join(", ", TABLE_ALIGNMENTS)
                    + "). See docx.help().");
        };
    }

    /**
     * Width of the table itself ({@code w:tblPr/w:tblW}). A percentage is written the way Word
     * stores it - fiftieths of a percent, {@code "100%"} becomes {@code w:w="5000"} with
     * {@code w:type="pct"} (measured in Ribbeck) - a length becomes twips with
     * {@code w:type="dxa"}.
     * <p>
     * Widths only take effect when the layout is fixed: LibreOffice writes
     * {@code w:tblLayout w:type="fixed"} next to them, {@code "autofit"} lets the viewer
     * recompute every column and ignore the values (docs/js/docx.md §9.8, use
     * {@link #setTableLayout(String, int, String)}).
     * </p>
     * @param spec {@code "16cm"}, {@code "100%"} or {@code "auto"}
     * @return the table properties as they stand now
     */
    public Map<String, Object> setTableWidth(String docHandle, int tableIndex, String spec) {
        return setTableWidth(requireTable(docHandle, tableIndex), spec);
    }

    /** Overload of {@link #setTableWidth(String, int, String)} by table handle. */
    public Map<String, Object> setTableWidthByHandle(String docHandle, String tableHandle,
                                                     String spec) {
        return setTableWidth(requireTableByHandle(tableHandle), spec);
    }

    private Map<String, Object> setTableWidth(XWPFTable table, String spec) {
        String fn = "setTableWidth";
        CTTblPr tblPr = tblPrOf(table);
        CTTblWidth width = tblPr.isSetTblW() && tblPr.getTblW() != null
                ? tblPr.getTblW() : tblPr.addNewTblW();
        applyMeasure(fn, "spec", width, spec);
        return tableProps(table);
    }

    /**
     * Column algorithm of a table: {@code "fixed"} keeps the written widths (what a millimetre
     * grid such as a note staff needs), {@code "autofit"} lets the viewer measure the content.
     * @return the table properties as they stand now
     */
    public Map<String, Object> setTableLayout(String docHandle, int tableIndex, String layout) {
        return setTableLayout(requireTable(docHandle, tableIndex), layout);
    }

    /** Overload of {@link #setTableLayout(String, int, String)} by table handle. */
    public Map<String, Object> setTableLayoutByHandle(String docHandle, String tableHandle,
                                                      String layout) {
        return setTableLayout(requireTableByHandle(tableHandle), layout);
    }

    private Map<String, Object> setTableLayout(XWPFTable table, String layout) {
        String fn = "setTableLayout";
        CTTblPr tblPr = tblPrOf(table);
        var ctLayout = tblPr.isSetTblLayout() && tblPr.getTblLayout() != null
                ? tblPr.getTblLayout() : tblPr.addNewTblLayout();
        ctLayout.setType(switch (layout == null ? "" : layout.toLowerCase(Locale.ROOT)) {
            case "fixed" -> STTblLayoutType.FIXED;
            case "autofit", "auto" -> STTblLayoutType.AUTOFIT;
            default -> throw new PoiUserRuntimeException(fn + ": argument 'layout' must be "
                    + "\"fixed\" or \"autofit\", but was: '" + layout + "'. See docx.help().");
        });
        return tableProps(table);
    }

    /**
     * Border of the table itself ({@code w:tblPr/w:tblBorders}): one line per edge, and the
     * edges are independent - which is what makes a horizontal rule set (top/insideH/bottom
     * single, left/right/insideV none) buildable at all.
     * <p>
     * Each value is a style name or an object {@code {style, widthPt?, spacePt?, color?}}.
     * A table-level border is only visible where the cells do not paint their own line -
     * {@link #setCellBorders(String, int, int, int, Map)} wins over it, and
     * {@code createTable(doc, r, c, {borders: "none"})} keeps the cells silent.
     * </p>
     * @param options any of {@code top, left, bottom, right, insideH, insideV}
     * @return the table properties as they stand now
     */
    public Map<String, Object> setTableBorders(String docHandle, int tableIndex,
                                               Map<String, Object> options) {
        return setTableBorders(requireTable(docHandle, tableIndex), options);
    }

    /** Overload of {@link #setTableBorders(String, int, Map)} by table handle. */
    public Map<String, Object> setTableBordersByHandle(String docHandle, String tableHandle,
                                                       Map<String, Object> options) {
        return setTableBorders(requireTableByHandle(tableHandle), options);
    }

    private Map<String, Object> setTableBorders(XWPFTable table, Map<String, Object> options) {
        String fn = "setTableBorders";
        requireKnownOptions(fn, options, TABLE_BORDER_EDGES);
        requireSomeOptions(fn, options, TABLE_BORDER_EDGES);
        CTTblPr tblPr = tblPrOf(table);
        CTTblBorders borders = tblPr.isSetTblBorders() && tblPr.getTblBorders() != null
                ? tblPr.getTblBorders() : tblPr.addNewTblBorders();
        for (String edge : TABLE_BORDER_EDGES) {
            if (!options.containsKey(edge)) {
                continue;
            }
            applyBorderOptions(fn, edge, options.get(edge), newTableBorder(borders, edge));
        }
        return tableProps(table);
    }

    /**
     * Border of one cell ({@code w:tcPr/w:tcBorders}), edges given one by one like in
     * {@link #setTableBorders(String, int, Map)} but without the two inside edges - a cell
     * only touches its neighbours.
     * @return the cell as {@link #getCellProps(String, int, int, int)} reports it, without a
     *         new cell handle
     */
    public Map<String, Object> setCellBorders(String docHandle, int tableIndex, int rowIndex,
                                              int colIndex, Map<String, Object> options) {
        return setCellBorders(requireTable(docHandle, tableIndex), rowIndex, colIndex, options);
    }

    /** Overload of {@link #setCellBorders(String, int, int, int, Map)} by table handle. */
    public Map<String, Object> setCellBordersByHandle(String docHandle, String tableHandle,
                                                      int rowIndex, int colIndex,
                                                      Map<String, Object> options) {
        return setCellBorders(requireTableByHandle(tableHandle), rowIndex, colIndex, options);
    }

    private Map<String, Object> setCellBorders(XWPFTable table, int rowIndex, int colIndex,
                                               Map<String, Object> options) {
        String fn = "setCellBorders";
        requireKnownOptions(fn, options, CELL_BORDER_EDGES);
        requireSomeOptions(fn, options, CELL_BORDER_EDGES);
        XWPFTableCell cell = requireCell(table, rowIndex, colIndex);
        CTTcPr tcPr = tcPrOf(cell);
        CTTcBorders borders = tcPr.isSetTcBorders() && tcPr.getTcBorders() != null
                ? tcPr.getTcBorders() : tcPr.addNewTcBorders();
        for (String edge : CELL_BORDER_EDGES) {
            if (!options.containsKey(edge)) {
                continue;
            }
            applyBorderOptions(fn, edge, options.get(edge), newCellBorder(borders, edge));
        }
        return cellInfo(cell, null, false);
    }

    /**
     * Height of one row ({@code w:trPr/w:trHeight}). The rule decides what the value means:
     * {@code "exact"} clips the content to that height (a 0.3 cm row cuts a 12 pt line off),
     * {@code "atLeast"} only guarantees it, {@code "auto"} lets the content decide and is
     * written as {@code w:hRule="auto"} - the element stays in the file, because that is what
     * the format means by auto.
     * @param options {@code {heightCm: 0.3, rule: "exact"|"atLeast"|"auto"}}, rule defaults to
     *                "atLeast"
     * @return the table properties as they stand now
     */
    public Map<String, Object> setRowHeight(String docHandle, int tableIndex, int rowIndex,
                                           Map<String, Object> options) {
        return setRowHeight(requireTable(docHandle, tableIndex), rowIndex, options);
    }

    /** Overload of {@link #setRowHeight(String, int, int, Map)} by table handle. */
    public Map<String, Object> setRowHeightByHandle(String docHandle, String tableHandle,
                                                    int rowIndex, Map<String, Object> options) {
        return setRowHeight(requireTableByHandle(tableHandle), rowIndex, options);
    }

    private Map<String, Object> setRowHeight(XWPFTable table, int rowIndex,
                                             Map<String, Object> options) {
        String fn = "setRowHeight";
        requireKnownOptions(fn, options, ROW_HEIGHT_KEYS);
        Double heightCm = optNumber(fn, options, "heightCm", MIN_TABLE_CM, MAX_TABLE_CM, null);
        if (heightCm == null) {
            throw new PoiUserRuntimeException(fn + ": option 'heightCm' is needed ("
                    + MIN_TABLE_CM + ".." + MAX_TABLE_CM + " cm), e.g. "
                    + "{heightCm: 0.3, rule: \"exact\"}. See docx.help().");
        }
        String rule = optString(fn, options, "rule", "atLeast");
        XWPFTableRow row = requireRow(table, rowIndex);
        row.setHeight(toTwips(heightCm));
        row.setHeightRule(switch (rule.toLowerCase(Locale.ROOT)) {
            case "exact" -> TableRowHeightRule.EXACT;
            case "atleast", "at-least", "mindestens" -> TableRowHeightRule.AT_LEAST;
            case "auto" -> TableRowHeightRule.AUTO;
            default -> throw new PoiUserRuntimeException(fn + ": option 'rule' must be \"exact\", "
                    + "\"atLeast\" or \"auto\", but was: '" + rule + "'. See docx.help().");
        });
        return tableProps(table);
    }

    /**
     * Whether a row may be split across pages ({@code w:trPr/w:cantSplit}) - for a millimetre
     * grid such as a note staff every row should stay whole.
     * @return the table properties as they stand now
     */
    public Map<String, Object> setRowCantSplit(String docHandle, int tableIndex, int rowIndex,
                                               boolean cantSplit) {
        return setRowCantSplit(requireTable(docHandle, tableIndex), rowIndex, cantSplit);
    }

    /** Overload of {@link #setRowCantSplit(String, int, int, boolean)} by table handle. */
    public Map<String, Object> setRowCantSplitByHandle(String docHandle, String tableHandle,
                                                       int rowIndex, boolean cantSplit) {
        return setRowCantSplit(requireTableByHandle(tableHandle), rowIndex, cantSplit);
    }

    private Map<String, Object> setRowCantSplit(XWPFTable table, int rowIndex, boolean cantSplit) {
        XWPFTableRow row = requireRow(table, rowIndex);
        row.setCantSplitRow(cantSplit);
        return tableProps(table);
    }

    /**
     * Repeats the first {@code rows} rows of a table on every page ({@code w:trPr/w:tblHeader}).
     * The count is the whole story: Word repeats a row only when every row before it is
     * repeated too, so a setter that took a row index alone could write a flag with no effect.
     * @param rows 0 switches repeating off (rows that carry no flag are left alone, so the
     *             file does not fill up with {@code w:tblHeader w:val="off"})
     * @return the table properties as they stand now
     */
    public Map<String, Object> setRepeatHeaderRows(String docHandle, int tableIndex, int rows) {
        return setRepeatHeaderRows(requireTable(docHandle, tableIndex), rows);
    }

    /** Overload of {@link #setRepeatHeaderRows(String, int, int)} by table handle. */
    public Map<String, Object> setRepeatHeaderRowsByHandle(String docHandle, String tableHandle,
                                                           int rows) {
        return setRepeatHeaderRows(requireTableByHandle(tableHandle), rows);
    }

    private Map<String, Object> setRepeatHeaderRows(XWPFTable table, int rows) {
        String fn = "setRepeatHeaderRows";
        List<XWPFTableRow> tableRows = table.getRows();
        if (rows > tableRows.size()) {
            throw new PoiUserRuntimeException(fn + ": " + rows + " repeated rows for a table with "
                    + tableRows.size() + " rows");
        }
        for (int i = 0; i < tableRows.size(); i++) {
            XWPFTableRow row = tableRows.get(i);
            boolean repeat = i < rows;
            if (repeat) {
                row.setRepeatHeader(true);
            } else if (headerFlagOf(row) != null) {
                row.setRepeatHeader(false);
            }
        }
        return tableProps(table);
    }

    /**
     * Width of one cell ({@code w:tcPr/w:tcW}). This does not touch the column grid
     * ({@code w:tblGrid}) - {@code createTable}'s {@code widths} option writes both, this
     * setter is for the one cell that has to differ.
     * @param spec {@code "4.5cm"}, {@code "25%"} or {@code "auto"}
     * @return the cell as {@link #getCellProps(String, int, int, int)} reports it, without a
     *         new cell handle
     */
    public Map<String, Object> setCellWidth(String docHandle, int tableIndex, int rowIndex,
                                            int colIndex, String spec) {
        return setCellWidth(requireTable(docHandle, tableIndex), rowIndex, colIndex, spec);
    }

    /** Overload of {@link #setCellWidth(String, int, int, int, String)} by table handle. */
    public Map<String, Object> setCellWidthByHandle(String docHandle, String tableHandle,
                                                    int rowIndex, int colIndex, String spec) {
        return setCellWidth(requireTableByHandle(tableHandle), rowIndex, colIndex, spec);
    }

    private Map<String, Object> setCellWidth(XWPFTable table, int rowIndex, int colIndex,
                                             String spec) {
        XWPFTableCell cell = requireCell(table, rowIndex, colIndex);
        CTTcPr tcPr = tcPrOf(cell);
        CTTblWidth width = tcPr.isSetTcW() && tcPr.getTcW() != null
                ? tcPr.getTcW() : tcPr.addNewTcW();
        applyMeasure("setCellWidth", "spec", width, spec);
        return cellInfo(cell, null, false);
    }

    /**
     * Background of one cell ({@code w:tcPr/w:shd}) without touching its text - the setter form
     * of {@code setCellText}'s {@code shading} option.
     * @param hex 6 hex digits, with or without a leading '#'
     * @return the cell as {@link #getCellProps(String, int, int, int)} reports it, without a
     *         new cell handle
     */
    public Map<String, Object> setCellShading(String docHandle, int tableIndex, int rowIndex,
                                              int colIndex, String hex) {
        return setCellShading(requireTable(docHandle, tableIndex), rowIndex, colIndex, hex);
    }

    /** Overload of {@link #setCellShading(String, int, int, int, String)} by table handle. */
    public Map<String, Object> setCellShadingByHandle(String docHandle, String tableHandle,
                                                      int rowIndex, int colIndex, String hex) {
        return setCellShading(requireTableByHandle(tableHandle), rowIndex, colIndex, hex);
    }

    private Map<String, Object> setCellShading(XWPFTable table, int rowIndex, int colIndex,
                                               String hex) {
        XWPFTableCell cell = requireCell(table, rowIndex, colIndex);
        cell.setColor(requireHex("setCellShading", "shading", hex));
        return cellInfo(cell, null, false);
    }

    /**
     * Vertical alignment inside one cell, the setter form of {@code setCellText}'s
     * {@code valign} option. POI's own {@code setVerticalAlignment} appends a second
     * {@code w:vAlign} on every call, so this writes the element itself (§9.8).
     * @param valign {@code "top"|"center"|"bottom"|"both"}
     * @return the cell as {@link #getCellProps(String, int, int, int)} reports it, without a
     *         new cell handle
     */
    public Map<String, Object> setCellValign(String docHandle, int tableIndex, int rowIndex,
                                             int colIndex, String valign) {
        return setCellValign(requireTable(docHandle, tableIndex), rowIndex, colIndex, valign);
    }

    /** Overload of {@link #setCellValign(String, int, int, int, String)} by table handle. */
    public Map<String, Object> setCellValignByHandle(String docHandle, String tableHandle,
                                                     int rowIndex, int colIndex, String valign) {
        return setCellValign(requireTableByHandle(tableHandle), rowIndex, colIndex, valign);
    }

    private Map<String, Object> setCellValign(XWPFTable table, int rowIndex, int colIndex,
                                              String valign) {
        XWPFTableCell cell = requireCell(table, rowIndex, colIndex);
        CTTcPr tcPr = tcPrOf(cell);
        var vAlign = tcPr.isSetVAlign() && tcPr.getVAlign() != null
                ? tcPr.getVAlign() : tcPr.addNewVAlign();
        vAlign.setVal(switch (valign == null ? "" : valign.toLowerCase(Locale.ROOT)) {
            case "top" -> STVerticalJc.TOP;
            case "center", "centre", "middle" -> STVerticalJc.CENTER;
            case "bottom" -> STVerticalJc.BOTTOM;
            case "both" -> STVerticalJc.BOTH;
            default -> throw new PoiUserRuntimeException("setCellValign: argument 'valign' must be "
                    + "\"top\", \"center\", \"bottom\" or \"both\", but was: '" + valign
                    + "'. See docx.help().");
        });
        return cellInfo(cell, null, false);
    }

    /**
     * Merges a rectangular area into one cell: {@code w:gridSpan} across the columns,
     * {@code w:vMerge restart/continue} down the rows - the two spellings Word and LibreOffice
     * write (the legacy {@code w:hMerge} is not touched, D1).
     * <p>
     * A cell that would be covered by the merge and still holds text is an error, in both
     * directions: the horizontal merge deletes the cell, the vertical one only hides it, and
     * in both cases the caller would lose sight of the text. Move it with
     * {@link #setCellText(String, int, int, int, String, Map)} first.
     * Merging into an area that is already merged is refused for the same reason - the column
     * indices of a row with a merged cell no longer match the grid.
     * </p>
     * @return {@code {merged, from, to, colSpan, rowSpan, cellsRemoved, rowHeights}} - the
     *         counts say what happened, {@code getTables()}/{@code getCellProps} read it back
     */
    public Map<String, Object> mergeCells(String docHandle, int tableIndex, int fromRow,
                                         int fromCol, int toRow, int toCol) {
        return mergeCells(requireTable(docHandle, tableIndex), fromRow, fromCol, toRow, toCol);
    }

    /** Overload of {@link #mergeCells(String, int, int, int, int, int)} by table handle. */
    public Map<String, Object> mergeCellsByHandle(String docHandle, String tableHandle, int fromRow,
                                                  int fromCol, int toRow, int toCol) {
        return mergeCells(requireTableByHandle(tableHandle), fromRow, fromCol, toRow, toCol);
    }

    private Map<String, Object> mergeCells(XWPFTable table, int fromRow, int fromCol, int toRow,
                                           int toCol) {
        String fn = "mergeCells";
        if (fromRow > toRow || fromCol > toCol) {
            throw new PoiUserRuntimeException(fn + ": the area must run left-to-right and "
                    + "top-to-bottom, but was (" + fromRow + "," + fromCol + ") to ("
                    + toRow + "," + toCol + ")");
        }
        if (fromRow == toRow && fromCol == toCol) {
            throw new PoiUserRuntimeException(fn + ": one cell is not a merge - 'toRow' or 'toCol'"
                    + " must be greater than the start cell");
        }
        List<XWPFTableRow> rows = table.getRows();
        for (int r = fromRow; r <= toRow; r++) {
            XWPFTableRow row = requireRow(table, r);
            if (hasMergedCell(row)) {
                throw new PoiUserRuntimeException(fn + ": row " + r + " already contains a merged"
                        + " cell - its column indices no longer match the grid");
            }
            int cells = row.getTableCells().size();
            if (toCol >= cells) {
                throw new PoiUserRuntimeException(fn + ": column index out of range: " + toCol
                        + " (valid range: 0.." + (cells - 1) + " in row " + r + ")");
            }
            for (int c = (r == fromRow ? fromCol + 1 : fromCol); c <= toCol; c++) {
                String text = nullToEmpty(row.getTableCells().get(c).getText()).trim();
                if (!text.isEmpty()) {
                    throw new PoiUserRuntimeException(fn + ": cell (" + r + "," + c + ") holds \""
                            + text + "\" and the merge would hide it - move the text first");
                }
            }
        }
        int colSpan = toCol - fromCol + 1;
        int removed = 0;
        for (int r = fromRow; r <= toRow; r++) {
            XWPFTableRow row = rows.get(r);
            for (int c = toCol; c > fromCol; c--) {
                row.removeCell(c);
                removed++;
            }
            CTTcPr tcPr = tcPrOf(row.getCell(fromCol));
            var gridSpan = tcPr.isSetGridSpan() && tcPr.getGridSpan() != null
                    ? tcPr.getGridSpan() : tcPr.addNewGridSpan();
            gridSpan.setVal(BigInteger.valueOf(colSpan));
            if (r > fromRow) {
                vMergeOf(tcPr).setVal(STMerge.CONTINUE);
            } else if (toRow > fromRow) {
                vMergeOf(tcPr).setVal(STMerge.RESTART);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("merged", Boolean.TRUE);
        result.put("from", Map.of("row", fromRow, "col", fromCol));
        result.put("to", Map.of("row", toRow, "col", toCol));
        result.put("colSpan", colSpan);
        result.put("rowSpan", toRow - fromRow + 1);
        result.put("cellsRemoved", removed);
        LOG.info("Merged {}x{} at ({},{}) in a table of {}", toRow - fromRow + 1, colSpan,
                fromRow, fromCol, table.getRows().size());
        return result;
    }

    /** {@code w:vMerge} of a cell, created when the cell has none yet. */
    private static CTVMerge vMergeOf(CTTcPr tcPr) {
        return tcPr.isSetVMerge() && tcPr.getVMerge() != null
                ? tcPr.getVMerge() : tcPr.addNewVMerge();
    }

    // ------------------------------------------------------------------------
    // Table properties: reading and writing of the shared pieces
    // ------------------------------------------------------------------------

    /** {@code w:tblPr} of a table, created when the table has none (POI does the same). */
    private static CTTblPr tblPrOf(XWPFTable table) {
        var ctTbl = table.getCTTbl();
        return ctTbl.getTblPr() != null ? ctTbl.getTblPr() : ctTbl.addNewTblPr();
    }

    /** {@code w:tcPr} of a cell, created when the cell has none. */
    private static CTTcPr tcPrOf(XWPFTableCell cell) {
        return cell.getCTTc().isSetTcPr() && cell.getCTTc().getTcPr() != null
                ? cell.getCTTc().getTcPr() : cell.getCTTc().addNewTcPr();
    }

    private static XWPFTableRow requireRow(XWPFTable table, int rowIndex) {
        List<XWPFTableRow> rows = table.getRows();
        if (rowIndex < 0 || rowIndex >= rows.size()) {
            throw new PoiUserRuntimeException("Row index out of range: " + rowIndex
                    + " (valid range: 0.." + (rows.size() - 1) + ")");
        }
        return rows.get(rowIndex);
    }

    /** One more option-key check: an options object that names nothing is a mistake, not a no-op. */
    private static void requireSomeOptions(String fn, Map<String, Object> options, String... known) {
        if (options == null || options.isEmpty()) {
            throw new PoiUserRuntimeException(fn + ": at least one of ("
                    + String.join(", ", known) + ") is needed. See docx.help().");
        }
    }

    /** Writes one {@code w:tblW}/{@code w:tcW} pair from "16cm", "100%" or "auto". */
    private static void applyMeasure(String fn, String name, CTTblWidth target, String spec) {
        String value = spec == null ? "" : spec.trim();
        if (value.isEmpty()) {
            throw new PoiUserRuntimeException(fn + ": argument '" + name + "' must be \"16cm\", "
                    + "\"100%\" or \"auto\", but was: '" + spec + "'. See docx.help().");
        }
        if ("auto".equalsIgnoreCase(value)) {
            target.setType(STTblWidth.AUTO);
            target.setW(BigInteger.ZERO);
            return;
        }
        if (value.endsWith("%")) {
            int pct = parsePercent(fn, name, value);
            // Word keeps a percentage as fiftieths of a percent: 5000 means 100 % (Ribbeck)
            target.setType(STTblWidth.PCT);
            target.setW(BigInteger.valueOf(Math.round(pct * 50.0)));
            return;
        }
        double cm = parseCm(fn, name, value);
        if (cm < MIN_TABLE_CM || cm > MAX_TABLE_CM) {
            throw new PoiUserRuntimeException(fn + ": argument '" + name + "' must be between "
                    + MIN_TABLE_CM + " and " + MAX_TABLE_CM + " cm, but was: '" + spec + "'");
        }
        target.setType(STTblWidth.DXA);
        target.setW(twipsOf(cm));
    }

    /**
     * Writes one border element. The style always lands (it is the whole point of the call),
     * the width defaults to 0.5 pt - the line the {@code createTable} grid uses, and to 0 for
     * {@code style: "none"}, which is how Word writes a border that asks for no line at all.
     * The object describes the edge completely: a value the call does not name goes back to its
     * default instead of quietly surviving from an earlier call.
     */
    private static void applyBorderOptions(String fn, String edge, Object value, CTBorder border) {
        String named = fn + "." + edge;
        Map<String, Object> options = borderOptions(named, value);
        requireKnownOptions(named, options, BORDER_KEYS);
        STBorder.Enum style = borderStyle(named, optString(named, options, "style", null));
        border.setVal(style);
        Double widthPt = optNumber(named, options, "widthPt", MIN_BORDER_PT, MAX_BORDER_PT, null);
        double points = widthPt != null ? widthPt
                : (STBorder.NONE.equals(style) ? 0.0 : DEFAULT_BORDER_PT);
        border.setSz(BigInteger.valueOf(Math.round(points * 8.0)));
        Double spacePt = optNumber(named, options, "spacePt", 0.0, MAX_BORDER_SPACE_PT, null);
        border.setSpace(BigInteger.valueOf(Math.round(spacePt == null ? 0.0 : spacePt)));
        String color = optString(named, options, "color", null);
        if (color == null) {
            removeAttr(border, "color");
        } else {
            border.setColor(requireHex(named, "color", color));
        }
    }

    /** A border option is either the style name or an object; anything else is shown, not guessed. */
    private static Map<String, Object> borderOptions(String named, Object value) {
        if (value instanceof String style) {
            return Map.of("style", style);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> options = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                options.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return options;
        }
        throw new PoiUserRuntimeException(named + ": a border must be a style name (\"single\") or"
                + " an object {style, widthPt, spacePt, color}, but was: '" + value
                + "'. See docx.help().");
    }

    /** Style name -> {@code STBorder} constant; the constants are used directly (§1.3). */
    private static STBorder.Enum borderStyle(String named, String value) {
        if (value == null) {
            throw new PoiUserRuntimeException(named + ": option 'style' is needed (known: "
                    + String.join(", ", BORDER_STYLES) + "). See docx.help().");
        }
        for (String style : BORDER_STYLES) {
            if (!style.equalsIgnoreCase(value)) {
                continue;
            }
            return switch (style) {
                case "none" -> STBorder.NONE;
                case "single" -> STBorder.SINGLE;
                case "thick" -> STBorder.THICK;
                case "double" -> STBorder.DOUBLE;
                case "dotted" -> STBorder.DOTTED;
                case "dashed" -> STBorder.DASHED;
                case "dotDash" -> STBorder.DOT_DASH;
                case "dotDotDash" -> STBorder.DOT_DOT_DASH;
                case "triple" -> STBorder.TRIPLE;
                case "wave" -> STBorder.WAVE;
                default -> value.equalsIgnoreCase("inset") ? STBorder.INSET : STBorder.OUTSET;
            };
        }
        throw new PoiUserRuntimeException(named + ": unknown border style '" + value + "' (known: "
                + String.join(", ", BORDER_STYLES) + "). See docx.help().");
    }

    /** The {@code CTBorder} of one table edge, created when it is missing. */
    private static CTBorder newTableBorder(CTTblBorders borders, String edge) {
        return switch (edge) {
            case "top" -> borders.isSetTop() && borders.getTop() != null
                    ? borders.getTop() : borders.addNewTop();
            case "left" -> borders.isSetLeft() && borders.getLeft() != null
                    ? borders.getLeft() : borders.addNewLeft();
            case "bottom" -> borders.isSetBottom() && borders.getBottom() != null
                    ? borders.getBottom() : borders.addNewBottom();
            case "right" -> borders.isSetRight() && borders.getRight() != null
                    ? borders.getRight() : borders.addNewRight();
            case "insideH" -> borders.isSetInsideH() && borders.getInsideH() != null
                    ? borders.getInsideH() : borders.addNewInsideH();
            default -> borders.isSetInsideV() && borders.getInsideV() != null
                    ? borders.getInsideV() : borders.addNewInsideV();
        };
    }

    /** The {@code CTBorder} of one cell edge, created when it is missing. */
    private static CTBorder newCellBorder(CTTcBorders borders, String edge) {
        return switch (edge) {
            case "top" -> borders.isSetTop() && borders.getTop() != null
                    ? borders.getTop() : borders.addNewTop();
            case "left" -> borders.isSetLeft() && borders.getLeft() != null
                    ? borders.getLeft() : borders.addNewLeft();
            case "bottom" -> borders.isSetBottom() && borders.getBottom() != null
                    ? borders.getBottom() : borders.addNewBottom();
            default -> borders.isSetRight() && borders.getRight() != null
                    ? borders.getRight() : borders.addNewRight();
        };
    }

    /** {@code w:tblPr/w:jc} as the file has it; null when the table carries no own alignment. */
    private static String alignmentOf(CTTblPr tblPr) {
        if (tblPr == null || !tblPr.isSetJc() || tblPr.getJc() == null) {
            return null;
        }
        return strOf(tblPr.getJc().getVal());
    }

    /** All six table edges, each one an object or null - the key is never missing. */
    private static Map<String, Object> tableBordersOf(CTTblPr tblPr) {
        CTTblBorders borders = tblPr == null || !tblPr.isSetTblBorders() ? null
                : tblPr.getTblBorders();
        Map<String, Object> edges = new LinkedHashMap<>();
        for (String edge : TABLE_BORDER_EDGES) {
            edges.put(edge, borderEntry(borders == null ? null : tableBorderOf(borders, edge)));
        }
        return edges;
    }

    /** The four cell edges of one {@code w:tcPr}. */
    private static Map<String, Object> cellBordersOf(CTTcPr tcPr) {
        CTTcBorders borders = tcPr == null || !tcPr.isSetTcBorders() ? null : tcPr.getTcBorders();
        Map<String, Object> edges = new LinkedHashMap<>();
        for (String edge : CELL_BORDER_EDGES) {
            edges.put(edge, borderEntry(borders == null ? null : cellBorderOf(borders, edge)));
        }
        return edges;
    }

    private static CTBorder tableBorderOf(CTTblBorders borders, String edge) {
        return switch (edge) {
            case "top" -> borders.isSetTop() ? borders.getTop() : null;
            case "left" -> borders.isSetLeft() ? borders.getLeft() : null;
            case "bottom" -> borders.isSetBottom() ? borders.getBottom() : null;
            case "right" -> borders.isSetRight() ? borders.getRight() : null;
            case "insideH" -> borders.isSetInsideH() ? borders.getInsideH() : null;
            default -> borders.isSetInsideV() ? borders.getInsideV() : null;
        };
    }

    private static CTBorder cellBorderOf(CTTcBorders borders, String edge) {
        return switch (edge) {
            case "top" -> borders.isSetTop() ? borders.getTop() : null;
            case "left" -> borders.isSetLeft() ? borders.getLeft() : null;
            case "bottom" -> borders.isSetBottom() ? borders.getBottom() : null;
            default -> borders.isSetRight() ? borders.getRight() : null;
        };
    }

    /**
     * One border as {@code {style, widthPt, spacePt, color}}; a border element that is not in
     * the file is null, so "no line of my own" and "no line at all" stay distinguishable
     * ({@code style: "none"} against null).
     */
    private static Map<String, Object> borderEntry(CTBorder border) {
        if (border == null) {
            return null;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("style", border.getVal() == null ? null : strOf(border.getVal()));
        entry.put("widthPt", border.isSetSz() ? eighthPointsToPt(border.getSz()) : null);
        entry.put("spacePt", border.isSetSpace() && border.getSpace() != null
                ? round(border.getSpace().doubleValue()) : null);
        entry.put("color", attrText(border, "color"));
        return entry;
    }

    /** w:sz of a border (eighth-points) -> pt; 4 becomes 0.5, 8 becomes 1. */
    private static Double eighthPointsToPt(BigInteger sz) {
        return sz == null ? null : round(sz.doubleValue() / 8.0);
    }

    /**
     * Height of every row in the file's order: {@code {cm, rule}}, both null when the row
     * carries no {@code w:trHeight}. POI's {@code getHeightRule()} is not used for reading:
     * it dereferences the {@code w:hRule} enum and trips over a height written without it.
     */
    private static List<Map<String, Object>> rowHeightsOf(XWPFTable table) {
        List<Map<String, Object>> heights = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            var trPr = row.getCtRow().isSetTrPr() ? row.getCtRow().getTrPr() : null;
            CTHeight height = trPr == null || trPr.sizeOfTrHeightArray() == 0
                    ? null : trPr.getTrHeightArray(0);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("cm", height == null ? null : cm(intOf(attrText(height, "val"))));
            entry.put("rule", height == null || height.getHRule() == null
                    ? null : strOf(height.getHRule()));
            heights.add(entry);
        }
        return heights;
    }

    /**
     * How many rows are actually repeated: the flag counts from the first row on, so a
     * {@code w:tblHeader} on row 3 alone would do nothing (§17.4.84).
     */
    private static int repeatHeaderRowsOf(XWPFTable table) {
        int repeated = 0;
        for (XWPFTableRow row : table.getRows()) {
            if (!Boolean.TRUE.equals(headerFlagOf(row))) {
                break;
            }
            repeated++;
        }
        return repeated;
    }

    /** Raw {@code w:tblHeader} state of a row: null (no element), false (off) or true (on). */
    private static Boolean headerFlagOf(XWPFTableRow row) {
        var trPr = row.getCtRow().isSetTrPr() ? row.getCtRow().getTrPr() : null;
        if (trPr == null || trPr.sizeOfTblHeaderArray() == 0) {
            return null;
        }
        return truthy(attrText(trPr.getTblHeaderArray(0), "val"));
    }

    /** One {@code w:cantSplit} per row: null when the row carries no flag at all. */
    private static List<Boolean> cantSplitRowsOf(XWPFTable table) {
        List<Boolean> cantSplit = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            var trPr = row.getCtRow().isSetTrPr() ? row.getCtRow().getTrPr() : null;
            var flag = trPr == null || trPr.sizeOfCantSplitArray() == 0
                    ? null : trPr.getCantSplitArray(0);
            cantSplit.add(flag == null ? null : truthy(attrText(flag, "val")));
        }
        return cantSplit;
    }

    /**
     * A boolean element's {@code w:val}: an absent value means "on" (that is what LibreOffice
     * and Word both write), false/0/off mean off.
     */
    private static boolean truthy(String value) {
        return value == null || !("false".equalsIgnoreCase(value) || "0".equals(value)
                || "off".equalsIgnoreCase(value));
    }

    /** Width of every {@code w:gridCol} in cm - the raster the cell widths are measured on. */
    private static List<Double> gridColWidthsOf(CTTbl ctTbl) {
        List<Double> widths = new ArrayList<>();
        var grid = ctTbl == null ? null : ctTbl.getTblGrid();
        if (grid == null) {
            return widths;
        }
        for (int i = 0; i < grid.sizeOfGridColArray(); i++) {
            widths.add(cm(intOf(attrText(grid.getGridColArray(i), "w"))));
        }
        return widths;
    }

    /**
     * Reads a width element. A percentage is never turned into centimetres and the other way
     * round: {@code w:type="pct"} carries fiftieths of a percent ({@code w:w="5000"} is 100 %,
     * measured in Ribbeck), {@code w:type="dxa"} carries twips, {@code auto}/{@code nil} carry
     * no length at all.
     */
    private static Measure measureOf(CTTblWidth width) {
        if (width == null) {
            return MEASURE_NONE;
        }
        String type = attrText(width, "type");
        String raw = attrText(width, "w");
        if (raw == null) {
            return new Measure(null, null, type);
        }
        if ("pct".equals(type)) {
            return new Measure(null, percentValue(raw), type);
        }
        if ("dxa".equals(type)) {
            return new Measure(cm(intOf(raw)), null, type);
        }
        return new Measure(null, null, type);
    }

    /** A percentage out of {@code w:w}: "5000" (fiftieths) and "50%" (text form) both give 100. */
    private static Double percentValue(String raw) {
        String text = raw.trim();
        double factor;
        if (text.endsWith("%")) {
            text = text.substring(0, text.length() - 1).trim();
            factor = 1.0;
        } else {
            factor = 1.0 / 50.0;
        }
        try {
            return round(Double.parseDouble(text) * factor);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The literal text of one attribute, looked up by local name. This is the union-safe way to
     * read a measure or a colour: {@code w:tblW/@w}, {@code w:trHeight/@val},
     * {@code w:tblHeader/@val} and {@code w:color} are all attribute types XmlBeans hands back
     * as {@code Object}, and their typed getters follow the union member that is not there
     * (§1.3). The cursor has to sit on the element's start token first - attributes are tokens
     * of their own and there is no index-based accessor for them (§1.3).
     */
    private static String attrText(XmlObject owner, String localName) {
        if (owner == null) {
            return null;
        }
        XmlCursor cursor = owner.newCursor();
        try {
            cursor.toFirstContentToken();
            cursor.toParent();
            if (cursor.toFirstAttribute()) {
                do {
                    QName name = cursor.getName();
                    if (name != null && localName.equals(name.getLocalPart())) {
                        return cursor.getTextValue();
                    }
                } while (cursor.toNextAttribute());
            }
            return null;
        } finally {
            cursor.dispose();
        }
    }

    /**
     * Removes one attribute, by local name. This is the safe sibling of {@link #attrText}:
     * {@code CTBorder.unsetColor()} throws an {@code IndexOutOfBoundsException} as soon as the
     * attribute is absent (measured live 2026-10-17 - XmlBeans' unset of a union attribute), and
     * a border written without a colour is exactly that case.
     */
    private static void removeAttr(XmlObject owner, String localName) {
        if (owner == null) {
            return;
        }
        XmlCursor cursor = owner.newCursor();
        try {
            cursor.toFirstContentToken();
            cursor.toParent();
            if (cursor.toFirstAttribute()) {
                do {
                    QName name = cursor.getName();
                    if (name != null && localName.equals(name.getLocalPart())) {
                        cursor.removeAttribute(name);
                        return;
                    }
                } while (cursor.toNextAttribute());
            }
        } finally {
            cursor.dispose();
        }
    }

    /** D4: exact style id, then display name, then canonical comparison. */
    private String resolveStyleId(String fn, XWPFDocument doc, String requested) {
        if (requested == null || requested.isBlank()) {
            throw new PoiUserRuntimeException(fn + ": argument 'style' must be a style id or name.");
        }
        var styles = doc == null ? null : doc.getStyles();
        if (styles == null && doc != null) {
            // Aufgabe 2: the first style access on a document without styles.xml builds the
            // built-in part instead of leaving the reference to silently render "Normal".
            ensureStylesOf(doc);
            styles = doc.getStyles();
        }
        if (styles == null) {
            throw new PoiUserRuntimeException(fn + ": this document has no styles part and none "
                    + "could be created.");
        }
        if (styles.styleExist(requested)) {
            return requested;
        }
        var byName = styles.getStyleWithName(requested);
        if (byName != null) {
            return byName.getStyleId();
        }
        Set<String> wanted = styleKeys(requested);
        for (var style : styles.getStyles()) {
            for (String candidate : List.of(nullToEmpty(style.getStyleId()), nullToEmpty(style.getName()))) {
                if (candidate.isEmpty()) {
                    continue;
                }
                Set<String> keys = styleKeys(candidate);
                for (String key : wanted) {
                    if (keys.contains(key)) {
                        return style.getStyleId();
                    }
                }
            }
        }
        throw new PoiUserRuntimeException(JsErrorCode.STYLE_UNKNOWN, fn + ": unknown style '" + requested + "'."
                + " This document has: " + styleSummary(styles) + ". Use one of those ids or names;"
                + " a localized label from the UI is not a key - OOXML stores the English built-in"
                + " name in every language (Word shows 'Überschrift 1', the file says 'heading 1')."
                + " See docx.listStyleKeys(doc).");
    }

    /**
     * Canonical key of a style name: umlauts folded, brackets and punctuation dropped,
     * lower case. LibreOffice and Word build styleIds by dropping a leading umlaut
     * ("Überschrift" -&gt; "berschrift"), so the fold without its first character is added too.
     */
    private static Set<String> styleKeys(String value) {
        Set<String> keys = new LinkedHashSet<>();
        if (value == null) {
            return keys;
        }
        String folded = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        folded = folded.replaceAll("\\([^)]*\\)", "");           // "Überschrift (user)"
        folded = folded.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (!folded.isEmpty()) {
            keys.add(folded);
            if (folded.length() > 3) {
                keys.add(folded.substring(1));                   // "uberschrift" -> "berschrift"
            }
        }
        return keys;
    }

    private static String styleSummary(XWPFStyles styles) {
        StringBuilder sb = new StringBuilder();
        for (var style : styles.getStyles()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(style.getStyleId());
            String name = style.getName();
            if (name != null && !name.equals(style.getStyleId())) {
                sb.append(" (").append(name).append(")");
            }
            if (sb.length() > 400) {
                sb.append(" …");
                break;
            }
        }
        return sb.toString();
    }

    private static ParagraphAlignment parseAlignment(String fn, String value) {
        if (value == null) {
            throw new PoiUserRuntimeException(fn + ": alignment must be one of "
                    + "\"left\", \"right\", \"center\", \"both\", but was null.");
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "left" -> ParagraphAlignment.LEFT;
            case "right" -> ParagraphAlignment.RIGHT;
            case "center", "centre", "mitte" -> ParagraphAlignment.CENTER;
            case "both", "justify", "blocksatz" -> ParagraphAlignment.BOTH;
            case "distribute" -> ParagraphAlignment.DISTRIBUTE;
            default -> throw new PoiUserRuntimeException(fn + ": unknown alignment '" + value
                    + "' (valid: left, right, center, both)");
        };
    }

    private static XWPFTableCell.XWPFVertAlign parseVertAlign(String fn, String value) {
        return switch (value == null ? "" : value.toLowerCase(Locale.ROOT)) {
            case "top" -> XWPFTableCell.XWPFVertAlign.TOP;
            case "center", "centre", "middle" -> XWPFTableCell.XWPFVertAlign.CENTER;
            case "bottom" -> XWPFTableCell.XWPFVertAlign.BOTTOM;
            default -> throw new PoiUserRuntimeException(fn + ": unknown valign '" + value
                    + "' (valid: top, center, bottom)");
        };
    }

    private static LineSpacingRule parseLineRule(String fn, String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "exact" -> LineSpacingRule.EXACT;
            case "atleast", "at-least", "mindestens" -> LineSpacingRule.AT_LEAST;
            case "auto" -> LineSpacingRule.AUTO;
            default -> throw new PoiUserRuntimeException(fn + ": unknown lineRule '" + value
                    + "' (valid: auto, exact, atLeast)");
        };
    }

    private static String requireHex(String fn, String name, String value) {
        String hex = PoiColorUtil.stripHash(value);
        if (hex == null || !hex.matches("(?i)[0-9a-f]{6}")) {
            throw new PoiUserRuntimeException(fn + ": argument '" + name + "' must be 6 hex digits "
                    + "(e.g. \"D9E2F3\"), but was: '" + value + "'");
        }
        return hex;
    }

    private static int toTwips(double cm) {
        return (int) Math.round(cm * TWIPS_PER_CM);
    }

    private static double parseCm(String fn, String name, String spec) {
        String s = spec.trim().toLowerCase(Locale.ROOT);
        if (!s.endsWith("cm")) {
            throw new PoiUserRuntimeException(fn + ": option '" + name + "' expects \"4.5cm\", "
                    + "\"25%\" or \"auto\", but was: '" + spec + "'");
        }
        try {
            return Double.parseDouble(s.substring(0, s.length() - 2).trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            throw new PoiUserRuntimeException(fn + ": option '" + name + "' has a non-numeric length: '"
                    + spec + "'");
        }
    }

    private static int parsePercent(String fn, String name, String spec) {
        String s = spec.trim().replace("%", "").trim().replace(',', '.');
        try {
            double pct = Double.parseDouble(s);
            if (pct <= 0 || pct > 100) {
                throw new NumberFormatException();
            }
            return (int) Math.round(pct);
        } catch (NumberFormatException e) {
            throw new PoiUserRuntimeException(fn + ": option '" + name + "' expects a percentage "
                    + "between 1 and 100, but was: '" + spec + "'");
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    // ------------------------------------------------------------------------
    // Option objects (JS passes {key: value}; unknown keys must not pass silently)
    // ------------------------------------------------------------------------

    private static void requireKnownOptions(String fn, Map<String, Object> options, String... known) {
        if (options == null || options.isEmpty()) {
            return;
        }
        Set<String> allowed = Set.of(known);
        for (String key : options.keySet()) {
            if (!allowed.contains(key)) {
                throw new PoiUserRuntimeException(JsErrorCode.ARGUMENT_INVALID, fn + ": unknown"
                        + " option '" + key + "' (known: " + String.join(", ", known)
                        + "). See docx.help().");
            }
        }
    }

    private static String optString(String fn, Map<String, Object> options, String key, String fallback) {
        Object value = options == null ? null : options.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof String s) {
            return s;
        }
        throw new PoiUserRuntimeException(fn + ": option '" + key + "' must be a string, but was: '"
                + value + "'");
    }

    private static Boolean optBoolean(String fn, Map<String, Object> options, String key, Boolean fallback) {
        Object value = options == null ? null : options.get(key);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        throw new PoiUserRuntimeException(fn + ": option '" + key + "' must be true or false, but was: '"
                + value + "'");
    }

    private static Double optNumber(String fn, Map<String, Object> options, String key,
                                    double min, double max, Double fallback) {
        Object value = options == null ? null : options.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Number n)) {
            throw new PoiUserRuntimeException(fn + ": option '" + key + "' must be a number between "
                    + min + " and " + max + ", but was: '" + value + "'");
        }
        double parsed = n.doubleValue();
        if (Double.isNaN(parsed) || Double.isInfinite(parsed) || parsed < min || parsed > max) {
            throw new PoiUserRuntimeException(fn + ": option '" + key + "' must be a number between "
                    + min + " and " + max + ", but was: " + parsed);
        }
        return parsed;
    }

    private static List<String> optStringList(String fn, Map<String, Object> options, String key) {
        Object value = options == null ? null : options.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> list)) {
            throw new PoiUserRuntimeException(fn + ": option '" + key + "' must be an array of strings,"
                    + " but was: '" + value + "'");
        }
        List<String> strings = new ArrayList<>();
        for (Object element : list) {
            if (element != null && !(element instanceof String)) {
                throw new PoiUserRuntimeException(fn + ": option '" + key + "' must contain strings,"
                        + " but contained: '" + element + "'");
            }
            strings.add(element == null ? null : (String) element);
        }
        return strings;
    }

    // ========================================================================
    // Styles and numbering parts (M1, Aufgabe 2 and 3)
    // ========================================================================

    /** List kinds that {@link #ensureNumbering(String)} knows. */
    public static final List<String> LIST_KINDS = List.of("bullet", "decimal", "multilevel");

    /**
     * A paragraph style of the built-in styles part - the one source of
     * {@link #ensureStyles(String)} and of the "which keys would resolve" answer of
     * {@link #listStyleKeys(String)}.
     * <p>
     * The names are the <em>English</em> built-in names ({@code heading 1}) because that is what
     * OOXML stores in {@code w:name} in every language: a German Word shows "Überschrift 1" for
     * the very same style, the file still says "heading 1" (measured on the German LibreOffice
     * fixtures, whose style set carries {@code w:name="heading 1"} too). A localized name is
     * therefore never a key - only the id, the stored name and their canonical forms are.
     * </p>
     * @param id the style id ({@code w:styleId})
     * @param name the stored name ({@code w:name})
     * @param outlineLvl the outline level, null for a body style
     * @param sizePt the font size in points
     * @param bold whether the style is bold
     * @param keepNext whether the style keeps the following paragraph on the same page
     * @param italic whether the style is italic
     * @param basedOn the id of the base style, null for none
     * @param beforePt space above a paragraph of this style, in points (null: not written, so a
     *                 base style's value stays in force)
     * @param afterPt space below, in points (null: not written)
     * @param lineFactor line spacing as a factor (1.15 = 276/240), null for single/not written
     */
    private record BuiltInStyle(String id, String name, Integer outlineLvl, double sizePt,
                                boolean bold, boolean keepNext, boolean italic, String basedOn,
                                Double beforePt, Double afterPt, Double lineFactor) { }

    /**
     * The paragraph styles of the styles part {@link #ensureStyles(String)} builds, in Word's order.
     * <p>
     * The vertical distances are part of the styles on purpose: a document from
     * {@code createDocument()} has no {@code w:docDefaults} and no {@code Normal} spacing, so
     * without them every heading sits flush on the paragraph above and the sheet looks like a
     * list of lines. OOXML puts them here as well - Word's own template carries
     * {@code w:spacing} in {@code Heading 1..9}, not in the defaults (measured: a German
     * LibreOffice document carries {@code before=240 after=120} on Heading1..3, {@code before=0
     * after=140 line=276} on BodyText, and {@code Normal} with no spacing at all - the numbers
     * below are those of that family, rounded to points).
     * </p>
     */
    private static final List<BuiltInStyle> BUILT_IN_STYLES = List.of(
            new BuiltInStyle("Normal", "Normal", null, 12.0, false, false, false, null,
                    0.0, 7.0, 1.15),
            new BuiltInStyle("Heading1", "heading 1", 0, 16.0, true, true, false, "Normal",
                    12.0, 6.0, null),
            new BuiltInStyle("Heading2", "heading 2", 1, 14.0, true, true, false, "Normal",
                    10.0, 6.0, null),
            new BuiltInStyle("Heading3", "heading 3", 2, 12.0, true, true, false, "Normal",
                    7.0, 6.0, null),
            new BuiltInStyle("Title", "Title", null, 28.0, true, false, false, "Normal",
                    0.0, 6.0, null),
            new BuiltInStyle("Subtitle", "Subtitle", null, 16.0, false, false, true, "Normal",
                    0.0, 12.0, null),
            // no own spacing: ListParagraph is based on Normal and inherits its body spacing,
            // which is what a list item wants (the paragraph after it gets the gap).
            new BuiltInStyle("ListParagraph", "List Paragraph", null, 12.0, false, false, false,
                    "Normal", null, null, null),
            new BuiltInStyle("Caption", "caption", null, 12.0, false, false, true, "Normal",
                    6.0, 6.0, null));

    /**
     * Makes sure the document has a styles part with the built-in set: Normal, Heading1-3
     * (with a real {@code w:outlineLvl}, which is what puts them in Word's outline view),
     * Title, Subtitle, ListParagraph, Caption and the table style TableGrid.
     * <p>
     * A document created by {@code docx.createDocument()} has no {@code styles.xml} at all,
     * and a style reference to a missing style is what Word calls a silent no-op: it renders
     * "Normal". Existing styles are never overwritten, so calling this on a foreign document
     * only fills the gaps. Templates would be the better source but are not available to this
     * tool yet (docs/js/docx.md, §4 note), hence the programmatic part.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with {@code created}, {@code added}, {@code styleCount}
     */
    public Map<String, Object> ensureStyles(String docHandle) {
        return ensureStylesOf(requireDocument(docHandle));
    }

    private Map<String, Object> ensureStylesOf(XWPFDocument doc) {
        boolean created = doc.getStyles() == null;
        var styles = created ? doc.createStyles() : doc.getStyles();
        List<String> added = new ArrayList<>();
        for (BuiltInStyle style : BUILT_IN_STYLES) {
            addParagraphStyle(styles, style, added);
        }
        addTableGridStyle(styles, added);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("added", added);
        out.put("styleCount", styles.getNumberOfStyles());
        LOG.info("ensureStyles on new document: {} ({} added)", created ? "created" : "extended", added.size());
        return out;
    }

    /**
     * Adds one paragraph style of the built-in set, including its vertical distances.
     * <p>
     * {@code w:spacing} is written into the style (not into the paragraph and not into
     * {@code w:docDefaults}), so the distance belongs to "Heading 1" wherever that style is used:
     * a reader who restyles the heading changes the gap with it, and a paragraph that carries the
     * style needs no direct formatting. {@code before}/{@code after} are twips (1/20 pt);
     * {@code w:line} counts 240ths of a line when {@code w:lineRule="auto"}.
     * </p>
     * @param styles the styles part
     * @param spec the style definition
     * @param added collects the ids actually written
     */
    private static void addParagraphStyle(XWPFStyles styles, BuiltInStyle spec, List<String> added) {
        if (styles.styleExist(spec.id())) {
            return;
        }
        CTStyle ct = CTStyle.Factory.newInstance();
        ct.setType(STStyleType.PARAGRAPH);
        ct.setStyleId(spec.id());
        ct.addNewName().setVal(spec.name());
        if (spec.basedOn() != null && styles.styleExist(spec.basedOn())) {
            ct.addNewBasedOn().setVal(spec.basedOn());
        }
        ct.addNewQFormat();
        // w:pPr is a sequence: keepNext < spacing < outlineLvl. XmlBeans sorts a sequence itself,
        // but the calls are made in schema order anyway - a pPr whose children are out of order is
        // the one thing Word refuses to open.
        var pPr = ct.addNewPPr();
        if (spec.keepNext()) {
            pPr.addNewKeepNext();
        }
        if (spec.beforePt() != null || spec.afterPt() != null || spec.lineFactor() != null) {
            var spacing = pPr.addNewSpacing();
            if (spec.beforePt() != null) {
                spacing.setBefore(BigInteger.valueOf(Math.round(spec.beforePt() * TWIPS_PER_PT)));
            }
            if (spec.afterPt() != null) {
                spacing.setAfter(BigInteger.valueOf(Math.round(spec.afterPt() * TWIPS_PER_PT)));
            }
            if (spec.lineFactor() != null) {
                spacing.setLine(BigInteger.valueOf(Math.round(spec.lineFactor() * 240)));
                spacing.setLineRule(STLineSpacingRule.AUTO);
            }
        }
        if (spec.outlineLvl() != null) {
            pPr.addNewOutlineLvl().setVal(BigInteger.valueOf(spec.outlineLvl()));
        }
        var rPr = ct.addNewRPr();
        if (spec.bold()) {
            rPr.addNewB();
        }
        if (spec.italic()) {
            rPr.addNewI();
        }
        rPr.addNewSz().setVal(BigInteger.valueOf(Math.round(spec.sizePt() * 2)));   // half-points
        styles.addStyle(new XWPFStyle(ct));
        added.add(spec.id());
    }

    /**
     * Adds the table style "TableGrid" - but without {@code w:tblPr}: poi-ooxml-lite ships only
     * the schema types POI itself reaches, and {@code CTStyle.addNewTblPr()} fails at runtime
     * with "Could not locate compiled schema resource …cttblprbase…xsb" (measured in
     * JsDocxTest). That is harmless here because {@link #createTable} draws the grid as
     * per-cell borders anyway - the same reason the plan chose direct borders over "Table Grid".
     */
    private static void addTableGridStyle(XWPFStyles styles, List<String> added) {
        if (styles.styleExist("TableGrid")) {
            return;
        }
        CTStyle ct = CTStyle.Factory.newInstance();
        ct.setType(STStyleType.TABLE);
        ct.setStyleId("TableGrid");
        ct.addNewName().setVal("Table Grid");
        styles.addStyle(new XWPFStyle(ct));
        added.add("TableGrid");
    }

    /**
     * Makes sure the document has {@code numbering.xml} definitions for the three list kinds
     * and reports which {@code numId} each one uses.
     * <p>
     * D3: foreign documents already occupy numIds (Ribbeck 1-3, LibreOffice_Fixture1 1-5), so
     * an existing definition of the wanted shape is <em>reused</em>; if none fits, a new
     * abstract definition and the <em>first free</em> numId are allocated. Fixed ids would
     * silently attach the list to somebody else's definition.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with {@code created}, {@code added}, {@code lists}
     */
    public Map<String, Object> ensureNumbering(String docHandle) {
        return ensureNumberingOf(requireDocument(docHandle));
    }

    private Map<String, Object> ensureNumberingOf(XWPFDocument doc) {
        boolean created = doc.getNumbering() == null;
        var numbering = created ? doc.createNumbering() : doc.getNumbering();
        Map<String, Object> lists = new LinkedHashMap<>();
        List<String> added = new ArrayList<>();
        for (String kind : LIST_KINDS) {
            lists.put(kind, listDefinition(numbering, kind, added));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("added", added);
        out.put("lists", lists);
        out.put("numCount", numbering.getNums().size());
        return out;
    }

    /** Reuse a fitting definition or add one; the returned numId is what to put on a paragraph. */
    private static Map<String, Object> listDefinition(XWPFNumbering numbering, String kind, List<String> added) {
        Map<String, Object> found = findList(numbering, kind);
        if (found != null) {
            found.put("reused", true);
            return found;
        }
        BigInteger abstractId = addListDefinition(numbering, kind);
        BigInteger numId = firstFreeNumId(numbering);
        // POI's parameter order is (abstractNumID, numID) - swapping them silently produces a
        // num that points at somebody else's definition (seen as an extra list in JsDocxTest).
        numbering.addNum(abstractId, numId);
        added.add(kind + " -> numId " + numId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("numId", numId.toString());
        out.put("abstractId", abstractId.toString());
        out.put("reused", false);
        return out;
    }

    private static Map<String, Object> findList(XWPFNumbering numbering, String kind) {
        for (var num : numbering.getNums()) {
            var ctNum = num.getCTNum();
            if (ctNum == null || ctNum.getNumId() == null || ctNum.getAbstractNumId() == null) {
                continue;
            }
            var abstractNum = numbering.getAbstractNum(bigOf(ctNum.getAbstractNumId().getVal()));
            if (abstractNum == null || abstractNum.getCTAbstractNum() == null) {
                continue;
            }
            if (matchesKind(abstractNum.getCTAbstractNum(), kind)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("numId", ctNum.getNumId().toString());
                out.put("abstractId", ctNum.getAbstractNumId().getVal().toString());
                return out;
            }
        }
        return null;
    }

    /**
     * Shape test for a list definition: bullets are obvious, "decimal" is any level-0 decimal
     * list and "multilevel" needs a second level whose text refers to the first one
     * ({@code %1.%2}). A multilevel definition therefore also answers "decimal" - the visual
     * result at level 0 is the same.
     */
    private static boolean matchesKind(
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTAbstractNum ct, String kind) {
        var levels = ct.getLvlList();
        if (levels.isEmpty()) {
            return false;
        }
        String level0 = numFmtOf(levels.get(0));
        if ("bullet".equals(kind)) {
            return "bullet".equals(level0);
        }
        if (!"decimal".equals(level0)) {
            return false;
        }
        if ("multilevel".equals(kind)) {
            // needs a compound level text ("%1.%2"); a plain decimal list uses "%2." there
            return levels.size() > 1
                    && lvlTextOfCt(levels.get(1)).contains("%1")
                    && lvlTextOfCt(levels.get(1)).contains("%2");
        }
        return true;
    }

    private static BigInteger addListDefinition(XWPFNumbering numbering, String kind) {
        var ct = org.openxmlformats.schemas.wordprocessingml.x2006.main.CTAbstractNum.Factory.newInstance();
        ct.setAbstractNumId(BigInteger.valueOf(nextAbstractId(numbering)));
        for (int level = 0; level < 9; level++) {
            var lvl = ct.addNewLvl();
            lvl.setIlvl(BigInteger.valueOf(level));
            lvl.addNewStart().setVal(BigInteger.ONE);
            var fmt = lvl.addNewNumFmt();
            var text = lvl.addNewLvlText();
            if ("bullet".equals(kind)) {
                fmt.setVal(STNumberFormat.BULLET);
                text.setVal(level == 0 ? "•" : (level == 1 ? "◦" : "‣"));
            } else if ("multilevel".equals(kind)) {
                fmt.setVal(STNumberFormat.DECIMAL);
                StringBuilder prefix = new StringBuilder("%1");
                for (int i = 1; i <= level; i++) {
                    prefix.append('.').append('%').append(i + 1);
                }
                text.setVal(prefix.toString());
            } else {
                fmt.setVal(STNumberFormat.DECIMAL);
                text.setVal("%" + (level + 1) + ".");
            }
        }
        var abstractNum = new XWPFAbstractNum(ct, numbering);
        BigInteger id = numbering.addAbstractNum(abstractNum);
        return id != null ? id : numbering.getIdOfAbstractNum(abstractNum);
    }

    private static long nextAbstractId(XWPFNumbering numbering) {
        long max = -1;
        for (var abstractNum : numbering.getAbstractNums()) {
            var ct = abstractNum.getCTAbstractNum();
            if (ct != null) {
                Long candidate = longOf(ct.getAbstractNumId());
                if (candidate != null) {
                    max = Math.max(max, candidate);
                }
            }
        }
        return max + 1;
    }

    private static BigInteger firstFreeNumId(XWPFNumbering numbering) {
        for (int candidate = 1; candidate < 1000; candidate++) {
            BigInteger id = BigInteger.valueOf(candidate);
            if (!numbering.numExist(id)) {
                return id;
            }
        }
        throw new PoiUserRuntimeException("ensureNumbering: no free numId below 1000.");
    }

    private static String numFmtOf(
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTLvl lvl) {
        return lvl == null || !lvl.isSetNumFmt() || lvl.getNumFmt().getVal() == null
                ? null : lvl.getNumFmt().getVal().toString();
    }

    private static String lvlTextOfCt(
            org.openxmlformats.schemas.wordprocessingml.x2006.main.CTLvl lvl) {
        if (lvl == null || !lvl.isSetLvlText()) {
            return "";
        }
        String value = strOf(lvl.getLvlText().getVal());
        return value == null ? "" : value;
    }

    private static Long longOf(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Attaches a list to a paragraph and reports the ids actually used (D3).
     * <p>
     * {@code type} is the recommended form and allocates/reuses a definition through
     * {@link #ensureNumbering(String)}; {@code numId} takes precedence for documents that
     * already carry their own numbering. Writing "1." into the text instead is what this
     * function exists to avoid.
     * </p>
     * @param paragraphHandle paragraph handle
     * @param options {@code type} ("bullet"|"decimal"|"multilevel"), {@code level} 0..8,
     *                optional {@code numId}
     * @return JSON-compatible Map with {@code numId}, {@code ilvl}, {@code type},
     *         {@code abstractId}, {@code reused}
     */
    public Map<String, Object> setParagraphNumbering(String paragraphHandle, Map<String, Object> options) {
        requireKnownOptions("setParagraphNumbering", options, "type", "level", "numId");
        XWPFParagraph p = requireParagraph(paragraphHandle);
        String docHandle = paragraphDoc.get(paragraphHandle);
        XWPFDocument doc = docHandle == null ? null : documents.get(docHandle);
        if (doc == null) {
            throw new PoiUserRuntimeException("setParagraphNumbering: the document of paragraph '"
                    + paragraphHandle + "' is closed (invalid handle).");
        }
        String kind = optString("setParagraphNumbering", options, "type", "bullet");
        if (!LIST_KINDS.contains(kind.toLowerCase(Locale.ROOT))) {
            throw new PoiUserRuntimeException("setParagraphNumbering: option 'type' must be one of "
                    + String.join(", ", LIST_KINDS) + ", but was: '" + kind + "'");
        }
        kind = kind.toLowerCase(Locale.ROOT);
        Double levelValue = optNumber("setParagraphNumbering", options, "level", 0, 8, 0.0);
        int level = levelValue.intValue();

        Object explicitNumId = options == null ? null : options.get("numId");
        String numId;
        String abstractId = null;
        boolean reused = true;
        if (explicitNumId != null) {
            BigInteger id = bigOf(explicitNumId);
            if (id == null || id.signum() < 0) {
                throw new PoiUserRuntimeException("setParagraphNumbering: option 'numId' must be a"
                        + " non-negative integer, but was: '" + explicitNumId + "'");
            }
            numId = id.toString();
        } else {
            Map<String, Object> definition = castList(listDefinitionOf(ensureNumberingOf(doc), kind));
            numId = String.valueOf(definition.get("numId"));
            abstractId = definition.get("abstractId") == null ? null : String.valueOf(definition.get("abstractId"));
            reused = Boolean.TRUE.equals(definition.get("reused"));
        }
        p.setNumID(new BigInteger(numId));
        p.setNumILvl(BigInteger.valueOf(level));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("numId", numId);
        out.put("ilvl", level);
        out.put("type", kind);
        out.put("abstractId", abstractId);
        out.put("reused", reused);
        return out;
    }

    /**
     * Switches numbering off for one paragraph. Writes {@code w:numId w:val="0"} - the same
     * form LibreOffice uses, and the only way to stop a numbering that the <em>style</em> of
     * the paragraph provides (removing numPr from the paragraph would just restore it).
     * @param paragraphHandle paragraph handle
     */
    public void removeParagraphNumbering(String paragraphHandle) {
        XWPFParagraph p = requireParagraph(paragraphHandle);
        p.setNumID(BigInteger.ZERO);
        p.setNumILvl(BigInteger.ZERO);
    }

    private static Map<String, Object> castList(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        throw new PoiUserRuntimeException("ensureNumbering: missing definition for a list kind.");
    }

    private static Object listDefinitionOf(Map<String, Object> ensureResult, String kind) {
        Object lists = ensureResult.get("lists");
        if (lists instanceof Map<?, ?> map) {
            return map.get(kind);
        }
        return null;
    }

    // ========================================================================
    // Help / Documentation
    // ========================================================================

    /**
     * Returns a help text describing the docx toolbox API.
     * @return help text
     */
    public String help() {
        return """
                DOCX Toolbox API for .docx access (Apache POI XWPF)
                ====================================================

                All file paths are relative to the project base directory.

                NOTE: docx.save(docHandle, path) MUST be called explicitly to persist
                changes. At the end of the JavaScript run all documents of this tool
                call are automatically closed and unsaved changes are lost.

                RETURN SHAPES: readers hand back ONE object; the list lives under a named key, so
                a handle is result.paragraphs[i].runs[j].h. A missing key reads as undefined and
                does NOT throw: if (result.length) therefore skips its body silently (measured:
                a lost font size). Each reader spells its shape out under Reading / inspection.

                WRITING A REPORT - structure first, look second:
                  var d = docx.createDocument();
                  docx.setDocumentMeta(d, {title: "Feedback", author: "..."});   // optional
                  docx.createParagraph(d, "Feedback", {style: "Title"});         // title
                  docx.createParagraph(d, "1  fs-Modul", {style: "Heading 1"});  // heading
                  docx.createParagraph(d, "Das Modul war brauchbar.");           // body text
                  docx.createList(d, ["erster Punkt", "zweiter Punkt"], {type: "bullet"});
                  docx.save(d, "bericht.docx");
                A heading is a paragraph style and a list is paragraph numbering - not a look:
                  * createParagraph(text, {style}) / setParagraphStyle give Heading1-3 a real
                    outline level: that is what puts them into Word's navigation pane and into a
                    table of contents, and what lets a reader restyle the whole report at once.
                  * createList / setParagraphNumbering write w:numPr, so Word numbers and
                    renumbers the list itself. "• ", "1." or "1.1 " typed into the text stay text,
                    are counted as content by every check and can never be renumbered.
                  * do NOT fake a heading with setRunBold / setRunFontSize / setRunFontColor: it
                    looks right on screen, breaks the outline and is invisible in a TOC.
                  * the keys are the ones the file carries: "Heading 1", "Heading1", "heading 1".
                    A localized label (Word shows "Überschrift 1") is NOT a key - OOXML stores the
                    English built-in name in every language; only the UI translates it.
                The read side of both: getParagraphs(doc, {props:true}) reports style, styleName,
                outlineLvl, numId, ilvl and numFmt - nested under props (p.props.style, not
                p.style; a missing key reads as undefined, see RETURN SHAPES).

                --- Document operations ---
                docx.openFile(path)          - Open .docx file, returns docHandle
                docx.createDocument()        - Create a new empty document, returns docHandle
                docx.save(docHandle, path)   - Save document to file
                docx.close(docHandle)        - Close a document
                docx.setPageSetup(doc, opts)    - page size and margins of the body section, CREATING
                                                  it when absent: a document from createDocument()
                                                  has no w:sectPr at all, so the paper format is
                                                  whatever the opening program defaults to (Letter
                                                  instead of A4 - docs/js/docx.md §9.1). cm lengths,
                                                  partial update, opts: {pageWidthCm, pageHeightCm,
                                                  marginTopCm, marginBottomCm, marginLeftCm,
                                                  marginRightCm, headerCm, footerCm, gutterCm,
                                                  orientation: portrait|landscape} -> the section in
                                                  the getDocumentInfo().sections shape
                docx.setDocumentMeta(doc, opts) - core properties {title, author, subject, keywords,
                                                  comments} (German UI: Zusammenfassung /
                                                  Kommentar), partial update -> the five keys as
                                                  they stand now. Otherwise a new document ships
                                                  author Apache POI and an empty title.

                --- Reading / inspection ---
                (-> is the top-level shape: every reader returns ONE object, never a bare array,
                  and the list sits under a named key. These lines were generated from a real
                  fixture run, not typed by hand - a key that is not there reads as undefined.
                  getDocumentInfo   -> {document, bodyElementCount, paragraphCount, tableCount, sdtCount, sectionCount, commentCount, commentsPartPresent, sections, stylesPresent, styleCount, numberingPresent, evenAndOddHeaders, core}
                                      sections:[{type, orientation, orientationInferred, page, margins, headerTypes, footerTypes, titlePg}]
                  getBodyElements   -> {document, count, elements}
                                      elements:[{pos, type, h, text, style}]
                  getParagraphs     -> {document, paragraphs}
                                      paragraphs:[{h, text, runs, props}]
                  getRuns           -> {paragraph, runs}
                                      runs:[{h, text}]
                  getShapes         -> {document, count, placements, scope}
                  getTables         -> {document, count, tables}
                                      tables:[{index, h, rowCount, colCount, colCountMax, alignment,
                                      widthCm, widthPct, widthType, layout, borders, rowHeights,
                                      repeatHeaderRows, cantSplitRows, gridCols, gridColCm, style,
                                      rows, cellBorders, cells}]
                                      cells:[{text, colSpan, merged, widthCm, widthPct, widthType,
                                      valign, borders, align, h?, runs?, shading?, vMerge?}]
                  getTableProps     -> {rowCount, alignment, widthCm, widthPct, widthType, layout,
                                      borders, rowHeights, repeatHeaderRows, cantSplitRows,
                                      gridCols, gridColCm}
                  getStylesInfo     -> {document, present, count, styles}
                                      styles:[{styleId, name, type, basedOn, outlineLvl, fontSizePt,
                                               beforePt, afterPt, line, lineRule}]
                  getHeadersFooters -> {document, count, headersFooters, evenAndOddHeaders}
                                      headersFooters:[{kind, type, part, text, fields, paragraphCount}]

                docx.getDocumentInfo(doc)    - What is in here: counts, sections (page,
                                               margins in cm, header/footer refs), core props
                docx.getBodyElements(doc)    - True body flow: [{pos, type:
                                               "paragraph"|"table"|"sdt", h?, text, rowCount?}]
                                               (getParagraphs() alone loses tables and SDT)
                docx.getParagraphs(doc)      - List paragraphs [{h, text, runs:[{h, text}]}]
                docx.getParagraphs(doc, {props:true}) - the same plus style, alignment,
                                               indents (cm), spacing (pt), numId/ilvl/numFmt,
                                               pageBreak per paragraph
                docx.getParagraphProps(par)  - One paragraph in detail (same keys, plus
                                               styleName, outlineLvl, numIdSource, breaks,
                                               fields, hyperlinks, drawings, vmlShapes, commentIds)

                docx.getRuns(par)            - Run handles of a paragraph (the run created
                                               by createParagraph is only reachable here)
                docx.getRunProps(run)        - {text, bold, italic, fontSizePt, fontName,
                                               color, underline, shading, style, breaks}
                docx.getFields(par)          - Fields of a paragraph, both spellings:
                                               [{instr, cached}] (w:fldChar AND w:fldSimple)
                docx.getStylesInfo(doc)      - [{styleId, name, type, basedOn, outlineLvl,
                                               fontSizePt, beforePt, afterPt, line, lineRule}]
                                               - id and name differ per author; the spacing is the
                                               one the style carries (not a paragraph value)
                docx.getNumberingInfo(doc)   - [{numId, abstractId, levels:[{ilvl, numFmt,
                                               lvlText}]}] - ids are taken in foreign files
                docx.getHeadersFooters(doc)  - [{kind, type, part, text, fields:[...]}] for
                                               default/first/even; parts nobody references
                                               are listed with type "unreferenced". Section
                                               margins matter: header 0 cm hides a header.
                docx.getPictures(doc)        - [{fileName, extension, bytes, widthPx,
                                               heightPx}] + inlinePlacements /
                                               anchorPlacements / vmlShapes (counts)
                docx.getShapes(doc)          - Every drawing of the body paragraphs:
                                               [{paragraphPos, paragraphText,
                                               mode: "inline"|"anchor", extentCm:{width,height},
                                               id, name, graphicUri, leftCm?, topCm?,
                                               shapes:[{kind:"shape"|"group", prst, id, name,
                                               leftCm, topCm, widthCm, heightCm, rotationDeg,
                                               flipH, flipV, fillColor, lineColor, lineWidthPt,
                                               lineDash, text?, shapes:[…]}]}]
                                               (walked with an XmlCursor, so shapes hidden in
                                               LibreOffice's mc:AlternateContent are found too.
                                               One placement of createDrawing reads back as ONE
                                               group - the canvas - with the shapes inside it)
                docx.getComments(doc)        - Word comments (w:comment): {count, comments:[{id, author,
                                                 initials, date, text, paragraphPos, anchorScopes:[...]}],
                                                 anchorsWithoutComment:[id], scopesNotScanned:[...]}. Anchors
                                                 are looked for in body paragraphs, table cells (nested tables
                                                 too) and header/footer parts; footnotes, endnotes and shape
                                                 text are NOT scanned and say so in scopesNotScanned. Nothing
                                                 is dropped quietly: a body without anchor and an anchor
                                                 without body are both named.
                docx.removeComment(doc, id)  - deletes the comment AND its markup in every scanned area
                                                 (w:commentRangeStart / ...End / the commentReference run, and
                                                 the run the reference left empty): {removedId, removedFromPart,
                                                 anchorScopes, markupElementsRemoved, scopesCleaned, remaining,
                                                 anchorsWithoutComment}. id is the w:id string. Writing new
                                                 comments is still open (docs §9.7)
                docx.getHyperlinks(doc)      - [{paragraphText, text, anchor?, url?}]
                docx.getTables(doc)          - List tables [{index, h, rowCount, colCount,
                                               colCountMax, alignment, widthCm, widthPct,
                                               widthType, layout, borders, rowHeights,
                                               repeatHeaderRows, cantSplitRows, gridCols,
                                               gridColCm, style, rows, cellBorders,
                                               cells:[[text,colSpan,vMerge,merged,shading,
                                               widthCm,widthPct,widthType,valign,borders,align]]}]
                                               (merged cells are reported, not silently short;
                                               cell handles come from getCellProps)
                docx.getDocumentText(doc)    - Body paragraph text only: NO table cells, NO
                                               table of contents, NO list numbers
                docx.getDocumentText(doc, {tables:true, sdt:true}) - include those as well
                docx.getParagraphText(para)  - Text of a paragraph

                --- Writing (paragraphs / runs) ---
                docx.createParagraph(doc,t)  - Append a paragraph with text, returns paragraphHandle
                docx.createParagraph(doc, t, {style})
                                             - the same plus a paragraph style in one call, e.g.
                                               {style: "Heading 1"} - the shortcut for the pair
                                               createParagraph + setParagraphStyle (the style is
                                               resolved BEFORE the paragraph is created)
                docx.addRun(paraHandle, t)   - Append a run to a paragraph, returns runHandle
                (the run setters below are for emphasis inside a paragraph - NOT for building a
                 heading; see WRITING A REPORT at the top)
                docx.setRunText(run, t)      - Set run text
                docx.setRunBold(run, b)      - Set bold (true/false)
                docx.setRunItalic(run, i)    - Set italic (true/false)
                docx.setRunFontSize(run, s)  - Font size in points, 1.0-4000.0, half
                                               steps kept (9.5 is valid, written as w:sz 19)
                docx.setRunFontName(run, fn) - Set font name (e.g. "Arial")
                docx.setRunFontColor(run, c) - Set font color (hex e.g. "FF0000")

                --- Writing (tables) ---
                docx.createTable(doc, rows, cols, opts) -> tableHandle "t-n"
                       opts: {style, borders: "single"|"double"|"none" (default single),
                              widths: ["4.5cm"|"25%"|"auto", ...], header: ["Nr","Modul",...],
                              align: ["left"|"center"|"right"|"both", ...]}
                       widths/align must have exactly as many entries as columns; borders are
                       set per cell so a document without a styles part still shows a grid.
                docx.setCellText(doc, tabRef, r, c, text, opts)
                       tabRef = table index (0,1,...) or "t-n" handle
                       opts: {bold, italic, fontSizePt, fontName, color, align,
                              valign: "top"|"center"|"bottom", shading: "D9E2F3"}
                       Replaces the cell content with one paragraph.
                docx.getCellProps(doc, tabRef, r, c) -> {h, text, colSpan, vMerge, merged,
                       shading, widthCm, widthPct, widthType, valign, borders, align,
                       runs:[{h,text,bold,fontSizePt,...}]}
                       (widthCm/valign/borders are the read side of the setters below; a value
                       the file does not carry is null, never 0)
                docx.addRow(doc, tabRef, arr)   - Append a row. Formatting is cloned from the
                       first row WITHOUT merged cells; gridSpan/vMerge/hMerge/shd are never
                       copied and too many texts is an error (was: silent truncation).
                docx.removeRow(doc, tabIdx, r)  - Remove a row from a table
                docx.setRowFontColor(doc,ti,r,hex)- Set font color of all runs in a table row
                docx.setCellFontColor(doc,ti,r,c,hex)- Set font color of a single cell

                --- Writing (table fine-tuning: grid, rules, merges) ---
                Every call of this block answers with the table properties (the getTableProps
                shape), so the written value can be read back without reopening the file.
                tabRef is the table index (0,1,...) or the "t-n" handle, everywhere here.
                Lengths are cm, border widths pt (written as eighth-points), colours 6 hex digits.
                docx.getTableProps(doc, tabRef)  - alignment, width, layout, borders, rowHeights,
                       repeatHeaderRows, cantSplitRows, gridCols, gridColCm of one table
                docx.setTableAlignment(doc, tabRef, a)  - "left"|"start"|"center"|"right"|"end";
                       "none" removes the own value and lets the table style decide (w:tblPr/w:jc)
                docx.setTableWidth(doc, tabRef, spec)   - "16cm" | "100%" | "auto" (w:tblW; a
                       percentage is stored as fiftieths of a percent, 100% -> w:w="5000")
                docx.setTableLayout(doc, tabRef, l)     - "fixed" keeps the written widths,
                       "autofit" lets the viewer recompute them - widths are IGNORED with
                       autofit, so a millimetre grid needs "fixed" next to its widths
                docx.setTableBorders(doc, tabRef, {top|left|bottom|right|insideH|insideV:
                       "single" | {style, widthPt?, spacePt?, color?}})
                       One edge per key, unknown keys are an error. style: none|single|thick|
                       double|dotted|dashed|dotDash|dotDotDash|triple|wave|inset|outset, widthPt
                       0.125..19.75 (default 0.5, and 0 for "none"), spacePt 0..31 (default 0).
                       The object describes THAT edge completely - values it does not name go back
                       to their default, while edges it does not name keep their old border.
                       Cell borders win over these, so use createTable's {borders:"none"} to keep
                       cells silent.
                docx.setCellBorders(doc, tabRef, r, c, {top|left|bottom|right: …})
                       Same values, only the four outer edges (a cell has no inside edge)
                docx.setRowHeight(doc, tabRef, r, {heightCm: 0.3, rule: "exact"|"atLeast"|"auto"})
                       "exact" CLIPS the content to that height - text taller than the row is
                       cut off, that is what makes a 3 mm note line a 3 mm note line
                docx.setRowCantSplit(doc, tabRef, r, true) - keep the row together over pages
                docx.setRepeatHeaderRows(doc, tabRef, n)   - repeat the first n rows on every
                       page (w:tblHeader); 0 switches it off. A row is repeated only when every
                       row before it is repeated, which is why this takes a count, not a row
                docx.setCellWidth(doc, tabRef, r, c, "4.5cm"|"25%"|"auto")
                       w:tcW only - the column grid (w:tblGrid) keeps its own values, that is
                       what createTable's widths option writes as well
                docx.setCellShading(doc, tabRef, r, c, "D9E2F3")
                docx.setCellValign(doc, tabRef, r, c, "top"|"center"|"bottom"|"both")
                docx.mergeCells(doc, tabRef, fromRow, fromCol, toRow, toCol)
                       -> {merged, from, to, colSpan, rowSpan, cellsRemoved}
                       w:gridSpan across, w:vMerge restart/continue down (Word's spelling, not
                       the legacy w:hMerge). An error when a covered cell still holds text (the
                       merge would hide it) or when the area touches an already merged row -
                       move the text with setCellText first.

                --- Writing (paragraph formatting) ---
                docx.setParagraphStyle(par, style) - style id OR display name ("Heading1",
                       "Heading 1", "heading 2"); resolution per docs/js/docx.md D4.
                       The keys are what the FILE carries: OOXML stores the English built-in
                       name in every language, so a localized label (Word shows "Überschrift 1")
                       is not a key. Localized names of LibreOffice's own styles do resolve
                       (umlauts are folded: "berschrift" = "Überschrift").
                       Unknown style -> error listing the styles of this document
                       (and docx.listStyleKeys(doc)). A style that does not exist is never
                       silently ignored.
                docx.setParagraphAlignment(par, a) - "left"|"right"|"center"|"both"
                docx.setParagraphIndent(par, {leftCm, rightCm, firstLineCm, hangingCm})
                docx.setParagraphSpacing(par, {beforePt, afterPt, line, lineRule})
                       line is a factor with lineRule "auto" (1.0 = single), otherwise points
                docx.listStyleKeys(doc)        - Which style names would resolve (D4), i.e.
                       [{styleId, name, canonical}]. On a document without styles.xml it lists
                       the styles that would be CREATED on the first style write, each with
                       pending: true - an empty list would read as "no styles available".
                docx.ensureStyles(doc)         - Build the styles part of a new document
                       (Normal, Heading1-3 with outlineLvl, Title, Subtitle, ListParagraph,
                       Caption, TableGrid). Existing styles are never overwritten.
                       setParagraphStyle calls it automatically when styles.xml is missing.
                       The paragraph styles carry their VERTICAL DISTANCE with them: Heading1
                       12/6 pt, Heading2 10/6, Heading3 7/6, Title 0/6, Subtitle 0/12,
                       Caption 6/6, Normal line 1.15 and 7 pt after. A document from
                       createDocument() has no w:docDefaults and no Normal spacing, so a style
                       without w:spacing puts every heading flush on the paragraph above - the
                       distance belongs to the style, not to the paragraph.
                       Table cells are the exception: setCellText writes 0 before/after and a
                       single line, so a 3 mm row stays 3 mm (otherwise every row would grow by
                       the body gap). Cell texts also need no Body/List style of their own.
                docx.ensureNumbering(doc)      - {lists: {bullet: {numId, abstractId, reused},
                       decimal: {...}, multilevel: {...}}} - reuses a fitting definition of a
                       foreign document, otherwise allocates the first FREE numId (D3: Ribbeck
                       occupies 1-3, LibreOffice_Fixture1 occupies 1-5)
                docx.setParagraphNumbering(par, {type, level}) -> {numId, ilvl, type, abstractId, reused}
                       type: "bullet"|"decimal"|"multilevel", level 0..8; returns the ids it
                       used, so a list can be found again after reopening
                docx.createList(doc, items, {type, level, style}) -> {numId, ilvl, type,
                       abstractId, reused, style, count, paragraphs}
                       One paragraph per entry, all with the SAME list definition - the one-call
                       form of setParagraphNumbering for a whole list. items: array of strings;
                       type: "bullet" (default)|"decimal"|"multilevel"; style: optional style
                       for every item (e.g. "ListParagraph"). Nothing is numbered by hand.
                docx.removeParagraphNumbering(par) - writes w:numId 0 (LibreOffice's form),
                       which also switches off a numbering that comes from the style

                --- Writing (drawings: vector sketches) ---
                docx.createDrawing(par, {widthCm, heightCm, name?}) -> "dwg-n"
                       Opens an inline drawing (wp:inline, flows with the text) in a new run of
                       the paragraph. Its content is one wpg:wgp group, because a w:drawing
                       holds exactly one element and overlapping circles need one canvas.
                docx.addShape(target, {shape, widthCm, heightCm, leftCm?, topCm?, fillColor?,
                       fill: "none"?, lineColor?, lineWidthPt?, lineDash?, rotationDeg?,
                       flipH?, flipV?}) -> "shp-n"
                       Ein Form hat bewusst kein name-Option: wps:cNvSpPr ist der Typ für
                       txBox/spLocks, das Datei-Format sieht dort kein id/name vor. Namen tragen
                       das Placement (createDrawing) und Gruppen (addShapeGroup).
                       target is the drawing handle "dwg-n" or a group handle "shp-n".
                       shape is an OOXML preset (ellipse, rect, roundRect, line, triangle,
                       rightTriangle, diamond, parallelogram, trapezoid, pentagon, hexagon,
                       octagon, star4, star5, heart, smileyFace, pie, blockArc, arc, donut,
                       plus, minus, leftArrow, rightArrow, upArrow, downArrow, leftRightArrow,
                       cloud) - note "ellipse", not the pptx name "OVAL".
                       All lengths in cm, line width in pt, rotation in degrees.
                       widthCm/heightCm must be above 0 - the one exception is shape "line",
                       where heightCm 0 draws the horizontal line (note staff, separator) and
                       widthCm 0 the vertical one; both 0 would be a dot and stays an error.
                       createDrawing and addShapeGroup keep requiring > 0: a canvas without an
                       extent is not a thin sketch, it is nothing.
                docx.addShapeGroup(target, {widthCm, heightCm, leftCm?, topCm?, name?}) -> "shp-n"
                       A nested coordinate system: add shapes to it in its own centimetres.
                docx.createShapes(par, {widthCm, heightCm, name?}, [ {..}, {..} ]) -> "dwg-n"
                       The whole sketch in one call; the array holds addShape options.
                docx.setShapeFill(shp, "FFC7CE"|"none")
                docx.setShapeLine(shp, {color?, widthPt?, dash?} or {none: true})
                       dash: solid, dot, dash, lgDash, dashDot, sysDot, sysDash
                docx.removeShape(shp)        - Removes a shape or a group with its content
                Formentext (wps:txbx) wird gelesen, aber nicht geschrieben: die Reihenfolge ist
                inzwischen aus dem Typsystem belegt (txbx vor bodyPr), doch kein Fixture-Fall
                deckt den Inhalt (w:txbxContent) ab - nachtraglich, wenn eine Referenzdatei da ist.

                Typical workflow (find-then-edit):
                1. var info = docx.getDocumentInfo(doc);          // what am I looking at?
                2. var paras = docx.getParagraphs(doc, {props:true});
                3. var ph = paras.paragraphs[2].h;
                4. docx.addRun(ph, "Neu");                        // or edit an existing run
                5. docx.save(doc, "out.docx");

                Typical workflow (write a new document):
                1. var lk = docx.listStyleKeys(doc);              // what may I use? (pending: true
                                                                  // on a fresh document)
                2. docx.createParagraph(doc, "Titel", {style: "Title"});
                3. docx.createParagraph(doc, "1  Befund", {style: "Heading 1"});
                4. docx.createList(doc, ["a", "b"], {type: "bullet"});
                5. docx.save(doc, "bericht.docx");
                   // check: getParagraphs(doc,{props:true}) -> props.style, props.outlineLvl,
                   //        props.numId, props.numFmt

                Not yet available (planned, see docs/js/docx.md): headers/footers and their
                margins (setPageSetup can already write pgMar), section breaks and page breaks,
                insertParagraph/insertRow, pictures, shape text, floating drawings
                (wp:anchor with wrap - only wp:inline is written so far), TOC, md2docx.
                Note: setParagraphStyle creates the styles part on demand, so a brand-new
                document can already use Heading1/Heading2 (outline levels included).
                """ + PoiJsArgs.DOCX.helpNotes();
    }

    // ========================================================================
    // Drawings: vector sketches inside a paragraph (docs/js/docx.md §1.4)
    // ========================================================================
    //
    // wps:wsp and wpg:wgp have NO compiled schema type - not in poi-ooxml-lite and not in
    // poi-ooxml-full either (measured 2026-10-15: both JARs contain 0 classes for the
    // http://schemas.microsoft.com/office/word/2010/wordprocessing{Shape,Group} namespaces;
    // the similarly named CTWordprocessingShape of the full JAR belongs to dml-wordprocessing-
    // Drawing.xsd). The a:graphicData element is an xsd:any, so the elements are written as
    // raw XML through an XmlCursor - the same route POI itself takes for charts. The model
    // below keeps every shape in cm so the XML is regenerated from one source of truth and
    // getShapes() can report what was written.

    /** One node of a drawing model: a shape or a (nested) group, lengths in cm. */
    private static final class ShapeNode {
        private String handle;
        private Drawing owner;
        private ShapeNode parent;
        private boolean group;
        private long id;
        private String name;
        private String prst;                  // a:prstGeom/@prst, shapes only
        private double leftCm;
        private double topCm;
        private double widthCm;
        private double heightCm;
        private Double rotationDeg;
        private Boolean flipH;
        private Boolean flipV;
        private String fillColor;             // null = leave to theme, "none" = a:noFill
        private String lineColor;             // null = no line at all
        private Double lineWidthPt;
        private String lineDash;
        private final List<ShapeNode> children = new ArrayList<>();   // groups only
    }

    /** A drawing: the run that carries it, plus the canvas model behind it. */
    private static final class Drawing {
        private String handle;
        private String paragraphHandle;
        private XWPFRun run;
        private double widthCm;
        private double heightCm;
        private long id;
        private String name;
        private ShapeNode root;                                  // the outermost wpg:wgp
        private final List<ShapeNode> nodes = new ArrayList<>();  // every node, for handles
    }

    /**
     * Opens an inline drawing (a vector canvas that flows with the text) in the paragraph.
     * <p>
     * The drawing is one {@code w:drawing}/{@code wp:inline} inside a new run of the
     * paragraph, and its content is one {@code wpg:wgp} group: shapes of one sketch overlap
     * inside that group, while separate placements inside one paragraph would be laid out
     * next to each other. Shapes are added with {@link #addShape(String, Map)}.
     * </p>
     * @param paragraphHandle paragraph handle ("p-n")
     * @param options         {@code widthCm} and {@code heightCm} (required), {@code name?}
     * @return drawing handle "dwg-n"
     */
    public String createDrawing(String paragraphHandle, Map<String, Object> options) {
        String fn = "createDrawing";
        XWPFParagraph paragraph = requireParagraph(paragraphHandle);
        String docHandle = paragraphDoc.get(paragraphHandle);
        if (docHandle == null) {
            throw new PoiUserRuntimeException(fn + ": paragraph " + paragraphHandle
                    + " does not belong to a known document");
        }
        Map<String, Object> opts = options == null ? Map.of() : options;
        requireKnownOptions(fn, opts, "widthCm", "heightCm", "name");
        double widthCm = requireNumber(fn, opts, "widthCm", 0.01, MAX_DRAWING_CM);
        double heightCm = requireNumber(fn, opts, "heightCm", 0.01, MAX_DRAWING_CM);
        String name = optString(fn, opts, "name", null);

        // The run stays empty until renderDrawing() fills it - a drawing is always written
        // from the model, never patched (docs/js/docx.md §1.4)
        XWPFRun run = paragraph.createRun();

        Drawing drawing = new Drawing();
        drawing.handle = generateHandle("dwg");
        drawing.paragraphHandle = paragraphHandle;
        drawing.run = run;
        drawing.widthCm = widthCm;
        drawing.heightCm = heightCm;
        drawing.id = nextShapeId(docHandle);
        drawing.name = name == null ? "Skizze " + drawing.id : name;

        drawing.root = new ShapeNode();
        drawing.root.group = true;
        drawing.root.owner = drawing;
        drawing.root.id = drawing.id;
        drawing.root.name = drawing.name;
        drawing.root.widthCm = widthCm;
        drawing.root.heightCm = heightCm;

        drawings.put(drawing.handle, drawing);
        drawingDoc.put(drawing.handle, docHandle);
        renderDrawing(drawing);
        LOG.info("Created drawing {} ({} x {} cm) in {}", drawing.handle, widthCm, heightCm,
                paragraphHandle);
        return drawing.handle;
    }

    /**
     * Adds one shape to a drawing or to a nested group.
     * @param targetHandle drawing handle "dwg-n" or the handle of a group ("shp-n")
     * @param options      {@code shape} (a {@link #SHAPE_GEOMETRIES} value, default "rect"),
     *                     {@code widthCm}/{@code heightCm} (required), {@code leftCm}/{@code topCm}
     *                     (default 0), {@code rotationDeg}, {@code flipH}/{@code flipV},
     *                     {@code fillColor} (hex) or {@code fill: "none"}, {@code lineColor},
     *                     {@code lineWidthPt}, {@code lineDash}. No {@code name}: the file has no
     *                     slot for a shape's identity (docs/js/docx.md §1.4)
     * @return shape handle "shp-n"
     */
    public String addShape(String targetHandle, Map<String, Object> options) {
        String fn = "addShape";
        Drawing drawing = requireDrawingOwner(targetHandle);
        ShapeNode parent = requireGroup(fn, targetHandle);
        ShapeNode node = shapeFromOptions(fn, drawing, parent,
                options == null ? Map.of() : options);
        renderDrawing(drawing);
        return node.handle;
    }

    /**
     * Adds a nested group: shapes added to it share its coordinate system, so a whole part
     * of a sketch can be moved by changing one {@code leftCm}/{@code topCm}.
     * @return group handle "shp-n" (use it as the target of {@link #addShape})
     */
    public String addShapeGroup(String targetHandle, Map<String, Object> options) {
        String fn = "addShapeGroup";
        Drawing drawing = requireDrawingOwner(targetHandle);
        ShapeNode parent = requireGroup(fn, targetHandle);
        Map<String, Object> opts = options == null ? Map.of() : options;
        requireKnownOptions(fn, opts, "leftCm", "topCm", "widthCm", "heightCm", "name");
        ShapeNode node = new ShapeNode();
        node.group = true;
        node.handle = generateHandle("shp");
        node.owner = drawing;
        node.parent = parent;
        node.leftCm = optNumber(fn, opts, "leftCm", -MAX_OFFSET_CM, MAX_OFFSET_CM, 0.0);
        node.topCm = optNumber(fn, opts, "topCm", -MAX_OFFSET_CM, MAX_OFFSET_CM, 0.0);
        node.widthCm = requireNumber(fn, opts, "widthCm", 0.01, MAX_DRAWING_CM);
        node.heightCm = requireNumber(fn, opts, "heightCm", 0.01, MAX_DRAWING_CM);
        node.id = nextShapeId(drawingDoc.get(drawing.handle));
        node.name = optString(fn, opts, "name", "Gruppe " + node.id);
        attach(drawing, parent, node);
        renderDrawing(drawing);
        return node.handle;
    }

    /**
     * Convenience builder: opens a drawing and fills it with shapes in one call.
     * @param paragraphHandle paragraph handle "p-n"
     * @param options         {@code widthCm}/{@code heightCm} (required), {@code name?}
     * @param shapeOptions    one options object per shape, same keys as {@link #addShape}
     * @return drawing handle "dwg-n"
     */
    public String createShapes(String paragraphHandle, Map<String, Object> options,
                              List<Map<String, Object>> shapeOptions) {
        String fn = "createShapes";
        String handle = createDrawing(paragraphHandle, options);
        Drawing drawing = drawings.get(handle);
        if (shapeOptions != null) {
            for (int i = 0; i < shapeOptions.size(); i++) {
                Map<String, Object> entry = shapeOptions.get(i);
                if (entry == null) {
                    throw new PoiUserRuntimeException(fn + ": shapes[" + i + "] is not an object");
                }
                shapeFromOptions(fn, drawing, drawing.root, entry);
            }
        }
        renderDrawing(drawing);
        return handle;
    }

    /** Sets the fill of a shape: a hex colour or "none" ({@code a:noFill}). */
    public void setShapeFill(String shapeHandle, String color) {
        String fn = "setShapeFill";
        ShapeNode node = requirePlainShape(fn, shapeHandle);
        node.fillColor = "none".equalsIgnoreCase(nullToEmpty(color))
                ? "none" : requireHex(fn, "color", color);
        renderDrawing(node.owner);
    }

    /**
     * Sets the outline of a shape.
     * @param options {@code color} (hex), {@code widthPt} (0-500), {@code dash}
     *                (a {@link #LINE_DASHES} value) or {@code none: true} to drop the line
     */
    public void setShapeLine(String shapeHandle, Map<String, Object> options) {
        String fn = "setShapeLine";
        ShapeNode node = requirePlainShape(fn, shapeHandle);
        Map<String, Object> opts = options == null ? Map.of() : options;
        requireKnownOptions(fn, opts, "color", "widthPt", "dash", "none");
        if (Boolean.TRUE.equals(optBoolean(fn, opts, "none", Boolean.FALSE))) {
            node.lineColor = null;
            node.lineWidthPt = null;
            node.lineDash = null;
        } else {
            String color = optString(fn, opts, "color", node.lineColor);
            if (color != null) {
                node.lineColor = requireHex(fn, "color", color);
            }
            node.lineWidthPt = optNumber(fn, opts, "widthPt", 0.0, MAX_LINE_WIDTH_PT,
                    node.lineWidthPt);
            String dash = optString(fn, opts, "dash", node.lineDash);
            if (dash != null) {
                node.lineDash = parseDash(fn, dash);
            }
        }
        renderDrawing(node.owner);
    }

    /** Removes a shape or a group (with everything inside it) from its drawing. */
    public void removeShape(String shapeHandle) {
        String fn = "removeShape";
        ShapeNode node = requireShape(fn, shapeHandle);
        ShapeNode parent = node.parent;
        if (parent == null) {
            throw new PoiUserRuntimeException(fn + ": " + shapeHandle + " is the canvas itself "
                    + "and cannot be removed (remove the drawing by deleting its paragraph)");
        }
        List<ShapeNode> gone = new ArrayList<>();
        collectNodes(node, gone);
        parent.children.remove(node);
        node.owner.nodes.removeAll(gone);
        shapes.keySet().removeAll(handlesOf(gone));
        renderDrawing(node.owner);
    }

    /**
     * Reads every drawing of the body paragraphs: placement, extent and the shapes inside -
     * the counterpart of the setters above, and the reason {@code docx.getPictures()} could
     * only counts shapes before (docs/js/docx.md §1.4, "Form, nicht lesbar").
     * <p>
     * Walked with an {@link XmlCursor} over the paragraph XML, so a drawing hidden inside
     * {@code mc:AlternateContent}/{@code mc:Choice} (LibreOffice) is found as well. Lengths
     * come back in cm, {@code prst} uses the same vocabulary as the {@code shape} option.
     * A drawing made by {@link #createDrawing} holds one {@code wpg:wgp} canvas, so its
     * {@code shapes} list contains that single group and the real shapes one level deeper.
     * Tables, headers and footers are not scanned.
     * </p>
     * @param docHandle document handle
     * @return JSON-compatible Map with key "placements"
     */
    public Map<String, Object> getShapes(String docHandle) {
        XWPFDocument doc = requireDocument(docHandle);
        List<Map<String, Object>> placements = new ArrayList<>();
        List<XWPFParagraph> bodyParagraphs = doc.getParagraphs();
        for (int i = 0; i < bodyParagraphs.size(); i++) {
            XWPFParagraph paragraph = bodyParagraphs.get(i);
            for (XmlNode drawingNode : drawingNodes(paragraph.getCTP())) {
                Map<String, Object> entry = placementOf(drawingNode);
                entry.put("paragraphPos", i);
                String text = paragraph.getText();
                entry.put("paragraphText", text == null || text.isEmpty() ? null : text);
                placements.add(entry);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", docHandle);
        result.put("count", placements.size());
        result.put("placements", placements);
        result.put("scope", "body paragraphs (tables, headers and footers are not scanned)");
        return result;
    }

    // ------------------------------------------------------------------------
    // Drawing model helpers
    // ------------------------------------------------------------------------

    /** Builds one shape node from an options object and attaches it (no rendering). */
    private ShapeNode shapeFromOptions(String fn, Drawing drawing, ShapeNode parent,
                                       Map<String, Object> opts) {
        requireKnownOptions(fn, opts, "shape", "leftCm", "topCm", "widthCm", "heightCm",
                "rotationDeg", "flipH", "flipV", "fillColor", "fill", "lineColor", "lineWidthPt",
                "lineDash");
        ShapeNode node = new ShapeNode();
        node.group = false;
        node.handle = generateHandle("shp");
        node.owner = drawing;
        node.parent = parent;
        node.prst = parseGeometry(fn, optString(fn, opts, "shape", "rect"));
        node.leftCm = optNumber(fn, opts, "leftCm", -MAX_OFFSET_CM, MAX_OFFSET_CM, 0.0);
        node.topCm = optNumber(fn, opts, "topCm", -MAX_OFFSET_CM, MAX_OFFSET_CM, 0.0);
        // A line is the one geometry whose box may collapse: prst="line" draws corner to
        // corner, so heightCm 0 is the horizontal line (note staff, separator) and widthCm 0
        // the vertical one - both valid OOXML (a:ext cx/cy 0), docs/js/docx.md §9.4. Areas keep
        // needing a real box, and a line with both sides 0 would be a dot, so that stays an error.
        boolean lineShape = "line".equalsIgnoreCase(node.prst);
        double minSideCm = lineShape ? 0.0 : 0.01;
        node.widthCm = requireNumber(fn, opts, "widthCm", minSideCm, MAX_DRAWING_CM);
        node.heightCm = requireNumber(fn, opts, "heightCm", minSideCm, MAX_DRAWING_CM);
        if (lineShape && node.widthCm <= 0.0 && node.heightCm <= 0.0) {
            throw new PoiUserRuntimeException(fn + ": a \"line\" needs widthCm or heightCm above 0"
                    + " - both were 0, and that is a dot, not a line. See docx.help().");
        }
        node.rotationDeg = optNumber(fn, opts, "rotationDeg", -MAX_ROTATION_DEG, MAX_ROTATION_DEG,
                null);
        node.flipH = optBoolean(fn, opts, "flipH", null);
        node.flipV = optBoolean(fn, opts, "flipV", null);
        String fill = optString(fn, opts, "fill", null);
        if (fill != null) {
            if (!"none".equalsIgnoreCase(fill)) {
                throw new PoiUserRuntimeException(fn + ": option 'fill' only knows \"none\" "
                        + "(a colour goes into 'fillColor'), but was: '" + fill + "'");
            }
            node.fillColor = "none";
        } else {
            String color = optString(fn, opts, "fillColor", null);
            if (color != null) {
                node.fillColor = requireHex(fn, "fillColor", color);
            }
        }
        String lineColor = optString(fn, opts, "lineColor", null);
        if (lineColor != null) {
            node.lineColor = requireHex(fn, "lineColor", lineColor);
        }
        node.lineWidthPt = optNumber(fn, opts, "lineWidthPt", 0.0, MAX_LINE_WIDTH_PT, null);
        String dash = optString(fn, opts, "lineDash", null);
        if (dash != null) {
            node.lineDash = parseDash(fn, dash);
        }
        node.id = nextShapeId(drawingDoc.get(drawing.handle));
        // no name on a shape: wps:cNvSpPr is the txBox/spLocks type, so the file has no slot
        // for it - see the table in docs/js/docx.md §1.4
        node.name = node.prst + " " + node.id;
        attach(drawing, parent, node);
        return node;
    }

    /** Registers a node in its parent, the drawing and the handle map. */
    private void attach(Drawing drawing, ShapeNode parent, ShapeNode node) {
        parent.children.add(node);
        drawing.nodes.add(node);
        shapes.put(node.handle, node);
    }

    private Drawing requireDrawingOwner(String handle) {
        Drawing drawing = drawings.get(handle);
        if (drawing != null) {
            return drawing;
        }
        ShapeNode node = shapes.get(handle);
        if (node != null) {
            return node.owner;
        }
        throw notFound("Drawing not found (invalid handle): " + handle
                + ". Drawing handles come from docx.createDrawing(...)/docx.createShapes(...),"
                + " group and shape handles from docx.addShape(...)/docx.addShapeGroup(...).");
    }

    /** The group a new child goes into: the canvas of a drawing, or a nested group. */
    private ShapeNode requireGroup(String fn, String handle) {
        Drawing drawing = drawings.get(handle);
        if (drawing != null) {
            return drawing.root;
        }
        ShapeNode node = shapes.get(handle);
        if (node == null) {
            throw new PoiUserRuntimeException(fn + ": unknown handle: " + handle
                    + " (expected a drawing handle \"dwg-n\" or a group handle \"shp-n\")");
        }
        if (!node.group) {
            throw new PoiUserRuntimeException(fn + ": " + handle + " is a shape and cannot hold"
                    + " children - pass the drawing handle or the handle of a group");
        }
        return node;
    }

    private ShapeNode requireShape(String fn, String handle) {
        ShapeNode node = shapes.get(handle);
        if (node == null) {
            throw new PoiUserRuntimeException(fn + ": unknown shape handle: " + handle);
        }
        return node;
    }

    /** Fill and line belong to a shape - a group only carries its own box. */
    private ShapeNode requirePlainShape(String fn, String handle) {
        ShapeNode node = requireShape(fn, handle);
        if (node.group) {
            throw new PoiUserRuntimeException(fn + ": " + handle + " is a group; fill, line and"
                    + " geometry belong to the shapes inside it");
        }
        return node;
    }

    private static void collectNodes(ShapeNode node, List<ShapeNode> into) {
        into.add(node);
        for (ShapeNode child : node.children) {
            collectNodes(child, into);
        }
    }

    private static List<String> handlesOf(List<ShapeNode> nodes) {
        List<String> handles = new ArrayList<>();
        for (ShapeNode node : nodes) {
            handles.add(node.handle);
        }
        return handles;
    }

    /**
     * Hands out the next unique drawing id of a document. Word repairs a file whose
     * {@code wp:docPr/@id} values collide, so the counter never reuses one - the first call
     * reads the highest id already present (a foreign document may already carry shapes).
     */
    private long nextShapeId(String docHandle) {
        XWPFDocument doc = requireDocument(docHandle);
        long high = shapeIdHighWater.computeIfAbsent(docHandle, key -> maxShapeId(doc));
        long next = high + 1;
        shapeIdHighWater.put(docHandle, next);
        return next;
    }

    /** Highest numeric {@code id} attribute anywhere in the document body (0 when none). */
    private static long maxShapeId(XWPFDocument doc) {
        long max = 0;
        XmlCursor cursor = doc.getDocument().newCursor();
        try {
            XmlCursor.TokenType token = cursor.toFirstContentToken();
            while (token != null && !token.isNone()) {
                if (token.isStart()) {
                    // unqualified attribute, so an empty namespace is what the schema declares
                    String id = cursor.getAttributeText(QNAME_ID);
                    if (id != null) {
                        try {
                            max = Math.max(max, Long.parseLong(id.trim()));
                        } catch (NumberFormatException ignored) {
                            // v:oval uses names like "shape_0"; only numeric ids compete here
                        }
                    }
                }
                token = cursor.toNextToken();
            }
        } finally {
            cursor.dispose();
        }
        return max;
    }

    // ------------------------------------------------------------------------
    // Writing the raw wpg/wps XML
    // ------------------------------------------------------------------------

    /**
     * Writes the {@code w:drawing} of a canvas from its model.
     * <p>
     * The drawing is rebuilt on every change instead of patched: neither {@code wpg} nor
     * {@code wps} has a compiled schema type in any POI schema JAR (docs/js/docx.md §1.4), so
     * there is nothing to patch with, and the one call that could replace content
     * ({@code XmlObject.set}) would take {@code wp:extent} and {@code wp:docPr} along with it.
     * The sequence is POI's own from {@code XWPFRun.addPicture}: graphic as parsed string,
     * then distances, docPr and extent - XmlBeans keeps the children in schema order.
     * </p>
     */
    private void renderDrawing(Drawing drawing) {
        CTR ctr = drawing.run.getCTR();
        for (int i = ctr.sizeOfDrawingArray() - 1; i >= 0; i--) {
            ctr.removeDrawing(i);
        }
        String xml = "<a:graphic xmlns:a=\"" + NS_A + "\">"
                + "<a:graphicData uri=\"" + NS_WPG + "\">"
                + "<wpg:wgp xmlns:wpg=\"" + NS_WPG + "\" xmlns:wps=\"" + NS_WPS
                + "\" xmlns:w=\"" + NS_W + "\">"
                + groupContent(drawing.root) + "</wpg:wgp>"
                + "</a:graphicData>"
                + "</a:graphic>";
        CTInline inline;
        try {
            org.w3c.dom.Document parsed = DocumentHelper.readDocument(
                    new InputSource(new StringReader(xml)));
            inline = ctr.addNewDrawing().addNewInline();
            inline.set(XmlToken.Factory.parse(parsed.getDocumentElement(),
                    POIXMLTypeLoader.DEFAULT_XML_OPTIONS));
        } catch (SAXException | IOException | XmlException e) {
            throw new PoiUserRuntimeException("renderDrawing: the generated drawing XML could not"
                    + " be parsed (internal error, please report): " + e.getMessage(), e);
        }
        inline.setDistT(0);
        inline.setDistB(0);
        inline.setDistL(0);
        inline.setDistR(0);
        CTNonVisualDrawingProps docPr = inline.addNewDocPr();
        docPr.setId(drawing.id);
        docPr.setName(drawing.name);
        CTPositiveSize2D extent = inline.addNewExtent();
        extent.setCx(emu(drawing.widthCm));
        extent.setCy(emu(drawing.heightCm));
    }

    /** {@code wpg:nvGpPr} + {@code wpg:grpSpPr} + children, as the schema orders them. */
    private static String groupContent(ShapeNode group) {
        StringBuilder xml = new StringBuilder();
        xml.append("<wpg:nvGpPr>")
                .append("<wpg:cNvPr id=\"").append(group.id)
                .append("\" name=\"").append(xmlEscape(group.name)).append("\"/>")
                .append("<wpg:cNvGrpSpPr/>")
                .append("</wpg:nvGpPr>");
        xml.append("<wpg:grpSpPr>").append(xfrm(group, true)).append("</wpg:grpSpPr>");
        for (ShapeNode child : group.children) {
            xml.append(child.group ? "<wpg:wgp>" + groupContent(child) + "</wpg:wgp>"
                    : shapeXml(child));
        }
        return xml.toString();
    }

    /**
     * One shape. Element order and content follow what LibreOffice writes and Word reads
     * (measured in LibreOffice_Fixture1.docx): {@code cNvSpPr, spPr, style, bodyPr}; the
     * {@code idx="0"} references in {@code wps:style} keep Word from overriding the explicit
     * fill and line with theme values.
     * <p>
     * {@code wps:cNvSpPr} is written <em>empty on purpose</em>. Two schemas disagree about it:
     * POI's compiled {@code CT_WordprocessingShape} (source {@code dml-wordprocessingDrawing.xsd})
     * offers a choice of {@code cNvPr | cNvSpPr | cNvCnPr} and types {@code cNvSpPr} as
     * {@code CT_NonVisualDrawingShapeProps} ({@code txBox}, {@code spLocks} - no id, no name),
     * while the Word shape flavour may carry identity there. Attributes would be wrong under the
     * first reading and optional under the second, so leaving it out is the only form that is
     * valid in both - and it is exactly what LibreOffice emits. Identity lives in
     * {@code wp:docPr} (the placement) and in {@code wpg:cNvPr} (the canvas), which are
     * undisputed in every reading; {@link #getShapes(String)} reports a {@code cNvPr} child or
     * {@code cNvSpPr} attributes, whichever a file actually uses.
     * </p>
     */
    private static String shapeXml(ShapeNode node) {
        StringBuilder xml = new StringBuilder();
        xml.append("<wps:wsp>")
                .append("<wps:cNvSpPr/>")
                .append("<wps:spPr>")
                .append(xfrm(node, false))
                .append("<a:prstGeom prst=\"").append(node.prst).append("\"><a:avLst/></a:prstGeom>");
        if ("none".equals(node.fillColor)) {
            xml.append("<a:noFill/>");
        } else if (node.fillColor != null) {
            xml.append("<a:solidFill><a:srgbClr val=\"").append(node.fillColor).append("\"/></a:solidFill>");
        }
        if (node.lineColor != null || node.lineWidthPt != null) {
            xml.append("<a:ln");
            if (node.lineWidthPt != null) {
                xml.append(" w=\"").append(Math.round(node.lineWidthPt * EMU_PER_PT)).append("\"");
            }
            xml.append(">");
            if (node.lineColor == null) {
                xml.append("<a:noFill/>");
            } else {
                xml.append("<a:solidFill><a:srgbClr val=\"").append(node.lineColor)
                        .append("\"/></a:solidFill>");
                if (node.lineDash != null && !"solid".equals(node.lineDash)) {
                    xml.append("<a:prstDash val=\"").append(node.lineDash).append("\"/>");
                }
            }
            xml.append("</a:ln>");
        }
        xml.append("</wps:spPr>")
                .append("<wps:style>")
                .append("<a:lnRef idx=\"0\"/><a:fillRef idx=\"0\"/>")
                .append("<a:effectRef idx=\"0\"/><a:fontRef idx=\"minor\"/>")
                .append("</wps:style>")
                .append("<wps:bodyPr/>")
                .append("</wps:wsp>");
        return xml.toString();
    }

    /** {@code a:xfrm} of a node; groups also get the child space (1:1 to the box). */
    private static String xfrm(ShapeNode node, boolean group) {
        StringBuilder xml = new StringBuilder("<a:xfrm");
        if (node.rotationDeg != null && Math.abs(node.rotationDeg) > 1e-9) {
            xml.append(" rot=\"").append(Math.round(node.rotationDeg * 60000)).append("\"");
        }
        if (Boolean.TRUE.equals(node.flipH)) {
            xml.append(" flipH=\"1\"");
        }
        if (Boolean.TRUE.equals(node.flipV)) {
            xml.append(" flipV=\"1\"");
        }
        xml.append("><a:off x=\"").append(emu(node.leftCm)).append("\" y=\"").append(emu(node.topCm))
                .append("\"/>");
        xml.append("<a:ext cx=\"").append(emu(node.widthCm)).append("\" cy=\"")
                .append(emu(node.heightCm)).append("\"/>");
        if (group) {
            // chOff/chExt equal to off/ext: the children keep centimetres 1:1
            xml.append("<a:chOff x=\"").append(emu(node.leftCm)).append("\" y=\"")
                    .append(emu(node.topCm)).append("\"/>");
            xml.append("<a:chExt cx=\"").append(emu(node.widthCm)).append("\" cy=\"")
                    .append(emu(node.heightCm)).append("\"/>");
        }
        return xml.append("</a:xfrm>").toString();
    }

    private static long emu(double cm) {
        return Math.round(cm * EMU_PER_CM);
    }

    private static String parseGeometry(String fn, String value) {
        String prst = value == null ? "" : value.trim();
        for (String known : SHAPE_GEOMETRIES) {
            if (known.equalsIgnoreCase(prst)) {
                return known;
            }
        }
        throw new PoiUserRuntimeException(fn + ": unknown shape '" + value + "' (known: "
                + String.join(", ", SHAPE_GEOMETRIES) + "). See docx.help().");
    }

    private static String parseDash(String fn, String value) {
        String dash = value == null ? "" : value.trim();
        for (String known : LINE_DASHES) {
            if (known.equalsIgnoreCase(dash)) {
                return known;
            }
        }
        throw new PoiUserRuntimeException(fn + ": unknown lineDash '" + value + "' (known: "
                + String.join(", ", LINE_DASHES) + ")");
    }

    private static Double requireNumber(String fn, Map<String, Object> options, String key,
                                        double min, double max) {
        Double value = optNumber(fn, options, key, min, max, null);
        if (value == null) {
            throw new PoiUserRuntimeException(fn + ": option '" + key + "' is required "
                    + "(a number between " + min + " and " + max + ", in cm). See docx.help().");
        }
        return value;
    }

    private static String xmlEscape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    // ------------------------------------------------------------------------
    // Reading drawings back (XmlCursor, so mc:AlternateContent is no obstacle)
    // ------------------------------------------------------------------------

    /** Namespace of {@code w:} - needed to recognise {@code w:drawing}. */
    private static final String NS_W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    /** The unqualified {@code id} attribute (XmlCursor has no index-based attribute access). */
    private static final QName QNAME_ID = new QName("id");

    /** A token-level snapshot of an element: attributes, children, text. */
    private static final class XmlNode {
        private final String ns;
        private final String name;
        private final Map<String, String> attrs = new LinkedHashMap<>();
        private final List<XmlNode> children = new ArrayList<>();
        private String text = "";

        private XmlNode(String ns, String name) {
            this.ns = ns;
            this.name = name;
        }

        private String attr(String key) {
            return attrs.get(key);
        }

        private XmlNode first(String localName) {
            for (XmlNode child : children) {
                if (child.name.equals(localName)) {
                    return child;
                }
            }
            return null;
        }

        private List<XmlNode> all(String localName) {
            List<XmlNode> found = new ArrayList<>();
            for (XmlNode child : children) {
                if (child.name.equals(localName)) {
                    found.add(child);
                }
            }
            return found;
        }

        /** Text of all descendant {@code a:t} elements (the text of a shape). */
        private String textOf(String localName) {
            StringBuilder sb = new StringBuilder();
            for (XmlNode child : children) {
                if (child.name.equals(localName)) {
                    sb.append(child.text);
                }
                sb.append(child.textOf(localName));
            }
            return sb.toString();
        }
    }

    /**
     * Collects every {@code w:drawing} subtree below the given element.
     * <p>
     * The depth counter is not decoration: {@code toNextToken()} walks straight past the END
     * token of the paragraph into its following siblings, so without it every paragraph reports
     * the drawings of all later paragraphs too (measured live: 91 "placements" instead of the 4
     * that are in LibreOffice_Fixture1.docx). Same trap as {@link #countDescendants}, see
     * docs/js/docx.md §1.3.
     * </p>
     */
    private static List<XmlNode> drawingNodes(XmlObject root) {
        List<XmlNode> found = new ArrayList<>();
        if (root == null) {
            return found;
        }
        XmlCursor cursor = root.newCursor();
        try {
            int depth = 0;
            XmlCursor.TokenType token = cursor.toFirstContentToken();
            while (token != null && !token.isNone()) {
                if (token.isStart()) {
                    depth++;
                    QName qname = cursor.getName();
                    if (qname != null && "drawing".equals(qname.getLocalPart())
                            && NS_W.equals(qname.getNamespaceURI())) {
                        found.add(readElement(cursor));
                        // readElement() consumed the subtree and stopped on its END token
                        depth--;
                    }
                } else if (token.isEnd()) {
                    if (depth == 0) {
                        break;                       // the paragraph itself is closed
                    }
                    depth--;
                }
                token = cursor.toNextToken();
            }
        } finally {
            cursor.dispose();
        }
        return found;
    }

    /**
     * Reads the element the cursor points at into an {@link XmlNode}. The cursor is left on
     * the END token of that element, which lets the caller simply continue with the next one.
     */
    private static XmlNode readElement(XmlCursor cursor) {
        QName qname = cursor.getName();
        XmlNode node = new XmlNode(qname == null ? "" : qname.getNamespaceURI(),
                qname == null ? "" : qname.getLocalPart());
        node.attrs.putAll(attributesOf(cursor));
        StringBuilder text = new StringBuilder();
        XmlCursor.TokenType token = cursor.toNextToken();
        while (token != null && !token.isNone()) {
            if (token.isEnd()) {
                break;
            }
            if (token.isStart()) {
                node.children.add(readElement(cursor));
            } else if (token.isText()) {
                text.append(cursor.getTextValue());
            }
            token = cursor.toNextToken();
        }
        node.text = text.toString().trim();
        return node;
    }

    /**
     * The attributes of the element the given cursor points at, by local name.
     * <p>
     * {@code XmlCursor} has no index-based attribute accessors (it does not inherit
     * {@code XMLStreamReader}): attributes are tokens of their own, walked with
     * {@code toFirstAttribute()}/{@code toNextAttribute()} - on a second cursor, so the caller
     * stays on the element's START token.
     * </p>
     */
    private static Map<String, String> attributesOf(XmlCursor atElement) {
        Map<String, String> attrs = new LinkedHashMap<>();
        XmlCursor cursor = atElement.newCursor();
        try {
            if (cursor.toFirstAttribute()) {
                do {
                    QName name = cursor.getName();
                    if (name != null) {
                        attrs.put(name.getLocalPart(), cursor.getTextValue());
                    }
                } while (cursor.toNextAttribute());
            }
        } finally {
            cursor.dispose();
        }
        return attrs;
    }

    /** One {@code w:drawing} as a placement entry of {@link #getShapes(String)}. */
    private static Map<String, Object> placementOf(XmlNode drawing) {
        Map<String, Object> entry = new LinkedHashMap<>();
        XmlNode box = drawing.first("inline");
        entry.put("mode", "inline");
        if (box == null) {
            box = drawing.first("anchor");
            entry.put("mode", box == null ? null : "anchor");
        }
        if (box == null) {
            entry.put("shapes", List.of());
            return entry;
        }
        XmlNode extent = box.first("extent");
        if (extent != null) {
            entry.put("extentCm", sizeOf(extent));
        }
        XmlNode docPr = box.first("docPr");
        if (docPr != null) {
            entry.put("id", longOrNull(docPr.attr("id")));
            entry.put("name", emptyToNull(docPr.attr("name")));
        }
        XmlNode positionH = box.first("positionH");
        XmlNode positionV = box.first("positionV");
        if (positionH != null) {
            entry.put("relativeFromH", emptyToNull(positionH.attr("relativeFrom")));
            entry.put("leftCm", cmOrNull(positionH.first("posOffset") == null ? null
                    : positionH.first("posOffset").text));
        }
        if (positionV != null) {
            entry.put("relativeFromV", emptyToNull(positionV.attr("relativeFrom")));
            entry.put("topCm", cmOrNull(positionV.first("posOffset") == null ? null
                    : positionV.first("posOffset").text));
        }
        XmlNode graphic = box.first("graphic");
        XmlNode data = graphic == null ? null : graphic.first("graphicData");
        List<Map<String, Object>> shapes = new ArrayList<>();
        if (data != null) {
            entry.put("graphicUri", emptyToNull(data.attr("uri")));
            for (XmlNode child : data.children) {
                if ("wgp".equals(child.name) || "wsp".equals(child.name)) {
                    shapes.add(shapeOf(child));
                } else if ("blipFill".equals(child.name) || "pic".equals(child.name)) {
                    Map<String, Object> picture = new LinkedHashMap<>();
                    picture.put("kind", "picture");
                    shapes.add(picture);
                }
            }
        }
        entry.put("shapes", shapes);
        return entry;
    }

    /** One {@code wpg:wgp} or {@code wps:wsp} (recursively for groups). */
    private static Map<String, Object> shapeOf(XmlNode node) {
        boolean group = "wgp".equals(node.name);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kind", group ? "group" : "shape");
        XmlNode nonVisual = group ? node.first("nvGpPr") : node.first("cNvPr");
        if (group && nonVisual == null) {
            // POI's compiled CT_WordprocessingGroup carries cNvPr/cNvGrpSpPr directly, Word's
            // wpg wraps them in nvGpPr - read either
            nonVisual = node;
        }
        if (!group && nonVisual == null) {
            // LibreOffice leaves cNvSpPr empty (it is the txBox/spLocks type) and puts no
            // identity on a standalone shape - tolerate both spellings when reading
            nonVisual = node.first("cNvSpPr");
        }
        if (nonVisual != null) {
            XmlNode identity = group ? (nonVisual == node ? node.first("cNvPr")
                    : nonVisual.first("cNvPr")) : nonVisual;
            if (identity == null) {
                identity = nonVisual;
            }
            if (identity.attr("id") != null || identity.attr("name") != null) {
                entry.put("id", longOrNull(identity.attr("id")));
                entry.put("name", emptyToNull(identity.attr("name")));
            }
        }
        XmlNode props = group ? node.first("grpSpPr") : node.first("spPr");
        XmlNode xfrm = props == null ? null : props.first("xfrm");
        if (xfrm != null) {
            XmlNode off = xfrm.first("off");
            if (off != null) {
                entry.put("leftCm", cmOrNull(off.attr("x")));
                entry.put("topCm", cmOrNull(off.attr("y")));
            }
            entry.putAll(sizeOf(xfrm.first("ext")));
            Long rot = longOrNull(xfrm.attr("rot"));
            if (rot != null) {
                entry.put("rotationDeg", round(rot / 60000.0));
            }
            if ("1".equals(xfrm.attr("flipH")) || "true".equals(xfrm.attr("flipH"))) {
                entry.put("flipH", Boolean.TRUE);
            }
            if ("1".equals(xfrm.attr("flipV")) || "true".equals(xfrm.attr("flipV"))) {
                entry.put("flipV", Boolean.TRUE);
            }
            if (group) {
                entry.put("childExtentCm", sizeOf(xfrm.first("chExt")));
            }
        }
        if (!group && props != null) {
            XmlNode geom = props.first("prstGeom");
            entry.put("prst", emptyToNull(geom == null ? null : geom.attr("prst")));
            entry.put("fillColor", colorOf(props));
            XmlNode line = props.first("ln");
            if (line != null) {
                entry.put("lineColor", colorOf(line));
                entry.put("lineWidthPt", roundOr(longOrNull(line.attr("w")), EMU_PER_PT));
                XmlNode dash = line.first("prstDash");
                entry.put("lineDash", emptyToNull(dash == null ? null : dash.attr("val")));
            }
        }
        String text = node.textOf("t");
        if (!text.isEmpty()) {
            entry.put("text", text);
        }
        if (group) {
            List<Map<String, Object>> children = new ArrayList<>();
            for (XmlNode child : node.children) {
                if ("wgp".equals(child.name) || "wsp".equals(child.name)) {
                    children.add(shapeOf(child));
                }
            }
            entry.put("shapes", children);
        }
        return entry;
    }

    /** {@code a:solidFill/a:srgbClr}, "none" for {@code a:noFill}, null when unset. */
    private static String colorOf(XmlNode owner) {
        if (owner.first("noFill") != null) {
            return "none";
        }
        XmlNode fill = owner.first("solidFill");
        XmlNode color = fill == null ? null : fill.first("srgbClr");
        return color == null ? null : emptyToNull(color.attr("val"));
    }

    private static Map<String, Object> sizeOf(XmlNode extent) {
        Map<String, Object> size = new LinkedHashMap<>();
        if (extent != null) {
            size.put("widthCm", cmOrNull(extent.attr("cx")));
            size.put("heightCm", cmOrNull(extent.attr("cy")));
        }
        return size;
    }

    private static Double cmOrNull(String emuValue) {
        Long emu = longOrNull(emuValue);
        return emu == null ? null : round(emu / EMU_PER_CM);
    }

    private static Double roundOr(Long value, double divisor) {
        return value == null ? null : round(value / divisor);
    }

    private static double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static Long longOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ========================================================================
    // Helper methods
    // ========================================================================

    private XWPFRun getRun(String runHandle) {
        XWPFRun run = runs.get(runHandle);
        if (run == null) {
            throw notFound("Run not found (invalid handle): " + runHandle);
        }
        return run;
    }

    /**
     * Returns a compact border summary for a table cell, e.g. "T=single B=single L=single R=single".
     */
    private String cellBorders(XWPFTableCell cell) {
        CTTc tc = cell.getCTTc();
        CTTcPr tcPr = tc.getTcPr();
        CTTcBorders borders = (tcPr != null) ? tcPr.getTcBorders() : null;
        StringBuilder sb = new StringBuilder();
        sb.append("T=").append(borderVal(borders == null ? null : borders.getTop()));
        sb.append(" B=").append(borderVal(borders == null ? null : borders.getBottom()));
        sb.append(" L=").append(borderVal(borders == null ? null : borders.getLeft()));
        sb.append(" R=").append(borderVal(borders == null ? null : borders.getRight()));
        return sb.toString();
    }

    /**
     * Returns the border style name of a border element, or "-" if absent.
     */
    private String borderVal(CTBorder border) {
        if (border == null) {
            return "-";
        }
        STBorder.Enum val = border.getVal();
        return val == null ? "-" : val.toString();
    }

    private String generateHandle(String prefix) {
        return prefix + "-" + handleCounter.incrementAndGet();
    }
}
