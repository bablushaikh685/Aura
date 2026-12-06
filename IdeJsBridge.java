package com.antigravity.ide;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.UUID;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class IdeJsBridge implements AgentHarness.EventSink {
    private final Context appContext;
    private final WebView webView;
    private final AgentRuntime runtime;
    private final ConfigStore configStore;
    private final WorkspaceManager workspaceManager;
    private final UtilityManager utilityManager;
    private final AgentHarness agentHarness;
    private final ExecutorService ioExecutor = Executors.newCachedThreadPool();

    /** Per-launch secret; only the main page receives it, so sandboxed artifact frames cannot call the bridge. */
    public final String token = UUID.randomUUID().toString();

    /** The single entry point exposed to JavaScript; dispatches to the public methods below. */
    @JavascriptInterface
    public String call(String tok, String method, String argsJson) {
        if (tok == null || !token.equals(tok)) return errJson("Denied");
        try {
            JSONArray a = new JSONArray(argsJson);
            for (Method m : IdeJsBridge.class.getDeclaredMethods()) {
                String n = m.getName();
                if (!n.equals(method) || !Modifier.isPublic(m.getModifiers())
                        || n.equals("call") || n.equals("emit") || n.equals("detach")) continue;
                Class<?>[] t = m.getParameterTypes();
                if (t.length != a.length()) continue;
                Object[] v = new Object[t.length];
                for (int i = 0; i < t.length; i++) {
                    if (t[i] == boolean.class) v[i] = a.optBoolean(i);
                    else if (t[i] == int.class) v[i] = a.optInt(i);
                    else v[i] = a.isNull(i) ? null : a.getString(i);
                }
                Object r = m.invoke(this, v);
                return r == null ? "" : r.toString();
            }
            return errJson("Unknown method: " + method);
        } catch (Exception e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            return errJson(c.getMessage());
        }
    }

    public IdeJsBridge(Context context, WebView webView, AgentRuntime runtime) {
        this.appContext = context.getApplicationContext();
        this.webView = webView;
        this.runtime = runtime;
        this.configStore = runtime.configStore;
        this.workspaceManager = runtime.workspaceManager;
        this.utilityManager = runtime.utilityManager;
        this.agentHarness = runtime.agentHarness;
        this.runtime.addListener(this);
    }

    @Override
    public void emit(final String type, final JSONObject data) {
        final JSONObject envelope = new JSONObject();
        try {
            envelope.put("type", type);
            envelope.put("data", data != null ? data : new JSONObject());
        } catch (JSONException ignored) {
        }
        final String jsArg = JSONObject.quote(envelope.toString());
        webView.post(new Runnable() {
            @Override
            public void run() {
                webView.evaluateJavascript("window.onNativeEvent && window.onNativeEvent(" + jsArg + ");", null);
            }
        });
    }

    public String getConfig() {
        return configStore.toJson().toString();
    }

    public String saveConfig(String jsonStr) {
        try {
            configStore.saveFromJson(jsonStr);
            if (configStore.isBackground247()) {
                AgentForegroundService.startService(appContext);
            } else {
                AgentForegroundService.stopService(appContext);
            }
            return okJson("Saved");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public void setBackground247(boolean enabled) {
        configStore.setBackground247(enabled);
        if (enabled) {
            AgentForegroundService.startService(appContext);
        } else {
            AgentForegroundService.stopService(appContext);
        }
    }

    public void completeOnboarding() {
        configStore.setOnboardingDone(true);
    }

    public String requestStorageAndNotifPermissions() {
        try {
            MainActivity act = MainActivity.CURRENT;
            if (act != null) {
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        act.requestAppRuntimePermissions();
                    }
                });
                return okJson("Requested permissions");
            }
            return errJson("Activity unavailable");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String requestInstallApkPermission() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                intent.setData(Uri.parse("package:" + appContext.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(intent);
                return okJson("Opened Install Unknown Apps setting");
            }
            return okJson("Already allowed on this Android version");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String requestBatteryUnrestricted() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(appContext.getPackageName())) {
                    return okJson("Battery is already unrestricted");
                }
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + appContext.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(intent);
                return okJson("Opened battery optimization prompt");
            }
            return okJson("Not required on this Android version");
        } catch (Exception e) {
            try {
                Intent fallback = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appContext.startActivity(fallback);
                return okJson("Opened battery settings");
            } catch (Exception e2) {
                return errJson(e2.getMessage());
            }
        }
    }

    public void setPermissionPreset(String preset) {
        configStore.setPermissionPreset(preset);
    }

    public void setTokenMode(String mode) {
        configStore.setTokenMode(mode);
    }

    public void setSwarmMode(boolean enabled) {
        configStore.setSwarmMode(enabled);
    }

    public void setVerifyAnswer(boolean enabled) {
        configStore.setVerifyAnswer(enabled);
    }

    public String saveInstructions(String text) {
        configStore.setCustomInstructions(text);
        return okJson("Instructions saved");
    }

    public String listWorkspaces() {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("active", configStore.getActiveWorkspace());
            res.put("activePath", workspaceManager.getActiveWorkspaceDir().getAbsolutePath());
            res.put("workspaces", workspaceManager.listWorkspaces());
        } catch (JSONException ignored) {
        }
        return res.toString();
    }

    public String createWorkspace(String name) {
        boolean ok = workspaceManager.createWorkspace(name);
        if (ok) {
            agentHarness.clearSession();
        }
        return ok ? okJson(configStore.getActiveWorkspace()) : errJson("Invalid workspace name");
    }

    public String deleteWorkspace(String name) {
        boolean ok = workspaceManager.deleteWorkspace(name);
        if (ok) {
            agentHarness.clearSession();
        }
        return ok ? okJson("Deleted " + name) : errJson("Could not delete project");
    }

    public String listMemories() {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("memories", runtime.memoryStore.listMemories());
        } catch (JSONException ignored) {
        }
        return res.toString();
    }

    public String addMemory(String text) {
        try {
            runtime.memoryStore.addMemory(text);
            return okJson("Saved memory");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String deleteMemory(String id) {
        boolean ok = runtime.memoryStore.deleteMemory(id);
        return ok ? okJson("Deleted") : errJson("Not found");
    }

    public String switchWorkspace(String nameOrPath) {
        boolean ok = workspaceManager.switchWorkspace(nameOrPath);
        if (ok) {
            agentHarness.clearSession();
        }
        return ok ? okJson(configStore.getActiveWorkspace()) : errJson("Workspace not found");
    }

    public String listFiles(String relPath) {
        try {
            JSONArray tree = workspaceManager.listTree(relPath, 5);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("files", tree);
            return res.toString();
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String readFile(String relPath) {
        try {
            String content = workspaceManager.readFile(relPath);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("path", relPath);
            res.put("content", content);
            return res.toString();
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String writeFile(String relPath, String content) {
        try {
            String diff = workspaceManager.writeFile(relPath, content);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("diff", diff);
            return res.toString();
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String deleteFile(String relPath) {
        try {
            boolean deleted = workspaceManager.deleteFile(relPath);
            return deleted ? okJson("Deleted") : errJson("Not found");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    /* UTILITY MODE BRIDGES */
    public void cloneGithubRepo(final String repo, final String branch, final String token) {
        ioExecutor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    String msg = utilityManager.cloneGithubRepo(repo, branch, token);
                    JSONObject payload = new JSONObject();
                    payload.put("ok", true);
                    payload.put("message", msg);
                    emit("utility_result", payload);
                    emit("workspace_changed", new JSONObject().put("changedPath", ""));
                } catch (Exception e) {
                    try {
                        JSONObject payload = new JSONObject();
                        payload.put("ok", false);
                        payload.put("error", e.getMessage());
                        emit("utility_result", payload);
                    } catch (JSONException ignored) {
                    }
                }
            }
        });
    }

    public String scaffoldProject(String template, String name) {
        try {
            String msg = utilityManager.scaffoldProject(template, name);
            agentHarness.clearSession();
            emit("workspace_changed", new JSONObject().put("changedPath", ""));
            return okJson(msg);
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String listInstallableApks() {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("apks", utilityManager.listInstallableApks());
        } catch (JSONException ignored) {
        }
        return res.toString();
    }

    public String listMcpServers() {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("servers", runtime.mcpManager.listServers());
        } catch (JSONException ignored) {
        }
        return res.toString();
    }

    public String addMcpServer(String name, String url, String token) {
        try {
            JSONObject s = runtime.mcpManager.addServer(name, url, token);
            return new JSONObject().put("ok", true).put("server", s).toString();
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String deleteMcpServer(String id) {
        return runtime.mcpManager.deleteServer(id) ? okJson("Removed") : errJson("Not found");
    }

    public String toggleMcpServer(String id, boolean enabled) {
        return runtime.mcpManager.toggleServer(id, enabled) ? okJson("Updated") : errJson("Not found");
    }

    public void syncMcpServer(final String id) {
        ioExecutor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject res = runtime.mcpManager.syncServerTools(id);
                    emit("mcp_synced", res);
                } catch (Exception e) {
                    try {
                        emit("mcp_synced", new JSONObject().put("ok", false).put("id", id).put("error", e.getMessage()));
                    } catch (JSONException ignored) {
                    }
                }
            }
        });
    }

    public String openUrl(String url) {
        try {
            if (url == null || !url.startsWith("https://")) return errJson("Only https links can be opened");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(i);
            return okJson("Opened");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String openDocument(String absolutePath) {
        try {
            runtime.documentGenerator.openDocument(absolutePath);
            return okJson("Opening document…");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String installApk(String absolutePath) {
        try {
            utilityManager.installApk(absolutePath);
            return okJson("Launched Android Package Installer");
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String exportWorkspaceToDownloads() {
        try {
            String dest = utilityManager.exportWorkspaceToDownloads();
            return okJson(dest);
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public void sendAgentPrompt(String prompt, String activeFilePath) {
        sendAgentPromptWithImage(prompt, activeFilePath, "");
    }

    public void sendAgentPromptWithImage(String prompt, String activeFilePath, String imageDataUrl) {
        if (configStore.isBackground247()) {
            AgentForegroundService.startService(appContext);
        }
        if (prompt != null && !prompt.trim().isEmpty()) {
            runtime.recordUserMessage(prompt);
        }
        agentHarness.submitUserPrompt(prompt, activeFilePath, imageDataUrl);
    }

    public void rewindToUserTurn(int userIndex) {
        runtime.rewindTranscriptToUserTurn(userIndex);
        agentHarness.rewindToUserTurn(userIndex);
    }

    public String getLatestSession() {
        JSONObject res = new JSONObject();
        try {
            JSONObject sess = runtime.loadLatestSessionForActiveWorkspace();
            res.put("ok", sess != null);
            if (sess != null) res.put("session", sess);
            res.put("isRunning", agentHarness.isRunning());
        } catch (JSONException ignored) {
        }
        return res.toString();
    }

    public String listChatSessions() {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("sessions", runtime.chatHistoryStore.listSessions());
        } catch (JSONException ignored) {
        }
        return res.toString();
    }

    public String loadChatSession(String sessionId) {
        try {
            JSONObject data = runtime.loadSavedSession(sessionId);
            String ws = data.optString("workspace", "");
            if (!ws.isEmpty()) {
                workspaceManager.switchWorkspace(ws);
            }
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("session", data);
            return res.toString();
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String deleteChatSession(String sessionId) {
        boolean ok = runtime.chatHistoryStore.deleteSession(sessionId);
        return ok ? okJson("Deleted") : errJson("Not found");
    }

    public String prepareEasyApkBuild() {
        try {
            return utilityManager.prepareEasyApkBuild().toString();
        } catch (Exception e) {
            return errJson(e.getMessage());
        }
    }

    public String openTermuxApp() {
        boolean ok = utilityManager.openTermuxApp();
        return ok ? okJson("Opening Termux...") : errJson("Termux app not installed");
    }

    public void stopAgent() {
        agentHarness.stop();
    }

    public void clearAgentSession() {
        agentHarness.clearSession();
    }

    public void respondApproval(String approvalId, boolean approved) {
        agentHarness.resolveApproval(approvalId, approved);
    }

    public void runTerminalCommand(final String command) {
        ioExecutor.submit(new Runnable() {
            @Override
            public void run() {
                String out = agentHarness.runShellCommand(command, 25);
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("command", command);
                    payload.put("output", out);
                    emit("terminal_output", payload);
                } catch (JSONException ignored) {
                }
            }
        });
    }

    public void fetchProviderModels(final String provider, final String baseUrl, final String apiKey) {
        ioExecutor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONArray models = LlmClient.fetchModels(provider, baseUrl, apiKey);
                    JSONObject payload = new JSONObject();
                    payload.put("ok", true);
                    payload.put("provider", provider);
                    payload.put("models", models);
                    emit("models_loaded", payload);
                } catch (Exception e) {
                    try {
                        JSONObject payload = new JSONObject();
                        payload.put("ok", false);
                        payload.put("provider", provider);
                        payload.put("error", e.getMessage());
                        emit("models_loaded", payload);
                    } catch (JSONException ignored) {
                    }
                }
            }
        });
    }

    /**
     * Detaches the WebView listener WITHOUT killing AgentHarness so 24/7 background tasks continue running.
     */
    public void detach() {
        runtime.removeListener(this);
        ioExecutor.shutdownNow();
    }

    private static String okJson(String msg) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", true);
            obj.put("message", msg);
        } catch (JSONException ignored) {
        }
        return obj.toString();
    }

    private static String errJson(String msg) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", msg != null ? msg : "Unknown error");
        } catch (JSONException ignored) {
        }
        return obj.toString();
    }
}
