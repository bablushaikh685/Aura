package com.antigravity.ide;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Native zero-dependency MCP (Model Context Protocol) JSON-RPC 2.0 HTTP client.
 * Connects to remote or local MCP servers, discovers tools via tools/list,
 * exposes them as OpenAI-compatible function schemas, and executes tools/call.
 */
public class McpManager {
    private final File mcpFile;

    public McpManager(Context context) {
        this.mcpFile = new File(context.getApplicationContext().getFilesDir(), "aether_mcp_servers.json");
    }

    public synchronized JSONArray listServers() {
        if (!mcpFile.exists()) return new JSONArray();
        try {
            return new JSONArray(readAll(mcpFile));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public synchronized JSONObject addServer(String name, String url, String token) throws IOException, JSONException {
        if (name == null || name.trim().isEmpty() || url == null || url.trim().isEmpty()) {
            throw new IOException("MCP server name and URL are required");
        }
        String cleanUrl = url.trim();
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            cleanUrl = "https://" + cleanUrl;
        }
        JSONArray servers = listServers();
        JSONObject s = new JSONObject();
        s.put("id", "mcp_" + UUID.randomUUID().toString().substring(0, 6));
        s.put("name", name.trim().replaceAll("[^a-zA-Z0-9._-]", "_"));
        s.put("url", cleanUrl);
        s.put("token", token == null ? "" : token.trim());
        s.put("enabled", true);
        s.put("tools", new JSONArray());
        servers.put(s);
        writeAll(mcpFile, servers.toString());
        return s;
    }

    public synchronized boolean deleteServer(String id) {
        JSONArray servers = listServers();
        JSONArray next = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s != null && id.equals(s.optString("id"))) removed = true;
            else if (s != null) next.put(s);
        }
        if (removed) {
            try { writeAll(mcpFile, next.toString()); } catch (IOException ignored) {}
        }
        return removed;
    }

    public synchronized boolean toggleServer(String id, boolean enabled) {
        JSONArray servers = listServers();
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s != null && id.equals(s.optString("id"))) {
                try {
                    s.put("enabled", enabled);
                    writeAll(mcpFile, servers.toString());
                    return true;
                } catch (Exception ignored) {
                }
            }
        }
        return false;
    }

    /**
     * Connects to an MCP server via JSON-RPC 2.0 (initialize + tools/list) and caches its tools.
     */
    public JSONObject syncServerTools(String id) throws IOException, JSONException {
        JSONArray servers = listServers();
        JSONObject target = null;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s != null && id.equals(s.optString("id"))) {
                target = s;
                break;
            }
        }
        if (target == null) throw new IOException("MCP server not found");

        String url = target.getString("url");
        String token = target.optString("token", "");

        // 1. Best-effort MCP initialize handshake
        try {
            JSONObject initParams = new JSONObject()
                    .put("protocolVersion", "2024-11-05")
                    .put("capabilities", new JSONObject())
                    .put("clientInfo", new JSONObject().put("name", "AURA").put("version", "3.0.0"));
            rpcCall(url, token, "initialize", initParams);
        } catch (Exception ignored) {
        }

        // 2. Discover tools via tools/list
        JSONObject listResp = rpcCall(url, token, "tools/list", new JSONObject());
        JSONObject result = listResp.optJSONObject("result");
        JSONArray discovered = (result != null && result.optJSONArray("tools") != null)
                ? result.optJSONArray("tools") : new JSONArray();

        synchronized (this) {
            JSONArray fresh = listServers();
            for (int i = 0; i < fresh.length(); i++) {
                JSONObject s = fresh.optJSONObject(i);
                if (s != null && id.equals(s.optString("id"))) {
                    s.put("tools", discovered);
                    break;
                }
            }
            writeAll(mcpFile, fresh.toString());
        }

        JSONObject summary = new JSONObject();
        summary.put("ok", true);
        summary.put("id", id);
        summary.put("toolCount", discovered.length());
        return summary;
    }

    /**
     * Appends all enabled MCP server tools as OpenAI-compatible function schemas.
     */
    public void appendEnabledToolsToSchema(JSONArray toolsArray) {
        JSONArray servers = listServers();
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s == null || !s.optBoolean("enabled", true)) continue;
            String sName = s.optString("name", "mcp");
            JSONArray sTools = s.optJSONArray("tools");
            if (sTools == null) continue;
            for (int j = 0; j < sTools.length(); j++) {
                JSONObject mt = sTools.optJSONObject(j);
                if (mt == null || !mt.has("name")) continue;
                try {
                    String fnName = "mcp__" + sName + "__" + mt.getString("name");
                    JSONObject inputSchema = mt.optJSONObject("inputSchema");
                    if (inputSchema == null) {
                        inputSchema = new JSONObject().put("type", "object").put("properties", new JSONObject());
                    }
                    JSONObject fn = new JSONObject()
                            .put("name", fnName)
                            .put("description", "[MCP:" + sName + "] " + mt.optString("description", mt.getString("name")))
                            .put("parameters", inputSchema);
                    toolsArray.put(new JSONObject().put("type", "function").put("function", fn));
                } catch (JSONException ignored) {
                }
            }
        }
    }

    /**
     * Executes a prefixed MCP tool call (mcp__<serverName>__<toolName>).
     */
    public String executeMcpTool(String prefixedName, JSONObject arguments) throws IOException, JSONException {
        if (prefixedName == null || !prefixedName.startsWith("mcp__")) {
            throw new IOException("Not an MCP tool: " + prefixedName);
        }
        String rest = prefixedName.substring(5);
        int sep = rest.indexOf("__");
        if (sep < 0) throw new IOException("Malformed MCP tool name: " + prefixedName);
        String serverName = rest.substring(0, sep);
        String rawToolName = rest.substring(sep + 2);

        JSONArray servers = listServers();
        JSONObject server = null;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s != null && serverName.equals(s.optString("name"))) {
                server = s;
                break;
            }
        }
        if (server == null) throw new IOException("MCP server not found: " + serverName);

        JSONObject params = new JSONObject()
                .put("name", rawToolName)
                .put("arguments", arguments != null ? arguments : new JSONObject());
        JSONObject resp = rpcCall(server.getString("url"), server.optString("token", ""), "tools/call", params);
        if (resp.has("error") && !resp.isNull("error")) {
            return "MCP Error: " + resp.opt("error").toString();
        }
        JSONObject res = resp.optJSONObject("result");
        if (res == null) return resp.toString();
        JSONArray content = res.optJSONArray("content");
        if (content != null) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < content.length(); i++) {
                JSONObject part = content.optJSONObject(i);
                if (part != null && part.has("text")) {
                    sb.append(part.optString("text")).append("\n");
                }
            }
            if (sb.length() > 0) return sb.toString().trim();
        }
        return res.toString();
    }

    private JSONObject rpcCall(String urlStr, String token, String method, JSONObject params)
            throws IOException, JSONException {
        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        req.put("id", System.currentTimeMillis());
        req.put("method", method);
        req.put("params", params != null ? params : new JSONObject());

        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(45000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json, text/event-stream");
        if (token != null && !token.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }

        byte[] bytes = req.toString().getBytes(StandardCharsets.UTF_8);
        OutputStream os = conn.getOutputStream();
        try {
            os.write(bytes);
            os.flush();
        } finally {
            os.close();
        }

        int code = conn.getResponseCode();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(),
                StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append("\n");
            }
        } finally {
            br.close();
            conn.disconnect();
        }

        String raw = sb.toString().trim();
        if (code < 200 || code >= 300) {
            throw new IOException("MCP HTTP " + code + ": " + raw);
        }
        // Handle SSE-wrapped JSON-RPC responses (Streamable HTTP MCP servers)
        if (raw.startsWith("event:") || raw.startsWith("data:")) {
            for (String l : raw.split("\n")) {
                String t = l.trim();
                if (t.startsWith("data:")) {
                    String d = t.substring(5).trim();
                    if (d.startsWith("{")) return new JSONObject(d);
                }
            }
        }
        return new JSONObject(raw);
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
