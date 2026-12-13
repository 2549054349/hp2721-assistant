package com.handmade.hp2721;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 打印机不认 application/pdf 时的兜底：把 PDF 每页栅格成 JPEG，
 * 再一页一个 Print-Job 送过去（2721 这类低端机一般只认 image/jpeg 和 image/urf）。
 */
public final class PdfRender {

    /** 上一次渲染的总页数，用来告诉用户有没有被截断 */
    public static volatile int lastTotalPages;

    private PdfRender() {}

    public static List<byte[]> toJpegs(Context ctx, byte[] pdf, int dpi) throws Exception {
        File tmp = new File(ctx.getCacheDir(), "print_src.pdf");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(pdf);
        }

        List<byte[]> out = new ArrayList<>();
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer r = new PdfRenderer(pfd)) {
            lastTotalPages = r.getPageCount();
            int count = Math.min(lastTotalPages, 40);   // 上限，防止一次打一本小说
            for (int i = 0; i < count; i++) {
                Bitmap bmp = null;
                try (PdfRenderer.Page p = r.openPage(i)) {
                    int pw = p.getWidth();
                    int ph = p.getHeight();
                    float scale = dpi / 72f;
                    int w = Math.round(pw * scale);
                    int h = Math.round(ph * scale);
                    int max = 2600;
                    if (Math.max(w, h) > max) {
                        float k = max / (float) Math.max(w, h);
                        w = Math.round(w * k);
                        h = Math.round(h * k);
                    }
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    bmp.eraseColor(Color.WHITE);
                    Matrix m = new Matrix();
                    m.setScale(w / (float) pw, h / (float) ph);
                    p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);

                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, bos);
                    out.add(bos.toByteArray());
                } finally {
                    if (bmp != null) bmp.recycle();
                }
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
        return out;
    }
}