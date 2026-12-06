package com.antigravity.ide;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Environment;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Native Android document generator creating real multi-page .pdf (via PdfDocument),
 * Word-compatible .doc, and .txt files saved to workspace + Download/ with 1-tap open.
 */
public class DocumentGenerator {
    private final Context context;
    private final WorkspaceManager workspaceManager;

    public DocumentGenerator(Context context, WorkspaceManager workspaceManager) {
        this.context = context.getApplicationContext();
        this.workspaceManager = workspaceManager;
    }

    public JSONObject createDocument(String format, String filename, String title, String content)
            throws IOException, JSONException {
        String fmt = (format == null ? "txt" : format.trim().toLowerCase());
        if (fmt.startsWith(".")) fmt = fmt.substring(1);
        if (!"pdf".equals(fmt) && !"doc".equals(fmt) && !"txt".equals(fmt)) {
            fmt = "txt";
        }

        String baseName = (filename == null || filename.trim().isEmpty())
                ? "document_" + System.currentTimeMillis()
                : filename.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (!baseName.toLowerCase().endsWith("." + fmt)) {
            baseName = baseName + "." + fmt;
        }

        String safeTitle = (title == null || title.trim().isEmpty()) ? baseName : title.trim();
        String safeBody = content == null ? "" : content;

        File wsFile = new File(workspaceManager.getActiveWorkspaceDir(), baseName);
        if ("pdf".equals(fmt)) {
            writePdf(wsFile, safeTitle, safeBody);
        } else if ("doc".equals(fmt)) {
            writeWordDoc(wsFile, safeTitle, safeBody);
        } else {
            writeTxt(wsFile, safeTitle, safeBody);
        }

        // Also mirror to /storage/emulated/0/Download/ when accessible
        String downloadPath = "";
        try {
            File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dlDir != null && dlDir.exists() && dlDir.canWrite()) {
                File dlFile = new File(dlDir, baseName);
                copyFile(wsFile, dlFile);
                downloadPath = dlFile.getAbsolutePath();
            }
        } catch (Exception ignored) {
        }

        JSONObject res = new JSONObject();
        res.put("ok", true);
        res.put("format", fmt.toUpperCase());
        res.put("filename", baseName);
        res.put("title", safeTitle);
        res.put("path", wsFile.getAbsolutePath());
        res.put("downloadPath", downloadPath);
        res.put("sizeKb", Math.max(1, wsFile.length() / 1024));
        return res;
    }

    public void openDocument(String absolutePath) throws IOException {
        File file = new File(absolutePath);
        if (!file.exists() || !file.isFile()) {
            throw new IOException("Document not found: " + absolutePath);
        }
        Uri uri = ApkContentProvider.getUriForFile(file);
        String mime = ApkContentProvider.mimeTypeForName(file.getName());
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mime);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        context.startActivity(intent);
    }

    private void writeTxt(File outFile, String title, String body) throws IOException {
        String full = (title != null && !title.isEmpty() && !body.startsWith(title))
                ? title + "\n" + repeat("=", Math.min(60, title.length())) + "\n\n" + body
                : body;
        FileOutputStream fos = new FileOutputStream(outFile);
        try {
            fos.write(full.getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }
    }

    private void writeWordDoc(File outFile, String title, String body) throws IOException {
        StringBuilder html = new StringBuilder();
        html.append("<html xmlns:o=\"urn:schemas-microsoft-com:office:office\" ")
                .append("xmlns:w=\"urn:schemas-microsoft-com:office:word\" ")
                .append("xmlns=\"http://www.w3.org/TR/REC-html40\">\n<head><meta charset=\"utf-8\">")
                .append("<title>").append(escHtml(title)).append("</title>")
                .append("<style>body{font-family:Calibri,Arial,sans-serif;font-size:11pt;line-height:1.5;color:#111827;margin:1in;}")
                .append("h1{font-size:18pt;color:#0f172a;border-bottom:1px solid #cbd5e1;padding-bottom:6px;}")
                .append("h2{font-size:14pt;color:#1e293b;margin-top:16px;}p{margin:8px 0;}</style></head><body>\n");
        html.append("<h1>").append(escHtml(title)).append("</h1>\n");
        String[] lines = body.split("\n", -1);
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("## ")) {
                html.append("<h2>").append(escHtml(trimmed.substring(3))).append("</h2>\n");
            } else if (trimmed.startsWith("# ")) {
                html.append("<h1>").append(escHtml(trimmed.substring(2))).append("</h1>\n");
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                html.append("<p style=\"margin-left:18px;\">&#8226; ").append(escHtml(trimmed.substring(2))).append("</p>\n");
            } else {
                html.append("<p>").append(escHtml(trimmed)).append("</p>\n");
            }
        }
        html.append("</body></html>");
        FileOutputStream fos = new FileOutputStream(outFile);
        try {
            fos.write(html.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }
    }

    private void writePdf(File outFile, String title, String body) throws IOException {
        final int pageW = 595; // A4 pt
        final int pageH = 842;
        final int margin = 48;
        final int maxTextW = pageW - margin * 2;

        Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.parseColor("#0F172A"));
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        titlePaint.setTextSize(18f);

        Paint headingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        headingPaint.setColor(Color.parseColor("#1E293B"));
        headingPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        headingPaint.setTextSize(13f);

        Paint bodyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bodyPaint.setColor(Color.parseColor("#1F2937"));
        bodyPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        bodyPaint.setTextSize(10.5f);

        Paint footerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        footerPaint.setColor(Color.parseColor("#64748B"));
        footerPaint.setTextSize(9f);

        Paint rulePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        rulePaint.setColor(Color.parseColor("#CBD5E1"));
        rulePaint.setStrokeWidth(1f);

        PdfDocument pdf = new PdfDocument();
        int pageNum = 1;
        PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create());
        Canvas canvas = page.getCanvas();
        float y = margin + 16;

        // Draw Title
        for (String tl : wrapLines(title, titlePaint, maxTextW)) {
            canvas.drawText(tl, margin, y, titlePaint);
            y += 24;
        }
        canvas.drawLine(margin, y - 6, pageW - margin, y - 6, rulePaint);
        y += 14;

        String[] rawLines = body.split("\n", -1);
        for (String raw : rawLines) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                y += 8;
                continue;
            }
            Paint p = bodyPaint;
            float lineH = 15.5f;
            String display = trimmed;
            if (trimmed.startsWith("# ") || trimmed.startsWith("## ") || trimmed.startsWith("### ")) {
                p = headingPaint;
                lineH = 20f;
                display = trimmed.replaceFirst("^#+\\s+", "");
                y += 6;
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                display = "\u2022  " + trimmed.substring(2);
            }

            List<String> wrapped = wrapLines(display, p, maxTextW);
            for (String wl : wrapped) {
                if (y > pageH - margin - 20) {
                    canvas.drawText("Page " + pageNum, pageW - margin - 36, pageH - 22, footerPaint);
                    pdf.finishPage(page);
                    pageNum++;
                    page = pdf.startPage(new PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create());
                    canvas = page.getCanvas();
                    y = margin + 14;
                }
                canvas.drawText(wl, margin, y, p);
                y += lineH;
            }
        }

        canvas.drawText("Page " + pageNum, pageW - margin - 36, pageH - 22, footerPaint);
        pdf.finishPage(page);

        FileOutputStream fos = new FileOutputStream(outFile);
        try {
            pdf.writeTo(fos);
        } finally {
            pdf.close();
            fos.close();
        }
    }

    private List<String> wrapLines(String text, Paint paint, float maxWidth) {
        List<String> lines = new ArrayList<String>();
        String[] words = text.split("\\s+");
        StringBuilder cur = new StringBuilder();
        for (String w : words) {
            String test = cur.length() == 0 ? w : cur.toString() + " " + w;
            if (paint.measureText(test) <= maxWidth) {
                cur.setLength(0);
                cur.append(test);
            } else {
                if (cur.length() > 0) lines.add(cur.toString());
                cur.setLength(0);
                cur.append(w);
            }
        }
        if (cur.length() > 0) lines.add(cur.toString());
        if (lines.isEmpty()) lines.add("");
        return lines;
    }

    private void copyFile(File src, File dst) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            in.close();
            out.close();
        }
    }

    private String escHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }
}
