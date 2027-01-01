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
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);

            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, String url) {
                    if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        startActivity(i);
                        return true;
                    }
                    return false;
                }
            });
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
        public void openExternalUrl(String url) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open link", Toast.LENGTH_SHORT).show();
                }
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
        public void generateAiExam(String provider, String apiKey, String prompt, int totalCount, boolean savePdf) {
            executor.execute(() -> {
                try {
                    JSONArray allQuestions = new JSONArray();
                    int batchSize = 15;
                    int batches = (int) Math.ceil((double) totalCount / batchSize);

                    for (int b = 0; b < batches; b++) {
                        int startNum = b * batchSize + 1;
                        int countInBatch = Math.min(batchSize, totalCount - (b * batchSize));
                        final int batchDisplay = b + 1;
                        notifyProgress("Generating batch " + batchDisplay + " of " + batches + " (" + countInBatch + " questions) via " + provider + "...");

                        String sysInstruction = "You are an expert MAH MBA CET exam setter. Generate " + countInBatch +
                                " challenging, authentic multiple-choice questions (numbered " + startNum + " to " + (startNum + countInBatch - 1) + ") " +
                                "matching the user's request. Return ONLY a raw valid JSON array (no markdown fences, no extra text). " +
                                "Each element must have: " +
                                "{\"num\": number, \"topic\": \"Logical Reasoning|Abstract Reasoning|Quantitative Aptitude|Verbal Ability & RC\", " +
                                "\"q\": \"full question text\", \"options\": [\"opt A\", \"opt B\", \"opt C\", \"opt D\", \"opt E\"], " +
                                "\"ans\": 0-4, \"exp\": \"clear step-by-step solution\"}.";

                        String userPrompt = "Exam Request: " + prompt + ". Generate " + countInBatch +
                                " distinct, high-standard questions starting from question #" + startNum + ".";

                        String rawResponse;
                        if ("gemini".equalsIgnoreCase(provider)) {
                            if (apiKey == null || apiKey.trim().isEmpty()) {
                                throw new Exception("Please paste your free Google Gemini API key (tap Get Free Key above).");
                            }
                            rawResponse = callGeminiApi(apiKey.trim(), sysInstruction, userPrompt);
                        } else if ("groq".equalsIgnoreCase(provider)) {
                            if (apiKey == null || apiKey.trim().isEmpty()) {
                                throw new Exception("Please paste your free Groq API key (tap Get Free Key above).");
                            }
                            rawResponse = callOpenAiCompatibleApi("https://api.groq.com/openai/v1/chat/completions", apiKey.trim(), "llama-3.3-70b-versatile", sysInstruction, userPrompt);
                        } else if ("openai".equalsIgnoreCase(provider)) {
                            if (apiKey == null || apiKey.trim().isEmpty()) {
                                throw new Exception("Please paste your OpenAI API key.");
                            }
                            rawResponse = callOpenAiCompatibleApi("https://api.openai.com/v1/chat/completions", apiKey.trim(), "gpt-4o-mini", sysInstruction, userPrompt);
                        } else {
                            rawResponse = callBuiltInFreeCascade(sysInstruction, userPrompt);
                        }

                        JSONArray batchArr = extractJsonArray(rawResponse);
                        for (int i = 0; i < batchArr.length(); i++) {
                            JSONObject qObj = batchArr.getJSONObject(i);
                            qObj.put("num", allQuestions.length() + 1);
                            allQuestions.put(qObj);
                        }
                    }

                    if (allQuestions.length() == 0) {
                        throw new Exception("AI returned empty questions. Please try again or use a free Gemini/Groq key.");
                    }

                    File outJson = new File(getCacheDir(), "parsed_exam.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(allQuestions.toString().getBytes(StandardCharsets.UTF_8));
                    }

                    if (savePdf) {
                        notifyProgress("Building A4 Exam PDF & Answer Key in Downloads...");
                        String savedName = buildAndSaveExamPdf(allQuestions, prompt);
                        runOnUiThread(() -> {
                            Toast.makeText(MainActivity.this, "Saved PDF: " + savedName, Toast.LENGTH_LONG).show();
                            webView.evaluateJavascript("if(window.onNativePdfSaved) onNativePdfSaved(" + JSONObject.quote(savedName) + ", " + allQuestions.length() + ");", null);
                        });
                    } else {
                        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfComplete) onNativePdfComplete();", null));
                    }
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfError) onNativePdfError(" + JSONObject.quote(err) + ");", null));
                }
            });
        }

        @JavascriptInterface
        public void exportCurrentExamToPdf(String title) {
            executor.execute(() -> {
                try {
                    String raw = readParsedExamFile();
                    JSONArray arr = new JSONArray(raw);
                    if (arr.length() == 0) throw new Exception("No exam loaded to export.");
                    String savedName = buildAndSaveExamPdf(arr, title);
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Exported to Downloads: " + savedName, Toast.LENGTH_LONG).show());
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Export Error: " + err, Toast.LENGTH_LONG).show());
                }
            });
        }
    }

    private void notifyProgress(String msg) {
        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress(" + JSONObject.quote(msg) + ");", null));
    }

    private String callGeminiApi(String apiKey, String sys, String user) throws Exception {
        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent?key=" + apiKey);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);
        conn.setDoOutput(true);

        JSONObject body = new JSONObject();
        JSONArray contents = new JSONArray();
        JSONObject contentObj = new JSONObject();
        JSONArray parts = new JSONArray();
        parts.put(new JSONObject().put("text", sys + "\n\n" + user));
        contentObj.put("parts", parts);
        contents.put(contentObj);
        body.put("contents", contents);

        JSONObject genConfig = new JSONObject();
        genConfig.put("temperature", 0.5);
        genConfig.put("responseMimeType", "application/json");
        body.put("generationConfig", genConfig);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readStream(is);
        if (code < 200 || code >= 300) {
            throw new Exception("Gemini API Error (" + code + "): " + resp);
        }
        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text");
    }

    private String callOpenAiCompatibleApi(String endpoint, String apiKey, String model, String sys, String user) throws Exception {
        URL url = new URL(endpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        if (apiKey != null && !apiKey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);
        conn.setDoOutput(true);

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("temperature", 0.5);
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", sys));
        messages.put(new JSONObject().put("role", "user").put("content", user));
        body.put("messages", messages);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readStream(is);
        if (code < 200 || code >= 300) {
            throw new Exception("AI API Error (" + code + "): " + resp);
        }
        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
    }

    private String callBuiltInFreeCascade(String sys, String user) throws Exception {
        String[] models = new String[]{"openai-large", "qwen-coder", "mistral", "openai"};
        Exception lastErr = null;
        for (String m : models) {
            try {
                return callOpenAiCompatibleApi("https://text.pollinations.ai/openai", "", m, sys, user);
            } catch (Exception e) {
                lastErr = e;
            }
        }
        throw lastErr != null ? lastErr : new Exception("Built-in AI servers busy. Please use a free Gemini or Groq key.");
    }

    private JSONArray extractJsonArray(String raw) throws Exception {
        String clean = raw.trim();
        if (clean.startsWith("```")) {
            clean = clean.replaceAll("^```[a-zA-Z]*\s*", "").replaceAll("```$", "").trim();
        }
        int start = clean.indexOf('[');
        int end = clean.lastIndexOf(']');
        if (start >= 0 && end > start) {
            clean = clean.substring(start, end + 1);
        }
        return new JSONArray(clean);
    }

    private String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
        }
        return sb.toString();
    }

    private String buildAndSaveExamPdf(JSONArray questions, String title) throws Exception {
        PdfDocument pdf = new PdfDocument();
        int pageWidth = 595;
        int pageHeight = 842;
        int margin = 40;
        int usableWidth = pageWidth - (margin * 2);

        TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.BLACK);
        titlePaint.setTextSize(16f);
        titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        TextPaint sectionPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        sectionPaint.setColor(Color.rgb(30, 64, 175));
        sectionPaint.setTextSize(11f);
        sectionPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        TextPaint qPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        qPaint.setColor(Color.BLACK);
        qPaint.setTextSize(11f);
        qPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        TextPaint optPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        optPaint.setColor(Color.DKGRAY);
        optPaint.setTextSize(10.5f);

        int pageNum = 1;
        PdfDocument.PageInfo pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        PdfDocument.Page page = pdf.startPage(pageInfo);
        Canvas canvas = page.getCanvas();
        int y = margin;

        String cleanTitle = (title == null || title.trim().isEmpty()) ? "MAH MBA CET Practice Paper" : title.trim();
        y = drawWrappedText(canvas, cleanTitle + " (" + questions.length() + " Questions)", titlePaint, margin, y, usableWidth) + 14;

        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.getJSONObject(i);
            int num = q.optInt("num", i + 1);
            String topic = q.optString("topic", "");
            String qText = stripHtml(q.optString("q", ""));
            JSONArray opts = q.optJSONArray("options");

            if (y > pageHeight - 140) {
                pdf.finishPage(page);
                pageNum++;
                page = pdf.startPage(new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create());
                canvas = page.getCanvas();
                y = margin;
            }

            if (!topic.isEmpty()) {
                y = drawWrappedText(canvas, "[" + topic + "]", sectionPaint, margin, y, usableWidth) + 2;
            }
            y = drawWrappedText(canvas, "Q" + num + ". " + qText, qPaint, margin, y, usableWidth) + 4;

            if (opts != null) {
                for (int o = 0; o < opts.length(); o++) {
                    char label = (char) ('A' + o);
                    String optStr = "(" + label + ") " + stripHtml(opts.optString(o, ""));
                    if (y > pageHeight - 60) {
                        pdf.finishPage(page);
                        pageNum++;
                        page = pdf.startPage(new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create());
                        canvas = page.getCanvas();
                        y = margin;
                    }
                    y = drawWrappedText(canvas, optStr, optPaint, margin + 12, y, usableWidth - 12) + 2;
                }
            }
            y += 10;
        }

        pdf.finishPage(page);
        pageNum++;
        page = pdf.startPage(new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create());
        canvas = page.getCanvas();
        y = margin;
        y = drawWrappedText(canvas, "ANSWER KEY & DETAILED SOLUTIONS", titlePaint, margin, y, usableWidth) + 12;

        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.getJSONObject(i);
            int num = q.optInt("num", i + 1);
            int ansIdx = q.optInt("ans", 0);
            char ansChar = (char) ('A' + Math.max(0, Math.min(4, ansIdx)));
            String exp = stripHtml(q.optString("exp", ""));
            if (y > pageHeight - 80) {
                pdf.finishPage(page);
                pageNum++;
                page = pdf.startPage(new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create());
                canvas = page.getCanvas();
                y = margin;
            }
            y = drawWrappedText(canvas, "Q" + num + ": Option (" + ansChar + ") — " + exp, optPaint, margin, y, usableWidth) + 6;
        }
        pdf.finishPage(page);

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "CBT_Mock_Paper_" + stamp + ".pdf";

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/pdf");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri != null) {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    pdf.writeTo(os);
                }
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) dir.mkdirs();
            File outFile = new File(dir, fileName);
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                pdf.writeTo(fos);
            }
        }
        pdf.close();
        return fileName;
    }

    private int drawWrappedText(Canvas canvas, String text, TextPaint paint, int x, int y, int width) {
        StaticLayout layout = StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2f, 1.05f)
                .build();
        canvas.save();
        canvas.translate(x, y);
        layout.draw(canvas);
        canvas.restore();
        return y + layout.getHeight();
    }

    private String stripHtml(String s) {
        if (s == null) return "";
        return s.replaceAll("<br\s*/?>", "\n").replaceAll("<[^>]+>", " ").replaceAll("\s+", " ").trim();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_PDF_REQUEST && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            notifyProgress("Copying PDF into native C++ engine...");
            executor.execute(() -> {
                try {
                    File tempPdf = new File(getCacheDir(), "input_exam.pdf");
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream out = new FileOutputStream(tempPdf)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                    }
                    String jsonResult = PdfExamParserEngine.parsePdfToJson(this, tempPdf, this::notifyProgress);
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
