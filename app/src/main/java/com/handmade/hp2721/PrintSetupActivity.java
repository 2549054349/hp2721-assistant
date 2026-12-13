package com.handmade.hp2721;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.LruCache;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 全屏打印设置：上面是你要打印的那几张图的缩略图（右上角可点掉），
 * 下面是份数和彩色。张数越多格子越小，但最多 4 列，不会小到看不清。
 */
public class PrintSetupActivity extends Activity {

    public static Intent forImages(Context c, ArrayList<String> uris) {
        Intent i = new Intent(c, PrintSetupActivity.class);
        i.putStringArrayListExtra("uris", uris);
        return i;
    }

    public static Intent forDoc(Context c, String name) {
        Intent i = new Intent(c, PrintSetupActivity.class);
        i.putExtra("doc", true);
        i.putExtra("name", name);
        return i;
    }

    private final List<String> uris = new ArrayList<>();
    private boolean[] picked = new boolean[0];
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(40) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return 1;
        }
    };
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    private GridView grid;
    private TextView hint;
    private TextView docName;
    private EditText copies;
    private CheckBox color;
    private boolean isDoc;
    private int cols = 3;
    private int cellSize;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_print_setup);

        Intent in = getIntent();
        isDoc = in.getBooleanExtra("doc", false);
        hint = findViewById(R.id.hint);
        docName = findViewById(R.id.doc_name);
        grid = findViewById(R.id.grid);
        copies = findViewById(R.id.copies);
        color = findViewById(R.id.color);

        if (isDoc) {
            String name = in.getStringExtra("name");
            docName.setText(name == null ? "文档" : name);
            docName.setVisibility(View.VISIBLE);
            grid.setVisibility(View.GONE);
            hint.setText("按 A4 排版");
        } else {
            ArrayList<String> list = in.getStringArrayListExtra("uris");
            if (list != null) uris.addAll(list);
            picked = new boolean[uris.size()];
            for (int i = 0; i < picked.length; i++) picked[i] = true;

            int n = uris.size();
            cols = n <= 1 ? 1 : n <= 4 ? 2 : n <= 9 ? 3 : 4;
            grid.setNumColumns(cols);
            cellSize = calcCell(cols);
            grid.setAdapter(new SheetAdapter());
            grid.setOnItemClickListener((p, v, pos, id) -> toggle(pos));
            refreshHint();
        }

        findViewById(R.id.btn_go).setOnClickListener(v -> go());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdownNow();
    }

    private int calcCell(int columns) {
        int w = getResources().getDisplayMetrics().widthPixels;
        int spacing = Math.round(8 * getResources().getDisplayMetrics().density);
        return (w - spacing - spacing * (columns - 1)) / columns;
    }

    private void toggle(int pos) {
        picked[pos] = !picked[pos];
        ((BaseAdapter) grid.getAdapter()).notifyDataSetChanged();
        refreshHint();
    }

    private void refreshHint() {
        int n = 0;
        for (boolean b : picked) if (b) n++;
        hint.setText("已选 " + n + " 张");
        Button go = findViewById(R.id.btn_go);
        go.setText("打印 " + n + " 张");
        go.setEnabled(n > 0);
    }

    private void go() {
        int n = 0;
        ArrayList<String> keep = new ArrayList<>();
        for (int i = 0; i < picked.length; i++) {
            if (picked[i]) {
                keep.add(uris.get(i));
                n++;
            }
        }
        if (!isDoc && n == 0) {
            Toast.makeText(this, "至少留一张", Toast.LENGTH_SHORT).show();
            return;
        }
        int c = 1;
        try {
            c = Integer.parseInt(copies.getText().toString().trim());
        } catch (Exception ignored) {
        }
        c = Math.max(1, Math.min(c, 99));

        Intent data = new Intent();
        data.putStringArrayListExtra("uris", keep);
        data.putExtra("copies", c);
        data.putExtra("color", color.isChecked());
        setResult(RESULT_OK, data);
        finish();
    }

    private Bitmap thumb(String s) {
        Bitmap b = cache.get(s);
        if (b != null) return b;
        Uri uri = Uri.parse(s);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                b = getContentResolver().loadThumbnail(uri, new Size(400, 400), null);
            }
        } catch (Exception ignored) {
        }
        if (b == null) {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 6;
                b = BitmapFactory.decodeStream(in, null, o);
            } catch (Exception ignored) {
            }
        }
        if (b != null) cache.put(s, b);
        return b;
    }

    private class SheetAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return uris.size();
        }

        @Override
        public Object getItem(int position) {
            return uris.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_sheet, parent, false);
            }
            v.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellSize));

            final String s = uris.get(position);
            ImageView img = v.findViewById(R.id.thumb);
            TextView mark = v.findViewById(R.id.mark);
            TextView page = v.findViewById(R.id.page);

            page.setText("第 " + (position + 1) + " 页");

            if (picked[position]) {
                mark.setBackgroundResource(R.drawable.check_on);
                mark.setText("✓");
                img.setAlpha(1f);
            } else {
                mark.setBackgroundResource(R.drawable.check_off);
                mark.setText("");
                img.setAlpha(0.32f);
            }

            Bitmap b = cache.get(s);
            if (b != null) {
                img.setImageBitmap(b);
            } else {
                img.setImageDrawable(null);
                img.setTag(s);
                final ImageView target = img;
                pool.execute(() -> {
                    final Bitmap t = thumb(s);
                    if (t == null) return;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Object tag = target.getTag();
                        if (s.equals(tag)) target.setImageBitmap(t);
                    });
                });
            }
            return v;
        }
    }
}