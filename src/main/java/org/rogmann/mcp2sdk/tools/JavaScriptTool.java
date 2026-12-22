package org.rogmann.mcp2sdk.tools;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.SandboxPolicy;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.SourceSection;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.rogmann.mcp2sdk.ToolSpecWithState;
import org.rogmann.mcp2sdk.ToolState;
import org.rogmann.mcp2sdk.agent.ForkCallers;
import org.rogmann.mcp2sdk.js.GraalProxies;
import org.rogmann.mcp2sdk.js.JsAgentBoardBridge;
import org.rogmann.mcp2sdk.js.JsArchiveBridge;
import org.rogmann.mcp2sdk.java.JsJavapBridge;
import org.rogmann.mcp2sdk.javaxref.JsJavaXrefBridge;
import org.rogmann.mcp2sdk.js.JsAsn1Bridge;
import org.rogmann.mcp2sdk.js.JsBrowserApiStub;
import org.rogmann.mcp2sdk.js.JsCryptoBridge;
import org.rogmann.mcp2sdk.js.JsDiffBridge;
import org.rogmann.mcp2sdk.js.JsErrorCode;
import org.rogmann.mcp2sdk.js.JsFileSystem;
import org.rogmann.mcp2sdk.js.JsFileSystemBridge;
import org.rogmann.mcp2sdk.js.JsGitBridge;
import org.rogmann.mcp2sdk.js.JsHtmlBridge;
import org.rogmann.mcp2sdk.js.JsImageBridge;
import org.rogmann.mcp2sdk.m2.JsM2Bridge;
import org.rogmann.mcp2sdk.js.JsMcpProxyBridge;
import org.rogmann.mcp2sdk.js.JsModuleInterface;
import org.rogmann.mcp2sdk.js.JsPdfBridge;
import org.rogmann.mcp2sdk.js.JsPythonBridge;
import org.rogmann.mcp2sdk.js.JsRagBridge;
import org.rogmann.mcp2sdk.js.JsSearchBridge;
import org.rogmann.mcp2sdk.js.JsSQLiteBridge;
import org.rogmann.mcp2sdk.js.JsXmlBridge;
import org.rogmann.mcp2sdk.js.JsYamlBridge;
import org.rogmann.mcp2sdk.pdfedit.JsPdfEditBridge;
import org.rogmann.mcp2sdk.poi.DocxToolBoxJsBridge;
import org.rogmann.mcp2sdk.poi.PoiToolBoxJsBridge;
import org.rogmann.mcp2sdk.poi.PptxToolBoxJsBridge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * MCP tool implementation for writing and executing small JavaScript scripts.
 * Uses GraalVM Polyglot to run JavaScript code and captures console.log output.
 * <p>
 * Each script runs with an execution timeout (default {@value #DEFAULT_TIMEOUT_SECONDS} seconds,
 * overridable per call via {@code timeoutSeconds} and globally via the system property
 * {@value #PROP_TIMEOUT_SECONDS}). A timed-out script is cancelled by closing its GraalVM
 * {@link Context} from the waiting thread; the caller then receives an error containing the
 * JavaScript stack of the cancellation point plus the output produced so far, while the full Java
 * stack trace is written to the server's error log.
 * </p>
 * <p>
 * The output returned to the caller is clipped to a limit of characters (default
 * {@value #DEFAULT_MAX_OUTPUT_CHARS}, overridable per call via {@code limit}): a faulty script
 * may produce a huge output, and a clipped output shows the first {@code limit} characters, a
 * note naming the number of omitted characters, and the last
 * {@value #TRUNCATED_OUTPUT_TAIL_CHARS} characters.
 * </p>
 * <p>
 * For that cancellation the script cannot run on the calling thread: a GraalVM {@link Context} is
 * bound to the thread that created it and may only be used from there, so the whole execution
 * (context creation, module wiring, evaluation) is moved into a worker thread
 * ({@link #JS_EXECUTOR}). The calling thread waits for the result with a deadline and cancels the
 * context of the worker thread if the deadline elapses - GraalVM explicitly supports closing a
 * context that is executing on <i>another</i> thread (see {@link Context#close(boolean)}).
 * </p>
 */
public class JavaScriptTool {

    private static final Logger LOGGER = LoggerFactory.getLogger(JavaScriptTool.class);

    private static final String NAME = "javascript";

    /**
     * System property to configure the default execution timeout in seconds, e.g.
     * {@code -Dmcp.js.executionTimeoutSeconds=120}. Used when a call does not pass
     * {@code timeoutSeconds}.
     */
    private static final String PROP_TIMEOUT_SECONDS = "mcp.js.executionTimeoutSeconds";

    /** Execution timeout in seconds used when neither {@code timeoutSeconds} nor the system property is given. */
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;

    /** Smallest accepted execution timeout in seconds. */
    private static final long MIN_TIMEOUT_SECONDS = 1;

    /** Largest accepted execution timeout in seconds (long jobs should be split up instead). */
    private static final long MAX_TIMEOUT_SECONDS = 1800;

    /**
     * Time in seconds to wait after a cancellation request for the worker thread to report its
     * (cancelled) result. Cancellation takes effect at the next guest safepoint, so a script that
     * is blocked inside a host call needs longer than that and is then left running in the
     * background (the thread is a daemon thread and does not keep the JVM alive).
     */
    private static final long CANCEL_GRACE_SECONDS = 10;

    /** Maximum number of JavaScript stack frames reported in a timeout message. */
    private static final int MAX_STACK_FRAMES = 24;

    /** Maximum number of characters of already produced output reported in a timeout message. */
    private static final int MAX_TIMEOUT_OUTPUT_CHARS = 4000;

    /**
     * Default upper bound of the characters returned as the tool's output (overridable per call
     * via {@code limit}). A faulty script (e.g. an accidental {@code console.log} inside a loop)
     * can produce an output of many megabytes; that fills the caller's context window, and the
     * useful part of the answer is lost. The output is therefore clipped by default.
     */
    private static final int DEFAULT_MAX_OUTPUT_CHARS = 80_000;

    /** Smallest accepted output limit (characters). */
    private static final int MIN_OUTPUT_LIMIT_CHARS = 1;

    /** Largest accepted output limit (characters) - a safety net, not a recommendation. */
    private static final int MAX_OUTPUT_LIMIT_CHARS = 1_000_000;

    /**
     * Number of characters from the end of a clipped output which are still shown. The tail
     * carries the interesting part (the last lines of a log, the final state, the summary), so a
     * clipped output is not merely cut at the limit.
     */
    private static final int TRUNCATED_OUTPUT_TAIL_CHARS = 200;

    /** Maximum length of the source snippet shown for a JavaScript stack frame. */
    private static final int MAX_SNIPPET_CHARS = 160;

    /**
     * Text block of a successful call whose script produced no output at all.
     * <p>
     * Without it the result carried a text block with an empty string, which reaches the caller
     * as the serialized content object {@code {"type":"text","text":""}} and reads like a broken
     * tool rather than like "the script printed nothing". The placeholder says both what
     * happened and how to produce output - {@code console.log(...)}, not {@code log(...)}:
     * this sandbox binds {@code console.log} (like Node.js, which has no global {@code log}
     * either) but no bare {@code log}.
     * </p>
     * <p>
     * Only the text block is replaced; {@code structuredContent.output} stays {@code ""}, the
     * machine-readable truth about what the script printed.
     * </p>
     */
    private static final String EMPTY_OUTPUT_PLACEHOLDER =
            "(no output, use `console.log(...)` for output)";

    /** Maximum length of an exception message (prefix, longer messages can be clipped) */
    private static final int MAX_EXCEPTION_MESSAGE_BEGIN = 8000;
    /** Maximum length of an exception message (suffix, longer messages can be clipped) */
    private static final int MAX_EXCEPTION_MESSAGE_TAIL = 400;

    /**
     * Upper bound of the help hint appended to a JavaScript error.
     * <p>
     * The hint travels with every error; a hint longer than the error it explains is noise (and
     * costs tokens in every retry of a correction loop).
     * </p>
     */
    private static final int MAX_HINT_CHARS = 300;

    /** How many module help tips the hint names at most (the ones the error mentions). */
    private static final int MAX_HINT_MODULES = 3;

    /** Counter for readable worker thread names. */
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();

    /**
     * Runs each JavaScript call in its own thread. Needed for the timeout handling: the context is
     * created and used by the worker thread, while the calling thread enforces the deadline and
     * cancels the context. Daemon threads, so a script that cannot be cancelled never blocks the
     * JVM shutdown.
     */
    private static final ExecutorService JS_EXECUTOR = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "javascript-tool-" + THREAD_COUNTER.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    /** Default execution timeout resolved from the system property (read once at class initialization). */
    private static final long EFFECTIVE_DEFAULT_TIMEOUT_SECONDS = resolveConfiguredTimeoutSeconds();

    /** tool state (active-flag, statistics) */
    private final ToolState state;

    /** The available JS-modules (namespace -&gt; module), wired into the JavaScript context on each call. */
    private final Map<String, JsModuleInterface> modules;

    /** The catalog the modules come from - it holds the runtime switches (Web UI, /tools). */
    private final JsModuleCatalog catalog;

    private JavaScriptTool(Map<String, JsModuleInterface> modules) {
        this.modules = modules;
        this.catalog = JsModuleCatalog.getInstance();
        this.state = new ToolState();
    }

    /**
     * Creates the set of available JS-modules in a deterministic (insertion) order.
     * <p>
     * Called once by {@link JsModuleCatalog}, which keeps the returned map and adds the runtime
     * switches: the modules are stateless bridges, so one set per process is enough. A second set
     * would be a second answer to "is this module enabled" and a second connection for the modules
     * whose constructor reads one ({@code mcp} asks the MCP server for its tool names).
     * </p>
     * @return module map
     */
    static Map<String, JsModuleInterface> createModules() {
        LinkedHashMap<String, JsModuleInterface> modules = new LinkedHashMap<>();
        modules.put("fs", new JsFileSystemBridge());
        modules.put("crypto", new JsCryptoBridge());
        // Read-only ASN.1 reader (docs/js/asn1.md): the ENCODING of X.690 (BER, with the DER
        // restrictions reported as findings), not the notation of X.680 - no schema is needed
        // and none is consulted. info() says what the bytes are and whether they are DER,
        // dump() prints the usual formatted form (dumpasn1/openssl style), tree()/at()/value()/
        // bytes() give the same data to a script, oid()/oids() name the identifiers. Sources are
        // paths, archive display paths, bytes or PEM text. A namespace of its own and not part
        // of `crypto`: it shares the file-format world of certificates and PKCS#12 but none of
        // that module's API (no key, no cipher, no padding), and it needs its own budgets and
        // findings - a TLV reader is a fuzz target, so depth, element count and output size are
        // bounded (JsAsn1Limits).
        modules.put("asn1", new JsAsn1Bridge());
        modules.put("archive", new JsArchiveBridge());
        modules.put("pdf", new JsPdfBridge());
        modules.put("pdfedit", new JsPdfEditBridge());
        // Read-only access to SQLite database files (tables/rows/forEachRow) with a small
        // built-in parser - no sqlite-jdbc dependency.
        modules.put("sqlite", new JsSQLiteBridge());
        // Grep-like search over files, directories and archives (docs/js/search.md).
        // Uses the same path rules as `fs` and the same archive formats as `archive`.
        modules.put("search", new JsSearchBridge());
        // Structured line diffs: hunks with line numbers and byte offsets, blocks instead of
        // hunks, and a unified patch (docs/js/diff.md). Reads with the same path rules as `fs`,
        // decodes strictly (a malformed byte is an error with its offset) and never touches
        // the network. Diffing itself is pure CPU and bounded by maxCost/maxHunks.
        modules.put("diff", new JsDiffBridge());
        // Read-only git access to the repository of the project directory (docs/js/git.md):
        // status/branches/remotes from git's machine formats (porcelain=v2 -z, for-each-ref),
        // history and diffs follow, and a read-only view of the configured GitHub/GHE server
        // (git.hub.*, server from a property - never from the caller). No MCP tool on purpose:
        // git calls are rare, and a module costs one line here instead of a schema per call.
        modules.put("git", new JsGitBridge());
        modules.put("javap", new JsJavapBridge());
        // Call sites of Java bytecode (docs/js/javap.md §10.5): which method calls which, what an
        // invokedynamic really calls (the lambda body) and on which source line - one class, read
        // in place from the same substrate as javap, no JDK tool. A module of its own because a
        // call path has its own vocabulary (edge kind, certainty, unresolved stops). Switch it off
        // with -Dmcp2sdk.module.javaxref.enabled=false.
        modules.put("javaxref", new JsJavaXrefBridge());
        // Read-only Maven repository (M2) access: classpath of a pom.xml, dependency tree,
        // JAR entry reads (the core is org.rogmann.mcp2sdk.m2.M2Resolver). The entry bytes
        // compose with javap/archive/search. Read-only by design (no write API; the sources
        // download is the single, switchable exception). Disable with
        // -Dmcp2sdk.module.m2.enabled=false.
        modules.put("m2", new JsM2Bridge());
        // Strict subset verification for machine-maintained YAML registers and approval
        // requests (parse/verify/diff). No false green: constructs outside the declared
        // subset (anchors, aliases, tags, flow collections, duplicate keys, ...) are hard
        // errors; schema-driven checks are data-driven (no register names in code).
        // Uses the snakeyaml-engine already on the classpath - no new dependency.
        modules.put("yaml", new JsYamlBridge());
        // Controlled XML reading: structure discovery and streaming via StAX (constant memory,
        // any size), XPath 1.0 queries over a per-call DOM cache, archive paths
        // ("release.tar#dir/doc.xml"). Nothing is fetched from the network: a DOCTYPE resolves
        // as a local file if one exists and is reported otherwise, so DTD-heavy documents stay
        // analysable. Zero-hit queries explain themselves (docs/js/xml.md).
        modules.put("xml", new JsXmlBridge());
        // HTML reading and conversion on jsoup (docs/js/html.md): measure first (stats), outline
        // second (a tree whose every line carries a reference, a fingerprint and - when useful -
        // a source line span), read third (one addressed node as Markdown). The three share one
        // builder, so the statistics in the outline's header are the output of html.stats.
        // Sources are resolved like fs/xml/search (path, 'archive.zip#page.html', bytes, inline
        // text) and nothing is fetched: this module converts what it is given, fetching is a
        // module of its own with its own host list.
        modules.put("html", new JsHtmlBridge());
        modules.put("python", new JsPythonBridge());
        modules.put("poi", new PoiToolBoxJsBridge());
        modules.put("docx", new DocxToolBoxJsBridge());
        modules.put("pptx", new PptxToolBoxJsBridge());
        // Image metadata and analysis without an external library (docs/js/image.md): the format
        // headers themselves (PNG chunks, JPEG SOF/EXIF, GIF blocks, BMP), colour/texture
        // statistics with a measured kind guess (text/screenshot/drawing/photo, tuned on the
        // sample images src/test/resources/js/image_*.{png,jpg}) and the bitmap side
        // (create/encode/save; the drawing family follows in P3). Sources are paths, archive
        // display paths ('report.docx#word/media/image1.png', read per level from memory) or raw
        // bytes. Disable with -Dmcp.js.image.enabled=false.
        modules.put("image", new JsImageBridge());
        // Semantic search in the RAG sources registered on the server (docs/js/rag.md):
        // the query is embedded once, the chunks of the sources of a topic (or of one named
        // source) are scored by the dot product of the unit query vector, and the best n hits are returned with
        // their provenance (provider, title, source URL) and text. Registered sources are a
        // server-side configuration (mcp.rag.sources, mcp.rag.embedding.*) - the sandbox
        // itself opens no connection, the module only calls the endpoints the server names.
        // Sources are loaded lazily on the first search; -Dmcp.rag.enabled=false hides the
        // module entirely.
        modules.put("rag", new JsRagBridge());
        // The message board of a running prefix_fork batch (docs/subagent.md §14). Two switches,
        // on purpose: the property names it in the tool description at all (off by default), and
        // the caller decides whether anything is bound - a script outside a fork thread has no
        // board, and require('board') says so with the list of what does exist.
        modules.put("board", new JsAgentBoardBridge());
        modules.put("mcp", new JsMcpProxyBridge());
        return modules;
    }

    /**
     * One JS module as the ACP chat's {@code /modules} command and the Web UI's {@code /tools}
     * page list it.
     *
     * @param namespace the bound namespace ({@code fs}), or {@code "shipped"} for the block of
     *        libraries that ship inside the server's jar
     * @param summary the module's summary (the text the tool description is built from)
     * @param advertised whether the summary appears in the MCP tool description
     * @param enabled whether the module is bound <em>right now</em>: offered by the configuration
     *        and not switched off at runtime
     * @param kind {@code "namespace"} for a bound namespace, {@code "shipped"} for the block
     */
    public record JsModuleListing(String namespace, String summary, boolean advertised,
                                  boolean enabled, String kind) {
    }

    /**
     * The JS modules of this tool, in the tool's own insertion order — the {@code /modules}
     * command of the ACP chat and the {@code /tools} page of the Web UI list them. Cheap to call:
     * the modules are the stateless bridge objects of the one catalog, built once per process.
     * <p>
     * A module the <em>configuration</em> switched off ({@link JsModuleInterface#isEnabled()},
     * e.g. {@code -Dmcp2sdk.module.git.enabled=false}) is not listed: it is not a switch, it is
     * absent. What the {@code enabled} flag reports instead is the runtime switch
     * ({@link #setModuleEnabled(String, boolean)}).
     * </p>
     * <p>
     * The libraries that ship inside the jar follow as one entry of {@code kind = "shipped"}: they
     * are not bound namespaces (there is no global {@code pdftext}), and they are switched as one
     * block because they load each other.
     * </p>
     * @return one entry per switchable module plus the shipped block, insertion-ordered
     */
    public static List<JsModuleListing> moduleListing() {
        JsModuleCatalog catalog = JsModuleCatalog.getInstance();
        List<JsModuleListing> listing = new ArrayList<>();
        for (Map.Entry<String, JsModuleInterface> entry : catalog.modules().entrySet()) {
            JsModuleInterface module = entry.getValue();
            if (!module.isEnabled()) {
                // Absent by configuration - not a switch, so the UI does not offer it.
                continue;
            }
            listing.add(new JsModuleListing(entry.getKey(), module.getSummary(),
                    module.isAdvertised(), catalog.isSwitchedOn(entry.getKey()), "namespace"));
        }
        if (!ShippedJsModules.byName().isEmpty()) {
            listing.add(new JsModuleListing(JsModuleCatalog.SHIPPED, shippedBlockSummary(), true,
                    catalog.isShippedSwitchedOn(), "shipped"));
        }
        return listing;
    }

    /**
     * Whether a JS module is bound right now, i.e. offered by the configuration and not switched
     * off at runtime.
     * @param name a namespace ({@code fs}) or {@code "shipped"} for the block of shipped libraries
     * @return true if the next script call would bind it
     * @throws IllegalArgumentException if the name is not switchable
     */
    public static boolean isModuleEnabled(String name) {
        return JsModuleCatalog.getInstance().isBound(name);
    }

    /**
     * Switches a JS module on or off at runtime, for <em>all</em> callers of this server (one
     * {@code javascript} tool, one sandbox policy - there is no per-session module set).
     * <p>
     * The switch takes effect from the next tool call: the modules are wired per call, so a script
     * that is already running keeps the modules it was started with. The tool description is
     * <em>not</em> rebuilt - it is one text built at start-up and travels in every request; a
     * module that is off answers a {@code require()} with {@code Cannot find module}, and that
     * message names the modules that are bound.
     * </p>
     * <p>
     * Switching on is refused for a module the configuration denies (see
     * {@link JsModuleInterface#isEnabled()}) - a runtime switch must not overrule the operator.
     * </p>
     * @param name a namespace ({@code fs}) or {@code "shipped"} for the block of shipped libraries
     * @param enabled the desired state
     * @return true if the switch changed, false if it already had that state
     * @throws IllegalArgumentException if the name is not switchable or the configuration denies it
     */
    public static boolean setModuleEnabled(String name, boolean enabled) {
        return JsModuleCatalog.getInstance().setEnabled(name, enabled);
    }

    /**
     * The one-line summary of the shipped block for the listings - the block is a name of its own,
     * so the entry has to say what is behind it.
     * @return the summary
     */
    private static String shippedBlockSummary() {
        StringBuilder sb = new StringBuilder("`loadShipped(name)` loads a library that ships with"
                + " the server inside its jar, switched as one block because they load each other:"
                + " ");
        boolean first = true;
        for (ShippedJsModules.Entry entry : ShippedJsModules.byName().values()) {
            if (!first) {
                sb.append(", ");
            }
            sb.append(entry.name());
            first = false;
        }
        return sb.append(" - each one answers help()").toString();
    }

    /**
     * The first declared shipped module name - an example for an error message.
     * @return the name, or {@code "name"} when nothing ships
     */
    private static String firstShippedName() {
        for (String name : ShippedJsModules.byName().keySet()) {
            return name;
        }
        return "name";
    }

    /**
     * Builds the MCP tool-description from the summaries of the enabled modules.
     * @param modules available modules
     * @return description text
     */
    private static String buildDescription(Map<String, JsModuleInterface> modules) {
        StringBuilder sb = new StringBuilder(
                "Use this tool to write and execute small scripts in JavaScript to do calculations.");
        boolean first = true;
        for (JsModuleInterface m : modules.values()) {
            // Advertised, not merely enabled: a module that depends on who is calling (board) is
            // switched on by a property here and bound per call - the description is one text and
            // travels in every request.
            if (!m.isAdvertised()) {
                continue;
            }
            sb.append(first ? " " : ", ");
            sb.append(m.getSummary());
            first = false;
        }
        if (!first) {
            sb.append(".");
        }
        if (!ShippedJsModules.byName().isEmpty()) {
            sb.append(" Shipped with the server: ");
            boolean firstShipped = true;
            for (ShippedJsModules.Entry shipped : ShippedJsModules.byName().values()) {
                if (!firstShipped) {
                    sb.append("; ");
                }
                sb.append(shipped.summary());
                firstShipped = false;
            }
            sb.append(".");
        }
        sb.append(" The modules can be switched off at runtime (Web UI, /tools); a module that is"
                + " off is not bound, and a require() error names the modules that currently are."
                + " The libraries that ship with the server are switched together as one block.");
        sb.append(" Scripts run with an execution timeout (default ")
          .append(EFFECTIVE_DEFAULT_TIMEOUT_SECONDS)
          .append(" s, override with 'timeoutSeconds'); a script exceeding it is cancelled and the")
          .append(" JavaScript stack of the cancellation point is reported.");
        sb.append(" The output is capped at ")
          .append(DEFAULT_MAX_OUTPUT_CHARS)
          .append(" characters by default (override with 'limit'); a clipped output shows the first")
          .append(" 'limit' characters, a note naming the number of omitted characters, and the last ")
          .append(TRUNCATED_OUTPUT_TAIL_CHARS)
          .append(" characters - log less or write the data to a file with fs.writeFile.");
        // What the caller sees as the output, in one sentence: the completion value of the script
        // (REPL-style, like the last line of a Node.js session) plus whatever was logged, and a
        // named placeholder instead of an empty text block when neither produced anything.
        sb.append(" A trailing expression's value is appended to the output (REPL-style, e.g.")
          .append(" `2 + 2;` answers 4); a script that prints nothing answers '")
          .append(EMPTY_OUTPUT_PLACEHOLDER)
          .append("'.");
        sb.append(" CommonJS-style project modules are supported: load('./lib.js') or")
          .append(" load('./lib.js', {sha256: '<64 hex chars>'}) (also require('./lib.js'))")
          .append(" evaluate .js files from the permitted directories; paths starting with")
          .append(" './' or '../' are resolved relative to the file given as 'path' (project")
          .append(" base for inline scripts).");
        sb.append(" Arrays and objects a module returns are JavaScript arrays/objects over the")
          .append(" module's Java data; some of them are read-only, so sort()/push()/splice() on")
          .append(" such a value fail with 'Message not supported.' - copy before modifying:")
          .append(" Array.from(x), [...x] or x.toSorted(cmp).");
        return sb.toString();
    }

    /**
     * Creates the synchronous tool specification for the JavaScript execution tool.
     * <p>
     * The tool accepts {@code script} (inline source), {@code path} (a saved JS file from the
     * project), or both. When both are given, the inline {@code script} runs first as a
     * pre-initialization step and the file content is appended - the concatenation is executed
     * as one script. This lets the LLM keep a stable bootstrap/helper prefix in {@code script}
     * while the (frequently edited) main logic lives in the file, without copying the
     * initialization into every file or editing it in. All variants are routed through the same
     * sandbox engine ({@link #runScript}), so a JavaScript file always runs under exactly the
     * same restrictions as inline source.
     * </p>
     * @return the tool specification and its state
     */
    public static ToolSpecWithState createToolInstance() {
        Map<String, JsModuleInterface> modules = JsModuleCatalog.getInstance().modules();
        String description = buildDescription(modules);

        // Define Input Schema properties
        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> scriptProp = new HashMap<>();
        scriptProp.put("type", "string");
        scriptProp.put("description",
                "JavaScript source code to execute inline. If 'path' is also given, this script "
                + "runs first (e.g. pre-initializations / helpers) and the file content is "
                + "appended afterwards. At least one of 'script' or 'path' must be provided.");
        properties.put("script", scriptProp);

        Map<String, Object> pathProp = new HashMap<>();
        pathProp.put("type", "string");
        pathProp.put("description",
                "Path of an existing JavaScript file in the project (relative to the project base "
                + "directory, optionally prefixed with /addonName/...), e.g. created/edited with "
                + "create_new_file/edit_file or fs.writeFile. It is read with the same controlled "
                + "fs access and executed in exactly the same sandbox as 'script'. If 'script' is "
                + "also given, the file runs after the inline script; otherwise the file alone is "
                + "executed. At least one of 'script' or 'path' must be provided. Relative paths "
                + "in require('./x.js')/load('./x.js') are resolved against this file's directory.");
        properties.put("path", pathProp);

        Map<String, Object> timeoutProp = new HashMap<>();
        timeoutProp.put("type", "integer");
        timeoutProp.put("description",
                "Optional execution timeout in seconds (default " + EFFECTIVE_DEFAULT_TIMEOUT_SECONDS
                + ", allowed " + MIN_TIMEOUT_SECONDS + ".." + MAX_TIMEOUT_SECONDS + "). A script "
                + "that exceeds the timeout is cancelled; the error message then contains the "
                + "JavaScript stack at the cancellation point and the output written so far.");
        properties.put("timeoutSeconds", timeoutProp);

        Map<String, Object> limitProp = new HashMap<>();
        limitProp.put("type", "integer");
        limitProp.put("description",
                "Optional upper bound of the number of characters returned as output (default "
                + DEFAULT_MAX_OUTPUT_CHARS + ", allowed " + MIN_OUTPUT_LIMIT_CHARS + ".."
                + MAX_OUTPUT_LIMIT_CHARS + "). A faulty script may produce a huge output; with "
                + "this limit the result contains the first 'limit' characters, a note how many "
                + "characters were left out, and the last " + TRUNCATED_OUTPUT_TAIL_CHARS
                + " characters. The script itself is not stopped by this limit - use "
                + "timeoutSeconds for that, or write the data to a file with fs.writeFile.");
        properties.put("limit", limitProp);

        // At least one of 'script' or 'path' must be provided; enforced in call().
        JsonSchema inputSchema = new JsonSchema("object", properties, List.of(), null, null, null);

        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name(NAME)
            .title("JavaScript Tool")
            .description(description)
            .inputSchema(inputSchema)
            .build();

        JavaScriptTool toolImpl = new JavaScriptTool(modules);

        return new ToolSpecWithState(McpServerFeatures.SyncToolSpecification.builder()
                    .tool(tool)
                    .callHandler(toolImpl::call)
                    .build(),
                toolImpl.state);
    }

    /**
     * Handles the tool call request.
     * <p>
     * Accepts {@code script} (inline source), {@code path} (a JS file to execute), or both.
     * A file is read through the controlled {@code fs} access (so only project-base / add-on
     * paths are allowed). If both are given, the inline {@code script} is executed first as a
     * pre-initialization step and the file content is appended; all combinations are executed
     * by the same engine {@link #runScript}, guaranteeing identical sandbox restrictions.
     * </p>
     * <p>
     * Undocumented compatibility fallback: when {@code script} is absent but {@code command} is
     * given, the value of {@code command} is used as the inline source and a warning is logged.
     * Some models habitually send the source under that name (the parameter name of other
     * tools); the parameter is deliberately not part of the tool schema.
     * </p>
     * @param exchange the server exchange
     * @param request the tool call request
     * @return the tool call result
     */
    McpSchema.CallToolResult call(McpSyncServerExchange exchange, CallToolRequest request) {

        // Increment call count
        state.callCount().incrementAndGet();

        Map<String, Object> arguments = request.arguments();

        Object oScript = arguments.get("script");
        if (oScript == null) {
            // Undocumented compatibility fallback: some models send the inline source as
            // 'command' - the parameter name of other tools they have seen far more often -
            // instead of 'script'. Accept it (with a warning) rather than failing the call,
            // but do not advertise it in the tool schema.
            Object oCommand = arguments.get("command");
            if (oCommand != null && !oCommand.toString().isBlank()) {
                LOGGER.warn("Tool call passed 'command' instead of 'script'; using its value as "
                        + "the inline JavaScript source ({} chars). 'command' is not a documented "
                        + "parameter of this tool.", oCommand.toString().length());
                oScript = oCommand;
            }
        }
        Object oPath = arguments.get("path");
        if (oScript == null && oPath == null) {
            return CallToolResult.builder()
                .isError(true)
                .addTextContent("Provide at least one of 'script' (inline JavaScript source code) "
                        + "or 'path' (a JavaScript file in the project to execute).")
                .build();
        }

        final long timeoutSeconds;
        try {
            timeoutSeconds = resolveTimeoutSeconds(arguments.get("timeoutSeconds"));
        } catch (IllegalArgumentException e) {
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(e.getMessage())
                .build();
        }

        final int maxOutputChars;
        try {
            maxOutputChars = resolveOutputLimit(arguments.get("limit"));
        } catch (IllegalArgumentException e) {
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(e.getMessage())
                .build();
        }

        final String script;
        final String sourceName;
        if (oPath == null) {
            // Inline-only.
            script = oScript.toString();
            sourceName = "inline";
        } else {
            String path = oPath.toString();
            String fileContent;
            try {
                fileContent = JsFileSystem.readFile(path);
            } catch (RuntimeException e) {
                return CallToolResult.builder()
                    .isError(true)
                    .addTextContent("Cannot read JavaScript file '" + path + "': " + e.getMessage())
                    .build();
            }
            if (oScript == null) {
                // File-only.
                script = fileContent;
                sourceName = path;
            } else {
                // Combined: pre-initialization (inline script) first, then the file.
                script = oScript.toString() + "\n" + fileContent;
                sourceName = "inline+" + path;
            }
        }
        // P0.3: who is speaking, decided by the session this call arrives on (docs/subagent.md §14)
        // and handed down to the worker thread - the module wiring and the script both run there,
        // where a ThreadLocal of the request thread would be invisible. Null is the normal case:
        // an ordinary conversation is nobody's fork thread.
        ForkCallers.Caller forkCaller = ForkCallers.callerOf(exchange,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds));
        return runScript(script, sourceName, timeoutSeconds, maxOutputChars,
                (oPath != null) ? oPath.toString() : null, forkCaller);
    }

    /**
     * Resolves the effective execution timeout from the optional {@code timeoutSeconds} argument.
     * @param argument the raw argument value ({@code null} = not given)
     * @return the timeout in seconds
     * @throws IllegalArgumentException if the value is not a number or out of the allowed range
     */
    private static long resolveTimeoutSeconds(Object argument) {
        if (argument == null) {
            return EFFECTIVE_DEFAULT_TIMEOUT_SECONDS;
        }
        long seconds;
        if (argument instanceof Number number) {
            seconds = Math.round(number.doubleValue());
        } else {
            try {
                seconds = Long.parseLong(argument.toString().trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Parameter 'timeoutSeconds' must be a number of "
                        + "seconds, got: " + argument);
            }
        }
        if (seconds < MIN_TIMEOUT_SECONDS || seconds > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("Parameter 'timeoutSeconds' must be between "
                    + MIN_TIMEOUT_SECONDS + " and " + MAX_TIMEOUT_SECONDS + ", got: " + argument);
        }
        return seconds;
    }

    /**
     * Resolves the effective output limit from the optional {@code limit} argument.
     * @param argument the raw argument value ({@code null} = not given)
     * @return the maximum number of characters returned as output
     * @throws IllegalArgumentException if the value is not a number or out of the allowed range
     */
    private static int resolveOutputLimit(Object argument) {
        if (argument == null) {
            return DEFAULT_MAX_OUTPUT_CHARS;
        }
        long chars;
        if (argument instanceof Number number) {
            chars = Math.round(number.doubleValue());
        } else {
            try {
                chars = Long.parseLong(argument.toString().trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Parameter 'limit' must be a number of "
                        + "characters, got: " + argument);
            }
        }
        if (chars < MIN_OUTPUT_LIMIT_CHARS || chars > MAX_OUTPUT_LIMIT_CHARS) {
            throw new IllegalArgumentException("Parameter 'limit' must be between "
                    + MIN_OUTPUT_LIMIT_CHARS + " and " + MAX_OUTPUT_LIMIT_CHARS + ", got: "
                    + argument);
        }
        return (int) chars;
    }

    /**
     * Clips an output text to the given number of characters.
     * <p>
     * A script whose output exceeds the limit (a {@code console.log} in a loop, a dump of a huge
     * data structure) would flood the caller's context. Such an output is replaced by its first
     * {@code limitChars} characters, a note naming the number of omitted characters, and its last
     * {@link #TRUNCATED_OUTPUT_TAIL_CHARS} characters - the end of a log usually carries the
     * interesting part, so it is kept as well.
     * </p>
     * @param text the output text (may be {@code null})
     * @param limitChars the maximum number of leading characters to keep
     * @return the (possibly shortened) text, with a truncation marker in between
     */
    private static String limitOutput(String text, int limitChars) {
        if (text == null) {
            return null;
        }
        int tailChars = TRUNCATED_OUTPUT_TAIL_CHARS;
        if (text.length() <= (long) limitChars + tailChars) {
            return text;
        }
        int omitted = text.length() - limitChars - tailChars;
        String marker = "\n[... output truncated by 'limit': " + omitted + " of " + text.length()
                + " characters omitted; shown are the first " + limitChars + " and the last "
                + tailChars + " characters - pass a higher 'limit', log less, or write the data "
                + "to a file with fs.writeFile ...]\n";
        LOGGER.warn("JavaScript output clipped to the limit of {} characters ({} of {} characters "
                + "omitted).", limitChars, omitted, text.length());
        return text.substring(0, limitChars) + marker + text.substring(text.length() - tailChars);
    }

    /**
     * Reads the default timeout from the system property {@value #PROP_TIMEOUT_SECONDS}.
     * @return the configured default timeout in seconds, or {@value #DEFAULT_TIMEOUT_SECONDS}
     */
    private static long resolveConfiguredTimeoutSeconds() {
        String value = System.getProperty(PROP_TIMEOUT_SECONDS);
        if (value == null || value.isBlank()) {
            return DEFAULT_TIMEOUT_SECONDS;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            if (seconds < MIN_TIMEOUT_SECONDS || seconds > MAX_TIMEOUT_SECONDS) {
                LOGGER.warn("Ignoring out-of-range '{}' value '{}' (allowed {}..{}); using default {} seconds.",
                        PROP_TIMEOUT_SECONDS, value, MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS,
                        DEFAULT_TIMEOUT_SECONDS);
                return DEFAULT_TIMEOUT_SECONDS;
            }
            return seconds;
        } catch (NumberFormatException e) {
            LOGGER.warn("Ignoring invalid '{}' value '{}' (not a number); using default {} seconds.",
                    PROP_TIMEOUT_SECONDS, value, DEFAULT_TIMEOUT_SECONDS);
            return DEFAULT_TIMEOUT_SECONDS;
        }
    }

    /**
     * Executes JavaScript source code in the sandboxed GraalVM JS context, enforcing an execution
     * timeout.
     * <p>
     * All modes of {@code javascript}-tool - inline {@code script}, file {@code path}, or the
     * combined {@code script}+{@code path} concatenation - delegate here, so every execution
     * uses the exact same sandbox, module wiring, console capture and error formatting. This is
     * what guarantees that a JavaScript file is executed under precisely the same restrictions
     * as a script passed directly by the LLM.
     * </p>
     * <p>
     * The execution itself runs in a worker thread (see {@link #JS_EXECUTOR}); this method only
     * waits for its result and cancels the execution if {@code timeoutSeconds} elapses.
     * </p>
     * @param script the JavaScript source code to execute
     * @param sourceName a human-readable name for logging (e.g. "inline" or the file path)
     * @param timeoutSeconds maximum execution time in seconds
     * @param maxOutputChars maximum number of leading output characters to return
     * @param basePath display path of the file executed via the 'path' parameter (null for
     *        inline-only); the base for resolving relative paths in require()/load()
     * @param forkCaller the fork thread behind this call, or {@code null} (the usual case)
     * @return the tool call result
     */
    private CallToolResult runScript(String script, String sourceName, long timeoutSeconds,
            int maxOutputChars, String basePath, ForkCallers.Caller forkCaller) {
        LOGGER.info("Executing JavaScript ({}, timeout {} s): {}", sourceName, timeoutSeconds, script);

        // The stdout capture buffer is created here (not in the worker) so that the output written
        // so far can be attached to the timeout message. ByteArrayOutputStream is synchronized,
        // so reading it while the worker writes is safe.
        ByteArrayOutputStream baosOut = new ByteArrayOutputStream();

        // Set before the context is cancelled; lets the worker classify its exception as timeout.
        AtomicBoolean cancelRequested = new AtomicBoolean(false);
        // The context as soon as the worker created it (cancellation target of this thread).
        AtomicReference<Context> contextRef = new AtomicReference<>();
        // The worker thread, for diagnostics if it cannot be cancelled.
        AtomicReference<Thread> workerRef = new AtomicReference<>();

        Future<CallToolResult> future = JS_EXECUTOR.submit(() -> {
            workerRef.set(Thread.currentThread());
            return executeInSandbox(script, sourceName, timeoutSeconds, maxOutputChars, baosOut,
                    cancelRequested, contextRef, basePath, forkCaller);
        });

        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return handleTimeout(future, contextRef, cancelRequested, workerRef, baosOut,
                    sourceName, timeoutSeconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelExecution(contextRef, cancelRequested);
            future.cancel(true);
            String message = "Error during JavaScript execution: The call was interrupted while "
                    + "waiting for the script (" + sourceName + ").";
            LOGGER.error(message, e);
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(message)
                .build();
        } catch (ExecutionException e) {
            // Only reachable for errors the worker does not handle itself (e.g. OutOfMemoryError).
            Throwable cause = (e.getCause() != null) ? e.getCause() : e;
            String message = "Error during JavaScript execution: " + cause;
            LOGGER.error("Error during JavaScript execution ({}): {}", sourceName, message, cause);
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(message)
                .build();
        }
    }

    /**
     * Timeout handler of {@link #runScript}: requests cancellation of the running script and waits
     * a grace period for the worker to report the resulting (cancelled) exception, which carries
     * the JavaScript stack of the cancellation point.
     * @param future the worker future
     * @param contextRef the context reference (may not be set yet)
     * @param cancelRequested cancellation flag
     * @param workerRef the worker thread reference
     * @param outCapture the stdout capture buffer
     * @param sourceName the source name for logging
     * @param timeoutSeconds the timeout that was applied
     * @return the tool call result
     */
    private CallToolResult handleTimeout(Future<CallToolResult> future, AtomicReference<Context> contextRef,
            AtomicBoolean cancelRequested, AtomicReference<Thread> workerRef, ByteArrayOutputStream outCapture,
            String sourceName, long timeoutSeconds) {

        LOGGER.warn("JavaScript execution ({}) exceeded its timeout of {} s, requesting cancellation.",
                sourceName, timeoutSeconds);
        cancelExecution(contextRef, cancelRequested);

        try {
            CallToolResult result = future.get(CANCEL_GRACE_SECONDS, TimeUnit.SECONDS);
            if (!Boolean.TRUE.equals(result.isError())) {
                // The script finished in the moment between the deadline and the cancellation.
                LOGGER.warn("JavaScript execution ({}) exceeded the timeout but completed before "
                        + "the cancellation took effect; returning its result.", sourceName);
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return notCancellableResult(workerRef, outCapture, sourceName, timeoutSeconds, future, e);
        } catch (TimeoutException e) {
            return notCancellableResult(workerRef, outCapture, sourceName, timeoutSeconds, future, e);
        } catch (ExecutionException e) {
            Throwable cause = (e.getCause() != null) ? e.getCause() : e;
            String message = "Error during JavaScript execution: The script was cancelled after "
                    + timeoutSeconds + " s (source: " + sourceName + "), but its worker thread "
                    + "reported: " + cause;
            LOGGER.error(message, cause);
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(message)
                .build();
        }
    }

    /**
     * Builds the result for a script that did not stop after the cancellation request (typically
     * because it is blocked in a host call, where no guest safepoint is reached). The thread is
     * interrupted in the background; its Java stack trace is written to the error log to show
     * where it hangs.
     * @param workerRef the worker thread reference
     * @param outCapture the stdout capture buffer
     * @param sourceName the source name for logging
     * @param timeoutSeconds the timeout that was applied
     * @param future the worker future
     * @param cause the exception that led here (timeout of the grace period / interruption)
     * @return the tool call result
     */
    private CallToolResult notCancellableResult(AtomicReference<Thread> workerRef, ByteArrayOutputStream outCapture,
            String sourceName, long timeoutSeconds, Future<CallToolResult> future, Exception cause) {

        Thread worker = workerRef.get();
        String workerStack = (worker != null) ? formatThreadStack(worker) : "(the worker thread is unknown)";
        future.cancel(true);

        StringBuilder sb = new StringBuilder("Error during JavaScript execution: The script did not "
                + "finish within " + timeoutSeconds + " s (source: " + sourceName + ") and could not "
                + "be cancelled either.");
        sb.append("\nThe script is most likely blocked inside a host call (a file, archive or "
                + "module operation) which cannot be interrupted at a JavaScript safepoint.");
        sb.append("\nThe worker thread is interrupted in the background and does not block the server.");
        appendPartialOutput(sb, outCapture);
        String message = sb.toString();

        LOGGER.error(message + "\nJava stack of thread '"
                + ((worker != null) ? worker.getName() : "?") + "':\n" + workerStack, cause);

        return CallToolResult.builder()
            .isError(true)
            .addTextContent(message)
            .build();
    }

    /**
     * Requests cancellation of a running JavaScript execution.
     * <p>
     * {@link Context#close(boolean)} with {@code true} may be called from another thread: it
     * closes the context and cancels the evaluation that is in progress. The evaluation then
     * throws a {@link PolyglotException} with {@code isCancelled()} set, which contains the
     * JavaScript stack of the cancellation point. Cancellation happens at the next guest
     * safepoint, so a script blocked in a host call keeps running until that call returns.
     * </p>
     * @param contextRef the context reference (may not be set yet)
     * @param cancelRequested cancellation flag (set even if there is no context yet)
     */
    private static void cancelExecution(AtomicReference<Context> contextRef, AtomicBoolean cancelRequested) {
        cancelRequested.set(true);
        Context context = contextRef.get();
        if (context == null) {
            // The worker has not created the context yet; it checks the flag itself.
            return;
        }
        try {
            context.close(true);
        } catch (RuntimeException e) {
            LOGGER.warn("Cancelling the JavaScript execution failed", e);
        }
    }

    /**
     * Creates the sandboxed GraalVM context, wires the modules and evaluates the script.
     * <p>
     * This method runs in the worker thread of {@link #JS_EXECUTOR}; the created context is
     * published via {@code contextRef} so that the calling thread can cancel it, and
     * {@code cancelRequested} is used to distinguish a cancellation-triggered exception from a
     * regular script error.
     * </p>
     * @param script the JavaScript source code
     * @param sourceName a human-readable name for logging and for the JavaScript source name
     * @param timeoutSeconds the timeout applied by the caller (used in the timeout message)
     * @param maxOutputChars maximum number of leading output characters returned to the caller
     * @param baosOut the (caller-owned) stdout capture buffer
     * @param cancelRequested cancellation flag
     * @param contextRef reference to publish the created context
     * @param basePath display path of the file executed via the 'path' parameter (null for
     *        inline-only); the base for resolving relative paths in require()/load()
     * @param forkCaller who is speaking, when the call comes from a thread of a running fork
     *        (resolved from the MCP session, see {@link ForkCallers}); {@code null} otherwise
     * @return the tool call result
     */
    private CallToolResult executeInSandbox(String script, String sourceName, long timeoutSeconds,
            int maxOutputChars, ByteArrayOutputStream baosOut, AtomicBoolean cancelRequested,
            AtomicReference<Context> contextRef, String basePath, ForkCallers.Caller forkCaller) {

        // Capture console.log output (stdout)
        PrintStream outCapture = new PrintStream(baosOut, true, StandardCharsets.UTF_8);

        // Capture stderr separately (e.g. Truffle warnings) for logging only
        ByteArrayOutputStream baosErr = new ByteArrayOutputStream();
        PrintStream errCapture = new PrintStream(baosErr, true, StandardCharsets.UTF_8);

        // Per-call resources returned by module wiring (e.g. an MCP client connection),
        // closed after the JavaScript call.
        List<AutoCloseable> callResources = new ArrayList<>();

        // The identity of this call, open from the wiring to the last line of the script and closed
        // in the finally below - a pooled worker thread must never meet a leftover of an earlier
        // call, which is the whole reason the scope is a value and not a set-and-forget.
        ForkCallers.Scope forkScope = null;

        Context context = null;
        try {
            context = Context.newBuilder("js")
                    .out(outCapture)
                    .err(errCapture)
                    .in(InputStream.nullInputStream())
                    .sandbox(SandboxPolicy.CONSTRAINED)
                    .build();
            contextRef.set(context);
            checkNotCancelled(cancelRequested, sourceName);

            // --- Wire console.log to capture output ---
            // Mimic native console.log: join all arguments with a space, support
            // zero arguments and non-string values (e.g. numbers).
            // Capture the guest String() function: for a host-wrapped exception it reliably yields
            // 'HostExceptionClass: message' (interop does not expose name/message as strings for
            // such wrapped exceptions, Object.keys(e) is empty); the Java class name is then
            // stripped in formatLogValue.
            Value jsStringFn = context.eval("js", "(function(v) { return String(v); })");
            ProxyExecutable logFunc = (cArgs) -> {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < cArgs.length; i++) {
                    if (i > 0) {
                        sb.append(' ');
                    }
                    formatLogValue(sb, cArgs[i], jsStringFn);
                }
                outCapture.println(sb.toString());
                return null;
            };
            ProxyObject consoleObj = ProxyObject.fromMap(Map.of(
                    "log", logFunc));
            context.getBindings("js").putMember("console", consoleObj);

            Value jsBindings = context.getBindings("js");

            // --- Identity of this call, for the modules that ask (docs/subagent.md §14, P0.3) ---
            // Opened before isEnabled()/wireApi() are asked and left open while the script runs:
            // a board call happens from inside the script, not from here.
            forkScope = ForkCallers.open(forkCaller);

            // --- Wire the configured JS-modules generically ---
            // Build the CommonJS require-targets on the fly from the modules that are
            // enabled and require()-aliasable.
            List<String> requireNames = new ArrayList<>();
            Map<String, Value> requireTargets = new HashMap<>();
            for (JsModuleInterface m : modules.values()) {
                if (!m.isEnabled()) {
                    LOGGER.info("Module '{}' disabled by the configuration, skipped", m.getNamespace());
                    continue;
                }
                if (!catalog.isSwitchedOn(m.getNamespace())) {
                    LOGGER.info("Module '{}' switched off at runtime, skipped", m.getNamespace());
                    continue;
                }
                AutoCloseable resource = m.wireApi(jsBindings);
                LOGGER.debug("Module '{}' bound to JavaScript context", m.getNamespace());
                if (resource != null) {
                    callResources.add(resource);
                }
                // Let the namespace know its own name: a failed member access then answers within
                // the module that was accessed (fs.list -> fs.readdir/fs.listFiles) instead of
                // listing candidates from every module (see GraalProxies.moduleNamespace).
                String namespace = m.getNamespace();
                if (jsBindings.hasMember(namespace)) {
                    jsBindings.putMember(namespace,
                            GraalProxies.moduleNamespace(namespace, jsBindings.getMember(namespace)));
                }
                if (m.hasRequireAlias()) {
                    requireNames.add(m.getNamespace());
                    Value nsValue = jsBindings.getMember(m.getNamespace());
                    requireTargets.put(m.getNamespace(), nsValue);
                    requireTargets.put("node:" + m.getNamespace(), nsValue);
                    registerModuleMembers(m.getNamespace(), nsValue);
                }
            }

            // --- The two browser globals an LLM writes out of habit (see JsBrowserApiStub) ---
            // atob/btoa are browser/Node APIs, not ECMAScript, and they are latin1-based: the
            // names are bound so that a call answers with the encoding-safe way of this sandbox
            // instead of a bare "btoa is not defined".
            JsBrowserApiStub.members().forEach(jsBindings::putMember);

            // --- Wire the project-file module loader (CommonJS-style) ---
            // load('./lib.js') / load('./lib.js', {sha256: '<hex>'}) and require('./lib.js')
            // evaluate a '.js' file from the permitted directories as a CommonJS module and
            // return its module.exports. The module cache lives for this execution only
            // (the context - and with it the loader - is created fresh per tool call).
            ModuleLoader moduleLoader = new ModuleLoader(context, cancelRequested, sourceName,
                    basePath, jsBindings);

            // --- Wire CommonJS-style require for the provided namespaces ---
            // LLMs often write Node.js-style code and expect require('fs') to work.
            // Map the offered namespaces onto the bound proxy objects and produce a
            // clear, actionable error for anything else. Relative paths and '.js' files
            // are delegated to the project-file module loader.
            String requireList = "'" + String.join("', '", requireNames) + "'";
            ProxyExecutable requireFunc = (cArgs) -> {
                if (cArgs == null || cArgs.length < 1 || cArgs[0].isNull()) {
                    throw new IllegalArgumentException(
                            "require(module) requires exactly one module name.");
                }
                String module = cArgs[0].asString();
                Value target = requireTargets.get(module);
                if (target == null) {
                    if (moduleLoader.looksLikeModuleFile(module)) {
                        return moduleLoader.load(module, null);
                    }
                    throw new IllegalArgumentException(
                            "Cannot find module '" + module + "'. This sandbox provides only "
                            + requireList + " (also bound globally as "
                            + String.join(", ", requireNames) + "); project files can be loaded "
                            + "with require('./file.js') or load('./file.js'), and the libraries"
                            + " that ship with the server with loadShipped(name) - "
                            + ModuleLoader.shippedNames() + " (see "
                            + ShippedJsModules.MANIFEST + "). "
                            + "There is no Node.js require for arbitrary modules, no process, "
                            + "no Buffer and no network access.");
                }
                return target;
            };
            context.getBindings("js").putMember("require", requireFunc);
            LOGGER.info("CommonJS 'require' shim bound to JavaScript context (modules: {})",
                    String.join(", ", requireNames));

            // --- Wire load() for project files with optional sha256 pinning ---
            ProxyExecutable loadFunc = (cArgs) -> {
                if (cArgs == null || cArgs.length < 1 || cArgs[0].isNull()) {
                    throw new IllegalArgumentException(
                            "load(path) requires a module path, optionally followed by an options "
                            + "object, e.g. load('./lib.js', {sha256: '<64 hex chars>'}).");
                }
                if (cArgs.length > 2) {
                    throw new IllegalArgumentException("load(path, options) takes at most two "
                            + "arguments, got " + cArgs.length + ".");
                }
                String expectedSha256 = null;
                if (cArgs.length > 1 && cArgs[1] != null && !cArgs[1].isNull()) {
                    expectedSha256 = moduleLoader.extractPinnedSha256(cArgs[1]);
                }
                return moduleLoader.load(cArgs[0].asString(), expectedSha256);
            };
            context.getBindings("js").putMember("load", loadFunc);

            // --- Wire loadShipped() for the libraries that travel with the server ---
            // loadShipped('pdftext') names a module from js/tools/modules.json; the manifest is
            // the whole list, so the sandbox never sees the jar as a file tree.
            ProxyExecutable loadShippedFunc = (cArgs) -> {
                if (!catalog.isShippedSwitchedOn()) {
                    throw new IllegalArgumentException("loadShipped(name): the shipped libraries"
                            + " are switched off at runtime (Web UI, /tools, switch '"
                            + JsModuleCatalog.SHIPPED + "'); this server ships "
                            + ModuleLoader.shippedNames() + " (declared in "
                            + ShippedJsModules.MANIFEST + ") - switch the block on to load one of"
                            + " them.");
                }
                if (cArgs == null || cArgs.length < 1 || cArgs[0].isNull()) {
                    throw new IllegalArgumentException(
                            "loadShipped(name) requires a module name, e.g. loadShipped('"
                            + firstShippedName() + "'), optionally followed by {sha256: '<64 hex"
                            + " chars>'}. This server ships "
                            + ModuleLoader.shippedNames() + " (declared in "
                            + ShippedJsModules.MANIFEST + ").");
                }
                if (cArgs.length > 2) {
                    throw new IllegalArgumentException("loadShipped(name, options) takes at most "
                            + "two arguments, got " + cArgs.length + ".");
                }
                String expectedSha256 = null;
                if (cArgs.length > 1 && cArgs[1] != null && !cArgs[1].isNull()) {
                    expectedSha256 = moduleLoader.extractPinnedSha256(cArgs[1]);
                }
                return moduleLoader.loadShipped(cArgs[0].asString(), expectedSha256);
            };
            context.getBindings("js").putMember("loadShipped", loadShippedFunc);
            LOGGER.info("CommonJS module loader bound to JavaScript context "
                    + "(require/load of '.js' project files, relative paths based on: {})",
                    (basePath != null) ? basePath : "<project base>");

            checkNotCancelled(cancelRequested, sourceName);

            // Execute the JavaScript code and capture the return value.
            // An explicit Source gives the script a readable name in JavaScript stack traces
            // (instead of GraalVM's default "Unnamed"), which matters for the timeout message.
            Source jsSource = Source.newBuilder("js", script, sourceName).build();
            Value result = context.eval(jsSource);

            outCapture.flush();
            errCapture.flush();
            String capturedOutput = baosOut.toString(StandardCharsets.UTF_8).trim();
            String capturedErr = baosErr.toString(StandardCharsets.UTF_8).trim();

            // Append the script's return value to the output if it is a meaningful string
            if (result != null && !result.isNull()) {
                String resultStr;
                if (result.isString()) {
                    resultStr = result.asString();
                } else if (result.hasArrayElements()) {
                    // e.g. fs.readBytes(...) as the trailing expression: format like console.log
                    StringBuilder sbRes = new StringBuilder();
                    formatValue(sbRes, result, 0);
                    resultStr = sbRes.toString();
                } else {
                    resultStr = String.valueOf(result);
                }
                if (resultStr != null && !resultStr.isEmpty() && !"undefined".equals(resultStr)) {
                    if (!capturedOutput.isEmpty()) {
                        capturedOutput += "\n";
                    }
                    capturedOutput += resultStr;
                }
            }

            // Log stderr output (e.g. Truffle warnings) to the server log, not to the MCP result
            if (!capturedErr.isEmpty()) {
                LOGGER.warn("JavaScript stderr output: {}", capturedErr);
            }

            // Cap the output: a faulty script may have logged megabytes.
            capturedOutput = limitOutput(capturedOutput, maxOutputChars);

            LOGGER.info("JavaScript executed successfully, output: {}", capturedOutput);

            state.callsOk().incrementAndGet();

            // Prepare structured content
            Map<String, Object> structuredContent = new HashMap<>();
            structuredContent.put("status", "success");
            structuredContent.put("output", capturedOutput);

            // A script that printed nothing (or only evaluated to undefined) would leave an empty
            // text block, which reaches the caller as {"type":"text","text":""} - it looks like a
            // broken tool instead of "no output". Say it in prose; the structured field stays ""
            // because that is the machine-readable truth about what the script printed.
            String textOutput = capturedOutput.isEmpty() ? EMPTY_OUTPUT_PLACEHOLDER : capturedOutput;

            return CallToolResult.builder()
                .isError(false)
                 .addTextContent(textOutput)
                .structuredContent(structuredContent)
                .build();
        } catch (Exception e) {
            if (isCancellation(e, cancelRequested)) {
                return buildTimeoutResult(e, sourceName, timeoutSeconds, baosOut);
            }
            StringBuilder sbMsg = new StringBuilder("Error during JavaScript execution: ");
            String thrownMessage = shortenMessage(e.getMessage());
            sbMsg.append(thrownMessage);
            String identifierHint = GraalProxies.unknownIdentifierHint(e.getMessage(), MODULE_MEMBERS);
            // A rejected write on a result proxy reads "Message not supported." and says nothing
            // else; the copy recipes are the answer (docs/js/modules.md, 'Result values').
            String readOnlyHint = GraalProxies.readOnlyProxyHint(e.getMessage());
            // The stable code goes before the details: a caller can branch on it instead of
            // matching the prose (docs/js/modules.md, 'Error codes').
            sbMsg.append("\nError code: ").append(errorCode(e, identifierHint));
            if (!identifierHint.isEmpty()) {
                sbMsg.append('\n').append(identifierHint);
            }
            if (e instanceof PolyglotException pe) {
                if (pe.isSyntaxError()) {
                    sbMsg.append("\nThe script contains a JavaScript syntax error.");
                }
                if (pe.isHostException() && pe.asHostException() != null) {
                    // Unwrap to show the original user-facing message (e.g. from fs.*/poi.*) - but
                    // only when it says something new: GraalVM's wrapper repeats the host message,
                    // and printing a 400-character message twice costs the reader the whole message
                    // for nothing.
                    String cause = shortenMessage(pe.asHostException().getMessage());
                    if (!thrownMessage.contains(cause)) {
                        sbMsg.append("\nRoot cause: ").append(cause);
                    }
                }
                if (pe.getSourceLocation() != null) {
                    SourceSection loc = pe.getSourceLocation();
                    sbMsg.append(String.format("\nSource location: (line %d, column %d)",
                            loc.getStartLine(), loc.getStartColumn()));
                }
                // One hint, not two: the module tip ("Only the modules this tool binds exist")
                // would be wrong for a read-only write, because a module call was the reason.
                if (readOnlyHint.isEmpty()) {
                    sbMsg.append(buildHint(e.getMessage()));
                }
            }
            if (!readOnlyHint.isEmpty()) {
                sbMsg.append("\nHint: ").append(readOnlyHint);
            }
            String errorMessage = limitOutput(sbMsg.toString(), maxOutputChars);
            // The exception (and with it the Java stack trace, GraalVM also prints the JavaScript
            // frames) goes to the error log, not to the caller.
            LOGGER.error("Error during JavaScript execution ({}): {}", sourceName, errorMessage, e);
            return CallToolResult.builder()
                .isError(true)
                .addTextContent(errorMessage)
                .build();
        } finally {
            // The identity goes first: whatever is still running, this worker thread must not keep
            // an identity into the next call it serves.
            if (forkScope != null) {
                forkScope.close();
            }
            closeContextQuietly(context);
            // Close per-call module resources (e.g. the MCP client connection). This is done by
            // the worker thread itself; if it is stuck and cannot be cancelled, the resources are
            // released when it finally terminates (closing them concurrently would race with the
            // still running script).
            for (AutoCloseable ac : callResources) {
                try {
                    ac.close();
                } catch (Exception e) {
                    LOGGER.warn("Error closing a per-call module resource: {}", e.getMessage());
                }
            }
        }
    }

    /**
     * Shorten a very long message.
     * @param msgText message text
     * @return message text (maybe clipped)
     */
    private static String shortenMessage(String msgText) {
        if (msgText != null && msgText.length() > MAX_EXCEPTION_MESSAGE_BEGIN + MAX_EXCEPTION_MESSAGE_TAIL + 1) {
            msgText = msgText.substring(0, MAX_EXCEPTION_MESSAGE_BEGIN)
                    + "[...removed %d chars...]".formatted(msgText.length() - MAX_EXCEPTION_MESSAGE_BEGIN - MAX_EXCEPTION_MESSAGE_TAIL)
                    + msgText.substring(msgText.length() - MAX_EXCEPTION_MESSAGE_TAIL);
        }
        return msgText;
    }

    /** Member names of the wired sandbox modules, the search space of the did-you-mean hint. */
    private static final ConcurrentHashMap<String, List<String>> MODULE_MEMBERS =
            new ConcurrentHashMap<>();

    /**
     * Remembers the member names of one wired module namespace, so an "Unknown identifier" error
     * can be answered with a did-you-mean hint (see {@link GraalProxies#unknownIdentifierHint}).
     * The member sets are constant per build; the first wiring wins and later calls keep it.
     */
    private static void registerModuleMembers(String namespace, Value nsValue) {
        List<String> keys = new ArrayList<>();
        try {
            if (nsValue != null && nsValue.hasMembers()) {
                for (Object key : nsValue.getMemberKeys()) {
                    keys.add(String.valueOf(key));
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Cannot collect the member names of module '{}' for error hints: {}",
                    namespace, e.getMessage());
        }
        MODULE_MEMBERS.putIfAbsent(namespace, List.copyOf(keys));
    }

    /**
     * Throws if a cancellation has already been requested (the timeout elapsed while the context
     * was created or the modules were wired, i.e. before the script itself was started).
     * @param cancelRequested cancellation flag
     * @param sourceName the source name for the message
     */
    private static void checkNotCancelled(AtomicBoolean cancelRequested, String sourceName) {
        if (cancelRequested.get()) {
            throw new CancelledException("The execution timeout elapsed before the JavaScript code "
                    + "in '" + sourceName + "' could be started.");
        }
    }

    /**
     * Decides whether an exception of the worker thread was caused by the timeout cancellation.
     * @param e the exception
     * @param cancelRequested cancellation flag
     * @return true if the exception (or its context) comes from a cancellation
     */
    private static boolean isCancellation(Exception e, AtomicBoolean cancelRequested) {
        return cancelRequested.get() || (e instanceof PolyglotException pe && pe.isCancelled());
    }

    /**
     * Builds the tool result of a cancelled (timed-out) script.
     * <p>
     * The caller gets the JavaScript stack of the cancellation point plus the output produced so
     * far; the error log additionally gets the Java stack trace (GraalVM prints the interleaved
     * Java/JavaScript stack of a {@link PolyglotException}).
     * </p>
     * @param cause the exception thrown by the cancelled evaluation
     * @param sourceName the source name for logging
     * @param timeoutSeconds the timeout that was applied
     * @param outCapture the stdout capture buffer
     * @return the tool call result
     */
    private CallToolResult buildTimeoutResult(Exception cause, String sourceName, long timeoutSeconds,
            ByteArrayOutputStream outCapture) {

        StringBuilder sb = new StringBuilder("Error during JavaScript execution: The script was "
                + "cancelled because it exceeded its timeout of " + timeoutSeconds + " s (source: "
                + sourceName + ").");
        sb.append("\nError code: ").append(JsErrorCode.JS_TIMEOUT);
        sb.append("\nIt probably contains an endless loop, recurses without end or computes far "
                + "too much.");
        if (cause instanceof PolyglotException pe) {
            appendGuestStack(sb, pe);
        } else {
            sb.append("\nJavaScript stack at the cancellation point: not available (")
              .append(cause.getMessage()).append(')');
        }
        appendPartialOutput(sb, outCapture);
        sb.append("\nHint: Add a loop guard, reduce the work per call (e.g. process the data in ")
          .append("smaller chunks, one call each) or pass a larger 'timeoutSeconds' (default ")
          .append(EFFECTIVE_DEFAULT_TIMEOUT_SECONDS).append(" s, maximum ")
          .append(MAX_TIMEOUT_SECONDS).append(" s).");

        String message = sb.toString();
        LOGGER.error("JavaScript execution timed out after {} s ({}):\n{}",
                timeoutSeconds, sourceName, message, cause);

        return CallToolResult.builder()
            .isError(true)
            .addTextContent(message)
            .build();
    }

    /**
     * Appends the JavaScript (guest language) stack of an exception to a message.
     * <p>
     * Host (Java) frames are skipped - they belong to the error log, not to the script author.
     * Each frame additionally shows the source code of its source section, so a timeout directly
     * shows the statement the script is stuck in.
     * </p>
     * @param sb output buffer
     * @param pe the (usually cancelled) polyglot exception
     */
    private static void appendGuestStack(StringBuilder sb, PolyglotException pe) {
        List<String> frames = new ArrayList<>();
        boolean moreFrames = false;
        try {
            for (PolyglotException.StackFrame frame : pe.getPolyglotStackTrace()) {
                if (!frame.isGuestFrame()) {
                    continue;
                }
                if (frames.size() >= MAX_STACK_FRAMES) {
                    moreFrames = true;
                    break;
                }
                String text;
                try {
                    text = frame.toString();
                } catch (RuntimeException e) {
                    text = null;
                }
                if (text == null || text.isEmpty()) {
                    text = "<unknown>";
                }
                if (!text.startsWith("at ")) {
                    text = "at " + text;
                }
                String snippet = sourceSnippet(frame);
                frames.add(snippet.isEmpty() ? text : text + "  |  " + snippet);
            }
        } catch (RuntimeException e) {
            LOGGER.debug("The JavaScript stack of the cancelled script could not be read", e);
        }
        sb.append("\nJavaScript stack at the cancellation point:");
        if (frames.isEmpty()) {
            sb.append("\n\t(unavailable)");
            return;
        }
        for (String frame : frames) {
            sb.append("\n\t").append(frame);
        }
        if (moreFrames) {
            sb.append("\n\t... (more frames omitted)");
        }
    }

    /**
     * Gets a one-line snippet of the source code a stack frame points into.
     * @param frame the guest stack frame
     * @return the snippet, or an empty string if it is not available
     */
    private static String sourceSnippet(PolyglotException.StackFrame frame) {
        try {
            SourceSection section = frame.getSourceLocation();
            if (section == null || !section.isAvailable()) {
                return "";
            }
            CharSequence code = section.getCode();
            if (code == null) {
                return "";
            }
            String oneLine = code.toString().replaceAll("\\s+", " ").trim();
            if (oneLine.isEmpty()) {
                return "";
            }
            if (oneLine.length() > MAX_SNIPPET_CHARS) {
                oneLine = oneLine.substring(0, MAX_SNIPPET_CHARS - 3) + "...";
            }
            return oneLine;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * Appends the output a script had already written when it was cancelled.
     * @param sb output buffer
     * @param outCapture the stdout capture buffer
     */
    private static void appendPartialOutput(StringBuilder sb, ByteArrayOutputStream outCapture) {
        String partial;
        try {
            partial = outCapture.toString(StandardCharsets.UTF_8).trim();
        } catch (RuntimeException e) {
            return;
        }
        if (partial.isEmpty()) {
            return;
        }
        sb.append("\nOutput written before the timeout:");
        if (partial.length() > MAX_TIMEOUT_OUTPUT_CHARS) {
            sb.append("\n").append(partial, 0, MAX_TIMEOUT_OUTPUT_CHARS);
            sb.append("\n... (output truncated, total ").append(outCapture.size()).append(" bytes)");
        } else {
            sb.append("\n").append(partial);
        }
    }

    /**
     * Renders the current Java stack trace of a thread.
     * @param thread the thread
     * @return the stack trace, one frame per line
     */
    private static String formatThreadStack(Thread thread) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement element : thread.getStackTrace()) {
            sb.append("\tat ").append(element).append('\n');
        }
        return sb.toString();
    }

    /**
     * Closes a context without failing the call. The context may already have been closed by the
     * timeout handler ({@link #cancelExecution}), which is not an error.
     * @param context the context to close (may be null)
     */
    private static void closeContextQuietly(Context context) {
        if (context == null) {
            return;
        }
        try {
            context.close();
        } catch (RuntimeException e) {
            LOGGER.debug("Closing the JavaScript context failed", e);
        }
    }

    /**
     * The stable error code of a failed JavaScript call (see {@link JsErrorCode}).
     * <p>
     * Precedence: the code a user-facing exception carries, then the shapes GraalVM can classify
     * itself (syntax error, unknown identifier, host exception). An
     * {@link IllegalArgumentException} becomes {@code ARGUMENT_INVALID} - that is the JVM
     * convention every module of this server follows for a runtime argument check, and it covers
     * the checks that predate the codes.
     * </p>
     * @param e the exception that ended the call
     * @param identifierHint the "did you mean" hint (empty when the identifier is known)
     * @return the code, never null
     */
    private static String errorCode(Throwable e, String identifierHint) {
        if (e instanceof JsErrorCode coded) {
            return coded.getCode();
        }
        if (e instanceof IllegalArgumentException) {
            return JsErrorCode.ARGUMENT_INVALID;
        }
        if (e instanceof PolyglotException pe) {
            if (pe.isSyntaxError()) {
                return JsErrorCode.JS_SYNTAX_ERROR;
            }
            if (pe.isHostException() && pe.asHostException() != null) {
                Throwable host = pe.asHostException();
                if (host instanceof JsErrorCode hostCoded) {
                    return hostCoded.getCode();
                }
                return host instanceof IllegalArgumentException
                        ? JsErrorCode.ARGUMENT_INVALID : JsErrorCode.USER_ERROR;
            }
            if (!identifierHint.isEmpty() || isNotDefined(pe)) {
                return JsErrorCode.JS_UNKNOWN_IDENTIFIER;
            }
        }
        return JsErrorCode.JS_SCRIPT_ERROR;
    }

    /**
     * Whether the guest failed on a name that does not exist (a {@code ReferenceError}).
     * <p>
     * The "did you mean" hint only fires when the name is close to something the sandbox knows;
     * a name that is far from every module member would otherwise fall through to the generic
     * script error, although "this name does not exist here" is exactly what it is.
     * </p>
     * @param pe the guest exception
     * @return true for a {@code … is not defined} error
     */
    private static boolean isNotDefined(PolyglotException pe) {
        String message = pe.getMessage();
        return message != null && message.contains("is not defined");
    }

    /**
     * Builds a short help-hint for a JavaScript error message.
     * <p>
     * The hint names only the modules the message mentions (a usage error of {@code search.grep}
     * gets the search tip, not all of them) and otherwise stays a one-liner. The previous form
     * concatenated the tips of every enabled module - with 23 modules that was well over a
     * thousand characters on <em>every</em> error, longer than the error itself and repeated on
     * each retry of a correction loop. The full list lives in the tool description, where it is
     * read once instead of on every failure.
     * </p>
     * @param message the error message (may be null)
     * @return the hint text (starting with a newline and "Hint: "), at most
     *         {@link #MAX_HINT_CHARS} characters
     */
    private String buildHint(String message) {
        List<String> tips = new ArrayList<>();
        for (JsModuleInterface m : modules.values()) {
            if (!m.isEnabled() || !catalog.isSwitchedOn(m.getNamespace()) || !m.hasRequireAlias()) {
                continue;
            }
            if (message != null && message.contains(m.getNamespace() + ".")) {
                tips.add(m.getHelpTip());
                if (tips.size() >= MAX_HINT_MODULES) {
                    break;
                }
            }
        }
        StringBuilder sb = new StringBuilder("\nHint: ");
        if (tips.isEmpty()) {
            sb.append("Only the modules this tool binds exist (no Node.js require for arbitrary"
                    + " packages, no process, no network of the script itself); each one answers"
                    + " <name>.help(), e.g. fs.help(), and the tool description lists them all.");
        } else {
            sb.append("Use ").append(String.join(", ", tips))
              .append(". Sandboxed GraalVM JS: no Node.js, no process, no network of the script"
                      + " itself (modules may call the endpoints the server configured); project"
                      + " files load with load('./file.js').");
        }
        String hint = sb.toString();
        if (hint.length() > MAX_HINT_CHARS) {
            hint = hint.substring(0, MAX_HINT_CHARS - 3) + "...";
        }
        return hint;
    }

    /**
     * Appends a string representation of a GraalVM value to a StringBuilder.
     * <p>
     * Unlike a plain {@code String.valueOf}, this handles arrays and objects
     * recursively so that e.g. {@code console.log(fs.readdir("."))} prints the
     * actual entries instead of a proxy hash code.
     * </p>
     * @param sb output buffer
     * @param arg value to format
     * @param depth current recursion depth (guards against circular structures)
     */
    private static void formatValue(StringBuilder sb, Value arg, int depth) {
        if (arg == null || arg.isNull()) {
            sb.append("null");
            return;
        }
        if (depth > 8) {
            sb.append("...");
            return;
        }
        if (arg.isString()) {
            sb.append(arg.asString());
            return;
        }
        if (arg.isNumber()) {
            sb.append(arg.fitsInLong() ? Long.toString(arg.asLong())
                    : Double.toString(arg.asDouble()));
            return;
        }
        if (arg.isBoolean()) {
            sb.append(Boolean.toString(arg.asBoolean()));
            return;
        }
        if (arg.hasArrayElements()) {
            sb.append('[');
            long size = arg.getArraySize();
            for (long i = 0; i < size; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                formatValue(sb, arg.getArrayElement(i), depth + 1);
            }
            sb.append(']');
            return;
        }
        if (arg.hasMembers()) {
            String[] keys = arg.getMemberKeys().toArray(new String[0]);
            sb.append('{');
            Arrays.sort(keys);
            for (int i = 0; i < keys.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(keys[i]).append(": ");
                formatValue(sb, arg.getMember(keys[i]), depth + 1);
            }
            sb.append('}');
            return;
        }
        // Fallback: best effort representation
        sb.append(String.valueOf(arg));
    }

    /**
     * Formats a single console.log argument. Exception values (e.g. a caught Error) are rendered
     * as a plain {@code Error: message}: they are first converted with the guest {@code String()}
     * function (reliably yielding {@code 'HostExceptionClass: message'} even though interop does
     * not expose {@code name}/{@code message} as strings for host-wrapped exceptions), then a
     * leading fully qualified Java class name is stripped. All other values fall through to
     * {@link #formatValue}.
     * <p>
     * The full Java class name remains visible in the server's error log (see
     * {@link #executeInSandbox}, which logs the exception with its stack trace).
     * </p>
     * @param sb output buffer
     * @param arg the console.log argument
     * @param guestStringFn the guest {@code String} function (from the JS bindings)
     */
    private static void formatLogValue(StringBuilder sb, Value arg, Value guestStringFn) {
        if (arg != null && arg.isException()) {
            try {
                Value s = guestStringFn.execute(arg);
                if (s != null && s.isString()) {
                    String txt = s.asString();
                    if (txt != null && !txt.isEmpty()) {
                        sb.append(stripJavaFqcnPrefix(txt));
                        return;
                    }
                }
            } catch (RuntimeException ignore) {
                // guest String() failed -> fall through to the generic formatter
            }
        }
        formatValue(sb, arg, 0);
    }

    /**
     * Removes a leading Java class name from a host-exception string representation, e.g.
     * {@code "org.rogmann.mcp2sdk.js.JsUserRuntimeException: msg"} becomes {@code "Error: msg"}.
     *
     * @param text the string representation (non-null)
     * @return the cleaned string
     */
    private static String stripJavaFqcnPrefix(String text) {
        int colon = text.indexOf(':');
        if (colon <= 0) {
            return text;
        }
        String head = text.substring(0, colon);
        if (!looksLikeJavaFqcn(head)) {
            return text;
        }
        String rest = text.substring(colon + 1).trim();
        return rest.isEmpty() ? "Error" : "Error: " + rest;
    }

    /**
     * Heuristic for a fully qualified Java class name (e.g. {@code a.b.C}): at least one dot and a
     * lowercase (package-like) first segment. Plain JS error names like {@code SyntaxError} have no
     * dot and are not matches, so they are kept unchanged.
     *
     * @param name candidate string
     * @return true if it looks like a Java fully qualified class name
     */
    private static boolean looksLikeJavaFqcn(String name) {
        if (name == null) {
            return false;
        }
        int firstDot = name.indexOf('.');
        return firstDot > 0
                && firstDot < name.length() - 1
                && Character.isLowerCase(name.charAt(0));
    }

    /**
     * CommonJS-style loader for JavaScript files from the permitted directories.
     * <p>
     * {@code load('./lib.js')} (and {@code require('./lib.js')}) read a '.js' file through the
     * controlled fs access (same path rules as {@code fs}: project-base relative,
     * {@code /addonName/...} prefixes, no traversal, no escaping symbolic links), evaluate it as
     * a CommonJS module and return its {@code module.exports}. Relative paths starting with
     * {@code ./} or {@code ../} are resolved against the directory of the file passed as the
     * tool's 'path' parameter (project base for inline scripts) and, for nested loads, against
     * the directory of the loading module. Everything else is resolved relative to the project
     * base directory.
     * </p>
     * <p>
     * <b>Shipped libraries.</b> {@code loadShipped('pdftext')} names a module inside the server's
     * own jar instead of a file of the project: the name is looked up in
     * {@code js/tools/modules.json}, and the file it declares
     * ({@code src/main/resources/js/tools/lib/pdftext.js}, in the Spring-Boot jar
     * {@code BOOT-INF/classes/js/tools/lib/pdftext.js}) is read from the classpath. Without that
     * way a library that ships with the server would be invisible to a caller whose project
     * directory is somewhere else - which is the normal case, because the server runs outside the
     * build project. A name is not a search: what the manifest does not declare cannot be loaded.
     * </p>
     * <p>
     * The optional second argument of {@code load} pins the file content: the SHA-256 of the
     * file (identical to {@code crypto.sha256(path)}, i.e. over the raw UTF-8 file bytes) must
     * match, otherwise the module is not executed. This lets a caller verify that exactly the
     * reviewed source version runs, even when the file changed between writing the script and
     * executing it.
     * </p>
     * <p>
     * The module cache lives for one execution only (the loader is created per tool call), with
     * Node.js semantics for cyclic requires (the still-initializing partial {@code exports}
     * object is returned).
     * </p>
     */
    private static final class ModuleLoader {

        /** Maximum nesting depth of module loads (defensive bound; cycles are caught by the cache). */
        private static final int MAX_MODULE_DEPTH = 32;

        /**
         * Prefix of a module that ships inside the server's own jar. It is not a caller API: a
         * caller names a shipped module with {@code loadShipped('pdftext')}, and the manifest
         * turns that into this resource name (see {@link #loadShipped(String, String)}). The
         * prefix exists so that a relative {@code require} inside a shipped module has an address
         * to resolve against, and every use of it is checked against the manifest.
         */
        static final String SHIPPED_PREFIX = "shipped:";

        private final Context context;
        private final AtomicBoolean cancelRequested;
        private final String sourceName;

        /** Display path of the file executed via the 'path' parameter (null for inline-only). */
        private final String basePath;
        /** JS bindings of the context, used to fetch the require shim for the modules. */
        private final Value jsBindings;

        /** Modules of this execution: display path -&gt; exports value. */
        private final Map<String, Value> moduleCache = new HashMap<>();
        /** SHA-256 (lowercase hex) of the file content at load time, keyed by display path. */
        private final Map<String, String> moduleSha256 = new HashMap<>();
        /** Modules currently being evaluated (innermost first), for relative path resolution. */
        private final Deque<String> evaluationStack = new ArrayDeque<>();

        /**
         * Constructor.
         * @param context the (sandboxed) GraalVM context
         * @param cancelRequested cancellation flag of the enclosing execution
         * @param sourceName human-readable name of the enclosing execution (for messages)
         * @param basePath display path of the file executed via 'path' (null for inline-only)
         * @param jsBindings the JS bindings, source of the require shim handed to the modules
         */
        ModuleLoader(Context context, AtomicBoolean cancelRequested, String sourceName,
                String basePath, Value jsBindings) {
            this.context = context;
            this.cancelRequested = cancelRequested;
            this.sourceName = sourceName;
            this.basePath = basePath;
            this.jsBindings = jsBindings;
        }

        /**
         * Decides whether a require() argument that is not a provided namespace looks like a
         * project-file module and should therefore be delegated to {@link #load}.
         * @param module the require() argument
         * @return true for relative paths, mount-prefixed paths and '.js' files
         */
        boolean looksLikeModuleFile(String module) {
            return module.startsWith("./") || module.startsWith("../") || module.startsWith("/")
                    || module.toLowerCase(Locale.ROOT).endsWith(".js");
        }

        /**
         * Extracts and validates the optional 'sha256' pin from the load() options object.
         * @param options the second load() argument (a JS object)
         * @return the expected SHA-256 as 64 lowercase hex characters, or null if not given
         */
        String extractPinnedSha256(Value options) {
            if (!options.hasMembers()) {
                throw new IllegalArgumentException("load(path, options): options must be an object "
                        + "with an optional 'sha256' member, got a non-object.");
            }
            for (String member : options.getMemberKeys()) {
                if (!"sha256".equals(member)) {
                    throw new IllegalArgumentException("load(path, options): unknown option '"
                            + member + "' (supported: 'sha256').");
                }
            }
            Value sha = options.getMember("sha256");
            if (sha == null || sha.isNull()) {
                return null;
            }
            if (!sha.isString()) {
                throw new IllegalArgumentException("load(path, options): 'sha256' must be a "
                        + "string of 64 hex characters.");
            }
            String pinned = sha.asString().trim().toLowerCase(Locale.ROOT);
            if (!pinned.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("load(path, options): 'sha256' must be a "
                        + "string of 64 hex characters, got: " + sha.asString());
            }
            return pinned;
        }

        /**
         * Loads (and evaluates) a project-file module.
         * <p>
         * The pin check happens strictly before evaluation, so a module whose content does not
         * match the pinned SHA-256 never runs. On a cache hit the pin is compared against the
         * hash recorded at load time - the pin refers to what was actually executed.
         * </p>
         * @param moduleArg the path as given by the caller
         * @param expectedSha256 the pinned SHA-256 (64 lowercase hex characters) or null
         * @return the module's exports (for a cyclic require: the partial exports object)
         */
        Value load(String moduleArg, String expectedSha256) {
            if (moduleArg == null || moduleArg.isBlank()) {
                throw new IllegalArgumentException("load(path): the module path must not be empty.");
            }
            String candidate;
            if (moduleArg.startsWith("./") || moduleArg.startsWith("../")) {
                candidate = currentDir() + "/" + moduleArg;
            } else {
                candidate = moduleArg;
            }
            if (candidate.startsWith(SHIPPED_PREFIX)) {
                // A relative require inside a shipped module resolves here - and only to a file
                // the manifest declares.
                return loadShippedResource(candidate.substring(SHIPPED_PREFIX.length()),
                        expectedSha256);
            }
            // Same path rules as fs: containment, no traversal, no escaping symbolic links.
            Path safePath = JsFileSystem.resolveSafePath(candidate);
            String display = JsFileSystem.toRelative(safePath);
            if (!display.toLowerCase(Locale.ROOT).endsWith(".js")) {
                throw new IllegalArgumentException("Only '.js' files can be loaded as modules, "
                        + "got: " + display + " (asked for '" + moduleArg + "')");
            }
            Value cached = cachedModule(display, expectedSha256);
            if (cached != null) {
                return cached;
            }
            return evaluate(display, JsFileSystem.readFile(display), expectedSha256);
        }

        /**
         * Loads a library that ships inside the server's jar by its <b>declared name</b>.
         * <p>
         * {@code loadShipped('pdftext')} looks the name up in {@code js/tools/modules.json} and
         * evaluates {@code js/tools/lib/pdftext.js} from the classpath. A name is not a path:
         * there is no search, no directory to enumerate, no jar layout in the caller's string, and
         * nothing outside the manifest can be reached. That is the way a library gets to a server
         * that does not run in the build project (where {@code src/main/resources} is not on
         * disk); a project file keeps being loaded with {@code load('./file.js')}.
         * </p>
         * @param name the declared name ({@code pdftext})
         * @param expectedSha256 the pinned SHA-256, or null
         * @return the module's exports
         */
        Value loadShipped(String name, String expectedSha256) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("loadShipped(name): the module name must not"
                        + " be empty - this server ships " + shippedNames() + " (see "
                        + ShippedJsModules.MANIFEST + ")");
            }
            ShippedJsModules.Entry entry = ShippedJsModules.byName().get(name.trim());
            if (entry == null) {
                throw new IllegalArgumentException("loadShipped('" + name + "'): no such module -"
                        + " this server ships " + shippedNames() + " (declared in "
                        + ShippedJsModules.MANIFEST + "); project files are loaded with"
                        + " load('./file.js')");
            }
            return loadShippedEntry(entry, expectedSha256);
        }

        /**
         * Loads a shipped module by its resource name - the way a relative {@code require} inside
         * a shipped module names its neighbour. A file the manifest does not declare is refused,
         * so this adds no second way into the jar.
         * @param resource the resource name relative to {@code js/tools/lib/}
         * @param expectedSha256 the pinned SHA-256, or null
         * @return the module's exports
         */
        private Value loadShippedResource(String resource, String expectedSha256) {
            String normalized = normalizeResource(resource);
            ShippedJsModules.Entry entry = ShippedJsModules.byFile(normalized);
            if (entry == null) {
                throw new IllegalArgumentException("No shipped module '" + normalized + "' - this"
                        + " server ships " + shippedNames() + " (declared in "
                        + ShippedJsModules.MANIFEST + "); a module inside the jar is named by"
                        + " loadShipped(name)");
            }
            return loadShippedEntry(entry, expectedSha256);
        }

        /**
         * Reads and evaluates one declared module.
         * @param entry the manifest entry
         * @param expectedSha256 the pinned SHA-256, or null
         * @return the module's exports
         */
        private Value loadShippedEntry(ShippedJsModules.Entry entry, String expectedSha256) {
            String display = SHIPPED_PREFIX + entry.file();
            Value cached = cachedModule(display, expectedSha256);
            if (cached != null) {
                return cached;
            }
            String content;
            try (InputStream in = JavaScriptTool.class.getClassLoader()
                    .getResourceAsStream(ShippedJsModules.ROOT + entry.file())) {
                if (in == null) {
                    throw new IllegalStateException("The manifest declares '" + entry.name()
                            + "' as " + ShippedJsModules.ROOT + entry.file() + ", but the"
                            + " resource is not on the classpath - the build did not copy"
                            + " src/main/resources");
                }
                content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalArgumentException("Cannot read the shipped module '" + entry.name()
                        + "': " + e.getMessage(), e);
            }
            return evaluate(display, content, expectedSha256);
        }

        /**
         * The declared module names, for an error message the caller can act on.
         * @return the names in quotes, comma-separated
         */
        static String shippedNames() {
            StringBuilder sb = new StringBuilder();
            for (String name : ShippedJsModules.byName().keySet()) {
                if (!sb.isEmpty()) {
                    sb.append(", ");
                }
                sb.append('\'').append(name).append('\'');
            }
            return sb.isEmpty() ? "(none)" : sb.toString();
        }

        /**
         * Normalizes a resource name: backslashes become slashes, empty and {@code .} segments
         * vanish, and a {@code ..} segment is refused (a shipped module is never resolved
         * upwards).
         * @param resource the resource name as the caller wrote it
         * @return the normalized name
         */
        private static String normalizeResource(String resource) {
            StringBuilder out = new StringBuilder();
            for (String part : resource.replace('\\', '/').split("/")) {
                if (part.isEmpty() || ".".equals(part)) {
                    continue;
                }
                if ("..".equals(part)) {
                    throw new IllegalArgumentException("'..' is not allowed in a shipped module"
                            + " path: " + resource);
                }
                if (!out.isEmpty()) {
                    out.append('/');
                }
                out.append(part);
            }
            return out.toString();
        }

        /**
         * Answers an already loaded module - the still-initializing partial exports for a cyclic
         * require - or null.
         * @param display the display path of the module
         * @param expectedSha256 the pinned SHA-256, or null
         * @return the exports, or null when the module was not loaded yet
         */
        private Value cachedModule(String display, String expectedSha256) {
            Value cached = moduleCache.get(display);
            if (cached == null) {
                return null;
            }
            // Cyclic require: the still-initializing module returns its partial exports.
            if (expectedSha256 != null && !expectedSha256.equals(moduleSha256.get(display))) {
                throw new IllegalArgumentException(
                        pinningMismatchMessage(display, expectedSha256, moduleSha256.get(display)));
            }
            LOGGER.debug("JavaScript module cache hit ({}), returning exports", display);
            return cached;
        }

        /**
         * Evaluates a module's source as CommonJS: pin check, depth check, the
         * {@code (function (exports, require, module, __filename, __dirname) …)} wrapper and the
         * cache entry (inserted before the evaluation so a cyclic require sees the partial
         * exports).
         * @param display the display path (a project file path or {@code shipped:lib/x.js})
         * @param content the module source
         * @param expectedSha256 the pinned SHA-256, or null
         * @return the module's exports
         */
        private Value evaluate(String display, String content, String expectedSha256) {
            String sha256 = sha256Hex(content);
            if (expectedSha256 != null && !expectedSha256.equals(sha256)) {
                throw new IllegalArgumentException(
                        pinningMismatchMessage(display, expectedSha256, sha256));
            }
            if (evaluationStack.size() >= MAX_MODULE_DEPTH) {
                throw new IllegalArgumentException("Module nesting deeper than " + MAX_MODULE_DEPTH
                        + " while loading '" + display + "' (in " + sourceName + ").");
            }
            LOGGER.info("JavaScript module loaded: {} (sha256: {})", display, sha256);

            Value exportsObj = context.eval("js", "({})");
            // Inserted before the evaluation so that a cyclic require gets the partial exports.
            moduleCache.put(display, exportsObj);
            moduleSha256.put(display, sha256);
            evaluationStack.push(display);
            try {
                checkNotCancelled(cancelRequested, sourceName);
                Value moduleObj = context.eval("js", "({exports: null})");
                moduleObj.putMember("exports", exportsObj);
                // The source is named after the file, so JavaScript stack traces (e.g. in
                // timeout messages) point into the module file.
                String wrapped = "(function (exports, require, module, __filename, __dirname) {\n"
                        + content + "\n})";
                Source moduleSource = Source.newBuilder("js", wrapped, display).build();
                Value moduleFn = context.eval(moduleSource);
                Value requireValue = jsBindings.getMember("require");
                moduleFn.execute(exportsObj, requireValue, moduleObj,
                        context.asValue(display), context.asValue(dirOf(display)));
                Value finalExports = moduleObj.getMember("exports");
                moduleCache.put(display, finalExports);
                return finalExports;
            } catch (IOException e) {
                // Do not leave a half-initialized module in the cache.
                moduleCache.remove(display);
                moduleSha256.remove(display);
                throw new IllegalArgumentException("Cannot load module '" + display + "': " + e.getMessage(), e);
            } catch (RuntimeException e) {
                // Do not leave a half-initialized module in the cache.
                moduleCache.remove(display);
                moduleSha256.remove(display);
                throw e;
            } finally {
                evaluationStack.pop();
            }
        }

        /**
         * Returns the directory (display path) of the module currently being evaluated, or the
         * base directory of the execution (directory of the 'path' file, project base for
         * inline scripts).
         * @return directory display path ("." for the project base)
         */
        private String currentDir() {
            String currentFile = evaluationStack.isEmpty() ? basePath : evaluationStack.peek();
            return (currentFile != null) ? dirOf(currentFile) : ".";
        }

        /**
         * Returns the directory part of a display path.
         * @param displayPath a project-relative (or mount-prefixed) file path
         * @return the directory part ("." if the path has no directory)
         */
        private static String dirOf(String displayPath) {
            int slash = displayPath.lastIndexOf('/');
            return (slash < 0) ? "." : displayPath.substring(0, slash);
        }

        /**
         * Builds the error message for a sha256 pinning mismatch.
         * @param display display path of the module
         * @param expected the pinned hash
         * @param actual the hash of the loaded content (or null on a cache hit without hash)
         * @return the error message
         */
        private static String pinningMismatchMessage(String display, String expected, String actual) {
            return "sha256 mismatch for module " + display + ": pinned " + expected
                    + ", but the content hashes to " + ((actual != null) ? actual : "<unknown>")
                    + ". The file changed after the hash was pinned - re-read it, re-pin the new "
                    + "hash, or load it without a pin.";
        }

        /**
         * Computes the SHA-256 of a module file's content. The content is the strict UTF-8
         * decoding of the raw file bytes (see {@link JsFileSystem#readFile(String)}), so the
         * hash is identical to {@code crypto.sha256(path)} over the raw file bytes.
         * @param content the file content
         * @return lowercase hex hash
         */
        private static String sha256Hex(String content) {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(hash);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is not available", e);
            }
        }
    }

    /**
     * Internal signal that a timeout elapsed before the script could be handed to GraalVM
     * (context creation / module wiring). It is handled like a cancelled evaluation.
     */
    private static final class CancelledException extends RuntimeException {

        /**
         * Constructor.
         * @param message detail message
         */
        CancelledException(String message) {
            super(message);
        }
    }

}
