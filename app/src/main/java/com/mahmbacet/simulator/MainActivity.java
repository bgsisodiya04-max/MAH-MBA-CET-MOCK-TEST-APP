package com.mahmbacet.simulator;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private WebView webView;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private ActivityResultLauncher<Intent> pdfPickerLauncher;
    private ActivityResultLauncher<Intent> jsonPickerLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);

        webView.addJavascriptInterface(new NativeBridge(), "AndroidEngine");
        webView.setWebViewClient(new WebViewClient());

        pdfPickerLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) processPdfAsync(uri);
                }
            }
        );

        jsonPickerLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) loadJsonAsync(uri);
                }
            }
        );

        webView.loadUrl("file:///android_asset/cbt_ui.html");
    }

    private void processPdfAsync(Uri pdfUri) {
        runOnUiThread(() -> webView.evaluateJavascript("window.onNativeProgress('Extracting PDF & Cropping Diagrams...')", null));
        executor.execute(() -> {
            try {
                File outJson = new File(getCacheDir(), "parsed_exam.json");
                PdfExamParserEngine.parsePdfToJsonFile(this, pdfUri, outJson, msg ->
                    runOnUiThread(() -> webView.evaluateJavascript("window.onNativeProgress(" + quoteJs(msg) + ")", null))
                );
                String jsonText = readFileToString(outJson);
                runOnUiThread(() -> webView.evaluateJavascript("window.onNativeExamLoaded(" + quoteJs(jsonText) + ")", null));
            } catch (Exception e) {
                runOnUiThread(() -> webView.evaluateJavascript("window.onNativeError(" + quoteJs(e.getMessage()) + ")", null));
            }
        });
    }

    private void loadJsonAsync(Uri jsonUri) {
        executor.execute(() -> {
            try {
                java.io.InputStream is = getContentResolver().openInputStream(jsonUri);
                byte[] bytes = is.readAllBytes();
                is.close();
                String jsonText = new String(bytes, StandardCharsets.UTF_8);
                runOnUiThread(() -> webView.evaluateJavascript("window.onNativeExamLoaded(" + quoteJs(jsonText) + ")", null));
            } catch (Exception e) {
                runOnUiThread(() -> webView.evaluateJavascript("window.onNativeError(" + quoteJs(e.getMessage()) + ")", null));
            }
        });
    }

    private String readFileToString(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        byte[] data = new byte[(int) f.length()];
        fis.read(data);
        fis.close();
        return new String(data, StandardCharsets.UTF_8);
    }

    private String quoteJs(String s) {
        if (s == null) return """";
        return """ + s.replace("\", "\\").replace(""", "\"").replace("
", "\n").replace("", "") + """;
    }

    public class NativeBridge {
        @JavascriptInterface
        public void openPdfPicker() {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/pdf");
            pdfPickerLauncher.launch(intent);
        }

        @JavascriptInterface
        public void openJsonPicker() {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            jsonPickerLauncher.launch(intent);
        }
    }
}
