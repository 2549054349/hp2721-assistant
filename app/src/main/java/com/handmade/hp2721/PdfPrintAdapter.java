package com.handmade.hp2721;

import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;

import java.io.FileOutputStream;

/**
 * 把一份完整的 PDF 原样交给系统打印服务。
 * 不重新栅格化，页面内容（含矢量、字体）保持原样，由 HP Print Service 自己出图。
 */
public class PdfPrintAdapter extends PrintDocumentAdapter {

    private final byte[] pdf;
    private final String jobName;

    public PdfPrintAdapter(byte[] pdf, String jobName) {
        this.pdf = pdf;
        this.jobName = jobName;
    }

    @Override
    public void onLayout(android.print.PrintAttributes oldA, android.print.PrintAttributes newA,
                         CancellationSignal signal, LayoutResultCallback callback, Bundle extras) {
        if (signal.isCanceled()) {
            callback.onLayoutCancelled();
            return;
        }
        PrintDocumentInfo info = new PrintDocumentInfo.Builder(jobName)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                .build();
        callback.onLayoutFinished(info, true);
    }

    @Override
    public void onWrite(PageRange[] pages, ParcelFileDescriptor destination,
                        CancellationSignal signal, WriteResultCallback callback) {
        try (FileOutputStream out = new FileOutputStream(destination.getFileDescriptor())) {
            out.write(pdf);
            out.flush();
            callback.onWriteFinished(new PageRange[]{PageRange.ALL_PAGES});
        } catch (Exception e) {
            callback.onWriteFailed("写出打印文件失败：" + e.getMessage());
        }
    }
}