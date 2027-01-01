package com.mahmbacet.simulator;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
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
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final int PICK_PDF_REQUEST = 1001;
    private static final int SAVE_PDF_REQUEST = 1002;
    private WebView webView;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private byte[] pendingPdfBytes = null;
    private String pendingPdfName = "Generated_Mock_Paper.pdf";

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
                    return read > 0 ? new String(bytes, 0, read, "UTF-8") : "[]";
                }
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public void openExternalWeb(String url) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open browser: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void generateAiPaper(String provider, String apiKey, String topicPrompt, int count, String difficulty) {
            executor.execute(() -> {
                try {
                    sendProgress("Connecting to internet AI engine (" + provider + ")...");
                    String systemPrompt = "You are an expert MAH MBA CET exam setter. Generate strictly valid JSON array of " + count +
                            " multiple-choice questions on: " + topicPrompt + " (Difficulty: " + difficulty + "). " +
                            "Each element MUST be an object with keys: " +
                            "\"num\" (int 1..N), \"topic\" (string), \"q\" (question text, HTML table allowed), " +
                            "\"options\" (array of 5 strings), \"ans\" (int 0..4), \"exp\" (detailed step-by-step solution). " +
                            "Output ONLY raw JSON array, no markdown fences.";

                    String jsonArrayStr = "";
                    if ("gemini".equalsIgnoreCase(provider)) {
                        jsonArrayStr = callGeminiApi(apiKey.trim(), systemPrompt);
                    } else if ("groq".equalsIgnoreCase(provider)) {
                        jsonArrayStr = callOpenAiCompatibleApi("https://api.groq.com/openai/v1/chat/completions", "llama-3.3-70b-versatile", apiKey.trim(), systemPrompt);
                    } else if ("openai".equalsIgnoreCase(provider)) {
                        jsonArrayStr = callOpenAiCompatibleApi("https://api.openai.com/v1/chat/completions", "gpt-4o-mini", apiKey.trim(), systemPrompt);
                    } else {
                        // Built-in free internet search + open AI endpoint (Pollinations text API + OpenTrivia/Wikipedia fallback)
                        jsonArrayStr = callFreeInternetAi(systemPrompt, topicPrompt, count, difficulty);
                    }

                    jsonArrayStr = extractJsonArray(jsonArrayStr);
                    JSONArray arr = new JSONArray(jsonArrayStr);
                    if (arr.length() == 0) throw new Exception("AI returned 0 questions. Try again or check prompt.");

                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        o.put("num", i + 1);
                        if (!o.has("topic")) o.put("topic", topicPrompt);
                        if (!o.has("exp")) o.put("exp", "AI Generated Solution");
                    }

                    File outJson = new File(getCacheDir(), "parsed_exam.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(arr.toString().getBytes("UTF-8"));
                    }

                    sendProgress("Building downloadable PDF exam paper...");
                    byte[] pdfBytes = buildPdfFromQuestions(arr, "MAH MBA CET AI Mock Paper - " + topicPrompt);
                    pendingPdfBytes = pdfBytes;
                    String stamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
                    pendingPdfName = "MBA_CET_Mock_" + stamp + ".pdf";

                    File localPdf = new File(getCacheDir(), pendingPdfName);
                    try (FileOutputStream pdfOut = new FileOutputStream(localPdf)) {
                        pdfOut.write(pdfBytes);
                    }

                    runOnUiThread(() -> webView.evaluateJavascript("if(window.onAiPaperReady) onAiPaperReady(" + arr.length() + ", " + JSONObject.quote(pendingPdfName) + ");", null));
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfError) onNativePdfError(" + JSONObject.quote(err) + ");", null));
                }
            });
        }

        @JavascriptInterface
        public void exportCurrentExamAsPdf(String title) {
            executor.execute(() -> {
                try {
                    String raw = readParsedExamFile();
                    JSONArray arr = new JSONArray(raw);
                    if (arr.length() == 0) {
                        runOnUiThread(() -> Toast.makeText(MainActivity.this, "Load or generate an exam first!", Toast.LENGTH_SHORT).show());
                        return;
                    }
                    pendingPdfBytes = buildPdfFromQuestions(arr, title != null && !title.isEmpty() ? title : "MAH MBA CET Exam Paper");
                    String stamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
                    pendingPdfName = "Exam_Paper_" + stamp + ".pdf";
                    promptSavePdf();
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "PDF Export Error: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        }

        @JavascriptInterface
        public void saveGeneratedPdfToDownloads() {
            if (pendingPdfBytes == null) {
                exportCurrentExamAsPdf("MAH MBA CET Mock Paper");
                return;
            }
            promptSavePdf();
        }
    }

    private void promptSavePdf() {
        runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/pdf");
            intent.putExtra(Intent.EXTRA_TITLE, pendingPdfName);
            startActivityForResult(intent, SAVE_PDF_REQUEST);
        });
    }

    private void sendProgress(String msg) {
        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress(" + JSONObject.quote(msg) + ");", null));
    }

    private String callGeminiApi(String apiKey, String prompt) throws Exception {
        if (apiKey == null || apiKey.isEmpty()) throw new Exception("Enter your Gemini API key or switch Engine to 'Built-in Free AI (No Key)'.");
        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=" + URLEncoder.encode(apiKey, "UTF-8"));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);
        conn.setDoOutput(true);

        JSONObject part = new JSONObject().put("text", prompt);
        JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
        JSONObject body = new JSONObject().put("contents", new JSONArray().put(content));

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes("UTF-8"));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readStream(is);
        if (code < 200 || code >= 300) throw new Exception("Gemini API Error (" + code + "): " + resp);

        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text");
    }

    private String callOpenAiCompatibleApi(String endpoint, String model, String apiKey, String prompt) throws Exception {
        if (apiKey == null || apiKey.isEmpty()) throw new Exception("API key required for " + model + ", or switch Engine to 'Built-in Free AI (No Key)'.");
        URL url = new URL(endpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);
        conn.setDoOutput(true);

        JSONObject msg = new JSONObject().put("role", "user").put("content", prompt);
        JSONObject body = new JSONObject().put("model", model).put("messages", new JSONArray().put(msg)).put("temperature", 0.7);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes("UTF-8"));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readStream(is);
        if (code < 200 || code >= 300) throw new Exception("AI API Error (" + code + "): " + resp);

        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
    }

    private String callFreeInternetAi(String fullPrompt, String topic, int count, String difficulty) throws Exception {
        try {
            URL url = new URL("https://text.pollinations.ai/");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setConnectTimeout(25000);
            conn.setReadTimeout(90000);
            conn.setDoOutput(true);

            JSONObject msg = new JSONObject().put("role", "user").put("content", fullPrompt);
            JSONObject body = new JSONObject().put("messages", new JSONArray().put(msg)).put("model", "openai").put("jsonMode", true);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes("UTF-8"));
            }
            if (conn.getResponseCode() == 200) {
                String res = readStream(conn.getInputStream());
                if (res != null && res.contains("[") && res.contains("]")) return res;
            }
        } catch (Exception ignored) {}

        // Fallback: Open Trivia DB live internet question bank if Pollinations is busy
        int safeCount = Math.min(Math.max(count, 5), 50);
        URL otdb = new URL("https://opentdb.com/api.php?amount=" + safeCount + "&type=multiple");
        HttpURLConnection conn = (HttpURLConnection) otdb.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(30000);
        String raw = readStream(conn.getInputStream());
        JSONObject root = new JSONObject(raw);
        JSONArray results = root.getJSONArray("results");
        JSONArray out = new JSONArray();
        for (int i = 0; i < results.length(); i++) {
            JSONObject item = results.getJSONObject(i);
            JSONObject q = new JSONObject();
            q.put("num", i + 1);
            q.put("topic", item.optString("category", topic));
            q.put("q", android.text.Html.fromHtml(item.getString("question"), android.text.Html.FROM_HTML_MODE_LEGACY).toString());
            JSONArray opts = new JSONArray();
            JSONArray wrong = item.getJSONArray("incorrect_answers");
            int correctPos = i % 4;
            int wIdx = 0;
            for (int k = 0; k < 4; k++) {
                String val = (k == correctPos) ? item.getString("correct_answer") : wrong.getString(wIdx++);
                opts.put(android.text.Html.fromHtml(val, android.text.Html.FROM_HTML_MODE_LEGACY).toString());
            }
            opts.put("None of these");
            q.put("options", opts);
            q.put("ans", correctPos);
            q.put("exp", "Correct Answer: " + opts.getString(correctPos));
            out.put(q);
        }
        return out.toString();
    }

    private String extractJsonArray(String text) {
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line).append("\n");
        br.close();
        return sb.toString();
    }

    private byte[] buildPdfFromQuestions(JSONArray questions, String examTitle) throws Exception {
        PdfDocument pdf = new PdfDocument();
        int pageWidth = 595;  // A4 pt
        int pageHeight = 842; // A4 pt
        int margin = 40;
        int contentWidth = pageWidth - (margin * 2);

        TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.rgb(15, 23, 42));
        titlePaint.setTextSize(16f);
        titlePaint.setFakeBoldText(true);

        TextPaint qPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        qPaint.setColor(Color.rgb(30, 41, 59));
        qPaint.setTextSize(11f);

        TextPaint optPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        optPaint.setColor(Color.rgb(51, 65, 85));
        optPaint.setTextSize(10.5f);

        TextPaint keyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        keyPaint.setColor(Color.rgb(22, 101, 52));
        keyPaint.setTextSize(10.5f);

        int pageNum = 1;
        PdfDocument.PageInfo pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        PdfDocument.Page page = pdf.startPage(pageInfo);
        Canvas canvas = page.getCanvas();
        float y = margin;

        canvas.drawText(examTitle, margin, y + 14, titlePaint);
        y += 28;
        canvas.drawText("Total Questions: " + questions.length() + "  |  Generated via Native CBT Exam App", margin, y + 10, optPaint);
        y += 24;

        StringBuilder answerKeySummary = new StringBuilder();

        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.getJSONObject(i);
            int num = q.optInt("num", i + 1);
            String rawQ = q.optString("q", "").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
            JSONArray opts = q.optJSONArray("options");
            int ans = q.optInt("ans", 0);
            String exp = q.optString("exp", "");
            char ansChar = (char) ('A' + Math.max(0, Math.min(4, ans)));
            answerKeySummary.append("Q").append(num).append(": (").append(ansChar).append(")  ");

            String blockText = "Q" + num + ". " + rawQ + "\n";
            if (opts != null) {
                for (int k = 0; k < opts.length(); k++) {
                    blockText += "   (" + (char) ('A' + k) + ") " + opts.optString(k, "") + "\n";
                }
            }

            StaticLayout layout = StaticLayout.Builder.obtain(blockText, 0, blockText.length(), qPaint, contentWidth)
                    .setLineSpacing(2f, 1.15f)
                    .build();

            if (y + layout.getHeight() > pageHeight - margin) {
                pdf.finishPage(page);
                pageNum++;
                pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
                page = pdf.startPage(pageInfo);
                canvas = page.getCanvas();
                y = margin;
            }

            canvas.save();
            canvas.translate(margin, y);
            layout.draw(canvas);
            canvas.restore();
            y += layout.getHeight() + 10;
        }

        // Answer Key & Solutions Page
        pdf.finishPage(page);
        pageNum++;
        pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        page = pdf.startPage(pageInfo);
        canvas = page.getCanvas();
        y = margin;

        canvas.drawText("ANSWER KEY & SOLUTIONS", margin, y + 14, titlePaint);
        y += 28;

        StaticLayout keyLayout = StaticLayout.Builder.obtain(answerKeySummary.toString(), 0, answerKeySummary.length(), keyPaint, contentWidth)
                .setLineSpacing(3f, 1.2f)
                .build();
        canvas.save();
        canvas.translate(margin, y);
        keyLayout.draw(canvas);
        canvas.restore();
        y += keyLayout.getHeight() + 18;

        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.getJSONObject(i);
            int num = q.optInt("num", i + 1);
            int ans = q.optInt("ans", 0);
            char ansChar = (char) ('A' + Math.max(0, Math.min(4, ans)));
            String exp = q.optString("exp", "").replaceAll("<[^>]+>", " ").trim();
            String solLine = "Q" + num + " [" + ansChar + "]: " + exp;

            StaticLayout solLayout = StaticLayout.Builder.obtain(solLine, 0, solLine.length(), optPaint, contentWidth)
                    .setLineSpacing(2f, 1.15f)
                    .build();

            if (y + solLayout.getHeight() > pageHeight - margin) {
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
            y += solLayout.getHeight() + 6;
        }

        pdf.finishPage(page);
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        pdf.writeTo(baos);
        pdf.close();
        return baos.toByteArray();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_PDF_REQUEST && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress('Copying PDF into native C++ engine...');", null));
            executor.execute(() -> {
                try {
                    File tempPdf = new File(getCacheDir(), "input_exam.pdf");
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream out = new FileOutputStream(tempPdf)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                    }
                    String jsonResult = PdfExamParserEngine.parsePdfToJson(this, tempPdf, msg ->
                        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress(" + JSONObject.quote(msg) + ");", null))
                    );
                    File outJson = new File(getCacheDir(), "parsed_exam.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(jsonResult.getBytes("UTF-8"));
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
        } else if (requestCode == SAVE_PDF_REQUEST && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri saveUri = data.getData();
            executor.execute(() -> {
                try (OutputStream os = getContentResolver().openOutputStream(saveUri)) {
                    if (os != null && pendingPdfBytes != null) {
                        os.write(pendingPdfBytes);
                        runOnUiThread(() -> Toast.makeText(MainActivity.this, "PDF Exam Paper Saved Successfully!", Toast.LENGTH_LONG).show());
                    }
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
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
