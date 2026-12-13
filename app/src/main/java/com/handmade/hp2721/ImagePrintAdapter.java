package com.handmade.hp2721;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.pdf.PdfDocument;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;

import java.io.FileOutputStream;

/**
 * 把一张图片排版成 PDF 再交给系统打印服务。
 * 系统那层会通过 IPP/Mopria/HP Print Service 把 PDF 送到 2721。
 */
public class ImagePrintAdapter extends PrintDocumentAdapter {

    private final Bitmap bitmap;
    private final String jobName;
    private PrintAttributes attributes;

    public ImagePrintAdapter(Context ctx, Bitmap bitmap, String jobName) {
        this.bitmap = bitmap;
        this.jobName = jobName;
    }

    @Override
    public void onLayout(PrintAttributes oldAttributes, PrintAttributes newAttributes,
                         CancellationSignal signal, LayoutResultCallback callback, Bundle extras) {
        attributes = newAttributes;
        if (signal.isCanceled()) {
            callback.onLayoutCancelled();
            return;
        }
        PrintDocumentInfo info = new PrintDocumentInfo.Builder(jobName + ".pdf")
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(1)
                .build();
        callback.onLayoutFinished(info, true);
    }

    @Override
    public void onWrite(PageRange[] pages, ParcelFileDescriptor destination,
                        CancellationSignal signal, WriteResultCallback callback) {
        PdfDocument doc = new PdfDocument();
        try {
            PrintAttributes.MediaSize size = attributes == null ? null : attributes.getMediaSize();
            int wPt = size != null ? size.getWidthMils() / 1000 * 72 : 595;   // A4 兜底
            int hPt = size != null ? size.getHeightMils() / 1000 * 72 : 842;

            PdfDocument.PageInfo pageInfo = new PdfDocument.PageInfo.Builder(wPt, hPt, 1).create();
            PdfDocument.Page page = doc.startPage(pageInfo);
            Canvas canvas = page.getCanvas();
            canvas.drawColor(Color.WHITE);

            float margin = 18f;
            RectF box = new RectF(margin, margin, wPt - margin, hPt - margin);
            Rect draw = fit(bitmap.getWidth(), bitmap.getHeight(), box);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setFilterBitmap(true);
            canvas.drawBitmap(bitmap, null, draw, paint);

            doc.finishPage(page);
            try (FileOutputStream out = new FileOutputStream(destination.getFileDescriptor())) {
                doc.writeTo(out);
            }
            callback.onWriteFinished(new PageRange[]{PageRange.ALL_PAGES});
        } catch (Exception e) {
            callback.onWriteFailed("生成打印文件失败：" + e.getMessage());
        } finally {
            doc.close();
        }
    }

    /** 等比缩放居中 */
    private Rect fit(int iw, int ih, RectF box) {
        float scale = Math.min(box.width() / iw, box.height() / ih);
        float w = iw * scale;
        float h = ih * scale;
        float left = box.left + (box.width() - w) / 2f;
        float top = box.top + (box.height() - h) / 2f;
        return new Rect(Math.round(left), Math.round(top), Math.round(left + w), Math.round(top + h));
    }
}