package org.rogmann.mcp2sdk.js;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.rogmann.mcp2sdk.python.PythonExecRequest;
import org.rogmann.mcp2sdk.python.PythonExecResult;
import org.rogmann.mcp2sdk.python.PythonExecReviewService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bridge between GraalVM JavaScript and the Python API.
 * <p>
 * Creates a {@link ProxyObject} namespace {@code "python"} exposing:
 * </p>
 * <ul>
 *   <li>{@code python.compile(path)} - a source-code check running an external
 *       {@code python3 -m py_compile} (compile only, <em>no execution</em>);</li>
 *   <li>{@code python.exec(spec)} - execution of a Python script under the
 *       four-eyes approval workflow: the call blocks until the human reviewer
 *       approves the request in the web UI ({@code /review}). The approval binds
 *       to the tuple (script, SHA-256, argv, cwd, write targets, expectations);
 *       the SHA-256 is verified again immediately before execution, so a changed
 *       script voids the approval.</li>
 *   <li>{@code python.submit(spec)} / {@code python.status(id)} /
 *       {@code python.result(id)} - the non-blocking variant of the same workflow:
 *       submit returns immediately, and the LLM informs the user about the
 *       pending request id, ends its reasoning and fetches the result later.</li>
 *   <li>{@code python.renew(id[, {waitSeconds, note}])} - re-activates a request that
 *       expired without a decision: same id, same run directory, same approved tuple,
 *       so a model does not have to transmit the whole spec again. A denial cannot be
 *       re-armed - deciding is the human's job.</li>
 * </ul>
 * <p>
 * Every result map is handed to JavaScript through {@link #toJsMap(Map)}, i.e. nested
 * maps and lists (like {@code expectResults}) become {@code ProxyObject}/
 * {@code ProxyArray} values. Returning the raw Java collections would make them
 * unreadable in this sandbox - see the note on {@link #toJsMap(Map)}.
 * </p>
 * <p>
 * The bridge registers every submitted request id in a per-call tracker that the
 * JavaScript tool closes after the call. Requests whose id never reached the script
 * (exception, cancellation, timeout) are marked {@code expired} so that no orphaned
 * requests remain in the review UI; a successfully submitted non-blocking request is
 * committed and stays {@code pending} until the reviewer decides - it is the only way
 * {@code python.submit} can work across tool calls.
 * </p>
 *
 * <h3>Usage in JavaScript</h3>
 * <pre>{@code
 * // Blocking (the tool call waits for the approval):
 * var r = python.exec({
 *     path: "tools/check_logs.py",
 *     argv: ["--directory", "logs/2026-09-10",
 *            "--report-file", "artifacts/check_logs/report-T12.txt"],
 *     writeTargets: ["artifacts/check_logs/report-T12.txt"],
 *     expect: ["exit 0", "T12", "keine Zeile 'HART ABBRUCH'"],
 *     reason: "check application messages for task T12 after the application run",
 *     timeoutSeconds: 120,
 *     waitSeconds: 300
 * });   // {requestId, status, exitCode, stdout, stderr, expectResults, runDir, ...}
 *
 * // Non-blocking:
 * var p = python.submit({path: "tools/check_logs.py", argv: [], expect: ["exit 0"]});
 * // -> inform the user about p.requestId, end the reasoning; later:
 * python.status(p.requestId);
 * python.result(p.requestId);
 *
 * // Nobody saw it in time -> re-arm the same request instead of submitting it twice:
 * python.renew(p.requestId, {note: "reviewer was away; the check is still needed"});
 * }</pre>
 */
public class JsPythonBridge implements JsModuleInterface {

    /** Seconds a {@code python.result} waits for an already approved, running request. */
    private static final long RESULT_WAIT_SECONDS = 30;

    /** Maximum characters of stdout/stderr shown in a failure message. */
    private static final int MAX_MESSAGE_OUTPUT_CHARS = 4000;

    /**
     * Per-call tracker of submitted request ids. Closed by the JavaScript tool when
     * the call ends; still-pending requests are expired (the call can no longer
     * deliver their results).
     * <p>
     * A request whose submission result was handed back to the script is
     * {@linkplain #commit(String) committed}: that is the non-blocking pattern
     * ({@code python.submit} - the user decides later), so such a request has to
     * outlive the tool call. Only ids that are still uncommitted when the call ends
     * (exception, cancellation or timeout before the id reached the LLM) are expired,
     * which keeps the "no orphaned requests" guarantee without killing deliberate
     * asynchronous submissions.
     * </p>
     */
    public static final class PendingRequestTracker implements AutoCloseable {

        private final List<String> requestIds = new CopyOnWriteArrayList<>();

        /** Ids whose submission result reached the script: they survive the call. */
        private final Set<String> committed = ConcurrentHashMap.newKeySet();

        /**
         * Registers a request id as belonging to the current tool call.
         * @param requestId the request id
         */
        void register(String requestId) {
            requestIds.add(requestId);
        }

        /**
         * Marks a request as successfully submitted: it stays {@code pending} after
         * the end of this tool call, where the reviewer decides about it in the
         * review UI.
         * @param requestId the request id
         */
        void commit(String requestId) {
            committed.add(requestId);
        }

        /**
         * The ids of this call that were submitted but never reached the script.
         * @return list of orphaned ids (never null, possibly empty)
         */
        List<String> orphans() {
            List<String> result = new ArrayList<>();
            for (String id : requestIds) {
                if (!committed.contains(id)) {
                    result.add(id);
                }
            }
            return result;
        }

        /**
         * Expires the still-pending orphaned requests of this tool call.
         */
        @Override
        public void close() {
            List<String> orphanedIds = orphans();
            if (!orphanedIds.isEmpty()) {
                PythonExecReviewService.getInstance().expirePending(orphanedIds);
            }
        }
    }

    public JsPythonBridge() {
        // Utility class
    }

    @Override
    public String getNamespace() {
        return "python";
    }

    @Override
    public String getSummary() {
        return "`python.help()` explains the Python API (syntax check 'compile', four-eyes script "
                + "execution: 'exec' blocks until the human approval - set the tool 'timeoutSeconds' "
                + "above 'waitSeconds' - non-blocking 'submit'/'status'/'result', and 'renew' to "
                + "re-activate an expired request under the same id)";
    }

    @Override
    public String getHelpTip() {
        return "python.help() (Python syntax check + four-eyes script execution)";
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        PendingRequestTracker tracker = new PendingRequestTracker();
        jsBindings.putMember("python", createPythonNamespace(tracker));
        return tracker;
    }

    /**
     * Creates a ProxyObject representing the python namespace for JavaScript.
     * The returned object can be bound to a JavaScript context as {@code "python"}.
     *
     * @param tracker the per-call tracker for pending request ids
     * @return ProxyObject with python methods
     */
    public static ProxyObject createPythonNamespace(PendingRequestTracker tracker) {
        Map<String, Object> methods = new HashMap<>();

        methods.put("compile", (ProxyExecutable) args -> {
            requireArgs(args, 1, "compile(path)");
            String path = args[0].asString();
            return toJsMap(JsPython.compile(path));
        });

        methods.put("exec", (ProxyExecutable) args -> {
            requireArgs(args, 1, "exec({path, argv, expect, ...})");
            Value spec = args[0];
            PythonExecReviewService service = PythonExecReviewService.getInstance();
            PythonExecReviewService.RequestEntry entry = submitRequest(service, spec, "exec");
            tracker.register(entry.getId());
            // Blocking: wait for the decision and run the process on this thread.
            PythonExecResult result = service.execBlocking(entry);
            throwOnFailure(result);
            return toJsMap(result.toMap());
        });

        methods.put("submit", (ProxyExecutable) args -> {
            requireArgs(args, 1, "submit({path, argv, expect, ...})");
            Value spec = args[0];
            PythonExecReviewService service = PythonExecReviewService.getInstance();
            PythonExecReviewService.RequestEntry entry = submitRequest(service, spec, "submit");
            tracker.register(entry.getId());
            Map<String, Object> submitResult = buildSubmitResult(entry);
            // The id reached the script: the request is waited for by the reviewer,
            // not by this call, so it must not be expired when the call ends.
            tracker.commit(entry.getId());
            return toJsMap(submitResult);
        });

        methods.put("status", (ProxyExecutable) args -> {
            requireArgs(args, 1, "status(requestId)");
            String id = requireRequestId(args[0]);
            return toJsMap(buildStatusResult(id));
        });

        methods.put("result", (ProxyExecutable) args -> {
            requireArgs(args, 1, "result(requestId)");
            String id = requireRequestId(args[0]);
            return toJsMap(buildResultFetch(id));
        });

        methods.put("renew", (ProxyExecutable) args -> {
            requireArgs(args, 1, "renew(requestId[, {waitSeconds, note}])");
            String id = requireRequestId(args[0]);
            Integer waitSeconds = null;
            String note = null;
            if (args.length > 1 && args[1] != null && !args[1].isNull()) {
                Value options = args[1];
                if (!options.hasMembers()) {
                    throw new IllegalArgumentException("python.renew: the second argument must be an"
                            + " options object, e.g. {waitSeconds: 600, note: 'reviewer was away'}");
                }
                waitSeconds = specInt(options, "waitSeconds", false, "renew");
                note = specString(options, "note", false, "renew");
            }
            PythonExecReviewService service = PythonExecReviewService.getInstance();
            PythonExecReviewService.RequestEntry entry = service.renewPending(id, waitSeconds, note);
            // The request belongs to this call from now on: register it so an unexpected
            // end of the call is noticed, and commit it because the reviewer - not this
            // call - is the one who waits. Without the commit the tracker would expire
            // the request again the moment this call returns.
            tracker.register(id);
            tracker.commit(id);
            return toJsMap(buildRenewResult(entry));
        });

        methods.put("help", (ProxyExecutable) args -> JsPython.help());

        return ProxyObject.fromMap(methods);
    }

    /**
     * Wraps a result map so that JavaScript can read it completely.
     * <p>
     * This is deliberately {@link GraalProxies#toProxyObject(Map)} and not
     * {@code ProxyObject.fromMap(map)}: the latter hands member values over unchanged,
     * so a nested {@code java.util.ArrayList} or {@code LinkedHashMap} - like the
     * {@code expectResults} of an execution result - reaches the script as a plain
     * <em>host object</em>. The sandbox runs with a restricted HostAccess
     * ({@code SandboxPolicy.CONSTRAINED}), which does not expose Java collections, so
     * {@code r.expectResults.length}, {@code r.expectResults[0].met},
     * {@code Object.keys(r)} or {@code JSON.stringify(r)} all fail with an opaque
     * "ArrayList" value. A model then cannot evaluate its own expectations and tends to
     * report "not readable" where everything is fine - exactly the bug this wrapper
     * fixes. {@code GraalProxies} converts maps and lists recursively into
     * {@code ProxyObject}/{@code ProxyArray}, which have native interop semantics and
     * behave like real JS objects and arrays.
     * </p>
     * @param map the result map (may contain nested maps and lists)
     * @return a value that is fully traversable from JavaScript
     */
    static Object toJsMap(Map<String, Object> map) {
        return GraalProxies.toProxyObject(map);
    }

    // ========================================================================
    // python.exec / python.submit
    // ========================================================================

    /**
     * Validates the spec object and submits a pending request to the review service.
     * @param service the review service
     * @param spec the JS spec object
     * @param fn the calling function name (for error messages)
     * @return the registered request entry (status: pending)
     */
    private static PythonExecReviewService.RequestEntry submitRequest(PythonExecReviewService service,
            Value spec, String fn) {
        return service.submit(
                specString(spec, "path", true, fn),
                specList(spec, "argv", false, fn),
                specString(spec, "cwd", false, fn),
                specList(spec, "writeTargets", false, fn),
                specList(spec, "expect", true, fn),
                specString(spec, "reason", false, fn),
                specInt(spec, "timeoutSeconds", false, fn),
                specInt(spec, "waitSeconds", false, fn));
    }

    /**
     * Builds the return value of {@code python.submit}: the request id plus the
     * instruction to stop reasoning and inform the user about the pending request.
     * @param entry the pending request entry
     * @return the result map
     */
    private static Map<String, Object> buildSubmitResult(PythonExecReviewService.RequestEntry entry) {
        PythonExecRequest request = entry.request;
        long remaining = PythonExecReviewService.remainingWaitSeconds(entry);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", entry.getId());
        m.put("status", "pending");
        m.put("sha256", request.scriptSha256());
        m.put("runDir", JsFileSystem.toRelative(entry.runDir));
        if (remaining > 0) {
            m.put("expiresInSeconds", remaining);
        }
        m.put("hint", "Request submitted for four-eyes approval. IMPORTANT: End your reasoning now "
                + "and inform the user that a Python execution request with ID '" + entry.getId()
                + "' is waiting for approval in the review UI (/review). Do not start other work "
                + "that depends on this run. The request survives the end of the tool call (it is held "
                + "in memory and is cleared by a server restart). "
                + (remaining > 0
                        ? "Because you set waitSeconds, the approval window is enforced: in about "
                                + remaining + " s the request expires and must be re-armed with python.renew('"
                                + entry.getId() + "'). "
                        : "Without waitSeconds it stays pending until the reviewer decides. ")
                + "When the user tells you the execution has been approved and has finished, call "
                + "python.status('" + entry.getId() + "') and python.result('" + entry.getId()
                + "') to fetch exit code, stdout and stderr. If it expires before anyone reviews it, "
                + "do NOT submit the whole request again - call python.renew('" + entry.getId()
                + "') to put it back into pending under the same id.");
        return m;
    }

    // ========================================================================
    // python.renew
    // ========================================================================

    /**
     * Builds the return value of {@code python.renew}: the request is {@code pending}
     * again under the same id, with the same script, argv and expectations.
     * @param entry the re-armed request entry
     * @return the result map
     */
    private static Map<String, Object> buildRenewResult(PythonExecReviewService.RequestEntry entry) {
        PythonExecRequest request = entry.request;
        long remaining = PythonExecReviewService.remainingWaitSeconds(entry);
        int left = PythonExecReviewService.MAX_RENEWALS - entry.renewCount;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", entry.getId());
        m.put("status", entry.status);
        m.put("renewed", true);
        m.put("renewCount", entry.renewCount);
        m.put("renewalsRemaining", Math.max(left, 0));
        m.put("renewedAt", entry.renewedAt);
        m.put("scriptPath", request.scriptPath());
        m.put("sha256", request.scriptSha256());
        m.put("argv", request.argv());
        m.put("expect", request.expect());
        m.put("waitSeconds", entry.effectiveWaitSeconds);
        m.put("expiresInSeconds", remaining);
        m.put("runDir", JsFileSystem.toRelative(entry.runDir));
        m.put("hint", "Request '" + entry.getId() + "' is pending again (attempt " + entry.renewCount
                + " of " + PythonExecReviewService.MAX_RENEWALS + ") - same id, same script, same argv,"
                + " same expectations; nothing was re-submitted. The approval window now runs for about "
                + remaining + " s and the request really does expire again afterwards (server-side), so"
                + " tell the user now. IMPORTANT: End your reasoning here and point the user to this"
                + " request in the review UI (/review). Do not submit a duplicate request"
                + (left > 0 ? " - if it lapses again you may re-arm it " + left + " more time(s) with"
                        + " python.renew('" + entry.getId() + "')"
                        : " - this was the last re-arm, so ask the user directly")
                + ". When the user reports the decision, call python.status('" + entry.getId()
                + "') and python.result('" + entry.getId() + "').");
        return m;
    }

    // ========================================================================
    // python.status
    // ========================================================================

    /**
     * Builds the return value of {@code python.status}.
     * @param id the request id
     * @return the status map with a next-step hint
     */
    private static Map<String, Object> buildStatusResult(String id) {
        PythonExecReviewService service = PythonExecReviewService.getInstance();
        PythonExecReviewService.RequestEntry entry = service.get(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", id);
        m.put("status", entry.status);
        m.put("scriptPath", entry.request.scriptPath());
        m.put("sha256", entry.request.scriptSha256());
        m.put("decidedAt", entry.decidedAt);
        if (entry.renewCount > 0) {
            m.put("renewCount", entry.renewCount);
            m.put("renewalsRemaining",
                    Math.max(PythonExecReviewService.MAX_RENEWALS - entry.renewCount, 0));
            m.put("renewedAt", entry.renewedAt);
        }
        switch (entry.status) {
            case "pending" -> {
                long remaining = PythonExecReviewService.remainingWaitSeconds(entry);
                if (remaining > 0) {
                    m.put("expiresInSeconds", remaining);
                }
                m.put("hint", "Still pending approval in the review UI (/review)"
                        + (remaining > 0
                                ? " - about " + remaining + " s left, then the request expires"
                                        + " automatically"
                                : " - no timer armed, it waits until the reviewer decides")
                        + ". Inform the user about request ID '" + id + "' and end your reasoning"
                        + " until the user reports the outcome. If it expires, call python.renew('"
                        + id + "') instead of submitting again.");
            }
            case "approved", "executing" -> m.put("hint", "Approved; the execution is starting or running.");
            case "executed" -> m.put("hint", "Execution finished; call python.result('" + id + "') to fetch "
                    + "exit code, stdout and stderr.");
            case "expired" -> m.put("hint", "Request expired without a decision. If the user simply did "
                    + "not see it, call python.renew('" + id + "') - the same request becomes pending "
                    + "again, no need to transmit the script/argv/expectations again. Otherwise call "
                    + "python.result('" + id + "') for the details.");
            default -> m.put("hint", "Request is terminal (status: " + entry.status + "); call python.result('"
                    + id + "') for details.");
        }
        if (entry.comment != null && !entry.comment.isEmpty()) {
            m.put("comment", entry.comment);
        }
        return m;
    }

    // ========================================================================
    // python.result
    // ========================================================================

    /**
     * Builds the return value of {@code python.result}: waits briefly for an
     * already approved/running request, throws for pending/denied requests and
     * returns (or throws, on failure) the terminal result.
     * @param id the request id
     * @return the result map
     */
    private static Map<String, Object> buildResultFetch(String id) {
        PythonExecReviewService service = PythonExecReviewService.getInstance();
        PythonExecReviewService.RequestEntry entry = service.get(id);
        switch (entry.status) {
            case "pending" -> throw new JsUserRuntimeException("Python execution request " + id
                    + " has not been decided yet (status: pending). Ask the user to review it in "
                    + "the web UI (/review) and report back. If the approval window has run out or is"
                    + " about to, python.renew('" + id + "') re-arms it under the same id.");
            case "denied" -> throw new JsUserRuntimeException("Python execution request " + id
                    + " was DENIED by the reviewer." + commentSuffix(entry.comment)
                    + " Address the feedback and submit a new request if needed.");
            case "expired" -> throw new JsUserRuntimeException("Python execution request " + id
                    + " expired without a decision." + commentSuffix(entry.comment)
                    + " If the user just did not see it in time, re-arm it with python.renew('" + id
                    + "') - same id, same script, same expectations; only if the run itself needs to"
                    + " change, submit a new request.");
            case "approved", "executing" -> {
                boolean done = service.awaitCompletion(entry, RESULT_WAIT_SECONDS);
                if (!done) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("requestId", id);
                    m.put("status", entry.status);
                    m.put("hint", "The execution is still running; ask the user again and call "
                            + "python.result('" + id + "') later.");
                    return m;
                }
            }
            default -> {
                // executed / hashMismatch / execError: fall through to the result.
            }
        }
        PythonExecResult result = entry.result;
        if (result == null) {
            throw new JsUserRuntimeException("No result available for Python execution request " + id
                    + " (status: " + entry.status + ").");
        }
        throwOnFailure(result);
        return result.toMap();
    }

    // ========================================================================
    // Failure reporting
    // ========================================================================

    /**
     * Throws a detailed exception if the result is not green: non-zero exit code,
     * timeout, unmet expectations, denial or a voided approval. The message carries
     * the run directory and the captured output so that the LLM can diagnose the
     * failure without a second tool call.
     * @param r the result to check
     * @throws JsUserRuntimeException if the result is not ok
     */
    private static void throwOnFailure(PythonExecResult r) {
        if (r.ok()) {
            return;
        }
        StringBuilder sb = new StringBuilder("Python execution request ").append(r.requestId())
                .append(" FAILED (status: ").append(r.status());
        if (r.exitCode() != null) {
            sb.append(", exit code ").append(r.exitCode());
        }
        if (r.timedOut()) {
            sb.append(", process timed out and was killed");
        }
        sb.append("); run directory: ").append(r.runDir());
        if (r.comment() != null && !r.comment().isEmpty()) {
            sb.append("; ").append(r.comment());
        }
        if ("expired".equals(r.status())) {
            // The common cause is simply "nobody looked at it", not a problem with the run.
            sb.append("\nNo decision within the approval window. If the user missed it, re-arm the"
                    + " SAME request with python.renew('").append(r.requestId())
                    .append("') - script, argv and expectations stay as they are, and python.result('"
                    + r.requestId() + "') fetches the outcome afterwards. Only submit a new request if"
                    + " the run itself has to change.");
        }
        if (r.expectResults() != null) {
            List<PythonExecResult.ExpectResult> unmet = r.expectResults().stream()
                    .filter(e -> !e.met()).toList();
            if (!unmet.isEmpty()) {
                sb.append("\nUnmet expectations:");
                for (PythonExecResult.ExpectResult e : unmet) {
                    sb.append("\n  - '").append(e.expectation()).append("' (").append(e.detail()).append(')');
                }
            }
        }
        appendOutput(sb, "stdout", r.stdout(), r.stdoutTruncated(), r.stdoutBytes(), r.stdoutLines(),
                r.runDir() + "/" + PythonExecReviewService.STDOUT_FILE);
        appendOutput(sb, "stderr", r.stderr(), r.stderrTruncated(), r.stderrBytes(), r.stderrLines(),
                r.runDir() + "/" + PythonExecReviewService.STDERR_FILE);
        sb.append("\nCheck the artifacts in the run directory, fix the script or the expectations, "
                + "and submit a new request.");
        throw new JsUserRuntimeException(sb.toString());
    }

    /**
     * Appends a captured output stream to a failure message: the preview, limited to
     * {@link #MAX_MESSAGE_OUTPUT_CHARS}, plus the counters of the complete output and
     * where to read it.
     * @param sb the target buffer
     * @param name the stream name ("stdout"/"stderr")
     * @param output the preview
     * @param truncated true if the preview is smaller than the complete output
     * @param totalBytes total number of bytes the process produced
     * @param totalLines total number of lines the process produced
     * @param logFile project-relative path of the complete log
     */
    private static void appendOutput(StringBuilder sb, String name, String output, boolean truncated,
            long totalBytes, long totalLines, String logFile) {
        if (output == null || output.isEmpty()) {
            return;
        }
        sb.append("\n--- ").append(name).append(" (").append(totalLines).append(" lines, ")
                .append(totalBytes).append(" bytes").append(truncated ? ", preview only" : "")
                .append(") ---");
        if (output.length() > MAX_MESSAGE_OUTPUT_CHARS) {
            sb.append("\n").append(output, 0, MAX_MESSAGE_OUTPUT_CHARS)
              .append("\n... (shortened for this message - the complete output is in ")
              .append(logFile).append(")");
        } else {
            sb.append("\n").append(output);
            if (truncated) {
                sb.append("... (the complete output is in ").append(logFile).append(")");
            }
        }
    }

    /**
     * Formats a reviewer comment as message suffix.
     * @param comment the comment (may be null/empty)
     * @return " Comment: <comment>" or the empty string
     */
    private static String commentSuffix(String comment) {
        return (comment == null || comment.isEmpty()) ? "" : " Comment: " + comment;
    }

    // ========================================================================
    // Spec parsing
    // ========================================================================

    /**
     * Validates and extracts a string member of the spec object.
     * @param spec the JS spec object
     * @param key the member name
     * @param required true if the member is mandatory
     * @param fn the calling function name (for error messages)
     * @return the string value (or null)
     */
    private static String specString(Value spec, String key, boolean required, String fn) {
        if (!spec.hasMember(key) || spec.getMember(key) == null || spec.getMember(key).isNull()) {
            if (required) {
                throw new IllegalArgumentException("python." + fn + ": missing required member '" + key + "'.");
            }
            return null;
        }
        Value v = spec.getMember(key);
        if (!v.isString()) {
            throw new IllegalArgumentException("python." + fn + ": member '" + key + "' must be a string.");
        }
        return v.asString();
    }

    /**
     * Validates and extracts a string-array member of the spec object.
     * @param spec the JS spec object
     * @param key the member name
     * @param required true if the member is mandatory
     * @param fn the calling function name (for error messages)
     * @return the list of strings (or null)
     */
    private static List<String> specList(Value spec, String key, boolean required, String fn) {
        if (!spec.hasMember(key) || spec.getMember(key) == null || spec.getMember(key).isNull()) {
            if (required) {
                throw new IllegalArgumentException("python." + fn + ": missing required member '" + key
                        + "' (at least one expectation, e.g. ['exit 0']).");
            }
            return null;
        }
        Value v = spec.getMember(key);
        if (!v.hasArrayElements()) {
            throw new IllegalArgumentException("python." + fn + ": member '" + key
                    + "' must be an array of strings.");
        }
        long size = v.getArraySize();
        List<String> out = new ArrayList<>((int) Math.min(size, Integer.MAX_VALUE));
        for (long i = 0; i < size; i++) {
            Value e = v.getArrayElement(i);
            if (!e.isString()) {
                throw new IllegalArgumentException("python." + fn + ": member '" + key
                        + "' must contain only strings (index " + i + ").");
            }
            out.add(e.asString());
        }
        return out;
    }

    /**
     * Validates and extracts an optional integer member of the spec object.
     * @param spec the JS spec object
     * @param key the member name
     * @param required true if the member is mandatory
     * @param fn the calling function name (for error messages)
     * @return the integer value (or null)
     */
    private static Integer specInt(Value spec, String key, boolean required, String fn) {
        if (!spec.hasMember(key) || spec.getMember(key) == null || spec.getMember(key).isNull()) {
            if (required) {
                throw new IllegalArgumentException("python." + fn + ": missing required member '" + key + "'.");
            }
            return null;
        }
        Value v = spec.getMember(key);
        if (!v.isNumber()) {
            throw new IllegalArgumentException("python." + fn + ": member '" + key + "' must be a number.");
        }
        return (int) Math.round(v.asDouble());
    }

    /**
     * Validates a request-id argument.
     * @param value the raw argument
     * @return the id
     */
    private static String requireRequestId(Value value) {
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("python.status/python.result require a request id string.");
        }
        return value.asString().trim();
    }

    /**
     * Throws an IllegalArgumentException with a usage hint if too few arguments are given.
     *
     * @param args the argument array
     * @param min minimum number of required arguments
     * @param signature the usage signature for the message
     */
    private static void requireArgs(Value[] args, int min, String signature) {
        if (args == null || args.length < min) {
            throw new IllegalArgumentException("Usage: python." + signature);
        }
    }
}
