package org.rogmann.mcp2sdk.js;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.rogmann.mcp2sdk.html.HtmlAnalysis;
import org.rogmann.mcp2sdk.html.HtmlDocument;
import org.rogmann.mcp2sdk.html.HtmlLimits;
import org.rogmann.mcp2sdk.html.HtmlMarkdown;
import org.rogmann.mcp2sdk.html.HtmlNodes;
import org.rogmann.mcp2sdk.html.HtmlOutline;
import org.rogmann.mcp2sdk.html.HtmlRefs;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Bridge between GraalVM JavaScript and the HTML reading classes of
 * {@code org.rogmann.mcp2sdk.html}: the {@code html} namespace.
 *
 * <h3>One namespace, four questions</h3>
 * <p>
 * {@code stats} answers "what is this document" (measurements, no tree), {@code outline} answers
 * "where is the content and how do I address it" (tree with references), {@code read} delivers one
 * addressed node as Markdown, and {@code links}/{@code select}/{@code text}/{@code toMarkdown} are
 * the shortcuts around it. The heading of {@code outline} <em>is</em> the output of {@code stats} -
 * one builder, two projections, so the two can never disagree.
 * </p>
 *
 * <h3>Sources</h3>
 * <p>
 * A source is a project path, an archive display path ({@code release.zip#docs/index.html}), raw
 * bytes, or HTML text (a string whose first non-blank character is {@code <}, or an explicit
 * {@code {text: '…'}}). Paths and archives are resolved by the same rules as {@code fs},
 * {@code xml} and {@code search} - no {@code ..}, no symlink escape, entries read from memory.
 * Nothing is fetched from the network: this module converts what it is given; fetching is a module
 * of its own, with its own host list.
 * </p>
 *
 * <h3>Lifetime</h3>
 * <p>
 * Parsed documents (and their measurement) are cached for the duration of one JavaScript call - an
 * outline followed by a read must not parse 1.4 MB twice - and dropped when the call ends:
 * {@link #wireApi(Value)} returns the cache reset as the {@code AutoCloseable}.
 * </p>
 */
public class JsHtmlBridge implements JsModuleInterface {

    /** Option key of the line range accepted by {@code html.read}. */
    private static final String KEY_LINES = "lines";

    /** Largest link count that still counts as a group (a whole page is not a group). */
    private static final int MAX_GROUP_LINKS = 60;

    /** Options of {@code html.stats}. */
    private static final Set<String> STATS_OPTS = Set.of("charset", "baseUrl", "json", "tags");

    /** Options of {@code html.outline}. */
    private static final Set<String> OUTLINE_OPTS = Set.of("charset", "baseUrl", "json", "depth",
            "minChars", "maxEntries", "samples", "lines", "noise", "under", "fp", "brief",
            "maxHeadings");

    /** Options of {@code html.read}. */
    private static final Set<String> READ_OPTS = Set.of("charset", "baseUrl", "json", "as",
            "maxChars", "to", "section", "fingerprint", KEY_LINES, "keepLinks");

    /** Options of {@code html.links}. */
    private static final Set<String> LINKS_OPTS = Set.of("charset", "baseUrl", "json", "absolute",
            "dedup", "max", "external", "fragment");

    /** Options of {@code html.select}. */
    private static final Set<String> SELECT_OPTS = Set.of("charset", "baseUrl", "json", "max",
            "text");

    /** Options of {@code html.text} and {@code html.toMarkdown}. */
    private static final Set<String> TEXT_OPTS = Set.of("charset", "baseUrl", "json", "maxChars",
            "keepLinks", "keepImages", "ref");

    /** Parsed documents of this JavaScript call, keyed by display path and decoding. */
    private final Map<String, HtmlDocument> documents = new LinkedHashMap<>();

    /** The measurement of those documents (same lifetime, same reset). */
    private final Map<HtmlDocument, HtmlAnalysis> analyses = new IdentityHashMap<>();

    @Override
    public String getNamespace() {
        return "html";
    }

    @Override
    public String getSummary() {
        return "`html.help()` explains HTML reading (stats, outline with references, find a"
                + " topic by heading, targeted read as Markdown, links; no network)";
    }

    @Override
    public String getHelpTip() {
        return "html.help() (stats/outline/read/markdown)";
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        jsBindings.putMember("html", createNamespace());
        return this::clearCache;
    }

    /** Drops the per-call documents and measurements. */
    private void clearCache() {
        documents.clear();
        analyses.clear();
    }

    /**
     * Builds the {@code html} namespace object.
     *
     * @return proxy object with the html methods
     */
    public ProxyObject createNamespace() {
        Map<String, Object> methods = new LinkedHashMap<>();

        methods.put("stats", (ProxyExecutable) args -> {
            requireArgs(args, 1, "stats(source[, options])");
            Map<String, Object> opts = options(args, 1, STATS_OPTS, "stats");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            if (bool(opts, "json")) {
                Map<String, Object> map = new LinkedHashMap<>(analysis.toMap());
                if (bool(opts, "tags")) {
                    map.put("tagCounts", new LinkedHashMap<String, Object>(analysis.tagCounts()));
                }
                return GraalProxies.toProxyObject(map);
            }
            String text = analysis.toText();
            return bool(opts, "tags") ? text + "\ntags     " + tagCensus(analysis) : text;
        });

        methods.put("outline", (ProxyExecutable) args -> {
            requireArgs(args, 1, "outline(source[, options])");
            Map<String, Object> opts = options(args, 1, OUTLINE_OPTS, "outline");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            HtmlOutline outline = new HtmlOutline(analysis, outlineOptions(opts));
            if (bool(opts, "json")) {
                return GraalProxies.toProxyObject(outline.toMap());
            }
            return bool(opts, "brief") ? outline.toBrief() : outline.toText();
        });

        methods.put("read", (ProxyExecutable) args -> {
            requireArgs(args, 2, "read(source, ref[, options])");
            Map<String, Object> opts = options(args, 2, READ_OPTS, "read");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            return read(analysis, args[1], opts);
        });

        methods.put("links", (ProxyExecutable) args -> {
            requireArgs(args, 1, "links(source[, ref][, options])");
            int optionsIndex = 1;
            String ref = null;
            Value second = arg(args, 1);
            if (second != null && second.isString()) {
                ref = second.asString();
                optionsIndex = 2;
            }
            Map<String, Object> opts = options(args, optionsIndex, LINKS_OPTS, "links");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            return GraalProxies.toProxyArray(links(analysis, ref, opts));
        });

        methods.put("select", (ProxyExecutable) args -> {
            requireArgs(args, 2, "select(source, css[, options])");
            Map<String, Object> opts = options(args, 2, SELECT_OPTS, "select");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            return GraalProxies.toProxyArray(select(analysis,
                    requireText(args[1], "a CSS selector"), opts));
        });

        methods.put("text", (ProxyExecutable) args -> {
            requireArgs(args, 1, "text(source[, options])");
            Map<String, Object> opts = options(args, 1, TEXT_OPTS, "text");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            return HtmlMarkdown.text(root(analysis, str(opts, "ref")));
        });

        methods.put("toMarkdown", (ProxyExecutable) args -> {
            requireArgs(args, 1, "toMarkdown(source[, options])");
            Map<String, Object> opts = options(args, 1, TEXT_OPTS, "toMarkdown");
            HtmlAnalysis analysis = analyze(sourceArg(args[0]), opts);
            String markdown = HtmlMarkdown.render(root(analysis, str(opts, "ref")),
                    markdownOptions(opts, analysis.document(), true));
            return limit(markdown, intOpt(opts, "maxChars", HtmlLimits.MAX_READ_CHARS));
        });

        methods.put("help", (ProxyExecutable) args -> help());

        return ProxyObject.fromMap(methods);
    }

    // ========================================================================
    // read
    // ========================================================================

    private Object read(HtmlAnalysis analysis, Value refArg, Map<String, Object> opts) {
        HtmlDocument document = analysis.document();
        List<Object> lineRange = listOption(opts, KEY_LINES);
        if (lineRange == null && refArg != null && !refArg.isNull() && refArg.hasMembers()
                && !refArg.canExecute()) {
            // html.read(src, {lines: [from, to]}) - the reference argument itself names the range
            lineRange = lineRangeOf(refArg);
            if (lineRange == null) {
                throw new IllegalArgumentException("A reference object must name a line range:"
                        + " {lines: [from, to]}. A node is addressed by a string, as html.outline"
                        + " printed it (e.g. '@meldung/div' or '#meldung'), or by a CSS selector");
            }
        }
        if (lineRange != null) {
            if (lineRange.size() != 2) {
                throw new IllegalArgumentException("The 'lines' option needs two numbers:"
                        + " {lines: [from, to]} (1-based, inclusive)");
            }
            return document.sourceLines(toInt(lineRange.get(0), KEY_LINES + "[0]"),
                    toInt(lineRange.get(1), KEY_LINES + "[1]"));
        }
        String ref = requireText(refArg, "the 'ref' of the node to read (as html.outline printed"
                + " it), or {lines: [from, to]}");
        Document dom = document.document();
        Element target = HtmlRefs.resolve(dom, ref);
        HtmlRefs.requireFingerprint(target, str(opts, "fingerprint"));
        List<Element> nodes = new ArrayList<>();
        String toRef = str(opts, "to");
        if (toRef != null && !toRef.isBlank()) {
            nodes.addAll(HtmlRefs.range(target, HtmlRefs.resolve(dom, toRef)));
        } else if (bool(opts, "section")) {
            if (!HtmlNodes.heading(target)) {
                throw new IllegalArgumentException("The 'section' option needs a heading as ref,"
                        + " but '" + ref + "' is a <" + HtmlNodes.tag(target) + ">; use {to: '<ref>'}"
                        + " for an explicit range");
            }
            nodes.addAll(HtmlRefs.section(target));
        } else {
            nodes.add(target);
        }
        String as = str(opts, "as");
        String mode = (as == null) ? "markdown" : as.toLowerCase(Locale.ROOT);
        if (!List.of("markdown", "text", "html").contains(mode)) {
            throw new IllegalArgumentException("The 'as' option must be 'markdown', 'text' or"
                    + " 'html', but was '" + as + "'");
        }
        String content = "";
        switch (mode) {
            case "text" -> content = HtmlMarkdown.text(target);
            case "html" -> content = joinHtml(nodes);
            default -> content = HtmlMarkdown.renderRange(nodes,
                    markdownOptions(opts, document, true));
        }
        int max = intOpt(opts, "maxChars", HtmlLimits.MAX_READ_CHARS);
        boolean truncated = content.length() > max;
        String limited = limit(content, max);
        if (!bool(opts, "json")) {
            return limited;
        }
        int regionChars = HtmlNodes.normalize(target.text()).length();
        int producedChars = HtmlMarkdown.text(target).length();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ref", HtmlRefs.ref(target));
        result.put("tag", HtmlNodes.tag(target));
        result.put("as", mode);
        result.put("chars", content.length());
        result.put("regionChars", regionChars);
        result.put("share", share(producedChars, regionChars));
        result.put("truncated", truncated);
        result.put("fingerprint", HtmlRefs.fingerprint(target));
        int line = document.lineOf(target);
        if (line > 0) {
            result.put("line", line);
        }
        result.put("text", limited);
        return GraalProxies.toProxyObject(result);
    }

    private static String joinHtml(List<Element> nodes) {
        StringBuilder sb = new StringBuilder();
        for (Element node : nodes) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(node.outerHtml());
        }
        return sb.toString().stripTrailing();
    }

    private static double share(int produced, int region) {
        if (region <= 0) {
            return produced > 0 ? 1.0 : 0.0;
        }
        return Math.round(Math.min(1.0, (double) produced / region) * 1000.0) / 1000.0;
    }

    // ========================================================================
    // links / select
    // ========================================================================

    private List<Map<String, Object>> links(HtmlAnalysis analysis, String ref,
            Map<String, Object> opts) {
        HtmlDocument document = analysis.document();
        Element root = (ref == null || ref.isBlank())
                ? document.document().body() : HtmlRefs.resolve(document.document(), ref);
        boolean absolute = !opts.containsKey("absolute") || bool(opts, "absolute");
        boolean dedup = !opts.containsKey("dedup") || bool(opts, "dedup");
        boolean wantExternal = !opts.containsKey("external") || bool(opts, "external");
        boolean wantFragment = bool(opts, "fragment");
        int max = intOpt(opts, "max", 200);
        String base = base(opts, document);
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Element link : root.select("a[href]")) {
            String href = link.attr("href").trim();
            if (href.isEmpty()) {
                continue;
            }
            boolean fragment = href.startsWith("#");
            if (fragment && !wantFragment) {
                continue;
            }
            String url = (absolute && !fragment) ? resolve(base, href) : href;
            boolean external = !fragment && leavesSite(url, base);
            if (external && !wantExternal) {
                continue;
            }
            if (dedup && !seen.add(url)) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("url", url);
            entry.put("text", HtmlNodes.snippet(link, 120));
            entry.put("ref", HtmlRefs.ref(link));
            entry.put("fragment", fragment);
            entry.put("external", external);
            Element group = groupOf(link, root);
            if (group != null && group != link) {
                entry.put("group", HtmlRefs.ref(group));
                String title = HtmlNodes.firstHeading(group);
                entry.put("groupTitle", title.isEmpty() ? HtmlNodes.snippet(group, 60) : title);
            }
            result.add(entry);
            if (result.size() >= max) {
                break;
            }
        }
        return result;
    }

    /** True for a URL with a scheme that does not continue the base. */
    private static boolean leavesSite(String url, String base) {
        if (!url.matches("^[A-Za-z][A-Za-z0-9+.\\-]*://.*")) {
            return false;
        }
        return base == null || base.isBlank() || !url.startsWith(base);
    }

    /**
     * The nearest ancestor that carries at least two links: the teaser group or navigation list a
     * link belongs to - what keeps a list of 113 URLs readable.
     */
    private static Element groupOf(Element link, Element root) {
        Element current = link.parent();
        for (int depth = 0; current != null && depth < 6; depth++) {
            int count = current.select("a[href]").size();
            if (count >= 2 && count <= MAX_GROUP_LINKS) {
                return current;
            }
            if (current == root) {
                break;
            }
            current = current.parent();
        }
        return null;
    }

    private List<Map<String, Object>> select(HtmlAnalysis analysis, String css,
            Map<String, Object> opts) {
        int max = intOpt(opts, "max", 50);
        boolean withText = bool(opts, "text");
        Elements selected;
        try {
            selected = analysis.document().document().select(css);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("'" + css + "' is not a usable CSS selector: "
                    + e.getMessage(), e);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Element element : selected) {
            if (result.size() >= max) {
                break;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ref", HtmlRefs.ref(element));
            entry.put("tag", HtmlNodes.tag(element));
            entry.put("id", element.id());
            entry.put("chars", analysis.text(element));
            entry.put("snippet", HtmlNodes.snippet(element, 80));
            if (withText) {
                entry.put("text", HtmlMarkdown.text(element));
            }
            result.add(entry);
        }
        return result;
    }

    private static Element root(HtmlAnalysis analysis, String ref) {
        if (ref == null || ref.isBlank()) {
            return analysis.document().document().body();
        }
        return HtmlRefs.resolve(analysis.document().document(), ref);
    }

    // ========================================================================
    // Sources
    // ========================================================================

    /** Inline HTML passed as {@code {text: '…'}}. */
    private record Inline(String text) {
    }

    private HtmlAnalysis analyze(Object source, Map<String, Object> opts) {
        HtmlDocument document = documentOf(source, opts);
        HtmlAnalysis cached = analyses.get(document);
        if (cached != null) {
            return cached;
        }
        HtmlAnalysis analysis = new HtmlAnalysis(document);
        analyses.put(document, analysis);
        return analysis;
    }

    private HtmlDocument documentOf(Object source, Map<String, Object> opts) {
        String charset = str(opts, "charset");
        String baseUrl = str(opts, "baseUrl");
        if (source instanceof Inline inline) {
            return HtmlDocument.parseText(inline.text(), "<text>", baseUrl);
        }
        if (source instanceof byte[] bytes) {
            return HtmlDocument.parse(bytes, "<bytes>", charset, baseUrl);
        }
        String path = String.valueOf(source);
        String key = path + '\u0000' + charset + '\u0000' + baseUrl;
        HtmlDocument cached = documents.get(key);
        if (cached != null) {
            return cached;
        }
        HtmlDocument parsed = parsePath(path, charset, baseUrl);
        documents.put(key, parsed);
        return parsed;
    }

    private static HtmlDocument parsePath(String path, String charset, String baseUrl) {
        JsXmlSource.Resolved resolved;
        try {
            resolved = JsXmlSource.resolve(path);
        } catch (JsXmlErrors.NotFound e) {
            throw new JsUserRuntimeException(JsErrorCode.NOT_FOUND, e.getMessage(), e);
        } catch (JsXmlErrors.TooLarge e) {
            throw new JsUserRuntimeException(JsErrorCode.LIMIT_ERROR, e.getMessage(), e);
        }
        long sizeHint = resolved.sizeHint();
        if (sizeHint > HtmlLimits.MAX_INPUT_BYTES) {
            throw new IllegalArgumentException("The HTML source '" + resolved.display() + "' has "
                    + sizeHint + " bytes, which exceeds the limit of "
                    + HtmlLimits.MAX_INPUT_BYTES + " bytes (property mcp.js.html.maxBytes)");
        }
        byte[] data;
        if (resolved.hasInlineBytes()) {
            data = resolved.inlineBytes();
        } else {
            try (InputStream in = resolved.open()) {
                data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8L,
                        HtmlLimits.MAX_INPUT_BYTES) + 1);
            } catch (IOException e) {
                throw new JsUserRuntimeException("Cannot read the HTML source '"
                        + resolved.display() + "': " + e.getMessage(), e);
            }
        }
        return HtmlDocument.parse(data, resolved.display(), charset, baseUrl);
    }

    /**
     * Converts the first argument of a source-taking function: a path, an archive display path,
     * inline HTML, or bytes.
     *
     * @param value the JavaScript value
     * @return a {@link String} path, an {@link Inline} text or a {@code byte[]}
     */
    private static Object sourceArg(Value value) {
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("source must be a path, an archive path"
                    + " 'archive.zip#page.html', HTML text starting with '<', {text: '…'} or bytes");
        }
        if (value.isString()) {
            String text = value.asString();
            return text.stripLeading().startsWith("<") ? new Inline(text) : text;
        }
        if (value.hasArrayElements()) {
            return GraalProxies.toByteArray(value);
        }
        if (value.hasMembers() && !value.canExecute()) {
            Object converted = toJava(value);
            if (converted instanceof Map<?, ?> map) {
                Object text = map.get("text");
                if (text != null) {
                    return new Inline(String.valueOf(text));
                }
                Object path = map.get("path");
                if (path != null) {
                    return String.valueOf(path);
                }
            }
        }
        throw new IllegalArgumentException("source must be a path, an archive path"
                + " 'archive.zip#page.html', HTML text starting with '<', {text: '…'} or bytes"
                + " (Uint8Array), but was " + GraalProxies.describeType(value));
    }

    // ========================================================================
    // Options
    // ========================================================================

    private static Map<String, Object> options(Value[] args, int index, Set<String> allowed,
            String function) {
        Value value = arg(args, index);
        if (value == null) {
            return new LinkedHashMap<>();
        }
        if (!value.hasMembers() || value.canExecute()) {
            throw new IllegalArgumentException("The options of html." + function
                    + " must be an object (or omitted)");
        }
        Object converted = toJava(value);
        if (!(converted instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("The options of html." + function
                    + " must be an object of plain values");
        }
        Map<String, Object> options = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (!allowed.contains(key)) {
                List<String> names = new ArrayList<>(allowed);
                names.sort(String::compareTo);
                throw new IllegalArgumentException("Unknown option '" + key + "' for html."
                        + function + "; known options are: " + String.join(", ", names));
            }
            options.put(key, entry.getValue());
        }
        return options;
    }

    private static HtmlOutline.Options outlineOptions(Map<String, Object> opts) {
        HtmlOutline.Options defaults = HtmlOutline.Options.defaults();
        String noise = str(opts, "noise");
        if (noise != null && !"mark".equalsIgnoreCase(noise) && !"hide".equalsIgnoreCase(noise)) {
            throw new IllegalArgumentException("The 'noise' option must be 'mark' or 'hide', but"
                    + " was '" + noise + "'");
        }
        return new HtmlOutline.Options(
                intOpt(opts, "depth", defaults.depth()),
                intOpt(opts, "minChars", defaults.minChars()),
                intOpt(opts, "maxEntries", defaults.maxEntries()),
                intOpt(opts, "samples", defaults.samples()),
                bool(opts, "lines"),
                "hide".equalsIgnoreCase(noise),
                !opts.containsKey("fp") || bool(opts, "fp"),
                str(opts, "under"),
                intOpt(opts, "maxHeadings", defaults.maxHeadings()));
    }

    private static HtmlMarkdown.Options markdownOptions(Map<String, Object> opts,
            HtmlDocument document, boolean keepLinksDefault) {
        return new HtmlMarkdown.Options(
                opts.containsKey("keepLinks") ? bool(opts, "keepLinks") : keepLinksDefault,
                !opts.containsKey("keepImages") || bool(opts, "keepImages"),
                base(opts, document),
                Integer.MAX_VALUE);
    }

    private static String base(Map<String, Object> opts, HtmlDocument document) {
        String baseUrl = str(opts, "baseUrl");
        if (baseUrl != null && !baseUrl.isBlank()) {
            return baseUrl;
        }
        String baseHref = document.baseHref();
        if (baseHref != null && !baseHref.isBlank()) {
            return baseHref;
        }
        String base = document.baseUri();
        return (base == null) ? "" : base;
    }

    private static String resolve(String base, String target) {
        if (base == null || base.isBlank() || target.isEmpty()) {
            return target;
        }
        if (target.matches("^[A-Za-z][A-Za-z0-9+.\\-]*:.*")) {
            return target;
        }
        try {
            return new URI(base).resolve(target).toString();
        } catch (URISyntaxException | IllegalArgumentException e) {
            return target;
        }
    }

    private static String limit(String text, int max) {
        if (text == null) {
            return "";
        }
        if (max <= 0 || text.length() <= max) {
            return text;
        }
        return text.substring(0, max).stripTrailing() + "\n\n[truncated: "
                + (text.length() - max) + " more characters - raise {maxChars}, or read a smaller"
                + " ref]";
    }

    private static String tagCensus(HtmlAnalysis analysis) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : analysis.tagCounts().entrySet()) {
            if (parts.size() >= 16) {
                break;
            }
            parts.add(entry.getKey() + " " + entry.getValue());
        }
        return String.join(" · ", parts);
    }

    // ========================================================================
    // Value helpers
    // ========================================================================

    private static Value arg(Value[] args, int index) {
        if (args == null || index < 0 || index >= args.length) {
            return null;
        }
        Value value = args[index];
        return (value == null || value.isNull()) ? null : value;
    }

    private static void requireArgs(Value[] args, int min, String signature) {
        if (args == null || args.length < min) {
            throw new IllegalArgumentException("Usage: html." + signature);
        }
    }

    private static String requireText(Value value, String what) {
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("Required: " + what);
        }
        if (!value.isString()) {
            throw new IllegalArgumentException("Required: " + what + " (a string), but was "
                    + GraalProxies.describeType(value));
        }
        return value.asString();
    }

    private static String str(Map<String, Object> opts, String key) {
        Object value = opts.get(key);
        return (value == null) ? null : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> opts, String key) {
        Object value = opts.get(key);
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalArgumentException("The option '" + key + "' must be true or false, but"
                + " was '" + value + "'");
    }

    private static int intOpt(Map<String, Object> opts, String key, int fallback) {
        Object value = opts.get(key);
        return (value == null) ? fallback : toInt(value, key);
    }

    private static int toInt(Object value, String what) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'" + what + "' must be a number, but was '"
                    + value + "'", e);
        }
    }

    /**
     * The line range of a reference object ({@code {lines: [from, to]}}), or {@code null} when the
     * object does not name one.
     *
     * @param refArg the second argument of {@code html.read}
     * @return the two numbers as a list, or {@code null}
     */
    private static List<Object> lineRangeOf(Value refArg) {
        Object converted = toJava(refArg);
        if (!(converted instanceof Map<?, ?> map)) {
            return null;
        }
        Object lines = map.get(KEY_LINES);
        if (!(lines instanceof List<?> list)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        List<Object> range = (List<Object>) list;
        return range;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> listOption(Map<String, Object> opts, String key) {
        Object value = opts.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> list) {
            return (List<Object>) list;
        }
        throw new IllegalArgumentException("The option '" + key + "' must be an array, e.g."
                + " {lines: [10, 20]}, but was '" + value + "'");
    }

    private static Object toJava(Value value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            return value.fitsInLong() ? (Object) value.asLong() : (Object) value.asDouble();
        }
        if (value.hasArrayElements()) {
            List<Object> list = new ArrayList<>();
            for (long i = 0; i < value.getArraySize(); i++) {
                list.add(toJava(value.getArrayElement(i)));
            }
            return list;
        }
        if (value.hasMembers() && !value.canExecute()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Object key : value.getMemberKeys()) {
                map.put(String.valueOf(key), toJava(value.getMember(String.valueOf(key))));
            }
            return map;
        }
        return value.asString();
    }

    /**
     * The user-facing documentation of the {@code html} namespace.
     *
     * @return the help text
     */
    public static String help() {
        return """
                JS HTML API (namespace 'html')
                ==============================

                Reading HTML without reading it all: measure first, outline second, read third.
                The parser is jsoup; sources are resolved like everywhere else in this sandbox
                (project path, 'archive.zip#page.html', bytes, or HTML text whose first character
                is '<' / {text: '…'}). Nothing is fetched from the network - this module converts
                what it is given.

                The three calls, in the order they are meant to be used
                  html.stats(src[, opts])        measurements, ~15 lines
                  html.outline(src[, opts])      the same measurements PLUS the tree, every line
                                                 addressable by a ref
                  html.read(src, ref[, opts])    one addressed node as Markdown

                Finding ONE topic, not the whole page
                  The three calls answer "what is this" and "where is the content". For "give me
                  the part about X" the shorter path goes over the document's own headings -
                  they are anchors:
                    1. html.select(src, 'h2, h3')      every heading with its ref and id
                       narrower: html.select(src, 'h2:contains(Token)', {max: 5})
                       (:contains(X) is a case-insensitive substring of the element's TEXT, so
                        pick the tag that holds the text - a 'td:' guess misses a sentence that
                        sits in a <p>)
                    2. html.read(src, '#' + heading.id, {section: true})
                       or html.read(src, heading.ref, {section: true})
                  {section: true} runs from that heading to the next heading of the same or a
                  higher level, so it returns the chapter and nothing else. Worked example on a
                  593 kB documentation page: select 'h2, h3' -> 33 refs -> read '#memory'
                  {section: true} -> 12 lines of Markdown instead of 36 000 characters.
                  The outline is the other way round: it is for "I do not know what is on this
                  page", select is for "I know what I am looking for".

                stats(source[, options])
                  options {json, tags, charset, baseUrl}
                  Answers "what is this, and is it worth reading": bytes, characters, elements,
                  bytes per character, longest source line, charset and where it came from,
                  title, language, main region and its share of the text, text by type
                  (p/li/td/h/code/quote/dl/caption/other), the top regions with kind and size,
                  link counts and the hosts they point at, headings and ids (proven anchors vs
                  generated ones), machinery (script, style, template, iframe, hidden), the
                  repetition pattern ('ul>li ×379', 'article ×155 in 45 sections') and the cards:
                  repeated same-shaped blocks that carry a headline each, with the share of the
                  main text that sits in them.
                  kind is reported WITH its evidence: article | index | docs | form | empty |
                  mixed. 'empty' means fewer than 20 characters of text - a picture page, an
                  animation or a shell that a script fills; the stats then name the way on (image
                  tools, browser session).
                  An index page is '>= 8 cards with >= 50 % of the main text in them' (a card is
                  a repeated block of the same tag and class carrying a headline link, counted
                  over the whole region, innermost shape only), or '>= 8 cards in a region that
                  is >= 60 % link text' (a portal), or '>= 8 <article> teasers' - so it works with
                  and without semantic elements. 'article' needs prose - text in <p> that is not
                  link text: headlines written into <p> inside <a> are a teaser page, and a shop
                  page whose main region carries its navigation is still an article if its
                  product text is prose. 'docs' additionally needs < 70 % of the main text in <p>
                  (documentation interleaves lists, code and tables). Kinds are inherited from the chrome: everything
                  inside a <nav>, a page <header>, a <footer>, an <aside> or a <dialog> reports
                  that kind - except a <header> inside an <article>/<main>, and except a <header>
                  that contains the <h1> (a hero): both carry the headline of the page. When no region dominates the page, main is the <body> and a NOTE says
                  so - read the regions then, not the body.

                outline(source[, options])
                  options {json, brief, depth=3, minChars=200, maxEntries=40, samples=3,
                           maxHeadings=12, lines=false, noise='mark'|'hide', under, fp=true,
                           charset, baseUrl}
                  Prints the stats block, then one line per node:
                    ref  tag  chars  kind  heading-or-snippet  fp <fingerprint>  [lines a-b]
                  - ref is what read takes: '@meldung/div.content[2]' (anchor id, then the n-th
                    child of that tag AND class), 'body/div.zone[3]/ul.card-list[1]', or a
                    '#id' / CSS selector. The class makes a positional path readable and keeps it
                    stable when a block of another kind is inserted; a ref without a class still
                    resolves.
                  - fp is the fingerprint of the node's text; pass it as {fingerprint} to read
                    and a page that changed since the outline is refused instead of read.
                  - lines is the source line span - check 'maxLine' in the stats first: on a
                    minified page one line carries hundreds of kilobytes and line numbers help
                    nobody.
                  - A run of same-shaped siblings collapses to {samples} lines plus '+ n more'
                    (a teaser list); a broad level keeps {maxEntries} lines and counts the rest.
                  - Headings are never dropped, however short: they are the navigation the
                    document itself defines. A region that the depth limit would leave as one
                    opaque line is opened by its headings from 2 000 characters on (at most
                    {maxHeadings}).
                  - {under: '<ref>'} outlines one subtree; {brief: true} prints only the stats
                    and the main region's children; {noise: 'hide'} drops nav/header/footer/
                    aside/link-list/overlay lines.

                read(source, ref[, options])
                  options {as='markdown'|'text'|'html', maxChars=200000, to, section,
                           fingerprint, lines: [from, to], keepLinks, json, charset, baseUrl}
                  - {section: true} on a heading reads from it to the next heading of the same
                    or a higher level (among its siblings) - the usual way to read one chapter:
                    html.read(src, '#anchor-of-a-heading', {section: true}).
                  - {to: '<ref>'} reads from one sibling to another; both must share the parent.
                  - {json: true} answers {ref, tag, as, chars, regionChars, share, truncated,
                    fingerprint, line, text} - 'share' says whether the read got the
                    whole region (a small share usually means the wrong ref).
                  - {lines: [from, to]} - as the ref ('html.read(src, {lines: [10, 20]})') or
                    as an option - returns raw source lines instead of a node: the way into the
                    file for tools that read lines, useful only when maxLine is sane.

                links(source[, ref][, options])
                  options {absolute=true, dedup=true, max=200, external=true, fragment=false,
                           charset, baseUrl}
                  Array of {url, text, ref, fragment, external, group, groupTitle}. Relative
                  targets are resolved against {baseUrl} / '<base href>'; without a base they
                  stay relative instead of being guessed. This is the planner for a web-fetch
                  module, and group/groupTitle keep "which section was this link in" readable.

                select(source, css[, options])   options {max=50, text=false, ...}
                  Find nodes by jsoup CSS selector -> Array of {ref, tag, id, chars, snippet,
                  text?}. This is the way to locate a topic ('h2:contains(Deployment)',
                  '#memory', 'table:contains(H200)'), and 'id' is the '#'-form that read
                  takes. Reach for it before reading: one select costs a few lines, a wrong
                  read costs thousands.

                text(source[, options])          plain text flow (structure lost, on purpose)
                toMarkdown(source[, options])    the whole document (or {ref}) as Markdown

                Markdown output
                  Headings, paragraphs, nested lists, definition lists, blockquotes, fenced code
                  (with the language from class="language-x"), GFM tables (a table with colspan/
                  rowspan or a nested table becomes '- cell | cell' lines instead of a wrong
                  grid), links, images, strong/em/del/code.

                Charset and base
                  Order: {charset} > BOM > <meta charset> > UTF-8. The winner is reported
                  (charsetSource); undecodable bytes become U+FFFD and add a NOTE. Without a base
                  URL relative links cannot be resolved - the stats say so, and links stay
                  relative.

                No handles: every call parses from the source it is given. The parse (and its
                measurement) is cached for the duration of this JavaScript call, so an outline
                followed by a read costs one parse.
                """;
    }
}
