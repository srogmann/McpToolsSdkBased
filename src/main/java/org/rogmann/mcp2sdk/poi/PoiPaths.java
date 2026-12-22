package org.rogmann.mcp2sdk.poi;

import org.rogmann.mcp2sdk.WorkProject;
import org.rogmann.mcp2sdk.js.JsErrorCode;
import org.rogmann.mcp2sdk.js.JsFileSystem;
import org.rogmann.mcp2sdk.js.JsUserRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * File-path resolution for the POI toolboxes (xlsx/docx/pptx).
 * <p>
 * All three namespaces read and write inside the same project base directory, so they share
 * one rule set - and it is no longer a second one: {@link #resolveSafePath(String)} delegates to
 * {@link JsFileSystem#resolveSafePath(String)}, so a path means the same thing in {@code poi},
 * {@code docx}, {@code pptx} and {@code fs} (same mount syntax, same traversal rules, same
 * symbolic-link check). Two policies for the same question drift apart; the earlier copy here
 * lacked the link check while claiming read-only add-on folders in its javadoc.
 * </p>
 * <p>
 * {@link #assertWritable(Path, String)} is the one place the three toolboxes ask whether the
 * target may be written, translating the shared {@link WorkProject} exception into this package's
 * error type.
 * </p>
 */
public final class PoiPaths {

    private static final Logger LOG = LoggerFactory.getLogger(PoiPaths.class);

    private PoiPaths() {
        // Utility class
    }

    /**
     * Returns the project base directory for file access.
     * <p>
     * The base directory is determined via {@link WorkProject#lookupProject(Map)}.
     * </p>
     * @return the resolved base path
     * @throws PoiUserRuntimeException if {@code IDE_PROJECT_DIR} is not available
     */
    public static Path getBasePath() {
        Map<String, Object> result = new HashMap<>();
        WorkProject workProject = WorkProject.lookupProject(result);
        if (workProject == null) {
            String error = (String) result.get("error");
            throw new PoiUserRuntimeException(
                    "No project base directory available. Ensure IDE_PROJECT_DIR is set. "
                    + (error != null ? error : ""));
        }
        Path projectBaseDir = workProject.projectBaseDir();
        LOG.debug("Using project base directory as POI base path: {}", projectBaseDir);
        return projectBaseDir;
    }

    /**
     * Resolves a file path with the shared rules of {@link JsFileSystem#resolveSafePath(String)}.
     * <p>
     * The exception is translated into this package's type so that a caller of {@code poi},
     * {@code docx} or {@code pptx} sees the same error kind it saw before; the code
     * ({@link JsErrorCode}) travels unchanged.
     * </p>
     * @param filePath relative path (or {@code /addonName/...})
     * @return the resolved absolute path
     * @throws PoiUserRuntimeException if the path is invalid or outside the permitted directory
     */
    public static Path resolveSafePath(String filePath) {
        try {
            return JsFileSystem.resolveSafePath(filePath);
        } catch (JsUserRuntimeException e) {
            throw new PoiUserRuntimeException(e.getCode(), e.getMessage(), e);
        }
    }

    /**
     * Refuses a write into a read-only root.
     * <p>
     * The single seam for all three POI toolboxes: the shared decision lives in
     * {@link WorkProject#assertWritable(Path, String)}, the error type is this package's
     * ({@link PoiUserRuntimeException} carries {@link JsErrorCode#READ_ONLY}).
     * </p>
     * @param path the already resolved path that is about to be written
     * @param operation the refusing call, e.g. {@code poi.save}
     * @throws PoiUserRuntimeException with code {@code READ_ONLY} if the root is read-only
     */
    public static void assertWritable(Path path, String operation) {
        try {
            WorkProject.assertWritable(path, operation);
        } catch (WorkProject.ReadOnlyAccessException e) {
            throw new PoiUserRuntimeException(JsErrorCode.READ_ONLY, e.getMessage(), e);
        }
    }
}
