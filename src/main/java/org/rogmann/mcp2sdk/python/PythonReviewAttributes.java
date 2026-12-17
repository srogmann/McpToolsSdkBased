package org.rogmann.mcp2sdk.python;

import org.rogmann.mcp2sdk.review.ReviewAttribute;
import org.rogmann.mcp2sdk.review.ReviewAttributes;
import org.rogmann.mcp2sdk.review.ReviewCheck;
import org.rogmann.mcp2sdk.review.ReviewRequests;
import org.rogmann.mcp2sdk.review.ReviewResponseEntry;
import org.rogmann.mcp2sdk.review.ReviewStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * Presents a Python execution request and its result as review attributes.
 * <p>
 * <b>Nothing here changes what is stored or what the model sees.</b> The run directory
 * {@code runs/python-exec/<id>/} keeps writing {@code request.yaml}, {@code script.snapshot},
 * {@code decision.txt}, {@code stdout.txt}, {@code stderr.txt} and {@code result.yaml} exactly as
 * before, and the JS result keeps its own field names and status strings. These attributes are the
 * <em>reading view</em> the shared review page renders, so that the page needs no Python knowledge.
 * </p>
 * <p>
 * Labels are English like the rest of the UI; the values are the tool's own facts. The script
 * source is a {@link org.rogmann.mcp2sdk.review.AttributeKind#CODE} attribute pointing at
 * {@code script.snapshot}: what the reviewer reads is the same file the approval binds to, and the
 * code attribute is also what keeps quick approve/deny buttons off these requests.
 * </p>
 */
final class PythonReviewAttributes {

    /** Name of the source snapshot inside the run directory (unchanged, written by the service). */
    static final String SNAPSHOT_FILE = "script.snapshot";

    /** Names of the process logs inside the run directory (unchanged). */
    static final String STDOUT_FILE = "stdout.txt";
    static final String STDERR_FILE = "stderr.txt";

    private PythonReviewAttributes() {
        // Utility class
    }

    /**
     * One-line subject of the request. The reviewer sees it first and, in the list, mostly only it.
     *
     * @param request the Python request
     * @return e.g. {@code "Run tools/check_logs.py"}
     */
    static String titleFor(PythonExecRequest request) {
        return "Run " + request.scriptPath();
    }

    /**
     * The request as the reviewer reads it: subject, binding digest, working directory, arguments,
     * declared write targets, declared expectations and the source itself.
     *
     * @param request  the Python request
     * @param snapshot the script source as submitted (what the approval covers)
     * @param runDir   project-relative run directory of the request
     * @return the attributes, in reading order
     */
    static List<ReviewAttribute> forRequest(PythonExecRequest request, String snapshot, String runDir) {
        List<ReviewAttribute> attributes = new ArrayList<>();
        attributes.add(ReviewAttributes.path("script", "Script", request.scriptPath()));
        attributes.add(ReviewAttributes.hash("sha256", "SHA-256", request.scriptSha256()));
        attributes.add(ReviewAttributes.code("source", "Script source", snapshot,
                ReviewRequests.displayPath(runDir, SNAPSHOT_FILE)));
        attributes.add(ReviewAttributes.path("cwd", "Working directory", request.cwd()));
        attributes.add(ReviewAttributes.list("argv", "Arguments", request.argv()));
        attributes.add(ReviewAttributes.list("writeTargets", "Write targets (declared)",
                request.writeTargets()));
        attributes.add(ReviewAttributes.list("expect", "Expectations (mandatory)", request.expect()));
        attributes.add(ReviewAttributes.duration("timeout", "Process timeout",
                request.timeoutSeconds(), "s"));
        attributes.add(ReviewAttributes.duration("wait", "Approval window",
                request.waitSeconds(), "s"));
        return attributes;
    }

    /**
     * The result of a run as attributes: verdict, exit code, duration, the expectation outcomes and
     * bounded previews of both process logs with the path to the complete files.
     *
     * @param result the terminal result of the run
     * @return the attributes, in reading order
     */
    static List<ReviewAttribute> forResult(PythonExecResult result) {
        List<ReviewAttribute> attributes = new ArrayList<>();
        if (result.exitCode() != null) {
            attributes.add(ReviewAttributes.number("exitCode", "Exit code", result.exitCode()));
        }
        attributes.add(ReviewAttributes.duration("duration", "Duration", result.durationMs(), "ms"));
        attributes.add(ReviewAttributes.text("timedOut", "Timed out",
                result.timedOut() ? "yes - the process was killed" : "no"));
        if (result.expectResults() != null && !result.expectResults().isEmpty()) {
            List<ReviewCheck> checks = new ArrayList<>();
            for (PythonExecResult.ExpectResult expectResult : result.expectResults()) {
                checks.add(new ReviewCheck(expectResult.expectation(), expectResult.met(),
                        expectResult.detail()));
            }
            attributes.add(ReviewAttributes.checklist("expectResults", "Expectations", checks));
        }
        attributes.add(logAttribute("stdout", "stdout", result.stdout(), result.stdoutTruncated(),
                result.stdoutBytes(), result.stdoutLines(),
                ReviewRequests.displayPath(result.runDir(), STDOUT_FILE)));
        attributes.add(logAttribute("stderr", "stderr", result.stderr(), result.stderrTruncated(),
                result.stderrBytes(), result.stderrLines(),
                ReviewRequests.displayPath(result.runDir(), STDERR_FILE)));
        return attributes;
    }

    /**
     * A log attribute: the bounded preview the service already produced, plus the counters of the
     * complete file and where it is.
     */
    private static ReviewAttribute logAttribute(String key, String label, String preview,
            boolean truncated, long bytes, long lines, String logFile) {
        if (bytes == 0 && (preview == null || preview.isEmpty())) {
            // Nothing was produced: say so instead of rendering an empty block.
            return ReviewAttributes.text(key, label, "(empty)");
        }
        return ReviewAttributes.log(key, label, preview, truncated, bytes, lines, logFile);
    }

    /**
     * The response entry the review page shows for a finished run.
     *
     * @param result the terminal result
     * @return the response, with the Python status translated for the page
     */
    static ReviewResponseEntry toResponse(PythonExecResult result) {
        ReviewStatus status = PythonReviewService.toReviewStatus(result.status());
        return new ReviewResponseEntry(status, result.ok(), summaryFor(result), forResult(result),
                result.comment(), result.durationMs());
    }

    /**
     * One line for the list row: what the run did, and whether it was green.
     *
     * @param result the terminal result
     * @return a short summary
     */
    static String summaryFor(PythonExecResult result) {
        StringBuilder sb = new StringBuilder();
        if (result.exitCode() != null) {
            sb.append("exit ").append(result.exitCode());
        } else {
            sb.append(result.status());
        }
        if (result.expectResults() != null && !result.expectResults().isEmpty()) {
            int met = 0;
            for (PythonExecResult.ExpectResult expectResult : result.expectResults()) {
                if (expectResult.met()) {
                    met++;
                }
            }
            sb.append(", ").append(met).append(" of ").append(result.expectResults().size())
                    .append(" expectations met");
        }
        if (result.timedOut()) {
            sb.append(", timed out");
        }
        return sb.toString();
    }
}
