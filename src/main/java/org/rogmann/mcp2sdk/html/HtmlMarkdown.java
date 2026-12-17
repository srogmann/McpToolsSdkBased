package org.rogmann.mcp2sdk.html;

import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Turns an HTML subtree into Markdown.
 *
 * <p>
 * The output is written for a reader that will not see the page: structure first (headings,
 * paragraphs, lists, code, tables), decoration never. What the renderer deliberately does not do is
 * reproduce a layout - no alignment tables, no image galleries, no menus. Elements the module
 * considers machinery ({@link HtmlNodes#ignored(Element)}) are dropped, hidden subtrees with them.
 * </p>
 *
 * <h3>Tables</h3>
 * <p>
 * A table becomes a GFM pipe table when it is a plain grid. As soon as a cell spans
 * ({@code colspan}, {@code rowspan}) or contains a nested table, the grid cannot be expressed and
 * the rows are written one per line as {@code - cell | cell | …} - a table shape that is wrong is
 * worse than a list that is honest.
 * </p>
 *
 * <h3>Links</h3>
 * <p>
 * Relative targets are resolved against {@code baseUrl} (or the document's own base). Without a
 * base they stay relative and are printed as they are: the caller may have read the page from a
 * file, and inventing a host would be a fact nobody can check.
 * </p>
 */
public final class HtmlMarkdown {

    /** Elements whose text is inline content, never a block. */
    private static final Set<String> INLINE_TAGS = Set.of(
            "a", "abbr", "b", "bdi", "bdo", "br", "cite", "code", "data", "dfn", "em", "i",
            "img", "kbd", "mark", "q", "s", "samp", "small", "span", "strong", "sub", "sup",
            "time", "u", "var", "wbr", "del", "ins", "font", "big", "tt", "strike");

    /**
     * Options of one conversion.
     *
     * @param keepLinks     true to keep links as {@code [text](url)}
     * @param keepImages    true to keep images as {@code ![alt](src)}
     * @param baseUrl       base for relative targets, or {@code null}
     * @param maxChars      ceiling of the result (not used by the renderer itself)
     * @param includeHidden true to render hidden subtrees - the second measurement
     *                      ({@code html.read(…, {hidden: true})}), never the default
     */
    public record Options(boolean keepLinks, boolean keepImages, String baseUrl, int maxChars,
            boolean includeHidden) {

        /** The defaults: links and images kept, no base, no ceiling, hidden dropped. */
        public static Options defaults() {
            return new Options(true, true, null, Integer.MAX_VALUE, false);
        }
    }

    private final Options options;
    private final StringBuilder out = new StringBuilder();

    private HtmlMarkdown(Options options) {
        this.options = options;
    }

    /**
     * Renders an element and its subtree.
     *
     * @param root    the element
     * @param options the options
     * @return the Markdown text
     */
    public static String render(Element root, Options options) {
        HtmlMarkdown markdown = new HtmlMarkdown(options);
        if (root == null) {
            return "";
        }
        if (HtmlNodes.block(root) || HtmlNodes.heading(root)) {
            markdown.block(root);
        } else {
            markdown.blocks(root.childNodes());
        }
        return markdown.finish();
    }

    /**
     * Renders a list of sibling elements as one document (used by {@code html.read} with a
     * {@code to} reference or a section).
     *
     * @param nodes   the nodes in document order
     * @param options the options
     * @return the Markdown text
     */
    public static String renderRange(List<? extends Node> nodes, Options options) {
        HtmlMarkdown markdown = new HtmlMarkdown(options);
        markdown.blocks(new ArrayList<Node>(nodes));
        return markdown.finish();
    }

    /**
     * Plain text of an element: the text flow without Markdown markup, structure lost on purpose.
     *
     * <p>
     * The visibility rules are the ones of this module: hidden subtrees are no page text. They are
     * included only when the caller asks for the second view ({@code {hidden: true}}) - which is
     * also what makes the two {@code as} modes agree: before, {@code as: 'text'} returned the text
     * of a hidden container while {@code as: 'markdown'} returned nothing for the same node.
     * </p>
     *
     * @param root          the element
     * @param includeHidden true to read the document as if the hidden containers were shown
     * @return the normalized text
     */
    public static String text(Element root, boolean includeHidden) {
        if (root == null) {
            return "";
        }
        if (includeHidden) {
            return HtmlNodes.normalize(root.text());
        }
        StringBuilder sb = new StringBuilder();
        appendText(root, sb);
        return HtmlNodes.normalize(sb.toString());
    }

    /**
     * Appends the text of a node and its subtree, skipping machinery and hidden subtrees.
     *
     * @param node the node
     * @param sb   the buffer
     */
    private static void appendText(Node node, StringBuilder sb) {
        if (node instanceof TextNode textNode) {
            sb.append(textNode.getWholeText());
            return;
        }
        if (!(node instanceof Element element)) {
            return;
        }
        if (HtmlNodes.ignored(element) || HtmlNodes.hidden(element)) {
            return;
        }
        // a block separates the words before and after it; the normalizer collapses the spaces
        boolean block = HtmlNodes.block(element) || HtmlNodes.heading(element);
        if (block) {
            sb.append(' ');
        }
        for (Node child : element.childNodes()) {
            appendText(child, sb);
        }
        if (block) {
            sb.append(' ');
        }
    }

    // ========================================================================
    // Blocks
    // ========================================================================

    private void blocks(List<Node> nodes) {
        for (Node node : nodes) {
            if (node instanceof TextNode textNode) {
                String text = HtmlNodes.normalize(textNode.getWholeText());
                if (!text.isEmpty()) {
                    paragraph(text);
                }
            } else if (node instanceof Element element) {
                block(element);
            }
        }
    }

    /**
     * True when an element is to be skipped because it is hidden - which depends on the option.
     *
     * <p>
     * The default render is the page a reader sees, so a hidden subtree is dropped;
     * {@code {hidden: true}} renders what is in the HTML. One predicate for the four places that
     * ask ({@code block}, list items, the block-child probe, inline content), so the two views
     * cannot drift apart.
     * </p>
     *
     * @param element the element
     * @return true if the element is hidden and hidden content was not asked for
     */
    private boolean hidden(Element element) {
        return !options.includeHidden() && HtmlNodes.hidden(element);
    }

    private void block(Element element) {
        if (HtmlNodes.ignored(element) || hidden(element)) {
            return;
        }
        String tag = HtmlNodes.tag(element);
        if (HtmlNodes.heading(element)) {
            String text = inline(element);
            if (!text.isEmpty()) {
                paragraph("#".repeat(Math.max(1, Math.min(6, HtmlNodes.headingLevel(element))))
                        + " " + text.replace("\n", " "));
            }
            return;
        }
        switch (tag) {
            case "p", "figcaption", "caption", "summary", "address", "legend" -> paragraph(inline(element));
            case "pre" -> codeBlock(element);
            case "blockquote" -> quote(element);
            case "ul", "ol" -> list(element, "", "ol".equals(tag));
            case "dl" -> definitionList(element);
            case "table" -> table(element);
            case "hr" -> paragraph("---");
            case "br" -> out.append('\n');
            case "dt", "dd" -> paragraph(inline(element));
            default -> {
                if (hasBlockChild(element)) {
                    blocks(element.childNodes());
                } else {
                    paragraph(inline(element));
                }
            }
        }
    }

    private void paragraph(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        blank();
        out.append(text.strip());
        blank();
    }

    private void blank() {
        int trailing = 0;
        int length = out.length();
        while (length - trailing > 0 && out.charAt(length - trailing - 1) == '\n') {
            trailing++;
        }
        if (trailing == 0) {
            out.append("\n\n");
        } else if (trailing == 1) {
            out.append('\n');
        }
    }

    private void codeBlock(Element pre) {
        String code = pre.wholeText();
        if (code.isBlank()) {
            return;
        }
        blank();
        out.append("```").append(languageOf(pre)).append('\n');
        out.append(code.stripTrailing()).append('\n');
        out.append("```");
        blank();
    }

    /**
     * The language of a code block: the class of the {@code <pre>} or of its {@code <code>}
     * ({@code language-js}, {@code lang-js}, {@code highlight-js}, {@code brush:js}) or the
     * {@code data-language}/{@code data-lang} attribute that the Shiki-style highlighters write.
     *
     * @param pre the {@code <pre>} element
     * @return the language name, or an empty string
     */
    private static String languageOf(Element pre) {
        Element code = pre.selectFirst("code");
        for (Element candidate : List.of(pre, code == null ? pre : code)) {
            for (String attribute : List.of("data-language", "data-lang", "data-code-language")) {
                String value = candidate.attr(attribute).trim();
                if (!value.isEmpty() && value.matches("[A-Za-z0-9+#._-]{1,24}")) {
                    return value.toLowerCase(Locale.ROOT);
                }
            }
            for (String part : candidate.className().split("\\s+")) {
                String lower = part.toLowerCase(Locale.ROOT);
                for (String prefix : new String[] {"language-", "lang-", "highlight-", "brush:"}) {
                    if (lower.startsWith(prefix) && lower.length() > prefix.length()) {
                        return lower.substring(prefix.length());
                    }
                }
            }
        }
        return "";
    }

    private void quote(Element blockquote) {
        HtmlMarkdown inner = new HtmlMarkdown(options);
        inner.blocks(blockquote.childNodes());
        String text = inner.finish();
        if (text.isEmpty()) {
            return;
        }
        blank();
        for (String line : text.split("\n", -1)) {
            out.append(line.isEmpty() ? ">" : "> " + line).append('\n');
        }
        blank();
    }

    private void list(Element list, String indent, boolean ordered) {
        int index = 1;
        for (Element item : list.children()) {
            if (!"li".equals(HtmlNodes.tag(item)) || hidden(item)) {
                continue;
            }
            List<Element> nested = new ArrayList<>();
            for (Element child : item.children()) {
                String childTag = HtmlNodes.tag(child);
                if ("ul".equals(childTag) || "ol".equals(childTag) || "dl".equals(childTag)) {
                    nested.add(child);
                }
            }
            String content = inlineNodes(item.childNodes(), true).replace("\n", " ").strip();
            out.append(indent).append(ordered ? (index++) + ". " : "- ").append(content).append('\n');
            for (Element sub : nested) {
                String subTag = HtmlNodes.tag(sub);
                if ("dl".equals(subTag)) {
                    definitionList(sub, indent + "  ");
                } else {
                    list(sub, indent + "  ", "ol".equals(subTag));
                }
            }
        }
        blank();
    }

    private void definitionList(Element list) {
        definitionList(list, "");
    }

    private void definitionList(Element list, String indent) {
        String term = "";
        for (Element child : list.children()) {
            String tag = HtmlNodes.tag(child);
            if ("dt".equals(tag)) {
                term = inline(child).replace("\n", " ").strip();
                if (!term.isEmpty()) {
                    out.append(indent).append("**").append(term).append("**\n");
                }
            } else if ("dd".equals(tag)) {
                String definition = inline(child).replace("\n", " ").strip();
                if (!definition.isEmpty()) {
                    out.append(indent).append("- ").append(definition).append('\n');
                }
            }
        }
        blank();
    }

    private void table(Element table) {
        List<Element> rows = table.select("tr");
        if (rows.isEmpty()) {
            blocks(table.childNodes());
            return;
        }
        boolean simple = true;
        int columns = 0;
        List<List<String>> cells = new ArrayList<>();
        for (Element row : rows) {
            List<String> rowCells = new ArrayList<>();
            for (Element cell : row.children()) {
                String tag = HtmlNodes.tag(cell);
                if (!"td".equals(tag) && !"th".equals(tag)) {
                    continue;
                }
                if (cell.hasAttr("colspan") || cell.hasAttr("rowspan")
                        || !cell.select("table").isEmpty()) {
                    simple = false;
                }
                rowCells.add(inline(cell).replace("\n", " ").replace("|", "\\|").strip());
            }
            columns = Math.max(columns, rowCells.size());
            cells.add(rowCells);
        }
        if (columns == 0) {
            return;
        }
        blank();
        if (!simple) {
            for (List<String> row : cells) {
                out.append("- ").append(String.join(" | ", row)).append('\n');
            }
            blank();
            return;
        }
        List<String> header = cells.get(0);
        appendRow(header, columns);
        List<String> separator = new ArrayList<>();
        for (int i = 0; i < columns; i++) {
            separator.add("---");
        }
        appendRow(separator, columns);
        for (int i = 1; i < cells.size(); i++) {
            appendRow(cells.get(i), columns);
        }
        blank();
    }

    private void appendRow(List<String> cells, int columns) {
        out.append('|');
        for (int i = 0; i < columns; i++) {
            String cell = (i < cells.size()) ? cells.get(i) : "";
            out.append(' ').append(cell).append(" |");
        }
        out.append('\n');
    }

    private boolean hasBlockChild(Element element) {
        for (Element child : element.children()) {
            if (HtmlNodes.ignored(child) || hidden(child)) {
                continue;
            }
            if (HtmlNodes.block(child) || HtmlNodes.heading(child) || "table".equals(
                    HtmlNodes.tag(child))) {
                return true;
            }
        }
        return false;
    }

    // ========================================================================
    // Inline
    // ========================================================================

    private String inline(Element element) {
        return inlineNodes(element.childNodes(), false);
    }

    private String inlineNodes(List<Node> nodes, boolean skipLists) {
        StringBuilder sb = new StringBuilder();
        for (Node node : nodes) {
            String text = inlineNode(node, skipLists);
            if (!text.isEmpty()) {
                sb.append(text);
            }
        }
        return sb.toString().strip();
    }

    private String inlineNode(Node node, boolean skipLists) {
        if (node instanceof TextNode textNode) {
            // collapse, do not trim: the space between text and the next inline element is content
            return escape(HtmlNodes.collapse(textNode.getWholeText()));
        }
        if (!(node instanceof Element element)) {
            return "";
        }
        if (HtmlNodes.ignored(element) || hidden(element)) {
            return "";
        }
        String tag = HtmlNodes.tag(element);
        if (skipLists && ("ul".equals(tag) || "ol".equals(tag) || "dl".equals(tag))) {
            return "";
        }
        switch (tag) {
            case "a" -> {
                return link(element);
            }
            case "img" -> {
                if (!options.keepImages()) {
                    return "";
                }
                String src = resolve(element.attr("src"));
                String alt = element.attr("alt");
                return src.isEmpty() ? "" : "![" + alt + "](" + src + ")";
            }
            case "br" -> {
                return "\n";
            }
            case "b", "strong" -> {
                return wrap(inline(element), "**");
            }
            case "i", "em" -> {
                return wrap(inline(element), "*");
            }
            case "del", "s", "strike" -> {
                return wrap(inline(element), "~~");
            }
            case "code", "kbd", "samp", "tt" -> {
                String code = HtmlNodes.normalize(element.text());
                return code.isEmpty() ? "" : "`" + code + "`";
            }
            case "sup", "sub", "u", "mark", "ins", "span", "small", "big", "font", "abbr",
                 "cite", "q", "time", "data", "var", "bdi", "bdo", "dfn" -> {
                return inline(element);
            }
            default -> {
                return INLINE_TAGS.contains(tag) ? inline(element) : " " + inline(element) + " ";
            }
        }
    }

    private String link(Element element) {
        String text = inline(element).replace("\n", " ").strip();
        String href = element.attr("href").trim();
        if (href.isEmpty() || !options.keepLinks()) {
            return text;
        }
        if (href.startsWith("#")) {
            return text;
        }
        String url = resolve(href);
        if (text.isEmpty()) {
            return url;
        }
        if (text.equals(url) || text.equals(href)) {
            return url;
        }
        return "[" + text + "](" + url + ")";
    }

    private static String wrap(String text, String marker) {
        if (text.isEmpty()) {
            return "";
        }
        return marker + text + marker;
    }

    private static String escape(String text) {
        if (text.indexOf('\\') < 0) {
            return text;
        }
        return text.replace("\\", "\\\\");
    }

    private String resolve(String target) {
        if (target == null || target.isEmpty()) {
            return "";
        }
        String lower = target.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("mailto:") || lower.startsWith("data:")
                || lower.startsWith("ftp://")) {
            return target;
        }
        String base = options.baseUrl();
        if (base == null || base.isBlank()) {
            return target;
        }
        try {
            return new URI(base).resolve(target).toString();
        } catch (URISyntaxException | IllegalArgumentException e) {
            return target;
        }
    }

    private String finish() {
        String text = out.toString().replaceAll("[ \\t]+\\n", "\n");
        text = text.replaceAll("\\n{3,}", "\n\n").strip();
        int max = options.maxChars();
        if (text.length() > max) {
            int omitted = text.length() - max;
            text = text.substring(0, max).stripTrailing()
                    + "\n\n[truncated: " + omitted + " more characters - raise {maxChars}, or read"
                    + " a smaller ref]";
        }
        return text;
    }
}
