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
                token.append(chunks.get(j).text);
                String t = token.toString().trim();
                if (t.equals(target + ".") || t.equals("Q" + target) || t.equals("Q." + target) || t.equals(target + ")")) {
                    return y;
                }
            }
        }
        return defaultH * 0.12f;
    }

    private static JSONObject parseSingleQuestion(int qNum, String block, int ansIdx, String exp) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("num", qNum);
        obj.put("topic", mapSection(qNum));

        Pattern optPat = Pattern.compile("(?:^|\\n|\\s{2,})\\(?([A-Ea-e1-5])\\)?\\s*[.):\\-]\\s+");
        Matcher om = optPat.matcher(block);
        List<int[]> optPos = new ArrayList<>();
        while (om.find()) {
            optPos.add(new int[]{om.start(), om.end()});
        }

        String qText = block;
        JSONArray opts = new JSONArray();
        if (optPos.size() >= 4) {
            qText = block.substring(0, optPos.get(0)[0]).trim();
            int count = Math.min(5, optPos.size());
            for (int i = 0; i < count; i++) {
                int s = optPos.get(i)[1];
                int e = (i + 1 < optPos.size()) ? optPos.get(i + 1)[0] : block.length();
                opts.put(block.substring(s, e).trim().replaceAll("\\s+", " "));
            }
        }
        while (opts.length() < 5) opts.put("Option " + (char) ('A' + opts.length()));

        obj.put("q", buildHtmlWithTables(qText));
        obj.put("options", opts);
        obj.put("ans", ansIdx);
        obj.put("exp", exp.isEmpty() ? "Refer to official answer key." : exp);
        return obj;
    }

    private static String buildHtmlWithTables(String text) {
        String[] lines = text.split("\n");
        StringBuilder out = new StringBuilder();
        List<String[]> tableRows = new ArrayList<>();
        for (String line : lines) {
            if (line.contains(" | ")) {
                tableRows.add(line.split("\\s*\\|\\s*"));
            } else {
                if (tableRows.size() >= 2) out.append(renderHtmlTable(tableRows));
                else for (String[] r : tableRows) out.append(String.join(" ", r)).append("<br>");
                tableRows.clear();
                out.append(line.trim()).append("<br>");
            }
        }
        if (tableRows.size() >= 2) out.append(renderHtmlTable(tableRows));
        return out.toString();
    }

    private static String renderHtmlTable(List<String[]> rows) {
        StringBuilder t = new StringBuilder("<div style='overflow-x:auto;margin:8px 0;'><table style='border-collapse:collapse;width:100%;font-size:13px;'>");
        for (int r = 0; r < rows.size(); r++) {
            t.append("<tr>");
            for (String cell : rows.get(r)) {
                String tag = (r == 0) ? "th" : "td";
                t.append("<").append(tag).append(" style='border:1px solid #cbd5e1;padding:5px 8px;text-align:center;'>")
                 .append(cell).append("</").append(tag).append(">");
            }
            t.append("</tr>");
        }
        t.append("</table></div>");
        return t.toString();
    }

    private static String mapSection(int q) {
        if (q <= 75) return "Logical Reasoning";
        if (q <= 100) return "Abstract Reasoning";
        if (q <= 150) return "Quantitative Aptitude";
        return "Verbal Ability & RC";
    }

    private static Map<Integer, Integer> parseAnswerKey(String keyText) {
        Map<Integer, Integer> map = new HashMap<>();
        Matcher m = Pattern.compile("(\\d{1,3})\\s*[.):\\-]\\s*\\(?([A-Ea-e1-5])\\)?").matcher(keyText);
        while (m.find()) {
            int q = Integer.parseInt(m.group(1));
            char c = Character.toUpperCase(m.group(2).charAt(0));
            int idx = (c >= '1' && c <= '5') ? (c - '1') : (c - 'A');
            if (q >= 1 && q <= 200 && idx >= 0 && idx <= 4) map.put(q, idx);
        }
        return map;
    }

    private static Map<Integer, String> parseExplanations(String keyText) {
        Map<Integer, String> map = new HashMap<>();
        Matcher m = Pattern.compile("(?m)(?:^|\\n)\\s*(\\d{1,3})\\s*[.):\\-]\\s*(.+?)(?=(?:\\n\\s*\\d{1,3}\\s*[.):\\-])|$)", Pattern.DOTALL).matcher(keyText);
        while (m.find()) {
            int q = Integer.parseInt(m.group(1));
            if (q >= 1 && q <= 200) map.put(q, m.group(2).trim());
        }
        return map;
    }

    private static Bitmap renderPageBitmap(PdfRenderer renderer, int pageIdx, int targetW) {
        PdfRenderer.Page page = renderer.openPage(pageIdx);
        int w = targetW;
        int h = (int) ((float) page.getHeight() / page.getWidth() * targetW);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
        page.close();
        return bmp;
    }

    private static String cropQuestionBandBase64(PdfRenderer renderer, int pageIdx, float yRatioStart, float yRatioEnd) {
        try {
            Bitmap full = renderPageBitmap(renderer, pageIdx, 1100);
            int y1 = Math.max(0, Math.min(full.getHeight() - 20, (int) (full.getHeight() * yRatioStart)));
            int y2 = Math.max(y1 + 20, Math.min(full.getHeight(), (int) (full.getHeight() * yRatioEnd)));
            Bitmap cropped = Bitmap.createBitmap(full, 0, y1, full.getWidth(), y2 - y1);
            full.recycle();

            int[] pixels = new int[cropped.getWidth() * cropped.getHeight()];
            cropped.getPixels(pixels, 0, cropped.getWidth(), 0, 0, cropped.getWidth(), cropped.getHeight());
            for (int i = 0; i < pixels.length; i++) {
                int p = pixels[i];
                int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
                if (r > 208 && g > 208 && b > 208) pixels[i] = Color.WHITE;
            }
            cropped.setPixels(pixels, 0, cropped.getWidth(), 0, 0, cropped.getWidth(), cropped.getHeight());

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            cropped.compress(Bitmap.CompressFormat.JPEG, 78, baos);
            cropped.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }
}
