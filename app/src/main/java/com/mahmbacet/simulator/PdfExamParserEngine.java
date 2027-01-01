package com.mahmbacet.simulator;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import com.google.android.gms.tasks.Tasks;
import com.google.gson.Gson;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import com.tom_roush.pdfbox.text.TextPosition;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PdfExamParserEngine {
    public interface ProgressCallback {
        void onProgress(String message);
    }

    public static class QuestionItem {
        public int num;
        public String topic;
        public String q;
        public String tableHtml;
        public String imageBase64;
        public List<String> options = new ArrayList<>();
        public int ans = 0;
        public String exp = "";
    }

    public static void parsePdfToJsonFile(Context ctx, Uri pdfUri, File outFile, ProgressCallback cb) throws Exception {
        PDFBoxResourceLoader.init(ctx);
        File tempPdf = new File(ctx.getCacheDir(), "input_exam.pdf");
        try (InputStream is = ctx.getContentResolver().openInputStream(pdfUri);
             FileOutputStream fos = new FileOutputStream(tempPdf)) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) > 0) fos.write(buf, 0, len);
        }

        PDDocument doc = PDDocument.load(tempPdf);
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tempPdf, ParcelFileDescriptor.MODE_READ_ONLY);
        PdfRenderer renderer = new PdfRenderer(pfd);
        TextRecognizer ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

        int pageCount = doc.getNumberOfPages();
        Map<Integer, QuestionItem> questionMap = new TreeMap<>();
        Map<Integer, Integer> answerKeyMap = new HashMap<>();
        Map<Integer, String> explanationMap = new HashMap<>();

        String currentSection = "Logical Reasoning";

        for (int p = 0; p < pageCount; p++) {
            cb.onProgress("Scanning Page " + (p + 1) + " of " + pageCount + "...");
            PageLayoutStripper stripper = new PageLayoutStripper();
            stripper.setStartPage(p + 1);
            stripper.setEndPage(p + 1);
            stripper.getText(doc);

            List<WordBox> words = stripper.words;
            String pageText = stripper.buildCleanText();

            if (pageText.trim().length() < 40) {
                Bitmap bmp = renderPage(renderer, p, 2.0f);
                Text result = Tasks.await(ocr.process(InputImage.fromBitmap(bmp, 0)));
                pageText = result.getText();
                bmp.recycle();
            }

            if (pageText.toLowerCase().contains("abstract reasoning")) currentSection = "Abstract Reasoning";
            else if (pageText.toLowerCase().contains("quantitative aptitude")) currentSection = "Quantitative Aptitude";
            else if (pageText.toLowerCase().contains("verbal ability") || pageText.toLowerCase().contains("reading comprehension")) currentSection = "Verbal & RC";
            else if (pageText.toLowerCase().contains("logical reasoning")) currentSection = "Logical Reasoning";

            extractAnswerKeys(pageText, answerKeyMap, explanationMap);
            parseQuestionsFromPage(pageText, words, renderer, p, currentSection, questionMap);
        }

        for (QuestionItem item : questionMap.values()) {
            if (answerKeyMap.containsKey(item.num)) item.ans = answerKeyMap.get(item.num);
            if (explanationMap.containsKey(item.num)) item.exp = explanationMap.get(item.num);
            if (item.num >= 1 && item.num <= 75) item.topic = "Logical Reasoning";
            else if (item.num >= 76 && item.num <= 100) item.topic = "Abstract Reasoning";
            else if (item.num >= 101 && item.num <= 150) item.topic = "Quant & DI";
            else if (item.num >= 151 && item.num <= 200) item.topic = "Verbal & RC";
        }

        renderer.close();
        pfd.close();
        doc.close();

        List<QuestionItem> finalList = new ArrayList<>(questionMap.values());
        try (FileWriter writer = new FileWriter(outFile, StandardCharsets.UTF_8)) {
            new Gson().toJson(finalList, writer);
        }
    }

    private static void extractAnswerKeys(String text, Map<Integer, Integer> ansMap, Map<Integer, String> expMap) {
        Pattern keyPat = Pattern.compile("(?m)(?:^|\s)(\d{1,3})\s*[-\.)]\s*([A-E])(?:\b|\s|$)");
        Matcher m = keyPat.matcher(text);
        while (m.find()) {
            int qn = Integer.parseInt(m.group(1));
            int idx = m.group(2).charAt(0) - 'A';
            if (qn >= 1 && qn <= 200) ansMap.put(qn, idx);
        }
    }

    private static void parseQuestionsFromPage(String text, List<WordBox> words, PdfRenderer renderer, int pageIdx, String section, Map<Integer, QuestionItem> map) {
        Pattern qSplit = Pattern.compile("(?m)(?:^|\n)\s*(?:Q\.?\s*|Question\s*)?(\d{1,3})(?:\.|\)|\s+)(?=[A-Z0-9\(\[])");
        Matcher m = qSplit.matcher(text);
        List<int[]> spans = new ArrayList<>();
        while (m.find()) {
            int qn = Integer.parseInt(m.group(1));
            if (qn >= 1 && qn <= 200) spans.add(new int[]{qn, m.start(), m.end()});
        }

        for (int i = 0; i < spans.size(); i++) {
            int qn = spans.get(i)[0];
            int bodyStart = spans.get(i)[2];
            int bodyEnd = (i + 1 < spans.size()) ? spans.get(i + 1)[1] : text.length();
            String block = text.substring(bodyStart, bodyEnd).trim();

            Pattern optPat = Pattern.compile("(?:^|\n|\s{2,})([A-E])\s*[-\)\.]\s*");
            Matcher om = optPat.matcher(block);
            List<int[]> optSpans = new ArrayList<>();
            while (om.find()) optSpans.add(new int[]{om.start(), om.end()});

            if (optSpans.size() >= 4) {
                QuestionItem item = new QuestionItem();
                item.num = qn;
                item.topic = section;
                item.q = block.substring(0, optSpans.get(0)[0]).trim();
                for (int k = 0; k < optSpans.size() && k < 5; k++) {
                    int oStart = optSpans.get(k)[1];
                    int oEnd = (k + 1 < optSpans.size()) ? optSpans.get(k + 1)[0] : block.length();
                    item.options.add(block.substring(oStart, oEnd).trim());
                }
                if (qn >= 76 && qn <= 100 && !words.isEmpty()) {
                    item.imageBase64 = cropDiagramForQuestion(renderer, pageIdx, words, qn);
                }
                if (!map.containsKey(qn) || item.q.length() > map.get(qn).q.length()) {
                    map.put(qn, item);
                }
            }
        }
    }

    private static String cropDiagramForQuestion(PdfRenderer renderer, int pageIdx, List<WordBox> words, int qn) {
        try {
            float yTop = -1, yBot = -1;
            String target = "Q" + qn;
            for (WordBox w : words) {
                if (w.text.equalsIgnoreCase(target) || w.text.equals(qn + ".")) {
                    yTop = w.y;
                } else if (yTop > 0 && (w.text.startsWith("A-") || w.text.equals("A"))) {
                    yBot = w.y;
                    break;
                }
            }
            if (yTop > 0 && yBot > yTop + 15) {
                Bitmap full = renderPage(renderer, pageIdx, 2.0f);
                int topPx = Math.max(0, (int) (yTop * 2.0f));
                int botPx = Math.min(full.getHeight(), (int) (yBot * 2.0f));
                if (botPx - topPx > 30) {
                    Bitmap crop = Bitmap.createBitmap(full, 0, topPx, full.getWidth(), botPx - topPx);
                    cleanWatermark(crop);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    crop.compress(Bitmap.CompressFormat.PNG, 90, baos);
                    crop.recycle();
                    full.recycle();
                    return "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                }
                full.recycle();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static void cleanWatermark(Bitmap bmp) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        for (int i = 0; i < pixels.length; i++) {
            int c = pixels[i];
            int r = Color.red(c), g = Color.green(c), b = Color.blue(c);
            if (r > 205 && g > 205 && b > 205) pixels[i] = Color.WHITE;
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
    }

    private static Bitmap renderPage(PdfRenderer renderer, int pageIdx, float scale) {
        PdfRenderer.Page page = renderer.openPage(pageIdx);
        Bitmap bmp = Bitmap.createBitmap((int) (page.getWidth() * scale), (int) (page.getHeight() * scale), Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
        page.close();
        return bmp;
    }

    static class WordBox {
        String text;
        float x, y;
        WordBox(String t, float x, float y) { this.text = t; this.x = x; this.y = y; }
    }

    static class PageLayoutStripper extends PDFTextStripper {
        List<WordBox> words = new ArrayList<>();
        PageLayoutStripper() throws Exception { super(); }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws java.io.IOException {
            if (textPositions == null || textPositions.isEmpty()) return;
            TextPosition first = textPositions.get(0);
            float pageH = first.getPageHeight();
            float y = first.getYDirAdj();
            float fontSize = first.getFontSizeInPt();
            float skew = Math.abs(first.getTextMatrix().getShearX());
            if (y < pageH * 0.065f || y > pageH * 0.935f) return;
            if (fontSize > 32f || skew > 0.15f) return;
            words.add(new WordBox(text.trim(), first.getXDirAdj(), y));
            super.writeString(text, textPositions);
        }

        String buildCleanText() {
            StringBuilder sb = new StringBuilder();
            float lastY = -1;
            for (WordBox w : words) {
                if (lastY >= 0 && Math.abs(w.y - lastY) > 6f) sb.append("\n");
                else sb.append(" ");
                sb.append(w.text);
                lastY = w.y;
            }
            return sb.toString();
        }
    }
}
