package com.antigravity.ide;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Built-in AI Web Research & Browser backend.
 * Provides live web search (DuckDuckGo HTML) and readable webpage extraction
 * so the AI can research topics, read documentation, and drive the in-app Browser view.
 */
public class BrowserResearchManager {

    public String webSearch(String query) throws IOException {
        if (query == null || query.trim().isEmpty()) {
            throw new IOException("Search query cannot be empty");
        }
        String encoded = URLEncoder.encode(query.trim(), "UTF-8");
        String html = httpGet("https://html.duckduckgo.com/html/?q=" + encoded);

        Pattern linkPat = Pattern.compile("<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL);
        Pattern snipPat = Pattern.compile("<a[^>]+class=\"result__snippet\"[^>]*>(.*?)</a>|<div[^>]+class=\"result__snippet\"[^>]*>(.*?)</div>", Pattern.DOTALL);

        Matcher lm = linkPat.matcher(html);
        Matcher sm = snipPat.matcher(html);

        StringBuilder out = new StringBuilder();
        out.append("Web Search Results for: ").append(query.trim()).append("\n\n");
        int count = 0;
        while (lm.find() && count < 8) {
            String rawHref = lm.group(1);
            String title = stripHtml(lm.group(2));
            String url = extractRealUrl(rawHref);
            String snippet = "";
            if (sm.find()) {
                String g1 = sm.group(1);
                String g2 = sm.group(2);
                snippet = stripHtml(g1 != null ? g1 : (g2 != null ? g2 : ""));
            }
            count++;
            out.append(count).append(". ").append(title).append("\n");
            out.append("   URL: ").append(url).append("\n");
            if (!snippet.isEmpty()) {
                out.append("   ").append(snippet).append("\n");
            }
            out.append("\n");
        }
        if (count == 0) {
            return "No search results parsed for: " + query;
        }
        return out.toString().trim();
    }

    public JSONObject browseUrl(String urlStr) throws IOException, JSONException {
        if (urlStr == null || urlStr.trim().isEmpty()) {
            throw new IOException("URL cannot be empty");
        }
        String target = urlStr.trim();
        if (!target.startsWith("http://") && !target.startsWith("https://")) {
            target = "https://" + target;
        }
        String raw = httpGet(target);

        String title = target;
        Matcher tm = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(raw);
        if (tm.find()) {
            String t = stripHtml(tm.group(1));
            if (!t.isEmpty()) title = t;
        }

        String cleaned = raw
                .replaceAll("(?is)<script.*?</script>", " ")
                .replaceAll("(?is)<style.*?</style>", " ")
                .replaceAll("(?is)<noscript.*?</noscript>", " ")
                .replaceAll("(?i)<br\\s*/?>|</p>|</div>|</li>|</h[1-6]>", "\n")
                .replaceAll("<[^>]+>", " ")
                .replaceAll("[ \\t\\x0B\\f\\r]+", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();

        cleaned = decodeEntities(cleaned);
        if (cleaned.length() > 7500) {
            cleaned = cleaned.substring(0, 7500) + "\n... [page truncated]";
        }

        JSONObject res = new JSONObject();
        res.put("url", target);
        res.put("title", title);
        res.put("text", cleaned);
        return res;
    }

    private String extractRealUrl(String href) {
        if (href == null) return "";
        int idx = href.indexOf("uddg=");
        if (idx >= 0) {
            String sub = href.substring(idx + 5);
            int amp = sub.indexOf('&');
            if (amp >= 0) sub = sub.substring(0, amp);
            try {
                return URLDecoder.decode(sub, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        if (href.startsWith("//")) return "https:" + href;
        return href;
    }

    private String stripHtml(String s) {
        if (s == null) return "";
        return decodeEntities(s.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim());
    }

    private String decodeEntities(String s) {
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ");
    }

    private String httpGet(String urlStr) throws IOException {
        String current = urlStr;
        for (int i = 0; i < 5; i++) {
            NetGuard.assertPublicUrl(current);
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36");
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location");
                if (loc.startsWith("/")) {
                    URL base = new URL(current);
                    loc = base.getProtocol() + "://" + base.getHost() + loc;
                }
                current = loc;
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("HTTP " + code + " for " + current);
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            try {
                String line;
                while ((line = br.readLine()) != null && sb.length() < 180000) {
                    sb.append(line).append("\n");
                }
            } finally {
                br.close();
                conn.disconnect();
            }
            return sb.toString();
        }
        throw new IOException("Too many redirects");
    }
}
