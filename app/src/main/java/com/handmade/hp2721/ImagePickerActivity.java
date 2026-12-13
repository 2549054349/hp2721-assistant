package com.handmade.hp2721;

import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 自己做的图片选择页：手机里所有图片铺成九宫格，点一下右上角出现勾，
 * 再点一下勾消失。底部一条预览，选几张显示几个小图。
 */
public class ImagePickerActivity extends Activity {

    private static final int MAX_PICK = 20;

    private static class Photo {
        long id;
        Uri uri;
        boolean picked;
    }

    private final List<Photo> photos = new ArrayList<>();
    private final Set<Long> picked = new LinkedHashSet<>();
    /** 按字节数算：60 张 300px 的位图要 21MB，这里压到 12MB，6G 内存的机器也不至于吃紧 */
    private final LruCache<Long, Bitmap> cache = new LruCache<Long, Bitmap>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(Long key, Bitmap value) {
            return Math.max(1, value.getByteCount());
        }
    };

    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    private GridView grid;
    private TextView countText;
    private LinearLayout strip;
    private Button doneBtn;
    private PhotoAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_picker);

        grid = findViewById(R.id.grid);
        countText = findViewById(R.id.count);
        strip = findViewById(R.id.strip);
        doneBtn = findViewById(R.id.btn_done);

        adapter = new PhotoAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> toggle(position));

        findViewById(R.id.btn_cancel).setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        doneBtn.setOnClickListener(v -> finishWithResult());
        doneBtn.setEnabled(false);

        loadPhotos();
    }

    // ---------------- 读取相册 ----------------

    private void loadPhotos() {
        pool.execute(() -> {
            List<Photo> list = new ArrayList<>();
            String[] proj = {
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DATE_ADDED
            };
            try (Cursor c = getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    proj, null, null,
                    MediaStore.Images.Media.DATE_ADDED + " DESC")) {
                if (c != null) {
                    int idIdx = c.getColumnIndex(MediaStore.Images.Media._ID);
                    while (c.moveToNext() && list.size() < 3000) {
                        Photo p = new Photo();
                        p.id = c.getLong(idIdx);
                        p.uri = ContentUris.withAppendedId(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, p.id);
                        list.add(p);
                    }
                }
            } catch (Exception ignored) {
            }
            final List<Photo> result = list;
            runOnUiThread(() -> {
                photos.clear();
                photos.addAll(result);
                adapter.notifyDataSetChanged();
                if (photos.isEmpty()) {
                    countText.setText("相册里没有图片，或没给读图权限");
                }
            });
        });
    }

    private Bitmap thumbnail(Photo p) {
        Bitmap b = cache.get(p.id);
        if (b != null) return b;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                b = getContentResolver().loadThumbnail(p.uri, new Size(300, 300), null);
            } else {
                b = MediaStore.Images.Thumbnails.getThumbnail(getContentResolver(), p.id,
                        MediaStore.Images.Thumbnails.MINI_KIND, null);
            }
        } catch (Exception ignored) {
        }
        if (b == null) {
            try (InputStream in = getContentResolver().openInputStream(p.uri)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 8;
                b = BitmapFactory.decodeStream(in, null, o);
            } catch (Exception ignored) {
            }
        }
        if (b != null) cache.put(p.id, b);
        return b;
    }

    // ---------------- 选择 ----------------

    private void toggle(int position) {
        Photo p = photos.get(position);
        if (p.picked) {
            p.picked = false;
            picked.remove(p.id);
        } else {
            if (picked.size() >= MAX_PICK) {
                countText.setText("最多选 " + MAX_PICK + " 张");
                return;
            }
            p.picked = true;
            picked.add(p.id);
        }
        adapter.notifyDataSetChanged();
        refreshBottom();
    }

    private void refreshBottom() {
        countText.setText("已选 " + picked.size() + " 张");
        doneBtn.setText("打印（" + picked.size() + "）");
        doneBtn.setEnabled(!picked.isEmpty());

        strip.removeAllViews();
        for (Photo p : photos) {
            if (!p.picked) continue;
            final Photo fp = p;
            ImageView iv = new ImageView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(56));
            lp.setMargins(0, 0, dp(6), 0);
            iv.setLayoutParams(lp);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundResource(R.drawable.card_bg);
            Bitmap b = cache.get(p.id);
            if (b != null) iv.setImageBitmap(b);
            iv.setOnClickListener(v -> {
                fp.picked = false;
                picked.remove(fp.id);
                adapter.notifyDataSetChanged();
                refreshBottom();
            });
            strip.addView(iv);
        }
    }

    private void finishWithResult() {
        ArrayList<String> uris = new ArrayList<>();
        for (Photo p : photos) {
            if (p.picked) uris.add(p.uri.toString());
        }
        Intent data = new Intent();
        data.putStringArrayListExtra("uris", uris);
        setResult(RESULT_OK, data);
        finish();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdownNow();
        cache.evictAll();
    }

    // ---------------- 网格 ----------------

    private class PhotoAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return photos.size();
        }

        @Override
        public Object getItem(int position) {
            return photos.get(position);
        }

        @Override
        public long getItemId(int position) {
            return photos.get(position).id;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_photo, parent, false);
            }
            final Photo p = photos.get(position);
            ImageView thumb = v.findViewById(R.id.thumb);
            TextView mark = v.findViewById(R.id.mark);

            if (p.picked) {
                mark.setBackgroundResource(R.drawable.check_on);
                mark.setText("✓");
            } else {
                mark.setBackgroundResource(R.drawable.check_off);
                mark.setText("");
            }

            Bitmap b = cache.get(p.id);
            if (b != null) {
                thumb.setImageBitmap(b);
            } else {
                thumb.setImageDrawable(null);
                thumb.setTag(p.id);
                final ImageView target = thumb;
                pool.execute(() -> {
                    final Bitmap t = thumbnail(p);
                    if (t == null) return;
                    runOnUiThread(() -> {
                        Object tag = target.getTag();
                        if (tag instanceof Long && (Long) tag == p.id) {
                            target.setImageBitmap(t);
                        }
                    });
                });
            }
            return v;
        }
    }
}