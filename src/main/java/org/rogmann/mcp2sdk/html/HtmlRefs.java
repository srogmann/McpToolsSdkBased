package org.rogmann.mcp2sdk.html;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * References into an HTML document: how the outline addresses a node, and how {@code html.read}
 * finds it again.
 *
 * <h3>Why not a CSS selector</h3>
 * <p>
 * The reference has to survive being written into a text the model reads and then calls back
 * with. jsoup's {@code cssSelector()} produces {@code body > div:nth-child(3) > div:nth-child(1)
 * > article#meldung > div:nth-child(2) > div:nth-child(1) > div:nth-child(1)} - 100 characters
 * for one paragraph container, and it breaks as soon as a site inserts a wrapper. The compact form
 * below is {@code @meldung/div[2]/div[1]/div[1]}: an anchor plus "the n-th child of that
 * <em>tag</em>" (nth-of-type, so an inserted {@code <div>} shifts it, an inserted {@code <span>}
 * does not), and the {@code [1]} is dropped because {@code div} and {@code div[1]} mean the same.
 * </p>
 *
 * <h3>The fingerprint</h3>
 * <p>
 * Every reference can carry a fingerprint ({@link #fingerprint(Element)}: eight hex digits of the
 * node's normalized text plus its character count). The outline prints it, {@code html.read}
 * checks it, and a mismatch is a refusal instead of a quiet read of a different page - the same
 * idea as the {@code sha256} pinning of loaded modules.
 * </p>
 */
public final class HtmlRefs {

    /** Segments: {@code tag}, {@code tag.class}, {@code tag[n]} or {@code tag.class[n]}. */
    private static final Pattern SEGMENT = Pattern.compile(
            "([A-Za-z][A-Za-z0-9-]*)(?:\\.([A-Za-z][A-Za-z0-9_-]*))?(?:\\[(\\d+)])?");

    /**
     * A class token that may become part of a reference. Framework classes
     * ({@code lg:mt-[30px]}, {@code !h-[38px]}, {@code @container/columns}) carry the characters
     * that would make a reference unparsable or ambiguous, so they are skipped instead of escaped -
     * a reference is read by a model and typed into the next call, not decoded by a compiler.
     */
    private static final Pattern REF_CLASS = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*");

    /** Ids that a framework generates per build and that therefore must not become a reference. */
    private static final List<String> GENERATED_ID_PREFIXES = List.of(
            "_r", ":", "__", "headlessui-", "mi-mint-", "radix-", "react-", "ember", "ng-",
            "vue-", "svelte-", "ext-", "gwt-", "yui_", "id-", "uid-");

    private HtmlRefs() {
        // Container class
    }

    // ========================================================================
    // Formatting
    // ========================================================================

    /**
     * The reference of an element: {@code @anchor/…} when it or an ancestor carries a stable id,
     * {@code body/…} otherwise.
     *
     * @param element the element
     * @return the reference, or an empty string for {@code null}
     */
    public static String ref(Element element) {
        if (element == null) {
            return "";
        }
        Deque<String> segments = new ArrayDeque<>();
        Element current = element;
        int guard = 0;
        while (current != null && guard++ < 512) {
            String id = stableId(current);
            if (id != null) {
                segments.addFirst("@" + id);
                return String.join("/", segments);
            }
            String tag = HtmlNodes.tag(current);
            if ("body".equals(tag) || "html".equals(tag)) {
                // the root of the document is unique: a class or an index would only make the
                // reference of every node on the page longer
                segments.addFirst(tag);
                return String.join("/", segments);
            }
            segments.addFirst(segment(current));
            current = current.parent();
        }
        return String.join("/", segments);
    }

    /**
     * One reference segment: the tag, the first usable class, and the 1-based index among the
     * siblings of the same shape ({@code [1]} is omitted).
     *
     * <p>
     * The class is the difference between a readable and a usable reference. A news site without
     * ids in its content produced {@code body/div[2]/div[1]/div[2]/div[3]/div[1]/div[1]/div[2]},
     * which nobody can check in a log and which breaks when a promo block is inserted. With the
     * class it is {@code body/div.zone[3]/div.zone__inner[1]/ul.container__field-links[1]}, and
     * the index counts siblings of the <em>same</em> tag and class - so an inserted block of
     * another kind does not shift it.
     * </p>
     *
     * @param element the element
     * @return the segment
     */
    public static String segment(Element element) {
        String tag = HtmlNodes.tag(element);
        String styleClass = refClass(element);
        String head = (styleClass == null) ? tag : tag + "." + styleClass;
        int index = indexAmongSameShape(element, styleClass);
        return (index <= 1) ? head : head + "[" + index + "]";
    }

    /**
     * The first class token of an element that can be part of a reference.
     *
     * @param element the element
     * @return the class, or {@code null} when the element has none that survives the charset
     */
    public static String refClass(Element element) {
        if (element == null) {
            return null;
        }
        for (String candidate : element.className().trim().split("\\s+")) {
            if (!candidate.isEmpty() && REF_CLASS.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 1-based index among the siblings of the same shape (same tag, and the same class when one is
     * named in the reference).
     *
     * @param element the element
     * @param styleClass the class the reference names, or {@code null}
     * @return the index, 1 for a first child or a parentless element
     */
    public static int indexAmongSameShape(Element element, String styleClass) {
        Element parent = element.parent();
        if (parent == null) {
            return 1;
        }
        String tag = HtmlNodes.tag(element);
        int index = 0;
        for (Element sibling : parent.children()) {
            if (!HtmlNodes.tag(sibling).equals(tag)) {
                continue;
            }
            if (styleClass != null && !hasClass(sibling, styleClass)) {
                continue;
            }
            index++;
            if (sibling == element) {
                return index;
            }
        }
        return Math.max(1, index);
    }

    /**
     * True when the element carries the class (exact token, classes are case-sensitive).
     *
     * @param element the element
     * @param styleClass the class token
     * @return true if the class is one of the element's classes
     */
    private static boolean hasClass(Element element, String styleClass) {
        for (String candidate : element.className().trim().split("\\s+")) {
            if (candidate.equals(styleClass)) {
                return true;
            }
        }
        return false;
    }

    // ========================================================================
    // Resolution
    // ========================================================================

    /**
     * Resolves a reference, {@code #id} or CSS selector to an element.
     *
     * @param document the document
     * @param ref      the reference as printed by the outline, a {@code #id}, or a CSS selector
     * @return the element, never {@code null}
     * @throws IllegalArgumentException if nothing matches (the message shows what was tried)
     */
    public static Element resolve(Document document, String ref) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("A reference is required: the 'ref' the outline"
                    + " printed (e.g. '@meldung/div[2]'), a '#id', or a CSS selector");
        }
        String text = ref.trim();
        if (text.startsWith("@") || text.startsWith("/") || text.startsWith("body")
                || text.startsWith("html")) {
            Element byPath = resolvePath(document, text);
            if (byPath != null) {
                return byPath;
            }
        }
        if (text.startsWith("#") && !text.contains("/") && !text.contains(" ")) {
            Element byId = document.getElementById(text.substring(1));
            if (byId != null) {
                return byId;
            }
            throw new IllegalArgumentException("No element with id '" + text.substring(1)
                    + "' in this document; html.outline lists the ids it found");
        }
        Elements selected;
        try {
            selected = document.select(text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("'" + text + "' is neither a reference"
                    + " ('@anchor/…' or 'body/…'), a '#id' nor a usable CSS selector: "
                    + e.getMessage(), e);
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("Nothing matches '" + text + "'; html.outline"
                    + " shows the references of this document, html.select tries a CSS selector");
        }
        return selected.first();
    }

    private static Element resolvePath(Document document, String ref) {
        String text = ref.startsWith("/") ? ref.substring(1) : ref;
        String[] parts = text.split("/", -1);
        Element current;
        int index = 0;
        if (parts.length > 0 && parts[0].startsWith("@")) {
            String id = parts[0].substring(1);
            if (id.isEmpty()) {
                throw new IllegalArgumentException("Empty anchor in reference '" + ref + "'");
            }
            current = document.getElementById(id);
            if (current == null) {
                return null;
            }
            index = 1;
        } else if (parts.length > 0) {
            Matcher first = SEGMENT.matcher(parts[0]);
            if (!first.matches()) {
                return null;
            }
            String tag = first.group(1).toLowerCase(Locale.ROOT);
            String styleClass = first.group(2);
            if ("html".equals(tag)) {
                current = document.children().isEmpty() ? null : document.child(0);
            } else if ("body".equals(tag)) {
                current = document.body();
            } else {
                return null;
            }
            if (current != null && styleClass != null && !hasClass(current, styleClass)) {
                return null;
            }
            index = 1;
        } else {
            return null;
        }
        for (int i = index; i < parts.length && current != null; i++) {
            current = childBySegment(current, parts[i]);
        }
        return current;
    }

    private static Element childBySegment(Element parent, String segment) {
        if (segment.isEmpty()) {
            return null;
        }
        Matcher matcher = SEGMENT.matcher(segment);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid reference segment '" + segment
                    + "'; expected 'tag', 'tag.class' or 'tag.class[n]' (n = 1-based index among"
                    + " siblings of the same tag and class)");
        }
        String tag = matcher.group(1).toLowerCase(Locale.ROOT);
        String styleClass = matcher.group(2);
        int wanted = (matcher.group(3) == null) ? 1 : Integer.parseInt(matcher.group(3));
        int seen = 0;
        for (Element child : parent.children()) {
            if (!HtmlNodes.tag(child).equals(tag)) {
                continue;
            }
            if (styleClass != null && !hasClass(child, styleClass)) {
                continue;
            }
            seen++;
            if (seen == wanted) {
                return child;
            }
        }
        return null;
    }

    // ========================================================================
    // Ids and anchors
    // ========================================================================

    /**
     * The element's id when it looks stable, or {@code null}.
     *
     * <p>
     * "Stable" is a report, not a truth: an id that a framework derives per build
     * ({@code _R_lfehkd74t9_}, {@code :r1:}, {@code headlessui-popover-panel-v-1-2}) is useless
     * as a reference, and offering it would produce a reference that fails on the next build.
     * </p>
     *
     * @param element the element
     * @return the id, or {@code null}
     */
    public static String stableId(Element element) {
        if (element == null) {
            return null;
        }
        String id = element.id();
        if (id == null || id.isBlank()) {
            return null;
        }
        return generatedId(id) ? null : id;
    }

    /**
     * True for an id that a UI framework generates per render.
     *
     * @param id the id attribute
     * @return true if the id should not be used as a reference
     */
    public static boolean generatedId(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        String lower = id.toLowerCase(Locale.ROOT);
        for (String prefix : GENERATED_ID_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        if (lower.chars().allMatch(Character::isDigit)) {
            return true;
        }
        // React's useId form: a capital R with a random run of six or more digits
        return lower.matches(".*_[a-z]\\d{6,}.*");
    }

    /**
     * The ids that an in-page link points at <em>and</em> that lead to a heading or to a text
     * block: the document's own table of contents, read instead of guessed.
     *
     * @param document the document
     * @return the proven anchor ids, in document order
     */
    public static Set<String> provenAnchors(Document document) {
        Set<String> anchors = new LinkedHashSet<>();
        for (Element link : document.select("a[href^=#]")) {
            String href = link.attr("href");
            if (href.length() < 2) {
                continue;
            }
            String id = href.substring(1);
            if (id.startsWith("!") || id.contains("?")) {
                continue;
            }
            Element target = document.getElementById(id);
            if (target == null) {
                continue;
            }
            boolean heading = HtmlNodes.heading(target);
            boolean text = HtmlNodes.normalize(target.text()).length() >= 20;
            if (heading || text) {
                anchors.add(id);
            }
        }
        return anchors;
    }

    // ========================================================================
    // Fingerprint
    // ========================================================================

    /**
     * The fingerprint of an element: eight hex digits of the SHA-256 of its normalized text,
     * a slash, and the text length - e.g. {@code 4c1e88a2/5296}.
     *
     * @param element the element
     * @return the fingerprint
     */
    public static String fingerprint(Element element) {
        if (element == null) {
            return "";
        }
        String text = HtmlNodes.normalize(element.text());
        return sha256Prefix(text) + "/" + text.length();
    }

    /**
     * Checks an expected fingerprint against an element.
     *
     * @param element  the element
     * @param expected the fingerprint the caller read in an earlier outline
     * @throws IllegalArgumentException with both values when they differ
     */
    public static void requireFingerprint(Element element, String expected) {
        if (expected == null || expected.isBlank()) {
            return;
        }
        String actual = fingerprint(element);
        String wanted = expected.trim();
        int slash = wanted.indexOf('/');
        String wantedHash = (slash < 0) ? wanted : wanted.substring(0, slash);
        String wantedChars = (slash < 0) ? null : wanted.substring(slash + 1);
        boolean same = actual.startsWith(wantedHash)
                && (wantedChars == null || actual.endsWith("/" + wantedChars));
        if (!same) {
            throw new IllegalArgumentException("The fingerprint does not match: the outline named '"
                    + wanted + "' but the element now has '" + actual + "'. The page or the file"
                    + " changed since the outline was taken - run html.outline again instead of"
                    + " reading an unknown node.");
        }
    }

    private static String sha256Prefix(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available in this JVM", e);
        }
    }

    /**
     * All references of the elements between two siblings (both inclusive), used by
     * {@code html.read} with a {@code to} reference.
     *
     * @param from first element
     * @param to   last element
     * @return the elements in document order
     * @throws IllegalArgumentException if the two do not share their parent
     */
    public static List<Element> range(Element from, Element to) {
        Element parent = from.parent();
        if (parent == null || parent != to.parent()) {
            throw new IllegalArgumentException("The 'to' reference must be a sibling of the 'from'"
                    + " reference (same parent element); use a CSS selector or two calls for"
                    + " nodes in different branches");
        }
        List<Element> children = parent.children();
        int start = children.indexOf(from);
        int end = children.indexOf(to);
        if (start < 0 || end < 0) {
            throw new IllegalArgumentException("The references are not children of the same parent");
        }
        List<Element> range = new ArrayList<>();
        if (start <= end) {
            for (int i = start; i <= end; i++) {
                range.add(children.get(i));
            }
        } else {
            for (int i = end; i <= start; i++) {
                range.add(children.get(i));
            }
        }
        return range;
    }

    /**
     * The siblings from a heading up to (excluding) the next heading of the same or a higher
     * level - a section as the document itself defines it.
     *
     * @param heading a heading element
     * @return the section, at least the heading itself
     */
    public static List<Element> section(Element heading) {
        int level = HtmlNodes.headingLevel(heading);
        List<Element> section = new ArrayList<>();
        section.add(heading);
        Element parent = heading.parent();
        if (parent == null) {
            return section;
        }
        List<Element> children = parent.children();
        int start = children.indexOf(heading);
        for (int i = start + 1; i < children.size(); i++) {
            Element child = children.get(i);
            int childLevel = HtmlNodes.headingLevel(child);
            if (childLevel > 0 && childLevel <= level) {
                break;
            }
            section.add(child);
        }
        return section;
    }
}
