package org.rogmann.mcp2sdk.tools;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import org.rogmann.mcp2sdk.ToolSpecWithState;
import org.rogmann.mcp2sdk.ToolState;
import org.rogmann.mcp2sdk.WorkProject;
import org.rogmann.mcp2sdk.watch.FileChangeWatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MCP tool implementation for editing a file in a project using search-replace.
 * The tool ensures that only allowed projects and safe paths are handled.
 * It supports replacing all occurrences or just the first occurrence.
 */
public class EditFileTool {

    private static final Logger LOGGER = LoggerFactory.getLogger(EditFileTool.class);
    private static final String NAME = "edit_file_tool";

    /** number of characters to display a context in case of a mismatch */
    private static final int CONTEXT_RANGE = 10;

    /** tool state (active-flag, statistics) */
    private final ToolState state;

    private EditFileTool() {
        state = new ToolState();
    }

    /**
     * Creates the synchronous tool specification for editing file content.
     * @return the tool specification and its state
     */
    public static ToolSpecWithState createToolInstance() {
        // Define Input Schema properties
        Map<String, Object> properties = new HashMap<>();

        // Offer the project name if several projects are possible (a filter is set) or
        // if add-on directories are configured (then it is optional).
        if (WorkProject.needsProjectName() || WorkProject.hasAddonDirectories()) {
            Map<String, Object> projectNameProp = new HashMap<>();
            projectNameProp.put("type", "string");
            projectNameProp.put("description", WorkProject.projectNameDescription());
            properties.put("projectName", projectNameProp);
        }

        Map<String, Object> pathInProjectProp = new HashMap<>();
        pathInProjectProp.put("type", "string");
        pathInProjectProp.put("description", "Path of the file relative to the project directory");
        properties.put("pathInProject", pathInProjectProp);

        Map<String, Object> oldStringProp = new HashMap<>();
        oldStringProp.put("type", "string");
        oldStringProp.put("description", "The string to search for in the file");
        properties.put("oldString", oldStringProp);

        Map<String, Object> newStringProp = new HashMap<>();
        newStringProp.put("type", "string");
        newStringProp.put("description", "The string to replace the old string with");
        properties.put("newString", newStringProp);

        Map<String, Object> replaceAllProp = new HashMap<>();
        replaceAllProp.put("type", "boolean");
        replaceAllProp.put("description", "Whether to replace all occurrences (default: false)");
        properties.put("replaceAll", replaceAllProp);

        List<String> requiredFields = List.of("pathInProject", "oldString", "newString");

        JsonSchema inputSchema = new JsonSchema("object", properties, requiredFields, null, null, null);

        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name(NAME)
            .title("Edit File")
            .description("Edits a file in the specified project by searching and replacing text.")
            .inputSchema(inputSchema)
            .build();

        EditFileTool toolImpl = new EditFileTool();

        return new ToolSpecWithState(McpServerFeatures.SyncToolSpecification.builder()
                    .tool(tool)
                    .callHandler(toolImpl::call)
                    .build(),
                toolImpl.state);
    }

    McpSchema.CallToolResult call(McpSyncServerExchange exchange, CallToolRequest request) {
        try {
            // Increment call count
            state.callCount().incrementAndGet();

            Map<String, Object> arguments = request.arguments();

            String projectName = (String) arguments.get("projectName");
            String pathInProject = (String) arguments.get("pathInProject");
            String oldString = (String) arguments.get("oldString");
            String newString = (String) arguments.get("newString");
            Boolean replaceAll = Optional.ofNullable((Boolean) arguments.get("replaceAll")).orElse(false);

            Map<String, Object> result = new HashMap<>();

            // Validate oldString is not empty to prevent infinite loops or unintended behavior
            if (oldString == null || oldString.isEmpty()) {
                LOGGER.warn("EditFileTool called with empty oldString");
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent("oldString cannot be empty")
                        .build();
            }

            // Use a temporary map to capture potential error from WorkProject.lookupProject
            Map<String, Object> tempResult = new HashMap<>();
            WorkProject workProject = (projectName == null || projectName.isBlank())
                    ? WorkProject.lookupProject(tempResult)
                    : WorkProject.lookupProject(projectName, tempResult);

            if (workProject == null) {
                String error = (String) tempResult.get("error");
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent(error != null ? error : "Project not found: " + projectName)
                        .build();
            }

            Path projectDir = workProject.projectDir();

            if (pathInProject == null) {
                LOGGER.error("path in project is missing, base.dir={}, project.name={}, pathInProject={}",
                        workProject.projectBaseDir(), projectName, pathInProject);
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent("Missing path in project")
                        .build();
            }

            Path targetFile = projectDir.resolve(pathInProject).normalize();
            if (!targetFile.startsWith(projectDir)) {
                String errorMsg = "Path traversal detected in pathInProject: " + pathInProject;
                LOGGER.warn("Path traversal attempt detected: " + pathInProject);
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent(errorMsg)
                        .build();
            }

            // A read-only root (an add-on mounted ro, or IDE_PROJECT_ACCESS=ro) refuses the edit
            // before anything is read or compared - "this file is read-only" is the answer, not
            // "no occurrence found".
            try {
                WorkProject.assertWritable(targetFile, NAME);
            } catch (WorkProject.ReadOnlyAccessException e) {
                LOGGER.warn("Refused write into a read-only root: " + targetFile);
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent(e.getMessage())
                        .build();
            }

            if (!Files.exists(targetFile)) {
                String errorMsg = "File does not exist in project " + projectName + ": " + projectDir.relativize(targetFile);
                LOGGER.info("File not found for editing: " + targetFile);
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent(errorMsg)
                        .build();
            }

            if (Files.isDirectory(targetFile)) {
                String errorMsg = "Path refers to a directory, not a file: " + projectDir.relativize(targetFile);
                LOGGER.info("Cannot edit directory: " + targetFile);
                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent(errorMsg)
                        .build();
            }

            try {
                String content = Files.readString(targetFile);
                EditOutcome outcome = computeNewContent(content, oldString, newString, replaceAll);
                String newContent = outcome.newContent();
                int replacements = outcome.replacements();

                if (replacements > 0) {
                    state.callsOk().incrementAndGet();

                    FileChangeWatch.beforeWrite(targetFile, FileChangeWatch.Kind.MODIFIED);
                    Files.writeString(targetFile, newContent);
                    String successMsg = "Successfully replaced " + replacements + " occurrence(s) in file: " + projectDir.relativize(targetFile);
                    LOGGER.info("Successfully edited file: " + targetFile + " (" + replacements + " replacements)");

                    Map<String, Object> structuredContent = new HashMap<>();
                    structuredContent.put("status", "success");
                    structuredContent.put("replacements", replacements);
                    structuredContent.put("message", successMsg);

                    return CallToolResult.builder()
                            .isError(false)
                            .addTextContent(successMsg)
                            .structuredContent(structuredContent)
                            .build();
                } else {
                    // Find longest matching prefix and mismatch details for debugging
                    Map<String, Object> prefixInfo = findLongestPrefix(projectDir, targetFile, content, oldString);
                    String noMatchMsg = (String) prefixInfo.get("message");
                    LOGGER.info("No matches found in file: " + targetFile);

                    Map<String, Object> structuredContent = new HashMap<>();
                    structuredContent.put("status", "success");
                    structuredContent.put("replacements", 0);
                    structuredContent.put("message", noMatchMsg);
                    structuredContent.put("longestPrefixLength", prefixInfo.get("longestPrefixLength"));
                    structuredContent.put("searchedChar", prefixInfo.get("searchedChar"));
                    structuredContent.put("actualChar", prefixInfo.get("actualChar"));
                    structuredContent.put("oldStringContext", prefixInfo.get("oldStringContext"));
                    structuredContent.put("fileContext", prefixInfo.get("fileContext"));

                    return CallToolResult.builder()
                            .isError(false)
                            .addTextContent(noMatchMsg)
                            .structuredContent(structuredContent)
                            .build();
                }
            } catch (IOException e) {
                String errorMsg = "Failed to edit file: " + e.getMessage();
                LOGGER.error("IOException while editing file {}", targetFile, e);

                return CallToolResult.builder()
                        .isError(true)
                        .addTextContent(errorMsg)
                        .build();
            }
        } catch (RuntimeException e) {
            LOGGER.error("Severe error while editing file", e);
            return CallToolResult.builder()
                    .isError(true)
                    .addTextContent("Severe error while file editing")
                    .build();
        }
    }

    /**
     * Finds the longest matching prefix of oldString within the content and
     * collects diagnostic information about the mismatch position.
     * If several positions share the longest prefix length, the earliest one wins.
     * @param projectDir project base directory (for relative paths in the message)
     * @param targetFile target file (for relative paths in the message)
     * @param content file content
     * @param oldString string searched for (guaranteed to have no occurrence in content)
     * @return message and diagnostic fields (longestPrefixLength, searchedChar,
     *     actualChar, oldStringContext, fileContext)
     */
    /** The outcome of applying one search-replace pass to a file content. */
    public record EditOutcome(String newContent, int replacements) {
    }

    /**
     * Applies one search-replace pass to a file content. One source of truth for the
     * replacement: the tool's call path and the ACP ide-diff route (docs/acp.md S5) share
     * this logic — a second copy would be a second truth.
     * @param content    the current file content
     * @param oldString  the string to search for
     * @param newString  the string to replace the old string with
     * @param replaceAll whether to replace all occurrences or just the first
     * @return the new content and the number of replacements (0 when nothing matched)
     */
    public static EditOutcome computeNewContent(String content, String oldString, String newString,
            boolean replaceAll) {
        int replacements = 0;
        String newContent;
        if (replaceAll) {
            // Count occurrences
            int index = 0;
            while ((index = content.indexOf(oldString, index)) != -1) {
                replacements++;
                index += oldString.length();
            }

            if (replacements > 0) {
                newContent = content.replace(oldString, newString);
            } else {
                newContent = content;
            }
        } else {
            // Replace first occurrence only
            int index = content.indexOf(oldString);
            if (index != -1) {
                replacements = 1;
                newContent = content.substring(0, index) + newString + content.substring(index + oldString.length());
            } else {
                newContent = content;
            }
        }
        return new EditOutcome(newContent, replacements);
    }

    private static Map<String, Object> findLongestPrefix(Path projectDir, Path targetFile, String content, String oldString) {
        Map<String, Object> result = new HashMap<>();
        int maxPrefixLength = -1;
        int bestIndex = 0;
        char searchedChar = 0;
        char actualChar = 0;
        int searchedCharUnicode = 0;
        int actualCharUnicode = 0;

        for (int i = 0; i < content.length(); i++) {
            int prefixLen = 0;
            for (int j = 0; j < oldString.length() && (i + j) < content.length(); j++) {
                char oldChar = oldString.charAt(j);
                char contentChar = content.charAt(i + j);

                if (oldChar == contentChar) {
                    prefixLen++;
                } else {
                    // Mismatch found
                    if (prefixLen > maxPrefixLength) {
                        maxPrefixLength = prefixLen;
                        bestIndex = i;
                        searchedChar = oldChar;
                        actualChar = contentChar;
                        searchedCharUnicode = (int) oldChar;
                        actualCharUnicode = (int) contentChar;
                    }
                    break;
                }
            }
            if (prefixLen == oldString.length()) {
                // Full match found (shouldn't happen since indexOf returned -1)
                break;
            }
        }
        int reportedPrefixLength = Math.max(0, maxPrefixLength);

        // The mismatch in the file is at (bestIndex + reportedPrefixLength), the
        // corresponding position in the searched string is (reportedPrefixLength).
        String oldStringContext = contextExcerpt(oldString, reportedPrefixLength);
        String fileContext = contextExcerpt(content, bestIndex + reportedPrefixLength);

        String message = "No occurrences of oldString found in file: " + projectDir.relativize(targetFile) +
            ". Longest matching prefix length: " + reportedPrefixLength +
            ", searched char: " + charDescription(searchedChar) +
            ", actual char: " + charDescription(actualChar) +
            ", context at the mismatch (arrow marks the position): oldString: \"" + oldStringContext +
            "\" | file: \"" + fileContext + "\"";

        result.put("message", message);
        result.put("longestPrefixLength", reportedPrefixLength);
        result.put("searchedChar", charDescription(searchedChar));
        result.put("actualChar", charDescription(actualChar));
        result.put("oldStringContext", oldStringContext);
        result.put("fileContext", fileContext);

        return result;
    }

    /**
     * Builds a single-line context excerpt around the given code-unit position.
     * The position itself is marked with an arrow, up to {@link #CONTEXT_RANGE}
     * characters are shown on each side, clipped by "..." if shortened.
     * Window boundaries are adjusted so that surrogate pairs are not split;
     * non-printable characters (and unpaired surrogates) are escaped as \\uHHHH.
     * @param s string to excerpt from
     * @param pos code-unit index of the marked position (0..s.length())
     * @return context excerpt
     */
    private static String contextExcerpt(String s, int pos) {
        int from = Math.max(0, pos - CONTEXT_RANGE);
        int to = Math.min(s.length(), pos + CONTEXT_RANGE);
        // Do not split surrogate pairs at the window boundaries
        if (from > 0 && from < s.length() && Character.isLowSurrogate(s.charAt(from))) {
            from--;
        }
        if (to < s.length() && to > from && Character.isLowSurrogate(s.charAt(to))) {
            to++; // include the low surrogate together with its high surrogate at (to - 1)
        }
        StringBuilder sb = new StringBuilder();
        if (from > 0) {
            sb.append("...");
        }
        sb.append(escapeNonPrintable(s.substring(from, pos)));
        sb.append('\u2190');
        sb.append(escapeNonPrintable(s.substring(pos, to)));
        if (to < s.length()) {
            sb.append("...");
        }
        return sb.toString();
    }

    /**
     * Escapes characters that would disturb a single-line log/JSON output:
     * ISO-control characters (e.g. newline), U+2028/U+2029 and unpaired
     * surrogates are rendered as \\uHHHH; valid surrogate pairs are kept as-is.
     * @param s input string
     * @return escaped string
     */
    private static String escapeNonPrintable(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                sb.append(c).append(s.charAt(i + 1));
                i++;
            } else if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029' || Character.isSurrogate(c)) {
                sb.append(String.format("\\u%04X", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Describes a character for the diagnostic message: printable characters
     * are shown as-is, non-printable ones and unpaired surrogates as \\uHHHH.
     * @param c character to describe
     * @return description in the form 'c' (U+HHHH)
     */
    private static String charDescription(char c) {
        return "'" + escapeNonPrintable(String.valueOf(c)) + "' (U+" + String.format("%04X", (int) c) + ")";
    }
}
