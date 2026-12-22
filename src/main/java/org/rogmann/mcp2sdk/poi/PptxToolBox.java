package org.rogmann.mcp2sdk.poi;

import org.apache.poi.sl.draw.DrawPaint;
import org.apache.poi.sl.usermodel.PaintStyle;
import org.apache.poi.sl.usermodel.PlaceableShape;
import org.apache.poi.sl.usermodel.ShapeType;
import org.apache.poi.sl.usermodel.StrokeStyle;
import org.apache.poi.sl.usermodel.TextParagraph;
import org.apache.poi.sl.usermodel.VerticalAlignment;
import org.openxmlformats.schemas.drawingml.x2006.main.CTLineEndProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.CTLineProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.CTShapeProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.STLineEndLength;
import org.openxmlformats.schemas.drawingml.x2006.main.STLineEndType;
import org.openxmlformats.schemas.drawingml.x2006.main.STLineEndWidth;
import org.openxmlformats.schemas.presentationml.x2006.main.CTShape;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.apache.poi.xslf.usermodel.XSLFConnectorShape;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSimpleShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFSlideLayout;
import org.apache.poi.xslf.usermodel.XSLFSlideMaster;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;

import java.awt.geom.Rectangle2D;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.rogmann.mcp2sdk.watch.FileChangeWatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Toolbox for accessing PowerPoint {@code .pptx} files via Apache POI (XSLF).
 * <p>
 * Like the xlsx-{@link PoiToolBox}, this class provides a handle-based API that can be
 * exposed to JavaScript via GraalVM ProxyExecutable bindings.
 * </p>
 *
 * <h3>Handle system</h3>
 * <ul>
 *   <li>{@code show-&lt;n&gt;} – handle for an {@link XMLSlideShow}</li>
 *   <li>{@code slide-&lt;n&gt;} – handle for an {@link XSLFSlide}</li>
 *   <li>{@code sp-&lt;n&gt;} – handle for a {@link XSLFShape}</li>
 *   <li>{@code tr-&lt;n&gt;} – handle for an {@link XSLFTextRun}</li>
 * </ul>
 * <p>
 * Shapes carry stable IDs/names ({@code getShapeId()}/{@code getShapeName()}) which are
 * shown when enumerating slides, so a shape can be addressed reproducibly.
 * </p>
 *
 * <h3>Instance / concurrency</h3>
 * <p>
 * All handle state lives at instance level. The bridge creates a fresh instance per
 * JavaScript tool-call, so parallel users/calls are isolated. Presentations are released
 * via {@link #closeAllPresentations()}.
 * </p>
 */
public class PptxToolBox {

    private static final Logger LOG = LoggerFactory.getLogger(PptxToolBox.class);

    /** Smallest font size (pt) accepted by {@link #setRunFontSize(String, double)}. */
    public static final double MIN_FONT_PT = 1.0;

    /** Largest font size (pt) accepted by {@link #setRunFontSize(String, double)}. */
    public static final double MAX_FONT_PT = 4000.0;

    /** Largest line width (pt) accepted by {@link #setShapeLineWidth(String, double)}. */
    public static final double MAX_LINE_WIDTH_PT = 500.0;

    /** Largest absolute position (pt) accepted by the geometry setters. */
    public static final double MAX_COORD_PT = 1_000_000.0;

    /** Largest width/height (pt) accepted by the geometry setters. */
    public static final double MAX_SIZE_PT = 1_000_000.0;

    /** Largest rotation (degrees) accepted by {@link #setShapeRotation(String, double)}. */
    public static final double MAX_ROTATION_DEG = 3600.0;

    /** Map: presentation-handle -> XMLSlideShow */
    private final Map<String, XMLSlideShow> shows = new ConcurrentHashMap<>();

    /** Map: slide-handle -> XSLFSlide */
    private final Map<String, XSLFSlide> slides = new ConcurrentHashMap<>();

    /** Map: shape-handle -> XSLFShape */
    private final Map<String, XSLFShape> shapes = new ConcurrentHashMap<>();

    /** Map: run-handle -> XSLFTextRun */
    private final Map<String, XSLFTextRun> runs = new ConcurrentHashMap<>();

    /** Map: slide-handle -> show-handle (for cleanup on close) */
    private final Map<String, String> slideShow = new ConcurrentHashMap<>();

    /** Map: shape-handle -> show-handle (for cleanup on close) */
    private final Map<String, String> shapeShow = new ConcurrentHashMap<>();

    /** Map: run-handle -> show-handle (for cleanup on close) */
    private final Map<String, String> runShow = new ConcurrentHashMap<>();

    /** Map: layout-handle -> XSLFSlideLayout */
    private final Map<String, XSLFSlideLayout> layouts = new ConcurrentHashMap<>();

    /** Map: layout-handle -> show-handle (for cleanup on close) */
    private final Map<String, String> layoutShow = new ConcurrentHashMap<>();

    /** Counter for generating unique handles */
    private final AtomicLong handleCounter = new AtomicLong();

    /**
     * Creates a PptxToolBox with isolated handle state (one per tool-call).
     */
    public PptxToolBox() {
        // Per-call instance
    }

    // ========================================================================
    // Presentation-level operations
    // ========================================================================

    /**
     * Opens an existing .pptx file and returns a presentation handle.
     * @param filePath path relative to the base directory
     * @return presentation handle (e.g. "show-1")
     */
    public String openFile(String filePath) {
        Path path = PoiPaths.resolveSafePath(filePath);
        if (!Files.exists(path)) {
            throw new PoiUserRuntimeException("File not found: " + filePath);
        }
        if (!Files.isRegularFile(path)) {
            throw new PoiUserRuntimeException("Not a file: " + filePath);
        }
        try (FileInputStream fis = new FileInputStream(path.toFile())) {
            XMLSlideShow show = new XMLSlideShow(fis);
            String handle = generateHandle("show");
            shows.put(handle, show);
            LOG.info("Opened pptx: {} -> {}", filePath, handle);
            return handle;
        } catch (IOException e) {
            LOG.error("Failed to open pptx: " + filePath, e);
            throw new PoiUserRuntimeException("Failed to open file: " + filePath, e);
        }
    }

    /**
     * Creates a new empty presentation and returns a handle.
     * @return presentation handle (e.g. "show-2")
     */
    public String createPresentation() {
        XMLSlideShow show = new XMLSlideShow();
        String handle = generateHandle("show");
        shows.put(handle, show);
        LOG.info("Created new pptx -> {}", handle);
        return handle;
    }

    /**
     * Saves a presentation to the given file path.
     * @param showHandle presentation handle
     * @param filePath target path relative to the base directory
     */
    public void save(String showHandle, String filePath) {
        XMLSlideShow show = shows.get(showHandle);
        if (show == null) {
            throw new PoiUserRuntimeException("Presentation not found (invalid handle): " + showHandle);
        }
        Path path = PoiPaths.resolveSafePath(filePath);
        PoiPaths.assertWritable(path, "pptx.save");   // before createDirectories: no dir in a ro root
        try {
            Path parent = path.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            FileChangeWatch.beforeWrite(path);
            try (FileOutputStream fos = new FileOutputStream(path.toFile())) {
                show.write(fos);
            }
            LOG.info("Saved pptx {} to {}", showHandle, filePath);
        } catch (IOException e) {
            LOG.error("Failed to save pptx " + showHandle + " to " + filePath, e);
            throw new PoiUserRuntimeException("Failed to save presentation to: " + filePath, e);
        }
    }

    /**
     * Closes a presentation and releases resources (also invalidates its slide/shape/run handles).
     * @param showHandle presentation handle
     */
    public void close(String showHandle) {
        XMLSlideShow show = shows.remove(showHandle);
        if (show == null) {
            LOG.warn("Presentation not found (already closed?): {}", showHandle);
            return;
        }
        removeMapped(showHandle);
        try {
            show.close();
        } catch (IOException e) {
            LOG.warn("Error closing presentation " + showHandle, e);
        }
        LOG.info("Closed pptx: {}", showHandle);
    }

    /**
     * Closes all open presentations of this instance.
     * <p>
     * Called automatically at the end of a JavaScript tool-call. Presentations that were
     * modified but not saved via {@link #save(String, String)} lose their changes.
     * </p>
     */
    public void closeAllPresentations() {
        for (String handle : Set.copyOf(shows.keySet())) {
            close(handle);
        }
    }

    // ========================================================================
    // Slide / shape / run operations
    // ========================================================================

    /**
     * Enumerates the slides of a presentation with their shapes (and text runs for text shapes).
     * <p>
     * Each slide entry contains {@code slideNumber}, {@code h} and {@code shapes} (list of
     * shape maps with {@code h}, {@code name}, {@code shapeId}, {@code shapeType}, and for text
     * shapes also {@code text} and {@code paragraphs} containing {@code runs} with {@code h}
     * and {@code text}).
     * </p>
     * @param showHandle presentation handle
     * @return JSON-compatible Map with key "slides"
     */
    public Map<String, Object> getSlides(String showHandle) {
        XMLSlideShow show = shows.get(showHandle);
        if (show == null) {
            throw new PoiUserRuntimeException("Presentation not found (invalid handle): " + showHandle);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("presentation", showHandle);
        List<Map<String, Object>> slidesList = new ArrayList<>();
        for (XSLFSlide slide : show.getSlides()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            String sh = generateHandle("slide");
            slides.put(sh, slide);
            slideShow.put(sh, showHandle);
            sm.put("slideNumber", slide.getSlideNumber());
            sm.put("h", sh);
            List<Map<String, Object>> shapesList = new ArrayList<>();
            for (XSLFShape shape : slide.getShapes()) {
                shapesList.add(shapeToMap(shape, showHandle, 0));
            }
            sm.put("shapes", shapesList);
            slidesList.add(sm);
        }
        result.put("slides", slidesList);
        return result;
    }

    /**
     * Returns the page (slide) size of a presentation.
     * @param showHandle presentation handle
     * @return Map with "width" and "height" (in points)
     */
    public Map<String, Object> getPageSize(String showHandle) {
        XMLSlideShow show = getShow(showHandle);
        java.awt.Dimension dim = show.getPageSize();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("width", (double) dim.getWidth());
        m.put("height", (double) dim.getHeight());
        return m;
    }

    /**
     * Creates a new slide at the end of the presentation.
     * @param showHandle presentation handle
     * @return slide handle
     */
    public String createSlide(String showHandle) {
        XMLSlideShow show = getShow(showHandle);
        XSLFSlide slide = show.createSlide();
        return registerSlide(slide, showHandle);
    }

    /**
     * Creates a new slide without a standard layout (no placeholders).
     * <p>
     * A slide is created via the default layout and then all placeholder shapes are
     * removed, yielding a clean, empty slide (no outline/list templates).
     * </p>
     * @param showHandle presentation handle
     * @return slide handle
     */
    public String createBlankSlide(String showHandle) {
        String slideHandle = createSlide(showHandle);
        XSLFSlide slide = slides.get(slideHandle);
        List<XSLFShape> placeholders = new ArrayList<>();
        for (XSLFShape shape : slide.getShapes()) {
            if (shape.isPlaceholder()) {
                placeholders.add(shape);
            }
        }
        for (XSLFShape shape : placeholders) {
            slide.removeShape(shape);
        }
        return slideHandle;
    }

    /**
     * Lists the available slide layouts (templates) of a presentation.
     * @param showHandle presentation handle
     * @return JSON-compatible Map with key "layouts" (each with "h" and "name")
     */
    public Map<String, Object> getLayouts(String showHandle) {
        XMLSlideShow show = getShow(showHandle);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("presentation", showHandle);
        List<Map<String, Object>> list = new ArrayList<>();
        for (XSLFSlideMaster master : show.getSlideMasters()) {
            for (XSLFSlideLayout layout : master.getSlideLayouts()) {
                Map<String, Object> lm = new LinkedHashMap<>();
                String lh = generateHandle("ly");
                layouts.put(lh, layout);
                layoutShow.put(lh, showHandle);
                lm.put("h", lh);
                lm.put("name", layout.getName());
                list.add(lm);
            }
        }
        result.put("layouts", list);
        return result;
    }

    /**
     * Creates a new slide based on a chosen layout (template).
     * @param showHandle presentation handle
     * @param layoutHandle layout handle (from {@link #getLayouts(String)})
     * @return slide handle
     */
    public String createSlideFromLayout(String showHandle, String layoutHandle) {
        XMLSlideShow show = getShow(showHandle);
        XSLFSlideLayout layout = layouts.get(layoutHandle);
        if (layout == null) {
            throw new PoiUserRuntimeException("Layout not found (invalid handle): " + layoutHandle);
        }
        XSLFSlide slide = show.createSlide(layout);
        return registerSlide(slide, showHandle);
    }

    /**
     * Creates a new slide that uses the same layout (template) as an existing slide.
     * @param showHandle presentation handle
     * @param slideHandle handle of an existing slide whose layout should be reused
     * @return slide handle
     */
    public String createSlideLike(String showHandle, String slideHandle) {
        XSLFSlide src = getSlide(slideHandle);
        XSLFSlideLayout layout = src.getSlideLayout();
        if (layout == null) {
            throw new PoiUserRuntimeException("The slide has no layout: " + slideHandle);
        }
        XMLSlideShow show = getShow(showHandle);
        XSLFSlide slide = show.createSlide(layout);
        return registerSlide(slide, showHandle);
    }

    /**
     * Duplicates an existing slide: creates a new slide with the same layout and copies
     * all shapes (content) from the source slide.
     * @param showHandle presentation handle
     * @param slideHandle handle of the slide to duplicate
     * @return slide handle of the new (copied) slide
     */
    public String duplicateSlide(String showHandle, String slideHandle) {
        XMLSlideShow show = getShow(showHandle);
        XSLFSlide src = getSlide(slideHandle);
        XSLFSlide newSlide = show.createSlide(src.getSlideLayout());
        newSlide.importContent(src);
        return registerSlide(newSlide, showHandle);
    }

    /**
     * Creates a new text box on a slide.
     * @param slideHandle slide handle
     * @param text initial text
     * @return shape handle
     */
    public String createTextBox(String slideHandle, String text) {
        XSLFSlide slide = slides.get(slideHandle);
        if (slide == null) {
            throw new PoiUserRuntimeException("Slide not found (invalid handle): " + slideHandle);
        }
        XSLFTextBox tb = slide.createTextBox();
        tb.setText(text == null ? "" : text);
        String spH = generateHandle("sp");
        shapes.put(spH, tb);
        shapeShow.put(spH, slideShow.get(slideHandle));
        return spH;
    }

    /**
     * Returns the text of a text shape (or null if the shape holds no text).
     * @param shapeHandle shape handle
     * @return shape text or null
     */
    public String getShapeText(String shapeHandle) {
        XSLFTextShape textShape = asTextShape(shapeHandle);
        return textShape != null ? textShape.getText() : null;
    }

    /**
     * Reads the content of a table shape as a JSON-compatible structure.
     * <p>
     * The returned map contains {@code rowCount}, {@code colCount} and {@code rows}
     * (each row with {@code rowNum} and {@code cells}). Each cell is a text-shape map
     * with {@code text} and {@code paragraphs}/{@code runs} (including run handles and
     * styling), plus its {@code col} index.
     * </p>
     * <p>
     * Merged cells are reported the same way {@code docx.getTables} reports them: the cell
     * that starts a merge carries {@code colSpan}/{@code rowSpan}, the cells the merge covers
     * are listed as their own grid position with {@code merged: true} and no text. Without
     * that flag a merged range looks like several empty cells.
     * </p>
     * @param shapeHandle handle of a table shape (shapeType "TABLE")
     * @return Map with the table content
     * @throws PoiUserRuntimeException if the shape is not a table
     */
    public Map<String, Object> getTableData(String shapeHandle) {
        XSLFShape shape = getShape(shapeHandle);
        if (!(shape instanceof XSLFTable table)) {
            throw new PoiUserRuntimeException(
                    "Shape is not a table: " + shapeHandle
                    + " (type: " + shape.getClass().getSimpleName() + ")");
        }
        String showHandle = shapeShow.get(shapeHandle);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("table", shapeHandle);
        result.put("rowCount", table.getNumberOfRows());
        result.put("colCount", table.getNumberOfColumns());

        List<XSLFTableRow> tableRows = table.getRows();
        List<Map<String, Object>> rowsList = new ArrayList<>();
        for (int r = 0; r < tableRows.size(); r++) {
            XSLFTableRow row = tableRows.get(r);
            List<XSLFTableCell> rowCells = row.getCells();
            Map<String, Object> rowMap = new LinkedHashMap<>();
            rowMap.put("rowNum", r);
            List<Map<String, Object>> cellsList = new ArrayList<>();
            for (int c = 0; c < table.getNumberOfColumns(); c++) {
                XSLFTableCell cell = c < rowCells.size() ? rowCells.get(c) : null;
                Map<String, Object> cellMap;
                if (cell != null) {
                    cellMap = textShapeToMap(cell, showHandle);
                } else {
                    cellMap = new LinkedHashMap<>();
                    cellMap.put("text", "");
                }
                cellMap.put("col", c);
                if (cell != null) {
                    putMergeInfo(cellMap, cell);
                }
                cellsList.add(cellMap);
            }
            rowMap.put("cells", cellsList);
            rowsList.add(rowMap);
        }
        result.put("rows", rowsList);
        return result;
    }

    /**
     * Reads only the cell texts of a table shape as a 2D structure.
     * <p>
     * The returned map contains {@code rowCount}, {@code colCount} and {@code rows}
     * (a list of rows, each a list of cell texts) plus {@code merges} - the grid
     * positions that take part in a merge, with {@code row}, {@code col} and their
     * {@code colSpan}/{@code rowSpan}/{@code merged}. A covered cell reads as an empty
     * string, which is why it is listed separately.
     * </p>
     * @param shapeHandle handle of a table shape (shapeType "TABLE")
     * @return Map with the cell texts under "rows" and the merge list under "merges"
     * @throws PoiUserRuntimeException if the shape is not a table
     */
    public Map<String, Object> getTableText(String shapeHandle) {
        XSLFShape shape = getShape(shapeHandle);
        if (!(shape instanceof XSLFTable table)) {
            throw new PoiUserRuntimeException(
                    "Shape is not a table: " + shapeHandle
                    + " (type: " + shape.getClass().getSimpleName() + ")");
        }
        List<List<String>> data = new ArrayList<>();
        List<Map<String, Object>> merges = new ArrayList<>();
        List<XSLFTableRow> tableRows = table.getRows();
        for (int r = 0; r < tableRows.size(); r++) {
            List<XSLFTableCell> rowCells = tableRows.get(r).getCells();
            List<String> rowList = new ArrayList<>();
            for (int c = 0; c < table.getNumberOfColumns(); c++) {
                XSLFTableCell cell = c < rowCells.size() ? rowCells.get(c) : null;
                rowList.add(cell != null && cell.getText() != null ? cell.getText() : "");
                if (cell != null) {
                    Map<String, Object> merge = new LinkedHashMap<>();
                    putMergeInfo(merge, cell);
                    if (!merge.isEmpty()) {
                        merge.put("row", r);
                        merge.put("col", c);
                        merges.add(merge);
                    }
                }
            }
            data.add(rowList);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rowCount", table.getNumberOfRows());
        result.put("colCount", table.getNumberOfColumns());
        result.put("rows", data);
        result.put("merges", merges);
        return result;
    }

    /**
     * Merge state of one table cell, spelled like the docx read side. PowerPoint keeps one
     * {@code a:tc} element per grid position: the cell that starts a merge carries
     * {@code gridSpan}/{@code rowSpan}, the covered cells are flagged {@code hMerge}/
     * {@code vMerge} - which is what {@link XSLFTableCell#isMerged()} reports.
     */
    private static void putMergeInfo(Map<String, Object> target, XSLFTableCell cell) {
        int gridSpan = cell.getGridSpan();
        if (gridSpan > 1) {
            target.put("colSpan", gridSpan);
        }
        int rowSpan = cell.getRowSpan();
        if (rowSpan > 1) {
            target.put("rowSpan", rowSpan);
        }
        if (cell.isMerged()) {
            target.put("merged", true);
        }
    }

    /**
     * Replaces the whole text of a text shape.
     * @param shapeHandle shape handle
     * @param text new text
     */
    public void setShapeText(String shapeHandle, String text) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        textShape.setText(text == null ? "" : text);
    }

    /**
     * Appends a text paragraph to a text shape.
     * @param shapeHandle shape handle
     * @param text text to append
     */
    public void appendParagraph(String shapeHandle, String text) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        textShape.appendText(text == null ? "" : text, true);
    }

    /**
     * Adds a new text box at the given position/size.
     * @param slideHandle slide handle
     * @param text initial text
     * @param x x-position in points
     * @param y y-position in points
     * @param width width in points
     * @param height height in points
     * @return shape handle
     */
    public String addTextBox(String slideHandle, String text, double x, double y, double width, double height) {
        XSLFSlide slide = getSlide(slideHandle);
        requireBox(x, y, width, height);
        XSLFTextBox tb = slide.createTextBox();
        tb.setAnchor(new Rectangle2D.Double(x, y, width, height));
        tb.setText(text == null ? "" : text);
        return registerShape(tb, slideShow.get(slideHandle));
    }

    /**
     * Adds a new auto shape (e.g. a rectangle) at the given position/size.
     * @param slideHandle slide handle
     * @param text initial text
     * @param x x-position in points
     * @param y y-position in points
     * @param width width in points
     * @param height height in points
     * @return shape handle
     */
    public String createShape(String slideHandle, String text, double x, double y, double width, double height) {
        XSLFSlide slide = getSlide(slideHandle);
        requireBox(x, y, width, height);
        XSLFAutoShape shape = slide.createAutoShape();
        shape.setAnchor(new Rectangle2D.Double(x, y, width, height));
        shape.setText(text == null ? "" : text);
        return registerShape(shape, slideShow.get(slideHandle));
    }

    /**
     * Creates an arrow line from a start point to an end point.
     * @param slideHandle slide handle
     * @param x1 start x
     * @param y1 start y
     * @param x2 end x
     * @param y2 end y
     * @return shape handle
     * @see #createLine(String, double, double, double, double, boolean)
     */
    public String createLine(String slideHandle, double x1, double y1, double x2, double y2) {
        return createLine(slideHandle, x1, y1, x2, y2, true);
    }

    /**
     * Creates a line from a start point to an end point, with or without an arrowhead.
     * <p>
     * The line is drawn as a {@code LINE} auto shape spanning the bounding box of the two
     * points, with horizontal/vertical flips applied so that it always points from
     * {@code (x1,y1)} to {@code (x2,y2)}.
     * </p>
     * <p>
     * {@code arrow=false} is what a drawer of its own arrowheads needs: the diagram module
     * ({@code diagram/pptx.js}) draws a routed edge as a chain of segments and puts one triangle
     * of its own at the end - an arrowhead on every segment would put a head in the middle of the
     * line.
     * </p>
     * @param slideHandle slide handle
     * @param x1 start x
     * @param y1 start y
     * @param x2 end x
     * @param y2 end y
     * @param arrow true to put a triangle arrowhead at the end, false for a bare line
     * @return shape handle
     */
    public String createLine(String slideHandle, double x1, double y1, double x2, double y2,
            boolean arrow) {
        XSLFSlide slide = getSlide(slideHandle);
        requireCoord(x1, "x1");
        requireCoord(y1, "y1");
        requireCoord(x2, "x2");
        requireCoord(y2, "y2");
        double dx = x2 - x1;
        double dy = y2 - y1;
        double minX = Math.min(x1, x2);
        double minY = Math.min(y1, y2);
        XSLFAutoShape shape = slide.createAutoShape();
        shape.setShapeType(ShapeType.LINE);
        shape.setAnchor(new Rectangle2D.Double(minX, minY, Math.abs(dx), Math.abs(dy)));
        // A LINE shape draws from top-left to bottom-right by default; flips reverse the direction.
        shape.setFlipHorizontal(dx < 0);
        shape.setFlipVertical(dy < 0);
        if (!arrow) {
            return registerShape(shape, slideShow.get(slideHandle));
        }
        // Arrowhead at the end of the line (set directly in the XML a:ln/a:tailEnd)
        CTShape ct = (CTShape) shape.getXmlObject();
        CTShapeProperties spPr = ct.getSpPr();
        if (spPr == null) {
            spPr = ct.addNewSpPr();
        }
        CTLineProperties ln = spPr.isSetLn() ? spPr.getLn() : spPr.addNewLn();
        CTLineEndProperties tailEnd = CTLineEndProperties.Factory.newInstance();
        tailEnd.setType(STLineEndType.Enum.forInt(STLineEndType.INT_TRIANGLE));
        tailEnd.setW(STLineEndWidth.Enum.forInt(STLineEndWidth.INT_MED));
        tailEnd.setLen(STLineEndLength.Enum.forInt(STLineEndLength.INT_MED));
        ln.setTailEnd(tailEnd);
        return registerShape(shape, slideShow.get(slideHandle));
    }

    /**
     * Moves a shape to a new position (keeps its size).
     * @param shapeHandle shape handle
     * @param x x-position in points
     * @param y y-position in points
     */
    public void setShapePosition(String shapeHandle, double x, double y) {
        PlaceableShape<?, ?> ps = getPlaceable(shapeHandle);
        requireCoord(x, "x");
        requireCoord(y, "y");
        Rectangle2D a = ps.getAnchor();
        ps.setAnchor(new Rectangle2D.Double(x, y, a.getWidth(), a.getHeight()));
    }

    /**
     * Resizes a shape (keeps its position).
     * @param shapeHandle shape handle
     * @param width width in points
     * @param height height in points
     */
    public void setShapeSize(String shapeHandle, double width, double height) {
        PlaceableShape<?, ?> ps = getPlaceable(shapeHandle);
        requireNumber(width, 0.0, MAX_SIZE_PT, "width (pt)");
        requireNumber(height, 0.0, MAX_SIZE_PT, "height (pt)");
        Rectangle2D a = ps.getAnchor();
        ps.setAnchor(new Rectangle2D.Double(a.getX(), a.getY(), width, height));
    }

    /**
     * Rotates a shape by the given angle (degrees).
     * @param shapeHandle shape handle
     * @param degrees rotation in degrees
     */
    public void setShapeRotation(String shapeHandle, double degrees) {
        PlaceableShape<?, ?> ps = getPlaceable(shapeHandle);
        requireNumber(degrees, -MAX_ROTATION_DEG, MAX_ROTATION_DEG, "rotation (deg)");
        ps.setRotation(degrees);
    }

    /**
     * Changes the geometry of an auto shape (e.g. "RECT", "ELLIPSE", "ROUND_RECT").
     * @param shapeHandle shape handle
     * @param typeName geometry type name
     */
    public void setShapeGeometry(String shapeHandle, String typeName) {
        XSLFShape shape = getShape(shapeHandle);
        if (!(shape instanceof XSLFAutoShape auto)) {
            throw new PoiUserRuntimeException(
                    "Shape is not an auto shape (geometry cannot be changed): " + shapeHandle);
        }
        try {
            auto.setShapeType(ShapeType.valueOf(typeName.trim().toUpperCase(Locale.ROOT)
                    .replace('-', '_')));
        } catch (IllegalArgumentException e) {
            throw new PoiUserRuntimeException("Unknown shape geometry: '" + typeName + "'. "
                    + "Known types include e.g. RECT, ROUND_RECT, ELLIPSE, TRIANGLE, LINE.");
        }
    }

    /**
     * Removes a shape from its parent (slide or group).
     * @param shapeHandle shape handle
     */
    public void removeShape(String shapeHandle) {
        XSLFShape shape = getShape(shapeHandle);
        if (shape.getParent() instanceof XSLFSlide slide) {
            slide.removeShape(shape);
        } else if (shape.getParent() instanceof XSLFGroupShape group) {
            group.removeShape(shape);
        } else {
            throw new PoiUserRuntimeException(
                    "Cannot remove shape: unsupported parent (already removed?): " + shapeHandle);
        }
        shapes.remove(shapeHandle);
        shapeShow.remove(shapeHandle);
    }

    /**
     * Sets the filling color of a shape.
     * @param shapeHandle shape handle
     * @param hexColor hex color (e.g. "729FCF" or "#729FCF")
     */
    public void setShapeFillColor(String shapeHandle, String hexColor) {
        XSLFSimpleShape simple = asSimple(shapeHandle);
        simple.setFillColor(PoiColorUtil.parseHexColor(hexColor));
    }

    /**
     * Sets the line (outline) color of a shape.
     * @param shapeHandle shape handle
     * @param hexColor hex color (e.g. "7F59AE" or "#7F59AE")
     */
    public void setShapeLineColor(String shapeHandle, String hexColor) {
        XSLFSimpleShape simple = asSimple(shapeHandle);
        simple.setLineColor(PoiColorUtil.parseHexColor(hexColor));
    }

    /**
     * Sets the line width of a shape (in points).
     * @param shapeHandle shape handle
     * @param width width in points, 0.0 .. 500.0
     */
    public void setShapeLineWidth(String shapeHandle, double width) {
        XSLFSimpleShape simple = asSimple(shapeHandle);
        requireNumber(width, 0.0, MAX_LINE_WIDTH_PT, "line width (pt)");
        simple.setLineWidth(width);
    }

    /**
     * Sets the fill and the outline of a shape in one call, including "none" for both.
     * <p>
     * The three separate setters above ({@link #setShapeFillColor}, {@link #setShapeLineColor},
     * {@link #setShapeLineWidth}) cannot express "no fill" or "no outline": a drawer that wants a
     * frame without a background (a diagram edge, a label) would have to paint it white and would
     * then hide whatever lies behind it. An empty colour string means "no fill" resp. "no
     * outline" - that is the convention of this call, and it is why the argument is a string and
     * not a {@code Color}.
     * </p>
     * @param shapeHandle shape handle
     * @param fillHex fill colour ("729FCF" or "#729FCF"), empty for no fill
     * @param lineHex outline colour, empty for no outline
     * @param widthPt outline width in points, 0.0 .. 500.0 (ignored without an outline colour)
     * @param dashName line dash: "solid", "dot", "dash", "dash_dot", "lg_dash", "lg_dash_dot",
     *        "lg_dash_dot_dot" (empty or null means "solid")
     */
    public void setShapeStyle(String shapeHandle, String fillHex, String lineHex, double widthPt,
            String dashName) {
        XSLFSimpleShape simple = asSimple(shapeHandle);
        XSLFShape shape = simple;
        if (isBlank(fillHex)) {
            setNoFill(shape);
        } else {
            CTShapeProperties spPr = shapeProperties(shape);
            if (spPr.isSetNoFill()) {
                spPr.unsetNoFill();
            }
            simple.setFillColor(PoiColorUtil.parseHexColor(fillHex));
        }
        if (isBlank(lineHex)) {
            setNoLine(shape);
            return;
        }
        CTLineProperties ln = lineProperties(shape);
        if (ln.isSetNoFill()) {
            ln.unsetNoFill();
        }
        requireNumber(widthPt, 0.0, MAX_LINE_WIDTH_PT, "line width (pt)");
        simple.setLineColor(PoiColorUtil.parseHexColor(lineHex));
        simple.setLineWidth(widthPt);
        simple.setLineDash(dashOf(dashName));
    }

    /**
     * Sets the horizontal alignment of every paragraph of a text shape.
     * @param shapeHandle shape handle of a text shape
     * @param align "left", "center", "right" or "justify"
     */
    public void setShapeTextAlign(String shapeHandle, String align) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        TextParagraph.TextAlign value = textAlignOf(align);
        for (XSLFTextParagraph paragraph : textShape.getTextParagraphs()) {
            paragraph.setTextAlign(value);
        }
    }

    /**
     * Sets the vertical anchoring of the text inside its shape.
     * @param shapeHandle shape handle of a text shape
     * @param anchor "top", "center" or "bottom"
     */
    public void setShapeVerticalAlign(String shapeHandle, String anchor) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        textShape.setVerticalAlignment(verticalAlignOf(anchor));
    }

    /**
     * Sets the inner distances of a text shape (the space between the edge of the shape and its
     * text).
     * <p>
     * DrawingML has defaults (0.1 inch left and right, 0.05 inch top and bottom, i.e. 7.2 and
     * 3.6 pt). A caller that computes a box <b>around a string</b> - {@code diagram/pptx.js} does
     * exactly that - has to be able to say "no inner distance": otherwise the text area is 14.4 pt
     * narrower than the box, and a label that fits its box is wrapped by PowerPoint into two lines
     * ("Web" / "UI"). With zero insets the box is the text area, and the centring a caller computed
     * is what the reader sees.
     * </p>
     * @param shapeHandle shape handle of a text shape
     * @param left left inset in points, 0.0 .. 1000000.0
     * @param right right inset in points
     * @param top top inset in points
     * @param bottom bottom inset in points
     */
    public void setShapeTextInsets(String shapeHandle, double left, double right, double top,
            double bottom) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        requireNumber(left, 0.0, MAX_SIZE_PT, "left inset (pt)");
        requireNumber(right, 0.0, MAX_SIZE_PT, "right inset (pt)");
        requireNumber(top, 0.0, MAX_SIZE_PT, "top inset (pt)");
        requireNumber(bottom, 0.0, MAX_SIZE_PT, "bottom inset (pt)");
        textShape.setLeftInset(left);
        textShape.setRightInset(right);
        textShape.setTopInset(top);
        textShape.setBottomInset(bottom);
    }

    /**
     * Whether the text of a shape may wrap at the width of the shape.
     * <p>
     * {@code wrap=false} keeps a label on one line, whatever the width of the box: it overflows
     * symmetrically instead of being broken. For a one-line label (a diagram node, an edge name)
     * that is the safer setting - a wrong estimate of the string width then costs a little overlap,
     * not a two-line label in a box that has room for one line.
     * </p>
     * @param shapeHandle shape handle of a text shape
     * @param wrap true to wrap at the shape's width, false to keep one line
     */
    public void setShapeWordWrap(String shapeHandle, boolean wrap) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        textShape.setWordWrap(wrap);
    }

    /**
     * Formats the characters of a text shape: size, weight, colour and family, applied to every
     * run of every paragraph.
     * <p>
     * The run setters exist one by one ({@link #setRunFontSize(String, double)} and friends), but
     * they need run handles that a caller only gets from {@link #getSlides(String)} - i.e. not for
     * a shape it has just created. This call is the "style this label" shorthand.
     * </p>
     * @param shapeHandle shape handle of a text shape
     * @param sizePt font size in points, 1.0 .. 4000.0
     * @param bold true for bold
     * @param colorHex font colour, empty to keep the current one
     * @param fontFamily font name (e.g. "Arial"), empty to keep the current one
     */
    public void setShapeFont(String shapeHandle, double sizePt, boolean bold, String colorHex,
            String fontFamily) {
        XSLFTextShape textShape = asTextShapeChecked(shapeHandle);
        requireNumber(sizePt, MIN_FONT_PT, MAX_FONT_PT, "font size (pt)");
        var color = isBlank(colorHex) ? null : PoiColorUtil.parseHexColor(colorHex);
        String family = isBlank(fontFamily) ? null : fontFamily;
        for (XSLFTextParagraph paragraph : textShape.getTextParagraphs()) {
            for (XSLFTextRun run : paragraph.getTextRuns()) {
                run.setFontSize(sizePt);
                run.setBold(bold);
                if (color != null) {
                    run.setFontColor(color);
                }
                if (family != null) {
                    run.setFontFamily(family);
                }
            }
        }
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
        XSLFTextRun run = getRun(runHandle);
        run.setText(text);
    }

    /**
     * Sets the bold property of a run.
     * @param runHandle run handle
     * @param bold true for bold
     */
    public void setRunBold(String runHandle, boolean bold) {
        XSLFTextRun run = getRun(runHandle);
        run.setBold(bold);
    }

    /**
     * Sets the italic property of a run.
     * @param runHandle run handle
     * @param italic true for italic
     */
    public void setRunItalic(String runHandle, boolean italic) {
        XSLFTextRun run = getRun(runHandle);
        run.setItalic(italic);
    }

    /**
     * Sets the font size of a run (in points).
     * @param runHandle run handle
     * @param sizePoints font size in points, 1.0 .. 4000.0 (half-point steps are kept)
     */
    public void setRunFontSize(String runHandle, double sizePoints) {
        XSLFTextRun run = getRun(runHandle);
        requireNumber(sizePoints, MIN_FONT_PT, MAX_FONT_PT, "font size (pt)");
        run.setFontSize(sizePoints);
    }

    /**
     * Sets the font name of a run (e.g. "Arial", "Calibri").
     * @param runHandle run handle
     * @param fontName font name
     */
    public void setRunFontFamily(String runHandle, String fontName) {
        XSLFTextRun run = getRun(runHandle);
        run.setFontFamily(fontName);
    }

    /**
     * Sets the font color of a run.
     * @param runHandle run handle
     * @param hexColor hex color (e.g. "FF0000" or "#FF0000")
     */
    public void setRunFontColor(String runHandle, String hexColor) {
        XSLFTextRun run = getRun(runHandle);
        run.setFontColor(PoiColorUtil.parseHexColor(hexColor));
    }

    // ========================================================================
    // Help / Documentation
    // ========================================================================

    /**
     * Returns a help text describing the pptx toolbox API.
     * @return help text
     */
    public String help() {
        return """
                PPTX Toolbox API for .pptx access (Apache POI XSLF)
                ====================================================

                All file paths are relative to the project base directory.

                NOTE: pptx.save(showHandle, path) MUST be called explicitly to persist
                changes. At the end of the JavaScript run all presentations of this tool
                call are automatically closed and unsaved changes are lost.

                --- Presentation operations ---
                pptx.openFile(path)            - Open .pptx file, returns showHandle
                pptx.createPresentation()      - Create a new presentation, returns showHandle
                pptx.save(showHandle, path)    - Save presentation to file
                pptx.close(showHandle)         - Close a presentation

                --- Slides / shapes ---
                pptx.getSlides(show)           - List slides; shapes include x/y/width/height,
                                                   rotation, geometry, colors and text runs
                                                   (runs also carry fontSize/bold/italic/
                                                   fontFamily/fontColor)
                pptx.getPageSize(show)         - Page/slide size (width and height in points)
                pptx.createSlide(show)         - Append a slide (default layout), returns slideHandle
                pptx.createBlankSlide(show)    - Append a slide WITHOUT the default layout
                pptx.getLayouts(show)          - List available slide layouts (templates)
                pptx.createSlideFromLayout(show,ly) - Append a slide using a chosen layout
                pptx.createSlideLike(show,slide)    - Append a slide using an existing slide's layout
                pptx.duplicateSlide(show,slide)     - Append a slide as a copy of an existing slide
                                                       (same layout AND content)
                pptx.createTextBox(slide, txt) - Create a text box, returns shapeHandle
                pptx.getShapeText(sp)          - Text of a text shape (null if none)
                pptx.setShapeText(sp, txt)     - Replace the text of a text shape
                pptx.appendParagraph(sp, txt)  - Append a text paragraph
                pptx.getTableData(sp)          - Read a table (sp of shapeType "TABLE") as
                                                   {rowCount, colCount, rows:[{rowNum,cells:
                                                   [{col,text,paragraphs,runs}]}]}
                pptx.getTableText(sp)          - Read only the cell texts of a table as
                                                   {rowCount, colCount, rows:[[...],...],
                                                    merges:[{row,col,colSpan,rowSpan,merged}]}
                Note: merged cells are reported like in docx - colSpan/rowSpan on the cell
                that starts the merge, "merged": true on the cells it covers.
                Note: shapes expose a semantic "shapeType" (TABLE, GROUP, PICTURE, CHART,
                CONNECTOR, TEXT_BOX, AUTO_SHAPE, SIMPLE_SHAPE) plus the raw "javaClass".
                For tables, combine getSlides (find shapeType "TABLE") with getTableData/getTableText.

                --- More shape operations (all lengths in points) ---
                positions accept -1000000.0 .. 1000000.0, a width/height 0.0 .. 1000000.0
                pptx.addTextBox(slide,text,x,y,w,h) - Create a positioned text box
                pptx.createShape(slide,text,x,y,w,h) - Create a positioned auto shape
                pptx.setShapePosition(sp,x,y)   - Move a shape
                pptx.setShapeSize(sp,w,h)       - Resize a shape
                pptx.setShapeRotation(sp,deg)   - Rotate a shape
                pptx.setShapeGeometry(sp,type)  - Set geometry (RECT, ROUND_RECT, ELLIPSE, ...)
                pptx.createLine(slide,x1,y1,x2,y2)- Create an arrow line between two points
                pptx.createLine(slide,x1,y1,x2,y2,arrow)
                                                - the same; arrow=false leaves the line bare (a
                                                  caller that draws its own arrowheads)
                pptx.setShapeFillColor(sp,c)    - Set filling color of a shape
                pptx.setShapeLineColor(sp,c)    - Set line (outline) color
                pptx.setShapeLineWidth(sp,w)    - Set line width in points (0 - 500)
                pptx.setShapeStyle(sp, fill, line, w, dash)
                                                - Fill and outline in one call; an empty string
                                                  means "no fill" resp. "no outline" (the two
                                                  cannot be expressed with the setters above),
                                                  dash: solid, dot, dash, dash_dot, lg_dash,
                                                  lg_dash_dot, lg_dash_dot_dot
                pptx.setShapeTextAlign(sp,align)      - left | center | right | justify
                pptx.setShapeVerticalAlign(sp,anchor) - top | center | bottom
                pptx.setShapeTextInsets(sp,l,r,t,b)   - Inner distances of a text shape in points;
                                                        DrawingML defaults to 7.2/7.2/3.6/3.6, so a
                                                        box computed around a string needs 0 0 0 0
                pptx.setShapeWordWrap(sp,wrap)        - true to wrap at the shape's width, false to
                                                        keep one line (a one-line label)
                pptx.setShapeFont(sp,size,bold,colorHex,fontFamily)
                                                - Format every run of a text shape in one call
                pptx.removeShape(sp)            - Remove a shape

                --- Run formatting (runs from getSlides) ---
                pptx.setRunText(run, t)        - Set run text
                pptx.setRunBold(run, b)        - Set bold (true/false)
                pptx.setRunItalic(run, i)      - Set italic (true/false)
                pptx.setRunFontSize(run, s)    - Set font size in points (1 - 4000, half steps kept)
                pptx.setRunFontFamily(run, fn) - Set font name (e.g. "Arial")
                pptx.setRunFontColor(run, c)   - Set font color (hex e.g. "FF0000")

                Typical workflow (find-then-edit):
                1. var slides = pptx.getSlides(show);   // read slide/shape/run handles
                2. var sp = slides.slides[0].shapes[0].h;
                3. pptx.setShapeText(sp, "Neuer Titel");
                4. pptx.save(show, "out.pptx");
                """ + PoiJsArgs.PPTX.helpNotes();
    }

    // ========================================================================
    // Helper methods
    // ========================================================================

    /**
     * Range check for a geometry or font number. NaN and infinity fail here as well: they are
     * what a caller gets when a computed value or a parsed string goes wrong, and POI would
     * happily write them into the file as a nonsense EMU value.
     */
    private static void requireNumber(double value, double min, double max, String what) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < min || value > max) {
            throw new PoiUserRuntimeException("Invalid " + what + ": " + value
                    + " (valid range: " + min + " - " + max + ").");
        }
    }

    /** Range check for one coordinate of a shape anchor. */
    private static void requireCoord(double value, String name) {
        requireNumber(value, -MAX_COORD_PT, MAX_COORD_PT, name + " (pt)");
    }

    /** Range check for a full shape anchor (position plus size). */
    private static void requireBox(double x, double y, double width, double height) {
        requireCoord(x, "x");
        requireCoord(y, "y");
        requireNumber(width, 0.0, MAX_SIZE_PT, "width (pt)");
        requireNumber(height, 0.0, MAX_SIZE_PT, "height (pt)");
    }

    /** The dash names {@link #setShapeStyle} accepts. */
    private static final List<String> DASH_NAMES = List.of("solid", "dot", "dash", "dash_dot",
            "lg_dash", "lg_dash_dot", "lg_dash_dot_dot");

    /** Whether a colour/font argument means "the caller did not ask for one". */
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * The {@code a:spPr} element of a shape, created when the shape has none.
     * <p>
     * "No fill" and "no line" have no setter in POI's slide API ({@code setFillColor} always
     * writes a colour), so those two are written as the empty fill/line elements of the drawing
     * schema. The XmlBeans {@code addNew…} calls insert at the position the schema declares, so
     * the element order stays valid even when an {@code a:ln} already exists.
     * </p>
     * @param shape the shape
     * @return its shape properties
     */
    private static CTShapeProperties shapeProperties(XSLFShape shape) {
        if (!(shape.getXmlObject() instanceof CTShape ct)) {
            throw new PoiUserRuntimeException(
                    "Shape has no drawing properties (not a p:sp element): " + shape.getShapeName());
        }
        CTShapeProperties spPr = ct.getSpPr();
        return spPr != null ? spPr : ct.addNewSpPr();
    }

    /**
     * The {@code a:ln} element of a shape, created when the shape has none.
     * @param shape the shape
     * @return its line properties
     */
    private static CTLineProperties lineProperties(XSLFShape shape) {
        CTShapeProperties spPr = shapeProperties(shape);
        return spPr.isSetLn() ? spPr.getLn() : spPr.addNewLn();
    }

    /**
     * Removes the filling of a shape (it becomes transparent).
     * @param shape the shape
     */
    private static void setNoFill(XSLFShape shape) {
        CTShapeProperties spPr = shapeProperties(shape);
        if (spPr.isSetSolidFill()) {
            spPr.unsetSolidFill();
        }
        if (!spPr.isSetNoFill()) {
            spPr.addNewNoFill();
        }
    }

    /**
     * Removes the outline of a shape.
     * @param shape the shape
     */
    private static void setNoLine(XSLFShape shape) {
        CTLineProperties ln = lineProperties(shape);
        if (ln.isSetSolidFill()) {
            ln.unsetSolidFill();
        }
        if (!ln.isSetNoFill()) {
            ln.addNewNoFill();
        }
    }

    /**
     * The {@link StrokeStyle.LineDash} of a dash name.
     * <p>
     * A slide knows dash presets, not a pattern. An unknown name is an error that lists the known
     * ones, so a caller does not silently get a solid line where it asked for a dotted one.
     * </p>
     * @param name the name ("solid", "dot", "dash", "dash_dot", "lg_dash", "lg_dash_dot",
     *        "lg_dash_dot_dot"); null or blank means "solid"
     * @return the dash
     * @throws PoiUserRuntimeException for an unknown name (the message lists the known ones)
     */
    private static StrokeStyle.LineDash dashOf(String name) {
        if (isBlank(name)) {
            return StrokeStyle.LineDash.SOLID;
        }
        String key = name.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (key.startsWith("long_")) {
            key = "lg_" + key.substring("long_".length());
        }
        switch (key) {
            case "solid":
                return StrokeStyle.LineDash.SOLID;
            case "dot":
            case "dots":
            case "dotted":
                return StrokeStyle.LineDash.DOT;
            case "dash":
            case "dashed":
                return StrokeStyle.LineDash.DASH;
            case "dash_dot":
                return StrokeStyle.LineDash.DASH_DOT;
            case "lg_dash":
                return StrokeStyle.LineDash.LG_DASH;
            case "lg_dash_dot":
                return StrokeStyle.LineDash.LG_DASH_DOT;
            case "lg_dash_dot_dot":
                return StrokeStyle.LineDash.LG_DASH_DOT_DOT;
            default:
                throw new PoiUserRuntimeException("Unknown line dash: '" + name + "' (known: "
                        + String.join(", ", DASH_NAMES) + ").");
        }
    }

    /**
     * The {@link TextParagraph.TextAlign} of a name.
     * @param align "left", "center", "right" or "justify"
     * @return the alignment
     * @throws PoiUserRuntimeException for an unknown name
     */
    private static TextParagraph.TextAlign textAlignOf(String align) {
        if (isBlank(align)) {
            return TextParagraph.TextAlign.LEFT;
        }
        switch (align.trim().toLowerCase(Locale.ROOT)) {
            case "left":
                return TextParagraph.TextAlign.LEFT;
            case "center":
            case "centre":
                return TextParagraph.TextAlign.CENTER;
            case "right":
                return TextParagraph.TextAlign.RIGHT;
            case "justify":
                return TextParagraph.TextAlign.JUSTIFY;
            default:
                throw new PoiUserRuntimeException("Unknown text alignment: '" + align
                        + "' (known: left, center, right, justify).");
        }
    }

    /**
     * The {@link VerticalAlignment} of a name.
     * @param anchor "top", "middle" (or "center") or "bottom"
     * @return the anchoring
     * @throws PoiUserRuntimeException for an unknown name
     */
    private static VerticalAlignment verticalAlignOf(String anchor) {
        if (isBlank(anchor)) {
            return VerticalAlignment.TOP;
        }
        switch (anchor.trim().toLowerCase(Locale.ROOT)) {
            case "top":
                return VerticalAlignment.TOP;
            case "center":
            case "centre":
            case "middle":
                return VerticalAlignment.MIDDLE;
            case "bottom":
                return VerticalAlignment.BOTTOM;
            default:
                throw new PoiUserRuntimeException("Unknown vertical alignment: '" + anchor
                        + "' (known: top, center, bottom).");
        }
    }

    /**
     * Classifies a shape into a stable, language-independent semantic type name.
     * <p>
     * The raw Java class name remains available via the {@code javaClass} field.
     * </p>
     */
    private static String classifyShapeType(XSLFShape shape) {
        if (shape instanceof XSLFTable) {
            return "TABLE";
        }
        if (shape instanceof XSLFGroupShape) {
            return "GROUP";
        }
        if (shape instanceof XSLFPictureShape) {
            return "PICTURE";
        }
        if (shape instanceof XSLFConnectorShape) {
            return "CONNECTOR";
        }
        if (shape instanceof XSLFTextBox) {
            return "TEXT_BOX";
        }
        if (shape instanceof XSLFAutoShape) {
            return "AUTO_SHAPE";
        }
        if (shape instanceof XSLFSimpleShape) {
            return "SIMPLE_SHAPE";
        }
        return shape.getClass().getSimpleName();
    }

    /**
     * Extracts the text content of a text shape (including paragraphs and runs with
     * styling) into a JSON-compatible map with keys {@code text} and {@code paragraphs}.
     * <p>
     * Shared by {@link #shapeToMap(XSLFShape, String, int)} (for text shapes) and
     * {@link #getTableData(String)} (for table cells, since a cell is a text shape).
     * </p>
     */
    private Map<String, Object> textShapeToMap(XSLFTextShape textShape, String showHandle) {
        Map<String, Object> textMap = new LinkedHashMap<>();
        textMap.put("text", textShape.getText());
        List<Map<String, Object>> paraList = new ArrayList<>();
        for (XSLFTextParagraph para : textShape.getTextParagraphs()) {
            List<Map<String, Object>> runList = new ArrayList<>();
            for (XSLFTextRun run : para.getTextRuns()) {
                Map<String, Object> rm = new LinkedHashMap<>();
                String rH = generateHandle("tr");
                runs.put(rH, run);
                runShow.put(rH, showHandle);
                rm.put("h", rH);
                rm.put("text", run.getRawText());
                // Font / color info for comparing and copying run styling
                Double fontSize = run.getFontSize();
                if (fontSize != null) {
                    rm.put("fontSize", fontSize);
                }
                boolean bold = run.isBold();
                rm.put("bold", bold);
                boolean italic = run.isItalic();
                rm.put("italic", italic);
                String fontFamily = run.getFontFamily();
                if (fontFamily != null) {
                    rm.put("fontFamily", fontFamily);
                }
                PaintStyle fontPaint = run.getFontColor();
                if (fontPaint instanceof PaintStyle.SolidPaint solid) {
                    java.awt.Color fontColor =
                            DrawPaint.applyColorTransform(solid.getSolidColor());
                    if (fontColor != null) {
                        rm.put("fontColor", PoiColorUtil.toHex(fontColor));
                    }
                }
                runList.add(rm);
            }
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("runs", runList);
            paraList.add(pm);
        }
        textMap.put("paragraphs", paraList);
        return textMap;
    }

    /**
     * Builds a JSON-compatible map for a shape, including position/size/rotation,
     * geometry, colors and (for text shapes) paragraphs/runs.
     */
    private Map<String, Object> shapeToMap(XSLFShape shape, String showHandle, int depth) {
        Map<String, Object> shapeMap = new LinkedHashMap<>();
        String spH = generateHandle("sp");
        shapes.put(spH, shape);
        shapeShow.put(spH, showHandle);
        shapeMap.put("h", spH);
        shapeMap.put("name", shape.getShapeName());
        shapeMap.put("shapeId", shape.getShapeId());
        shapeMap.put("shapeType", classifyShapeType(shape));
        shapeMap.put("javaClass", shape.getClass().getSimpleName());

        // Position / size / rotation (only shapes implementing PlaceableShape)
        if (shape instanceof PlaceableShape<?, ?> ps) {
            Rectangle2D anchor = ps.getAnchor();
            if (anchor != null) {
                shapeMap.put("x", anchor.getX());
                shapeMap.put("y", anchor.getY());
                shapeMap.put("width", anchor.getWidth());
                shapeMap.put("height", anchor.getHeight());
            }
            shapeMap.put("rotation", ps.getRotation());
        }

        // Geometry and colors (for simple/auto shapes)
        if (shape instanceof XSLFSimpleShape simple) {
            if (simple instanceof XSLFAutoShape auto) {
                shapeMap.put("geometry", String.valueOf(auto.getShapeType()));
            }
            java.awt.Color fill = simple.getFillColor();
            if (fill != null) {
                shapeMap.put("fillColor", PoiColorUtil.toHex(fill));
            }
            java.awt.Color line = simple.getLineColor();
            if (line != null) {
                shapeMap.put("lineColor", PoiColorUtil.toHex(line));
            }
        }
        if (shape instanceof XSLFTable) {
            shapeMap.put("table", true);
        }

        // Text content
        if (shape instanceof XSLFTextShape textShape) {
            shapeMap.putAll(textShapeToMap(textShape, showHandle));
        }

        // Nested shapes of groups (bounded depth)
        if (shape instanceof XSLFGroupShape group && depth < 3) {
            List<Map<String, Object>> subList = new ArrayList<>();
            for (XSLFShape sub : group.getShapes()) {
                subList.add(shapeToMap(sub, showHandle, depth + 1));
            }
            shapeMap.put("subShapes", subList);
        }
        return shapeMap;
    }

    /**
     * Registers a shape handle and returns the handle.
     */
    private String registerShape(XSLFShape shape, String showHandle) {
        String spH = generateHandle("sp");
        shapes.put(spH, shape);
        shapeShow.put(spH, showHandle);
        return spH;
    }

    private XSLFSlide getSlide(String slideHandle) {
        XSLFSlide slide = slides.get(slideHandle);
        if (slide == null) {
            throw new PoiUserRuntimeException("Slide not found (invalid handle): " + slideHandle);
        }
        return slide;
    }

    private XMLSlideShow getShow(String showHandle) {
        XMLSlideShow show = shows.get(showHandle);
        if (show == null) {
            throw new PoiUserRuntimeException("Presentation not found (invalid handle): " + showHandle);
        }
        return show;
    }

    private String registerSlide(XSLFSlide slide, String showHandle) {
        String sh = generateHandle("slide");
        slides.put(sh, slide);
        slideShow.put(sh, showHandle);
        return sh;
    }

    private XSLFSimpleShape asSimple(String shapeHandle) {
        XSLFShape shape = getShape(shapeHandle);
        if (!(shape instanceof XSLFSimpleShape simple)) {
            throw new PoiUserRuntimeException("Shape does not support fill/line styling: " + shapeHandle);
        }
        return simple;
    }

    private PlaceableShape<?, ?> getPlaceable(String shapeHandle) {
        XSLFShape shape = getShape(shapeHandle);
        if (!(shape instanceof PlaceableShape<?, ?> ps)) {
            throw new PoiUserRuntimeException(
                    "Shape is not placeable (cannot be moved/resized/rotated): " + shapeHandle);
        }
        return ps;
    }

    private XSLFTextRun getRun(String runHandle) {
        XSLFTextRun run = runs.get(runHandle);
        if (run == null) {
            throw new PoiUserRuntimeException("Run not found (invalid handle): " + runHandle);
        }
        return run;
    }

    private XSLFShape getShape(String shapeHandle) {
        XSLFShape shape = shapes.get(shapeHandle);
        if (shape == null) {
            throw new PoiUserRuntimeException("Shape not found (invalid handle): " + shapeHandle);
        }
        return shape;
    }

    private XSLFTextShape asTextShape(String shapeHandle) {
        XSLFShape shape = getShape(shapeHandle);
        return shape instanceof XSLFTextShape textShape ? textShape : null;
    }

    private XSLFTextShape asTextShapeChecked(String shapeHandle) {
        XSLFTextShape textShape = asTextShape(shapeHandle);
        if (textShape == null) {
            throw new PoiUserRuntimeException(
                    "Shape is not a text shape (invalid handle or no text): " + shapeHandle);
        }
        return textShape;
    }

    /**
     * Removes slide/shape/run handles belonging to a presentation.
     */
    private void removeMapped(String showHandle) {
        Set<String> slideHandles = new HashSet<>();
        slideShow.entrySet().removeIf(e -> {
            if (showHandle.equals(e.getValue())) {
                slideHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        slides.keySet().removeAll(slideHandles);

        Set<String> shapeHandles = new HashSet<>();
        shapeShow.entrySet().removeIf(e -> {
            if (showHandle.equals(e.getValue())) {
                shapeHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        shapes.keySet().removeAll(shapeHandles);

        Set<String> runHandles = new HashSet<>();
        runShow.entrySet().removeIf(e -> {
            if (showHandle.equals(e.getValue())) {
                runHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        runs.keySet().removeAll(runHandles);

        Set<String> layoutHandles = new HashSet<>();
        layoutShow.entrySet().removeIf(e -> {
            if (showHandle.equals(e.getValue())) {
                layoutHandles.add(e.getKey());
                return true;
            }
            return false;
        });
        layouts.keySet().removeAll(layoutHandles);
    }

    private String generateHandle(String prefix) {
        return prefix + "-" + handleCounter.incrementAndGet();
    }
}
