package org.rogmann.mcp2sdk.js;

import org.rogmann.mcp2sdk.python.PythonExecReviewService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Python source-code check for JavaScript by invoking an external {@code python3} interpreter.
 * <p>
 * Only {@code python3 -m py_compile} is offered: a purely syntactic check that validates a Python
 * file (syntax, indentation, encoding, names referenced at compile time) <em>without executing
 * it</em>. This is the important boundary: arbitrary Python code is never executed (no {@code -c},
 * no {@code exec}, no scripts with side effects); the interpreter is only asked to compile the given
 * file to bytecode and report errors.
 * </p>
 *
 * <h3>Input</h3>
 * <p>
 * The source is a file path relative to the project base directory (or an add-on mount,
 * {@code /addonName/...}) - the same controlled access as {@code fs.*}: no {@code ..}, no absolute
 * paths outside the base, no symbolic links leaving the base ({@link JsFileSystem#resolveSafePath}).
 * </p>
 *
 * <h3>Bytecode artifacts</h3>
 * <p>
 * {@code py_compile} would normally write a {@code .pyc} file into a {@code __pycache__} directory
 * next to the source. This is redirected with {@code -X pycache_prefix=&lt;temp-dir&gt;} into a
 * private temporary directory which is deleted afterwards, so no bytecode is left inside the
 * project (Python &ge; 3.8).
 * </p>
 *
 * <h3>Security</h3>
 * <ul>
 *   <li>The process is started with {@link ProcessBuilder} and an explicit argument list; no shell
 *       is involved.</li>
 *   <li>The argument list is fixed ({@code -X}, {@code pycache_prefix}, {@code -m},
 *       {@code py_compile}, the validated source path); the caller can never inject a command or
 *       extra arguments.</li>
 *   <li>The interpreter is used as a compiler only, never as an executor.</li>
 *   <li>User-facing error messages contain only relative paths; absolute paths are replaced (and
 *       the original is logged).</li>
 * </ul>
 *
 * <h3>Usage in JavaScript (via the {@code python} namespace)</h3>
 * <pre>{@code
 * python.compile("quicksort.py");   // ok: {status:"ok", file:"quicksort.py", ...}
 * python.compile("bad.py");              // throws with SyntaxError details
 * }</pre>
 */
public class JsPython {

    private static final Logger LOG = LoggerFactory.getLogger(JsPython.class);

    /** Interpreter command; only python3 is used (never falls back to python2). */
    private static final String PYTHON_COMMAND = "python3";

    /** Timeout for a single python compile invocation. */
    public static final long PYTHON_TIMEOUT_SECONDS = 120;

    /** Number of stderr bytes kept for a user-facing failure message. */
    private static final int MAX_STDERR_BYTES = 4096;

    private JsPython() {
        // Utility class
    }

    /**
     * Compiles (syntax-checks) a Python source file with {@code python3 -m py_compile}.
     * <p>
     * The file must be inside the project base directory (or an add-on mount). The interpreter and
     * the argument list are fixed; no Python code is executed. Bytecode is written into a private
     * temporary directory (via {@code -X pycache_prefix}) which is removed before returning, so no
     * {@code .pyc}/{@code __pycache__} artifacts remain in the project.
     * </p>
     * @param filePath path relative to the base directory (or {@code /addonName/...})
     * @return a result map {@code {status:"ok", file:<relative>, python:"python3", exitCode:0}}
     * @throws JsUserRuntimeException if the file is invalid, python3 is not installed, the compile
     *         fails (e.g. SyntaxError) or another error occurs
     */
    public static Map<String, Object> compile(String filePath) {
        Path source = JsFileSystem.resolveSafePath(filePath);
        if (!Files.isRegularFile(source)) {
            throw new JsUserRuntimeException(
                    "File not found: " + JsFileSystem.toRelative(source));
        }
        Path toolPath = findOnPath(PYTHON_COMMAND);
        if (toolPath == null) {
            throw new JsUserRuntimeException("Python interpreter '" + PYTHON_COMMAND
                    + "' was not found on PATH. Install Python 3 to use python.compile(...).");
        }

        // Private temp dir absorbing the .pyc output of py_compile (keeps the project clean).
        Path pycachePrefix;
        try {
            pycachePrefix = Files.createTempDirectory("mcp-pycompile-");
        } catch (IOException e) {
            LOG.error("Failed to create temporary bytecode directory: " + e.getMessage(), e);
            throw new JsUserRuntimeException(
                    "Failed to create a temporary directory for the Python bytecode cache.", e);
        }
        try {
            List<String> args = new ArrayList<>();
            args.add(toolPath.toString());
            args.add("-X");
            args.add("pycache_prefix=" + pycachePrefix);
            args.add("-m");
            args.add("py_compile");
            args.add(source.toString());

            runPythonCompile(args, source);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "ok");
            result.put("file", JsFileSystem.toRelative(source));
            result.put("python", PYTHON_COMMAND);
            result.put("exitCode", 0);
            return result;
        } finally {
            deleteRecursively(pycachePrefix);
        }
    }

    /**
     * Starts the {@code python3 -m py_compile} process (argument list, no shell) and hands a
     * non-zero exit code, a syntax error or a timeout back as a {@link JsUserRuntimeException}.
     *
     * @param args explicit process arguments (command first)
     * @param source the resolved source file (only used for logging/error messages)
     */
    private static void runPythonCompile(List<String> args, Path source) {
        ProcessBuilder pb = new ProcessBuilder(args);
        // py_compile writes errors to stderr and nothing to stdout on success.
        pb.redirectErrorStream(false);
        LOG.info("Running python compile: {}", args);

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            LOG.error("Failed to start python interpreter: " + args.get(0), e);
            throw new JsUserRuntimeException(
                    "Failed to start Python interpreter '" + args.get(0) + "'.", e);
        }
        try {
            boolean finished = process.waitFor(PYTHON_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new JsUserRuntimeException("Python compile timed out after "
                        + PYTHON_TIMEOUT_SECONDS + " seconds.");
            }
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String stderr = readStderr(process, source);
                String sanitized = sanitizeStderr(stderr, source);
                LOG.error("Python compile failed (exit code " + exitCode + ") for " + source
                        + ": " + sanitized);
                String detail = (sanitized == null || sanitized.isBlank())
                        ? "" : " Details: " + sanitized.trim();
                throw new JsUserRuntimeException("Python compile failed for '"
                        + JsFileSystem.toRelative(source) + "' (exit code " + exitCode + ")."
                        + detail);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new JsUserRuntimeException("Interrupted while waiting for the Python compile.", e);
        }
    }

    /**
     * Reads up to {@link #MAX_STDERR_BYTES} bytes from the process' stderr stream.
     *
     * @param process the finished python process
     * @param source source path (only used for logging)
     * @return stderr snippet (UTF-8), may be empty
     */
    private static String readStderr(Process process, Path source) {
        try (InputStream err = process.getErrorStream()) {
            byte[] bytes = err.readNBytes(MAX_STDERR_BYTES);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("Failed to read stderr of python for " + source, e);
            return "";
        }
    }

    /**
     * Replaces the absolute source path (and its parent directory) in a Python error message with
     * the relative form so that no absolute project path is exposed to the caller.
     *
     * @param stderr raw stderr of the python process (may be null)
     * @param source the resolved absolute source path
     * @return the sanitized message (non-null)
     */
    private static String sanitizeStderr(String stderr, Path source) {
        String msg = (stderr == null) ? "" : stderr;
        String relative = JsFileSystem.toRelative(source);
        msg = msg.replace(source.toAbsolutePath().toString(), relative);
        Path parent = source.toAbsolutePath().getParent();
        if (parent != null) {
            msg = msg.replace(parent.toString(), relativeParent(relative));
        }
        return msg;
    }

    /**
     * Returns the parent part of a relative path (with forward slashes), or {@code "."}.
     *
     * @param relative relative path with forward slashes (never null)
     * @return parent directory (e.g. {@code "src/main"} or {@code "."})
     */
    private static String relativeParent(String relative) {
        int slash = relative.lastIndexOf('/');
        if (slash <= 0) {
            return ".";
        }
        return relative.substring(0, slash);
    }

    /**
     * Locates an executable on the {@code PATH} environment variable.
     *
     * @param command the command name (e.g. {@code python3})
     * @return the path of the executable, or null if not found
     */
    static Path findOnPath(String command) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        for (String dir : pathEnv.split(Pattern.quote(File.pathSeparator))) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            Path base = Paths.get(dir);
            for (String candidate : new String[]{command, command + ".exe"}) {
                Path exe = base.resolve(candidate);
                if (Files.isRegularFile(exe) && Files.isExecutable(exe)) {
                    return exe;
                }
            }
        }
        return null;
    }

    /**
     * Deletes a directory tree quietly (ignoring failures; only logged).
     *
     * @param dir directory to delete (may not exist)
     */
    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    LOG.warn("Failed to delete " + p + ": " + e.getMessage());
                }
            });
        } catch (IOException e) {
            LOG.warn("Failed to walk temporary directory " + dir + ": " + e.getMessage());
        }
    }

    // ========================================================================
    // Help / documentation
    // ========================================================================

    /**
     * Returns a help text describing the JS python API with usage examples.
     *
     * @return help text as a multi-line string
     */
    public static String help() {
        return """
                JS Python API (namespace 'python')
                ==================================

                1) Syntax check (compile only) - Python code is NOT executed here.

                python.compile(path)
                    path - a Python source file, relative to the project base directory
                           (or an add-on mount '/addonName/...').

                Runs the external 'python3 -m py_compile' as a pure syntax/compile check.
                Returns a map: {status: "ok", file: <relative path>, python: "python3",
                exitCode: 0}. On a syntax error the tool throws with the SyntaxError details.
                The .pyc output is redirected into a private temporary directory and deleted
                afterwards - no __pycache__ artifacts are left in the project.

                2) Script execution - FOUR-EYES APPROVAL REQUIRED.

                Python scripts are never executed directly. Every execution creates an
                approval request that the HUMAN reviewer must approve in the web UI
                (/review). The approval binds to the tuple (script, SHA-256, argv, cwd,
                write targets, expectations); the SHA-256 is verified again right before
                execution, so a script changed after approval voids the approval. All
                artifacts (request.yaml, script.snapshot, decision.txt, stdout.txt,
                stderr.txt, result.yaml) are persisted under runs/python-exec/<id>/.

                python.exec(spec)   - BLOCKING: submit the request and wait for the
                                      reviewer's decision, then execute and return.
                python.submit(spec) - NON-BLOCKING: submit and return immediately.
                python.status(id)   - current status of a request.
                python.result(id)   - fetch the result of a finished request.
                python.renew(id[, {waitSeconds, note}])
                    - RE-ARM a request that expired without a decision: the SAME
                      request (same id, same run directory, same script, argv and
                      expectations) becomes pending again, so you never have to
                      transmit the whole spec again. A request whose approval window
                      runs out is not lost - only a DENIED one is final.

                spec fields:
                    path          (required) .py file relative to the project base
                    argv          (optional) array of string arguments
                    cwd           (optional) working directory (default ".")
                    writeTargets  (optional) declared write targets, shown to the reviewer
                    expect        (REQUIRED) at least one expected observation, e.g.
                                  ["exit 0", "T12", "keine Zeile 'HART ABBRUCH'",
                                   "/regex/"]. Checked after the run; unmet expectations
                                  fail the call loudly.
                    reason        (optional) why the run is needed (shown in the UI)
                    timeoutSeconds (optional) process timeout, default 120, max %d
                    waitSeconds   (optional) approval wait time, default 300, max %d.
                                  NOTE for python.exec: the surrounding tool call needs
                                  timeoutSeconds > waitSeconds, because the call blocks.

                python.exec result:
                    {requestId, status: "executed", ok, exitCode, stdout, stderr,
                     stdoutTruncated, stdoutBytes, stdoutLines, (same for stderr),
                     expectResults: [{expectation, met, detail}], sha256, durationMs,
                     runDir} - throws (with full details) on denial, expiry, hash
                     mismatch, timeout, non-zero exit code or unmet expectations.

                    Reading the result from JavaScript: every field is a plain JS value.
                    expectResults is a real array - r.expectResults.length,
                    r.expectResults[0].met, .map()/.forEach() and JSON.stringify(r) all
                    work. An expectation you did not meet is reported by met: false; if
                    a field ever looks like an opaque host object, that is a bridge bug
                    to report - not something to work around by re-reading result.yaml.

                Output size:
                    stdout.txt / stderr.txt in runDir contain the COMPLETE output
                    (streamed while the process runs, no size limit). The stdout /
                    stderr fields are a bounded head+tail preview (512 KiB) plus the
                    counters, so a 30 MB log neither floods the review UI nor the
                    model context. Expectations are evaluated against the complete
                    files - truncation can neither hide a failure nor fake a green run.

                python.submit result:
                    {requestId, status: "pending", sha256, runDir, hint} - IMPORTANT:
                    end your reasoning immediately after submitting and inform the user
                    about the pending request ID; the user approves in /review and
                    reports back, then call python.result(requestId). The submitted
                    request survives the end of the tool call (it lives in memory and
                    is cleared by a server restart).

                Nobody saw it in time - re-arming instead of re-submitting:
                    A blocking python.exec that gets no decision within waitSeconds (or
                    a call that was cancelled) leaves the request as "expired". The run
                    is NOT lost: python.renew(requestId[, {waitSeconds, note}]) puts the
                    identical request back into pending - same id, same run directory,
                    same script snapshot, same argv, same expectations; only the approval
                    window starts again (and a blocking exec that is still waiting keeps
                    waiting on the extended window). Rules:
                      - python.renew never approves anything. A human still decides.
                      - The reopened window is enforced by the server: if nobody decides
                        again, the request expires again (a reaper sweeps every 2 s,
                        also when no tool call is blocking) and can be re-armed once more.
                      - A "denied" request cannot be re-armed: the reviewer's decision
                        stands; fix the issue and submit a new request.
                      - Re-arming is refused when the script on disk changed since
                        submission (the reviewer would be shown a stale snapshot).
                      - At most 5 re-arms per request, then involve the user.
                    Typical use after an expiry:
                      python.renew(id, {note: "reviewer was away; the check is still needed"});
                      // inform the user, end the reasoning; later: python.result(id)

                Approval windows (so "pending" never means "lost" or "forever"):
                    python.exec                     - always has waitSeconds (default 300)
                    python.submit + waitSeconds      - real window, enforced server-side
                    python.submit without waitSeconds- no timer: waits for the reviewer
                    re-armed request                 - window of the renew, enforced

                Examples:
                    var r = python.exec({
                        path: "tools/check_logs.py",
                        argv: ["--directory", "logs/2026-09-10",
                               "--report-file", "artifacts/check_logs/report-T12.txt"],
                        writeTargets: ["artifacts/check_logs/report-T12.txt"],
                        expect: ["exit 0", "T12", "keine Zeile 'HART ABBRUCH'"],
                        reason: "check application messages for task T12 after the application run"
                    });
                    console.log("exit", r.exitCode, "run:", r.runDir);

                    var p = python.submit({path: "tools/check_logs.py", expect: ["exit 0"]});
                    // inform the user about p.requestId, end the reasoning; later:
                    python.result(p.requestId);

                Requirements / notes:
                    Python 3 (>= 3.8) must be installed and reachable as 'python3' on PATH.
                    Paths are validated like fs.* (no '..', no escaping symlinks); the
                    process is started with an explicit argument list, no shell.
                    Only the syntax is checked by compile(); semantic errors that only
                    appear at runtime are not detected.

                --- Help ---
                python.help()       - This help text.
                """.formatted(PythonExecReviewService.MAX_SECONDS, PythonExecReviewService.MAX_SECONDS);
    }
}
