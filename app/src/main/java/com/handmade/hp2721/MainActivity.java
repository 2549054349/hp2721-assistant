package com.handmade.hp2721;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_PICK_MULTI = 1003;
    private static final int REQ_PICK_DOC = 1002;
    private static final int REQ_SETUP = 1004;
    private static final int REQ_SETUP_DOC = 1005;
    private static final int REQ_PICK_FALLBACK = 1006;
    private static final int REQ_PERM = 2001;

    /** 上次用的打印机 IP 存在这里，退出不清，下次进来先拿它自检 */
    private static final String PREFS = "hp2721";
    private static final String KEY_LAST_IP = "last_ip";

    private SharedPreferences prefs;

    private EditText ipInput;
    private TextView statusText;
    private TextView scanInfo;
    private ImageView preview;
    private CheckBox colorBox;
    private CheckBox directBox;
    private Button saveBtn;
    private Button shareBtn;

    private PrinterClient client;
    private final IppClient ipp = new IppClient();
    /** 打印用：串行排队，保证出纸顺序 */
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    /** 查队列/取消用：和打印分开，打印几十张时界面上的查询照样能用 */
    private final ExecutorService netPool = Executors.newSingleThreadExecutor();

    private volatile IppClient.Info printerInfo;
    private byte[] lastScan;
    private Uri lastSaved;

    /** 直连打印参数，由对话框写入 */
    private int jobCopies = 1;
    private boolean jobColor = true;

    /** 文档打印的暂存：设置页返回后再真正提交 */
    private byte[] pendingPdf;
    private String pendingDocName;
    private IppClient.Info pendingInfo;

    /** 任务名 → 本地预览图，供「查队列」里看图用 */
    private static final java.util.Map<String, Bitmap> JOB_THUMBS =
            new java.util.LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Bitmap> e) {
                    return size() > 16;
                }
            };

    private void rememberJob(String jobName, Bitmap bmp) {
        try {
            // 一定要另存一份缩放副本：原图打完就 recycle 了，直接引用会变成废图
            int max = 384;
            int longest = Math.max(bmp.getWidth(), bmp.getHeight());
            float k = longest > max ? max / (float) longest : 1f;
            Bitmap small = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(bmp.getWidth() * k)),
                    Math.max(1, Math.round(bmp.getHeight() * k)), true);
            if (small == bmp) {
                small = bmp.copy(Bitmap.Config.ARGB_8888, false);
            }
            synchronized (JOB_THUMBS) {
                JOB_THUMBS.put(jobName, small);
            }
        } catch (Exception ignored) {
        }
    }

    private static int thumbCount() {
        synchronized (JOB_THUMBS) {
            return JOB_THUMBS.size();
        }
    }

    private static Bitmap thumbOf(String name) {
        synchronized (JOB_THUMBS) {
            return JOB_THUMBS.get(name);
        }
    }

    /** 遍历用：拷一份快照出来，避免边打边看时并发修改 */
    private static java.util.List<java.util.Map.Entry<String, Bitmap>> thumbSnapshot() {
        synchronized (JOB_THUMBS) {
            return new java.util.ArrayList<>(JOB_THUMBS.entrySet());
        }
    }

    private interface InfoCb {
        void onInfo(IppClient.Info info);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        client = new PrinterClient(this);
        ipInput = findViewById(R.id.ip);
        statusText = findViewById(R.id.status);
        scanInfo = findViewById(R.id.scan_info);
        preview = findViewById(R.id.preview);
        colorBox = findViewById(R.id.color_mode);
        directBox = findViewById(R.id.direct_box);
        saveBtn = findViewById(R.id.btn_save);
        shareBtn = findViewById(R.id.btn_share);

        findViewById(R.id.btn_connect).setOnClickListener(v -> connect());
        findViewById(R.id.btn_discover).setOnClickListener(v -> discover());
        findViewById(R.id.btn_jobs).setOnClickListener(v -> checkQueue());
        findViewById(R.id.btn_print).setOnClickListener(v -> pickImage());
        findViewById(R.id.btn_printdoc).setOnClickListener(v -> pickDocument());
        findViewById(R.id.btn_scan300).setOnClickListener(v -> scan(300));
        saveBtn.setOnClickListener(v -> saveScan());
        shareBtn.setOnClickListener(v -> shareScan());

        saveBtn.setEnabled(false);
        shareBtn.setEnabled(false);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String lastIp = prefs.getString(KEY_LAST_IP, "");
        if (lastIp != null && !lastIp.trim().isEmpty()) {
            ipInput.setText(lastIp.trim());   // 退出时没删，先原样填回来
        }
        // 进来就自检：上次的 IP 还能用就直接用，不通再去自动搜索
        ipInput.post(this::checkLastIp);
    }

    /** 启动自检：上次的 IP 先快速探一下，能用就不搜；不能用/没记录就自动发现 */
    private void checkLastIp() {
        final String saved = ip();
        if (saved == null) {
            statusText.setText("还没有记录打印机，正在同一 Wi-Fi 下自动搜索…");
            statusText.setTextColor(0xFF94A3B8);
            discover();
            return;
        }
        statusText.setText("正在检查上次的打印机 " + saved + " …");
        statusText.setTextColor(0xFF94A3B8);
        pool.execute(() -> {
            IppClient.Info info = null;
            try {
                info = ipp.quickProbe(saved);
            } catch (Exception ignored) {
                // 不通就走下面的自动搜索
            }
            final IppClient.Info fi = info;
            runOnUiThread(() -> {
                if (fi != null) {
                    printerInfo = fi;
                    statusText.setText("已连上上次的打印机 · " + fi.describe());
                    statusText.setTextColor(0xFF34D399);
                } else {
                    statusText.setText("上次的 IP " + saved + " 不通，正在自动搜索…");
                    statusText.setTextColor(0xFFF87171);
                    discover();
                }
            });
        });
    }

    private void saveLastIp(String s) {
        if (s == null || s.trim().isEmpty()) return;
        prefs.edit().putString(KEY_LAST_IP, s.trim()).apply();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveLastIp(ip());   // 退出/切后台时记住当前 IP，下次进来直接沿用
    }

    private String ip() {
        String s = ipInput.getText().toString().trim();
        return s.isEmpty() ? null : s;
    }

    // ---------------- 连接与探测 ----------------

    private void connect() {
        final String ip = ip();
        if (ip == null) {
            toast("先填打印机 IP，或点自动发现");
            return;
        }
        statusText.setText("连接中…");
        statusText.setTextColor(0xFF94A3B8);
        pool.execute(() -> {
            try {
                final IppClient.Info info = ipp.probe(ip);
                printerInfo = info;
                saveLastIp(ip);          // 连通了就记住，下次进来直接拿它自检
                runOnUiThread(() -> {
                    statusText.setText("已直连 · " + info.describe());
                    statusText.setTextColor(0xFF34D399);
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    statusText.setText("IPP 直连不通：" + e.getMessage()
                            + "\n可取消勾选改用系统打印，先确认打印机已连上 Wi-Fi。");
                    statusText.setTextColor(0xFFF87171);
                });
            }
        });
    }

    /**
     * 打印前确保拿到打印机能力：没连过就先自动探测一次。
     * 探测失败给 null，由调用方决定是否回退系统打印。
     */
    private void ensureInfo(final InfoCb cb) {
        if (printerInfo != null) {
            cb.onInfo(printerInfo);
            return;
        }
        final String ip = ip();
        if (ip == null) {
            toast("先填打印机 IP");
            cb.onInfo(null);
            return;
        }
        statusText.setText("正在探测打印机…");
        statusText.setTextColor(0xFF94A3B8);
        pool.execute(() -> {
            IppClient.Info info = null;
            String err = null;
            try {
                info = ipp.probe(ip);
                printerInfo = info;
            } catch (Exception e) {
                err = e.getMessage();
            }
            final IppClient.Info fi = info;
            final String fe = err;
            runOnUiThread(() -> {
                if (fi != null) {
                    statusText.setText("已直连 · " + fi.describe());
                    statusText.setTextColor(0xFF34D399);
                } else {
                    statusText.setText("IPP 直连不通：" + fe);
                    statusText.setTextColor(0xFFF87171);
                }
                cb.onInfo(fi);
            });
        });
    }

    private void checkQueue() {
        final String ip = ip();
        if (ip == null) {
            toast("先填打印机 IP");
            return;
        }
        statusText.setText("查询任务队列…");
        statusText.setTextColor(0xFF94A3B8);
        netPool.execute(() -> {
            try {
                IppClient.Info info = printerInfo;
                if (info == null) {
                    info = ipp.probe(ip);
                    printerInfo = info;
                }
                final String path = info.path;
                final List<IppClient.Job> jobs = ipp.listJobs(ip, path);
                runOnUiThread(() -> {
                    statusText.setText("队列已刷新");
                    statusText.setTextColor(0xFF34D399);
                    showQueue(jobs, path);
                });
            } catch (Exception e) {
                final String msg = "查询失败：" + e.getMessage();
                runOnUiThread(() -> {
                    statusText.setText(msg);
                    statusText.setTextColor(0xFFF87171);
                    showNotice("打印机队列", msg);
                });
            }
        });
    }

    private boolean uiGone() {
        return isFinishing() || isDestroyed();
    }

    private void showQueue(final List<IppClient.Job> jobs, final String path) {
        if (uiGone()) return;
        // 已完成/已取消的不再列出来，队列只留还有戏的
        List<IppClient.Job> alive = new ArrayList<>();
        for (IppClient.Job j : jobs) {
            if (j.state != 7 && j.state != 8 && j.state != 9) alive.add(j);
        }
        final List<IppClient.Job> list = alive;

        final Dialog d = new Dialog(this, R.style.QueueDialog);
        d.setContentView(R.layout.dialog_queue);

        TextView count = d.findViewById(R.id.qcount);
        TextView emptyView = d.findViewById(R.id.qempty);
        ScrollView scroll = d.findViewById(R.id.qscroll);
        LinearLayout items = d.findViewById(R.id.qitems);

        count.setText(list.isEmpty() ? "空" : list.size() + " 项");

        if (list.isEmpty()) {
            emptyView.setVisibility(View.VISIBLE);
            scroll.setVisibility(View.GONE);
        } else {
            emptyView.setVisibility(View.GONE);
            scroll.setVisibility(View.VISIBLE);
            for (IppClient.Job j : list) {
                items.addView(buildQueueRow(d, j, path, items));
            }
        }

        // ScrollView 的 maxHeight 布局属性其实不生效，这里手动限制列表高度
        if (!list.isEmpty()) {
            final ScrollView sc = scroll;
            items.post(() -> {
                int maxH = Math.round(330 * getResources().getDisplayMetrics().density);
                if (items.getHeight() > maxH) {
                    ViewGroup.LayoutParams lp = sc.getLayoutParams();
                    lp.height = maxH;
                    sc.setLayoutParams(lp);
                }
            });
        }

        d.findViewById(R.id.btn_close).setOnClickListener(v -> d.dismiss());
        d.findViewById(R.id.btn_refresh).setOnClickListener(v -> {
            d.dismiss();
            checkQueue();
        });

        // 本次已提交过的图（含已经打完的），单独留个入口，不然完成了就看不到了
        TextView history = d.findViewById(R.id.qhistory);
        if (thumbCount() > 0) {
            history.setText("本次已提交 " + thumbCount() + " 张图 · 点这里看");
            history.setVisibility(View.VISIBLE);
            history.setOnClickListener(v -> {
                d.dismiss();
                showGallery();
            });
        }

        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            int width = getResources().getDisplayMetrics().widthPixels
                    - Math.round(28 * getResources().getDisplayMetrics().density);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
    }

    /** 队列里的一行：缩略图 + 名字 + 彩色状态 + 取消 */
    private View buildQueueRow(final Dialog d, final IppClient.Job j,
                               final String path, ViewGroup parent) {
        View row = getLayoutInflater().inflate(R.layout.item_queue, parent, false);
        ImageView thumb = row.findViewById(R.id.qthumb);
        TextView name = row.findViewById(R.id.qname);
        TextView state = row.findViewById(R.id.qstate);
        TextView cancel = row.findViewById(R.id.qcancel);

        name.setText(j.name.isEmpty() ? ("任务 #" + j.id) : j.name);
        state.setText(j.stateText());
        state.setTextColor(stateColor(j.state));

        Bitmap b = thumbOf(j.name);
        if (b != null) {
            thumb.setImageBitmap(b);
            // 只点小图看大图，行本身不响应，免得误触
            thumb.setOnClickListener(v -> previewImage(b, j.name));
        }

        if (j.state == 3 || j.state == 4 || j.state == 6) {
            cancel.setVisibility(View.VISIBLE);
            cancel.setOnClickListener(v -> {
                d.dismiss();
                doCancel(j, path);
            });
        }
        return row;
    }

    private int stateColor(int state) {
        switch (state) {
            case 5: return 0xFF22D3EE;   // 正在打印 青
            case 3: return 0xFFFBBF24;   // 等待中 黄
            case 4: return 0xFFFB923C;   // 挂起 橙
            case 6: return 0xFFFB923C;   // 暂停 橙
            default: return 0xFF94A3B8;
        }
    }

    /** 点行看大图 */
    private void previewImage(Bitmap b, String title) {
        if (b == null || b.isRecycled() || uiGone()) return;
        final Dialog d = new Dialog(this, R.style.QueueDialog);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundResource(R.drawable.sheet_bg);
        int pad = Math.round(14 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int boxW = screenW - Math.round(76 * getResources().getDisplayMetrics().density);
        int boxH = Math.round(b.getHeight() * (float) boxW / Math.max(1, b.getWidth()));
        int maxH = Math.round(screenH * 0.62f);
        if (boxH > maxH) boxH = maxH;   // 竖长图不撑出屏幕，FIT_CENTER 会在框内留边

        ImageView iv = new ImageView(this);
        iv.setLayoutParams(new LinearLayout.LayoutParams(boxW, boxH));
        iv.setImageBitmap(b);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(iv);

        TextView t = new TextView(this);
        t.setText(title.isEmpty() ? "任务图片" : title);
        t.setTextSize(12);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Math.round(8 * getResources().getDisplayMetrics().density), 0, 0);
        t.setTextColor(0xFF94A3B8);
        box.addView(t);

        d.setContentView(box);
        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            int width = getResources().getDisplayMetrics().widthPixels
                    - Math.round(48 * getResources().getDisplayMetrics().density);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        iv.setOnClickListener(v -> d.dismiss());
    }

    /** 本次已提交过的全部图片（含已经打完的），三列网格，点一张看大图 */
    private void showGallery() {
        if (uiGone()) return;
        final java.util.List<java.util.Map.Entry<String, Bitmap>> snapshot = thumbSnapshot();
        if (snapshot.isEmpty()) return;
        final Dialog d = new Dialog(this, R.style.QueueDialog);
        int pad = Math.round(18 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.sheet_bg);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("本次已提交的图片");
        title.setTextColor(0xFFE2E8F0);
        title.setTextSize(17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("共 " + snapshot.size() + " 张，点一张看大图");
        sub.setTextColor(0xFF8FA3BF);
        sub.setTextSize(12);
        sub.setPadding(0, Math.round(6 * getResources().getDisplayMetrics().density), 0,
                Math.round(10 * getResources().getDisplayMetrics().density));
        root.addView(sub);

        ScrollView sv = new ScrollView(this);
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(380 * getResources().getDisplayMetrics().density));
        sv.setLayoutParams(svlp);
        sv.setVerticalScrollBarEnabled(false);

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        sv.addView(grid);

        int cols = 3;
        int cell = Math.round(88 * getResources().getDisplayMetrics().density);
        int gap = Math.round(8 * getResources().getDisplayMetrics().density);
        LinearLayout rowBox = null;
        int i = 0;
        for (java.util.Map.Entry<String, Bitmap> e : snapshot) {
            if (i % cols == 0) {
                rowBox = new LinearLayout(this);
                rowBox.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = gap;
                grid.addView(rowBox, rlp);
            }
            ImageView iv = new ImageView(this);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(cell, cell);
            ilp.rightMargin = gap;
            iv.setLayoutParams(ilp);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundResource(R.drawable.thumb_bg);
            iv.setImageBitmap(e.getValue());
            final Bitmap bm = e.getValue();
            final String nm = e.getKey();
            iv.setOnClickListener(v -> {
                d.dismiss();
                previewImage(bm, nm);
            });
            rowBox.addView(iv);
            i++;
        }
        root.addView(sv);
        d.setContentView(root);
        d.show();

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            int width = getResources().getDisplayMetrics().widthPixels
                    - Math.round(44 * getResources().getDisplayMetrics().density);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void doCancel(final IppClient.Job j, final String path) {
        final String ip = ip();
        if (ip == null) {
            toast("先填打印机 IP");
            return;
        }
        netPool.execute(() -> {
            try {
                final String r = ipp.cancelJob(ip, path, j.id);
                runOnUiThread(() -> {
                    toast(r);
                    checkQueue();
                });
            } catch (final Exception e) {
                runOnUiThread(() -> toast("取消失败：" + e.getMessage()));
            }
        });
    }

    private void discover() {
        statusText.setText("正在搜索同一 Wi-Fi 下的打印机…");
        statusText.setTextColor(0xFF94A3B8);
        client.discover(new PrinterClient.Callback<List<String>>() {
            @Override
            public void onResult(List<String> value) {
                String found = value.get(0);
                ipInput.setText(found);
                saveLastIp(found);          // 搜到就记住，下次进来直接自检这台
                statusText.setText("发现 " + value.size() + " 台设备，已填入 " + found);
                statusText.setTextColor(0xFF34D399);
                connect();
            }

            @Override
            public void onError(String message) {
                String cur = ip();
                statusText.setText(cur == null ? message
                        : message + "\n输入框里还留着上次的 " + cur + "，可以点「连接」再试一次");
                statusText.setTextColor(0xFFF87171);
            }
        });
    }

    // ---------------- 选图 / 选文档 ----------------

    private void pickImage() {
        if (!hasImagePermission()) {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES}, REQ_PERM);
            } else {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERM);
            }
            return;
        }
        startActivityForResult(new Intent(this, ImagePickerActivity.class), REQ_PICK_MULTI);
    }

    private boolean hasImagePermission() {
        String p = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            pickImage();
        } else {
            toast("没有读图权限，改用系统文件选择器");
            pickImagesFallback();
        }
    }

    /** 没给相册权限时的退路：系统文件选择器不需要任何权限，选完照样能打印 */
    private void pickImagesFallback() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_PICK_FALLBACK);
    }

    private void pickDocument() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "text/plain", "text/*"});
        startActivityForResult(Intent.createChooser(i, "选择要打印的文档"), REQ_PICK_DOC);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQ_PICK_MULTI) {
            ArrayList<String> uris = data.getStringArrayListExtra("uris");
            if (uris == null || uris.isEmpty()) return;
            startActivityForResult(PrintSetupActivity.forImages(this, uris), REQ_SETUP);
            return;
        }

        if (requestCode == REQ_PICK_FALLBACK) {
            ArrayList<String> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int k = 0; k < data.getClipData().getItemCount(); k++) {
                    Uri u = data.getClipData().getItemAt(k).getUri();
                    if (u != null) uris.add(u.toString());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData().toString());
            }
            if (uris.isEmpty()) return;
            startActivityForResult(PrintSetupActivity.forImages(this, uris), REQ_SETUP);
            return;
        }

        if (requestCode == REQ_SETUP) {
            ArrayList<String> keep = data.getStringArrayListExtra("uris");
            jobCopies = data.getIntExtra("copies", 1);
            jobColor = data.getBooleanExtra("color", true);
            if (keep == null || keep.isEmpty()) return;
            printImagesFromUris(keep);
            return;
        }

        if (requestCode == REQ_SETUP_DOC) {
            jobCopies = data.getIntExtra("copies", 1);
            jobColor = data.getBooleanExtra("color", true);
            printPendingDoc();
            return;
        }

        Uri uri = data.getData();
        if (uri == null) return;
        if (requestCode == REQ_PICK_DOC) {
            startDocPrint(uri);
        }
    }

    /** 多选回来的 uri：不再一次性全解码，按张来，避免 20 张大图把内存撑爆 */
    private void printImagesFromUris(final ArrayList<String> uris) {
        statusText.setText("准备打印 " + uris.size() + " 张…");
        statusText.setTextColor(0xFF94A3B8);

        if (!directBox.isChecked()) {
            systemPrintImagesFromUris(uris);
            return;
        }
        ensureInfo(info -> {
            if (info == null) {
                toast("直连不通，已改用系统打印");
                systemPrintImagesFromUris(uris);
                return;
            }
            if (!info.supports("image/jpeg") && !info.supports("application/pdf")) {
                toast("打印机不接受 JPEG/PDF 直连，改走系统打印");
                systemPrintImagesFromUris(uris);
                return;
            }
            sendImagesFromUris(uris, info);
        });
    }

    private void systemPrintImagesFromUris(final ArrayList<String> uris) {
        pool.execute(() -> {
            try {
                byte[] pdf = MultiImagePdf.buildFromUris(this, uris, 2000);
                runOnUiThread(() -> toSystemPrint("HP2721-图片", new PdfPrintAdapter(pdf, "images.pdf")));
            } catch (final Exception e) {
                runOnUiThread(() -> toast("生成打印文件失败：" + e.getMessage()));
            }
        });
    }

    private void sendImagesFromUris(final ArrayList<String> uris, final IppClient.Info info) {
        final String ip = ip();
        final int times = Math.max(1, jobCopies);
        statusText.setText("直连打印 " + uris.size() + " 张 × " + times + " 份（"
                + (jobColor ? "彩色" : "黑白") + "）…");
        statusText.setTextColor(0xFF94A3B8);
        pool.execute(() -> {
            try {
                IppClient.Options opt = new IppClient.Options();
                opt.copies = 1;          // 份数由我们这边循环，不交给打印机解释
                opt.color = jobColor;
                final boolean canPdf = info.supports("application/pdf");
                final int total = uris.size() * times;
                int done = 0;

                // 每张图片单独一个任务，队列里能看到多行，也能逐个取消
                for (int t = 0; t < times; t++) {
                    final int copy = t + 1;
                    for (int i = 0; i < uris.size(); i++) {
                        final int page = i + 1;
                        final int idx = done + 1;
                        runOnUiThread(() -> statusText.setText(
                                "正在发送 第 " + idx + "/" + total + " 个任务（第 " + page + " 张 · 第 " + copy + " 份）…"));

                        final String name = "img" + page + "-c" + copy;
                        Bitmap bmp = MultiImagePdf.decode(this, Uri.parse(uris.get(i)), 1600);
                        if (bmp == null) {
                            throw new IllegalStateException("第 " + page + " 张图片读不出来（可能没给相册权限）");
                        }
                        try {
                            rememberJob(name, bmp);
                            byte[] payload;
                            String fmt;
                            if (canPdf) {
                                payload = MultiImagePdf.build(java.util.Collections.singletonList(bmp));
                                fmt = "application/pdf";
                            } else {
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                bmp.compress(Bitmap.CompressFormat.JPEG, 92, bos);
                                payload = bos.toByteArray();
                                fmt = "image/jpeg";
                            }
                            ipp.print(ip, info.path, payload, fmt, name, opt);
                        } finally {
                            bmp.recycle();   // 这张用完立刻放掉
                        }
                        done++;
                    }
                }

                final String r = uris.size() + " 张 × " + times + " 份 = " + total + " 个任务已提交";
                runOnUiThread(() -> {
                    statusText.setText("已直连发送 · " + r);
                    statusText.setTextColor(0xFF34D399);
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    statusText.setText("直连打印中断：" + e.getMessage());
                    statusText.setTextColor(0xFFF87171);
                });
            }
        });
    }

    // ---------------- 打印文档 ----------------

    private void startDocPrint(final Uri uri) {
        statusText.setText("正在读取文档…");
        statusText.setTextColor(0xFF94A3B8);
        // 读文件、转 PDF 都放后台，大文件不至于把界面卡死
        pool.execute(() -> {
            try {
                String name = displayName(uri);
                String lower = name.toLowerCase(Locale.ROOT);
                String mime = getContentResolver().getType(uri);
                byte[] raw = readAll(uri);

                byte[] pdf;
                if ("application/pdf".equals(mime) || lower.endsWith(".pdf")) {
                    pdf = raw;
                    if (lower.endsWith(".pdf")) name = name.substring(0, name.length() - 4);
                } else if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log")
                        || lower.endsWith(".csv") || lower.endsWith(".json")
                        || "text/plain".equals(mime)) {
                    pdf = TextPdf.build(TextPdf.decode(raw));
                } else {
                    final String shown = mime == null ? lower : mime;
                    runOnUiThread(() -> toast("这个格式（" + shown + "）在手机上解析不了，用 WPS 打开后打印"));
                    return;
                }

                final String jobName = name;
                final byte[] out = pdf;
                runOnUiThread(() -> afterDocLoaded(jobName, out));
            } catch (final Exception e) {
                runOnUiThread(() -> toast("读取文档失败：" + e.getMessage()));
            }
        });
    }

    private void afterDocLoaded(String jobName, byte[] pdf) {
        if (uiGone()) return;
        pendingPdf = pdf;
        pendingDocName = jobName;
        pendingInfo = null;

        if (!directBox.isChecked()) {
            startActivityForResult(PrintSetupActivity.forDoc(this, jobName), REQ_SETUP_DOC);
            return;
        }
        ensureInfo(info -> {
            if (info == null) {
                toast("直连不通，将改用系统打印");
            } else if (!info.supports("application/pdf") && !info.supports("image/jpeg")) {
                toast("打印机只认 URF/PCLm 这类栅格格式，将改用系统打印");
            } else {
                pendingInfo = info;
            }
            startActivityForResult(PrintSetupActivity.forDoc(this, jobName), REQ_SETUP_DOC);
        });
    }

    /** 设置页回来后真正开工：直连或系统打印 */
    private void printPendingDoc() {
        if (uiGone()) return;
        if (pendingPdf == null) {
            toast("文档内容已丢失（切后台被系统回收了），请重新选一次文件");
            return;
        }
        if (pendingInfo == null) {
            toSystemPrint(pendingDocName, new PdfPrintAdapter(pendingPdf, pendingDocName + ".pdf"));
        } else {
            sendDoc(pendingDocName, pendingPdf, pendingInfo);
        }
    }

    private void sendDoc(final String jobName, final byte[] pdf, final IppClient.Info info) {
        final boolean canPdf = info.supports("application/pdf");
        final String ip = ip();
        final int times = Math.max(1, jobCopies);
        statusText.setText("直连发送文档 × " + times + " 份（" + (jobColor ? "彩色" : "黑白") + "）…");
        statusText.setTextColor(0xFF94A3B8);
        pool.execute(() -> {
            try {
                IppClient.Options opt = new IppClient.Options();
                opt.copies = 1;          // 份数由这边循环，避免打印机忽略 copies
                opt.color = jobColor;
                String result = "已提交";
                List<byte[]> pages = canPdf ? null : PdfRender.toJpegs(this, pdf, 200);

                for (int t = 0; t < times; t++) {
                    final int cur = t + 1;
                    runOnUiThread(() -> statusText.setText("正在发送第 " + cur + "/" + times + " 份…"));
                    if (canPdf) {
                        result = ipp.print(ip, info.path, pdf, "application/pdf",
                                jobName + "-c" + cur, opt);
                    } else {
                        for (int i = 0; i < pages.size(); i++) {
                            ipp.print(ip, info.path, pages.get(i), "image/jpeg",
                                    jobName + "-p" + (i + 1) + "-c" + cur, opt);
                        }
                        result = pages.size() + " 页";
                    }
                }
                final String r = times + " 份，最后一份 " + result;
                final boolean cut = !canPdf && PdfRender.lastTotalPages > pages.size();
                final String tip = cut
                        ? "\n注意：文档共 " + PdfRender.lastTotalPages + " 页，这台机器一次最多送 "
                          + pages.size() + " 页，剩下的请分段打印"
                        : "";
                runOnUiThread(() -> {
                    statusText.setText("文档已直连发送 · " + r + tip);
                    statusText.setTextColor(cut ? 0xFFFBBF24 : 0xFF34D399);
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    statusText.setText("直连发送失败：" + e.getMessage());
                    statusText.setTextColor(0xFFF87171);
                });
            }
        });
    }

    private void toSystemPrint(String title, android.print.PrintDocumentAdapter adapter) {
        PrintManager pm = (PrintManager) getSystemService(PRINT_SERVICE);
        if (pm == null) {
            toast("系统没有打印服务");
            return;
        }
        PrintAttributes attrs = new PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                .setColorMode(jobColor ? PrintAttributes.COLOR_MODE_COLOR : PrintAttributes.COLOR_MODE_MONOCHROME)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setResolution(new PrintAttributes.Resolution("300", "300dpi", 300, 300))
                .build();
        pm.print(title, adapter, attrs);
    }

    // ---------------- 扫描 ----------------

    private volatile boolean scanning;

    private void scan(final int dpi) {
        final String ip = ip();
        if (ip == null) {
            toast("先连接打印机");
            return;
        }
        if (scanning) {
            toast("上一次扫描还没结束，等扫描头走完");
            return;
        }
        scanning = true;
        scanInfo.setText("正在扫描 " + dpi + " dpi，请等扫描头走完…");
        scanInfo.setTextColor(0xFF94A3B8);
        saveBtn.setEnabled(false);
        shareBtn.setEnabled(false);

        client.scan(ip, dpi, colorBox.isChecked(), new PrinterClient.Callback<byte[]>() {
            @Override
            public void onResult(byte[] value) {
                scanning = false;
                lastScan = value;
                lastSaved = null;
                Bitmap bmp = decodePreview(value);
                if (bmp == null) {
                    scanInfo.setText("扫回来了数据，但不是能识别的 JPEG");
                    scanInfo.setTextColor(0xFFF87171);
                    return;
                }
                preview.setImageBitmap(bmp);
                preview.setVisibility(View.VISIBLE);
                scanInfo.setText("扫描完成 · " + bmp.getWidth() + " × " + bmp.getHeight()
                        + " px · " + (value.length / 1024) + " KB");
                scanInfo.setTextColor(0xFF34D399);
                saveBtn.setEnabled(true);
                shareBtn.setEnabled(true);
            }

            @Override
            public void onError(String message) {
                scanning = false;
                scanInfo.setText(message);
                scanInfo.setTextColor(0xFFF87171);
                // 上一次的扫描结果还在手上：失败后不能把「保存/分享」一起锁死，
                // 否则用户扫失败一次就再也存不了上一张
                boolean hasOld = lastScan != null;
                saveBtn.setEnabled(hasOld);
                shareBtn.setEnabled(hasOld);
            }
        });
    }

    private Bitmap decodePreview(byte[] jpeg) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > 2000) {
            sample *= 2;
        }
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, d);
    }

    private Bitmap decodeImage(Uri uri, int maxSide) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, o);
        }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > maxSide) {
            sample *= 2;
        }
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(in, null, d);
        }
    }

    // ---------------- 保存 / 分享 ----------------

    private Uri saveToGallery(byte[] jpeg) throws Exception {
        String name = "SCAN_" + System.currentTimeMillis() + ".jpg";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HP2721");
        }
        Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IllegalStateException("没法创建相册文件");
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            os.write(jpeg);
        }
        lastSaved = uri;
        return uri;
    }

    private void saveScan() {
        final byte[] data = lastScan;
        if (data == null) return;
        toast("正在保存…");
        pool.execute(() -> {
            try {
                saveToGallery(data);
                runOnUiThread(() -> toast("已保存到相册 Pictures/HP2721"));
            } catch (final Exception e) {
                runOnUiThread(() -> toast("保存失败：" + e.getMessage()));
            }
        });
    }

    private void shareScan() {
        final byte[] data = lastScan;
        if (data == null) return;
        // 写相册是磁盘 IO，扫描件通常几 MB，不能放在界面线程里做
        final Uri known = lastSaved;
        toast("正在准备分享…");
        pool.execute(() -> {
            try {
                final Uri uri = known != null ? known : saveToGallery(data);
                runOnUiThread(() -> {
                    try {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("image/jpeg");
                        send.putExtra(Intent.EXTRA_STREAM, uri);
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(send, "分享扫描件"));
                    } catch (Exception e) {
                        toast("分享失败：" + e.getMessage());
                    }
                });
            } catch (final Exception e) {
                runOnUiThread(() -> toast("分享失败：" + e.getMessage()));
            }
        });
    }

    // ---------------- 工具 ----------------

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String s = c.getString(idx);
                    if (s != null && !s.isEmpty()) return s;
                }
            }
        } catch (Exception ignored) {
        }
        String p = uri.getLastPathSegment();
        return p == null ? "document" : p;
    }

    private byte[] readAll(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("打不开这个文件");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdownNow();
        netPool.shutdownNow();
        // 网络线程池不关的话，旋转屏/重建后会一直留着旧界面
        if (client != null) client.shutdown();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    /** 自绘提示框：和队列面板同一套深色样式，不用系统那套白底 AlertDialog */
    private void showNotice(String title, String msg) {
        if (uiGone()) return;
        float density = getResources().getDisplayMetrics().density;
        final Dialog d = new Dialog(this, R.style.QueueDialog);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundResource(R.drawable.sheet_bg);
        box.setPadding(Math.round(20 * density), Math.round(20 * density),
                Math.round(20 * density), Math.round(14 * density));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE2E8F0);
        t.setTextSize(16);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        box.addView(t);

        TextView m = new TextView(this);
        m.setText(msg);
        m.setTextColor(0xFF9FB0C8);
        m.setTextSize(13);
        int gap = Math.round(8 * density);
        m.setPadding(0, gap, 0, Math.round(16 * density));
        box.addView(m);

        TextView ok = new TextView(this);
        ok.setText("知道了");
        ok.setTextColor(0xFF0B1220);
        ok.setTextSize(14);
        ok.setGravity(Gravity.CENTER);
        ok.setPadding(0, Math.round(11 * density), 0, Math.round(11 * density));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF22D3EE);
        bg.setCornerRadius(14 * density);
        ok.setBackground(bg);
        ok.setOnClickListener(v -> d.dismiss());
        box.addView(ok, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        d.setContentView(box);
        d.show();
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            int width = getResources().getDisplayMetrics().widthPixels - Math.round(64 * density);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
    }
}