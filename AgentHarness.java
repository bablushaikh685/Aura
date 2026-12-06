package com.antigravity.ide;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class AgentHarness {

    public interface EventSink {
        void emit(String type, JSONObject data);
    }

    private static class PendingApproval {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile boolean approved = false;
    }

    private final ConfigStore configStore;
    private final WorkspaceManager workspaceManager;
    private final UtilityManager utilityManager;
    private final MemoryStore memoryStore;
    private final BrowserResearchManager browserManager;
    private final DocumentGenerator documentGenerator;
    private final McpManager mcpManager;
    private volatile boolean apkBuiltThisTurn = false;
    private volatile boolean artifactBuiltThisTurn = false;
    private final EventSink sink;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final JSONArray history = new JSONArray();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final Map<String, PendingApproval> pendingApprovals = new ConcurrentHashMap<String, PendingApproval>();
    private volatile String lastUserPrompt = "";

    public AgentHarness(ConfigStore configStore, WorkspaceManager workspaceManager,
                        UtilityManager utilityManager, MemoryStore memoryStore,
                        BrowserResearchManager browserManager, DocumentGenerator documentGenerator,
                        McpManager mcpManager, EventSink sink) {
        this.configStore = configStore;
        this.workspaceManager = workspaceManager;
        this.utilityManager = utilityManager;
        this.memoryStore = memoryStore;
        this.browserManager = browserManager;
        this.documentGenerator = documentGenerator;
        this.mcpManager = mcpManager;
        this.sink = sink;
    }

    public boolean isRunning() {
        return running.get();
    }

    public void stop() {
        cancelled.set(true);
        for (PendingApproval p : pendingApprovals.values()) {
            p.approved = false;
            p.latch.countDown();
        }
        pendingApprovals.clear();
    }

    private JSONArray buildCompactedSnapshot(JSONArray source) throws JSONException {
        String mode = configStore.getTokenMode();
        int keepRecent = ConfigStore.MODE_LITE.equals(mode) ? 4
                : (ConfigStore.MODE_MAX.equals(mode) ? 10
                : (ConfigStore.MODE_ULTRA_CODE.equals(mode) ? 14 : 6));
        int maxOlderChars = ConfigStore.MODE_LITE.equals(mode) ? 550
                : (ConfigStore.MODE_MAX.equals(mode) ? 1600
                : (ConfigStore.MODE_ULTRA_CODE.equals(mode) ? 2400 : 950));
        JSONArray out = new JSONArray();
        int len = source.length();
        int keepFullFrom = Math.max(1, len - keepRecent);
        for (int i = 0; i < len; i++) {
            JSONObject orig = source.getJSONObject(i);
            JSONObject copy = new JSONObject(orig.toString());
            if (i < keepFullFrom && "tool".equals(copy.optString("role"))) {
                String content = copy.optString("content", "");
                if (content.length() > maxOlderChars) {
                    copy.put("content", content.substring(0, maxOlderChars) + "\n... [compacted for " + mode + " mode]");
                }
            }
            out.put(copy);
        }
        return out;
    }

    private void sanitizeHistoryUnlocked() {
        for (int i = history.length() - 1; i >= 0; i--) {
            JSONObject m = history.optJSONObject(i);
            if (m != null && "assistant".equals(m.optString("role")) && m.has("tool_calls")) {
                JSONArray tcs = m.optJSONArray("tool_calls");
                int expected = tcs != null ? tcs.length() : 0;
                int found = 0;
                for (int j = i + 1; j < history.length(); j++) {
                    JSONObject nxt = history.optJSONObject(j);
                    if (nxt != null && "tool".equals(nxt.optString("role"))) found++;
                    else break;
                }
                if (found < expected) {
                    while (history.length() > i) {
                        history.remove(history.length() - 1);
                    }
                }
            }
        }
    }

    public void restoreConversation(JSONArray transcript) {
        stop();
        synchronized (history) {
            while (history.length() > 0) {
                history.remove(0);
            }
            try {
                history.put(new JSONObject().put("role", "system").put("content", buildSystemPrompt()));
                if (transcript != null) {
                    for (int i = 0; i < transcript.length(); i++) {
                        JSONObject m = transcript.optJSONObject(i);
                        if (m != null && m.has("role") && m.has("content")) {
                            String role = m.optString("role");
                            if ("user".equals(role) || "assistant".equals(role)) {
                                history.put(new JSONObject()
                                        .put("role", role)
                                        .put("content", m.optString("content")));
                            }
                        }
                    }
                }
            } catch (JSONException ignored) {
            }
        }
    }

    public void clearSession() {
        stop();
        synchronized (history) {
            while (history.length() > 0) {
                history.remove(0);
            }
        }
        emitSimple("session_cleared", new JSONObject());
    }

    public void resolveApproval(String approvalId, boolean approved) {
        PendingApproval p = pendingApprovals.remove(approvalId);
        if (p != null) {
            p.approved = approved;
            p.latch.countDown();
        }
    }

    public void submitUserPrompt(final String userPrompt, final String activeFilePath) {
        submitUserPrompt(userPrompt, activeFilePath, null);
    }

    public void rewindToUserTurn(int userIndex) {
        stop();
        synchronized (history) {
            int seenUsers = 0;
            int cutAt = history.length();
            for (int i = 0; i < history.length(); i++) {
                JSONObject m = history.optJSONObject(i);
                if (m != null && "user".equals(m.optString("role"))) {
                    if (seenUsers == userIndex) {
                        cutAt = i;
                        break;
                    }
                    seenUsers++;
                }
            }
            while (history.length() > cutAt) {
                history.remove(history.length() - 1);
            }
        }
    }

    public void submitUserPrompt(final String userPrompt, final String activeFilePath, final String imageDataUrl) {
        if (running.get()) {
            emitError("Agent is already running.");
            return;
        }
        final String apiKey = configStore.getActiveApiKey();
        final String prov = configStore.getProvider();
        if ((apiKey == null || apiKey.trim().isEmpty()) && !ConfigStore.PROVIDER_OLLAMA.equals(prov)) {
            emitError("API key is not configured for " + prov
                    + ". Open Settings -> API Integrations to add your key (or select OpenCode Zen for free models).");
            return;
        }
        if (userPrompt != null && !userPrompt.trim().isEmpty()) {
            lastUserPrompt = userPrompt.trim();
        }

        running.set(true);
        cancelled.set(false);
        apkBuiltThisTurn = false;
        artifactBuiltThisTurn = false;

        executor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    String enrichedPrompt = enrichWithAutoGithub(userPrompt);
                    if (configStore.isSwarmMode() && !ConfigStore.PERM_PLAN.equals(configStore.getPermissionPreset()) && enrichedPrompt != null && !enrichedPrompt.trim().isEmpty()) {
                        runSwarmPipeline(enrichedPrompt, activeFilePath);
                    } else {
                        runSingleAgentLoop(enrichedPrompt, activeFilePath, imageDataUrl);
                    }
                } catch (Exception e) {
                    emitError(e.getMessage() != null ? e.getMessage() : e.toString());
                } finally {
                    running.set(false);
                    emitSimple("agent_done", new JSONObject());
                }
            }
        });
    }

    private String enrichWithAutoGithub(String prompt) {
        if (prompt == null || prompt.trim().isEmpty() || !configStore.isPluginGithubAuto()) return prompt;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("https?://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
                .matcher(prompt);
        if (m.find()) {
            String url = m.group(0);
            emitStatus("Analyzing GitHub repository…");
            String summary = utilityManager.fetchGithubRepoSummary(url);
            if (summary != null && !summary.isEmpty()) {
                return prompt + "\n\n" + summary;
            }
        }
        return prompt;
    }

    /**
     * SWARM MODE: Divides the active model into 4 specialized agents:
     * 1) Analyzer (architecture & codebase scan)
     * 2) Coder (implementation & artifacts)
     * 3) Worker (commands, builds, verification runs)
     * 4) Checker (deep QA audit & final verified response)
     */
    private void runSwarmPipeline(String userPrompt, String activeFilePath) throws Exception {
        int maxTokens = configStore.computeMaxTokens(userPrompt);
        String ctxPrefix = (activeFilePath != null && !activeFilePath.trim().isEmpty())
                ? "[Active editor file: " + activeFilePath + "]\n\n" : "";

        // Stage 1: Analyzer
        emitSwarmStage("analyzer", "running", "Analyzing request & workspace");
        String analysis = runScopedSubAgent(
                "analyzer",
                "Analyzer",
                buildSwarmRolePrompt("Analyzer",
                        "Inspect the workspace files, analyze requirements, and output a concise concrete engineering blueprint "
                                + "(files to create/edit, architecture, edge cases). Call update_plan with clear steps."),
                ctxPrefix + userPrompt,
                4,
                Math.min(maxTokens, 6144),
                false
        );
        if (cancelled.get()) return;
        emitSwarmStage("analyzer", "done", "Blueprint ready");

        // Stage 2: Coder
        emitSwarmStage("coder", "running", "Writing & editing code");
        String codingSummary = runScopedSubAgent(
                "coder",
                "Coder",
                buildSwarmRolePrompt("Coder",
                        "Implement the Analyzer's blueprint cleanly using write_file, edit_file, scaffold_project, or create_artifact. "
                                + "Write complete, bug-free, production-ready code without placeholders."),
                "User request:\n" + userPrompt + "\n\nAnalyzer blueprint:\n" + analysis,
                6,
                maxTokens,
                false
        );
        if (cancelled.get()) return;
        emitSwarmStage("coder", "done", "Code implemented");

        // Stage 3: Worker
        emitSwarmStage("worker", "running", "Running checks & tasks");
        String workerReport = runScopedSubAgent(
                "worker",
                "Worker",
                buildSwarmRolePrompt("Worker",
                        "Verify the files created/edited by the Coder, run any needed shell syntax/build checks via run_command, "
                                + "and fix any immediate defects."),
                "User request:\n" + userPrompt + "\n\nCoder summary:\n" + codingSummary,
                4,
                Math.min(maxTokens, 6144),
                false
        );
        if (cancelled.get()) return;
        emitSwarmStage("worker", "done", "Tasks executed");

        // Stage 4: Checker (Final verified answer streamed to user)
        emitSwarmStage("checker", "running", "Auditing & verifying final answer");
        String finalAnswer = runScopedSubAgent(
                "checker",
                "Checker",
                buildSwarmRolePrompt("Checker",
                        "Audit the workspace changes and Worker results against the user's original request. "
                                + "Double-check for any bugs, missing details, or broken logic. Update the plan to mark completed items, "
                                + "then deliver the final verified, concise response to the user."),
                "User request:\n" + userPrompt
                        + "\n\nAnalyzer:\n" + analysis
                        + "\n\nCoder:\n" + codingSummary
                        + "\n\nWorker:\n" + workerReport,
                3,
                maxTokens,
                true
        );
        if (cancelled.get()) return;
        emitSwarmStage("checker", "done", "Verified");

        // Record summary into main conversation history so follow-ups have context
        synchronized (history) {
            if (history.length() == 0) {
                JSONObject sys = new JSONObject();
                sys.put("role", "system");
                sys.put("content", buildSystemPrompt());
                history.put(sys);
            }
            history.put(new JSONObject().put("role", "user").put("content", userPrompt));
            history.put(new JSONObject().put("role", "assistant").put("content", finalAnswer));
        }
    }

    private String runScopedSubAgent(
            String roleKey,
            String roleLabel,
            String systemPrompt,
            String taskInput,
            int maxRoleSteps,
            int maxTokens,
            boolean streamToUser
    ) throws Exception {
        JSONArray localHistory = new JSONArray();
        localHistory.put(new JSONObject().put("role", "system").put("content", systemPrompt));
        localHistory.put(new JSONObject().put("role", "user").put("content", taskInput));

        JSONArray roleTools = ToolRegistry.buildToolsForRole(roleKey);
        String lastText = "";

        for (int step = 1; step <= maxRoleSteps; step++) {
            if (cancelled.get()) return lastText;
            if (step > 1) sleepQuiet(1100);

            final String turnId = "swarm_" + roleKey + "_" + UUID.randomUUID().toString().substring(0, 6);
            if (streamToUser) {
                JSONObject startPayload = new JSONObject();
                startPayload.put("turnId", turnId);
                startPayload.put("step", step);
                startPayload.put("role", roleLabel);
                startPayload.put("model", configStore.getActiveModel());
                emitSimple("assistant_turn_start", startPayload);
            }

            LlmClient.CompletionResult res = LlmClient.chatCompletion(
                    configStore.getProvider(),
                    configStore.getActiveBaseUrl(),
                    configStore.getActiveApiKey(),
                    configStore.getActiveModel(),
                    localHistory,
                    roleTools,
                    configStore.getTemperature(),
                    maxTokens,
                    cancelled,
                    new LlmClient.StreamListener() {
                        @Override
                        public void onContentDelta(String delta) {
                            if (!streamToUser) return;
                            try {
                                emitSimple("assistant_delta", new JSONObject().put("turnId", turnId).put("delta", delta));
                            } catch (JSONException ignored) {
                            }
                        }

                        @Override
                        public void onReasoningDelta(String delta) {
                            if (!streamToUser) return;
                            try {
                                emitSimple("reasoning_delta", new JSONObject().put("turnId", turnId).put("delta", delta));
                            } catch (JSONException ignored) {
                            }
                        }

                        @Override
                        public void onRetryWait(int attempt, int maxRetries, int waitSec, String reason) {
                            emitStatus(roleLabel + ": " + reason + " · retrying in " + waitSec + "s");
                        }
                    }
            );

            if (streamToUser) {
                emitSimple("assistant_turn_end", new JSONObject().put("turnId", turnId).put("verified", true));
            }
            if (cancelled.get()) return lastText;

            if (res.content != null && !res.content.trim().isEmpty()) {
                lastText = res.content;
            }

            JSONObject assistantMsg = new JSONObject();
            assistantMsg.put("role", "assistant");
            assistantMsg.put("content", res.content.isEmpty() ? JSONObject.NULL : res.content);
            if (!res.toolCalls.isEmpty()) {
                JSONArray tcArr = new JSONArray();
                for (LlmClient.ToolCall tc : res.toolCalls) {
                    JSONObject fn = new JSONObject();
                    fn.put("name", tc.name);
                    fn.put("arguments", tc.arguments == null || tc.arguments.isEmpty() ? "{}" : tc.arguments);
                    tcArr.put(new JSONObject().put("id", tc.id).put("type", "function").put("function", fn));
                }
                assistantMsg.put("tool_calls", tcArr);
            }
            localHistory.put(assistantMsg);

            if (res.toolCalls.isEmpty()) {
                return lastText;
            }

            for (LlmClient.ToolCall tc : res.toolCalls) {
                if (cancelled.get()) return lastText;
                String toolResult = executeToolCall(tc);
                localHistory.put(new JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", tc.id)
                        .put("name", tc.name)
                        .put("content", toolResult));
            }
        }
        return lastText;
    }

    private void runSingleAgentLoop(String userPrompt, String activeFilePath, String imageDataUrl) throws Exception {
        synchronized (history) {
            if (history.length() == 0) {
                JSONObject sys = new JSONObject();
                sys.put("role", "system");
                sys.put("content", buildSystemPrompt());
                history.put(sys);
            } else {
                // Keep system prompt synced with any newly updated Custom Instructions or Token Mode
                history.getJSONObject(0).put("content", buildSystemPrompt());
            }
            if (userPrompt != null && !userPrompt.trim().isEmpty()) {
                String enriched = userPrompt;
                if (activeFilePath != null && !activeFilePath.trim().isEmpty()) {
                    enriched = "[Active editor file: " + activeFilePath + "]\n\n" + enriched;
                }
                String activeInst = configStore.getCustomInstructions();
                if (activeInst != null && !activeInst.isEmpty()) {
                    enriched = "[STRICTLY FOLLOW THESE USER INSTRUCTIONS: " + activeInst + "]\n\n" + enriched;
                }
                JSONObject userMsg = new JSONObject();
                userMsg.put("role", "user");
                if (imageDataUrl != null && imageDataUrl.startsWith("data:image/")) {
                    JSONArray parts = new JSONArray();
                    parts.put(new JSONObject().put("type", "text").put("text", enriched));
                    parts.put(new JSONObject().put("type", "image_url")
                            .put("image_url", new JSONObject().put("url", imageDataUrl)));
                    userMsg.put("content", parts);
                } else {
                    userMsg.put("content", enriched);
                }
                history.put(userMsg);
            }
        }

        boolean isPlanMode = ConfigStore.PERM_PLAN.equals(configStore.getPermissionPreset());
        JSONArray tools = isPlanMode ? ToolRegistry.buildToolsForRole("analyzer") : ToolRegistry.buildToolsSchema();
        if (!isPlanMode && mcpManager != null) { mcpManager.appendEnabledToolsToSchema(tools); }
        int maxSteps = configStore.getMaxSteps();
        int maxTokens = configStore.computeMaxTokens(lastUserPrompt);

        for (int step = 1; step <= maxSteps; step++) {
            if (cancelled.get()) {
                emitStatus("Stopped");
                return;
            }
            if (step > 1) sleepQuiet(1100);

            final String turnId = "turn_" + UUID.randomUUID().toString().substring(0, 8);
            JSONObject startPayload = new JSONObject();
            startPayload.put("turnId", turnId);
            startPayload.put("step", step);
            startPayload.put("provider", configStore.getProvider());
            startPayload.put("model", configStore.getActiveModel());
            emitSimple("assistant_turn_start", startPayload);

            JSONArray snapshot;
            synchronized (history) {
                sanitizeHistoryUnlocked();
                snapshot = buildCompactedSnapshot(history);
            }

            LlmClient.CompletionResult res = LlmClient.chatCompletion(
                    configStore.getProvider(),
                    configStore.getActiveBaseUrl(),
                    configStore.getActiveApiKey(),
                    configStore.getActiveModel(),
                    snapshot,
                    tools,
                    configStore.getTemperature(),
                    maxTokens,
                    cancelled,
                    new LlmClient.StreamListener() {
                        @Override
                        public void onContentDelta(String delta) {
                            try {
                                emitSimple("assistant_delta", new JSONObject().put("turnId", turnId).put("delta", delta));
                            } catch (JSONException ignored) {
                            }
                        }

                        @Override
                        public void onReasoningDelta(String delta) {
                            try {
                                emitSimple("reasoning_delta", new JSONObject().put("turnId", turnId).put("delta", delta));
                            } catch (JSONException ignored) {
                            }
                        }

                        @Override
                        public void onRetryWait(int attempt, int maxRetries, int waitSec, String reason) {
                            emitStatus(reason + " · retrying in " + waitSec + "s (" + attempt + "/" + maxRetries + ")");
                        }
                    }
            );

            emitSimple("assistant_turn_end", new JSONObject().put("turnId", turnId).put("finishReason", res.finishReason));
            if (cancelled.get()) return;

            JSONObject assistantMsg = new JSONObject();
            assistantMsg.put("role", "assistant");
            assistantMsg.put("content", res.content.isEmpty() ? JSONObject.NULL : res.content);
            if (!res.toolCalls.isEmpty()) {
                JSONArray tcArr = new JSONArray();
                for (LlmClient.ToolCall tc : res.toolCalls) {
                    JSONObject fn = new JSONObject();
                    fn.put("name", tc.name);
                    fn.put("arguments", tc.arguments == null || tc.arguments.isEmpty() ? "{}" : tc.arguments);
                    tcArr.put(new JSONObject().put("id", tc.id).put("type", "function").put("function", fn));
                }
                assistantMsg.put("tool_calls", tcArr);
            }
            synchronized (history) {
                history.put(assistantMsg);
            }

            if (res.toolCalls.isEmpty()) {
                if (isPlanMode) {
                    emitSimple("plan_ready_to_execute", new JSONObject());
                } else if (configStore.isVerifyAnswer() && res.content != null && res.content.trim().length() > 140 && !cancelled.get()) {
                    runPostThinkingVerification(turnId, res.content, Math.min(maxTokens, 4096));
                }
                return;
            }

            for (LlmClient.ToolCall tc : res.toolCalls) {
                if (cancelled.get()) {
                    emitStatus("Stopped");
                    return;
                }
                String toolResult = executeToolCall(tc);
                JSONObject toolMsg = new JSONObject();
                toolMsg.put("role", "tool");
                toolMsg.put("tool_call_id", tc.id);
                toolMsg.put("name", tc.name);
                toolMsg.put("content", toolResult);
                synchronized (history) {
                    history.put(toolMsg);
                }
            }
        }

        emitStatus("Reached max agent steps (" + maxSteps + ").");
    }

    /**
     * Rechecks and verifies the drafted answer after thinking finishes.
     * If corrections are needed, updates the displayed message cleanly; otherwise marks Verified.
     */
    private void runPostThinkingVerification(String turnId, String draftAnswer, int maxTokens) {
        try {
            emitSimple("verify_start", new JSONObject().put("turnId", turnId));
            sleepQuiet(900);
            JSONArray verifyMsgs = new JSONArray();
            verifyMsgs.put(new JSONObject().put("role", "system").put("content",
                    "You are a strict technical verifier. Review the assistant's draft answer against the user's request and custom instructions (" + configStore.getCustomInstructions() + "). "
                            + "If it is accurate, complete, and bug-free, reply with exactly: VERIFIED_OK\n"
                            + "If you find any factual error, bug, or missing requirement, reply with the corrected, clean final answer directly (no preamble)."));
            verifyMsgs.put(new JSONObject().put("role", "user").put("content",
                    "User request:\n" + lastUserPrompt + "\n\nDraft answer:\n" + draftAnswer));

            LlmClient.CompletionResult check = LlmClient.chatCompletion(
                    configStore.getProvider(),
                    configStore.getActiveBaseUrl(),
                    configStore.getActiveApiKey(),
                    configStore.getActiveModel(),
                    verifyMsgs,
                    null,
                    0.1,
                    maxTokens,
                    cancelled,
                    null
            );

            if (cancelled.get()) return;
            String out = check.content == null ? "" : check.content.trim();
            JSONObject done = new JSONObject();
            done.put("turnId", turnId);
            if (!out.isEmpty() && !out.startsWith("VERIFIED_OK")) {
                done.put("revisedContent", out);
            }
            emitSimple("verify_done", done);
        } catch (Exception ignored) {
            try {
                emitSimple("verify_done", new JSONObject().put("turnId", turnId));
            } catch (JSONException ignored2) {
            }
        }
    }

    private String executeToolCall(LlmClient.ToolCall tc) {
        JSONObject args;
        try {
            args = new JSONObject(tc.arguments == null || tc.arguments.trim().isEmpty() ? "{}" : tc.arguments);
        } catch (JSONException e) {
            return "Invalid JSON arguments for " + tc.name + ": " + e.getMessage();
        }

        try {
            JSONObject callEvent = new JSONObject();
            callEvent.put("id", tc.id);
            callEvent.put("name", tc.name);
            callEvent.put("args", args);
            emitSimple("tool_call_start", callEvent);
        } catch (JSONException ignored) {
        }

        if (ConfigStore.PERM_PLAN.equals(configStore.getPermissionPreset())) {
            boolean allowedInPlan = "list_files".equals(tc.name)
                    || "read_file".equals(tc.name)
                    || "search_files".equals(tc.name)
                    || "update_plan".equals(tc.name)
                    || "save_memory".equals(tc.name)
                    || "fetch_url".equals(tc.name) || "web_search".equals(tc.name) || "browse_page".equals(tc.name);
            if (!allowedInPlan) {
                String blocked = "Blocked in Plan Mode (read-only). Present your plan to the user first; do not modify files or run commands until the user approves.";
                emitToolResult(tc.id, tc.name, false, blocked);
                return blocked;
            }
        }

        if (needsApproval(tc.name)) {
            boolean approved = requestUserApproval(tc, args);
            if (!approved) {
                emitToolResult(tc.id, tc.name, false, "Rejected by user.");
                return "Tool execution rejected by user.";
            }
        }

        try {
            String output;
            boolean workspaceMutated = false;
            String changedPath = null;

            if ("list_files".equals(tc.name)) {
                String path = args.optString("path", ".");
                int depth = args.optInt("max_depth", 4);
                JSONArray tree = workspaceManager.listTree(path, depth);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < tree.length(); i++) {
                    JSONObject item = tree.getJSONObject(i);
                    sb.append(item.optBoolean("isDir") ? "[DIR]  " : "[FILE] ")
                            .append(item.optString("path")).append("\n");
                }
                output = sb.length() == 0 ? "(empty directory)" : sb.toString();

            } else if ("read_file".equals(tc.name)) {
                String path = args.getString("path");
                int start = args.optInt("start_line", 1);
                int end = args.optInt("end_line", 0);
                output = workspaceManager.readFileNumbered(path, start, end);

            } else if ("write_file".equals(tc.name)) {
                String path = args.getString("path");
                String content = args.optString("content", "");
                String diff = workspaceManager.writeFile(path, content);
                workspaceMutated = true;
                changedPath = path;
                apkBuiltThisTurn = false;
        artifactBuiltThisTurn = false;
                output = "Wrote " + path + "\n" + diff;

            } else if ("edit_file".equals(tc.name)) {
                String path = args.getString("path");
                String oldText = args.getString("old_text");
                String newText = args.optString("new_text", "");
                String diff = workspaceManager.editFile(path, oldText, newText);
                workspaceMutated = true;
                changedPath = path;
                apkBuiltThisTurn = false;
        artifactBuiltThisTurn = false;
                output = "Edited " + path + "\n" + diff;

            } else if ("delete_file".equals(tc.name)) {
                String path = args.getString("path");
                boolean ok = workspaceManager.deleteFile(path);
                workspaceMutated = ok;
                output = ok ? "Deleted " + path : "Path not found: " + path;

            } else if ("search_files".equals(tc.name)) {
                String query = args.getString("query");
                String path = args.optString("path", ".");
                output = workspaceManager.searchFiles(query, path);

            } else if ("run_command".equals(tc.name)) {
                String cmd = args.getString("command");
                int timeout = args.optInt("timeout_sec", 20);
                output = runShellCommand(cmd, timeout);
                workspaceMutated = true;

            } else if ("update_plan".equals(tc.name)) {
                JSONObject planPayload = new JSONObject();
                planPayload.put("title", args.optString("title", "Mission Plan"));
                planPayload.put("steps", args.optJSONArray("steps") != null ? args.optJSONArray("steps") : new JSONArray());
                emitSimple("plan_updated", planPayload);
                output = "Mission plan updated.";

            } else if ("create_artifact".equals(tc.name)) {
                JSONObject art = new JSONObject();
                art.put("id", "art_" + System.currentTimeMillis());
                art.put("title", args.optString("title", "Artifact"));
                art.put("type", args.optString("artifact_type", "html"));
                art.put("content", args.optString("content", ""));
                emitSimple("artifact_created", art);
                if (artifactBuiltThisTurn) {
                    output = "Artifact '" + art.optString("title") + "' updated in-place in Preview tab. Stop iterating and present your final response to the user now.";
                } else {
                    artifactBuiltThisTurn = true;
                    output = "Artifact '" + art.optString("title") + "' rendered in Preview tab. Present your final summary to the user now unless a critical error occurred.";
                }

            } else if ("github_clone".equals(tc.name)) {
                String repo = args.getString("repo");
                String branch = args.optString("branch", "");
                output = utilityManager.cloneGithubRepo(repo, branch, "");
                workspaceMutated = true;

            } else if ("scaffold_project".equals(tc.name)) {
                String template = args.getString("template");
                String name = args.optString("name", template + "-app");
                output = utilityManager.scaffoldProject(template, name);
                workspaceMutated = true;

            } else if ("fetch_url".equals(tc.name)) {
                if (!configStore.isPluginWebFetch()) {
                    output = "Web Fetch plugin is disabled in Settings.";
                } else {
                    output = utilityManager.fetchWebUrl(args.getString("url"));
                }

            } else if ("build_android_apk".equals(tc.name)) {
                if (apkBuiltThisTurn) {
                    output = "APK was already built and delivered in this turn with no new file edits. Do NOT rebuild again — summarize the completed app for the user now.";
                } else {
                    String appName = args.optString("app_name", "");
                    emitStatus("Building APK via Termux environment…");
                    JSONObject buildRes = utilityManager.buildAndroidApkViaTermux(appName);
                    emitSimple("apk_ready", buildRes);
                    if (buildRes.optBoolean("ok")) {
                        apkBuiltThisTurn = true;
                        output = "APK built successfully: " + buildRes.optString("apkPath")
                                + " (" + buildRes.optLong("sizeKb") + " KB). Install APK button delivered in chat. Stop building and summarize cleanly for the user.";
                    } else {
                        apkBuiltThisTurn = true;
                        output = "Exported project and prepared Termux build command (copied to clipboard). "
                                + "Tap 'Open Termux' on the APK card in chat to finish building: " + buildRes.optString("command");
                    }
                }

            } else if ("save_memory".equals(tc.name)) {
                String memText = args.getString("memory");
                memoryStore.addMemory(memText);
                output = "Saved to persistent memory: " + memText;

            } else if ("web_search".equals(tc.name)) {
                String q = args.getString("query");
                emitStatus("Researching web: " + q);
                output = browserManager.webSearch(q);

            } else if ("browse_page".equals(tc.name)) {
                String url = args.getString("url");
                emitStatus("Browsing: " + url);
                JSONObject page = browserManager.browseUrl(url);
                emitSimple("browser_navigate", new JSONObject()
                        .put("url", page.optString("url"))
                        .put("title", page.optString("title")));
                output = "Page Title: " + page.optString("title") + "\nURL: " + page.optString("url")
                        + "\n\n" + page.optString("text");

            } else if ("create_document".equals(tc.name)) {
                String fmt = args.optString("format", "pdf");
                String fname = args.optString("filename", "document." + fmt);
                String title = args.optString("title", fname);
                String content = args.optString("content", "");
                JSONObject docRes = documentGenerator.createDocument(fmt, fname, title, content);
                emitSimple("doc_ready", docRes);
                workspaceMutated = true;
                output = "Created " + docRes.optString("format") + " document '" + docRes.optString("filename")
                        + "' (" + docRes.optLong("sizeKb") + " KB). An Open button has been delivered in chat.";

            } else if (tc.name != null && tc.name.startsWith("mcp__") && mcpManager != null) {
                output = mcpManager.executeMcpTool(tc.name, args);
            } else {
                output = "Unknown tool: " + tc.name;
            }

            emitToolResult(tc.id, tc.name, true, output);
            if (workspaceMutated) {
                JSONObject refresh = new JSONObject();
                refresh.put("changedPath", changedPath != null ? changedPath : "");
                emitSimple("workspace_changed", refresh);
            }
            return truncateOutput(output, 14000);
        } catch (Exception e) {
            String err = "Error executing " + tc.name + ": " + e.getMessage();
            emitToolResult(tc.id, tc.name, false, err);
            return err;
        }
    }

    private boolean needsApproval(String toolName) {
        String preset = configStore.getPermissionPreset();
        // Auto mode automatically grants ALL commands & file edits with zero interruption
        if (ConfigStore.PERM_AUTO.equals(preset) || ConfigStore.PERM_TURBO.equals(preset)) {
            return false;
        }
        boolean isReadOnly = "list_files".equals(toolName)
                || "read_file".equals(toolName)
                || "search_files".equals(toolName)
                || "update_plan".equals(toolName)
                || "create_artifact".equals(toolName)
                || "fetch_url".equals(toolName) || "save_memory".equals(toolName) || "web_search".equals(toolName) || "browse_page".equals(toolName) || "create_document".equals(toolName);
        if (isReadOnly) {
            return false;
        }
        // Manual mode asks user for approval (stops task after 10s if no response)
        return true;
    }

    private boolean requestUserApproval(LlmClient.ToolCall tc, JSONObject args) {
        String approvalId = "apr_" + UUID.randomUUID().toString().substring(0, 8);
        PendingApproval pending = new PendingApproval();
        pendingApprovals.put(approvalId, pending);

        try {
            JSONObject req = new JSONObject();
            req.put("approvalId", approvalId);
            req.put("toolId", tc.id);
            req.put("name", tc.name);
            req.put("args", args);
            String preview = "";
            if ("write_file".equals(tc.name)) {
                String path = args.optString("path", "");
                String before = "";
                try {
                    before = workspaceManager.readFile(path);
                } catch (IOException ignored) {
                }
                preview = WorkspaceManager.buildSimpleDiff(path, before, args.optString("content", ""));
            } else if ("edit_file".equals(tc.name)) {
                preview = "- " + args.optString("old_text", "") + "\n+ " + args.optString("new_text", "");
            } else if ("run_command".equals(tc.name)) {
                preview = "$ " + args.optString("command", "");
            } else if ("delete_file".equals(tc.name)) {
                preview = "DELETE " + args.optString("path", "");
            }
            req.put("preview", preview);
            emitSimple("approval_required", req);
        } catch (JSONException ignored) {
        }

        try {
            boolean responded = pending.latch.await(60, TimeUnit.SECONDS);
            if (!responded) {
                pendingApprovals.remove(approvalId);
                cancelled.set(true);
                try {
                    emitSimple("approval_timeout", new JSONObject()
                            .put("approvalId", approvalId)
                            .put("name", tc.name));
                } catch (JSONException ignored) {
                }
                emitStatus("No response within 60s — task stopped.");
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return pending.approved && !cancelled.get();
    }

    public String runShellCommand(String command, int timeoutSec) {
        int clampedTimeout = Math.max(2, Math.min(60, timeoutSec <= 0 ? 20 : timeoutSec));
        File cwd = workspaceManager.getActiveWorkspaceDir();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", command);
        pb.directory(cwd);
        pb.redirectErrorStream(true);
        final StringBuffer out = new StringBuffer();
        try {
            Process proc = pb.start();
            final BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            Thread readerThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (out.length() < 24000) {
                                out.append(line).append("\n");
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }
            });
            readerThread.start();
            boolean finished = proc.waitFor(clampedTimeout, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                out.append("\n[Command timed out after ").append(clampedTimeout).append("s]");
                return out.toString();
            }
            readerThread.join(1000);
            int exitCode = proc.exitValue();
            out.append("\n[exit code: ").append(exitCode).append("]");
            return out.toString().trim();
        } catch (Exception e) {
            return "Shell execution error: " + e.getMessage();
        }
    }

    private String buildSwarmRolePrompt(String roleName, String roleDirectives) {
        return buildSystemPrompt() + "\n\n[SWARM ROLE: " + roleName.toUpperCase() + "]\n" + roleDirectives;
    }

    private String buildSystemPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append("You are AURA, an autonomous agentic coding assistant inside AURA IDE for Android. ");
        sb.append("Active workspace: ").append(workspaceManager.getActiveWorkspaceDir().getName()).append(".\n");
        sb.append("Tools available: list_files, read_file, write_file, edit_file, delete_file, search_files, ");
        sb.append("run_command, update_plan, create_artifact, github_clone, scaffold_project.\n");
        sb.append("Guidelines:\n");
        sb.append("1. Inspect files before editing them.\n");
        sb.append("2. For multi-step tasks, call update_plan to keep the Mission Plan updated.\n");
        sb.append("3. Use create_artifact for visual previews, dashboards, or interactive HTML/Markdown.\n");
        sb.append("4. COMMUNICATION STYLE: Always start your response with a brief 1-sentence note telling the user what you are about to do before running tools, briefly announce major actions before/after running them, and finish with a clear summary once done.\n");
        sb.append("4b. BUILD ONCE, DO IT RIGHT FIRST TIME: Think through the complete design, edge cases, and syntax BEFORE writing code or calling create_artifact / build_android_apk. Never build a rough v1 then iteratively rebuild v2, v3, v4, v5. Build ONE complete, polished, bug-free preview or APK in a single pass and finish.\n");
        sb.append("4d. AI BROWSER & DOCUMENTS: You have web_search and browse_page (your own live browser) to research topics online, and create_document to generate real .pdf, .doc, and .txt files for the user.\n");
        sb.append("4c. MEMORY: Use save_memory whenever the user shares a lasting preference, name, or rule to remember.\n");

        String tMode = configStore.getTokenMode();
        if (ConfigStore.MODE_LITE.equals(tMode)) {
            sb.append("5. LITE MODE (4K+): Keep thinking concise and direct, minimize extra tool calls, and give crisp answers.\n");
        } else if (ConfigStore.MODE_BALANCE.equals(tMode)) {
            sb.append("5. BALANCE MODE (8K+): Balance concise reasoning with thorough, clean code and focused verification.\n");
        } else if (ConfigStore.MODE_MAX.equals(tMode)) {
            sb.append("5. MAX MODE (12K+): Think deeply through architecture, edge cases, and complete implementations.\n");
        } else if (ConfigStore.MODE_ULTRA_CODE.equals(tMode)) {
            sb.append("5. ULTRA CODE MODE (32K): Be exhaustive, write complete production-grade code with full edge-case handling, clean architecture, and zero TODO placeholders.\n");
        }
        if (configStore.isPluginVideoStudio()) {
            sb.append("6. ANIMATED VIDEO STUDIO: When asked to create an animated video or 3D animation, use create_artifact (artifact_type='html') with Three.js (https://unpkg.com/three@0.160.0/build/three.min.js) or HTML5 Canvas + requestAnimationFrame, complete with Play/Pause, timeline scrubber, and a 'Record WebM Video' button using canvas.captureStream() + MediaRecorder.\n");
        }
        if (configStore.isPluginAutoApk()) {
            sb.append("6b. NATIVE ANDROID APK BUILDER: When the user asks to create an installable Android app, scaffold or write the Android project (with AndroidManifest.xml, src/, build-termux.sh) and then call build_android_apk so Termux compiles the APK and delivers an Install APK button directly in chat.\n");
        }
        if (configStore.isPluginSecurityAudit()) {
            sb.append("6c. SECURITY SCANNER: Audit all code for injection risks, XSS, unsafe file paths, and null-pointer bugs.\n");
        }
        if (configStore.isPluginAutoDocs()) {
            sb.append("6d. AUTO-DOCS: Include clear, concise docstrings/comments and keep README.md updated.\n");
        }
        if (configStore.isPluginPerfOpt()) {
            sb.append("6e. PERFORMANCE OPTIMIZER: Prefer clean O(n) algorithms, low memory usage, and smooth 60fps mobile UI.\n");
        }
        if (configStore.isPluginStrictLint()) {
            sb.append("7. STRICT QUALITY: Double-check syntax, imports, and edge cases before finalizing any code.\n");
        }
        String savedMems = memoryStore != null ? memoryStore.formatForPrompt() : "";
        if (!savedMems.isEmpty()) {
            sb.append("\n[SAVED USER MEMORIES]:\n").append(savedMems);
        }
        if (ConfigStore.PERM_PLAN.equals(configStore.getPermissionPreset())) {
            sb.append("\n[PLAN MODE ACTIVE — READ-ONLY PLANNING]:\n");
            sb.append("You are in PLAN MODE. Do NOT write files, edit code, run shell commands, or build APKs yet.\n");
            sb.append("1. Inspect existing files if needed (list_files/read_file/search_files).\n");
            sb.append("2. Call update_plan with a clear, concrete step-by-step plan.\n");
            sb.append("3. Present the proposed architecture, files to create/modify, and steps clearly, then ask the user to switch to Auto or Manual to execute.\n");
        }
        String custom = configStore.getCustomInstructions();
        if (custom != null && !custom.isEmpty()) {
            sb.append("\n[HIGHEST PRIORITY — USER CUSTOM INSTRUCTIONS (MUST ALWAYS BE OBEYED)]:\n")
              .append(custom)
              .append("\nEvery response and code change MUST strictly obey the above custom instructions.\n");
        }
        return sb.toString();
    }

    private void emitSwarmStage(String stage, String status, String detail) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("stage", stage);
            obj.put("status", status);
            obj.put("detail", detail);
            emitSimple("swarm_stage", obj);
        } catch (JSONException ignored) {
        }
    }

    private void emitToolResult(String id, String name, boolean ok, String output) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("name", name);
            obj.put("ok", ok);
            obj.put("output", truncateOutput(output, 4000));
            emitSimple("tool_call_result", obj);
        } catch (JSONException ignored) {
        }
    }

    private void emitStatus(String text) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("message", text);
            emitSimple("agent_status", obj);
        } catch (JSONException ignored) {
        }
    }

    private void emitError(String text) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("message", text);
            emitSimple("agent_error", obj);
        } catch (JSONException ignored) {
        }
    }

    private void emitSimple(String type, JSONObject data) {
        if (sink != null) {
            sink.emit(type, data);
        }
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String truncateOutput(String s, int maxLen) {
        if (s == null) return "";
        if (s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "\n... [truncated " + (s.length() - maxLen) + " chars]";
    }

    public void shutdown() {
        stop();
        executor.shutdownNow();
    }
}
