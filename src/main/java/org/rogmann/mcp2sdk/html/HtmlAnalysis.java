package org.rogmann.mcp2sdk.html;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The measured facts about one HTML document - the numbers {@code html.stats} prints and the
 * outline puts in its header.
 *
 * <h3>Why a measurement and not a score</h3>
 * <p>
 * Every number here is checkable against the document, and every judgement the module makes
 * ({@link #kind()}) comes with the evidence that produced it ({@link #kindEvidence()}). There is no
 * readability index and no confidence value: a number a caller cannot reproduce is a number a
 * caller has to believe, and this module is used to decide whether 1.4 MB are worth reading.
 * </p>
 *
 * <h3>Where the text is</h3>
 * <p>
 * The text of a page is attributed once, to the nearest ancestor of a small set of content tags
 * ({@code p}, {@code li}, {@code td}, {@code h1}..{@code h6}, {@code pre}/{@code code},
 * {@code blockquote}, {@code dd}/{@code dt}, {@code figcaption}); everything else lands in
 * {@code other}. That is why the shares add up to 100 % and why "heise: 8.2 k characters, but
 * 2.5 k of them in five paragraphs" is a statement instead of a guess.
 * </p>
 */
public final class HtmlAnalysis {

    /** Content tags whose text is attributed to them (everything else is {@code other}). */
    private static final Map<String, String> TEXT_OWNER = Map.ofEntries(
            Map.entry("p", "p"), Map.entry("li", "li"), Map.entry("td", "td"),
            Map.entry("th", "th"), Map.entry("pre", "code"), Map.entry("code", "code"),
            Map.entry("blockquote", "quote"), Map.entry("dd", "dl"), Map.entry("dt", "dl"),
            Map.entry("figcaption", "caption"), Map.entry("summary", "summary"),
            Map.entry("h1", "h"), Map.entry("h2", "h"), Map.entry("h3", "h"),
            Map.entry("h4", "h"), Map.entry("h5", "h"), Map.entry("h6", "h"));

    /** {@code scheme://host} of an absolute URL. */
    private static final Pattern HOST = Pattern.compile("^[A-Za-z][A-Za-z0-9+.\\-]*://([^/?#]+)");

    /** Fewest same-shaped siblings that make a repeated block a list of cards. */
    private static final int MIN_CARD_GROUP = 5;

    /**
     * Shortest link text that makes a repeated block a card. A card carries a headline, not a
     * label: the topic list of an article page ("Telekom", "Rheinmetall") is a list of links, but
     * it is not the content of the page, and the length of its link text says so.
     */
    private static final int CARD_LINK_CHARS = 20;

    /** Fewest cards that let a page count as an index. */
    private static final int MIN_CARDS_FOR_INDEX = 8;

    /** Share of the main text that has to sit in those cards for an index page. */
    private static final double CARD_SHARE_FOR_INDEX = 0.5;

    /**
     * Elements that can be a card. Inline elements are out (30 long links in prose are text, not
     * a listing), and so are the prose units themselves ({@code p}, headings, {@code pre},
     * {@code blockquote}) - a paragraph is never a repeated block.
     */
    private static final Set<String> CARD_TAGS = Set.of(
            "article", "li", "div", "section", "figure", "td", "tr", "dd", "dt", "aside");

    /** Share of the text a single child needs to count as the dominant child of its parent. */
    private static final int DOMINANT_PERCENT = 85;

    /**
     * Fewest characters of text that make a page a document to read. Below that it is a picture, an
     * animation or a page that never had text - and calling that "mixed" would send a reader into
     * a page that has nothing to read. A page above that line that *shows* a placeholder and
     * carries the machinery to fill it is the {@code shell} kind, not {@code empty}.
     */
    private static final int MIN_TEXT_FOR_KIND = 20;

    /**
     * Link density of the main region from which a page is a <em>link index</em>: a portal whose
     * repeated blocks are links and whose text is almost entirely link text. Measured: a news
     * portal 92-98 %, a documentation page 9-18 %, an article 22-40 % - so 60 % separates them
     * with room on both sides.
     */
    private static final double LINK_INDEX_SHARE = 0.6;

    /**
     * Fewest characters of prose (text in {@code <p>} that is not link text) that make a page a
     * document of its own. One paragraph, not one sentence: a page with 35 characters of
     * placeholder text measured 35 % prose and was reported as an article - the share of a tiny
     * amount is still a tiny amount. Used from both sides: below it a page is no article by its
     * prose (and a page with machinery that fills it is a {@code shell}), above it the share
     * decides.
     */
    private static final int MIN_PROSE_FOR_DOCUMENT = 200;

    /**
     * Largest text of the main region that may still be a shell: a page that shows a placeholder
     * and renders its content from a script.
     */
    private static final int MAX_TEXT_FOR_SHELL = 1000;

    /** Smallest amount of text in hidden containers that makes a page a shell (dialog
     *  skeletons). */
    private static final int MIN_HIDDEN_FOR_SHELL = 200;

    /** A region of the page: a content-bearing element at the top of the collapsed tree. */
    public record Region(Element element, String ref, String kind, int chars, double share,
            int linkChars) {

        /** Link density of the region, 0..1. */
        public double linkDensity() {
            return (chars <= 0) ? 0.0 : (double) linkChars / chars;
        }
    }

    private final HtmlDocument document;
    private final IdentityHashMap<Element, Integer> textMemo = new IdentityHashMap<>();
    private final IdentityHashMap<Element, Integer> linkMemo = new IdentityHashMap<>();
    private final IdentityHashMap<Element, Integer> hiddenTextMemo = new IdentityHashMap<>();
    private final IdentityHashMap<Element, Integer> hiddenLinkMemo = new IdentityHashMap<>();
    private final IdentityHashMap<Element, String> ownerMemo = new IdentityHashMap<>();
    private final IdentityHashMap<Element, Integer> maxLinkMemo = new IdentityHashMap<>();

    private final int pageText;
    private final int pageLinkText;
    private int elements;
    private int ids;
    private int generatedIds;
    private int provenAnchors;
    private int images;
    private int imagesWithAlt;
    private int scripts;
    private int styles;
    private int stylesheets;
    private int templates;
    private int iframes;
    private int tables;
    private int preBlocks;
    private int forms;
    /** Visible form controls: {@code input}, {@code select}, {@code textarea} (no hidden input). */
    private int fields;
    private int hiddenElements;
    private int hiddenText;
    private int hiddenForms;
    private int hiddenFields;
    private int hiddenHeadings;
    private int headings;
    private int h1Count;
    private int teasers;
    private int sectionCount;
    private int navLinks;
    private int proseChars;
    private int cards;
    private int cardGroups;
    private int cardText;
    private double cardShare;

    private final Map<String, Integer> tagCounts = new LinkedHashMap<>();
    private final Map<String, Integer> textByType = new LinkedHashMap<>();
    private final Map<String, Integer> repetition = new LinkedHashMap<>();
    private final Map<String, Integer> hosts = new LinkedHashMap<>();

    private int links;
    private int absoluteLinks;
    private int relativeLinks;
    private int fragmentLinks;
    private int mailLinks;

    private List<Region> regions = List.of();
    private Region main;
    private String kind = "text";
    private String kindEvidence = "";

    /**
     * Measures a document.
     *
     * @param document the parsed document
     */
    public HtmlAnalysis(HtmlDocument document) {
        this.document = document;
        Document dom = document.document();
        Element body = dom.body();
        this.pageText = text(body);
        this.pageLinkText = linkChars(body);
        for (String type : List.of("p", "li", "td", "th", "h", "code", "quote", "dl", "caption",
                "summary", "other")) {
            textByType.put(type, 0);
        }
        walk(body);
        measureHeadMachinery(dom);
        measureLinks(dom);
        measureRegions();
        measureKind();
    }

    // ========================================================================
    // Measurement
    // ========================================================================

    private void walk(Element element) {
        String tag = HtmlNodes.tag(element);
        elements++;
        tagCounts.merge(tag, 1, Integer::sum);
        Element parent = element.parent();
        if (parent != null) {
            repetition.merge(HtmlNodes.tag(parent) + ">" + tag, 1, Integer::sum);
        }
        if (!element.id().isBlank()) {
            ids++;
            if (HtmlRefs.generatedId(element.id())) {
                generatedIds++;
            }
        }
        switch (tag) {
            case "img" -> {
                images++;
                if (!element.attr("alt").isBlank()) {
                    imagesWithAlt++;
                }
            }
            case "table" -> tables++;
            case "pre" -> preBlocks++;
            case "form" -> forms++;
            // form controls never arrive here: they are machinery, and walk() stops at them (they
            // are counted in the loop below, where the machinery of a parent is counted)
            default -> {
                // counted above
            }
        }
        if (HtmlNodes.heading(element)) {
            headings++;
            if ("h1".equals(tag)) {
                h1Count++;
            }
        }
        String owner = textOwner(element);
        for (Node node : element.childNodes()) {
            if (node instanceof TextNode textNode) {
                int length = HtmlNodes.normalize(textNode.getWholeText()).length();
                if (length > 0) {
                    textByType.merge(owner, length, Integer::sum);
                }
            }
        }
        for (Element child : element.children()) {
            if (HtmlNodes.ignored(child)) {
                String childTag = HtmlNodes.tag(child);
                switch (childTag) {
                    // form controls are machinery for the text, but they are what a form page is
                    // made of - and they were never counted: the walk skipped them as ignored, so
                    // "form 1 (0 fields)" was reported for a form with four visible fields and the
                    // 'form' kind (>= 5 fields) could never fire.
                    case "input" -> {
                        // a hidden input is a token, not a field the page shows
                        if (!"hidden".equalsIgnoreCase(child.attr("type"))) {
                            fields++;
                        }
                    }
                    case "select", "textarea" -> fields++;
                    case "script" -> scripts++;
                    case "style" -> styles++;
                    case "template" -> templates++;
                    case "iframe" -> iframes++;
                    default -> {
                        // other machinery, not counted separately
                    }
                }
                continue;
            }
            if (HtmlNodes.hidden(child)) {
                hiddenElements++;
                hiddenText += textIncludingHidden(child);
                countHiddenContent(child);
                continue;
            }
            walk(child);
        }
    }

    /**
     * Counts the machinery of the {@code <head>}: scripts, style sheets and the rest.
     *
     * <p>
     * The walk starts at the body because the head carries no page text - but the machinery line is
     * read as "how much of this file is machinery", and a page whose scripts all sit in the head
     * reported {@code script 0}. The statistics then even printed "no readable text (0 scripts)"
     * for a shell that boots itself from three files. The head is counted here, separately, so that
     * the text measurement stays untouched: no head text is attributed, no head element counts as
     * a content element.
     * </p>
     *
     * @param dom the parsed document
     */
    private void measureHeadMachinery(Document dom) {
        Element head = dom.selectFirst("head");
        if (head == null) {
            return;
        }
        for (Element element : head.select("script, style, template, iframe, link")) {
            switch (HtmlNodes.tag(element)) {
                case "script" -> scripts++;
                case "style" -> styles++;
                case "template" -> templates++;
                case "iframe" -> iframes++;
                case "link" -> {
                    if (stylesheet(element)) {
                        stylesheets++;
                    }
                }
                default -> {
                    // not machinery
                }
            }
        }
    }

    /**
     * True for a {@code <link>} that loads a style sheet ({@code rel} holds several tokens).
     *
     * @param element the element
     * @return true if the link is a style sheet
     */
    private static boolean stylesheet(Element element) {
        for (String token : element.attr("rel").toLowerCase(Locale.ROOT).split("\\s+")) {
            if ("stylesheet".equals(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Counts what a hidden container holds: forms, their fields, and headings.
     *
     * <p>
     * The counts are separate from {@link #forms}/{@link #fields}/{@link #headings} on purpose. An
     * application shell keeps the form skeletons of its dialogs in hidden containers, so "form 0
     * (0 fields)" was a true statement about the visible page and a false one about the document -
     * and the kind rules must keep reading the visible page, otherwise a hidden search dialog turns
     * a shell into a {@code form} page. The hidden counts are reported next to the visible ones, so
     * the number that surprises a reader also explains itself.
     * </p>
     *
     * @param hidden the hidden element
     */
    private void countHiddenContent(Element hidden) {
        for (Element element : hidden.select("form, input, select, textarea, h1, h2, h3, h4, h5,"
                + " h6")) {
            switch (HtmlNodes.tag(element)) {
                case "form" -> hiddenForms++;
                case "input" -> {
                    // the same rule as for the visible fields: a hidden input is a token
                    if (!"hidden".equalsIgnoreCase(element.attr("type"))) {
                        hiddenFields++;
                    }
                }
                case "select", "textarea" -> hiddenFields++;
                default -> hiddenHeadings++;
            }
        }
    }

    private String textOwner(Element element) {
        Element current = element;
        int guard = 0;
        while (current != null && guard++ < 512) {
            String cached = ownerMemo.get(current);
            if (cached != null) {
                return cached;
            }
            String type = TEXT_OWNER.get(HtmlNodes.tag(current));
            if (type != null) {
                ownerMemo.put(element, type);
                return type;
            }
            current = current.parent();
        }
        ownerMemo.put(element, "other");
        return "other";
    }

    private void measureLinks(Document dom) {
        provenAnchors = HtmlRefs.provenAnchors(dom).size();
        for (Element link : dom.select("a[href]")) {
            String href = link.attr("href").trim();
            if (href.isEmpty()) {
                continue;
            }
            links++;
            if (href.startsWith("#")) {
                fragmentLinks++;
                continue;
            }
            if (href.toLowerCase(Locale.ROOT).startsWith("mailto:")) {
                mailLinks++;
                continue;
            }
            Matcher matcher = HOST.matcher(href);
            if (matcher.find()) {
                absoluteLinks++;
                hosts.merge(matcher.group(1).toLowerCase(Locale.ROOT), 1, Integer::sum);
            } else {
                relativeLinks++;
            }
        }
        Element largestNav = null;
        int largest = 0;
        for (Element nav : dom.select("nav, [role=navigation]")) {
            int count = nav.select("a[href]").size();
            if (count > largest) {
                largest = count;
                largestNav = nav;
            }
        }
        navLinks = (largestNav == null) ? 0 : largest;
    }

    private void measureRegions() {
        Element root = collapse(document.document().body());
        List<Region> found = new ArrayList<>();
        int page = Math.max(1, pageText);
        for (Element child : HtmlNodes.contentChildren(root)) {
            int chars = text(child);
            if (chars < 20) {
                continue;
            }
            int linkChars = linkChars(child);
            found.add(new Region(child, HtmlRefs.ref(child),
                    HtmlNodes.kind(child, chars, linkChars), chars, (double) chars / page, linkChars));
        }
        found.sort(Comparator.comparingInt(Region::chars).reversed());
        regions = List.copyOf(found.subList(0, Math.min(6, found.size())));
        main = chooseMain();
        if (main != null) {
            teasers = main.element().select("article").size();
            sectionCount = 0;
            for (Element child : HtmlNodes.contentChildren(collapse(main.element()))) {
                boolean hasHeading = !child.select("h1, h2, h3").isEmpty();
                int articles = child.select("article").size();
                if (hasHeading || articles >= 2) {
                    sectionCount++;
                }
            }
            collectCards(main.element());
            int mainChars = Math.max(1, main.chars());
            cardShare = Math.min(1.0, (double) cardText / mainChars);
            proseChars = countProse(main.element(), false);
        }
    }

    /**
     * Follows a chain of single meaningful children down: the {@code div > div > div > article}
     * wrapper soup a framework produces is one node for a reader, not four.
     *
     * @param element the element to collapse
     * @return the deepest element of the chain that carries at least 95 % of the text
     */
    public Element collapse(Element element) {
        return collapse(element, false);
    }

    /**
     * The same collapse, either over the visible page or over the page as it would read with its
     * hidden containers shown.
     *
     * @param element       the element to collapse
     * @param includeHidden true to collapse hidden wrapper chains too ({@code {hidden: true}})
     * @return the deepest element of the chain that carries at least 95 % of the text
     */
    public Element collapse(Element element, boolean includeHidden) {
        Element current = element;
        for (int guard = 0; guard < 100; guard++) {
            Element only = null;
            int meaningful = 0;
            for (Element child : HtmlNodes.contentChildren(current, includeHidden)) {
                if (measured(child, includeHidden) <= 0) {
                    continue;
                }
                meaningful++;
                only = child;
                if (meaningful > 1) {
                    break;
                }
            }
            if (meaningful != 1 || only == null) {
                return current;
            }
            if ((long) measured(only, includeHidden) * 100L
                    < (long) measured(current, includeHidden) * 95L) {
                return current;
            }
            current = only;
        }
        return current;
    }

    /** The text measurement a caller asked for: the page text, or the text with hidden shown. */
    private int measured(Element element, boolean includeHidden) {
        return includeHidden ? textIncludingHidden(element) : text(element);
    }

    /**
     * Counts the cards below an element: repeated blocks of the same shape (same tag, same class
     * attribute) that each carry a headline-length link.
     *
     * <p>
     * This is the measurement that replaces "how many {@code <article>} elements are there". A
     * news index is recognisable without any semantic element - one homepage with 134
     * {@code <li class="card">} and no {@code <main>} at all, a section page with 155
     * {@code <article>} - and an article page with a ten-item topic list is not an index, because
     * that list carries 8 % of the text while a real index's cards carry 73 %.
     * </p>
     *
     * <p>
     * The repetition is counted over the whole region, not per parent: a page that groups its
     * teasers three per section would otherwise never reach a group size, although the page has
     * thirty of them. Only the <em>innermost</em> repeated shape counts - a shape whose members
     * contain another repeated shape (a zone above its cards) is dropped, because counting both
     * would count the same text twice and make the share meaningless.
     * </p>
     *
     * @param root the region to scan (the main region)
     */
    private void collectCards(Element root) {
        Map<String, List<Element>> byShape = new LinkedHashMap<>();
        collectShapes(root, byShape);
        List<List<Element>> candidates = new ArrayList<>();
        for (List<Element> group : byShape.values()) {
            if (group.size() < MIN_CARD_GROUP) {
                continue;
            }
            int headlines = 0;
            for (Element member : group) {
                if (maxLinkText(member) >= CARD_LINK_CHARS) {
                    headlines++;
                }
            }
            if (headlines * 2 >= group.size()) {
                candidates.add(group);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        Set<Element> containers = Collections.newSetFromMap(new IdentityHashMap<>());
        for (List<Element> group : candidates) {
            for (Element member : group) {
                Element parent = member.parent();
                while (parent != null && parent != root) {
                    containers.add(parent);
                    parent = parent.parent();
                }
            }
        }
        for (List<Element> group : candidates) {
            boolean nested = false;
            for (Element member : group) {
                if (containers.contains(member)) {
                    nested = true;
                    break;
                }
            }
            if (nested) {
                continue;
            }
            cardGroups++;
            for (Element member : group) {
                cards++;
                cardText += text(member);
            }
        }
    }

    /**
     * Counts the prose of a region: text in {@code <p>} that does not sit inside a link.
     *
     * <p>
     * The count is scoped to the region on purpose. A page-wide count would report more prose than
     * the region has (one article page measured 114 %), and it would let text from outside the
     * content decide what the content is - a link-filled landing page with a marketing paragraph
     * in the footer looked like an article for exactly that reason.
     * </p>
     *
     * @param element the element to measure
     * @param inLink  true when an ancestor is a link
     * @return the number of prose characters
     */
    private int countProse(Element element, boolean inLink) {
        if (HtmlNodes.ignored(element) || HtmlNodes.hidden(element)) {
            return 0;
        }
        boolean link = inLink || HtmlNodes.link(element);
        int sum = 0;
        if (!link && "p".equals(textOwner(element))) {
            for (Node node : element.childNodes()) {
                if (node instanceof TextNode textNode) {
                    sum += HtmlNodes.normalize(textNode.getWholeText()).length();
                }
            }
        }
        for (Element child : element.children()) {
            sum += countProse(child, link);
        }
        return sum;
    }

    /**
     * Collects the card-shaped elements of a region by shape.
     *
     * @param element the element to descend into
     * @param byShape shape signature to members, in document order
     */
    private void collectShapes(Element element, Map<String, List<Element>> byShape) {
        for (Element child : HtmlNodes.contentChildren(element)) {
            if (CARD_TAGS.contains(HtmlNodes.tag(child))) {
                byShape.computeIfAbsent(signature(child), key -> new ArrayList<>()).add(child);
            }
            collectShapes(child, byShape);
        }
    }

    /** The shape of an element for the repetition measurement: tag and class attribute. */
    private static String signature(Element element) {
        return HtmlNodes.tag(element) + "|" + element.className();
    }

    /**
     * Length of the longest link text below an element, memoized.
     *
     * @param element the element
     * @return the length in characters, 0 when there is no link
     */
    private int maxLinkText(Element element) {
        Integer cached = maxLinkMemo.get(element);
        if (cached != null) {
            return cached;
        }
        int max = HtmlNodes.link(element) ? text(element) : 0;
        for (Element child : element.children()) {
            max = Math.max(max, maxLinkText(child));
        }
        maxLinkMemo.put(element, max);
        return max;
    }

    private Region chooseMain() {
        Element best = null;
        for (String selector : List.of("main", "[role=main]", "article", "[itemprop=articleBody]")) {
            for (Element candidate : document.document().select(selector)) {
                if (HtmlNodes.ignored(candidate) || candidate.parent() == null) {
                    continue;
                }
                int chars = text(candidate);
                if (chars < 100) {
                    continue;
                }
                if (best == null || chars > text(best)) {
                    best = candidate;
                }
            }
        }
        if (best == null || text(best) * 4L < Math.max(1, pageText)) {
            best = dominantRegion();
        }
        if (best == null) {
            return null;
        }
        int chars = text(best);
        int linkChars = linkChars(best);
        return new Region(best, HtmlRefs.ref(best), HtmlNodes.kind(best, chars, linkChars), chars,
                (double) chars / Math.max(1, pageText), linkChars);
    }

    /**
     * The content region of a document without semantic elements: from the collapsed body, follow
     * the child that carries the text as long as it dominates its level.
     *
     * <p>
     * This is the fallback for pages without {@code <main>}/{@code <article>} - and the reason it
     * is a walk instead of "the largest region" is a card list: there the largest <em>region</em>
     * is one card, and a single card has no repeated sibling, so every measurement built on the
     * main region would answer "no cards" for a page made of nothing but cards.
     * </p>
     *
     * @return the region, or {@code null} for an empty document
     */
    private Element dominantRegion() {
        Element current = collapse(document.document().body());
        for (int guard = 0; guard < 20; guard++) {
            Element bestChild = null;
            int bestChars = 0;
            int total = 0;
            for (Element child : HtmlNodes.contentChildren(current)) {
                int chars = text(child);
                total += chars;
                if (chars > bestChars) {
                    bestChars = chars;
                    bestChild = child;
                }
            }
            if (bestChild == null
                    || (long) bestChars * 100L < (long) Math.max(1, total) * DOMINANT_PERCENT) {
                return current;
            }
            current = collapse(bestChild);
        }
        return current;
    }

    private void measureKind() {
        if (main == null || pageText < MIN_TEXT_FOR_KIND) {
            kind = "empty";
            kindEvidence = String.format(Locale.ROOT,
                    "no readable text (%d chars) · %d images · %d scripts · %d elements",
                    pageText, images, scripts, elements);
            return;
        }
        int chars = main.chars();
        int paragraphs = textByType.getOrDefault("p", 0);
        double pShare = (chars <= 0) ? 0.0 : Math.min(1.0, (double) paragraphs / chars);
        double proseShare = (chars <= 0) ? 0.0 : Math.min(1.0, (double) proseChars / chars);
        // an index has repeated blocks that carry the content - and <article> is still the one
        // semantic element that names a teaser, so many of them remain a signal of their own
        double mainLink = main.linkDensity();
        boolean index = (cards >= MIN_CARDS_FOR_INDEX && cardShare >= CARD_SHARE_FOR_INDEX)
                || (cards >= MIN_CARDS_FOR_INDEX && mainLink >= LINK_INDEX_SHARE)
                || teasers >= MIN_CARDS_FOR_INDEX
                || (sectionCount >= 5 && proseShare < 0.30);
        // documentation interleaves lists, code and tables and navigates itself (anchors, a nav);
        // a page that is almost only paragraphs is an article though it carries both. Length is
        // deliberately no criterion: a recipe page with 31.6k characters is documentation, and a
        // length ceiling only says which pages we happened to look at first.
        boolean docs = !index && headings >= 2 && provenAnchors >= 2
                && navLinks >= 10 && pShare < 0.70;
        boolean form = forms >= 1 && fields >= 5 && chars < Math.max(200, pageText / 2);
        // a shell shows a placeholder and renders its content itself: little text, no prose of its
        // own, no heading of its own, no repeated blocks - and machinery that would fill it. The
        // evidence has to be there, otherwise a short page without scripts is a short page, not a
        // shell (that is 'mixed'); and a page that names itself in a heading has content, so a
        // one-sentence "Impressum" with an analytics script is no shell either.
        boolean shell = chars < MAX_TEXT_FOR_SHELL && proseChars < MIN_PROSE_FOR_DOCUMENT
                && headings == 0 && cards == 0 && teasers == 0
                && (scripts >= 2 || hiddenText >= MIN_HIDDEN_FOR_SHELL
                        || (forms >= 1 && fields == 0));
        // prose is text in <p> that is not link text: a teaser page writes its headlines into
        // <p> inside <a>, so a paragraph share of 1.0 says nothing (measured: 100 % in <p>,
        // 87 % of it in links). A share alone is no article either: 35 characters of placeholder
        // text are 35 % of a 99-character page, so the prose branch needs a paragraph of it. The
        // second clause is for a short article without prose, and it needs the same ceiling.
        boolean article = !index && !docs && !shell
                && ((proseChars >= MIN_PROSE_FOR_DOCUMENT && proseShare >= 0.30)
                        || (chars >= 1000 && teasers <= 2 && mainLink < 0.5));
        String evidence = String.format(Locale.ROOT,
                "%d cards in %d groups (%s of the main text) · %d teaser in %d sections"
                        + " · %s prose in <p> · %s of the main text in links · %d headings"
                        + " · %d proven anchors · nav with %d links · %d fields",
                cards, cardGroups, HtmlFormat.percent(cardShare), teasers, sectionCount,
                HtmlFormat.percent(proseShare), HtmlFormat.percent(mainLink), headings,
                provenAnchors, navLinks, fields);
        if (hiddenFields > 0) {
            // a shell keeps its form skeletons hidden: "0 fields" without this sentence is a
            // number a reader draws the wrong conclusion from
            evidence += (hiddenForms > 0)
                    ? String.format(Locale.ROOT, " (%d in %d hidden containers)",
                            hiddenFields, hiddenForms)
                    : String.format(Locale.ROOT, " (%d in hidden containers)", hiddenFields);
        }
        if (form) {
            kind = "form";
        } else if (index) {
            kind = "index";
        } else if (docs) {
            kind = "docs";
        } else if (shell) {
            kind = "shell";
            // the generic evidence describes a page by what it carries; a shell is described by
            // what it does not show yet - and by the machinery that will show it
            evidence = shellEvidence(chars);
        } else if (article) {
            kind = "article";
        } else {
            kind = "mixed";
        }
        kindEvidence = evidence;
    }

    /**
     * The evidence of a {@code shell}: the little it shows, and the machinery that will fill it.
     *
     * <p>
     * The generic evidence ("0 cards, 0 teasers, 0 % prose, 0 % link text") is exactly the report
     * that made a search mask look like an unclassifiable page: every number was correct and none
     * said anything. This one names the placeholder, the scripts and the hidden containers - the
     * three things that explain why the page is empty and what to do next.
     * </p>
     *
     * @param chars text of the main region
     * @return the evidence line
     */
    private String shellEvidence(int chars) {
        StringBuilder sb = new StringBuilder();
        sb.append(chars).append(" chars in the main region, ").append(proseChars)
                .append(" of them prose · ").append(scripts).append(" scripts · ")
                .append(hiddenElements).append(" hidden containers (")
                .append(HtmlFormat.chars(hiddenText)).append(" chars");
        if (hiddenForms > 0 || hiddenFields > 0) {
            sb.append(", ").append(hiddenForms).append(" forms, ").append(hiddenFields)
                    .append(" fields");
        }
        sb.append(") · ").append(headings).append(" headings");
        return sb.toString();
    }

    // ========================================================================
    // Text measurement
    // ========================================================================

    /**
     * Text length of an element, memoized; ignored and hidden subtrees count zero.
     *
     * @param element the element
     * @return the length in characters
     */
    public int text(Element element) {
        if (element == null) {
            return 0;
        }
        Integer cached = textMemo.get(element);
        if (cached != null) {
            return cached;
        }
        if (HtmlNodes.ignored(element) || HtmlNodes.hidden(element)) {
            textMemo.put(element, 0);
            return 0;
        }
        int sum = HtmlNodes.ownTextChars(element);
        for (Element child : element.children()) {
            sum += text(child);
        }
        textMemo.put(element, sum);
        return sum;
    }

    /**
     * Length of the text that sits in links below an element, memoized.
     *
     * @param element the element
     * @return the length in characters
     */
    public int linkChars(Element element) {
        if (element == null) {
            return 0;
        }
        Integer cached = linkMemo.get(element);
        if (cached != null) {
            return cached;
        }
        if (HtmlNodes.ignored(element) || HtmlNodes.hidden(element)) {
            linkMemo.put(element, 0);
            return 0;
        }
        int sum;
        if (HtmlNodes.link(element)) {
            sum = text(element);
        } else {
            sum = 0;
            for (Element child : element.children()) {
                sum += linkChars(child);
            }
        }
        linkMemo.put(element, sum);
        return sum;
    }

    /**
     * Text length of a subtree as the page would read with its hidden containers shown.
     *
     * <p>
     * The second measurement, next to {@link #text(Element)}: that one <em>is</em> the page text,
     * and a hidden container is not page text - nobody sees it, and letting it in would break every
     * share and every kind. This one answers the other question, the one an application shell
     * raises: what is <em>in</em> the dialog skeletons? {@code html.outline {hidden: true}} and
     * {@code html.read {hidden: true}} report it; nothing else does.
     * </p>
     *
     * <p>
     * Machinery stays out ({@code script}, form controls, …), exactly as in {@link #text(Element)}:
     * a hidden {@code <select>} is a control, not prose.
     * </p>
     *
     * @param element the element
     * @return the length in characters, hidden containers included
     */
    public int textIncludingHidden(Element element) {
        if (element == null) {
            return 0;
        }
        Integer cached = hiddenTextMemo.get(element);
        if (cached != null) {
            return cached;
        }
        if (HtmlNodes.ignored(element)) {
            hiddenTextMemo.put(element, 0);
            return 0;
        }
        int sum = HtmlNodes.ownTextChars(element);
        for (Element child : element.children()) {
            sum += textIncludingHidden(child);
        }
        hiddenTextMemo.put(element, sum);
        return sum;
    }

    /**
     * Length of the text in links below an element, hidden containers included.
     *
     * @param element the element
     * @return the length in characters
     */
    public int linkCharsIncludingHidden(Element element) {
        if (element == null) {
            return 0;
        }
        Integer cached = hiddenLinkMemo.get(element);
        if (cached != null) {
            return cached;
        }
        if (HtmlNodes.ignored(element)) {
            hiddenLinkMemo.put(element, 0);
            return 0;
        }
        int sum;
        if (HtmlNodes.link(element)) {
            sum = textIncludingHidden(element);
        } else {
            sum = 0;
            for (Element child : element.children()) {
                sum += linkCharsIncludingHidden(child);
            }
        }
        hiddenLinkMemo.put(element, sum);
        return sum;
    }

    // ========================================================================
    // Accessors
    // ========================================================================

    /** The document. */
    public HtmlDocument document() {
        return document;
    }

    /** Text length of the whole page body. */
    public int pageText() {
        return pageText;
    }

    /** Length of the text that sits in links on the whole page. */
    public int pageLinkText() {
        return pageLinkText;
    }

    /** The main content region, or {@code null} when nothing carries content. */
    public Region main() {
        return main;
    }

    /** The top regions, largest first (at most six). */
    public List<Region> regions() {
        return regions;
    }

    /** The reported document kind: {@code article}, {@code index}, {@code docs}, {@code form},
     *  {@code shell}, {@code mixed} or {@code empty}. */
    public String kind() {
        return kind;
    }

    /** The numbers that produced {@link #kind()}. */
    public String kindEvidence() {
        return kindEvidence;
    }

    /** Number of {@code <article>} elements inside the main region. */
    public int teasers() {
        return teasers;
    }

    /** Number of heading-bearing or teaser-bearing child groups of the main region. */
    public int sections() {
        return sectionCount;
    }

    /** Number of content elements (ignored and hidden subtrees not counted). */
    public int elements() {
        return elements;
    }

    /** Number of headings of the whole page. */
    public int headings() {
        return headings;
    }

    /** Number of in-page anchors that an in-page link points at and that lead to text. */
    public int provenAnchors() {
        return provenAnchors;
    }

    /** Number of ids, including the generated ones. */
    public int ids() {
        return ids;
    }

    /** Number of ids that look generated per render. */
    public int generatedIds() {
        return generatedIds;
    }

    /** Number of scripts of the whole document, {@code <head>} included. */
    public int scripts() {
        return scripts;
    }

    /**
     * Number of style sheets of the whole document, {@code <head>} included: {@code <style>}
     * blocks.
     */
    public int styles() {
        return styles;
    }

    /** Number of external style sheets ({@code <link rel=stylesheet>}). */
    public int stylesheets() {
        return stylesheets;
    }

    /**
     * Text length a hidden container carries (its subtree, machinery dropped) - not part of
     * {@link #pageText()}.
     */
    public int hiddenText() {
        return hiddenText;
    }

    /** Number of hidden elements skipped. */
    public int hiddenElements() {
        return hiddenElements;
    }

    /** Number of forms inside hidden containers. */
    public int hiddenForms() {
        return hiddenForms;
    }

    /** Number of form fields inside hidden containers. */
    public int hiddenFields() {
        return hiddenFields;
    }

    /** Number of headings inside hidden containers. */
    public int hiddenHeadings() {
        return hiddenHeadings;
    }

    /** Number of links with an href. */
    public int links() {
        return links;
    }

    // ========================================================================
    // Rendering
    // ========================================================================

    /**
     * The one-line summary of the document, used as the first line of both outputs.
     *
     * @return e.g. {@code 225.7 kB · 8.2k chars · 968 elements · 27.6 B/char · maxLine 66.0k}
     */
    public String measures() {
        double bytesPerChar = (pageText <= 0) ? 0 : (double) document.sourceBytes() / pageText;
        return HtmlFormat.bytes(document.sourceBytes())
                + " · " + HtmlFormat.chars(pageText) + " chars"
                + " · " + elements + " elements"
                + " · " + String.format(Locale.ROOT, "%.1f", bytesPerChar) + " B/char"
                + " · maxLine " + HtmlFormat.chars(document.maxLineLength());
    }

    /**
     * The facts of the document as a text block of about fifteen lines: what statistics a caller
     * needs to decide which of the reading functions to call next.
     *
     * @return the block, without a trailing newline
     */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("source   ").append(document.display()).append(" · ").append(measures())
                .append('\n');
        sb.append("kind     ").append(kind).append(" — ").append(kindEvidence).append('\n');
        sb.append("document ").append(titleOrNone());
        if (!document.lang().isEmpty()) {
            sb.append(" · lang=").append(document.lang());
        }
        sb.append(" · charset=").append(document.charsetName())
                .append(" (").append(document.charsetSource()).append(')');
        String base = document.baseUri().isEmpty() ? document.baseHref() : document.baseUri();
        sb.append(" · base ").append((base == null || base.isEmpty())
                ? "(none - relative links stay relative, pass {baseUrl})" : base);
        if (document.decodeReplaced()) {
            sb.append("\nNOTE     undecodable bytes were replaced by U+FFFD, the text may be"
                    + " incomplete");
        }
        sb.append('\n');
        if ("empty".equals(kind)) {
            sb.append("NOTE     ");
            if (images > 0) {
                sb.append("this is a picture, not a text document (").append(images)
                        .append(" images, ").append(scripts)
                        .append(" scripts) - use the image tools (image.describe/image.ocr) or a"
                                + " browser session, not html.read");
            } else {
                sb.append("no readable text (").append(scripts)
                        .append(" scripts) - the document is empty or fills itself from a script;"
                                + " a browser session shows what it renders");
            }
            sb.append('\n');
        }
        if ("shell".equals(kind)) {
            sb.append("NOTE     a shell: the visible text is a placeholder, the content is rendered"
                    + " by script - a browser session (BrowserTool) shows it, html.resources lists"
                    + " what it loads; ")
                    .append(scripts).append(" scripts and ").append(hiddenElements)
                    .append(" hidden containers (").append(HtmlFormat.chars(hiddenText))
                    .append(" chars) are the machinery that fills it\n");
        }
        if (main != null) {
            sb.append("main     ").append(main.ref()).append("  ").append(main.kind())
                    .append("  ").append(HtmlFormat.chars(main.chars())).append(" chars (")
                    .append(HtmlFormat.percent(main.share())).append(" of the text)")
                    .append('\n');
            if ("body".equals(HtmlNodes.tag(main.element()))) {
                double largest = regions.isEmpty() ? 0.0 : regions.get(0).share();
                sb.append("NOTE     no region dominates this page (largest: ")
                        .append(HtmlFormat.percent(largest))
                        .append("); read its regions one by one, or use html.links")
                        .append('\n');
            }
        }
        sb.append("text     ");
        sb.append(textTypes());
        sb.append('\n');
        if (!regions.isEmpty()) {
            sb.append("regions  ");
            List<String> parts = new ArrayList<>();
            for (Region region : regions) {
                parts.add(region.ref() + " " + region.kind() + " " + HtmlFormat.chars(region.chars())
                        + " (" + HtmlFormat.percent(region.share()) + ")");
            }
            sb.append(String.join(" · ", parts)).append('\n');
        }
        sb.append("links    ").append(links).append(" (").append(absoluteLinks)
                .append(" absolute, ").append(relativeLinks).append(" relative, ")
                .append(fragmentLinks).append(" fragment, ").append(mailLinks).append(" mail)");
        if (!hosts.isEmpty()) {
            sb.append(" · ").append(hosts.size()).append(" hosts: ");
            List<String> parts = new ArrayList<>();
            hosts.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(5)
                    .forEach(e -> parts.add(e.getKey() + " " + e.getValue()));
            sb.append(String.join(", ", parts));
        }
        sb.append('\n');
        sb.append("structure headings ").append(headings).append(" (h1 ×").append(h1Count)
                .append(") · ids ").append(ids).append(" (").append(provenAnchors)
                .append(" proven anchors, ").append(generatedIds).append(" generated)")
                .append(" · img ").append(images).append(" (alt ").append(imagesWithAlt)
                .append(") · table ").append(tables).append(" · pre ").append(preBlocks)
                .append(" · form ").append(forms).append(" (").append(fields).append(" fields");
        if (hiddenFields > 0) {
            // a bare 0 here reads like "no form on this page"; the shell keeps it hidden
            sb.append(", ").append(hiddenFields).append(" hidden");
        }
        sb.append(')').append('\n');
        sb.append("machinery script ").append(scripts).append(" · style ").append(styles)
                .append(" · css ").append(stylesheets)
                .append(" · template ").append(templates).append(" · iframe ").append(iframes)
                .append(" · hidden ").append(hiddenElements).append(" (")
                .append(HtmlFormat.chars(hiddenText)).append(" chars");
        if (hiddenForms > 0 || hiddenFields > 0) {
            // what a hidden container holds is the whole point of counting it
            if (hiddenForms > 0) {
                sb.append(", ").append(hiddenForms).append(" forms");
            }
            if (hiddenFields > 0) {
                sb.append(", ").append(hiddenFields).append(" fields");
            }
        }
        sb.append(')');
        String repeated = repetitionText();
        if (!repeated.isEmpty()) {
            sb.append('\n').append("repetition ").append(repeated);
        }
        return sb.toString();
    }

    /**
     * The measurement as plain data (for {@code {json: true}}).
     *
     * @return a map of scalars and lists
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("source", document.display());
        map.put("bytes", document.sourceBytes());
        map.put("chars", pageText);
        map.put("linkChars", pageLinkText);
        map.put("elements", elements);
        map.put("bytesPerChar", pageText <= 0 ? 0.0
                : Math.round((double) document.sourceBytes() / pageText * 10.0) / 10.0);
        map.put("charset", document.charsetName());
        map.put("charsetSource", document.charsetSource());
        map.put("decodeReplaced", document.decodeReplaced());
        map.put("title", document.title());
        map.put("lang", document.lang());
        map.put("kind", kind);
        map.put("kindEvidence", kindEvidence);
        map.put("teasers", teasers);
        map.put("sections", sectionCount);
        map.put("proseChars", proseChars);
        map.put("proseShare", main != null && main.chars() > 0
                ? Math.round(1000.0 * Math.min(1.0, (double) proseChars / main.chars())) / 1000.0
                : 0.0);
        map.put("cards", cards);
        map.put("cardGroups", cardGroups);
        map.put("cardChars", cardText);
        map.put("cardShare", Math.round(cardShare * 1000.0) / 1000.0);
        map.put("headings", headings);
        map.put("maxLine", document.maxLineLength());
        map.put("lines", document.lineCount());
        map.put("ids", ids);
        map.put("generatedIds", generatedIds);
        map.put("provenAnchors", provenAnchors);
        map.put("images", images);
        map.put("imagesWithAlt", imagesWithAlt);
        map.put("tables", tables);
        map.put("pre", preBlocks);
        map.put("forms", forms);
        map.put("fields", fields);
        map.put("hiddenElements", hiddenElements);
        map.put("hiddenChars", hiddenText);
        map.put("hiddenForms", hiddenForms);
        map.put("hiddenFields", hiddenFields);
        map.put("hiddenHeadings", hiddenHeadings);
        map.put("scripts", scripts);
        map.put("styles", styles);
        map.put("stylesheets", stylesheets);
        map.put("templates", templates);
        map.put("iframes", iframes);
        map.put("links", links);
        map.put("linksAbsolute", absoluteLinks);
        map.put("linksRelative", relativeLinks);
        map.put("linksFragment", fragmentLinks);
        map.put("linksMail", mailLinks);
        map.put("textByType", new LinkedHashMap<String, Object>(textByType));
        map.put("hosts", new LinkedHashMap<String, Object>(hosts));
        if (main != null) {
            map.put("main", regionMap(main));
        }
        List<Object> regionList = new ArrayList<>();
        for (Region region : regions) {
            regionList.add(regionMap(region));
        }
        map.put("regions", regionList);
        return map;
    }

    private Map<String, Object> regionMap(Region region) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ref", region.ref());
        map.put("tag", HtmlNodes.tag(region.element()));
        map.put("kind", region.kind());
        map.put("chars", region.chars());
        map.put("share", Math.round(region.share() * 1000.0) / 1000.0);
        map.put("linkDensity", Math.round(region.linkDensity() * 100.0) / 100.0);
        map.put("snippet", HtmlNodes.snippet(region.element(), 80));
        return map;
    }

    private String titleOrNone() {
        String title = HtmlNodes.normalize(document.title());
        return title.isEmpty() ? "(no <title>)" : "\"" + title + "\"";
    }

    private String textTypes() {
        int total = Math.max(1, pageText);
        List<String> parts = new ArrayList<>();
        textByType.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(6)
                .forEach(e -> parts.add(e.getKey() + " " + HtmlFormat.chars(e.getValue())
                        + " (" + HtmlFormat.percent((double) e.getValue() / total) + ")"));
        if (pageLinkText > 0) {
            parts.add("in links " + HtmlFormat.percent((double) pageLinkText / total));
        }
        return parts.isEmpty() ? "(no text)" : String.join(" · ", parts);
    }

    private String repetitionText() {
        List<Map.Entry<String, Integer>> top = new ArrayList<>(repetition.entrySet());
        top.removeIf(e -> e.getValue() < 5);
        top.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : top) {
            if (parts.size() >= 3) {
                break;
            }
            parts.add(entry.getKey() + " ×" + entry.getValue());
        }
        return String.join(" · ", parts);
    }

    /** The tags that were counted, most frequent first (for {@code {tags: true}}). */
    public Map<String, Integer> tagCounts() {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(tagCounts.entrySet());
        entries.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        Map<String, Integer> sorted = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : entries) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        return sorted;
    }

    /** The hosts that absolute links point at, most frequent first. */
    public Map<String, Integer> hosts() {
        return hosts;
    }
}
