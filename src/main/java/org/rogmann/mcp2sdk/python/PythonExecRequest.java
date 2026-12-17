package org.rogmann.mcp2sdk.python;

import java.util.List;

/**
 * Immutable Python execution request of the four-eyes approval workflow.
 * <p>
 * A request is created when the LLM calls {@code python.exec(...)}/
 * {@code python.submit(...)} and is shown to the human reviewer in the web UI
 * ({@code /review}). The approval binds to the tuple (script, sha256, argv, cwd,
 * write targets, expectations): the SHA-256 is computed at submission time and
 * verified again immediately before execution - if the file changed in between,
 * the approval is void.
 * </p>
 *
 * @param id unique request id (also the name of the run directory
 *           {@code runs/python-exec/<id>/})
 * @param scriptPath script path relative to the project base directory
 * @param scriptSha256 SHA-256 (lowercase hex) of the script content at submission time
 * @param argv arguments passed to the script (the script path itself is not part of argv)
 * @param cwd working directory of the process (project-relative, "." for the base)
 * @param writeTargets declared write targets (displayed to the reviewer; informational in Wurf 1)
 * @param expect declared expectations, checked after the run (at least one is mandatory)
 * @param reason free-text justification shown to the reviewer
 * @param timeoutSeconds process timeout in seconds
 * @param waitSeconds how long a blocking {@code python.exec} waits for the decision
 * @param submittedAt ISO-8601 submission timestamp
 */
public record PythonExecRequest(
        String id,
        String scriptPath,
        String scriptSha256,
        List<String> argv,
        String cwd,
        List<String> writeTargets,
        List<String> expect,
        String reason,
        int timeoutSeconds,
        int waitSeconds,
        String submittedAt) {
}
