package org.rogmann.mcp2sdk.html;

import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The element vocabulary of the {@code html} module: which elements carry content, which are
 * machinery, and what an element is semantically.
 *
 * <p>
 * The sets are written out instead of asked from the parser ({@code Tag.isBlock()} and friends)
 * on purpose: they are part of the module's contract, they are the same sets the {@code markdown}
 * renderer, the outline and the statistics use, and a change here is a change that can be read in
 * one place. It also keeps the module independent of jsoup's internal element table.
 * </p>
 */
public final class HtmlNodes {

    /**
     * Elements whose content is never page text: machinery, styling, fallbacks for browsers
     * without script, and form controls whose labels are UI instead of prose.
     */
    private static final Set<String> IGNORED = Set.of(
            "script", "style", "head", "meta", "link", "title", "template", "noscript",
            "svg", "canvas", "iframe", "object", "embed", "map", "area",
            "input", "select", "option", "optgroup", "textarea", "button", "datalist",
            "source", "track", "param", "base");

    /** Elements that start a new block in the rendered text and in the markdown output. */
    private static final Set<String> BLOCK = Set.of(
            "address", "article", "aside", "blockquote", "body", "caption", "details", "dialog",
            "dd", "div", "dl", "dt", "fieldset", "figcaption", "figure", "footer", "form",
            "h1", "h2", "h3", "h4", "h5", "h6", "header", "hgroup", "hr", "html", "legend",
            "li", "main", "menu", "nav", "ol", "p", "pre", "section", "summary", "table",
            "tbody", "td", "tfoot", "th", "thead", "tr", "ul", "video", "audio", "picture");

    /** Heading levels. */
    private static final Set<String> HEADINGS = Set.of("h1", "h2", "h3", "h4", "h5", "h6");

    private HtmlNodes() {
        // Container class
    }

    /**
     * True for elements whose content is not page text (see {@link #IGNORED}).
     *
     * @param element the element
     * @return true if the element and its subtree are machinery
     */
    public static boolean ignored(Element element) {
        return element != null && IGNORED.contains(tag(element));
    }

    /**
     * True for elements hidden by HTML or CSS: {@code hidden}, {@code aria-hidden="true"},
     * {@code display:none} or {@code visibility:hidden}.
     *
     * <p>
     * A hidden subtree is no page text: the measurement reports its size and what it contains
     * ({@code HtmlAnalysis.hiddenText()}, {@code hiddenForms()}, {@code hiddenFields()}), but it
     * never counts as content of the document.
     * </p>
     *
     * @param element the element
     * @return true if the element is hidden by HTML or CSS
     */
    public static boolean hidden(Element element) {
        if (element == null) {
            return false;
        }
        if (element.hasAttr("hidden") || "true".equalsIgnoreCase(element.attr("aria-hidden"))) {
            return true;
        }
        String style = element.attr("style").toLowerCase(Locale.ROOT).replace(" ", "");
        return style.contains("display:none") || style.contains("visibility:hidden");
    }

    /**
     * True for a block-level element (see {@link #BLOCK}).
     *
     * @param element the element
     * @return true if the element starts a block
     */
    public static boolean block(Element element) {
        return element != null && BLOCK.contains(tag(element));
    }

    /** True for {@code h1}..{@code h6}. */
    public static boolean heading(Element element) {
        return element != null && HEADINGS.contains(tag(element));
    }

    /** Heading level of {@code h1}..{@code h6}, or {@code 0}. */
    public static int headingLevel(Element element) {
        if (!heading(element)) {
            return 0;
        }
        return tag(element).charAt(1) - '0';
    }

    /** True for a link with an {@code href}. */
    public static boolean link(Element element) {
        return element != null && "a".equals(tag(element)) && element.hasAttr("href")
                && !element.attr("href").isBlank();
    }

    /** Lower-case tag name, or an empty string. */
    public static String tag(Element element) {
        return (element == null) ? "" : element.tagName().toLowerCase(Locale.ROOT);
    }

    // ========================================================================
    // Semantic kind
    // ========================================================================

    /**
     * The semantic kind of an element as the outline reports it: what a reader would call the
     * thing, not what the DOM says.
     *
     * <p>
     * The answer is a claim with evidence: {@code main}/{@code nav}/{@code header}/{@code footer}/
     * {@code aside} come from the semantic tags, {@code overlay} from {@code <dialog>} or
     * {@code role=dialog}, {@code form}/{@code table}/{@code list} from the content, and
     * {@code link-list} from a link density above {@value #LINK_LIST_DENSITY}. Everything else is
     * {@code text}.
     * </p>
     *
     * @param element     the element
     * @param textChars   its text length
     * @param linkChars   its link text length
     * @return the kind
     */
    public static String kind(Element element, int textChars, int linkChars) {
        String tag = tag(element);
        switch (tag) {
            case "main":
                return "main";
            case "article":
                return "article";
            case "nav":
                return "nav";
            case "header":
                // a page header is chrome; a header that carries the h1 (a hero, the head of an
                // article) is content - and a page without <main> may have nothing else
                return (insideContent(element) || carriesHeadline(element)) ? "text" : "header";
            case "footer":
                return "footer";
            case "aside":
                return "aside";
            case "dialog":
                return "overlay";
            case "form":
                return "form";
            case "table":
                return "table";
            case "ul":
            case "ol":
            case "dl":
                return "list";
            case "pre":
                return "code";
            default:
                break;
        }
        String role = element.attr("role").toLowerCase(Locale.ROOT);
        switch (role) {
            case "dialog", "alertdialog" -> {
                return "overlay";
            }
            case "main" -> {
                return "main";
            }
            case "navigation" -> {
                return "nav";
            }
        }
        String inherited = inheritedKind(element);
        if (inherited != null) {
            return inherited;
        }
        if (textChars > 0 && linkChars * 100L >= (long) textChars * LINK_LIST_DENSITY) {
            return "link-list";
        }
        return "text";
    }

    /**
     * The chrome kind an element inherits from a semantic ancestor: everything inside a
     * {@code <nav>}, a page {@code <header>}, a {@code <footer>}, an {@code <aside>} or a
     * {@code <dialog>} is part of that chrome, whatever its own tag is.
     *
     * <p>
     * Without this, a menu made of {@code <div>}s is reported as ordinary text - a documentation
     * page then starts its outline with a dump of the navigation, and neither {@code [noise]} nor
     * {@code {noise: 'hide'}} can reach it.
     * </p>
     *
     * <p>
     * The nearest semantic ancestor wins, with one exception: a {@code <header>} inside an
     * {@code <article>} or {@code <main>} carries the headline of the content, not the chrome of
     * the page, so it inherits nothing. A {@code <nav>}/{@code <aside>} inside content keeps its
     * kind - a sidebar next to an article is still a sidebar.
     * </p>
     *
     * @param element the element
     * @return the inherited kind, or {@code null}
     */
    /**
     * True when an {@code <article>} or a {@code <main>} is an ancestor of the element.
     *
     * @param element the element
     * @return true if the element sits inside the content region of the document
     */
    /**
     * True when the element contains an {@code <h1>}: the headline of a hero section or of an
     * article. Such a header is content, not chrome - a landing page without {@code <main>} would
     * otherwise lose its own statement as soon as {@code {noise: 'hide'}} is used.
     *
     * @param element the element
     * @return true if the element carries a first-level heading
     */
    private static boolean carriesHeadline(Element element) {
        return element.selectFirst("h1") != null;
    }

    private static boolean insideContent(Element element) {
        Element parent = element.parent();
        int guard = 0;
        while (parent != null && guard++ < 64) {
            String tag = tag(parent);
            if ("article".equals(tag) || "main".equals(tag)) {
                return true;
            }
            parent = parent.parent();
        }
        return false;
    }

    private static String inheritedKind(Element element) {
        Element parent = element.parent();
        String candidate = null;
        while (parent != null) {
            String tag = tag(parent);
            if ("article".equals(tag) || "main".equals(tag)) {
                // the content region: a header here belongs to the content, not to the chrome
                return "header".equals(candidate) ? null : candidate;
            }
            if (candidate == null) {
                switch (tag) {
                    case "nav" -> candidate = "nav";
                    case "footer" -> candidate = "footer";
                    case "aside" -> candidate = "aside";
                    case "dialog" -> candidate = "overlay";
                    case "form" -> candidate = "form";
                    case "header" -> {
                        // the same exception as in kind(): a hero header is content
                        if (!carriesHeadline(parent)) {
                            candidate = "header";
                        }
                    }
                    default -> {
                        // not a semantic element
                    }
                }
            }
            parent = parent.parent();
        }
        return candidate;
    }

    /** Link density (percent of the text that sits in links) at which a container is a link list. */
    public static final int LINK_LIST_DENSITY = 75;

    // ========================================================================
    // Text measurement
    // ========================================================================

    /**
     * Length of the element's own text with runs of whitespace collapsed and the ends trimmed.
     *
     * @param element the element
     * @return the length in characters
     */
    public static int ownTextChars(Element element) {
        int sum = 0;
        for (Node node : element.childNodes()) {
            if (node instanceof TextNode textNode) {
                sum += normalize(textNode.getWholeText()).length();
            }
        }
        return sum;
    }

    /**
     * Collapses runs of whitespace into single spaces, keeping one space where the text had
     * whitespace at an edge.
     *
     * <p>
     * This is the variant for <em>inline</em> rendering. A text node {@code "mit "} in front of an
     * {@code <a>} loses its separating space under a trimming normalizer, and the sentence becomes
     * {@code "Erster Absatz miteinem Link"} - the bug that made a test fail once and would do it
     * again. Block-level text uses {@link #normalize(String)}, which trims.
     * </p>
     *
     * @param text the raw text
     * @return the collapsed text
     */
    public static String collapse(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        boolean space = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isSpace(c)) {
                space = true;
                continue;
            }
            if (space) {
                sb.append(' ');
                space = false;
            }
            sb.append(c);
        }
        if (space) {
            sb.append(' ');
        }
        return sb.toString();
    }

    /**
     * Collapses runs of whitespace into single spaces and trims the ends.
     *
     * @param text the raw text
     * @return the normalized text
     */
    public static String normalize(String text) {
        return collapse(text).strip();
    }

    /**
     * True for the characters the module treats as whitespace between words.
     *
     * @param c the character
     * @return true for space, tab, line breaks, the no-break space, form feed and the zero width
     *         space
     */
    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u00A0' || c == '\f'
                || c == '\u200B';
    }

    /**
     * The first {@code max} characters of an element's text, with an ellipsis marker.
     *
     * @param element the element
     * @param max     maximum length
     * @return the snippet, empty when the element has no text
     */
    public static String snippet(Element element, int max) {
        String text = normalize(element.text());
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, Math.max(0, max - 1)).trim() + "…";
    }

    /**
     * The text of the first heading inside an element (not descending into ignored subtrees).
     *
     * @param element the element
     * @return the heading text, or an empty string
     */
    public static String firstHeading(Element element) {
        Element found = firstHeadingElement(element, 40);
        return (found == null) ? "" : normalize(found.text());
    }

    /**
     * The first heading element inside an element, breadth-first and bounded.
     *
     * @param element the element
     * @param maxScan maximum number of elements to inspect
     * @return the heading element, or {@code null}
     */
    public static Element firstHeadingElement(Element element, int maxScan) {
        if (element == null) {
            return null;
        }
        if (heading(element)) {
            return element;
        }
        List<Element> queue = new ArrayList<>();
        queue.add(element);
        int scanned = 0;
        for (int i = 0; i < queue.size() && scanned < maxScan; i++) {
            Element current = queue.get(i);
            for (Element child : current.children()) {
                if (ignored(child)) {
                    continue;
                }
                scanned++;
                if (heading(child) && !normalize(child.text()).isEmpty()) {
                    return child;
                }
                queue.add(child);
            }
        }
        return null;
    }

    /**
     * Element children that carry content (ignored and hidden subtrees removed).
     *
     * @param element the parent
     * @return the visible element children
     */
    public static List<Element> contentChildren(Element element) {
        return contentChildren(element, false);
    }

    /**
     * Element children that carry content; machinery is always removed.
     *
     * @param element       the parent
     * @param includeHidden true to keep hidden children (the caller measures them itself then -
     *                      {@code HtmlAnalysis.text()} still reports them as 0)
     * @return the element children
     */
    public static List<Element> contentChildren(Element element, boolean includeHidden) {
        List<Element> children = new ArrayList<>();
        for (Element child : element.children()) {
            if (ignored(child)) {
                continue;
            }
            if (!includeHidden && hidden(child)) {
                continue;
            }
            children.add(child);
        }
        return children;
    }
}
