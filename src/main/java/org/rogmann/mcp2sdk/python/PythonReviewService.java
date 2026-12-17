package org.rogmann.mcp2sdk.python;

import org.rogmann.mcp2sdk.review.ReviewEntry;
import org.rogmann.mcp2sdk.review.ReviewPersistenceType;
import org.rogmann.mcp2sdk.review.ReviewResponseEntry;
import org.rogmann.mcp2sdk.review.ReviewService;
import org.rogmann.mcp2sdk.review.ReviewStatus;

/**
 * The review-side identity of the Python execution workflow.
 * <p>
 * {@link PythonExecReviewService} keeps everything it has always kept - its request map, its
 * approval-window reaper, the run directory {@code runs/python-exec/<id>/} with its artifact files,
 * and the JavaScript API the model reads ({@code python.exec/submit/status/result/renew} with the
 * status strings {@code executed}, {@code hashMismatch}, {@code execError}). That service cannot
 * implement {@link ReviewService} directly: its {@code renewPending(..)} returns a
 * {@link PythonExecReviewService.RequestEntry} while the interface promises a
 * {@link ReviewStatus}, and changing either side would break callers the model depends on. This
 * adapter is the translation instead: stateless, delegating, and the only place that maps
 * Python's status strings onto the shared {@link ReviewStatus} vocabulary.
 * </p>
 * <p>
 * The requests themselves reach the review list through
 * {@link PythonExecReviewService#submit}: the service builds a {@link ReviewEntry} for every
 * request and hands over <em>the same object</em> it keeps in its own map, so there is one status
 * per request, not two.
 * </p>
 */
public final class PythonReviewService implements ReviewService {

    /** Tool id as it appears in the review list. */
    public static final String TOOL_ID = "python.exec";

    /**
     * Readable tool name for the review UI.
     * The UI is English throughout (the project is published on GitHub); a tool that wants to show
     * its own Fachsprache in attribute labels still can - this is the page heading, not a label.
     */
    public static final String TOOL_TITLE = "Python execution";

    /** Singleton (the JS module bridge is not Spring-managed, same reason as the service itself). */
    private static final PythonReviewService INSTANCE = new PythonReviewService();

    private PythonReviewService() {
        // Singleton
    }

    /**
     * @return the shared adapter
     */
    public static PythonReviewService getInstance() {
        return INSTANCE;
    }

    @Override
    public String getToolId() {
        return TOOL_ID;
    }

    @Override
    public String getToolTitle() {
        return TOOL_TITLE;
    }

    @Override
    public ReviewPersistenceType defaultPersistence() {
        return ReviewPersistenceType.FILESYSTEM;
    }

    /**
     * Submissions go through {@link PythonExecReviewService#submit}, which owns the id, the run
     * directory and the artifacts. Creating a request here instead would allocate a second run
     * directory beside the Python one.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    public ReviewEntry submit(ReviewEntry entry) {
        throw new UnsupportedOperationException("python.exec submits through "
                + "PythonExecReviewService.submit(...); that call also creates the review entry.");
    }

    /**
     * Results are recorded by the execution path in {@link PythonExecReviewService}, which mirrors
     * them onto the review entry - reporting them a second time here would fight the first writer.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    public void submitResult(ReviewEntry entry, ReviewResponseEntry response) {
        throw new UnsupportedOperationException("python.exec reports results through its "
                + "execution path (PythonExecReviewService), which mirrors them onto the entry.");
    }

    /**
     * Expires a request through the Python service rather than through the shared store.
     * <p>
     * The store's generic path would move the review entry to {@code EXPIRED} and leave the
     * service's own map holding {@code "pending"} - two truths about one request, and the reason
     * this tool owns its transitions: they carry the approval-window bookkeeping, the
     * {@code decision.txt} write and the wake-up of a blocked caller along with the state change.
     * </p>
     *
     * @param id the request id
     * @return true if the request was pending and is now expired
     */
    @Override
    public boolean expireIfPending(String id) {
        return PythonExecReviewService.getInstance().expireIfPending(id);
    }

    /**
     * Re-arms an expired request under the same id and delegates to the service, which enforces its
     * own rules (denial is final, at most 5 re-arms, a changed script is refused). The service's
     * exceptions reach the caller unchanged - they are the model's protocol from
     * {@code python.renew(..)}, not the review page's.
     *
     * @param id          the request id
     * @param waitSeconds new window in seconds, null to keep the previous one
     * @param note        why the model asks again
     * @return the status the request has now
     */
    @Override
    public ReviewStatus renewPending(String id, Integer waitSeconds, String note) {
        PythonExecReviewService.RequestEntry entry =
                PythonExecReviewService.getInstance().renewPending(id, waitSeconds, note);
        return toReviewStatus(entry.status);
    }

    // ========================================================================
    // The one status mapping of this tool
    // ========================================================================

    /**
     * Maps a Python status string onto the shared vocabulary.
     * <p>
     * The strings stay what they are - they are written to {@code result.yaml} and
     * {@code decision.txt} and returned to the LLM, where tests and the model's own documentation
     * pin them. The enum is what the review page shows. Having both is only safe because the
     * translation lives here, at exactly one place, and the request carries one state that is
     * written through one method ({@code RequestEntry.setStatus}).
     * </p>
     *
     * @param pythonStatus the status string used by the Python workflow
     * @return the shared status; an unknown string maps to {@link ReviewStatus#ERROR}
     */
    public static ReviewStatus toReviewStatus(String pythonStatus) {
        if (pythonStatus == null) {
            return ReviewStatus.ERROR;
        }
        switch (pythonStatus) {
            case "pending":
                return ReviewStatus.PENDING;
            case "approved":
                return ReviewStatus.APPROVED;
            case "executing":
                return ReviewStatus.RUNNING;
            case "executed":
                return ReviewStatus.COMPLETED;
            case "denied":
                return ReviewStatus.DENIED;
            case "expired":
                return ReviewStatus.EXPIRED;
            case "hashMismatch":
                return ReviewStatus.VOIDED;
            case "execError":
                return ReviewStatus.ERROR;
            default:
                return ReviewStatus.ERROR;
        }
    }
}
