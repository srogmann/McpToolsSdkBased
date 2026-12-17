package org.rogmann.mcp2sdk.html;

import org.jsoup.nodes.Element;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The outline of an HTML document: what is where, how big it is, and how to read it.
 *
 * <h3>What an outline is for</h3>
 * <p>
 * It answers three questions in this order - <em>what kind of document is this</em>, <em>where is
 * the content</em>, <em>how do I get there</em> - and it answers them in a bounded number of
 * lines. A tree of the DOM would answer none of them: a news page has 160 wrapper elements around
 * five paragraphs, an index page has 155 teasers under 45 sections, and a documentation page has a
 * sidebar next to a page that is shorter than its own navigation.
 * </p>
 *
 * <h3>The three handles of a line</h3>
 * <ul>
 *   <li>{@code ref} - what {@code html.read} takes ({@code @meldung/div.content[2]},
 *       {@code body/div.zone[3]/ul.card-list[1]}), see {@link HtmlRefs};</li>
 *   <li>{@code fp} - the fingerprint of the node's text, checked by {@code html.read} so that a
 *       changed page is refused instead of read;</li>
 *   <li>{@code lines} - the source line span, printed only when the file has lines worth
 *       mentioning (with {@code maxLine 766k} from the statistics, no line number helps).</li>
 * </ul>
 *
 * <h3>Granularity follows the kind</h3>
 * <p>
 * The unit of a line is not always the same: on an {@code index} page it is the teaser group (with
 * two or three sample headlines and a count of the rest), on an {@code article} page it is the
 * container or the section, on a {@code docs} page it is the heading. What stays the same is the
 * promise: no more than {@code maxEntries} lines per level, nothing below {@code minChars} unless
 * it is a heading, and never more than one line per wrapper.
 * </p>
 *
 * <h3>Two views, one measurement</h3>
 * <p>
 * By default the outline is the page a reader sees: a hidden container is no content, and its text
 * counts zero. {@code {hidden: true}} prints the second view - the same tree, plus the hidden
 * containers as their own lines, measured with {@link HtmlAnalysis#textIncludingHidden(Element)}
 * instead of the page text. The statistics block above the tree stays the visible page in both
 * cases: the option answers "what is in the dialog skeletons", it does not correct the report.
 * </p>
 */
public final class HtmlOutline {

    /** Size from which a region is worth navigating by its headings (see addHeadingsAtDepth). */
    private static final int HEADINGS_MIN_CHARS = 2000;

    /** Kinds that are navigation or chrome rather than content. */
    private static final Set<String> NOISE_KINDS = Set.of(
            "nav", "header", "footer", "aside", "overlay", "link-list", "form");

    /** Options of one outline. */
    public record Options(int depth, int minChars, int maxEntries, int samples, boolean lines,
            boolean hideNoise, boolean fingerprint, String under, int maxHeadings, boolean hidden) {

        /** The defaults: three levels, 200 characters, 40 lines per level, three samples. */
        public static Options defaults() {
            return new Options(3, 200, 40, 3, false, false, true, null, 12, false);
        }
    }

    /** One line of the outline. */
    private static final class Entry {
        private Element element;
        private String ref = "";
        private String tag = "";
        private String kind = "text";
        private String head = "";
        private String fp = "";
        private int chars;
        private int line;
        private boolean noise;
        private boolean hidden;
        private final List<Entry> children = new ArrayList<>();
        private int omitted;
        private String omittedTag = "";
        private int subOmitted;
        private boolean moreHeadings;
    }

    private final HtmlAnalysis analysis;
    private final Options options;
    private final Entry root;
    private int refWidth = 30;

    /**
     * Builds the outline of a document.
     *
     * @param analysis the measured document
     * @param options  the options
     */
    public HtmlOutline(HtmlAnalysis analysis, Options options) {
        this.analysis = analysis;
        this.options = options;
        Element start;
        if (options.under() == null || options.under().isBlank()) {
            start = analysis.document().document().body();
        } else {
            start = HtmlRefs.resolve(analysis.document().document(), options.under());
        }
        this.root = build(start, 0);
        measureRefWidth(root, 0);
    }

    // ========================================================================
    // Building
    // ========================================================================

    private Entry build(Element element, int depth) {
        // the wrapper chain is one node for a reader: the line shows what is behind it
        Element target = (depth < options.depth())
                ? analysis.collapse(element, options.hidden()) : element;
        Entry entry = new Entry();
        entry.element = target;
        entry.ref = HtmlRefs.ref(target);
        entry.tag = HtmlNodes.tag(target);
        entry.chars = chars(target);
        entry.kind = HtmlNodes.kind(target, entry.chars, linkChars(target));
        entry.hidden = HtmlNodes.hidden(target);
        boolean isMain = analysis.main() != null && analysis.main().element() == target;
        entry.noise = !isMain && NOISE_KINDS.contains(entry.kind);
        entry.fp = options.fingerprint() ? HtmlRefs.fingerprint(target) : "";
        entry.line = analysis.document().lineOf(target);
        fillHead(entry, target);
        if (depth < options.depth()) {
            addChildren(entry, target, depth);
        } else {
            addHeadingsAtDepth(entry, target);
        }
        return entry;
    }

    /**
     * The text measurement this outline reports: the page text, or - with {@code {hidden: true}} -
     * the text a reader would see if the hidden containers were shown.
     *
     * @param element the element
     * @return the length in characters
     */
    private int chars(Element element) {
        return options.hidden() ? analysis.textIncludingHidden(element) : analysis.text(element);
    }

    /** The link-text measurement that belongs to {@link #chars(Element)}. */
    private int linkChars(Element element) {
        return options.hidden() ? analysis.linkCharsIncludingHidden(element)
                : analysis.linkChars(element);
    }

    private void fillHead(Entry entry, Element element) {
        if (HtmlNodes.heading(element)) {
            entry.head = HtmlNodes.normalize(element.text());
        } else {
            String heading = HtmlNodes.firstHeading(element);
            entry.head = heading.isEmpty() ? HtmlNodes.snippet(element, 64) : heading;
        }
        if (entry.head.length() > 78) {
            entry.head = entry.head.substring(0, 77).trim() + "…";
        }
    }

    private void addChildren(Entry entry, Element element, int depth) {
        Element collapsed = analysis.collapse(element, options.hidden());
        List<Element> candidates = new ArrayList<>();
        int dropped = 0;
        for (Element child : HtmlNodes.contentChildren(collapsed, options.hidden())) {
            boolean heading = HtmlNodes.heading(child);
            int chars = chars(child);
            if (!heading && chars <= 0) {
                continue;
            }
            if (!heading && chars < options.minChars()
                    && HtmlNodes.firstHeadingElement(child, 20) == null) {
                dropped++;
                continue;
            }
            candidates.add(child);
        }
        entry.subOmitted = dropped;
        if (candidates.isEmpty()) {
            return;
        }
        List<Element> kept = repetitionAware(candidates, entry);
        for (Element child : kept) {
            entry.children.add(build(child, depth + 1));
        }
    }

    /**
     * Lists the headings of a region that the depth limit would otherwise leave as one opaque
     * line: a documentation section of 30k characters is navigable by its headings, and they are
     * the only navigation the document itself defines.
     *
     * <p>
     * Small regions are skipped ({@value #HEADINGS_MIN_CHARS} characters): on an index page the
     * cards are at the depth limit and their headline is already the line's text - listing it
     * again as a heading would duplicate every card.
     * </p>
     *
     * @param entry   the entry at the depth limit
     * @param element its element
     */
    private void addHeadingsAtDepth(Entry entry, Element element) {
        if (entry.chars < HEADINGS_MIN_CHARS) {
            return;
        }
        List<Element> headings = new ArrayList<>();
        // one traversal by the selector: a breadth-first walk needs a scan budget, and a chat or
        // application DOM is deep and wide enough to exhaust it long before the first heading
        for (Element heading : element.select("h1, h2, h3, h4, h5, h6")) {
            if (!options.hidden() && HtmlNodes.hidden(heading)) {
                continue;
            }
            if (HtmlNodes.normalize(heading.text()).isEmpty()) {
                continue;
            }
            if (headings.size() >= options.maxHeadings()) {
                entry.moreHeadings = true;
                break;
            }
            headings.add(heading);
        }
        for (Element heading : headings) {
            entry.children.add(build(heading, options.depth()));
        }
    }

    /**
     * Applies the two width limits: a run of same-shaped siblings (a teaser list) collapses to
     * {@code samples} lines plus a count, and a broad level keeps at most {@code maxEntries}
     * lines - the rest is counted, never silently dropped.
     */
    private List<Element> repetitionAware(List<Element> candidates, Entry entry) {
        if (candidates.size() > options.samples() + 2) {
            String signature = signature(candidates.get(0));
            int same = 0;
            for (Element candidate : candidates) {
                if (signature(candidate).equals(signature)) {
                    same++;
                }
            }
            if (same * 10 >= candidates.size() * 8) {
                List<Element> kept = new ArrayList<>(candidates.subList(0,
                        Math.min(options.samples(), candidates.size())));
                entry.omitted = candidates.size() - kept.size();
                entry.omittedTag = HtmlNodes.tag(candidates.get(0));
                return kept;
            }
        }
        if (candidates.size() > options.maxEntries()) {
            List<Element> kept = new ArrayList<>(candidates.subList(0, options.maxEntries()));
            entry.omitted = candidates.size() - kept.size();
            entry.omittedTag = HtmlNodes.tag(candidates.get(options.maxEntries() - 1));
            return kept;
        }
        return candidates;
    }

    private static String signature(Element element) {
        return HtmlNodes.tag(element) + "|" + element.className();
    }

    private void measureRefWidth(Entry entry, int depth) {
        if (depth <= 2) {
            refWidth = Math.max(refWidth, Math.min(46, entry.ref.length()));
        }
        for (Entry child : entry.children) {
            measureRefWidth(child, depth + 1);
        }
    }

    // ========================================================================
    // Rendering
    // ========================================================================

    /**
     * The outline as text: the statistics block, then one line per node.
     *
     * @return the text, without a trailing newline
     */
    public String toText() {
        StringBuilder sb = new StringBuilder(analysis.toText());
        sb.append("\n\noutline  depth=").append(options.depth()).append(" minChars=")
                .append(options.minChars()).append(" maxEntries=").append(options.maxEntries());
        if (options.hidden()) {
            sb.append("  (hidden containers listed: their text is what a reader would see if"
                    + " they were shown, it is not part of the page text above)");
        }
        if (options.lines()) {
            sb.append("  (lines printed; check maxLine above before using them)");
        }
        sb.append('\n');
        if (root.children.isEmpty()) {
            appendEntry(sb, root, 0);
            sb.append("  (no content-bearing elements below this node)\n");
        } else {
            for (Entry child : root.children) {
                appendEntry(sb, child, 0);
            }
            if (root.subOmitted > 0) {
                // the root's own line is not printed, so its count of dropped children has to be
                // printed here - with its own wording, so it is not mistaken for a child's note
                sb.append("  + ").append(root.subOmitted)
                        .append(" small top-level elements below ").append(options.minChars())
                        .append(" chars not listed\n");
            }
        }
        String hint = readHint();
        if (!hint.isEmpty()) {
            sb.append('\n').append(hint);
        }
        return sb.toString().stripTrailing();
    }

    /**
     * The outline without the tree: the statistics block plus the main region and its direct
     * children - the "should I read this at all" answer.
     *
     * @return the text, without a trailing newline
     */
    public String toBrief() {
        StringBuilder sb = new StringBuilder(analysis.toText());
        sb.append('\n');
        if (root.children.isEmpty()) {
            appendEntry(sb, root, 0);
            sb.append("  (no content-bearing elements below this node)\n");
        } else {
            for (Entry child : root.children) {
                appendEntry(sb, child, 0);
            }
        }
        if (root.omitted > 0) {
            sb.append("  + ").append(root.omitted)
                    .append(" further <").append(root.omittedTag).append(">\n");
        }
        String hint = readHint();
        if (!hint.isEmpty()) {
            sb.append('\n').append(hint);
        }
        return sb.toString().stripTrailing();
    }

    /**
     * The outline as nested data (for {@code {json: true}}).
     *
     * @return a map with the statistics and the entry tree
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("stats", analysis.toMap());
        map.put("depth", options.depth());
        map.put("minChars", options.minChars());
        map.put("maxEntries", options.maxEntries());
        map.put("hidden", options.hidden());
        map.put("root", entryMap(root));
        map.put("hint", readHint());
        return map;
    }

    private Map<String, Object> entryMap(Entry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ref", entry.ref);
        map.put("tag", entry.tag);
        map.put("kind", entry.kind);
        map.put("chars", entry.chars);
        map.put("head", entry.head);
        if (!entry.fp.isEmpty()) {
            map.put("fp", entry.fp);
        }
        if (entry.line > 0) {
            map.put("line", entry.line);
        }
        if (entry.hidden) {
            map.put("hidden", true);
        }
        if (entry.subOmitted > 0) {
            map.put("smallOmitted", entry.subOmitted);
        }
        if (entry.omitted > 0) {
            map.put("omitted", entry.omitted);
            map.put("omittedTag", entry.omittedTag);
        }
        List<Object> children = new ArrayList<>();
        for (Entry child : entry.children) {
            children.add(entryMap(child));
        }
        map.put("children", children);
        return map;
    }

    private void appendEntry(StringBuilder sb, Entry entry, int depth) {
        if (entry.noise && options.hideNoise()) {
            return;
        }
        sb.append("  ".repeat(depth));
        sb.append(pad(entry.ref, refWidth)).append("  ");
        sb.append(pad(entry.tag, 8)).append(' ');
        sb.append(lpad(HtmlFormat.chars(entry.chars), 6)).append("  ");
        sb.append(pad(entry.kind, 9));
        if (!entry.head.isEmpty()) {
            sb.append(' ').append(HtmlNodes.heading(entry.element) ? "\"" + entry.head + "\""
                    : entry.head);
        }
        if (!entry.fp.isEmpty()) {
            sb.append("  fp ").append(entry.fp);
        }
        if (options.lines() && entry.line > 0) {
            sb.append("  line ").append(entry.line);
        }
        if (entry.hidden) {
            sb.append("  [hidden]");
        }
        if (entry.noise) {
            sb.append("  [noise]");
        }
        sb.append('\n');
        for (Entry child : entry.children) {
            appendEntry(sb, child, depth + 1);
        }
        if (entry.omitted > 0) {
            sb.append("  ".repeat(depth + 1)).append("+ ").append(entry.omitted)
                    .append(" more <").append(entry.omittedTag).append(">  (html.links /"
                            + " html.outline({under: '").append(entry.ref).append("', depth: ")
                    .append(options.depth() + 1).append("}))\n");
        }
        if (entry.subOmitted > 0) {
            sb.append("  ".repeat(depth + 1)).append("+ ").append(entry.subOmitted)
                    .append(" small elements below ").append(options.minChars())
                    .append(" chars not listed\n");
        }
        if (entry.moreHeadings) {
            sb.append("  ".repeat(depth + 1)).append("+ more headings (raise {maxHeadings},"
                    + " currently ").append(options.maxHeadings()).append(")\n");
        }
    }

    /**
     * The one line that turns the outline into an action: which call reads the content.
     */
    private String readHint() {
        if (analysis.main() == null || mainIsCovered()) {
            return "";
        }
        return "read: html.read(src, '" + analysis.main().ref() + "')  - the main region ("
                + HtmlFormat.chars(analysis.main().chars()) + " chars) is not in the tree above;"
                + " widen depth or use {under: '" + analysis.main().ref() + "'}";
    }

    /**
     * True when the main region is already in the tree (or <em>is</em> the tree's root) - only
     * then would the read hint be noise: the model can see the reference it should call.
     */
    private boolean mainIsCovered() {
        String mainRef = analysis.main().ref();
        return covers(root.ref, mainRef) || contains(root, mainRef);
    }

    private static boolean contains(Entry entry, String ref) {
        for (Entry child : entry.children) {
            if (covers(child.ref, ref) || contains(child, ref)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when an entry's reference is the main region or sits inside it: an outline that shows
     * the article below {@code @main-content} has covered it, and the read hint would only repeat
     * what the caller can see.
     */
    private static boolean covers(String entryRef, String mainRef) {
        return entryRef.equals(mainRef) || entryRef.startsWith(mainRef + "/");
    }

    private static String pad(String text, int width) {
        if (text.length() >= width) {
            return text;
        }
        return text + " ".repeat(width - text.length());
    }

    private static String lpad(String text, int width) {
        if (text.length() >= width) {
            return text;
        }
        return " ".repeat(width - text.length()) + text;
    }
}
