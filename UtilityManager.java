package com.antigravity.ide;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class UtilityManager {
    private final Context context;
    private final ConfigStore configStore;
    private final WorkspaceManager workspaceManager;

    public UtilityManager(Context context, ConfigStore configStore, WorkspaceManager workspaceManager) {
        this.context = context.getApplicationContext();
        this.configStore = configStore;
        this.workspaceManager = workspaceManager;
    }

    public String cloneGithubRepo(String repoInput, String branch, String tokenOverride) throws IOException {
        String clean = parseOwnerRepo(repoInput);
        if (clean == null) {
            throw new IOException("Invalid GitHub repo. Use 'owner/repo' or 'https://github.com/owner/repo'.");
        }
        String repoName = clean.substring(clean.indexOf('/') + 1);
        String apiUrl = "https://api.github.com/repos/" + clean + "/zipball";
        if (branch != null && !branch.trim().isEmpty()) {
            apiUrl += "/" + branch.trim();
        }

        String token = (tokenOverride != null && !tokenOverride.trim().isEmpty())
                ? tokenOverride.trim() : configStore.getGithubToken();

        HttpURLConnection conn = openRedirectedGet(apiUrl, token, 5);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("GitHub API returned HTTP " + code + " for " + clean
                    + (code == 404 ? " (check repo name/branch or add a GitHub Token for private repos)" : ""));
        }

        workspaceManager.createWorkspace(repoName);
        File targetRoot = workspaceManager.getActiveWorkspaceDir().getCanonicalFile();
        String targetRootPath = targetRoot.getPath() + File.separator;

        int extractedFiles = 0;
        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(conn.getInputStream()));
        try {
            ZipEntry entry;
            byte[] buf = new byte[8192];
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                int slash = name.indexOf('/');
                if (slash < 0 || slash == name.length() - 1) {
                    zis.closeEntry();
                    continue;
                }
                String rel = name.substring(slash + 1);
                if (rel.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                File outFile = new File(targetRoot, rel).getCanonicalFile();
                if (!outFile.getPath().startsWith(targetRootPath)) {
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    FileOutputStream fos = new FileOutputStream(outFile);
                    try {
                        int n;
                        while ((n = zis.read(buf)) != -1) {
                            fos.write(buf, 0, n);
                        }
                    } finally {
                        fos.close();
                    }
                    extractedFiles++;
                }
                zis.closeEntry();
            }
        } finally {
            zis.close();
            conn.disconnect();
        }

        return "Cloned " + clean + " into workspace '" + repoName + "' (" + extractedFiles + " files).";
    }

    private HttpURLConnection openRedirectedGet(String urlStr, String token, int maxRedirects) throws IOException {
        String current = urlStr;
        for (int i = 0; i <= maxRedirects; i++) {
            NetGuard.assertPublicUrl(current);
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "AURA-Android-IDE");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            if (token != null && !token.isEmpty() && "api.github.com".equals(new URL(current).getHost())) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location header");
                current = loc;
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects from GitHub");
    }

    private String parseOwnerRepo(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.startsWith("https://github.com/")) s = s.substring("https://github.com/".length());
        else if (s.startsWith("http://github.com/")) s = s.substring("http://github.com/".length());
        else if (s.startsWith("github.com/")) s = s.substring("github.com/".length());
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        String[] parts = s.split("/");
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null;
        return parts[0] + "/" + parts[1];
    }

    public String scaffoldProject(String template, String projectName) throws IOException {
        String cleanName = (projectName == null || projectName.trim().isEmpty())
                ? template + "-app"
                : projectName.trim().replaceAll("[^a-zA-Z0-9._-]", "-");
        workspaceManager.createWorkspace(cleanName);

        if ("jetpack".equals(template)) {
            scaffoldJetpackApp(cleanName);
            return "Created Native Jetpack Compose project '" + cleanName + "'.";
        } else if ("android_apk".equals(template)) {
            scaffoldTermuxAndroidApp(cleanName);
            return "Created Native Android APK project '" + cleanName + "' with 1-tap build script.";
        } else if ("php".equals(template)) {
            scaffoldPhpApp(cleanName);
            return "Created PHP Web App project '" + cleanName + "'.";
        } else {
            throw new IOException("Unknown template: " + template + " (use jetpack, android_apk, or php)");
        }
    }

    private void scaffoldJetpackApp(String name) throws IOException {
        String pkg = "com.antigravity." + name.toLowerCase().replaceAll("[^a-z0-9]", "");
        workspaceManager.writeFile("settings.gradle.kts",
                "pluginManagement {\n"
                        + "    repositories { google(); mavenCentral(); gradlePluginPortal() }\n"
                        + "}\n"
                        + "dependencyResolutionManagement {\n"
                        + "    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)\n"
                        + "    repositories { google(); mavenCentral() }\n"
                        + "}\n"
                        + "rootProject.name = \"" + name + "\"\n"
                        + "include(\":app\")\n");
        workspaceManager.writeFile("app/build.gradle.kts",
                "plugins {\n"
                        + "    id(\"com.android.application\") version \"8.5.2\"\n"
                        + "    id(\"org.jetbrains.kotlin.android\") version \"2.0.0\"\n"
                        + "    id(\"org.jetbrains.kotlin.plugin.compose\") version \"2.0.0\"\n"
                        + "}\n"
                        + "android {\n"
                        + "    namespace = \"" + pkg + "\"\n"
                        + "    compileSdk = 34\n"
                        + "    defaultConfig {\n"
                        + "        applicationId = \"" + pkg + "\"\n"
                        + "        minSdk = 26\n"
                        + "        targetSdk = 34\n"
                        + "        versionCode = 1\n"
                        + "        versionName = \"1.0\"\n"
                        + "    }\n"
                        + "    buildFeatures { compose = true }\n"
                        + "}\n"
                        + "dependencies {\n"
                        + "    implementation(platform(\"androidx.compose:compose-bom:2024.09.00\"))\n"
                        + "    implementation(\"androidx.activity:activity-compose:1.9.2\")\n"
                        + "    implementation(\"androidx.compose.material3:material3\")\n"
                        + "    implementation(\"androidx.compose.ui:ui\")\n"
                        + "}\n");
        workspaceManager.writeFile("app/src/main/AndroidManifest.xml",
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n"
                        + "    <application android:label=\"" + name + "\" android:theme=\"@android:style/Theme.Material.NoActionBar\">\n"
                        + "        <activity android:name=\".MainActivity\" android:exported=\"true\">\n"
                        + "            <intent-filter>\n"
                        + "                <action android:name=\"android.intent.action.MAIN\" />\n"
                        + "                <category android:name=\"android.intent.category.LAUNCHER\" />\n"
                        + "            </intent-filter>\n"
                        + "        </activity>\n"
                        + "    </application>\n"
                        + "</manifest>\n");
        workspaceManager.writeFile("app/src/main/java/" + pkg.replace('.', '/') + "/MainActivity.kt",
                "package " + pkg + "\n\n"
                        + "import android.os.Bundle\n"
                        + "import androidx.activity.ComponentActivity\n"
                        + "import androidx.activity.compose.setContent\n"
                        + "import androidx.compose.foundation.layout.*\n"
                        + "import androidx.compose.material3.*\n"
                        + "import androidx.compose.runtime.*\n"
                        + "import androidx.compose.ui.Alignment\n"
                        + "import androidx.compose.ui.Modifier\n"
                        + "import androidx.compose.ui.unit.dp\n\n"
                        + "class MainActivity : ComponentActivity() {\n"
                        + "    override fun onCreate(savedInstanceState: Bundle?) {\n"
                        + "        super.onCreate(savedInstanceState)\n"
                        + "        setContent {\n"
                        + "            MaterialTheme(colorScheme = darkColorScheme()) {\n"
                        + "                Surface(modifier = Modifier.fillMaxSize()) {\n"
                        + "                    var count by remember { mutableStateOf(0) }\n"
                        + "                    Column(\n"
                        + "                        modifier = Modifier.fillMaxSize().padding(24.dp),\n"
                        + "                        verticalArrangement = Arrangement.Center,\n"
                        + "                        horizontalAlignment = Alignment.CenterHorizontally\n"
                        + "                    ) {\n"
                        + "                        Text(\"" + name + "\", style = MaterialTheme.typography.headlineMedium)\n"
                        + "                        Spacer(Modifier.height(16.dp))\n"
                        + "                        Button(onClick = { count++ }) {\n"
                        + "                            Text(\"Tapped $count times\")\n"
                        + "                        }\n"
                        + "                    }\n"
                        + "                }\n"
                        + "            }\n"
                        + "        }\n"
                        + "    }\n"
                        + "}\n");
    }

    private void scaffoldTermuxAndroidApp(String name) throws IOException {
        String pkg = "com.antigravity." + name.toLowerCase().replaceAll("[^a-z0-9]", "");
        workspaceManager.writeFile("AndroidManifest.xml",
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"\n"
                        + "    package=\"" + pkg + "\" android:versionCode=\"1\" android:versionName=\"1.0\">\n"
                        + "    <uses-sdk android:minSdkVersion=\"26\" android:targetSdkVersion=\"29\" />\n"
                        + "    <application android:label=\"" + name + "\" android:theme=\"@android:style/Theme.Material.NoActionBar\">\n"
                        + "        <activity android:name=\".MainActivity\" android:exported=\"true\">\n"
                        + "            <intent-filter>\n"
                        + "                <action android:name=\"android.intent.action.MAIN\" />\n"
                        + "                <category android:name=\"android.intent.category.LAUNCHER\" />\n"
                        + "            </intent-filter>\n"
                        + "        </activity>\n"
                        + "    </application>\n"
                        + "</manifest>\n");
        workspaceManager.writeFile("src/" + pkg.replace('.', '/') + "/MainActivity.java",
                "package " + pkg + ";\n\n"
                        + "import android.app.Activity;\n"
                        + "import android.graphics.Color;\n"
                        + "import android.os.Bundle;\n"
                        + "import android.view.Gravity;\n"
                        + "import android.widget.Button;\n"
                        + "import android.widget.LinearLayout;\n"
                        + "import android.widget.TextView;\n\n"
                        + "public class MainActivity extends Activity {\n"
                        + "    private int count = 0;\n"
                        + "    @Override\n"
                        + "    protected void onCreate(Bundle savedInstanceState) {\n"
                        + "        super.onCreate(savedInstanceState);\n"
                        + "        LinearLayout root = new LinearLayout(this);\n"
                        + "        root.setOrientation(LinearLayout.VERTICAL);\n"
                        + "        root.setGravity(Gravity.CENTER);\n"
                        + "        root.setBackgroundColor(Color.parseColor(\"#111215\"));\n"
                        + "        final TextView tv = new TextView(this);\n"
                        + "        tv.setText(\"" + name + "\");\n"
                        + "        tv.setTextColor(Color.WHITE);\n"
                        + "        tv.setTextSize(24);\n"
                        + "        Button btn = new Button(this);\n"
                        + "        btn.setText(\"Tap me\");\n"
                        + "        btn.setOnClickListener(v -> tv.setText(\"Tapped \" + (++count) + \" times\"));\n"
                        + "        root.addView(tv);\n"
                        + "        root.addView(btn);\n"
                        + "        setContentView(root);\n"
                        + "    }\n"
                        + "}\n");
        workspaceManager.writeFile("build-termux.sh", generateEasyWorkspaceBuildScript(name));
    }

    private String generateEasyWorkspaceBuildScript(String appName) {
        return "#!/usr/bin/env bash\nset -euo pipefail\n"
                + "cd \"$(dirname \"$0\")\"\n"
                + "JAR=\"${HOME}/.cache/antigravity-ide/android-34.jar\"\n"
                + "KS=\"${HOME}/.cache/antigravity-ide/debug.keystore\"\n"
                + "if [ ! -f \"$JAR\" ]; then echo 'Run AntigravityIDE build once to cache android-34.jar'; exit 1; fi\n"
                + "if [ ! -f \"$KS\" ]; then\n"
                + "  mkdir -p \"$(dirname \"$KS\")\"\n"
                + "  keytool -genkeypair -keystore \"$KS\" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname \"CN=Local,O=Local,C=US\" >/dev/null 2>&1\n"
                + "fi\n"
                + "rm -rf build dist && mkdir -p build/gen build/classes build/dex dist\n"
                + "AAPT_ARGS=(-I \"$JAR\" --manifest AndroidManifest.xml --java build/gen --auto-add-overlay -o build/unsigned.apk)\n"
                + "[ -d assets ] && AAPT_ARGS+=(-A assets)\n"
                + "if [ -d res ] && [ -n \"$(find res -type f 2>/dev/null)\" ]; then aapt2 compile --dir res -o build/res.zip && AAPT_ARGS+=(build/res.zip); fi\n"
                + "aapt2 link \"${AAPT_ARGS[@]}\"\n"
                + "javac -source 1.8 -target 1.8 -encoding UTF-8 -classpath \"$JAR\" -d build/classes $(find build/gen src -name '*.java')\n"
                + "d8 --min-api 26 --lib \"$JAR\" --output build/dex $(find build/classes -name '*.class')\n"
                + "zip -j -q -u build/unsigned.apk build/dex/*.dex\n"
                + "apksigner sign --v1-signing-enabled true --v2-signing-enabled true --ks \"$KS\" --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out \"dist/" + appName + ".apk\" build/unsigned.apk\n"
                + "cp \"dist/" + appName + ".apk\" \"/storage/emulated/0/Download/" + appName + ".apk\"\n"
                + "echo 'BUILD OK -> /storage/emulated/0/Download/" + appName + ".apk'\n"
                + "command -v termux-open >/dev/null 2>&1 && termux-open \"/storage/emulated/0/Download/" + appName + ".apk\" || true\n";
    }

    private void scaffoldPhpApp(String name) throws IOException {
        workspaceManager.writeFile("index.php",
                "<?php\n$appName = '" + name + "';\n$time = date('Y-m-d H:i:s');\n?>\n"
                        + "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n  <meta charset=\"UTF-8\">\n"
                        + "  <title><?= htmlspecialchars($appName) ?></title>\n"
                        + "  <style>body{background:#111215;color:#eceef2;font-family:system-ui;padding:2rem;}</style>\n"
                        + "</head>\n<body>\n  <h1><?= htmlspecialchars($appName) ?> (PHP)</h1>\n"
                        + "  <p>Server time: <?= $time ?></p>\n"
                        + "  <p><a href=\"api.php\" style=\"color:#60a5fa\">Test JSON API →</a></p>\n"
                        + "</body>\n</html>\n");
        workspaceManager.writeFile("api.php",
                "<?php\nheader('Content-Type: application/json');\n"
                        + "echo json_encode(['app' => '" + name + "', 'status' => 'ok', 'php' => PHP_VERSION]);\n");
        workspaceManager.writeFile("run-php.sh", "#!/usr/bin/env bash\nphp -S 127.0.0.1:8080\n");
    }

    /**
     * One-Tap Easy APK Build Helper:
     * 1) Ensures build-termux.sh exists in the active workspace
     * 2) Exports workspace cleanly to /storage/emulated/0/Download/<name>
     * 3) Copies the 1-line Termux build command to Android clipboard
     * 4) Returns command & export path
     */
    public JSONObject prepareEasyApkBuild() throws IOException, JSONException {
        File wsDir = workspaceManager.getActiveWorkspaceDir();
        String name = wsDir.getName();
        File buildScript = new File(wsDir, "build-termux.sh");
        if (!buildScript.exists()) {
            workspaceManager.writeFile("build-termux.sh", generateEasyWorkspaceBuildScript(name));
        }
        String exportedPath = exportWorkspaceToDownloads();
        String cmd = "cp -r /storage/emulated/0/Download/" + name + " ~ && bash ~/" + name + "/build-termux.sh";
        copyToClipboard("Antigravity APK Build", cmd);

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("exportedPath", exportedPath);
        res.put("command", cmd);
        return res;
    }

    public boolean openTermuxApp() {
        try {
            Intent launch = context.getPackageManager().getLaunchIntentForPackage("com.termux");
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(launch);
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void copyToClipboard(String label, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        } catch (Exception ignored) {
        }
    }

    public JSONArray listInstallableApks() {
        JSONArray arr = new JSONArray();
        scanApksInDir(workspaceManager.getActiveWorkspaceDir(), arr, 0);
        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl != null && dl.exists() && dl.isDirectory()) {
            File[] files = dl.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().toLowerCase().endsWith(".apk")) {
                        addApkEntry(f, "Download", arr);
                    }
                }
            }
        }
        return arr;
    }

    private void scanApksInDir(File dir, JSONArray arr, int depth) {
        if (dir == null || !dir.exists() || depth > 3) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) scanApksInDir(f, arr, depth + 1);
            else if (f.getName().toLowerCase().endsWith(".apk")) addApkEntry(f, "Workspace", arr);
        }
    }

    private void addApkEntry(File f, String source, JSONArray arr) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("name", f.getName());
            obj.put("path", f.getAbsolutePath());
            obj.put("source", source);
            obj.put("sizeKb", Math.max(1, f.length() / 1024));
            arr.put(obj);
        } catch (JSONException ignored) {
        }
    }

    public void installApk(String absolutePath) throws IOException {
        File apk = new File(absolutePath);
        if (!apk.exists() || !apk.isFile()) {
            throw new IOException("APK not found: " + absolutePath);
        }
        Uri contentUri = ApkContentProvider.getUriForFile(apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(contentUri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        context.startActivity(intent);
    }

    public String exportWorkspaceToDownloads() throws IOException {
        File src = workspaceManager.getActiveWorkspaceDir();
        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl == null || !dl.exists()) {
            throw new IOException("Download directory not accessible. Grant storage permission in Android Settings.");
        }
        File dest = new File(dl, src.getName());
        copyRecursive(src, dest);
        return dest.getAbsolutePath();
    }

    private void copyRecursive(File src, File dest) throws IOException {
        if (src.isDirectory()) {
            if (!dest.exists()) dest.mkdirs();
            File[] children = src.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (".git".equals(c.getName()) || "build".equals(c.getName())) continue;
                    copyRecursive(c, new File(dest, c.getName()));
                }
            }
        } else {
            File parent = dest.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            InputStream in = new BufferedInputStream(new java.io.FileInputStream(src));
            FileOutputStream out = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            } finally {
                in.close();
                out.close();
            }
        }
    }

    /**
     * Fetches repo metadata, top-level files, and README for any pasted GitHub link
     * so the AI can immediately analyze the repository without manual cloning.
     */
    public String fetchGithubRepoSummary(String repoInput) {
        String clean = parseOwnerRepo(repoInput);
        if (clean == null) return "";
        String token = configStore.getGithubToken();
        StringBuilder sb = new StringBuilder();
        sb.append("[AUTO-ANALYZED GITHUB REPO: https://github.com/").append(clean).append("]\n");
        try {
            String metaRaw = httpGetText("https://api.github.com/repos/" + clean, token);
            JSONObject meta = new JSONObject(metaRaw);
            sb.append("Name: ").append(meta.optString("full_name", clean)).append("\n");
            sb.append("Description: ").append(meta.optString("description", "")).append("\n");
            sb.append("Language: ").append(meta.optString("language", ""))
                    .append(" | Stars: ").append(meta.optInt("stargazers_count", 0))
                    .append(" | Default Branch: ").append(meta.optString("default_branch", "main")).append("\n");
        } catch (Exception e) {
            sb.append("(Metadata fetch error: ").append(e.getMessage()).append(")\n");
        }
        try {
            String contentsRaw = httpGetText("https://api.github.com/repos/" + clean + "/contents", token);
            JSONArray files = new JSONArray(contentsRaw);
            sb.append("Root Files: ");
            for (int i = 0; i < files.length() && i < 40; i++) {
                JSONObject f = files.optJSONObject(i);
                if (f != null) {
                    if (i > 0) sb.append(", ");
                    sb.append(f.optString("name")).append("dir".equals(f.optString("type")) ? "/" : "");
                }
            }
            sb.append("\n");
        } catch (Exception ignored) {
        }
        try {
            String readmeRaw = httpGetText("https://api.github.com/repos/" + clean + "/readme", token);
            JSONObject rm = new JSONObject(readmeRaw);
            String b64 = rm.optString("content", "").replace("\n", "").replace("\r", "");
            if (!b64.isEmpty()) {
                byte[] decoded = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                String text = new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
                if (text.length() > 3500) text = text.substring(0, 3500) + "\n... [README truncated]";
                sb.append("\n--- README ---\n").append(text).append("\n");
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    public String fetchWebUrl(String urlStr) throws IOException {
        if (urlStr == null || (!urlStr.startsWith("http://") && !urlStr.startsWith("https://"))) {
            throw new IOException("URL must start with http:// or https://");
        }
        String raw = httpGetText(urlStr, "");
        String cleaned = raw.replaceAll("(?s)<script.*?</script>", " ")
                .replaceAll("(?s)<style.*?</style>", " ")
                .replaceAll("<[^>]+>", " ")
                .replaceAll("\\s+", " ").trim();
        if (cleaned.length() > 6000) cleaned = cleaned.substring(0, 6000) + " ...[truncated]";
        return cleaned;
    }

    private String httpGetText(String urlStr, String token) throws IOException {
        HttpURLConnection conn = openRedirectedGet(urlStr, token, 4);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("HTTP " + code);
        }
        java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = br.readLine()) != null && sb.length() < 64000) {
                sb.append(line).append("\n");
            }
        } finally {
            br.close();
            conn.disconnect();
        }
        return sb.toString();
    }

    /**
     * Triggers Termux's RUN_COMMAND service (or direct Termux toolchain) to build & sign
     * the active Android project into /storage/emulated/0/Download/<name>.apk, waits up to
     * 45 seconds for the fresh APK, and returns its metadata for an inline Install APK card.
     */
    public JSONObject buildAndroidApkViaTermux(String requestedName) throws IOException, JSONException {
        File wsDir = workspaceManager.getActiveWorkspaceDir();
        String appName = (requestedName != null && !requestedName.trim().isEmpty())
                ? requestedName.trim().replaceAll("[^a-zA-Z0-9._-]", "-")
                : wsDir.getName();

        File buildScript = new File(wsDir, "build-termux.sh");
        if (!buildScript.exists()) {
            workspaceManager.writeFile("build-termux.sh", generateEasyWorkspaceBuildScript(appName));
        }

        String exportedPath = exportWorkspaceToDownloads();
        File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File targetApk = new File(dlDir, appName + ".apk");
        long startTime = System.currentTimeMillis();
        if (targetApk.exists()) {
            targetApk.delete();
        }

        String cmd = "cp -r " + exportedPath + " ~ && bash ~/" + wsDir.getName() + "/build-termux.sh";
        copyToClipboard("AURA APK Build", cmd);

        boolean triggeredTermux = false;
        try {
            Intent intent = new Intent("com.termux.RUN_COMMAND");
            intent.setClassName("com.termux", "com.termux.app.RunCommandService");
            intent.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash");
            intent.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{"-lc", cmd});
            intent.putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home");
            intent.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            triggeredTermux = true;
        } catch (Exception ignored) {
        }

        boolean built = false;
        if (triggeredTermux) {
            long deadline = startTime + 45000L;
            while (System.currentTimeMillis() < deadline) {
                if (targetApk.exists() && targetApk.length() > 1024 && targetApk.lastModified() >= startTime - 2000L) {
                    built = true;
                    break;
                }
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        }

        JSONObject res = new JSONObject();
        res.put("ok", built);
        res.put("triggeredTermux", triggeredTermux);
        res.put("appName", appName);
        res.put("apkName", appName + ".apk");
        res.put("apkPath", targetApk.getAbsolutePath());
        res.put("sizeKb", targetApk.exists() ? Math.max(1, targetApk.length() / 1024) : 0);
        res.put("command", cmd);
        return res;
    }
}
