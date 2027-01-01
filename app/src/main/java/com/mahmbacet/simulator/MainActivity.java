package com.mahmbacet.simulator;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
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
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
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
                try (InputStream is = new java.io.FileInputStream(f)) {
                    int read = is.read(bytes);
                    return read > 0 ? new String(bytes, 0, read, "UTF-8") : "[]";
                }
            } catch (Exception e) {
                return "[]";
            }
        }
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
                        runOnUiThread(() -> webView.evaluateJavascript("if(window.onNativePdfProgress) onNativePdfProgress(" + org.json.JSONObject.quote(msg) + ");", null))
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
                        webView.evaluateJavascript("if(window.onNativePdfError) onNativePdfError(" + org.json.JSONObject.quote(err) + ");", null);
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
