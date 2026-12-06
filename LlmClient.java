package com.antigravity.ide;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public class LlmClient {

    public interface StreamListener {
        void onContentDelta(String delta);
        void onReasoningDelta(String delta);
        void onRetryWait(int attempt, int maxRetries, int waitSec, String reason);
    }

    public static class ToolCall {
        public String id;
        public String name;
        public String arguments;

        public ToolCall(String id, String name, String arguments) {
            this.id = id;
            this.name = name;
            this.arguments = arguments;
        }
    }

    public static class CompletionResult {
        public String content = "";
        public String reasoning = "";
        public List<ToolCall> toolCalls = new ArrayList<ToolCall>();
        public String finishReason = "";
    }

    private static final int MAX_RETRIES = 6;
    private static final Random JITTER_RNG = new Random();

    // Per-provider adaptive rate-limit pacing state
    private static final Map<String, Long> LAST_CALL_MS = new ConcurrentHashMap<String, Long>();
    private static final Map<String, Long> ADAPTIVE_DELAY_MS = new ConcurrentHashMap<String, Long>();

    private static long getBaseMinDelayMs(String provider) {
        if ("ollama".equals(provider)) return 0L;
        if ("nvidia".equals(provider) || "groq".equals(provider)) return 1600L;
        if ("openrouter".equals(provider) || "opencode".equals(provider)) return 1300L;
        return 900L;
    }

    private static void enforceProviderPacing(String provider, AtomicBoolean cancelled) {
        String key = provider == null ? "default" : provider;
        long baseDelay = getBaseMinDelayMs(key);
        Long adapted = ADAPTIVE_DELAY_MS.get(key);
        long minDelay = Math.max(baseDelay, adapted != null ? adapted : 0L);
        Long last = LAST_CALL_MS.get(key);
        if (last != null && minDelay > 0) {
            long elapsed = System.currentTimeMillis() - last;
            if (elapsed < minDelay) {
                sleepInterruptible(minDelay - elapsed, cancelled);
            }
        }
    }

    private static void recordProviderSuccess(String provider) {
        String key = provider == null ? "default" : provider;
        LAST_CALL_MS.put(key, System.currentTimeMillis());
        Long adapted = ADAPTIVE_DELAY_MS.get(key);
        if (adapted != null && adapted > 0) {
            // Gently decay adaptive cool-down on clean responses
            long next = Math.max(0L, adapted - 1000L);
            ADAPTIVE_DELAY_MS.put(key, next);
        }
    }

    private static void recordProviderRateLimit(String provider) {
        String key = provider == null ? "default" : provider;
        LAST_CALL_MS.put(key, System.currentTimeMillis());
        Long adapted = ADAPTIVE_DELAY_MS.get(key);
        long cur = adapted != null ? adapted : getBaseMinDelayMs(key);
        long bumped = Math.min(12000L, cur + 2500L);
        ADAPTIVE_DELAY_MS.put(key, bumped);
    }

    public static CompletionResult chatCompletion(
            String provider,
            String baseUrl,
            String apiKey,
            String model,
            JSONArray messages,
            JSONArray tools,
            double temperature,
            int maxTokens,
            AtomicBoolean cancelled,
            StreamListener listener
    ) throws IOException, JSONException {
        IOException lastError = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            if (cancelled != null && cancelled.get()) {
                return new CompletionResult();
            }
            enforceProviderPacing(provider, cancelled);
            if (cancelled != null && cancelled.get()) {
                return new CompletionResult();
            }
            try {
                CompletionResult res = executeSingleRequest(
                        provider, baseUrl, apiKey, model, messages, tools, temperature, maxTokens, cancelled, listener);
                recordProviderSuccess(provider);
                return res;
            } catch (RetryableHttpException e) {
                lastError = e;
                if (e.isRateLimit) {
                    recordProviderRateLimit(provider);
                }
                if (attempt >= MAX_RETRIES || (cancelled != null && cancelled.get())) {
                    throw e;
                }
                int baseWait = e.retryAfterSec > 0 ? Math.min(45, e.retryAfterSec) : (3 * (1 << Math.min(attempt, 4)));
                int jitter = JITTER_RNG.nextInt(3);
                int waitSec = Math.min(45, baseWait + jitter);
                if (listener != null) {
                    listener.onRetryWait(attempt + 1, MAX_RETRIES, waitSec, e.shortReason);
                }
                sleepInterruptible(waitSec * 1000L, cancelled);
            } catch (UnknownHostException e) {
                lastError = e;
                if (attempt >= MAX_RETRIES || (cancelled != null && cancelled.get())) {
                    throw new IOException("Network unreachable (" + e.getMessage() + "). Check your connection and retry.");
                }
                int waitSec = Math.min(20, 3 + attempt * 2);
                if (listener != null) {
                    listener.onRetryWait(attempt + 1, MAX_RETRIES, waitSec, "Network reconnect");
                }
                sleepInterruptible(waitSec * 1000L, cancelled);
            } catch (SocketTimeoutException e) {
                lastError = e;
                if (attempt >= MAX_RETRIES || (cancelled != null && cancelled.get())) {
                    throw new IOException("Provider timed out after retries. Try a faster model or smaller step.");
                }
                int waitSec = Math.min(20, 3 + attempt * 2);
                if (listener != null) {
                    listener.onRetryWait(attempt + 1, MAX_RETRIES, waitSec, "Timeout retry");
                }
                sleepInterruptible(waitSec * 1000L, cancelled);
            } catch (ConnectException e) {
                lastError = e;
                if (attempt >= MAX_RETRIES || (cancelled != null && cancelled.get())) {
                    throw new IOException("Connection failed (" + e.getMessage() + ").");
                }
                int waitSec = Math.min(20, 3 + attempt * 2);
                if (listener != null) {
                    listener.onRetryWait(attempt + 1, MAX_RETRIES, waitSec, "Reconnecting");
                }
                sleepInterruptible(waitSec * 1000L, cancelled);
            } catch (SocketException e) {
                lastError = e;
                if (attempt >= MAX_RETRIES || (cancelled != null && cancelled.get())) {
                    throw new IOException("Connection dropped (" + e.getMessage() + ").");
                }
                int waitSec = Math.min(18, 2 + attempt * 2);
                if (listener != null) {
                    listener.onRetryWait(attempt + 1, MAX_RETRIES, waitSec, "Stream dropped, retrying");
                }
                sleepInterruptible(waitSec * 1000L, cancelled);
            } catch (EOFException e) {
                lastError = e;
                if (attempt >= MAX_RETRIES || (cancelled != null && cancelled.get())) {
                    throw new IOException("Upstream closed stream unexpectedly.");
                }
                int waitSec = Math.min(15, 2 + attempt * 2);
                if (listener != null) {
                    listener.onRetryWait(attempt + 1, MAX_RETRIES, waitSec, "Upstream reset, retrying");
                }
                sleepInterruptible(waitSec * 1000L, cancelled);
            }
        }
        throw lastError != null ? lastError : new IOException("Request failed");
    }

    private static class RetryableHttpException extends IOException {
        final int retryAfterSec;
        final String shortReason;
        final boolean isRateLimit;

        RetryableHttpException(String message, int retryAfterSec, String shortReason, boolean isRateLimit) {
            super(message);
            this.retryAfterSec = retryAfterSec;
            this.shortReason = shortReason;
            this.isRateLimit = isRateLimit;
        }
    }

    private static int parseRetrySeconds(HttpURLConnection conn) {
        String[] headers = new String[]{"Retry-After", "x-ratelimit-reset-requests", "x-ratelimit-reset-tokens"};
        for (String h : headers) {
            String val = conn.getHeaderField(h);
            if (val == null || val.trim().isEmpty()) continue;
            String clean = val.trim().toLowerCase();
            try {
                if (clean.endsWith("ms")) {
                    double ms = Double.parseDouble(clean.substring(0, clean.length() - 2));
                    return Math.max(1, (int) Math.ceil(ms / 1000.0));
                }
                if (clean.endsWith("s")) {
                    double s = Double.parseDouble(clean.substring(0, clean.length() - 1));
                    return Math.max(1, (int) Math.ceil(s));
                }
                double s = Double.parseDouble(clean);
                if (s > 0 && s < 120) return (int) Math.ceil(s);
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private static void sleepInterruptible(long ms, AtomicBoolean cancelled) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancelled != null && cancelled.get()) return;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static CompletionResult executeSingleRequest(
            String provider,
            String baseUrl,
            String apiKey,
            String model,
            JSONArray messages,
            JSONArray tools,
            double temperature,
            int maxTokens,
            AtomicBoolean cancelled,
            StreamListener listener
    ) throws IOException, JSONException {
        String cleanBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String endpoint = cleanBase + "/chat/completions";

        JSONObject payload = new JSONObject();
        payload.put("model", model);
        payload.put("messages", messages);
        payload.put("temperature", temperature);
        if (maxTokens > 0) {
            payload.put("max_tokens", maxTokens);
        }
        payload.put("stream", true);
        if (tools != null && tools.length() > 0) {
            payload.put("tools", tools);
            payload.put("tool_choice", "auto");
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(240000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "text/event-stream, application/json");
        conn.setRequestProperty("Connection", "keep-alive");
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
        }

        if (ConfigStore.PROVIDER_OPENROUTER.equals(provider)) {
            conn.setRequestProperty("HTTP-Referer", "https://aura-ide.local");
            conn.setRequestProperty("X-Title", "AURA Android IDE");
        }

        byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        OutputStream os = conn.getOutputStream();
        try {
            os.write(bodyBytes);
            os.flush();
        } finally {
            os.close();
        }

        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            int retrySec = parseRetrySeconds(conn);
            String errBody = readAll(conn.getErrorStream());
            conn.disconnect();
            String msg = "HTTP " + code + " from " + provider + ": " + errBody;
            if (code == 429) {
                throw new RetryableHttpException(msg, retrySec, "Rate limited (429)", true);
            }
            if (code == 408 || code == 500 || code == 502 || code == 503 || code == 504
                    || (code >= 520 && code <= 524)) {
                throw new RetryableHttpException(msg, retrySec, "Upstream timeout/busy (" + code + ")", false);
            }
            throw new IOException(msg);
        }

        String contentType = conn.getContentType();
        CompletionResult result = new CompletionResult();

        if (contentType != null && contentType.toLowerCase().contains("application/json")) {
            String raw = readAll(conn.getInputStream());
            conn.disconnect();
            parseNonStreamingResponse(raw, result, listener);
            return result;
        }

        BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder contentBuf = new StringBuilder();
        StringBuilder reasoningBuf = new StringBuilder();
        Map<Integer, StringBuilder> tcIds = new LinkedHashMap<Integer, StringBuilder>();
        Map<Integer, StringBuilder> tcNames = new LinkedHashMap<Integer, StringBuilder>();
        Map<Integer, StringBuilder> tcArgs = new LinkedHashMap<Integer, StringBuilder>();

        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancelled != null && cancelled.get()) {
                    break;
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith(":")) {
                    continue;
                }
                if (trimmed.startsWith("data:")) {
                    String data = trimmed.substring(5).trim();
                    if ("[DONE]".equals(data)) {
                        break;
                    }
                    try {
                        JSONObject chunk = new JSONObject(data);
                        JSONArray choices = chunk.optJSONArray("choices");
                        if (choices == null || choices.length() == 0) continue;
                        JSONObject c0 = choices.getJSONObject(0);
                        if (!c0.isNull("finish_reason")) {
                            result.finishReason = c0.optString("finish_reason", "");
                        }
                        JSONObject delta = c0.optJSONObject("delta");
                        if (delta == null) continue;

                        String rDelta = null;
                        if (!delta.isNull("reasoning_content")) {
                            rDelta = delta.optString("reasoning_content", "");
                        } else if (!delta.isNull("reasoning")) {
                            rDelta = delta.optString("reasoning", "");
                        }
                        if (rDelta != null && !rDelta.isEmpty()) {
                            reasoningBuf.append(rDelta);
                            if (listener != null) listener.onReasoningDelta(rDelta);
                        }

                        if (!delta.isNull("content")) {
                            String cDelta = delta.optString("content", "");
                            if (!cDelta.isEmpty()) {
                                contentBuf.append(cDelta);
                                if (listener != null) listener.onContentDelta(cDelta);
                            }
                        }

                        JSONArray tcDeltas = delta.optJSONArray("tool_calls");
                        if (tcDeltas != null) {
                            for (int i = 0; i < tcDeltas.length(); i++) {
                                JSONObject tc = tcDeltas.getJSONObject(i);
                                int idx = tc.optInt("index", i);
                                if (!tcIds.containsKey(idx)) {
                                    tcIds.put(idx, new StringBuilder());
                                    tcNames.put(idx, new StringBuilder());
                                    tcArgs.put(idx, new StringBuilder());
                                }
                                if (!tc.isNull("id")) {
                                    String idPart = tc.optString("id", "");
                                    if (!idPart.isEmpty()) tcIds.get(idx).append(idPart);
                                }
                                JSONObject fn = tc.optJSONObject("function");
                                if (fn != null) {
                                    if (!fn.isNull("name")) {
                                        tcNames.get(idx).append(fn.optString("name", ""));
                                    }
                                    if (!fn.isNull("arguments")) {
                                        tcArgs.get(idx).append(fn.optString("arguments", ""));
                                    }
                                }
                            }
                        }
                    } catch (JSONException ignored) {
                    }
                }
            }
        } finally {
            reader.close();
            conn.disconnect();
        }

        result.content = contentBuf.toString();
        result.reasoning = reasoningBuf.toString();
        for (Integer idx : tcIds.keySet()) {
            String id = tcIds.get(idx).toString();
            if (id.isEmpty()) id = "call_" + idx + "_" + System.currentTimeMillis();
            String name = tcNames.get(idx).toString();
            String args = tcArgs.get(idx).toString();
            if (!name.isEmpty()) {
                result.toolCalls.add(new ToolCall(id, name, args));
            }
        }
        return result;
    }

    private static void parseNonStreamingResponse(String raw, CompletionResult result, StreamListener listener)
            throws JSONException {
        JSONObject obj = new JSONObject(raw);
        JSONArray choices = obj.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return;
        JSONObject c0 = choices.getJSONObject(0);
        result.finishReason = c0.optString("finish_reason", "");
        JSONObject msg = c0.optJSONObject("message");
        if (msg == null) return;
        if (!msg.isNull("reasoning_content")) {
            result.reasoning = msg.optString("reasoning_content", "");
            if (!result.reasoning.isEmpty() && listener != null) {
                listener.onReasoningDelta(result.reasoning);
            }
        }
        if (!msg.isNull("content")) {
            result.content = msg.optString("content", "");
            if (!result.content.isEmpty() && listener != null) {
                listener.onContentDelta(result.content);
            }
        }
        JSONArray tcs = msg.optJSONArray("tool_calls");
        if (tcs != null) {
            for (int i = 0; i < tcs.length(); i++) {
                JSONObject tc = tcs.getJSONObject(i);
                JSONObject fn = tc.optJSONObject("function");
                if (fn != null) {
                    result.toolCalls.add(new ToolCall(
                            tc.optString("id", "call_" + i),
                            fn.optString("name", ""),
                            fn.optString("arguments", "{}")
                    ));
                }
            }
        }
    }

    public static JSONArray fetchModels(String provider, String baseUrl, String apiKey)
            throws IOException, JSONException {
        String cleanBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String endpoint = cleanBase + "/models";
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(30000);
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
        }
        if (ConfigStore.PROVIDER_OPENROUTER.equals(provider)) {
            conn.setRequestProperty("HTTP-Referer", "https://aura-ide.local");
            conn.setRequestProperty("X-Title", "AURA Android IDE");
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            String err = readAll(conn.getErrorStream());
            conn.disconnect();
            throw new IOException("HTTP " + code + ": " + err);
        }
        String raw = readAll(conn.getInputStream());
        conn.disconnect();
        JSONObject obj = new JSONObject(raw);
        JSONArray data = obj.optJSONArray("data");
        JSONArray ids = new JSONArray();
        if (data != null) {
            for (int i = 0; i < data.length() && ids.length() < 200; i++) {
                JSONObject item = data.optJSONObject(i);
                if (item != null && item.has("id")) {
                    ids.put(item.optString("id"));
                }
            }
        }
        return ids;
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append("\n");
            }
        } finally {
            br.close();
        }
        return sb.toString().trim();
    }
}
