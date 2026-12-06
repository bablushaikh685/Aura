package com.antigravity.ide;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

public class ConfigStore {
    private static final String PREFS_NAME = "antigravity_ide_config";

    public static final String PROVIDER_OPENCODE = "opencode";
    public static final String PROVIDER_OPENCODE_GO = "opencode_go";
    public static final String PROVIDER_NVIDIA = "nvidia";
    public static final String PROVIDER_OPENROUTER = "openrouter";
    public static final String PROVIDER_OLLAMA = "ollama";

    public static final String PERM_REQUEST_REVIEW = "request_review";
    public static final String PERM_DEFAULT = "default";
    public static final String PERM_AUTO = "auto";
    public static final String PERM_MANUAL = "manual";
    public static final String PERM_PLAN = "plan";
    public static final String PERM_TURBO = "turbo";

    public static final String MODE_LITE = "lite";
    public static final String MODE_BALANCE = "balance";
    public static final String MODE_MAX = "max";
    public static final String MODE_ULTRA_CODE = "ultra_code";

    private static final Map<String, String[]> PROVIDER_DEFAULTS = new LinkedHashMap<String, String[]>();
    static {
        // { baseUrl, defaultModel, defaultKey }
        PROVIDER_DEFAULTS.put("opencode",    new String[]{"https://opencode.ai/zen/v1", "nemotron-3-ultra-free", "public"});
        PROVIDER_DEFAULTS.put("opencode_go", new String[]{"https://opencode.ai/zen/go/v1", "deepseek-v4-pro", ""});
        PROVIDER_DEFAULTS.put("nvidia",      new String[]{"https://integrate.api.nvidia.com/v1", "meta/llama-3.3-70b-instruct", ""});
        PROVIDER_DEFAULTS.put("openrouter",  new String[]{"https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4", ""});
        PROVIDER_DEFAULTS.put("openai",      new String[]{"https://api.openai.com/v1", "gpt-4.1", ""});
        PROVIDER_DEFAULTS.put("gemini",      new String[]{"https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-pro", ""});
        PROVIDER_DEFAULTS.put("groq",        new String[]{"https://api.groq.com/openai/v1", "llama-3.3-70b-versatile", ""});
        PROVIDER_DEFAULTS.put("deepseek",    new String[]{"https://api.deepseek.com/v1", "deepseek-chat", ""});
        PROVIDER_DEFAULTS.put("xai",         new String[]{"https://api.x.ai/v1", "grok-3", ""});
        PROVIDER_DEFAULTS.put("mistral",     new String[]{"https://api.mistral.ai/v1", "codestral-latest", ""});
        PROVIDER_DEFAULTS.put("together",    new String[]{"https://api.together.xyz/v1", "Qwen/Qwen2.5-Coder-32B-Instruct", ""});
        PROVIDER_DEFAULTS.put("cerebras",    new String[]{"https://api.cerebras.ai/v1", "llama-3.3-70b", ""});
        PROVIDER_DEFAULTS.put("fireworks",   new String[]{"https://api.fireworks.ai/inference/v1", "accounts/fireworks/models/deepseek-r1", ""});
        PROVIDER_DEFAULTS.put("ollama",      new String[]{"http://127.0.0.1:11434/v1", "qwen2.5-coder:7b", "ollama"});
        PROVIDER_DEFAULTS.put("custom",      new String[]{"https://api.openai.com/v1", "gpt-4o-mini", ""});
    }

    private final SharedPreferences prefs;

    public ConfigStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        sealLegacySecrets();
    }

    /** One-time upgrade: encrypt keys saved by older versions in plain text. */
    private void sealLegacySecrets() {
        SharedPreferences.Editor ed = prefs.edit();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            String k = e.getKey();
            boolean secret = k.equals("github_token") || k.equals("nvidia_api_key") || k.equals("openrouter_api_key")
                    || (k.startsWith("prov_") && k.endsWith("_key"));
            if (secret && e.getValue() instanceof String) {
                String v = (String) e.getValue();
                if (!v.isEmpty() && !SecretBox.isSealed(v)) ed.putString(k, SecretBox.seal(v));
            }
        }
        ed.apply();
    }

    public String getProvider() { return prefs.getString("provider", PROVIDER_NVIDIA); }

    public String getProviderApiKey(String id) { return SecretBox.unseal(rawProviderApiKey(id)); }

    private String rawProviderApiKey(String id) {
        if ("nvidia".equals(id)) {
            String legacy = prefs.getString("nvidia_api_key", "");
            return prefs.getString("prov_nvidia_key", legacy);
        }
        if ("openrouter".equals(id)) {
            String legacy = prefs.getString("openrouter_api_key", "");
            return prefs.getString("prov_openrouter_key", legacy);
        }
        String[] def = PROVIDER_DEFAULTS.get(id);
        return prefs.getString("prov_" + id + "_key", def != null ? def[2] : "");
    }

    public String getProviderBaseUrl(String id) {
        if ("nvidia".equals(id)) {
            String legacy = prefs.getString("nvidia_base_url", "https://integrate.api.nvidia.com/v1");
            return prefs.getString("prov_nvidia_url", legacy);
        }
        if ("openrouter".equals(id)) {
            String legacy = prefs.getString("openrouter_base_url", "https://openrouter.ai/api/v1");
            return prefs.getString("prov_openrouter_url", legacy);
        }
        String[] def = PROVIDER_DEFAULTS.get(id);
        return prefs.getString("prov_" + id + "_url", def != null ? def[0] : "https://api.openai.com/v1");
    }

    public String getProviderModel(String id) {
        if ("nvidia".equals(id)) {
            String legacy = prefs.getString("nvidia_model", "meta/llama-3.3-70b-instruct");
            return prefs.getString("prov_nvidia_model", legacy);
        }
        if ("openrouter".equals(id)) {
            String legacy = prefs.getString("openrouter_model", "anthropic/claude-sonnet-4");
            return prefs.getString("prov_openrouter_model", legacy);
        }
        String[] def = PROVIDER_DEFAULTS.get(id);
        return prefs.getString("prov_" + id + "_model", def != null ? def[1] : "");
    }

    public String getActiveApiKey() { return getProviderApiKey(getProvider()); }
    public String getActiveBaseUrl() { return getProviderBaseUrl(getProvider()); }
    public String getActiveModel() { return getProviderModel(getProvider()); }

    public String getPermissionPreset() { return prefs.getString("permission_preset", PERM_MANUAL); }
    public void setPermissionPreset(String preset) { prefs.edit().putString("permission_preset", preset).apply(); }
    public String getTokenMode() { return prefs.getString("token_mode", MODE_BALANCE); }
    public void setTokenMode(String mode) { if (mode != null) prefs.edit().putString("token_mode", mode).apply(); }
    public boolean isSwarmMode() { return prefs.getBoolean("swarm_mode", false); }
    public void setSwarmMode(boolean enabled) { prefs.edit().putBoolean("swarm_mode", enabled).apply(); }
    public boolean isVerifyAnswer() { return prefs.getBoolean("verify_answer", true); }
    public void setVerifyAnswer(boolean enabled) { prefs.edit().putBoolean("verify_answer", enabled).apply(); }
    public boolean isBackground247() { return prefs.getBoolean("background_247", false); }
    public void setBackground247(boolean enabled) { prefs.edit().putBoolean("background_247", enabled).apply(); }
    public boolean isOnboardingDone() { return prefs.getBoolean("onboarding_done", false); }
    public void setOnboardingDone(boolean done) { prefs.edit().putBoolean("onboarding_done", done).apply(); }
    public String getCustomInstructions() { return prefs.getString("custom_instructions", ""); }
    public void setCustomInstructions(String text) { prefs.edit().putString("custom_instructions", text == null ? "" : text.trim()).apply(); }
    public String getGithubToken() { return SecretBox.unseal(prefs.getString("github_token", "")); }
    public void setGithubToken(String token) { prefs.edit().putString("github_token", SecretBox.seal(token == null ? "" : token.trim())).apply(); }

    public String getAccentColor() { return prefs.getString("accent_color", "#60a5fa"); }
    public String getBgStyle() { return prefs.getString("bg_style", "obsidian"); }
    public String getFontFamily() { return prefs.getString("font_family", "system"); }

    public boolean isPluginGithubAuto() { return prefs.getBoolean("plugin_github_auto", true); }
    public boolean isPluginVideoStudio() { return prefs.getBoolean("plugin_video_studio", true); }
    public boolean isPluginWebFetch() { return prefs.getBoolean("plugin_web_fetch", true); }
    public boolean isPluginStrictLint() { return prefs.getBoolean("plugin_strict_lint", true); }
    public boolean isPluginAutoApk() { return prefs.getBoolean("plugin_auto_apk", true); }
    public boolean isPluginSecurityAudit() { return prefs.getBoolean("plugin_security_audit", false); }
    public boolean isPluginAutoDocs() { return prefs.getBoolean("plugin_auto_docs", false); }
    public boolean isPluginPerfOpt() { return prefs.getBoolean("plugin_perf_opt", true); }

    public int getMaxSteps() {
        int base = prefs.getInt("max_steps", 25);
        if (base <= 0) return 100;
        if (MODE_ULTRA_CODE.equals(getTokenMode()) && base < 30) return 30;
        return base;
    }

    public double getTemperature() {
        return Double.longBitsToDouble(prefs.getLong("temperature_bits", Double.doubleToLongBits(0.2)));
    }

    public String getActiveWorkspace() { return prefs.getString("active_workspace", "starter-app"); }
    public void setActiveWorkspace(String name) { prefs.edit().putString("active_workspace", name).apply(); }

    public int computeMaxTokens(String userPrompt) {
        String mode = getTokenMode();
        int promptLen = userPrompt == null ? 0 : userPrompt.trim().length();
        boolean complex = promptLen > 240
                || (userPrompt != null && (userPrompt.toLowerCase().contains("full")
                || userPrompt.toLowerCase().contains("complete")
                || userPrompt.toLowerCase().contains("app")
                || userPrompt.toLowerCase().contains("video")
                || userPrompt.toLowerCase().contains("three.js")));

        if (MODE_LITE.equals(mode)) return complex ? 6144 : 4096;
        if (MODE_MAX.equals(mode)) return complex ? 16384 : 12288;
        if (MODE_ULTRA_CODE.equals(mode)) return 32768;
        return complex ? 10240 : 8192;
    }

    public void saveFromJson(String jsonStr) throws JSONException {
        JSONObject obj = new JSONObject(jsonStr);
        SharedPreferences.Editor ed = prefs.edit();
        if (obj.has("provider")) ed.putString("provider", obj.optString("provider", PROVIDER_NVIDIA));
        if (obj.has("providers")) {
            JSONObject provs = obj.optJSONObject("providers");
            if (provs != null) {
                Iterator<String> keys = provs.keys();
                while (keys.hasNext()) {
                    String pid = keys.next();
                    JSONObject p = provs.optJSONObject(pid);
                    if (p == null) continue;
                    if (p.has("apiKey")) ed.putString("prov_" + pid + "_key", SecretBox.seal(p.optString("apiKey", "").trim()));
                    if (p.has("baseUrl")) ed.putString("prov_" + pid + "_url", p.optString("baseUrl", "").trim());
                    if (p.has("model")) ed.putString("prov_" + pid + "_model", p.optString("model", "").trim());
                }
            }
        }
        if (obj.has("permissionPreset")) ed.putString("permission_preset", obj.optString("permissionPreset", PERM_MANUAL));
        if (obj.has("tokenMode")) ed.putString("token_mode", obj.optString("tokenMode", MODE_BALANCE));
        if (obj.has("swarmMode")) ed.putBoolean("swarm_mode", obj.optBoolean("swarmMode", false));
        if (obj.has("verifyAnswer")) ed.putBoolean("verify_answer", obj.optBoolean("verifyAnswer", true));
        if (obj.has("background247")) ed.putBoolean("background_247", obj.optBoolean("background247", true));
        if (obj.has("customInstructions")) ed.putString("custom_instructions", obj.optString("customInstructions", "").trim());
        if (obj.has("githubToken")) ed.putString("github_token", SecretBox.seal(obj.optString("githubToken", "").trim()));
        if (obj.has("accentColor")) ed.putString("accent_color", obj.optString("accentColor", "#60a5fa"));
        if (obj.has("bgStyle")) ed.putString("bg_style", obj.optString("bgStyle", "obsidian"));
        if (obj.has("fontFamily")) ed.putString("font_family", obj.optString("fontFamily", "system"));
        if (obj.has("pluginGithubAuto")) ed.putBoolean("plugin_github_auto", obj.optBoolean("pluginGithubAuto", true));
        if (obj.has("pluginVideoStudio")) ed.putBoolean("plugin_video_studio", obj.optBoolean("pluginVideoStudio", true));
        if (obj.has("pluginWebFetch")) ed.putBoolean("plugin_web_fetch", obj.optBoolean("pluginWebFetch", true));
        if (obj.has("pluginStrictLint")) ed.putBoolean("plugin_strict_lint", obj.optBoolean("pluginStrictLint", true));
        if (obj.has("pluginAutoApk")) ed.putBoolean("plugin_auto_apk", obj.optBoolean("pluginAutoApk", true));
        if (obj.has("pluginSecurityAudit")) ed.putBoolean("plugin_security_audit", obj.optBoolean("pluginSecurityAudit", false));
        if (obj.has("pluginAutoDocs")) ed.putBoolean("plugin_auto_docs", obj.optBoolean("pluginAutoDocs", false));
        if (obj.has("pluginPerfOpt")) ed.putBoolean("plugin_perf_opt", obj.optBoolean("pluginPerfOpt", true));
        if (obj.has("maxSteps")) {
            int ms = obj.optInt("maxSteps", 25);
            ed.putInt("max_steps", Math.max(0, Math.min(100, ms)));
        }
        if (obj.has("temperature")) {
            double t = Math.max(0.0, Math.min(1.5, obj.optDouble("temperature", 0.2)));
            ed.putLong("temperature_bits", Double.doubleToLongBits(t));
        }
        ed.apply();
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("provider", getProvider());
            obj.put("activeModel", getActiveModel());
            JSONObject provs = new JSONObject();
            for (String pid : PROVIDER_DEFAULTS.keySet()) {
                JSONObject p = new JSONObject();
                p.put("apiKey", getProviderApiKey(pid));
                p.put("baseUrl", getProviderBaseUrl(pid));
                p.put("model", getProviderModel(pid));
                provs.put(pid, p);
            }
            obj.put("providers", provs);
            obj.put("permissionPreset", getPermissionPreset());
            obj.put("tokenMode", getTokenMode());
            obj.put("swarmMode", isSwarmMode());
            obj.put("verifyAnswer", isVerifyAnswer());
            obj.put("background247", isBackground247());
            obj.put("onboardingDone", isOnboardingDone());
            obj.put("customInstructions", getCustomInstructions());
            obj.put("githubToken", getGithubToken());
            obj.put("accentColor", getAccentColor());
            obj.put("bgStyle", getBgStyle());
            obj.put("fontFamily", getFontFamily());
            obj.put("pluginGithubAuto", isPluginGithubAuto());
            obj.put("pluginVideoStudio", isPluginVideoStudio());
            obj.put("pluginWebFetch", isPluginWebFetch());
            obj.put("pluginStrictLint", isPluginStrictLint());
            obj.put("pluginAutoApk", isPluginAutoApk());
            obj.put("pluginSecurityAudit", isPluginSecurityAudit());
            obj.put("pluginAutoDocs", isPluginAutoDocs());
            obj.put("pluginPerfOpt", isPluginPerfOpt());
            obj.put("maxSteps", prefs.getInt("max_steps", 25));
            obj.put("temperature", getTemperature());
            obj.put("activeWorkspace", getActiveWorkspace());
        } catch (JSONException ignored) {
        }
        return obj;
    }
}
