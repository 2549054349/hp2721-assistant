package com.handmade.hp2721;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.InputStream;

/**
 * 预览缩略图：只缩小、不裁剪，整页内容都保留。
 * 系统自带的 loadThumbnail(uri, Size(w,h)) 会按那个方框裁中间一块，
 * 竖版作业纸放进去就只剩上半页，预览看着"显示不全"，所以这里自己解码。
 */
public final class Thumbs {

    private Thumbs() {
    }

    /**
     * @param path    图片 uri 字符串
     * @param maxSide 长边大约缩到多少像素
     */
    public static Bitmap load(Context c, String path, int maxSide) {
        if (c == null || path == null || path.isEmpty()) return null;
        try {
            Uri uri = Uri.parse(path);
            int w, h;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeStream(in, null, o);
                w = o.outWidth;
                h = o.outHeight;
            }
            if (w <= 0 || h <= 0) return null;

            int longSide = Math.max(w, h);
            int sample = 1;
            while (longSide / (sample * 2) >= maxSide) sample *= 2;

            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = sample;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                return BitmapFactory.decodeStream(in, null, d);
            }
        } catch (Throwable t) {
            return null;
        }
    }
}