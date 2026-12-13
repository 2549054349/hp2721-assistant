package com.handmade.hp2721;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;

/** 把多张图片合成一个多页 PDF，一页一张，A4 等比居中 */
public final class MultiImagePdf {

    private static final int PW = 595;
    private static final int PH = 842;

    private MultiImagePdf() {}

    public static byte[] build(List<Bitmap> images) throws Exception {
        PdfDocument doc = new PdfDocument();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            int page = 0;
            for (Bitmap bmp : images) {
                PdfDocument.PageInfo pi = new PdfDocument.PageInfo.Builder(PW, PH, ++page).create();
                PdfDocument.Page p = doc.startPage(pi);
                drawPage(p.getCanvas(), bmp);
                doc.finishPage(p);
            }
            doc.writeTo(bos);
        } finally {
            doc.close();
        }
        return bos.toByteArray();
    }

    /**
     * 逐张从 Uri 解码 → 画一页 → 立刻回收。
     * 20 张图也不会同时占着内存，避免 OutOfMemory。
     */
    public static byte[] buildFromUris(Context c, List<String> uris, int maxSide) throws Exception {
        PdfDocument doc = new PdfDocument();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            int page = 0;
            for (String s : uris) {
                Bitmap bmp = decode(c, Uri.parse(s), maxSide);
                if (bmp == null) continue;
                PdfDocument.PageInfo pi = new PdfDocument.PageInfo.Builder(PW, PH, ++page).create();
                PdfDocument.Page p = doc.startPage(pi);
                drawPage(p.getCanvas(), bmp);
                doc.finishPage(p);
                bmp.recycle();
            }
            if (page == 0) throw new IllegalStateException("一张图都没读出来");
            doc.writeTo(bos);
        } finally {
            doc.close();
        }
        return bos.toByteArray();
    }

    private static void drawPage(Canvas cv, Bitmap bmp) {
        cv.drawColor(Color.WHITE);
        float margin = 12f;
        RectF box = new RectF(margin, margin, PW - margin, PH - margin);
        float scale = Math.min(box.width() / bmp.getWidth(), box.height() / bmp.getHeight());
        float w = bmp.getWidth() * scale;
        float h = bmp.getHeight() * scale;
        float l = box.left + (box.width() - w) / 2f;
        float t = box.top + (box.height() - h) / 2f;

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setFilterBitmap(true);
        cv.drawBitmap(bmp, null, new Rect(Math.round(l), Math.round(t),
                Math.round(l + w), Math.round(t + h)), paint);
    }

    /** 按长边限制做采样解码，避免把 4000 万像素的原图整个读进来 */
    static Bitmap decode(Context c, Uri uri, int maxSide) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, o);
            }
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / sample > maxSide) {
                sample *= 2;
            }
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = sample;
            d.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                return BitmapFactory.decodeStream(in, null, d);
            }
        } catch (Exception e) {
            return null;
        }
    }
}