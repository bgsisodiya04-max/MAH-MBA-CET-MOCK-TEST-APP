package com.mahmbacet.simulator;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.Log;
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
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);

            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, String url) {
                    if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                        Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        startActivity(browserIntent);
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
            tv.setText("Startup Error:\n" + Log.getStackTraceString(t));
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
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Cannot open URL: " + e.getMessage(), Toast.LENGTH_SHORT).show();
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
        public void generateAiExam(String provider, String apiKey, String promptText, int count, boolean savePdf) {
            executor.execute(() -> {
                try {
                    notifyProgress("Connecting to " + provider + " over internet...");
                    String systemPrompt = "You are an expert MAH MBA CET exam paper setter. Generate " + count +
                            " multiple-choice questions strictly as a valid JSON array. Each object must have keys: " +
                            "\"num\" (integer starting at 1), \"topic\" (string: Logical Reasoning, Abstract Reasoning, Quantitative Aptitude, or Verbal Ability), " +
                            "\"q\" (clear question text), \"options\" (array of exactly 5 distinct option strings), " +
                            "\"ans\" (integer 0 to 4 indicating the correct option index), and \"exp\" (concise step-by-step solution). " +
                            "Output ONLY raw JSON array with no markdown fences or extra text.";

                    String userPrompt = "Generate " + count + " MAH MBA CET level questions on: " + promptText;
                    String rawResponse;

                    if ("gemini".equalsIgnoreCase(provider)) {
                        rawResponse = callGeminiApi(apiKey, systemPrompt + "\n\n" + userPrompt);
                    } else if ("groq".equalsIgnoreCase(provider)) {
                        rawResponse = callOpenAiCompatibleApi("https://api.groq.com/openai/v1/chat/completions", apiKey, "llama-3.3-70b-versatile", systemPrompt, userPrompt);
                    } else if ("openai".equalsIgnoreCase(provider)) {
                        rawResponse = callOpenAiCompatibleApi("https://api.openai.com/v1/chat/completions", apiKey, "gpt-4o-mini", systemPrompt, userPrompt);
                    } else {
                        rawResponse = callFreePollinationsApi(systemPrompt, userPrompt);
                    }

                    notifyProgress("Validating generated questions...");
                    String cleanJson = extractJsonArray(rawResponse);
                    JSONArray arr = new JSONArray(cleanJson);
                    if (arr.length() == 0) {
                        throw new Exception("AI returned 0 questions. Try a clearer topic or smaller question count.");
                    }

                    File outJson = new File(getCacheDir(), "parsed_exam.json");
                    try (FileOutputStream fos = new FileOutputStream(outJson)) {
                        fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                    }

                    if (savePdf) {
                        notifyProgress("Rendering A4 Exam PDF + Answer Key to Downloads...");
                        String savedName = buildAndSaveExamPdf(arr, promptText);
                        runOnUiThread(() -> {
                            Toast.makeText(MainActivity.this, "Saved PDF: " + savedName, Toast.LENGTH_LONG).show();
                            webView.evaluateJavascript("if(window.onNativePdfSaved) onNativePdfSaved(" + JSONObject.quote(savedName) + ");", null);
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
                    String jsonStr = readParsedExamFile();
                    JSONArray arr = new JSONArray(jsonStr);
                    if (arr.length() == 0) {
                        throw new Exception("No exam loaded yet to export.");
                    }
                    notifyProgress("Building A4 PDF from loaded questions...");
                    String savedName = buildAndSaveExamPdf(arr, title);
                    runOnUiThread(() -> {
                        Toast.makeText(MainActivity.this, "Saved PDF: " + savedName, Toast.LENGTH_LONG).show();
                        webView.evaluateJavascript("if(window.onNativePdfSaved) onNativePdfSaved(" + JSONObject.quote(savedName) + ");", null);
                    });
                } catch (Throwable e) {
                    String err = e.getMessage() != null ? e.getMessage() : e.toString();
                    runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfError) onNativePdfError(" + JSONObject.quote(err) + ");", null));
                }
            });
        }
    }

    private void notifyProgress(String msg) {
        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress(" + JSONObject.quote(msg) + ");", null));
    }

    private String callFreePollinationsApi(String sys, String user) throws Exception {
        String encoded = URLEncoder.encode(sys + "\n\n" + user, "UTF-8");
        URL url = new URL("https://text.pollinations.ai/" + encoded + "?model=openai&json=true");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);
        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readAllStream(is);
        if (code < 200 || code >= 300) {
            throw new Exception("Free AI server error (" + code + "): " + resp);
        }
        return resp;
    }

    private String callGeminiApi(String apiKey, String prompt) throws Exception {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("Please enter your Gemini API key or select Built-In Free Internet AI.");
        }
        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=" + apiKey.trim());
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setDoOutput(true);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);

        JSONObject part = new JSONObject().put("text", prompt);
        JSONObject content = new JSONObject().put("parts", new JSONArray().put(part));
        JSONObject payload = new JSONObject().put("contents", new JSONArray().put(content));

        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readAllStream(is);
        if (code < 200 || code >= 300) {
            throw new Exception("Gemini API error (" + code + "): " + resp);
        }
        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text");
    }

    private String callOpenAiCompatibleApi(String endpoint, String apiKey, String model, String sys, String user) throws Exception {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("Please enter your API key or select Built-In Free Internet AI.");
        }
        URL url = new URL(endpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
        conn.setDoOutput(true);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(90000);

        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system").put("content", sys));
        msgs.put(new JSONObject().put("role", "user").put("content", user));

        JSONObject payload = new JSONObject();
        payload.put("model", model);
        payload.put("messages", msgs);
        payload.put("temperature", 0.4);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String resp = readAllStream(is);
        if (code < 200 || code >= 300) {
            throw new Exception("API error (" + code + "): " + resp);
        }
        JSONObject root = new JSONObject(resp);
        return root.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content");
    }

    private String readAllStream(InputStream is) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append("\n");
            }
        }
        return sb.toString();
    }

    private String extractJsonArray(String raw) throws Exception {
        int start = raw.indexOf('[');
        int end = raw.lastIndexOf(']');
        if (start == -1 || end == -1 || end <= start) {
            throw new Exception("Could not find valid JSON questions in AI response.");
        }
        return raw.substring(start, end + 1);
    }

    private String buildAndSaveExamPdf(JSONArray questions, String title) throws Exception {
        PdfDocument pdf = new PdfDocument();
        int pageWidth = 595;
        int pageHeight = 842;
        int margin = 40;
        int usableWidth = pageWidth - (margin * 2);

        TextPaint titlePaint = new TextPaint();
        titlePaint.setColor(Color.BLACK);
        titlePaint.setTextSize(16f);
        titlePaint.setFakeBoldText(true);

        TextPaint bodyPaint = new TextPaint();
        bodyPaint.setColor(Color.DKGRAY);
        bodyPaint.setTextSize(11f);

        TextPaint boldPaint = new TextPaint();
        boldPaint.setColor(Color.BLACK);
        boldPaint.setTextSize(11.5f);
        boldPaint.setFakeBoldText(true);

        Paint linePaint = new Paint();
        linePaint.setColor(Color.LTGRAY);
        linePaint.setStrokeWidth(1f);

        int pageNum = 1;
        PdfDocument.PageInfo pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        PdfDocument.Page page = pdf.startPage(pageInfo);
        Canvas canvas = page.getCanvas();
        int y = margin;

        String headerTitle = (title == null || title.trim().isEmpty()) ? "MAH MBA CET Practice Exam Paper" : title.trim();
        StaticLayout headerLayout = StaticLayout.Builder.obtain(headerTitle, 0, headerTitle.length(), titlePaint, usableWidth).build();
        canvas.save();
        canvas.translate(margin, y);
        headerLayout.draw(canvas);
        canvas.restore();
        y += headerLayout.getHeight() + 8;

        String subHeader = "Questions: " + questions.length() + " | Marking: +1 Correct, 0 Negative";
        canvas.drawText(subHeader, margin, y + 10, bodyPaint);
        y += 22;
        canvas.drawLine(margin, y, pageWidth - margin, y, linePaint);
        y += 16;

        for (int i = 0; i < questions.length(); i++) {
            JSONObject qObj = questions.getJSONObject(i);
            int num = qObj.optInt("num", i + 1);
            String qText = stripHtml(qObj.optString("q", ""));
            JSONArray opts = qObj.optJSONArray("options");

            String fullQ = "Q" + num + ". " + qText;
            StaticLayout qLayout = StaticLayout.Builder.obtain(fullQ, 0, fullQ.length(), boldPaint, usableWidth).build();

            int blockHeight = qLayout.getHeight() + 10;
            if (opts != null) {
                blockHeight += opts.length() * 18;
            }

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
            y += qLayout.getHeight() + 6;

            if (opts != null) {
                for (int o = 0; o < opts.length(); o++) {
                    char letter = (char) ('A' + o);
                    String optLine = "(" + letter + ") " + stripHtml(opts.optString(o, ""));
                    StaticLayout oLayout = StaticLayout.Builder.obtain(optLine, 0, optLine.length(), bodyPaint, usableWidth - 14).build();
                    if (y + oLayout.getHeight() > pageHeight - margin) {
                        pdf.finishPage(page);
                        pageNum++;
                        pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
                        page = pdf.startPage(pageInfo);
                        canvas = page.getCanvas();
                        y = margin;
                    }
                    canvas.save();
                    canvas.translate(margin + 14, y);
                    oLayout.draw(canvas);
                    canvas.restore();
                    y += oLayout.getHeight() + 3;
                }
            }
            y += 10;
        }

        pdf.finishPage(page);
        pageNum++;
        pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
        page = pdf.startPage(pageInfo);
        canvas = page.getCanvas();
        y = margin;

        canvas.drawText("ANSWER KEY & SOLUTIONS", margin, y + 14, titlePaint);
        y += 28;
        canvas.drawLine(margin, y, pageWidth - margin, y, linePaint);
        y += 16;

        for (int i = 0; i < questions.length(); i++) {
            JSONObject qObj = questions.getJSONObject(i);
            int num = qObj.optInt("num", i + 1);
            int ans = qObj.optInt("ans", 0);
            char ansChar = (char) ('A' + Math.max(0, Math.min(4, ans)));
            String exp = stripHtml(qObj.optString("exp", ""));
            String ansLine = "Q" + num + ": (" + ansChar + ")  " + exp;

            StaticLayout aLayout = StaticLayout.Builder.obtain(ansLine, 0, ansLine.length(), bodyPaint, usableWidth).build();
            if (y + aLayout.getHeight() > pageHeight - margin) {
                pdf.finishPage(page);
                pageNum++;
                pageInfo = new PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create();
                page = pdf.startPage(pageInfo);
                canvas = page.getCanvas();
                y = margin;
            }
            canvas.save();
            canvas.translate(margin, y);
            aLayout.draw(canvas);
            canvas.restore();
            y += aLayout.getHeight() + 8;
        }

        pdf.finishPage(page);

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "CBT_Mock_Paper_" + stamp + ".pdf";

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new Exception("Could not create PDF in Downloads.");
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                pdf.writeTo(out);
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) dir.mkdirs();
            File outFile = new File(dir, fileName);
            try (FileOutputStream out = new FileOutputStream(outFile)) {
                pdf.writeTo(out);
            }
        }

        pdf.close();
        return fileName;
    }

    private String stripHtml(String s) {
        if (s == null) return "";
        return s.replaceAll("<[^>]*>", " ").replaceAll("&nbsp;", " ").replaceAll("\s+", " ").trim();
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
