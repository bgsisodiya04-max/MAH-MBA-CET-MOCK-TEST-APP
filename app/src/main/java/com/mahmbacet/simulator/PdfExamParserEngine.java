package com.mahmbacet.simulator;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import com.tom_roush.pdfbox.text.TextPosition;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PdfExamParserEngine {
    public interface ProgressCallback {
        void onProgress(String message);
    }

    static class TextChunk {
        String text;
        float x, y, width, height, fontSize;
        int page;
    }

    public static String parsePdfToJson(Context ctx, File pdfFile, ProgressCallback cb) throws Exception {
        cb.onProgress("Opening PDF in Native Java/C++ Engine...");
        PDDocument doc = PDDocument.load(pdfFile);
        int totalPages = doc.getNumberOfPages();

        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY);
        PdfRenderer renderer = new PdfRenderer(pfd);
        TextRecognizer ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

        StringBuilder fullText = new StringBuilder();
        Map<Integer, Integer> qToPage = new HashMap<>();
        Map<Integer, Float> qToY = new HashMap<>();
        Map<Integer, Float> qToEndY = new HashMap<>();
        Map<Integer, Float> pageHeights = new HashMap<>();

        Pattern qStartPat = Pattern.compile("(?m)(?:^|\\n)\\s*(?:Q\\.?\\s*)?(\\d{1,3})\\s*[.):\\-]\\s+");

        for (int p = 0; p < totalPages; p++) {
            final int pageNum = p + 1;
            if (pageNum % 5 == 1 || pageNum == totalPages) {
                cb.onProgress("Scanning page " + pageNum + " of " + totalPages + " (filtering watermarks & headers)...");
            }

            float pHeight = doc.getPage(p).getMediaBox().getHeight();
            float pWidth = doc.getPage(p).getMediaBox().getWidth();
            pageHeights.put(pageNum, pHeight);

            final List<TextChunk> chunks = new ArrayList<>();
            PDFTextStripper stripper = new PDFTextStripper() {
                @Override
                protected void writeString(String string, List<TextPosition> textPositions) throws IOException {
                    for (TextPosition tp : textPositions) {
                        float scaleX = Math.abs(tp.getTextMatrix().getScaleX());
                        float shearX = Math.abs(tp.getTextMatrix().getShearX());
                        float fontSize = tp.getFontSizeInPt();
                        float y = tp.getYDirAdj();

                        if (shearX > 0.12f * scaleX) continue;
                        if (fontSize > 30f || fontSize < 5f) continue;
                        if (y < pHeight * 0.065f || y > pHeight * 0.935f) continue;

                        TextChunk c = new TextChunk();
                        c.text = tp.getUnicode();
                        c.x = tp.getXDirAdj();
                        c.y = y;
                        c.width = tp.getWidthDirAdj();
                        c.height = tp.getHeightDir();
                        c.fontSize = fontSize;
                        c.page = pageNum;
                        chunks.add(c);
                    }
                }
            };
            stripper.setStartPage(pageNum);
            stripper.setEndPage(pageNum);
            stripper.getText(doc);

            String pageText = reconstructCleanPageText(chunks, pWidth);

            if (pageText.trim().length() < 40) {
                cb.onProgress("Running On-Device ML Kit OCR on scanned page " + pageNum + "...");
                Bitmap bmp = renderPageBitmap(renderer, p, 1400);
                InputImage img = InputImage.fromBitmap(bmp, 0);
                Text visionText = Tasks.await(ocr.process(img));
                pageText = visionText.getText();
                bmp.recycle();
            }

            Matcher m = qStartPat.matcher(pageText);
            List<Integer> pageQs = new ArrayList<>();
            while (m.find()) {
                int qNum = Integer.parseInt(m.group(1));
                if (qNum >= 1 && qNum <= 200 && !qToPage.containsKey(qNum)) {
                    qToPage.put(qNum, pageNum);
                    float approxY = findQuestionY(chunks, qNum, pHeight);
                    qToY.put(qNum, approxY);
                    pageQs.add(qNum);
                }
            }
            for (int i = 0; i < pageQs.size(); i++) {
                int curr = pageQs.get(i);
                float endY = (i + 1 < pageQs.size()) ? qToY.get(pageQs.get(i + 1)) : pHeight * 0.92f;
                qToEndY.put(curr, endY);
            }

            fullText.append("\n--- PAGE ").append(pageNum).append(" ---\n").append(pageText);
        }

        cb.onProgress("Extracting questions, DI tables, answer keys & cropping Abstract Reasoning figures...");
        String rawAll = fullText.toString();

        String bodyText = rawAll;
        String keyText = "";
        Matcher keySplit = Pattern.compile("(?i)(?:answer\\s*key|solutions|detailed\\s*solutions|hints\\s*&\\s*solutions)").matcher(rawAll);
        while (keySplit.find()) {
            if (keySplit.start() > rawAll.length() * 0.45) {
                bodyText = rawAll.substring(0, keySplit.start());
                keyText = rawAll.substring(keySplit.start());
                break;
            }
        }

        Map<Integer, Integer> ansMap = parseAnswerKey(keyText);
        Map<Integer, String> expMap = parseExplanations(keyText);

        JSONArray questionsArray = new JSONArray();
        Matcher qMatcher = qStartPat.matcher(bodyText);
        List<int[]> spans = new ArrayList<>();
        List<Integer> qNums = new ArrayList<>();
        while (qMatcher.find()) {
            int qn = Integer.parseInt(qMatcher.group(1));
            if (qn >= 1 && qn <= 200) {
                spans.add(new int[]{qMatcher.start(), qMatcher.end()});
                qNums.add(qn);
            }
        }

        Map<Integer, JSONObject> uniqueQuestions = new HashMap<>();
        for (int i = 0; i < spans.size(); i++) {
            int qn = qNums.get(i);
            if (uniqueQuestions.containsKey(qn)) continue;
            int start = spans.get(i)[1];
            int end = (i + 1 < spans.size()) ? spans.get(i + 1)[0] : bodyText.length();
            String block = bodyText.substring(start, end).trim();

            JSONObject qObj = parseSingleQuestion(qn, block, ansMap.getOrDefault(qn, 0), expMap.getOrDefault(qn, ""));
            int pg = qToPage.getOrDefault(qn, -1);
            boolean needsCrop = (qn >= 76 && qn <= 100) || qObj.getString("q").length() < 28 || block.toLowerCase().contains("figure");

            if (pg > 0 && needsCrop) {
                float pH = pageHeights.getOrDefault(pg, 842f);
                float y1 = Math.max(pH * 0.06f, qToY.getOrDefault(qn, pH * 0.1f) - 18f);
                float y2 = Math.min(pH * 0.93f, qToEndY.getOrDefault(qn, pH * 0.85f));
                if (y2 - y1 > 45f) {
                    String b64 = cropQuestionBandBase64(renderer, pg - 1, y1 / pH, y2 / pH);
                    if (b64 != null) qObj.put("image", b64);
                }
            }
            uniqueQuestions.put(qn, qObj);
        }

        List<Integer> sortedKeys = new ArrayList<>(uniqueQuestions.keySet());
        Collections.sort(sortedKeys);
        for (int k : sortedKeys) questionsArray.put(uniqueQuestions.get(k));

        ocr.close();
        renderer.close();
        pfd.close();
        doc.close();

        cb.onProgress("Ready! Loaded " + questionsArray.length() + " questions.");
        return questionsArray.toString();
    }

    private static String reconstructCleanPageText(List<TextChunk> chunks, float pageWidth) {
        if (chunks.isEmpty()) return "";
        Collections.sort(chunks, new Comparator<TextChunk>() {
            @Override
            public int compare(TextChunk a, TextChunk b) {
                if (Math.abs(a.y - b.y) > 4.5f) return Float.compare(a.y, b.y);
                return Float.compare(a.x, b.x);
            }
        });
        StringBuilder sb = new StringBuilder();
        float lastY = -1f, lastXEnd = -1f;
        for (TextChunk c : chunks) {
            if (lastY >= 0 && Math.abs(c.y - lastY) > 5.0f) {
                sb.append("\n");
                lastXEnd = -1f;
            } else if (lastXEnd >= 0 && (c.x - lastXEnd) > c.fontSize * 0.28f) {
                sb.append((c.x - lastXEnd) > 28f ? " | " : " ");
            }
            sb.append(c.text);
            lastY = c.y;
            lastXEnd = c.x + c.width;
        }
        String res = sb.toString();
        res = res.replaceAll("(?i)(?:cetking|mba\\s*cet\\s*\\d{4}|slot\\s*\\d|www\\.[a-z0-9.-]+|\\+91\\s*\\d{10})", "");
        return res;
    }

    private static float findQuestionY(List<TextChunk> chunks, int qNum, float defaultH) {
        String target = String.valueOf(qNum);
        for (int i = 0; i < chunks.size(); i++) {
            StringBuilder token = new StringBuilder();
            float y = chunks.get(i).y;
            for (int j = i; j < Math.min(i + 5, chunks.size()); j++) {
                if (Math.abs(chunks.get(j).y - y) > 4f) break;
