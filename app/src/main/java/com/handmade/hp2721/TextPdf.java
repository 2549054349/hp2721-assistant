package com.handmade.hp2721;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 把纯文本按 A4 排版成 PDF，交给打印机 */
public final class TextPdf {

    private static final int PW = 595;   // A4 点宽（72dpi）
    private static final int PH = 842;
    private static final float MARGIN = 56f;

    private TextPdf() {}

    /** UTF-8 优先，出现替换符就按 GBK 再解一遍（老 txt 常是 GBK） */
    public static String decode(byte[] raw) {
        String s = new String(raw, StandardCharsets.UTF_8);
        if (s.indexOf('\uFFFD') >= 0) {
            try {
                s = new String(raw, Charset.forName("GBK"));
            } catch (Exception ignored) {
            }
        }
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
            s = s.substring(1);
        }
        return s;
    }

    public static byte[] build(String text) throws Exception {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.BLACK);
        p.setTextSize(11f);
        p.setTypeface(Typeface.create(Typeface.SERIF, Typeface.NORMAL));

        float maxW = PW - MARGIN * 2;
        float lineH = 15.5f;

        List<String> lines = new ArrayList<>();
        for (String para : text.split("\n", -1)) {
            String s = para.replace("\r", "").replace("\t", "    ");
            if (s.isEmpty()) {
                lines.add("");
                continue;
            }
            StringBuilder cur = new StringBuilder();
            float w = 0f;
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                float cw = p.measureText(String.valueOf(ch));
                if (w + cw > maxW && cur.length() > 0) {
                    lines.add(cur.toString());
                    cur.setLength(0);
                    w = 0f;
                }
                cur.append(ch);
                w += cw;
            }
            lines.add(cur.toString());
        }

        PdfDocument doc = new PdfDocument();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            int pageNo = 0;
            int i = 0;
            while (i < lines.size()) {
                PdfDocument.PageInfo pi = new PdfDocument.PageInfo.Builder(PW, PH, ++pageNo).create();
                PdfDocument.Page page = doc.startPage(pi);
                Canvas cv = page.getCanvas();
                cv.drawColor(Color.WHITE);
                float y = MARGIN + 10f;
                while (i < lines.size() && y < PH - MARGIN) {
                    cv.drawText(lines.get(i++), MARGIN, y, p);
                    y += lineH;
                }
                doc.finishPage(page);
            }
            doc.writeTo(bos);
        } finally {
            doc.close();
        }
        return bos.toByteArray();
    }
}