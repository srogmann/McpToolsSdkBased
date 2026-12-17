package org.rogmann.mcp2sdk.python;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Result of a Python execution request (four-eyes approval workflow).
 * <p>
 * Terminal statuses: {@code executed} (the process ran; {@link #ok} tells whether
 * exit code and expectations are green), {@code denied}, {@code expired},
 * {@code hashMismatch} (the script changed after approval - the approval is void)
 * and {@code execError} (the process could not be started at all).
 * </p>
 * <p>
 * <b>Output size:</b> the complete stdout/stderr of the process is streamed into
 * {@code stdout.txt}/{@code stderr.txt} in the run directory - multi-megabyte logs
 * are stored in full. The {@link #stdout()}/{@link #stderr()} fields of this record
 * are only a bounded <em>preview</em> (first and last bytes) so that the review UI
 * and the LLM never carry the whole log; {@link #stdoutTruncated()} tells whether
 * these fields are smaller than the file. Expectations are checked against the
 * <em>complete</em> files, not against the preview.
 * </p>
 *
 * @param requestId the request this result belongs to
 * @param status terminal status (see above)
 * @param exitCode process exit code (null if the process never ran)
 * @param stdout bounded preview of stdout (first + last bytes, MAX_CAPTURE_BYTES at most)
 * @param stderr bounded preview of stderr (first + last bytes, MAX_CAPTURE_BYTES at most)
 * @param stdoutTruncated true if stdout is larger than the preview (see {@link #stdoutBytes()})
 * @param stderrTruncated true if stderr is larger than the preview (see {@link #stderrBytes()})
 * @param stdoutBytes total number of stdout bytes produced by the process
 * @param stderrBytes total number of stderr bytes produced by the process
 * @param stdoutLines total number of stdout lines produced by the process
 * @param stderrLines total number of stderr lines produced by the process
 * @param timedOut true if the process was killed after the configured timeout
 * @param expectResults result of each declared expectation (null if not executed)
 * @param sha256 SHA-256 of the script content the result belongs to
 * @param comment reviewer comment (denial) or error detail
 * @param durationMs wall-clock duration of the execution phase
 * @param runDir run directory (project-relative) with request.yaml, script.snapshot,
 *        stdout.txt, stderr.txt and result.yaml
 * @param ok true if the process ran, exited with code 0 and met all expectations
 */
public record PythonExecResult(
        String requestId,
        String status,
        Integer exitCode,
        String stdout,
        String stderr,
        boolean stdoutTruncated,
        boolean stderrTruncated,
        long stdoutBytes,
        long stderrBytes,
        long stdoutLines,
        long stderrLines,
        boolean timedOut,
        List<ExpectResult> expectResults,
        String sha256,
        String comment,
        long durationMs,
        String runDir,
        boolean ok) {

    /**
     * Outcome of a single declared expectation.
     *
     * @param expectation the expectation as declared in the request
     * @param met true if the expectation is fulfilled
     * @param detail human-readable explanation of the outcome
     */
    public record ExpectResult(String expectation, boolean met, String detail) {
    }

    /**
     * Builds a map for the JavaScript bridge (all values are strings, numbers or booleans).
     * <p>
     * The {@code stdout}/{@code stderr} entries are the bounded preview; the byte and
     * line counters describe the complete output in the run directory, so the caller
     * can see how much is missing and where to look.
     * </p>
     * @return map representation of this result
     */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", requestId);
        m.put("status", status);
        m.put("ok", ok);
        if (exitCode != null) {
            m.put("exitCode", exitCode);
        }
        m.put("timedOut", timedOut);
        m.put("stdout", stdout != null ? stdout : "");
        m.put("stderr", stderr != null ? stderr : "");
        m.put("stdoutTruncated", stdoutTruncated);
        m.put("stderrTruncated", stderrTruncated);
        m.put("stdoutBytes", stdoutBytes);
        m.put("stderrBytes", stderrBytes);
        m.put("stdoutLines", stdoutLines);
        m.put("stderrLines", stderrLines);
        if (expectResults != null) {
            List<Map<String, Object>> er = new ArrayList<>();
            for (ExpectResult e : expectResults) {
                Map<String, Object> em = new LinkedHashMap<>();
                em.put("expectation", e.expectation());
                em.put("met", e.met());
                em.put("detail", e.detail());
                er.add(em);
            }
            m.put("expectResults", er);
        }
        m.put("sha256", sha256);
        if (comment != null && !comment.isEmpty()) {
            m.put("comment", comment);
        }
        m.put("durationMs", durationMs);
        m.put("runDir", runDir);
        return m;
    }
}
