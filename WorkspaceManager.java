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
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WorkspaceManager {
    private static final Set<String> IGNORED_DIRS = new HashSet<String>(
            Arrays.asList(".git", "node_modules", "build", ".gradle", "__pycache__", ".idea"));

    private final File workspacesRoot;
    private final ConfigStore configStore;

    public WorkspaceManager(Context context, ConfigStore configStore) {
        this.configStore = configStore;
        this.workspacesRoot = new File(context.getFilesDir(), "workspaces");
        if (!workspacesRoot.exists()) {
            workspacesRoot.mkdirs();
        }
        ensureStarterWorkspace();
    }

    private void ensureStarterWorkspace() {
        File starter = new File(workspacesRoot, "starter-app");
        if (!starter.exists()) {
            starter.mkdirs();
            try {
                writeRawFile(new File(starter, "README.md"),
                        "# Starter App\n\nWelcome to **AURA IDE** for Android.\n\n"
                                + "Try asking the Agent in the Agent Manager:\n"
                                + "- \"Inspect this workspace and explain what each file does\"\n"
                                + "- \"Create an interactive HTML dashboard artifact visualizing app metrics\"\n"
                                + "- \"Add a REST helper module and write a shell test script\"\n");
                writeRawFile(new File(starter, "index.html"),
                        "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n  <meta charset=\"UTF-8\">\n"
                                + "  <title>AURA Starter</title>\n"
                                + "  <link rel=\"stylesheet\" href=\"style.css\">\n</head>\n<body>\n"
                                + "  <main class=\"card\">\n"
                                + "    <h1>Hello from AURA IDE</h1>\n"
                                + "    <p id=\"status\">Ready for agentic coding.</p>\n"
                                + "    <button onclick=\"ping()\">Run Check</button>\n"
                                + "  </main>\n"
                                + "  <script src=\"app.js\"></script>\n</body>\n</html>\n");
                writeRawFile(new File(starter, "style.css"),
                        "body {\n  margin: 0;\n  min-height: 100vh;\n  display: grid;\n"
                                + "  place-items: center;\n  background: #0b0d12;\n"
                                + "  color: #e6edf3;\n  font-family: system-ui, sans-serif;\n}\n"
                                + ".card {\n  padding: 2rem;\n  border-radius: 14px;\n"
                                + "  background: #141925;\n  border: 1px solid #262c3d;\n}\n");
                writeRawFile(new File(starter, "app.js"),
                        "function ping() {\n"
                                + "  const el = document.getElementById('status');\n"
                                + "  el.textContent = 'Check passed at ' + new Date().toLocaleTimeString();\n"
                                + "}\n");
            } catch (IOException ignored) {
            }
        }
    }

    public File getActiveWorkspaceDir() {
        String active = configStore.getActiveWorkspace();
        if (active != null && active.startsWith("/")) {
            File ext = new File(active);
            if (ext.exists() && ext.isDirectory()) {
                return ext;
            }
        }
        String safeName = (active == null || active.trim().isEmpty()) ? "starter-app" : active.trim();
        File dir = new File(workspacesRoot, safeName);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public JSONArray listWorkspaces() {
        JSONArray arr = new JSONArray();
        File[] dirs = workspacesRoot.listFiles();
        if (dirs != null) {
            Arrays.sort(dirs, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File f : dirs) {
                if (f.isDirectory()) {
                    arr.put(f.getName());
                }
            }
        }
        return arr;
    }

    public boolean createWorkspace(String name) {
        if (name == null) return false;
        String clean = name.trim().replaceAll("[^a-zA-Z0-9._-]", "-");
        if (clean.isEmpty()) return false;
        File dir = new File(workspacesRoot, clean);
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        configStore.setActiveWorkspace(clean);
        return true;
    }

    private static boolean badName(String n) {
        return n.isEmpty() || ".".equals(n) || "..".equals(n) || !n.matches("[a-zA-Z0-9._-]+");
    }

    private boolean isAllowedExternal(File f) throws IOException {
        String p = f.getCanonicalPath() + File.separator;
        return p.startsWith("/storage/emulated/0/") || p.startsWith(workspacesRoot.getCanonicalPath() + File.separator);
    }

    public boolean deleteWorkspace(String name) {
        if (name == null || badName(name.trim())) return false;
        File dir = new File(workspacesRoot, name.trim());
        if (!dir.exists() || !dir.isDirectory()) return false;
        boolean ok = deleteRecursive(dir);
        if (ok && name.trim().equals(configStore.getActiveWorkspace())) {
            JSONArray remaining = listWorkspaces();
            if (remaining.length() > 0) {
                configStore.setActiveWorkspace(remaining.optString(0, "starter-app"));
            } else {
                ensureStarterWorkspace();
                configStore.setActiveWorkspace("starter-app");
            }
        }
        return ok;
    }

    public boolean switchWorkspace(String nameOrPath) {
        if (nameOrPath == null || nameOrPath.trim().isEmpty()) return false;
        String trimmed = nameOrPath.trim();
        if (trimmed.startsWith("/")) {
            File ext = new File(trimmed);
            try {
                if (ext.exists() && ext.isDirectory() && isAllowedExternal(ext)) {
                    configStore.setActiveWorkspace(ext.getCanonicalPath());
                    return true;
                }
            } catch (IOException ignored) {
            }
            return false;
        }
        if (badName(trimmed)) return false;
        File dir = new File(workspacesRoot, trimmed);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        configStore.setActiveWorkspace(trimmed);
        return true;
    }

    public File resolveSafePath(String relPath) throws IOException {
        File root = getActiveWorkspaceDir().getCanonicalFile();
        if (relPath == null || relPath.trim().isEmpty() || ".".equals(relPath.trim())) {
            return root;
        }
        File target = relPath.startsWith("/") ? new File(relPath) : new File(root, relPath);
        File canonical = target.getCanonicalFile();
        String rootPath = root.getPath();
        String targetPath = canonical.getPath();
        if (!targetPath.equals(rootPath) && !targetPath.startsWith(rootPath + File.separator)) {
            throw new IOException("Access denied: path escapes active workspace (" + relPath + ")");
        }
        return canonical;
    }

    public String getRelativePath(File file) throws IOException {
        String rootPath = getActiveWorkspaceDir().getCanonicalPath();
        String filePath = file.getCanonicalPath();
        if (filePath.equals(rootPath)) return ".";
        if (filePath.startsWith(rootPath + File.separator)) {
            return filePath.substring(rootPath.length() + 1);
        }
        return filePath;
    }

    public JSONArray listTree(String relPath, int maxDepth) throws IOException {
        File base = resolveSafePath(relPath);
        JSONArray result = new JSONArray();
        if (!base.exists()) return result;
        walkTree(base, 0, maxDepth <= 0 ? 4 : maxDepth, result);
        return result;
    }

    private void walkTree(File dir, int depth, int maxDepth, JSONArray out) throws IOException {
        if (depth > maxDepth) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                if (a.isDirectory() && !b.isDirectory()) return -1;
                if (!a.isDirectory() && b.isDirectory()) return 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        for (File child : children) {
            if (child.isDirectory() && IGNORED_DIRS.contains(child.getName())) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("name", child.getName());
                item.put("path", getRelativePath(child));
                item.put("isDir", child.isDirectory());
                item.put("size", child.isDirectory() ? 0 : child.length());
                item.put("depth", depth);
            } catch (JSONException ignored) {
            }
            out.put(item);
            if (child.isDirectory() && depth < maxDepth) {
                walkTree(child, depth + 1, maxDepth, out);
            }
        }
    }

    public String readFile(String relPath) throws IOException {
        File file = resolveSafePath(relPath);
        if (!file.exists() || !file.isFile()) {
            throw new IOException("File not found: " + relPath);
        }
        if (file.length() > 1024 * 1024) {
            throw new IOException("File too large (>1MB): " + relPath);
        }
        FileInputStream fis = new FileInputStream(file);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            fis.close();
        }
    }

    public String readFileNumbered(String relPath, int startLine, int endLine) throws IOException {
        String content = readFile(relPath);
        String[] lines = content.split("\n", -1);
        int start = Math.max(1, startLine <= 0 ? 1 : startLine);
        int end = (endLine <= 0 || endLine > lines.length) ? lines.length : endLine;
        StringBuilder sb = new StringBuilder();
        sb.append("File: ").append(relPath).append(" (lines ").append(start)
                .append("-").append(end).append(" of ").append(lines.length).append(")\n");
        for (int i = start; i <= end && i <= lines.length; i++) {
            sb.append(i).append(" | ").append(lines[i - 1]).append("\n");
        }
        return sb.toString();
    }

    public String writeFile(String relPath, String content) throws IOException {
        File file = resolveSafePath(relPath);
        String oldContent = file.exists() && file.isFile() ? readFile(relPath) : "";
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        writeRawFile(file, content == null ? "" : content);
        return buildSimpleDiff(relPath, oldContent, content == null ? "" : content);
    }

    public String editFile(String relPath, String oldText, String newText) throws IOException {
        String current = readFile(relPath);
        if (oldText == null || oldText.isEmpty()) {
            throw new IOException("old_text must not be empty");
        }
        int idx = current.indexOf(oldText);
        if (idx < 0) {
            throw new IOException("old_text not found verbatim in " + relPath);
        }
        String updated = current.substring(0, idx) + (newText == null ? "" : newText)
                + current.substring(idx + oldText.length());
        File file = resolveSafePath(relPath);
        writeRawFile(file, updated);
        return buildSimpleDiff(relPath, current, updated);
    }

    public boolean deleteFile(String relPath) throws IOException {
        File target = resolveSafePath(relPath);
        if (!target.exists()) return false;
        if (target.equals(getActiveWorkspaceDir().getCanonicalFile())) {
            throw new IOException("Cannot delete workspace root");
        }
        return deleteRecursive(target);
    }

    private boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        return f.delete();
    }

    public String searchFiles(String query, String relPath) throws IOException {
        if (query == null || query.trim().isEmpty()) {
            return "Empty search query.";
        }
        File root = resolveSafePath(relPath);
        Pattern pattern;
        try {
            pattern = Pattern.compile(query, Pattern.CASE_INSENSITIVE);
        } catch (Exception e) {
            pattern = Pattern.compile(Pattern.quote(query), Pattern.CASE_INSENSITIVE);
        }
        StringBuilder sb = new StringBuilder();
        int[] hits = new int[]{0};
        searchWalk(root, pattern, sb, hits);
        if (hits[0] == 0) {
            return "No matches found for: " + query;
        }
        return sb.toString();
    }

    private void searchWalk(File dir, Pattern pattern, StringBuilder out, int[] hits) throws IOException {
        if (hits[0] >= 120) return;
        if (dir.isFile()) {
            if (dir.length() > 512 * 1024) return;
            String rel = getRelativePath(dir);
            String content = readFile(rel);
            String[] lines = content.split("\n", -1);
            for (int i = 0; i < lines.length && hits[0] < 120; i++) {
                Matcher m = pattern.matcher(lines[i]);
                if (m.find()) {
                    out.append(rel).append(":").append(i + 1).append(": ")
                            .append(lines[i].trim()).append("\n");
                    hits[0]++;
                }
            }
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isDirectory() && IGNORED_DIRS.contains(c.getName())) continue;
            searchWalk(c, pattern, out, hits);
        }
    }

    public static String buildSimpleDiff(String relPath, String before, String after) {
        String[] a = before.isEmpty() ? new String[0] : before.split("\n", -1);
        String[] b = after.isEmpty() ? new String[0] : after.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        sb.append("--- a/").append(relPath).append("\n");
        sb.append("+++ b/").append(relPath).append("\n");
        int max = Math.max(a.length, b.length);
        int shown = 0;
        for (int i = 0; i < max && shown < 160; i++) {
            String la = i < a.length ? a[i] : null;
            String lb = i < b.length ? b[i] : null;
            if (la != null && lb != null && la.equals(lb)) {
                continue;
            }
            if (la != null) {
                sb.append("- ").append(la).append("\n");
                shown++;
            }
            if (lb != null) {
                sb.append("+ ").append(lb).append("\n");
                shown++;
            }
        }
        if (shown == 0) {
            sb.append("(no line changes)\n");
        }
        return sb.toString();
    }

    private void writeRawFile(File file, String content) throws IOException {
        FileOutputStream fos = new FileOutputStream(file);
        try {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }
    }
}
