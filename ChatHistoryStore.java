package com.antigravity.ide;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

/**
 * Persistent local JSON storage for chat sessions so conversations survive app restarts
 * and can be browsed, resumed, or deleted from the Chat History modal.
 */
public class ChatHistoryStore {
    private final File chatsDir;

    public ChatHistoryStore(Context context) {
        this.chatsDir = new File(context.getApplicationContext().getFilesDir(), "chat_history");
        if (!chatsDir.exists()) {
            chatsDir.mkdirs();
        }
    }

    public String createSessionId() {
        return "chat_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 6);
    }

    public synchronized void saveSession(String sessionId, String workspace, String title, JSONArray messages) {
        if (sessionId == null || sessionId.trim().isEmpty()) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("id", sessionId);
            obj.put("workspace", workspace != null ? workspace : "starter-app");
            obj.put("title", (title == null || title.trim().isEmpty()) ? "Untitled Chat" : trimTitle(title));
            obj.put("updatedAt", System.currentTimeMillis());
            obj.put("messages", messages != null ? messages : new JSONArray());

            File f = new File(chatsDir, sanitize(sessionId) + ".json");
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            } finally {
                fos.close();
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized JSONArray listSessions() {
        JSONArray result = new JSONArray();
        File[] files = chatsDir.listFiles();
        if (files == null) return result;
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".json")) continue;
            try {
                JSONObject obj = new JSONObject(readFile(f));
                JSONObject summary = new JSONObject();
                summary.put("id", obj.optString("id"));
                summary.put("title", obj.optString("title", "Untitled Chat"));
                summary.put("workspace", obj.optString("workspace", ""));
                summary.put("updatedAt", obj.optLong("updatedAt", f.lastModified()));
                JSONArray msgs = obj.optJSONArray("messages");
                summary.put("messageCount", msgs != null ? msgs.length() : 0);
                result.put(summary);
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public synchronized JSONObject loadSession(String sessionId) throws IOException, JSONException {
        File f = new File(chatsDir, sanitize(sessionId) + ".json");
        if (!f.exists()) {
            throw new IOException("Chat session not found");
        }
        return new JSONObject(readFile(f));
    }

    public synchronized boolean deleteSession(String sessionId) {
        File f = new File(chatsDir, sanitize(sessionId) + ".json");
        return f.exists() && f.delete();
    }

    private String sanitize(String id) {
        return id.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private String trimTitle(String s) {
        String clean = s.replace("\n", " ").trim();
        if (clean.length() > 54) {
            return clean.substring(0, 54) + "…";
        }
        return clean;
    }

    private String readFile(File f) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            fis.close();
        }
    }
}
