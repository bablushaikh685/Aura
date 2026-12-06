package com.antigravity.ide;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

public class ToolRegistry {

    public static JSONArray buildToolsSchema() {
        return buildToolsForRole("all");
    }

    public static JSONArray buildToolsForRole(String role) {
        Set<String> allowed = null;
        if ("analyzer".equals(role)) {
            allowed = new HashSet<String>(Arrays.asList("list_files", "read_file", "search_files", "update_plan", "web_search", "browse_page", "fetch_url"));
        } else if ("coder".equals(role)) {
            allowed = new HashSet<String>(Arrays.asList("list_files", "read_file", "write_file", "edit_file", "scaffold_project", "create_artifact"));
        } else if ("worker".equals(role)) {
            allowed = new HashSet<String>(Arrays.asList("list_files", "read_file", "edit_file", "write_file", "delete_file", "run_command", "github_clone", "build_android_apk"));
        } else if ("checker".equals(role)) {
            allowed = new HashSet<String>(Arrays.asList("list_files", "read_file", "search_files", "update_plan", "web_search", "browse_page", "fetch_url"));
        }

        JSONArray tools = new JSONArray();
        try {
            addIfAllowed(tools, allowed, makeTool(
                    "list_files",
                    "List files and directories inside the active project workspace.",
                    new JSONObject()
                            .put("path", prop("string", "Relative directory path (default '.')"))
                            .put("max_depth", prop("integer", "Maximum recursion depth (default 4)")),
                    new String[]{}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "read_file",
                    "Read a text file from the workspace with line numbers.",
                    new JSONObject()
                            .put("path", prop("string", "Relative file path to read"))
                            .put("start_line", prop("integer", "Optional 1-based start line"))
                            .put("end_line", prop("integer", "Optional 1-based end line")),
                    new String[]{"path"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "write_file",
                    "Create a new file or completely overwrite an existing file in the workspace.",
                    new JSONObject()
                            .put("path", prop("string", "Relative file path to write"))
                            .put("content", prop("string", "Full file content")),
                    new String[]{"path", "content"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "edit_file",
                    "Perform an exact search-and-replace edit inside an existing file.",
                    new JSONObject()
                            .put("path", prop("string", "Relative file path to edit"))
                            .put("old_text", prop("string", "Exact existing text block to replace"))
                            .put("new_text", prop("string", "Replacement text block")),
                    new String[]{"path", "old_text", "new_text"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "delete_file",
                    "Delete a file or directory inside the workspace.",
                    new JSONObject()
                            .put("path", prop("string", "Relative path to delete")),
                    new String[]{"path"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "search_files",
                    "Search across workspace files using a text or regex pattern.",
                    new JSONObject()
                            .put("query", prop("string", "Search text or regex pattern"))
                            .put("path", prop("string", "Optional relative subdirectory (default '.')")),
                    new String[]{"query"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "run_command",
                    "Execute a shell command inside the active workspace directory and return stdout, stderr, and exit code.",
                    new JSONObject()
                            .put("command", prop("string", "Shell command to execute via sh -c"))
                            .put("timeout_sec", prop("integer", "Optional timeout in seconds (default 20)")),
                    new String[]{"command"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "update_plan",
                    "Update the visible Antigravity Mission Plan checklist in the IDE.",
                    new JSONObject()
                            .put("title", prop("string", "Short plan title"))
                            .put("steps", new JSONObject()
                                    .put("type", "array")
                                    .put("description", "List of plan step objects with label and status (pending|in_progress|done)")
                                    .put("items", new JSONObject()
                                            .put("type", "object")
                                            .put("properties", new JSONObject()
                                                    .put("label", prop("string", "Step description"))
                                                    .put("status", prop("string", "pending, in_progress, or done"))))),
                    new String[]{"title", "steps"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "create_artifact",
                    "Create a rich visual Artifact in Antigravity's Preview panel (interactive HTML/CSS/JS, Three.js 3D scenes, animated Canvas/WebM videos with play/pause/record controls, Markdown reports, or code).",
                    new JSONObject()
                            .put("title", prop("string", "Artifact title"))
                            .put("artifact_type", prop("string", "Type: html, markdown, or code"))
                            .put("content", prop("string", "Full HTML, Markdown, or code content for the artifact")),
                    new String[]{"title", "artifact_type", "content"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "github_clone",
                    "Clone a GitHub repository (public or private) into a new workspace natively.",
                    new JSONObject()
                            .put("repo", prop("string", "GitHub repo like 'owner/repo' or full https://github.com/owner/repo URL"))
                            .put("branch", prop("string", "Optional branch name (default repo branch)")),
                    new String[]{"repo"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "scaffold_project",
                    "Create a new starter project workspace for Native Android APK, Jetpack Compose, or PHP.",
                    new JSONObject()
                            .put("template", prop("string", "Template type: 'jetpack', 'android_apk', or 'php'"))
                            .put("name", prop("string", "Project folder name")),
                    new String[]{"template", "name"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "fetch_url",
                    "Fetch and read text content from a webpage or documentation URL.",
                    new JSONObject()
                            .put("url", prop("string", "Full https:// URL to fetch")),
                    new String[]{"url"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "build_android_apk",
                    "Compile and sign the active Android project into an installable APK using Termux and deliver an Install APK card directly in chat.",
                    new JSONObject()
                            .put("app_name", prop("string", "Optional output APK name (defaults to workspace name)")),
                    new String[]{}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "save_memory",
                    "Save an important user preference, fact, or project convention into persistent Memory so AURA remembers it across future chats.",
                    new JSONObject()
                            .put("memory", prop("string", "Concise fact or preference to remember")),
                    new String[]{"memory"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "web_search",
                    "Search the live web using AURA's built-in research engine and return top results with URLs and snippets.",
                    new JSONObject()
                            .put("query", prop("string", "Search query")),
                    new String[]{"query"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "browse_page",
                    "Open a URL in AURA's built-in AI Browser and extract its readable text content for research.",
                    new JSONObject()
                            .put("url", prop("string", "Full https:// URL to open and read")),
                    new String[]{"url"}
            ));

            addIfAllowed(tools, allowed, makeTool(
                    "create_document",
                    "Create a real downloadable document file (.pdf, .doc Word file, or .txt) saved to workspace and Downloads with an inline Open button in chat.",
                    new JSONObject()
                            .put("format", prop("string", "File format: 'pdf', 'doc', or 'txt'"))
                            .put("filename", prop("string", "Filename (e.g. 'research_report.pdf', 'notes.doc', 'summary.txt')"))
                            .put("title", prop("string", "Document title heading"))
                            .put("content", prop("string", "Full document body text (supports # headings and - bullets)")),
                    new String[]{"format", "filename", "title", "content"}
            ));
        } catch (JSONException ignored) {
        }
        return tools;
    }

    private static void addIfAllowed(JSONArray arr, Set<String> allowed, JSONObject tool) throws JSONException {
        if (allowed == null) {
            arr.put(tool);
            return;
        }
        String name = tool.getJSONObject("function").getString("name");
        if (allowed.contains(name)) {
            arr.put(tool);
        }
    }

    private static JSONObject prop(String type, String desc) throws JSONException {
        return new JSONObject().put("type", type).put("description", desc);
    }

    private static JSONObject makeTool(String name, String description, JSONObject properties, String[] required)
            throws JSONException {
        JSONArray req = new JSONArray();
        for (String r : required) {
            req.put(r);
        }
        JSONObject params = new JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", req);

        JSONObject fn = new JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", params);

        return new JSONObject()
                .put("type", "function")
                .put("function", fn);
    }
}
