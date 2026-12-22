package org.rogmann.mcp2sdk.python;

import org.rogmann.mcp2sdk.WorkProject;
import org.rogmann.mcp2sdk.js.JsFileSystem;
import org.rogmann.mcp2sdk.js.JsUserRuntimeException;
import org.rogmann.mcp2sdk.review.ReviewEntry;
import org.rogmann.mcp2sdk.review.ReviewPersistenceType;
import org.rogmann.mcp2sdk.review.ReviewStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Central service of the four-eyes approval workflow for Python script executions.
 * <p>
 * The LLM submits a request ({@code python.exec}/{@code python.submit} in the JS
 * sandbox); the request is shown to the human reviewer in the web UI
 * ({@code /review}). Only an explicit approval triggers the execution, and the
 * approval binds to the tuple (script, SHA-256, argv, cwd, write targets,
 * expectations):
 * </p>
 * <ul>
 *   <li>The SHA-256 of the script is computed at submission time and the full
 *       source is snapshotted into the run directory, so the reviewer sees and
 *       approves exactly one content version.</li>
 *   <li>Immediately before execution the file is re-read and hashed again - a
 *       changed file voids the approval (hard error, no execution).</li>
 *   <li>The process is started with an explicit argument list (no shell); the
 *       script path is validated like every {@code fs} path.</li>
 *   <li>stdout, stderr, exit code, the expectation results and the decision
 *       (who approved/denied, comment) are persisted under
 *       {@code runs/python-exec/<id>/} - a run is reconstructable afterwards
 *       ("green" is an artifact, not a claim).</li>
 * </ul>
 * <p>
 * Two usage patterns are supported:
 * </p>
 * <ul>
 *   <li><b>Blocking</b> ({@link #execBlocking}): the tool call waits for the
 *       decision (up to {@code waitSeconds}) and returns the result directly.</li>
 *   <li><b>Non-blocking</b> ({@code python.submit}/{@code python.status}/
 *       {@code python.result}): the call returns immediately; after the reviewer
 *       approves, the execution runs asynchronously on an internal executor.</li>
 * </ul>
 * <p>
 * A request whose approval window ran out ({@code expired}) can be woken up again with
 * {@link #renewPending(String, Integer, String)}: same id, same run directory, same
 * approved tuple - the model does not have to transmit the whole request again, and a
 * blocking wait that is still running simply keeps waiting on the extended deadline.
 * A {@code denied} request is excluded: the four-eyes decision of a human is final.
 * </p>
 */
public class PythonExecReviewService {

    private static final Logger LOG = LoggerFactory.getLogger(PythonExecReviewService.class);

    /**
     * Reaper for approval windows that no blocking caller is watching.
     * <p>
     * Declared <b>before</b> {@link #INSTANCE} and scheduled lazily
     * ({@link #ensureReaperScheduled()}): static fields are initialized in declaration
     * order, so a singleton created above this line could not touch a reaper declared
     * below it - the constructor would see {@code null}. Starting on the first armed
     * window keeps that ordering trap away for good and costs nothing while no window
     * exists.
     * </p>
     */
    private static final java.util.concurrent.ScheduledExecutorService WINDOW_REAPER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "python-exec-window-reaper");
                thread.setDaemon(true);
                return thread;
            });

    /** True once {@link #WINDOW_REAPER} has the periodic sweep scheduled. */
    private static volatile boolean reaperScheduled;

    /** Singleton instance (the JS module bridge is not Spring-managed). */
    private static final PythonExecReviewService INSTANCE = new PythonExecReviewService();

    /** Run-directory root, relative to the project base directory. */
    public static final String RUNS_DIR = "runs/python-exec";

    /** Name of the complete stdout log inside the run directory. */
    public static final String STDOUT_FILE = "stdout.txt";

    /** Name of the complete stderr log inside the run directory. */
    public static final String STDERR_FILE = "stderr.txt";

    /**
     * Bytes of one stream that are kept in memory ({@link #PREVIEW_HEAD_BYTES} from
     * the beginning plus {@link #PREVIEW_TAIL_BYTES} from the end).
     * <p>
     * This does <em>not</em> limit what is stored: the process output is streamed into
     * {@code stdout.txt}/{@code stderr.txt} in full (a 30 MB log is a 30 MB file).
     * The limit only bounds the copy that travels to the review UI and to the LLM, so
     * that a chatty script cannot exhaust the heap, the browser or the model context.
     * </p>
     */
    public static final int MAX_CAPTURE_BYTES = 512 * 1024;

    /** Bytes at the beginning of a stream that are kept in the in-memory preview. */
    public static final int PREVIEW_HEAD_BYTES = 384 * 1024;

    /**
     * Bytes at the end of a stream that are kept in the in-memory preview - the tail
     * is where a crash, a traceback or the final summary line shows up.
     */
    public static final int PREVIEW_TAIL_BYTES = 128 * 1024;

    /**
     * Largest log file that is read completely to match a regular expression
     * expectation. Above this size a regex is checked against the preview only and a
     * non-match is reported as <em>not provable</em> (never as fulfilled).
     * <p>
     * Not {@code final}: lowered by the unit tests to exercise the large-output path
     * without writing gigabytes.
     * </p>
     */
    static long maxRegexScanBytes = 8L * 1024 * 1024;

    /** Lines at the beginning of a stream that the review UI shows. */
    public static final int UI_PREVIEW_HEAD_LINES = 200;

    /** Lines at the end of a stream that the review UI shows. */
    public static final int UI_PREVIEW_TAIL_LINES = 200;

    /** Maximum number of argv elements. */
    private static final int MAX_ARGV = 200;

    /** Maximum length of a single argv element. */
    private static final int MAX_ARG_LENGTH = 32768;

    /** Maximum length of a single expectation line. */
    private static final int MAX_EXPECT_LENGTH = 256;

    /** Maximum length of the free-text reason. */
    private static final int MAX_REASON_LENGTH = 2000;

    /** Default process timeout in seconds. */
    private static final int DEFAULT_TIMEOUT_SECONDS = 120;

    /** Default wait time of a blocking exec in seconds. */
    private static final int DEFAULT_WAIT_SECONDS = 300;

    /**
     * How often a single request may be re-armed with {@code python.renew}.
     * <p>
     * Re-arming never grants anything - it only puts the request back into
     * {@code pending}, so a human still has to approve it - but a model that polls
     * in a loop could otherwise keep nagging the reviewer forever. After the limit
     * the model has to submit again, which is also a useful signal: the run obviously
     * needs a fresh look (new reason, maybe changed expectations).
     * </p>
     */
    public static final int MAX_RENEWALS = 5;

    /**
     * Interval of the window reaper in seconds.
     * <p>
     * An approval window must end when nobody decides, whether or not a tool call is
     * still blocked on it - otherwise a re-armed request (or a {@code submit} with an
     * explicit {@code waitSeconds}) would sit in the review UI forever and the
     * countdown reported to the model would be a lie. Requests <em>without</em> an
     * armed window (plain {@code python.submit}) are not touched: those wait for the
     * reviewer as long as it takes, by design.
     * </p>
     */
    private static final long REAP_INTERVAL_SECONDS = 2;

    /** Lower bound for timeoutSeconds / waitSeconds. */
    private static final int MIN_SECONDS = 1;

    /**
     * Upper bound in seconds for {@code timeoutSeconds} and {@code waitSeconds}.
     * <p>
     * Public so that help texts and error messages can quote the real limit instead of a
     * hardcoded copy that drifts (a help text once claimed 1800 while the code allowed 9600).
     * </p>
     */
    public static final int MAX_SECONDS = 9600;

    /** Grace period in seconds after destroyForcibly() before the wait gives up. */
    private static final long KILL_GRACE_SECONDS = 10;

    private static final Pattern EXIT_PATTERN = Pattern.compile("exit (\\d+)");

    /** Id format: readable timestamp plus a short random suffix. */
    private static final DateTimeFormatter ID_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(ZoneOffset.UTC);

    /** Requests by id. */
    private final Map<String, RequestEntry> requests = new ConcurrentHashMap<>();

    /** Counter for readable executor thread names (declared before use in the executor below). */
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();

    /** Executes approved requests asynchronously (non-blocking pattern). */
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "python-exec-" + THREAD_COUNTER.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    private PythonExecReviewService() {
        // Singleton. The window reaper is NOT started here: static initialization order
        // would let a constructor see a not-yet-initialized executor. It is scheduled
        // on the first armed approval window instead (ensureReaperScheduled).
    }

    /**
     * Returns the singleton instance.
     * @return the service instance
     */
    public static PythonExecReviewService getInstance() {
        return INSTANCE;
    }

    // ========================================================================
    // Request entry (mutable state of one request)
    // ========================================================================

    /**
     * Mutable state of a single Python execution request.
     * <p>
     * Status lifecycle: {@code pending} -&gt; ({@code approved} -&gt; {@code executing}
     * -&gt; {@code executed}|{@code hashMismatch}|{@code execError} | {@code denied} |
     * {@code expired}). All transitions happen inside {@link #lock}; the fields
     * themselves are volatile so that readers (web UI) never block.
     * </p>
     * <p>
     * An {@code expired} request is not the end of the story: {@link #renewPending}
     * puts it back into {@code pending} under the same id and the same approved tuple,
     * so a model whose request nobody saw in time does not have to submit the whole
     * spec again. A {@code denied} request can never be re-armed - only the reviewer
     * decides about a request, the model only asks for it.
     * </p>
     */
    public static final class RequestEntry {

        /** The immutable request data (id, script, sha256, argv, ...). */
        public final PythonExecRequest request;

        /** Run directory (absolute) holding all artifacts. */
        public final Path runDir;

        /** Script source at submission time (what the reviewer sees). */
        public final String snapshot;

        /** Lock for state transitions and for the wait/notify of blocking waits. */
        public final Object lock = new Object();

        /**
         * Current status (volatile; transitions synchronized on {@link #lock}).
         * <p>
         * Read this; do <b>not</b> assign to it. Every transition goes through
         * {@link #setStatus(String)}, which also mirrors the state onto the review entry so the
         * shared review page and {@code result.yaml} can never disagree.
         * </p>
         */
        public volatile String status = "pending";

        /**
         * The same request on the shared review list - <b>this object</b>, not a copy, so there is
         * one status per request. Built at submission time and registered with the review store.
         */
        public volatile org.rogmann.mcp2sdk.review.ReviewEntry review;

        /** Reviewer comment (denial reason) or terminal error detail. */
        public volatile String comment = "";

        /** ISO-8601 timestamp of the decision (empty while pending). */
        public volatile String decidedAt = "";

        /** True if a blocking caller executes the request itself after approval. */
        public volatile boolean claimed;

        /** The terminal result (set exactly once, when the run is finished). */
        public volatile PythonExecResult result;

        /**
         * End of the approval window in {@link System#nanoTime()} units (0 = no window).
         * <p>
         * A field and not a local variable of {@link #execBlocking} on purpose: the
         * blocking wait re-reads it in every loop iteration, so
         * {@link #renewPending(String, Integer, String)} can extend a wait that is
         * already running ("the pending timer runs again" without re-submitting).
         * </p>
         */
        public volatile long waitDeadlineNanos;

        /**
         * Same deadline as {@link #waitDeadlineNanos}, but wall-clock (epoch millis) so
         * that the review UI can show when the window closes. 0 = no window armed.
         */
        public volatile long waitExpiresAtMillis;

        /** Seconds the reviewer currently has to decide (a re-arm may change it). */
        public volatile int effectiveWaitSeconds;

        /** Number of times this request was re-armed with {@code python.renew} (0 = never). */
        public volatile int renewCount;

        /** ISO-8601 timestamp of the last re-arm ({@code ""} if never). */
        public volatile String renewedAt = "";

        /** Free-text note of the last re-arm - why it was re-armed ({@code ""} if none). */
        public volatile String renewNote = "";

        /** Human-readable log of every re-arm, newest last (replaced atomically). */
        public volatile List<String> renewalLog = List.of();

        private RequestEntry(PythonExecRequest request, Path runDir, String snapshot) {
            this.request = request;
            this.runDir = runDir;
            this.snapshot = snapshot;
            this.effectiveWaitSeconds = request.waitSeconds();
        }

        /**
         * Returns the request id.
         * @return the id
         */
        public String getId() {
            return request.id();
        }

        /**
         * The one way this request's status changes.
         * <p>
         * Assigning to {@link #status} directly is what would let {@code result.yaml} and the
         * review page drift apart: the Python strings ({@code pending}, {@code executed},
         * {@code hashMismatch}, ...) are what the artifacts and the LLM see, while the shared
         * review page speaks {@link org.rogmann.mcp2sdk.review.ReviewStatus}. Writing both here,
         * inside the caller's {@link #lock} and with the translation at one place
         * ({@link PythonReviewService#toReviewStatus(String)}), keeps one state with two spellings
         * instead of two states.
         * </p>
         * <p>
         * The review entry is deliberately not touched when it is absent (a request created before
         * the review wiring existed, or a unit test that only exercises the process handling).
         * </p>
         *
         * @param newStatus the Python status string
         */
        void setStatus(String newStatus) {
            this.status = newStatus;
            if (review != null) {
                review.setStatus(PythonReviewService.toReviewStatus(newStatus));
            }
        }

        /**
         * The one way the reviewer comment changes - mirrored onto the review entry, so the page
         * shows the denial reason or the expiry note together with the status instead of a state
         * without its explanation. {@code null} becomes the empty string, as before.
         *
         * @param newComment reviewer comment or expiry/error detail, may be null
         */
        void setComment(String newComment) {
            this.comment = (newComment == null) ? "" : newComment.trim();
            if (review != null) {
                review.setComment(this.comment);
            }
        }

        /**
         * The one way the decision timestamp changes - mirrored like
         * {@link #setComment(String)}: an expiry that the page shows without a time would look
         * like it never happened.
         *
         * @param newTimestamp ISO-8601 timestamp, may be null for "not decided"
         */
        void setDecidedAt(String newTimestamp) {
            this.decidedAt = (newTimestamp == null) ? "" : newTimestamp.trim();
            if (review != null) {
                review.setDecidedAt(this.decidedAt);
            }
        }
    }

    // ========================================================================
    // Submission (from the JS sandbox)
    // ========================================================================

    /**
     * Validates the request parameters, computes the script hash, snapshots the
     * script into the run directory and registers the request as {@code pending}.
     *
     * @param scriptPath script path relative to the project base (must end with .py)
     * @param argv process arguments (may be null or empty)
     * @param cwd working directory (may be null for the project base)
     * @param writeTargets declared write targets (may be null or empty)
     * @param expect declared expectations (mandatory: at least one line)
     * @param reason free-text justification for the reviewer (optional)
     * @param timeoutSeconds process timeout (null = default 120 s)
     * @param waitSeconds blocking wait time (null = default 300 s)
     * @return the registered request entry (status: pending)
     * @throws JsUserRuntimeException if a parameter is invalid
     */
    public RequestEntry submit(String scriptPath, List<String> argv, String cwd,
            List<String> writeTargets, List<String> expect, String reason,
            Integer timeoutSeconds, Integer waitSeconds) {

        if (scriptPath == null || scriptPath.isBlank()) {
            throw new JsUserRuntimeException(
                    "python.exec/submit: 'path' is required (a .py file relative to the project base).");
        }
        String path = scriptPath.trim();
        if (!path.toLowerCase(Locale.ROOT).endsWith(".py")) {
            throw new JsUserRuntimeException("python.exec/submit: 'path' must point to a '.py' file, got: " + path);
        }
        Path scriptAbs = JsFileSystem.resolveSafePath(path);
        if (!Files.isRegularFile(scriptAbs)) {
            throw new JsUserRuntimeException("python.exec/submit: file not found: " + path);
        }
        String snapshot;
        try {
            snapshot = JsFileSystem.readFile(path);
        } catch (RuntimeException e) {
            throw new JsUserRuntimeException("python.exec/submit: cannot read '" + path + "': " + e.getMessage(), e);
        }
        String sha256 = sha256Hex(snapshot);

        List<String> argvList = normalizeStringList("argv", argv, false);
        String cwdValue = ".";
        if (cwd != null && !cwd.isBlank()) {
            Path cwdAbs = JsFileSystem.resolveSafePath(cwd.trim());
            if (!Files.isDirectory(cwdAbs)) {
                throw new JsUserRuntimeException("python.exec/submit: 'cwd' is not a directory: " + cwd.trim());
            }
            cwdValue = JsFileSystem.toRelative(cwdAbs);
        }
        List<String> targets = normalizeStringList("writeTargets", writeTargets, false);
        List<String> expectList = normalizeStringList("expect", expect, true);
        if (expectList.isEmpty()) {
            throw new JsUserRuntimeException("python.exec/submit: 'expect' is required with at least one expected "
                    + "observation (e.g. 'exit 0') - the run is checked against a pre-stated expectation "
                    + "instead of being interpreted afterwards.");
        }
        String reasonValue = (reason == null) ? "" : reason.trim();
        if (reasonValue.length() > MAX_REASON_LENGTH) {
            reasonValue = reasonValue.substring(0, MAX_REASON_LENGTH);
        }
        int timeout = clampSeconds(timeoutSeconds, DEFAULT_TIMEOUT_SECONDS, "timeoutSeconds");
        int wait = clampSeconds(waitSeconds, DEFAULT_WAIT_SECONDS, "waitSeconds");

        String id = newId();
        Path runDir = createRunDir(id);
        PythonExecRequest request = new PythonExecRequest(id, JsFileSystem.toRelative(scriptAbs), sha256,
                argvList, cwdValue, targets, expectList, reasonValue, timeout, wait, Instant.now().toString());
        RequestEntry entry = new RequestEntry(request, runDir, snapshot);
        requests.put(id, entry);
        // The same object also goes on the shared review list, so the page and the artifacts read
        // one status. Nothing about the request itself changes - not the id, not the run directory,
        // not the artifacts, not the JS result; this only makes the request visible outside the
        // service. Failure to register must never lose an execution request, so it is contained.
        entry.review = registerWithReviewList(entry, snapshot);
        if (waitSeconds != null) {
            // An explicitly requested window is honoured even without a blocking caller:
            // the reaper expires the request when it runs out. A submit WITHOUT
            // waitSeconds stays pending until the reviewer decides (long-standing
            // behaviour - the reviewer takes the time they need).
            synchronized (entry.lock) {
                armWindowLocked(entry, wait);
            }
        }
        writeRequestFile(entry);
        writeSnapshotFile(entry);
        LOG.info("Python execution request submitted: {} (script {}, sha256 {}, argv {}, timeout {} s)",
                id, request.scriptPath(), sha256, argvList, timeout);
        return entry;
    }

    /**
     * Puts the request on the shared review list.
     * <p>
     * The id, the submission timestamp and the run directory are the ones this service already
     * allocated: {@code runs/python-exec/<id>/} and its artifacts stay exactly as they are, because
     * the model's documentation and the on-disk record describe them. Only the presentation is
     * built here - the source snapshot as a {@code CODE} attribute pointing at
     * {@code script.snapshot}, the digest as a {@code HASH} attribute, arguments, declared write
     * targets and expectations as lists.
     * </p>
     * <p>
     * A failure to register is logged and swallowed: losing an execution request because a page
     * could not be fed would be far worse than a request that is decided the old way. The entry
     * then simply has no {@code review} twin, and {@link RequestEntry#setStatus(String)} tolerates
     * that.
     * </p>
     *
     * @param entry    the request entry (already in {@link #requests})
     * @param snapshot the script source at submission time
     * @return the review entry, or {@code null} when registration failed
     */
    private ReviewEntry registerWithReviewList(RequestEntry entry, String snapshot) {
        PythonExecRequest r = entry.request;
        String runDir = JsFileSystem.toRelative(entry.runDir);
        try {
            ReviewEntry review = ReviewEntry.withId(r.id(), PythonReviewService.TOOL_ID,
                    PythonReviewService.TOOL_TITLE, PythonReviewAttributes.titleFor(r),
                    r.reason(), PythonReviewAttributes.forRequest(r, snapshot, runDir),
                    ReviewPersistenceType.FILESYSTEM, runDir, r.submittedAt(), r.waitSeconds(),
                    // The reviewer's decision enters the machine through the existing path, so the
                    // approval window, decision.txt and the wake-up of a blocked exec stay as they
                    // are. On success the answer is the requested status - deterministic, because
                    // the asynchronous execution may advance "approved" to "executing" at any
                    // moment after the lock is released, and the page must not show a spurious
                    // "not pending anymore" for a decision that DID take effect. Only a refused
                    // decision (too late) is answered with the actual current status. A decision
                    // that came too late is reported as a status, never thrown: the review page is
                    // not where exceptions belong.
                    decision -> {
                        try {
                            decide(decision.id(), decision.approved(), decision.comment());
                            return PythonReviewService.toReviewStatus(
                                    decision.approved() ? "approved" : "denied");
                        } catch (JsUserRuntimeException e) {
                            LOG.info("Python execution request {} could not be decided: {}",
                                    decision.id(), e.getMessage());
                            RequestEntry decided = requests.get(decision.id());
                            return PythonReviewService.toReviewStatus(
                                    decided == null ? null : decided.status);
                        }
                    });
            review.setExpiresAtMillis(entry.waitExpiresAtMillis);
            ReviewStore.getInstance().add(review);
            return review;
        } catch (RuntimeException e) {
            LOG.error("Python execution request {} could not be put on the review list;"
                    + " it stays decidable through the Python review UI path only: {}",
                    r.id(), e.getMessage());
            return null;
        }
    }

    /**
     * Returns the entry for a request id.
     * @param id the request id
     * @return the entry (never null)
     * @throws JsUserRuntimeException if the id is unknown
     */
    public RequestEntry get(String id) {
        RequestEntry entry = requests.get(id);
        if (entry == null) {
            throw new JsUserRuntimeException("Unknown Python execution request id: " + id);
        }
        return entry;
    }

    /**
     * Returns all requests, newest first.
     * @return list of entries
     */
    public List<RequestEntry> listAll() {
        List<RequestEntry> all = new ArrayList<>(requests.values());
        all.sort(Comparator.comparing(e -> e.request.id(), Comparator.reverseOrder()));
        return all;
    }

    // ========================================================================
    // Decision (from the web UI)
    // ========================================================================

    /**
     * Records the reviewer's decision.
     * <p>
     * If the request is approved and no blocking caller is waiting
     * ({@code claimed == false}), the execution is started asynchronously on the
     * internal executor. A blocking caller ({@link #execBlocking}) transitions the
     * request to {@code executing} and runs the process itself.
     * </p>
     * @param id the request id
     * @param approved true to approve, false to deny
     * @param comment optional reviewer comment (shown to the LLM on denial)
     * @throws JsUserRuntimeException if the request is unknown or no longer pending
     */
    public void decide(String id, boolean approved, String comment) {
        RequestEntry entry = get(id);
        synchronized (entry.lock) {
            if (!"pending".equals(entry.status)) {
                throw new JsUserRuntimeException("Request " + id + " is not pending anymore (status: "
                        + entry.status + ").");
            }
            entry.setStatus(approved ? "approved" : "denied");
            entry.setComment(comment);
            entry.setDecidedAt(Instant.now().toString());
            disarmWindowLocked(entry);
            entry.lock.notifyAll();
        }
        writeDecisionFile(entry);
        LOG.info("Python execution request {} {}: {}", id, approved ? "APPROVED" : "DENIED",
                entry.comment.isEmpty() ? "(no comment)" : entry.comment);
        if (approved && !entry.claimed) {
            executor.submit(() -> {
                try {
                    execute(entry);
                } catch (RuntimeException e) {
                    LOG.error("Asynchronous execution of Python request {} failed", id, e);
                }
            });
        }
    }

    /**
     * Marks a still-pending request as {@code expired}. Used when the tool call
     * that submitted the request has ended without a decision (timeout, cancel).
     * @param id the request id
     * @return true if the request was pending and is now expired
     */
    public boolean expireIfPending(String id) {
        RequestEntry entry = requests.get(id);
        if (entry == null) {
            return false;
        }
        synchronized (entry.lock) {
            if (!"pending".equals(entry.status)) {
                return false;
            }
            entry.setStatus("expired");
            entry.setComment("expired: the tool call that submitted this request ended before a decision");
            entry.setDecidedAt(Instant.now().toString());
            disarmWindowLocked(entry);
            entry.lock.notifyAll();
        }
        writeDecisionFile(entry);
        LOG.info("Python execution request {} expired (no decision)", id);
        return true;
    }

    /**
     * Marks all still-pending requests of the given ids as {@code expired}.
     * @param ids the request ids
     */
    public void expirePending(List<String> ids) {
        if (ids == null) {
            return;
        }
        for (String id : ids) {
            expireIfPending(id);
        }
    }

    // ========================================================================
    // Re-arming a request (python.renew)
    // ========================================================================

    /**
     * Re-arms a request so the reviewer can decide it again - under the <b>same id</b>
     * and with the <b>same approved tuple</b> (script, SHA-256, argv, cwd, write
     * targets, expectations).
     * <p>
     * This is the counterpart of an expiry. When nobody sees a request in time it goes
     * to {@code expired} and the model would otherwise have to send the whole spec
     * again; a re-arm only re-enters {@code pending} (and extends a blocking wait that
     * is still running, see {@link RequestEntry#waitDeadlineNanos}). Nothing else
     * changes: same run directory, same snapshot, same id, so the artifacts of a
     * re-armed request stay one continuous story.
     * </p>
     * <p>
     * <b>What is never allowed:</b>
     * </p>
     * <ul>
     *   <li>{@code denied} - a denial is a human decision. A model must not be able to
     *       wear it down; it has to address the comment and submit a new request.</li>
     *   <li>{@code approved} / {@code executing} / {@code executed} - the decision was
     *       made already (fetch the result).</li>
     *   <li>{@code hashMismatch} / {@code execError} - terminal failures needing a new
     *       request.</li>
     * </ul>
     * <p>
     * The script is re-hashed before the state changes. If its content changed since
     * submission the re-arm is refused: the reviewer is shown the snapshot of the
     * original submission, and silently refreshing that snapshot would move the ground
     * under the approval. A changed script means a new request - with the current
     * source visible.
     * </p>
     * @param id the request id
     * @param waitSeconds new approval window in seconds (null keeps the current one)
     * @param note short note why the request is re-armed (shown to the reviewer)
     * @return the entry, now {@code pending} again
     * @throws JsUserRuntimeException if the id is unknown, the status does not allow a
     *         re-arm, the renewal limit is reached or the script changed
     */
    public RequestEntry renewPending(String id, Integer waitSeconds, String note) {
        RequestEntry entry = get(id);
        int wait = clampSeconds(waitSeconds, entry.effectiveWaitSeconds, "waitSeconds");
        // Checked before anything changes: the reviewer must still be looking at the
        // very source that was submitted (see verifyScriptUnchanged).
        verifyScriptUnchanged(entry);

        String previous;
        int attempt;
        synchronized (entry.lock) {
            previous = entry.status;
            switch (previous) {
                case "pending", "expired" -> {
                    // allowed: keep waiting (pending) or start the window again (expired)
                }
                case "denied" -> throw new JsUserRuntimeException("python.renew: request " + id
                        + " was DENIED by the reviewer. A denial is a human decision and cannot be"
                        + " re-armed - address the reviewer's comment"
                        + (entry.comment.isEmpty() ? "" : " ('" + entry.comment + "')")
                        + " and submit a new request if the run is still needed.");
                case "approved", "executing" -> throw new JsUserRuntimeException("python.renew:"
                        + " request " + id + " is already " + previous
                        + "; the reviewer has decided. Use python.result('" + id + "').");
                default -> throw new JsUserRuntimeException("python.renew: request " + id
                        + " is terminal (status: " + previous + ") and cannot be re-armed."
                        + " Use python.result('" + id + "') for the details and submit a new"
                        + " request if the run is still needed.");
            }
            if (entry.renewCount >= MAX_RENEWALS) {
                throw new JsUserRuntimeException("python.renew: request " + id + " was already re-armed "
                        + entry.renewCount + " times (limit " + MAX_RENEWALS + "). Stop re-arming this"
                        + " one - either the reviewer is unavailable or the request needs a new look."
                        + " Inform the user, or submit a fresh request with an updated reason.");
            }

            attempt = entry.renewCount + 1;
            String now = Instant.now().toString();
            String noteValue = (note == null) ? "" : note.trim();
            if (noteValue.length() > MAX_REASON_LENGTH) {
                noteValue = noteValue.substring(0, MAX_REASON_LENGTH);
            }
            entry.setStatus("pending");
            entry.setDecidedAt("");
            entry.setComment("");
            // Nobody is bound to the old window anymore: when the reviewer approves, the
            // asynchronous execution path of decide() picks the request up. A blocking
            // caller that is still waiting is harmless - execute() lets the first caller
            // run the process and the others wait for the shared result.
            entry.claimed = false;
            entry.renewCount = attempt;
            entry.renewedAt = now;
            entry.renewNote = noteValue;
            // The reviewer sees that the model asked again, and why (the arm below re-arms the
            // countdown on the shared entry as well).
            if (entry.review != null) {
                entry.review.recordRenewal(attempt, noteValue);
            }
            armWindowLocked(entry, wait);
            entry.renewalLog = concatLog(entry.renewalLog, now + ": re-armed from '" + previous
                    + "' (attempt " + attempt + " of " + MAX_RENEWALS + "), new window " + wait
                    + " s" + (noteValue.isEmpty() ? "" : ", note: " + noteValue));
            entry.lock.notifyAll();
        }

        writeRequestFile(entry);
        writeDecisionFile(entry);
        LOG.info("Python execution request {} RE-ARMED (previously '{}', attempt {}/{} of the"
                + " limit, new window {} s): {}", id, previous, attempt, MAX_RENEWALS, wait,
                entry.renewNote.isEmpty() ? "(no note)" : entry.renewNote);
        return entry;
    }

    /**
     * Verifies that the script on disk is still the one the request was submitted for.
     * <p>
     * A re-arm must not change what the reviewer is looking at, so a changed (or
     * unreadable) script is refused instead of silently re-snapshotting the file -
     * that would let a model submit, wait for the expiry, edit the script and then
     * re-activate the request the reviewer had already seen.
     * </p>
     * @param entry the request entry
     * @throws JsUserRuntimeException if the script is gone or hashes differently
     */
    private static void verifyScriptUnchanged(RequestEntry entry) {
        String currentContent;
        try {
            currentContent = JsFileSystem.readFile(entry.request.scriptPath());
        } catch (RuntimeException e) {
            throw new JsUserRuntimeException("python.renew: the script '" + entry.request.scriptPath()
                    + "' of request " + entry.getId() + " cannot be read anymore: " + e.getMessage()
                    + " - submit a new request.", e);
        }
        String actualSha = sha256Hex(currentContent);
        if (!actualSha.equals(entry.request.scriptSha256())) {
            throw new JsUserRuntimeException("python.renew: the script '" + entry.request.scriptPath()
                    + "' changed since request " + entry.getId() + " was submitted (submitted "
                    + entry.request.scriptSha256() + ", on disk now " + actualSha
                    + "). Re-arming would show the reviewer the old snapshot - submit a new"
                    + " request so the current source is what gets approved.");
        }
    }

    /**
     * Appends a line to the renewal log (immutable copy, safe for concurrent readers).
     * @param log the current log
     * @param line the new entry
     * @return the replaced log
     */
    private static List<String> concatLog(List<String> log, String line) {
        List<String> updated = new ArrayList<>(log.size() + 1);
        updated.addAll(log);
        updated.add(line);
        return List.copyOf(updated);
    }

    /**
     * Opens (or reopens) the approval window of a request. Caller must hold
     * {@link RequestEntry#lock}.
     *
     * @param entry   the request entry
     * @param seconds length of the window in seconds
     */
    private static void armWindowLocked(RequestEntry entry, int seconds) {
        entry.effectiveWaitSeconds = seconds;
        entry.waitDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        entry.waitExpiresAtMillis = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
        // The review page counts down from the same window the reaper enforces; mirroring it here
        // (rather than at each of the call sites) means a re-arm cannot forget to reset it.
        if (entry.review != null) {
            entry.review.setExpiresAtMillis(entry.waitExpiresAtMillis);
        }
        ensureReaperScheduled();
    }

    /**
     * Schedules the periodic approval-window sweep exactly once.
     * <p>
     * Called whenever a window is armed, so a request can never be left with a deadline
     * that nobody enforces - and so this does not depend on static initialization order
     * (a singleton cannot schedule a reaper that is declared after it).
     * </p>
     */
    private static void ensureReaperScheduled() {
        if (reaperScheduled) {
            return;
        }
        synchronized (PythonExecReviewService.class) {
            if (!reaperScheduled) {
                WINDOW_REAPER.scheduleWithFixedDelay(getInstance()::reapExpiredWindows,
                        REAP_INTERVAL_SECONDS, REAP_INTERVAL_SECONDS, TimeUnit.SECONDS);
                reaperScheduled = true;
                LOG.info("Python execution approval-window reaper started (every {} s)",
                        REAP_INTERVAL_SECONDS);
            }
        }
    }

    /**
     * Closes the approval window of a request (decided or expired). Caller must hold
     * {@link RequestEntry#lock}.
     *
     * @param entry the request entry
     */
    private static void disarmWindowLocked(RequestEntry entry) {
        entry.waitDeadlineNanos = 0L;
        entry.waitExpiresAtMillis = 0L;
        if (entry.review != null) {
            entry.review.setExpiresAtMillis(0L);
        }
    }

    /**
     * Closes the window of a decided request so that no countdown keeps running.
     *
     * @param entry the request entry
     */
    private static void disarmWindow(RequestEntry entry) {
        synchronized (entry.lock) {
            disarmWindowLocked(entry);
        }
    }

    /**
     * Scheduled sweep: expires every still-pending request whose armed approval window
     * has run out.
     * <p>
     * Without this sweep the window would only be enforced by a blocked
     * {@link #execBlocking} call - so a re-armed request, or a {@code python.submit}
     * with an explicit {@code waitSeconds}, would stay {@code pending} forever while the
     * model is told how many seconds are "left". A request that nobody is blocking on
     * therefore expires here, under the same lock and with the same status a blocking
     * caller would have produced; whoever notices first wins, the outcome is identical.
     * Requests with no armed window (plain {@code submit}) are deliberately untouched.
     * </p>
     */
    private void reapExpiredWindows() {
        try {
            for (RequestEntry entry : requests.values()) {
                boolean reaped = false;
                synchronized (entry.lock) {
                    if ("pending".equals(entry.status)
                            && entry.waitDeadlineNanos > 0
                            && entry.waitDeadlineNanos - System.nanoTime() <= 0) {
                        entry.setStatus("expired");
                        entry.setComment("expired: no decision within " + entry.effectiveWaitSeconds
                                + " s" + (entry.renewCount > 0
                                        ? " (re-armed window, attempt " + entry.renewCount + ")" : ""));
                        entry.setDecidedAt(Instant.now().toString());
                        disarmWindowLocked(entry);
                        entry.lock.notifyAll();
                        reaped = true;
                    }
                }
                if (reaped) {
                    writeDecisionFile(entry);
                    LOG.info("Python execution request {} expired (approval window over, nobody decided)",
                            entry.getId());
                }
            }
        } catch (RuntimeException e) {
            // The sweep must never die: one bad entry may not disable expiry for all others.
            LOG.error("Reaping Python execution approval windows failed", e);
        }
    }

    /**
     * Remaining time of the approval window in seconds, rounded up.
     * @param entry the request entry
     * @return the remaining seconds, or 0 if no window is set or it has passed
     */
    public static long remainingWaitSeconds(RequestEntry entry) {
        long deadline = entry.waitDeadlineNanos;
        if (deadline <= 0) {
            return 0L;
        }
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return 0L;
        }
        return TimeUnit.NANOSECONDS.toSeconds(remainingNanos - 1) + 1;
    }

    // ========================================================================
    // Blocking execution (python.exec)
    // ========================================================================

    /**
     * Blocking variant: waits for the reviewer's decision and, on approval,
     * executes the request on the calling thread.
     * <p>
     * If no decision arrives within the configured {@code waitSeconds}, the request
     * is marked {@code expired} and an expired result is returned. On denial the
     * result carries the reviewer's comment.
     * </p>
     * <p>
     * The deadline is read from {@link RequestEntry#waitDeadlineNanos} in every loop
     * iteration, so a {@code python.renew} from another tool call extends this very
     * wait instead of being ignored until it expires.
     * </p>
     * @param entry the pending request entry
     * @return the terminal result (never null)
     */
    public PythonExecResult execBlocking(RequestEntry entry) {
        entry.claimed = true;
        synchronized (entry.lock) {
            armWindowLocked(entry, entry.effectiveWaitSeconds);
            long remaining;
            while ("pending".equals(entry.status)
                    && (remaining = entry.waitDeadlineNanos - System.nanoTime()) > 0) {
                try {
                    entry.lock.wait(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(500)) / 1_000_000
                            + 1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if ("pending".equals(entry.status)) {
                // No decision in time: this call can no longer deliver the result.
                // A concurrent renew cannot slip in here - the lock is held throughout.
                entry.setStatus("expired");
                entry.setComment("expired: no decision within " + entry.effectiveWaitSeconds + " s");
                entry.setDecidedAt(Instant.now().toString());
                disarmWindowLocked(entry);
                entry.lock.notifyAll();
            }
        }
        String status = entry.status;
        if (!"approved".equals(status) && !"executing".equals(status)) {
            if ("expired".equals(entry.status) && entry.result == null) {
                writeDecisionFile(entry);
            }
            return terminalResultWithoutRun(entry);
        }
        return execute(entry);
    }

    /**
     * Builds the terminal result for a request that was never executed
     * (denied / expired).
     * @param entry the request entry
     * @return the result
     */
    private PythonExecResult terminalResultWithoutRun(RequestEntry entry) {
        return new PythonExecResult(entry.request.id(), entry.status, null, "", "",
                false, false, 0L, 0L, 0L, 0L, false, null, entry.request.scriptSha256(),
                entry.comment, 0, JsFileSystem.toRelative(entry.runDir), false);
    }

    // ========================================================================
    // Execution
    // ========================================================================

    /**
     * Executes an approved request (exactly once).
     * <p>
     * The first caller transitions the request from {@code approved} to
     * {@code executing} and runs the process; concurrent callers (e.g. the async
     * executor racing a blocking caller) wait for the shared result.
     * </p>
     * @param entry the request entry (must be approved)
     * @return the terminal result, or null if the entry is not approved
     */
    public PythonExecResult execute(RequestEntry entry) {
        boolean runIt = false;
        synchronized (entry.lock) {
            while (true) {
                if (entry.result != null) {
                    return entry.result;
                }
                if ("approved".equals(entry.status)) {
                    entry.setStatus("executing");
                    runIt = true;
                    break;
                }
                if ("executing".equals(entry.status)) {
                    // Another thread is running the process; wait for its result.
                    try {
                        entry.lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    continue;
                }
                return null;
            }
        }
        PythonExecResult result;
        try {
            result = doExecute(entry);
        } catch (RuntimeException e) {
            // doExecute is designed not to throw, but a crash here must never leave
            // waiting callers (blocking exec / python.result) without a terminal result.
            LOG.error("Python execution request {} failed unexpectedly", entry.request.id(), e);
            result = new PythonExecResult(entry.request.id(), "execError", null, "", "",
                    false, false, 0L, 0L, 0L, 0L, false, null, entry.request.scriptSha256(),
                    "unexpected error: " + e.getMessage(),
                    0, JsFileSystem.toRelative(entry.runDir), false);
        }
        synchronized (entry.lock) {
            entry.result = result;
            entry.lock.notifyAll();
        }
        if (runIt) {
            LOG.info("Python execution request {} finished: exitCode={}, ok={}",
                    entry.request.id(), result.exitCode(), result.ok());
        }
        return result;
    }

    /**
     * Waits until the request has a terminal result.
     * @param entry the request entry
     * @param waitSeconds maximum time to wait
     * @return true if a terminal result is available
     */
    public boolean awaitCompletion(RequestEntry entry, long waitSeconds) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds);
        synchronized (entry.lock) {
            long remaining;
            while (entry.result == null
                    && (remaining = deadlineNanos - System.nanoTime()) > 0) {
                try {
                    entry.lock.wait(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(500)) / 1_000_000 + 1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return entry.result != null;
                }
            }
            return entry.result != null;
        }
    }

    /**
     * Performs the actual execution: hash verification, process start (no shell),
     * output capture with size limits, timeout handling and expectation checks.
     * Never throws - every failure becomes a terminal result.
     * @param entry the request entry (status: executing)
     * @return the terminal result
     */
    private PythonExecResult doExecute(RequestEntry entry) {
        PythonExecRequest request = entry.request;
        long startNanos = System.nanoTime();

        // --- Hash verification: the approval binds to the content, not the path. ---
        String currentContent;
        try {
            currentContent = JsFileSystem.readFile(request.scriptPath());
        } catch (RuntimeException e) {
            return finish(entry, "execError", null, StreamOutput.EMPTY, StreamOutput.EMPTY, false, null,
                    "cannot re-read script '" + request.scriptPath() + "': " + e.getMessage(), startNanos);
        }
        String actualSha = sha256Hex(currentContent);
        if (!actualSha.equals(request.scriptSha256())) {
            LOG.warn("Python execution request {}: sha256 mismatch (approved {}, now {}) - approval void",
                    request.id(), request.scriptSha256(), actualSha);
            return finish(entry, "hashMismatch", null, StreamOutput.EMPTY, StreamOutput.EMPTY,
                    false, null,
                    "sha256 mismatch: approved " + request.scriptSha256() + ", but the file now hashes to "
                            + actualSha + ". The approval is void - submit a new request.", startNanos);
        }

        // --- Interpreter and paths. ---
        Path python = JsFileSystem.findOnPath("python3");
        if (python == null) {
            return finish(entry, "execError", null, StreamOutput.EMPTY, StreamOutput.EMPTY, false, null,
                    "Python interpreter 'python3' was not found on PATH.", startNanos);
        }
        Path scriptAbs;
        Path cwdAbs;
        try {
            scriptAbs = JsFileSystem.resolveSafePath(request.scriptPath());
            cwdAbs = JsFileSystem.resolveSafePath(request.cwd());
        } catch (RuntimeException e) {
            return finish(entry, "execError", null, StreamOutput.EMPTY, StreamOutput.EMPTY, false, null,
                    "path validation failed: " + e.getMessage(), startNanos);
        }
        // The process writes on operating-system level (results, __pycache__, temp files), which no
        // tool-side check can intercept - the one writable thing that can be judged is the declared
        // working directory, so a read-only root refuses the run here (docs/filesystem.md §7.2).
        try {
            WorkProject.assertWritable(cwdAbs, "python.exec");
        } catch (WorkProject.ReadOnlyAccessException e) {
            return finish(entry, "execError", null, StreamOutput.EMPTY, StreamOutput.EMPTY, false, null,
                    e.getMessage(), startNanos);
        }

        // --- Process: explicit argument list, no shell. ---
        List<String> command = new ArrayList<>();
        command.add(python.toString());
        command.add(scriptAbs.toAbsolutePath().toString());
        command.addAll(request.argv());
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwdAbs.toAbsolutePath().toFile());
        pb.redirectErrorStream(false);
        LOG.info("Python execution request {}: starting process (cwd {}, timeout {} s)",
                request.id(), request.cwd(), request.timeoutSeconds());

        // --- Complete logs on disk, bounded preview in memory. ---
        // stdout.txt and stderr.txt receive every byte the process produces - they are
        // the record of the run and may be arbitrarily large. The tee additionally
        // remembers the first and the last bytes for the review UI and for the LLM.
        Path stdoutFile = entry.runDir.resolve(STDOUT_FILE);
        Path stderrFile = entry.runDir.resolve(STDERR_FILE);
        String runDirDisplay = JsFileSystem.toRelative(entry.runDir);
        StreamTee outTee = StreamTee.open(stdoutFile, runDirDisplay + "/" + STDOUT_FILE);
        StreamTee errTee = StreamTee.open(stderrFile, runDirDisplay + "/" + STDERR_FILE);

        boolean timedOut = false;
        int exitCode;
        try {
            Process process;
            try {
                process = pb.start();
            } catch (IOException e) {
                LOG.error("Python execution request {}: failed to start the process", request.id(), e);
                return finish(entry, "execError", null, outTee.summary(), errTee.summary(),
                        false, null, "failed to start the process: " + e.getMessage(), startNanos);
            }

            // Both streams are read concurrently (avoids pipe deadlocks).
            Thread outThread = new Thread(() -> streamCopy(process.getInputStream(), outTee),
                    "python-exec-out-" + request.id());
            Thread errThread = new Thread(() -> streamCopy(process.getErrorStream(), errTee),
                    "python-exec-err-" + request.id());
            outThread.setDaemon(true);
            errThread.setDaemon(true);
            outThread.start();
            errThread.start();

            try {
                if (!process.waitFor(request.timeoutSeconds(), TimeUnit.SECONDS)) {
                    timedOut = true;
                    process.destroyForcibly();
                    process.waitFor(KILL_GRACE_SECONDS, TimeUnit.SECONDS);
                    LOG.warn("Python execution request {}: process killed after {} s timeout",
                            request.id(), request.timeoutSeconds());
                }
                exitCode = process.isAlive() ? -1 : process.exitValue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                return finish(entry, "execError", null, outTee.summary(), errTee.summary(),
                        true, null, "interrupted while waiting for the process", startNanos);
            }
            try {
                outThread.join(TimeUnit.SECONDS.toMillis(KILL_GRACE_SECONDS));
                errThread.join(TimeUnit.SECONDS.toMillis(KILL_GRACE_SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } finally {
            // Also closes the log files on the early returns above.
            outTee.closeQuietly();
            errTee.closeQuietly();
        }

        StreamOutput stdout = outTee.summary();
        StreamOutput stderr = errTee.summary();

        // --- Expectation checks against the COMPLETE logs, never against the preview. ---
        List<PythonExecResult.ExpectResult> expectResults = evaluateExpectations(
                request.expect(), exitCode, stdoutFile, stderrFile, stdout, stderr);

        return finish(entry, "executed", exitCode, stdout, stderr,
                timedOut, expectResults, null, startNanos);
    }

    /**
     * Builds the final result, persists the run artifacts and sets the entry status.
     * @param entry the request entry
     * @param status terminal status
     * @param exitCode process exit code (may be null)
     * @param stdout stdout preview plus the counters of the complete output
     * @param stderr stderr preview plus the counters of the complete output
     * @param timedOut process timed out
     * @param expectResults expectation outcomes (null if not executed)
     * @param comment error/comment detail (may be null)
     * @param startNanos start time for the duration calculation
     * @return the terminal result
     */
    private PythonExecResult finish(RequestEntry entry, String status, Integer exitCode,
            StreamOutput stdout, StreamOutput stderr,
            boolean timedOut, List<PythonExecResult.ExpectResult> expectResults,
            String comment, long startNanos) {

        StreamOutput out = (stdout == null) ? StreamOutput.EMPTY : stdout;
        StreamOutput err = (stderr == null) ? StreamOutput.EMPTY : stderr;
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        boolean ok = "executed".equals(status)
                && exitCode != null && exitCode == 0
                && !timedOut
                && expectResults != null && expectResults.stream().allMatch(PythonExecResult.ExpectResult::met);
        PythonExecResult result = new PythonExecResult(entry.request.id(), status, exitCode,
                out.preview(), err.preview(), out.truncated(), err.truncated(),
                out.bytes(), err.bytes(), out.lines(), err.lines(),
                timedOut, expectResults,
                entry.request.scriptSha256(), (comment == null) ? entry.comment : comment,
                durationMs, JsFileSystem.toRelative(entry.runDir), ok);
        entry.setStatus(status);
        if (entry.review != null) {
            // The review page shows the same run the artifacts describe; the response is the
            // Python result translated for the page, never a second execution record.
            entry.review.setResponseIfAbsent(PythonReviewAttributes.toResponse(result));
        }
        if (comment != null && !comment.isEmpty()) {
            entry.setComment(comment);
        }
        writeRunArtifacts(entry, result);
        return result;
    }

    // ========================================================================
    // Expectation checks
    // ========================================================================

    /**
     * Evaluates the declared expectations against the run outcome.
     * <p>
     * Supported forms (one per line, evaluated case-sensitively):
     * </p>
     * <ul>
     *   <li>{@code exit 0}, {@code exit 2}, ... - exact exit code</li>
     *   <li>{@code kein <text>} / {@code keine Zeile <text>} - text must NOT appear
     *       in stdout or stderr (quotes around the text are stripped)</li>
     *   <li>{@code /regex/} - regular expression found in stdout</li>
     *   <li>anything else - literal substring of stdout or stderr</li>
     * </ul>
     * <p>
     * Textual expectations are searched in the <b>complete</b> log files, not in the
     * bounded preview: a 30 MB log must never turn a {@code kein ...} expectation
     * green just because the offending line happened to be cut away. Only a regular
     * expression over a log larger than {@link #maxRegexScanBytes} cannot be decided;
     * that is reported as <em>not met</em> with a "NOT PROVABLE" detail instead of
     * silently passing, so green stays an artifact and not a claim.
     * </p>
     * @param expectations the declared expectations
     * @param exitCode the process exit code
     * @param stdoutFile complete stdout log (null or missing falls back to the preview)
     * @param stderrFile complete stderr log (null or missing falls back to the preview)
     * @param stdout stdout preview with the counters of the complete output
     * @param stderr stderr preview with the counters of the complete output
     * @return one result per expectation
     */
    static List<PythonExecResult.ExpectResult> evaluateExpectations(List<String> expectations,
            int exitCode, Path stdoutFile, Path stderrFile,
            StreamOutput stdout, StreamOutput stderr) {

        StreamOutput out = (stdout == null) ? StreamOutput.EMPTY : stdout;
        StreamOutput err = (stderr == null) ? StreamOutput.EMPTY : stderr;
        List<PythonExecResult.ExpectResult> results = new ArrayList<>();
        for (String raw : expectations) {
            String e = raw.trim();
            var exitMatcher = EXIT_PATTERN.matcher(e);
            if (exitMatcher.matches()) {
                int expected = Integer.parseInt(exitMatcher.group(1));
                results.add(new PythonExecResult.ExpectResult(e, exitCode == expected,
                        "exit code was " + exitCode));
                continue;
            }
            String negated = null;
            if (e.startsWith("keine Zeile ")) {
                negated = stripQuotes(e.substring("keine Zeile ".length()).trim());
            } else if (e.startsWith("kein ")) {
                negated = stripQuotes(e.substring("kein ".length()).trim());
            }
            if (negated != null && !negated.isEmpty()) {
                ScanResult scan = scanLiteral(negated, stdoutFile, stderrFile, out, err);
                if (scan.found()) {
                    results.add(new PythonExecResult.ExpectResult(e, false,
                            "text IS present in output" + scan.scope()));
                } else if (!scan.provable()) {
                    results.add(new PythonExecResult.ExpectResult(e, false,
                            "NOT PROVABLE: the complete output could not be scanned"
                                    + scan.scope() + " - check the log files in the run directory"));
                } else {
                    results.add(new PythonExecResult.ExpectResult(e, true,
                            "text not present in the complete output" + scan.scope()));
                }
                continue;
            }
            if (e.length() > 2 && e.startsWith("/") && e.endsWith("/")) {
                results.add(evaluateRegexExpectation(e, stdoutFile, out));
                continue;
            }
            ScanResult literalScan = scanLiteral(e, stdoutFile, stderrFile, out, err);
            results.add(new PythonExecResult.ExpectResult(e, literalScan.found(),
                    (literalScan.found() ? "text found in output" : "text not found in output")
                            + literalScan.scope()));
        }
        return results;
    }

    /**
     * Outcome of a literal search in the run logs.
     *
     * @param found true if the text appears in stdout or stderr
     * @param provable true if the search covered the complete output
     * @param scope short human-readable note about what was scanned
     */
    record ScanResult(boolean found, boolean provable, String scope) {
    }

    /**
     * Searches a literal in the complete logs, falling back to the in-memory preview
     * when no log file is available.
     *
     * @param needle the text to look for
     * @param stdoutFile complete stdout log (may be null)
     * @param stderrFile complete stderr log (may be null)
     * @param stdout stdout preview with counters
     * @param stderr stderr preview with counters
     * @return the scan result
     */
    private static ScanResult scanLiteral(String needle, Path stdoutFile, Path stderrFile,
            StreamOutput stdout, StreamOutput stderr) {
        byte[] needleBytes = needle.getBytes(StandardCharsets.UTF_8);
        try {
            boolean scannedAny = false;
            boolean found = false;
            long scannedBytes = 0L;
            if (isReadable(stdoutFile)) {
                scannedAny = true;
                found = containsBytes(stdoutFile, needleBytes);
                scannedBytes += sizeOf(stdoutFile);
            }
            if (!found && isReadable(stderrFile)) {
                scannedAny = true;
                found = containsBytes(stderrFile, needleBytes);
                scannedBytes += sizeOf(stderrFile);
            }
            if (scannedAny) {
                return new ScanResult(found, true, " (" + scannedBytes + " bytes scanned)");
            }
            boolean inPreview = (stdout.preview() + "\n" + stderr.preview()).contains(needle);
            boolean provable = !stdout.truncated() && !stderr.truncated();
            return new ScanResult(inPreview, provable, " (preview only, "
                    + (stdout.bytes() + stderr.bytes()) + " bytes produced)");
        } catch (IOException e) {
            boolean inPreview = (stdout.preview() + "\n" + stderr.preview()).contains(needle);
            return new ScanResult(inPreview, false, " (log scan failed: " + e.getMessage() + ")");
        }
    }

    /**
     * Matches a {@code /regex/} expectation. Logs up to {@link #maxRegexScanBytes} are
     * matched exactly against the whole file; for larger logs the preview is matched
     * and a non-match is reported as not provable (never as fulfilled).
     *
     * @param e the expectation ({@code /regex/})
     * @param stdoutFile complete stdout log (may be null)
     * @param stdout stdout preview with counters
     * @return the expectation result
     */
    private static PythonExecResult.ExpectResult evaluateRegexExpectation(String e,
            Path stdoutFile, StreamOutput stdout) {
        String regex = e.substring(1, e.length() - 1);
        Pattern pattern;
        try {
            pattern = Pattern.compile(regex);
        } catch (RuntimeException ex) {
            return new PythonExecResult.ExpectResult(e, false, "invalid regex: " + ex.getMessage());
        }
        try {
            if (isReadable(stdoutFile) && sizeOf(stdoutFile) <= maxRegexScanBytes) {
                boolean found = pattern.matcher(
                        Files.readString(stdoutFile, StandardCharsets.UTF_8)).find();
                return new PythonExecResult.ExpectResult(e, found,
                        found ? "regex matched stdout"
                                : "regex did not match stdout (the complete log was scanned)");
            }
        } catch (IOException ex) {
            LOG.debug("Cannot read the stdout log for a regex expectation: {}", ex.getMessage());
        }
        if (pattern.matcher(stdout.preview()).find()) {
            return new PythonExecResult.ExpectResult(e, true, "regex matched the preview (the whole"
                    + " stdout has " + stdout.bytes() + " bytes)");
        }
        return new PythonExecResult.ExpectResult(e, false,
                "NOT PROVABLE: stdout has " + stdout.bytes() + " bytes but the regex was only"
                        + " checked against the preview - check stdout.txt in the run directory");
    }

    /**
     * Tells whether a file exists and can be read.
     * @param path the path (may be null)
     * @return true if the file can be scanned
     */
    private static boolean isReadable(Path path) {
        return path != null && Files.isRegularFile(path) && Files.isReadable(path);
    }

    /**
     * File size, 0 when it cannot be determined.
     * @param path the path
     * @return the size in bytes
     */
    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * Searches a needle in a file without loading it into memory.
     * <p>
     * The file is read in chunks and consecutive chunks overlap by
     * {@code needle.length - 1} bytes, so a match straddling a chunk boundary is found.
     * UTF-8 is self-synchronising, which makes searching the encoded needle in the
     * undecoded bytes exact.
     * </p>
     * @param file the file to scan
     * @param needle the bytes to look for
     * @return true if the needle occurs in the file
     * @throws IOException if the file cannot be read
     */
    static boolean containsBytes(Path file, byte[] needle) throws IOException {
        if (needle.length == 0) {
            return true;
        }
        final int chunkSize = 1 << 20;
        byte[] buffer = new byte[chunkSize + needle.length - 1];
        int carry = 0;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file), chunkSize)) {
            int read;
            while ((read = in.read(buffer, carry, chunkSize)) > 0) {
                int length = carry + read;
                if (indexOf(buffer, length, needle) >= 0) {
                    return true;
                }
                int newCarry = Math.min(needle.length - 1, length);
                if (newCarry > 0) {
                    System.arraycopy(buffer, length - newCarry, buffer, 0, newCarry);
                }
                carry = newCarry;
            }
        }
        return false;
    }

    /**
     * Naive byte search (needles are short; the first byte filters most positions).
     * @param buffer the data
     * @param length number of valid bytes at the start of the buffer
     * @param needle the bytes to look for
     * @return the index of the first match, or -1
     */
    private static int indexOf(byte[] buffer, int length, byte[] needle) {
        byte first = needle[0];
        int limit = length - needle.length;
        for (int i = 0; i <= limit; i++) {
            if (buffer[i] != first) {
                continue;
            }
            int j = 1;
            while (j < needle.length && buffer[i + j] == needle[j]) {
                j++;
            }
            if (j == needle.length) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Strips symmetric surrounding quotes from a string.
     * @param s the string (may be null)
     * @return the string without surrounding quotes
     */
    private static String stripQuotes(String s) {
        if (s != null && s.length() >= 2
                && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    // ========================================================================
    // Output capture
    // ========================================================================

    /**
     * Bounded in-memory view of one process stream, plus the counters that describe
     * the complete output.
     *
     * @param preview the first and last bytes of the stream, with an omission marker
     * @param truncated true when the preview is smaller than the complete output
     * @param bytes total number of bytes the process wrote to this stream
     * @param lines total number of lines (LF bytes) the process wrote to this stream
     */
    public record StreamOutput(String preview, boolean truncated, long bytes, long lines) {

        /** Nothing was produced for this stream. */
        public static final StreamOutput EMPTY = new StreamOutput("", false, 0L, 0L);
    }

    /**
     * Tee for one process stream: writes <em>every</em> byte to a log file and keeps a
     * bounded preview (the first {@link #PREVIEW_HEAD_BYTES} and the last
     * {@link #PREVIEW_TAIL_BYTES} bytes) in memory.
     * <p>
     * The file is the record of the run and is not limited - a 30 MB log stays a 30 MB
     * log - while memory, the review UI and the LLM only ever see the preview. Methods
     * are synchronized because stdout/stderr are copied by their own threads while the
     * waiting thread may ask for a summary.
     * </p>
     */
    static final class StreamTee {

        private final Object sync = new Object();

        /** Log file target; null after a failure (memory-only from then on). */
        private OutputStream file;

        /** Project-relative log path, used in the omission marker. */
        private final String displayPath;

        /** First MAX_CAPTURE_BYTES bytes; holds the whole output while it is small. */
        private final ByteArrayOutputStream head = new ByteArrayOutputStream();

        /** Ring buffer over the last {@link #PREVIEW_TAIL_BYTES} bytes. */
        private final byte[] tailRing = new byte[PREVIEW_TAIL_BYTES];
        private int tailLen;
        private int tailPos;

        private long bytes;
        private long lines;

        private StreamTee(OutputStream file, String displayPath) {
            this.file = file;
            this.displayPath = displayPath;
        }

        /**
         * Opens (or truncates) the log file. A failure is not fatal: the tee keeps
         * working in memory only and says so in the server log.
         * @param target the log file
         * @param displayPath project-relative path used in messages
         * @return the tee (never null)
         */
        static StreamTee open(Path target, String displayPath) {
            try {
                OutputStream out = new BufferedOutputStream(Files.newOutputStream(target,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE), 1 << 16);
                return new StreamTee(out, displayPath);
            } catch (IOException e) {
                LOG.warn("Cannot write the Python output log '{}' - only an in-memory preview"
                        + " will be available: {}", displayPath, e.getMessage());
                return new StreamTee(null, displayPath);
            }
        }

        /**
         * Records a block of bytes: forwards it to the log file and updates the preview.
         * @param data the bytes read
         * @param off start offset in {@code data}
         * @param length number of valid bytes
         */
        void write(byte[] data, int off, int length) {
            if (length <= 0) {
                return;
            }
            synchronized (sync) {
                bytes += length;
                for (int i = off; i < off + length; i++) {
                    if (data[i] == '\n') {
                        lines++;
                    }
                }
                if (file != null) {
                    try {
                        file.write(data, off, length);
                    } catch (IOException e) {
                        LOG.warn("Stopped writing the output log '{}': {}", displayPath, e.getMessage());
                        file = null;
                    }
                }
                int headRoom = MAX_CAPTURE_BYTES - head.size();
                if (headRoom > 0) {
                    head.write(data, off, Math.min(length, headRoom));
                }
                acceptTail(data, off, length);
            }
        }

        /** Copies the bytes into the tail ring, keeping only the newest ones. */
        private void acceptTail(byte[] data, int off, int length) {
            int done = 0;
            while (done < length) {
                int space = tailRing.length - tailPos;
                int n = Math.min(space, length - done);
                System.arraycopy(data, off + done, tailRing, tailPos, n);
                tailPos = (tailPos + n) % tailRing.length;
                tailLen = Math.min(tailRing.length, tailLen + n);
                done += n;
            }
        }

        /** The content of the tail ring, oldest byte first. */
        private String tailString() {
            if (tailLen < tailRing.length) {
                return new String(tailRing, 0, tailLen, StandardCharsets.UTF_8);
            }
            byte[] ordered = new byte[tailRing.length];
            System.arraycopy(tailRing, tailPos, ordered, 0, tailRing.length - tailPos);
            System.arraycopy(tailRing, 0, ordered, tailRing.length - tailPos, tailPos);
            return new String(ordered, 0, ordered.length, StandardCharsets.UTF_8);
        }

        /**
         * Flushes and closes the log file, logging failures instead of throwing.
         */
        void closeQuietly() {
            synchronized (sync) {
                if (file == null) {
                    return;
                }
                try {
                    file.flush();
                    file.close();
                } catch (IOException e) {
                    LOG.warn("Failed to close the output log '{}': {}", displayPath, e.getMessage());
                } finally {
                    file = null;
                }
            }
        }

        /**
         * Builds the preview plus the counters of everything that was written.
         * @return the summary of this stream
         */
        StreamOutput summary() {
            synchronized (sync) {
                if (bytes <= MAX_CAPTURE_BYTES) {
                    // Everything fits: here the preview IS the complete output.
                    return new StreamOutput(head.toString(StandardCharsets.UTF_8), false, bytes, lines);
                }
                // Shown are PREVIEW_HEAD_BYTES from the beginning and PREVIEW_TAIL_BYTES from
                // the end. Taking more of the head would duplicate bytes that the tail already
                // contains and would make the omission counter wrong.
                int headBytes = Math.min(head.size(), PREVIEW_HEAD_BYTES);
                int tailContent = Math.min(tailLen, PREVIEW_TAIL_BYTES);
                long omitted = bytes - headBytes - tailContent;
                String headText = trimIncompleteTail(
                        new String(head.toByteArray(), 0, headBytes, StandardCharsets.UTF_8));
                String text = headText
                        + "\n... " + omitted + " bytes omitted, complete output: "
                        + displayPath + " ...\n"
                        + skipIncompleteHead(tailString());
                return new StreamOutput(text, true, bytes, lines);
            }
        }

        /** Drops replacement characters left by a cut multi-byte sequence. */
        private static String trimIncompleteTail(String s) {
            int end = s.length();
            while (end > 0 && s.charAt(end - 1) == '\uFFFD') {
                end--;
            }
            return s.substring(0, end);
        }

        /** Drops replacement characters left by a cut multi-byte sequence. */
        private static String skipIncompleteHead(String s) {
            int start = 0;
            while (start < s.length() && s.charAt(start) == '\uFFFD') {
                start++;
            }
            return s.substring(start);
        }
    }

    /**
     * Copies a process stream into a tee until end of file.
     * @param in the process stream
     * @param tee the tee receiving the bytes
     */
    private static void streamCopy(InputStream in, StreamTee tee) {
        byte[] chunk = new byte[8192];
        try {
            int n;
            while ((n = in.read(chunk)) >= 0) {
                if (n > 0) {
                    tee.write(chunk, 0, n);
                }
            }
        } catch (IOException e) {
            LOG.debug("Failed to read a Python process stream: {}", e.getMessage());
        }
    }

    // ========================================================================
    // Persistence (run artifacts)
    // ========================================================================

    /**
     * Creates (and returns) the run directory {@code runs/python-exec/<id>}.
     * @param id the request id
     * @return the absolute run directory
     */
    private static Path createRunDir(String id) {
        Path base = JsFileSystem.resolveSafePath(RUNS_DIR);
        Path dir = base.resolve(id);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new JsUserRuntimeException("Failed to create run directory '"
                    + RUNS_DIR + "/" + id + "': " + e.getMessage(), e);
        }
        return dir;
    }

    /**
     * Writes {@code request.yaml} (the approved tuple, human-readable).
     * @param entry the request entry
     */
    private void writeRequestFile(RequestEntry entry) {
        PythonExecRequest r = entry.request;
        StringBuilder sb = new StringBuilder();
        sb.append("# Python execution request (four-eyes approval)\n");
        sb.append("id: ").append(r.id()).append('\n');
        sb.append("submitted_at: ").append(r.submittedAt()).append('\n');
        sb.append("status: ").append(entry.status).append('\n');
        sb.append("script: ").append(quoteYaml(r.scriptPath())).append('\n');
        sb.append("script_sha256: ").append(r.scriptSha256()).append('\n');
        sb.append("cwd: ").append(quoteYaml(r.cwd())).append('\n');
        sb.append("timeout_seconds: ").append(r.timeoutSeconds()).append('\n');
        sb.append("wait_seconds: ").append(r.waitSeconds()).append('\n');
        if (!r.reason().isEmpty()) {
            sb.append("reason: ").append(quoteYaml(r.reason())).append('\n');
        }
        appendYamlList(sb, "argv", r.argv());
        appendYamlList(sb, "write_targets", r.writeTargets());
        appendYamlList(sb, "expect", r.expect());
        if (entry.effectiveWaitSeconds != r.waitSeconds()) {
            sb.append("wait_seconds_effective: ").append(entry.effectiveWaitSeconds).append('\n');
        }
        if (entry.renewCount > 0) {
            // A re-arm is part of the story of this request: who woke it up again, how
            // often and with which window - visible in the same file as the request.
            sb.append("renew_count: ").append(entry.renewCount).append('\n');
            sb.append("renew_limit: ").append(MAX_RENEWALS).append('\n');
            appendYamlList(sb, "renewals", entry.renewalLog);
        }
        writeFileQuietly(entry.runDir.resolve("request.yaml"), sb.toString());
    }

    /**
     * Writes {@code script.snapshot} (the exact source the reviewer sees).
     * @param entry the request entry
     */
    private void writeSnapshotFile(RequestEntry entry) {
        writeFileQuietly(entry.runDir.resolve("script.snapshot"), entry.snapshot);
    }

    /**
     * Writes {@code decision.txt} after a decision (approve/deny/expire).
     * @param entry the request entry
     */
    private void writeDecisionFile(RequestEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append("status: ").append(entry.status).append('\n');
        sb.append("decided_at: ").append(entry.decidedAt).append('\n');
        sb.append("comment: ").append(entry.comment.replace("\n", " ")).append('\n');
        if (entry.renewCount > 0) {
            sb.append("renew_count: ").append(entry.renewCount).append('\n');
            sb.append("renewed_at: ").append(entry.renewedAt).append('\n');
            sb.append("renew_note: ").append(entry.renewNote.replace("\n", " ")).append('\n');
            for (String line : entry.renewalLog) {
                sb.append("renewal: ").append(line.replace("\n", " ")).append('\n');
            }
        }
        writeFileQuietly(entry.runDir.resolve("decision.txt"), sb.toString());
    }

    /**
     * Writes {@code stdout.txt}, {@code stderr.txt} and {@code result.yaml} after a run.
     * @param entry the request entry
     * @param result the terminal result
     */
    private void writeRunArtifacts(RequestEntry entry, PythonExecResult result) {
        // stdout.txt / stderr.txt already received every byte while the process was
        // running (see StreamTee). They are only written from the preview when the log
        // file could not be created - the complete output is never overwritten here.
        writeIfMissing(entry.runDir.resolve(STDOUT_FILE), result.stdout());
        writeIfMissing(entry.runDir.resolve(STDERR_FILE), result.stderr());
        StringBuilder sb = new StringBuilder();
        sb.append("# Python execution result\n");
        sb.append("id: ").append(result.requestId()).append('\n');
        sb.append("status: ").append(result.status()).append('\n');
        sb.append("ok: ").append(result.ok()).append('\n');
        if (result.exitCode() != null) {
            sb.append("exit_code: ").append(result.exitCode()).append('\n');
        }
        sb.append("timed_out: ").append(result.timedOut()).append('\n');
        sb.append("duration_ms: ").append(result.durationMs()).append('\n');
        sb.append("sha256: ").append(result.sha256()).append('\n');
        sb.append("stdout_log: ").append(result.runDir()).append('/').append(STDOUT_FILE).append('\n');
        sb.append("stderr_log: ").append(result.runDir()).append('/').append(STDERR_FILE).append('\n');
        sb.append("stdout_bytes: ").append(result.stdoutBytes()).append('\n');
        sb.append("stdout_lines: ").append(result.stdoutLines()).append('\n');
        sb.append("stdout_preview_truncated: ").append(result.stdoutTruncated()).append('\n');
        sb.append("stderr_bytes: ").append(result.stderrBytes()).append('\n');
        sb.append("stderr_lines: ").append(result.stderrLines()).append('\n');
        sb.append("stderr_preview_truncated: ").append(result.stderrTruncated()).append('\n');
        if (result.comment() != null && !result.comment().isEmpty()) {
            sb.append("comment: ").append(result.comment().replace("\n", " ")).append('\n');
        }
        if (result.expectResults() != null) {
            sb.append("expect_results:\n");
            for (PythonExecResult.ExpectResult e : result.expectResults()) {
                sb.append("  - expectation: ").append(quoteYaml(e.expectation())).append('\n');
                sb.append("    met: ").append(e.met()).append('\n');
                sb.append("    detail: ").append(quoteYaml(e.detail())).append('\n');
            }
        }
        writeFileQuietly(entry.runDir.resolve("result.yaml"), sb.toString());
    }

    /**
     * Writes a file only when it does not exist yet. Used for the output logs, which
     * are normally streamed while the process runs; the preview is a fallback for the
     * case where the log file could not be created at all.
     * @param path the target file
     * @param content the fallback content
     */
    private static void writeIfMissing(Path path, String content) {
        if (Files.exists(path)) {
            return;
        }
        writeFileQuietly(path, content != null ? content : "");
    }

    /**
     * Writes a text file (UTF-8), logging failures instead of throwing.
     * @param path the target file
     * @param content the content
     */
    private static void writeFileQuietly(Path path, String content) {
        try {
            Files.writeString(path, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.error("Failed to write run artifact {}: {}", path, e.getMessage());
        }
    }

    /**
     * Appends a YAML string list (only if non-empty).
     * @param sb target buffer
     * @param key the list key
     * @param values the values
     */
    private static void appendYamlList(StringBuilder sb, String key, List<String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        sb.append(key).append(":\n");
        for (String v : values) {
            sb.append("  - ").append(quoteYaml(v)).append('\n');
        }
    }

    /**
     * Quotes a value for the (simplified) YAML files: single-quoted with doubled quotes.
     * @param value the value (may be null)
     * @return the quoted value or "-" for null
     */
    private static String quoteYaml(String value) {
        if (value == null) {
            return "-";
        }
        return "'" + value.replace("'", "''").replace("\n", "\\n") + "'";
    }

    // ========================================================================
    // Validation helpers
    // ========================================================================

    /**
     * Normalizes and validates a list of strings from the request.
     * @param name the parameter name (for error messages)
     * @param values the raw values (may be null)
     * @param enforceLengthLimit true to enforce the per-item length limit (expectations)
     * @return the normalized list (never null)
     * @throws JsUserRuntimeException if an element is not a usable string or a limit is exceeded
     */
    private static List<String> normalizeStringList(String name, List<String> values, boolean enforceLengthLimit) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        if (values.size() > MAX_ARGV) {
            throw new JsUserRuntimeException("python.exec/submit: '" + name + "' accepts at most "
                    + MAX_ARGV + " items, got " + values.size() + ".");
        }
        List<String> result = new ArrayList<>(values.size());
        for (String v : values) {
            if (v == null) {
                throw new JsUserRuntimeException("python.exec/submit: '" + name + "' must not contain null items.");
            }
            String s = v;
            if (enforceLengthLimit && s.length() > MAX_EXPECT_LENGTH) {
                throw new JsUserRuntimeException("python.exec/submit: '" + name + "' items are limited to "
                        + MAX_EXPECT_LENGTH + " characters.");
            }
            if (s.length() > MAX_ARG_LENGTH) {
                throw new JsUserRuntimeException("python.exec/submit: '" + name + "' items are limited to "
                        + MAX_ARG_LENGTH + " characters.");
            }
            result.add(s);
        }
        return result;
    }

    /**
     * Validates and clamps a seconds value.
     * @param value the raw value (null = default)
     * @param defaultValue the default
     * @param name the parameter name (for error messages)
     * @return the clamped value
     */
    private static int clampSeconds(Integer value, int defaultValue, String name) {
        int seconds = (value == null) ? defaultValue : value;
        if (seconds < MIN_SECONDS || seconds > MAX_SECONDS) {
            throw new JsUserRuntimeException("python.exec/submit/renew: '" + name + "' must be between "
                    + MIN_SECONDS + " and " + MAX_SECONDS + " seconds, got " + seconds + ".");
        }
        return seconds;
    }

    /**
     * Generates a request id: UTC timestamp plus a short random suffix.
     * @return the id
     */
    private static String newId() {
        String suffix = String.format(Locale.ROOT, "%06x", ThreadLocalRandom.current().nextInt(0x1000000));
        return ID_FORMAT.format(Instant.now()) + "-" + suffix;
    }

    /**
     * Computes the SHA-256 of a string (UTF-8 bytes), lowercase hex - identical to
     * {@code crypto.sha256(path)} and the module-pinning convention.
     * @param content the content
     * @return lowercase hex hash
     */
    private static String sha256Hex(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    // ========================================================================
    // View models for the web UI
    // ========================================================================

    /**
     * Builds the row view models of the review list page.
     * @return list of row maps (id, status, submittedAt, scriptPath, reason, ...)
     */
    public List<Map<String, Object>> listView() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (RequestEntry entry : listAll()) {
            PythonExecRequest r = entry.request;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", r.id());
            row.put("status", entry.status);
            row.put("submittedAt", r.submittedAt());
            row.put("scriptPath", r.scriptPath());
            row.put("sha256", r.scriptSha256());
            row.put("reason", r.reason());
            row.put("argv", r.argv());
            row.put("decidedAt", entry.decidedAt);
            row.put("comment", entry.comment);
            row.put("renewCount", entry.renewCount);
            PythonExecResult result = entry.result;
            row.put("exitCode", result != null ? result.exitCode() : null);
            row.put("ok", result != null ? (Boolean) result.ok() : null);
            row.put("pending", "pending".equals(entry.status));
            rows.add(row);
        }
        return rows;
    }

    /**
     * Builds the view model of the review detail page.
     * @param id the request id
     * @return the view model map
     * @throws JsUserRuntimeException if the id is unknown
     */
    public Map<String, Object> detailView(String id) {
        RequestEntry entry = get(id);
        PythonExecRequest r = entry.request;
        Map<String, Object> vm = new LinkedHashMap<>();
        vm.put("id", r.id());
        vm.put("status", entry.status);
        vm.put("submittedAt", r.submittedAt());
        vm.put("scriptPath", r.scriptPath());
        vm.put("sha256", r.scriptSha256());
        vm.put("cwd", r.cwd());
        vm.put("argv", r.argv());
        vm.put("writeTargets", r.writeTargets());
        vm.put("expect", r.expect());
        vm.put("reason", r.reason());
        vm.put("timeoutSeconds", r.timeoutSeconds());
        vm.put("waitSeconds", entry.effectiveWaitSeconds);
        vm.put("decidedAt", entry.decidedAt);
        vm.put("comment", entry.comment);
        vm.put("pending", "pending".equals(entry.status));
        vm.put("running", "executing".equals(entry.status));
        vm.put("renewCount", entry.renewCount);
        vm.put("renewedAt", entry.renewedAt);
        vm.put("renewNote", entry.renewNote);
        vm.put("renewals", entry.renewalLog);
        vm.put("renewLimit", MAX_RENEWALS);
        // Countdown for the reviewer: only while the request is actually open, so a
        // decided or expired request never shows a running timer.
        vm.put("expiresAt", "pending".equals(entry.status) ? entry.waitExpiresAtMillis : 0L);

        // Snapshot: what the reviewer approves. Falls back to the live file for
        // entries created before the snapshot existed.
        String snapshot;
        try {
            Path snapshotFile = entry.runDir.resolve("script.snapshot");
            snapshot = Files.exists(snapshotFile)
                    ? Files.readString(snapshotFile, StandardCharsets.UTF_8)
                    : JsFileSystem.readFile(r.scriptPath());
        } catch (IOException | RuntimeException e) {
            snapshot = "(snapshot not available: " + e.getMessage() + ")";
        }
        vm.put("snapshot", snapshot);

        PythonExecResult result = entry.result;
        if (result != null) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("status", result.status());
            rm.put("ok", result.ok());
            rm.put("exitCode", result.exitCode());
            rm.put("timedOut", result.timedOut());
            rm.put("durationMs", result.durationMs());
            rm.put("stdoutBytes", result.stdoutBytes());
            rm.put("stdoutLines", result.stdoutLines());
            rm.put("stdoutTruncated", result.stdoutTruncated());
            rm.put("stdoutFile", result.runDir() + "/" + STDOUT_FILE);
            rm.put("stdoutPreview", linePreview(result.stdout(), result.stdoutTruncated(),
                    UI_PREVIEW_HEAD_LINES, UI_PREVIEW_TAIL_LINES));
            rm.put("stderrBytes", result.stderrBytes());
            rm.put("stderrLines", result.stderrLines());
            rm.put("stderrTruncated", result.stderrTruncated());
            rm.put("stderrFile", result.runDir() + "/" + STDERR_FILE);
            rm.put("stderrPreview", linePreview(result.stderr(), result.stderrTruncated(),
                    UI_PREVIEW_HEAD_LINES, UI_PREVIEW_TAIL_LINES));
            rm.put("runDir", result.runDir());
            List<Map<String, Object>> er = new ArrayList<>();
            if (result.expectResults() != null) {
                for (PythonExecResult.ExpectResult e : result.expectResults()) {
                    Map<String, Object> em = new LinkedHashMap<>();
                    em.put("expectation", e.expectation());
                    em.put("met", e.met());
                    em.put("detail", e.detail());
                    er.add(em);
                }
            }
            rm.put("expectResults", er);
            vm.put("result", rm);
        } else {
            vm.put("result", null);
        }
        return vm;
    }

    /**
     * Shortens a preview string to its first and last lines for the review UI, so that
     * even the in-memory preview cannot flood the browser.
     *
     * @param text the preview text (may already contain a byte-omission marker)
     * @param truncated true if the process produced more than the preview holds
     * @param headLines lines to keep at the beginning
     * @param tailLines lines to keep at the end
     * @return the text to show, never null
     */
    static String linePreview(String text, boolean truncated, int headLines, int tailLines) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);
        int keep = headLines + tailLines;
        if (lines.length <= keep + 2) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < headLines; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append("... ").append(lines.length - keep).append(" lines of the preview omitted");
        if (truncated) {
            sb.append(" - the complete output is in the run directory");
        }
        sb.append(" ...\n");
        for (int i = lines.length - tailLines; i < lines.length; i++) {
            sb.append(lines[i]);
            if (i < lines.length - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }
}
