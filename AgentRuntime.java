package com.antigravity.ide;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide singleton owning ConfigStore, WorkspaceManager, UtilityManager,
 * ChatHistoryStore, and AgentHarness with full timeline persistence (user,
 * assistant, tool rows, APK cards, and Artifact cards) so nothing disappears
 * when closing and reopening the app.
 */
public class AgentRuntime implements AgentHarness.EventSink {
    private static volatile AgentRuntime INSTANCE;

    public final ConfigStore configStore;
    public final WorkspaceManager workspaceManager;
    public final UtilityManager utilityManager;
    public final ChatHistoryStore chatHistoryStore;
    public final MemoryStore memoryStore;
    public final BrowserResearchManager browserManager;
    public final DocumentGenerator documentGenerator;
    public final McpManager mcpManager;
    public final AgentHarness agentHarness;

    private final CopyOnWriteArrayList<AgentHarness.EventSink> listeners = new CopyOnWriteArrayList<AgentHarness.EventSink>();
    private final StringBuilder lastAssistantReply = new StringBuilder();
    private volatile String activeSessionId;
    private volatile String activeSessionTitle = "";
    private final JSONArray sessionTranscript = new JSONArray();
    private volatile int streamingAssistantIndex = -1;
    private volatile long lastFlushMs = 0L;

    private AgentRuntime(Context appContext) {
        Context ctx = appContext.getApplicationContext();
        this.configStore = new ConfigStore(ctx);
        this.workspaceManager = new WorkspaceManager(ctx, configStore);
        this.utilityManager = new UtilityManager(ctx, configStore, workspaceManager);
        this.chatHistoryStore = new ChatHistoryStore(ctx);
        this.memoryStore = new MemoryStore(ctx);
        this.browserManager = new BrowserResearchManager();
        this.documentGenerator = new DocumentGenerator(ctx, workspaceManager);
        this.mcpManager = new McpManager(ctx);
        this.activeSessionId = chatHistoryStore.createSessionId();
        this.agentHarness = new AgentHarness(configStore, workspaceManager, utilityManager, memoryStore, browserManager, documentGenerator, mcpManager, this);
    }

    public static AgentRuntime getInstance(Context context) {
        if (INSTANCE == null) {
            synchronized (AgentRuntime.class) {
                if (INSTANCE == null) {
                    INSTANCE = new AgentRuntime(context);
                }
            }
        }
        return INSTANCE;
    }

    public void addListener(AgentHarness.EventSink sink) {
        if (sink != null && !listeners.contains(sink)) {
            listeners.add(sink);
        }
    }

    public void removeListener(AgentHarness.EventSink sink) {
        if (sink != null) {
            listeners.remove(sink);
        }
    }

    public String getLastAssistantReply() {
        synchronized (lastAssistantReply) {
            return lastAssistantReply.toString().trim();
        }
    }

    public synchronized void recordUserMessage(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String clean = text.trim();
        // Prevent accidental duplicate back-to-back identical user messages
        if (sessionTranscript.length() > 0) {
            JSONObject last = sessionTranscript.optJSONObject(sessionTranscript.length() - 1);
            if (last != null && "user".equals(last.optString("role")) && clean.equals(last.optString("content"))) {
                return;
            }
        }
        if (activeSessionTitle.isEmpty()) {
            activeSessionTitle = clean;
        }
        streamingAssistantIndex = -1;
        try {
            sessionTranscript.put(new JSONObject().put("role", "user").put("content", clean));
            persistActiveSession();
        } catch (JSONException ignored) {
        }
    }

    /**
     * Rewinds the saved transcript to match user message edits so duplicates never appear.
     */
    public synchronized void rewindTranscriptToUserTurn(int userIndex) {
        int seenUsers = 0;
        int cutAt = sessionTranscript.length();
        for (int i = 0; i < sessionTranscript.length(); i++) {
            JSONObject m = sessionTranscript.optJSONObject(i);
            if (m != null && "user".equals(m.optString("role"))) {
                if (seenUsers == userIndex) {
                    cutAt = i;
                    break;
                }
                seenUsers++;
            }
        }
        while (sessionTranscript.length() > cutAt) {
            sessionTranscript.remove(sessionTranscript.length() - 1);
        }
        streamingAssistantIndex = -1;
        synchronized (lastAssistantReply) {
            lastAssistantReply.setLength(0);
        }
        persistActiveSession();
    }

    public synchronized void startNewSession() {
        activeSessionId = chatHistoryStore.createSessionId();
        activeSessionTitle = "";
        streamingAssistantIndex = -1;
        synchronized (lastAssistantReply) {
            lastAssistantReply.setLength(0);
        }
        while (sessionTranscript.length() > 0) {
            sessionTranscript.remove(0);
        }
    }

    public synchronized JSONObject loadSavedSession(String sessionId) throws Exception {
        JSONObject data = chatHistoryStore.loadSession(sessionId);
        activeSessionId = data.optString("id", sessionId);
        activeSessionTitle = data.optString("title", "Chat");
        streamingAssistantIndex = -1;
        while (sessionTranscript.length() > 0) {
            sessionTranscript.remove(0);
        }
        JSONArray msgs = data.optJSONArray("messages");
        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                sessionTranscript.put(msgs.getJSONObject(i));
            }
        }
        agentHarness.restoreConversation(sessionTranscript);
        return data;
    }

    public synchronized JSONObject loadLatestSessionForActiveWorkspace() {
        if (sessionTranscript.length() > 0) {
            try {
                JSONObject live = new JSONObject();
                live.put("id", activeSessionId);
                live.put("title", activeSessionTitle);
                live.put("workspace", configStore.getActiveWorkspace());
                live.put("messages", new JSONArray(sessionTranscript.toString()));
                return live;
            } catch (Exception ignored) {
            }
        }
        String activeWs = configStore.getActiveWorkspace();
        JSONArray all = chatHistoryStore.listSessions();
        for (int i = 0; i < all.length(); i++) {
            JSONObject s = all.optJSONObject(i);
            if (s != null && activeWs.equals(s.optString("workspace", "")) && s.optInt("messageCount", 0) > 0) {
                try {
                    return loadSavedSession(s.optString("id"));
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    public synchronized void flushInProgressReply() {
        String reply = getLastAssistantReply();
        if (reply.isEmpty()) return;
        try {
            JSONObject msg = new JSONObject().put("role", "assistant").put("content", reply);
            if (streamingAssistantIndex >= 0 && streamingAssistantIndex < sessionTranscript.length()) {
                sessionTranscript.put(streamingAssistantIndex, msg);
            } else {
                streamingAssistantIndex = sessionTranscript.length();
                sessionTranscript.put(msg);
            }
            persistActiveSession();
            lastFlushMs = System.currentTimeMillis();
        } catch (JSONException ignored) {
        }
    }

    private synchronized void appendUiItem(String role, JSONObject payload) {
        if (payload == null) return;
        try {
            flushInProgressReply();
            streamingAssistantIndex = -1;
            JSONObject item = new JSONObject();
            item.put("role", role);
            item.put("payload", new JSONObject(payload.toString()));
            sessionTranscript.put(item);
            persistActiveSession();
        } catch (JSONException ignored) {
        }
    }

    private synchronized void persistActiveSession() {
        if (sessionTranscript.length() == 0) return;
        chatHistoryStore.saveSession(
                activeSessionId,
                configStore.getActiveWorkspace(),
                activeSessionTitle,
                sessionTranscript
        );
    }

    @Override
    public void emit(String type, JSONObject data) {
        if ("assistant_turn_start".equals(type)) {
            synchronized (lastAssistantReply) {
                lastAssistantReply.setLength(0);
            }
            streamingAssistantIndex = -1;
        } else if ("assistant_delta".equals(type) && data != null) {
            synchronized (lastAssistantReply) {
                lastAssistantReply.append(data.optString("delta", ""));
            }
            long now = System.currentTimeMillis();
            if (now - lastFlushMs >= 1200L) {
                flushInProgressReply();
            }
        } else if ("verify_done".equals(type) && data != null && data.has("revisedContent")) {
            synchronized (lastAssistantReply) {
                lastAssistantReply.setLength(0);
                lastAssistantReply.append(data.optString("revisedContent", ""));
            }
            flushInProgressReply();
        } else if ("tool_call_result".equals(type) && data != null) {
            appendUiItem("tool_event", data);
        } else if ("apk_ready".equals(type) && data != null) {
            appendUiItem("apk_card", data);
        } else if ("artifact_created".equals(type) && data != null) {
            appendUiItem("artifact_card", data);
        } else if ("doc_ready".equals(type) && data != null) {
            appendUiItem("doc_card", data);
        } else if ("external_user_prompt".equals(type) && data != null) {
            recordUserMessage(data.optString("text", ""));
        } else if ("session_cleared".equals(type)) {
            startNewSession();
        } else if ("assistant_turn_end".equals(type) || "agent_done".equals(type)) {
            flushInProgressReply();
            if ("agent_done".equals(type)) {
                streamingAssistantIndex = -1;
            }
        }
        for (AgentHarness.EventSink l : listeners) {
            try {
                l.emit(type, data);
            } catch (Exception ignored) {
            }
        }
    }
}
