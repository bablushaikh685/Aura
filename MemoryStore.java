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
import java.util.UUID;

/**
 * Persistent cross-project memory store for AURA IDE.
 * Memories can be added by the user in Settings/Memory or by the AI via save_memory.
 */
public class MemoryStore {
    private final File memoryFile;

    public MemoryStore(Context context) {
        this.memoryFile = new File(context.getApplicationContext().getFilesDir(), "aether_memory.json");
    }

    public synchronized JSONArray listMemories() {
        if (!memoryFile.exists()) return new JSONArray();
        try {
            return new JSONArray(readAll(memoryFile));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public synchronized JSONObject addMemory(String text) throws JSONException, IOException {
        if (text == null || text.trim().isEmpty()) {
            throw new IOException("Memory text cannot be empty");
        }
        String clean = text.trim();
        JSONArray arr = listMemories();
        // Avoid exact duplicates
        for (int i = 0; i < arr.length(); i++) {
            JSONObject existing = arr.optJSONObject(i);
            if (existing != null && clean.equalsIgnoreCase(existing.optString("text", ""))) {
                return existing;
            }
        }
        JSONObject item = new JSONObject();
        item.put("id", "mem_" + UUID.randomUUID().toString().substring(0, 8));
        item.put("text", clean);
        item.put("createdAt", System.currentTimeMillis());
        arr.put(item);
        writeAll(memoryFile, arr.toString());
        return item;
    }

    public synchronized boolean deleteMemory(String id) {
        if (id == null) return false;
        JSONArray arr = listMemories();
        JSONArray next = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) {
                removed = true;
            } else if (item != null) {
                next.put(item);
            }
        }
        if (removed) {
            try {
                writeAll(memoryFile, next.toString());
            } catch (IOException ignored) {
            }
        }
        return removed;
    }

    public synchronized String formatForPrompt() {
        JSONArray arr = listMemories();
        if (arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length() && i < 40; i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item != null) {
                String t = item.optString("text", "").trim();
                if (!t.isEmpty()) sb.append("- ").append(t).append("\n");
            }
        }
        return sb.toString();
    }

    private String readAll(File f) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            fis.close();
        }
    }

    private void writeAll(File f, String content) throws IOException {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }
    }
}
