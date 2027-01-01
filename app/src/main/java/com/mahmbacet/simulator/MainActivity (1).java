package com.mahmbacet.simulator;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final int PICK_PDF_REQUEST = 1001;
    private WebView webView;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            try {
                PDFBoxResourceLoader.init(getApplicationContext());
            } catch (Throwable ignored) {}

            webView = new WebView(this);
            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setAllowFileAccess(true);
            settings.setAllowFileAccessFromFileURLs(true);
            settings.setAllowUniversalAccessFromFileURLs(true);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);

            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new WebViewClient());
            webView.addJavascriptInterface(new AndroidBridge(), "AndroidNative");
            setContentView(webView);
            webView.loadUrl("file:///android_asset/cbt_ui.html");
        } catch (Throwable t) {
            ScrollView sv = new ScrollView(this);
            TextView tv = new TextView(this);
            tv.setPadding(32, 32, 32, 32);
            tv.setText("Startup Error:\n" + android.util.Log.getStackTraceString(t));
            sv.addView(tv);
            setContentView(sv);
        }
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void openPdfPicker() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/pdf");
                startActivityForResult(intent, PICK_PDF_REQUEST);
            });
        }

        @JavascriptInterface
        public String readParsedExamFile() {
            try {
                File f = new File(getCacheDir(), "parsed_exam.json");
                if (!f.exists()) return "[]";
                byte[] bytes = new byte[(int) f.length()];
                try (InputStream is = new FileInputStream(f)) {
                    int read = is.read(bytes);
                    return read > 0 ? new String(bytes, 0, read, StandardCharsets.UTF_8) : "[]";
                }
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Unable to open link", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void generateAiExam(String engine, String apiKey, String prompt, int count, boolean savePdf) {
            executor.execute(() -> {
                try {
                    sendProgress("Connecting to online AI engine (" + engine + ")...");
                    String jsonArrayStr = callAiGenerator(engine, apiKey, prompt, count);
                    JSONArray arr = new JSONArray(jsonArrayStr);
                    if (arr.length() == 0) {
                        throw new Exception("AI returned 0 questions. Try a clearer topic or another engine.");
                    }

                    File outJson = new File(getCacheDir(), "parsed_exam.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                    }

                    String savedPdfName = "";
                    if (savePdf) {
                        sendProgress("Building multi-page A4 Exam Paper & Answer Key PDF...");
                        savedPdfName = buildExamPdf(prompt, arr);
                    }

                    final String finalPdf = savedPdfName;
                    runOnUiThread(() -> {
                        if (!finalPdf.isEmpty()) {
                            Toast.makeText(MainActivity.this, "Saved PDF to Downloads: " + finalPdf, Toast.LENGTH_LONG).show();
                        }
                        webView.evaluateJavascript("if(window.onAiExamReady) onAiExamReady(" + JSONObject.quote(finalPdf) + ");", null);
                    });
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> {
                        Toast.makeText(MainActivity.this, "AI Error: " + err, Toast.LENGTH_LONG).show();
                        webView.evaluateJavascript("if(window.onNativePdfError) onNativePdfError(" + JSONObject.quote(err) + ");", null);
                    });
                }
            });
        }

        @JavascriptInterface
        public void exportCurrentJsonToPdf(String title, String jsonStr) {
            executor.execute(() -> {
                try {
                    sendProgress("Rendering Exam Paper PDF...");
                    JSONArray arr = new JSONArray(jsonStr);
                    String pdfName = buildExamPdf(title, arr);
                    runOnUiThread(() -> {
                        Toast.makeText(MainActivity.this, "PDF Saved to Downloads: " + pdfName, Toast.LENGTH_LONG).show();
                        webView.evaluateJavascript("if(window.onPdfSavedToast) onPdfSavedToast(" + JSONObject.quote(pdfName) + ");", null);
                    });
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "PDF Export Error: " + err, Toast.LENGTH_LONG).show());
                }
            });
        }
    }

    private void sendProgress(String msg) {
        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress(" + JSONObject.quote(msg) + ");", null));
    }

    private String callAiGenerator(String engine, String apiKey, String userPrompt, int count) throws Exception {
        String sysPrompt = "You are an expert MAH MBA CET exam setter. Generate exactly " + count +
                " realistic multiple-choice questions on: " + userPrompt + ". " +
                "Return ONLY a valid raw JSON array (no markdown backticks, no intro text). " +
                "Each item must be an object with keys: " +
                "\"num\" (int 1..N), \"topic\" (string), \"q\" (string question text), " +
                "\"options\" (array of exactly 5 strings), \"ans\" (int 0..4 index of correct option), " +
                "\"exp\" (string step-by-step shortcut solution).";

        String rawResponse;
        if ("gemini".equalsIgnoreCase(engine) && apiKey != null && !apiKey.trim().isEmpty()) {
            URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=" + apiKey.trim());
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setConnectTimeout(25000);
            conn.setReadTimeout(60000);
            conn.setDoOutput(true);

            JSONObject part = new JSONObject().put("text", sysPrompt);
            JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
            JSONObject body = new JSONObject().put("contents", new JSONArray().put(content));

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            String resp = readHttpStream(conn);
            JSONObject root = new JSONObject(resp);
            rawResponse = root.getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text");

        } else if ("groq".equalsIgnoreCase(engine) && apiKey != null && !apiKey.trim().isEmpty()) {
            rawResponse = callOpenAiCompatible("https://api.groq.com/openai/v1/chat/completions", apiKey.trim(), "llama-3.3-70b-versatile", sysPrompt);
        } else if ("openai".equalsIgnoreCase(engine) && apiKey != null && !apiKey.trim().isEmpty()) {
            rawResponse = callOpenAiCompatible("https://api.openai.com/v1/chat/completions", apiKey.trim(), "gpt-4o-mini", sysPrompt);
        } else {
            // Built-In Free Internet AI Engine (No API Key Required)
            String encoded = URLEncoder.encode(sysPrompt, "UTF-8");
            URL url = new URL("https://text.pollinations.ai/" + encoded + "?json=true");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            conn.setConnectTimeout(25000);
            conn.setReadTimeout(60000);
            rawResponse = readHttpStream(conn);
        }

        int start = rawResponse.indexOf('[');
        int end = rawResponse.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return rawResponse.substring(start, end + 1);
        }
        throw new Exception("Could not parse JSON array from AI response.");
    }

    private String callOpenAiCompatible(String endpoint, String apiKey, String model, String prompt) throws Exception {
        URL url = new URL(endpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setConnectTimeout(25000);
        conn.setReadTimeout(60000);
        conn.setDoOutput(true);

        JSONObject msg = new JSONObject().put("role", "user").put("content", prompt);
        JSONObject body = new JSONObject()
                .put("model", model)
                .put("temperature", 0.4)
                .put("messages", new JSONArray().put(msg));

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        String resp = readHttpStream(conn);
        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content");
    }

    private String readHttpStream(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line).append("\n");
        br.close();
        if (code < 200 || code >= 300) {
            throw new Exception("HTTP " + code + ": " + sb.toString());
        }
        return sb.toString();
    }

    private String buildExamPdf(String title, JSONArray questions) throws Exception {
        PdfDocument pdf = new PdfDocument();
        int pageWidth = 595;
        int pageHeight = 842;
        int margin = 40;
        int usableWidth = pageWidth - (margin * 2);

        TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.rgb(15, 23, 42));
        titlePaint.setTextSize(17f);
        titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        TextPaint qPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        qPaint.setColor(Color.rgb(30, 41, 59));
        qPaint.setTextSize(11.5f);
        qPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        TextPaint optPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        optPaint.setColor(Color.rgb(51, 65, 85));
        optPaint.setTextSize(11f);

        int pageNum = 1;
        PdfDocument.PageInfo pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        PdfDocument.Page page = pdf.startPage(pageInfo);
        Canvas canvas = page.getCanvas();
        int y = margin + 10;

        String cleanTitle = (title == null || title.trim().isEmpty()) ? "MAH MBA CET Practice Paper" : title.trim();
        StaticLayout headerLayout = StaticLayout.Builder.obtain(cleanTitle, 0, cleanTitle.length(), titlePaint, usableWidth).build();
        canvas.save();
        canvas.translate(margin, y);
        headerLayout.draw(canvas);
        canvas.restore();
        y += headerLayout.getHeight() + 16;

        // Render Questions
        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.getJSONObject(i);
            int num = q.optInt("num", i + 1);
            String qRaw = q.optString("q", "").replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
            String qHeader = "Q" + num + ". " + qRaw;

            StaticLayout qLayout = StaticLayout.Builder.obtain(qHeader, 0, qHeader.length(), qPaint, usableWidth).build();
            JSONArray opts = q.optJSONArray("options");
            StringBuilder optBlock = new StringBuilder();
            if (opts != null) {
                for (int j = 0; j < opts.length(); j++) {
                    char letter = (char) ('A' + j);
                    String oText = opts.optString(j, "").replaceAll("<[^>]*>", " ").trim();
                    optBlock.append("  (").append(letter).append(") ").append(oText).append("\n");
                }
            }
            String optStr = optBlock.toString().trim();
            StaticLayout optLayout = StaticLayout.Builder.obtain(optStr, 0, optStr.length(), optPaint, usableWidth).build();

            int blockHeight = qLayout.getHeight() + optLayout.getHeight() + 18;
            if (y + blockHeight > pageHeight - margin) {
                pdf.finishPage(page);
                pageNum++;
                pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
                page = pdf.startPage(pageInfo);
                canvas = page.getCanvas();
                y = margin;
            }

            canvas.save();
            canvas.translate(margin, y);
            qLayout.draw(canvas);
            canvas.restore();
            y += qLayout.getHeight() + 5;

            canvas.save();
            canvas.translate(margin, y);
            optLayout.draw(canvas);
            canvas.restore();
            y += optLayout.getHeight() + 14;
        }

        // Answer Key & Solutions Page
        pdf.finishPage(page);
        pageNum++;
        pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        page = pdf.startPage(pageInfo);
        canvas = page.getCanvas();
        y = margin;

        String ansHeader = "Answer Key & Step-by-Step Solutions";
        canvas.drawText(ansHeader, margin, y + 14, titlePaint);
        y += 30;

        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.getJSONObject(i);
            int num = q.optInt("num", i + 1);
            int ansIdx = q.optInt("ans", 0);
            char ansChar = (char) ('A' + Math.max(0, Math.min(4, ansIdx)));
            String exp = q.optString("exp", "").replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
            String solLine = "Q" + num + " -> (" + ansChar + ")  |  " + exp;

            StaticLayout solLayout = StaticLayout.Builder.obtain(solLine, 0, solLine.length(), optPaint, usableWidth).build();
            if (y + solLayout.getHeight() + 10 > pageHeight - margin) {
                pdf.finishPage(page);
                pageNum++;
                pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
                page = pdf.startPage(pageInfo);
                canvas = page.getCanvas();
                y = margin;
            }
            canvas.save();
            canvas.translate(margin, y);
            solLayout.draw(canvas);
            canvas.restore();
            y += solLayout.getHeight() + 8;
        }

        pdf.finishPage(page);

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "Exam_Paper_" + stamp + ".pdf";

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/pdf");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri != null) {
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    pdf.writeTo(out);
                }
            }
        } else {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File outFile = new File(dl, fileName);
            try (FileOutputStream out = new FileOutputStream(outFile)) {
                pdf.writeTo(out);
            }
        }

        pdf.close();
        return fileName;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_PDF_REQUEST && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            sendProgress("Copying PDF into native C++ engine...");
            executor.execute(() -> {
                try {
                    File tempPdf = new File(getCacheDir(), "input_exam.pdf");
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream out = new FileOutputStream(tempPdf)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                    }
                    String jsonResult = PdfExamParserEngine.parsePdfToJson(this, tempPdf, this::sendProgress);
                    File outJson = new File(getCacheDir(), "parsed_exam.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(jsonResult.getBytes(StandardCharsets.UTF_8));
                    }
                    runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfComplete) onNativePdfComplete();", null));
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> {
                        Toast.makeText(this, "PDF Error: " + err, Toast.LENGTH_LONG).show();
                        webView.evaluateJavascript("if(window.onNativePdfError) onNativePdfError(" + JSONObject.quote(err) + ");", null);
                    });
                }
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
