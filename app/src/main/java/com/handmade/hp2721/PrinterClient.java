package com.handmade.hp2721;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 直接跟打印机说话，不依赖 HP 的 SDK：
 *  - 自动发现：NDS/mDNS 找 _uscan._tcp（eSCL 扫描）和 _ipp._tcp（打印服务）
 *  - 状态：GET /eSCL/ScannerStatus
 *  - 扫描：POST /eSCL/ScanJobs 建任务 → GET <job>/NextDocument 取图
 * 这是 AirPrint / Mopria 那套标准（eSCL），HP DeskJet 2721 支持 Mopria，所以走这条。
 */
public class PrinterClient {

    private static final String TAG = "PrinterClient";
    private static final String ESCL_NS = "http://schemas.hp.com/imaging/escl/2011/05/03";

    public interface Callback<T> {
        void onResult(T value);
        void onError(String message);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    public PrinterClient(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** 界面销毁时调用，别让单线程池一直活着 */
    public void shutdown() {
        pool.shutdownNow();
    }

    // ---------------- 自动发现 ----------------

    public void discover(final Callback<List<String>> cb) {
        final NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) {
            cb.onError("系统不支持 mDNS 发现");
            return;
        }
        final List<String> found = new ArrayList<>();
        final boolean[] replied = {false};
        // 发现结束必须主动停掉，否则每点一次「自动发现」就多留两个监听器
        final List<DiscListener> lives = new ArrayList<>();

        final Runnable finish = () -> {
            synchronized (replied) {
                if (replied[0]) return;
                replied[0] = true;
            }
            for (DiscListener l : lives) {
                try {
                    nsd.stopServiceDiscovery(l);
                } catch (Exception ignored) {
                }
            }
            main.post(() -> {
                if (found.isEmpty()) {
                    cb.onError("没发现打印机：确认手机和打印机连的是同一个 Wi-Fi");
                } else {
                    cb.onResult(new ArrayList<>(found));
                }
            });
        };

        // 两个服务类型必须各用一个 listener：NsdManager 不允许同一个 listener 同时注册两次
        final DiscListener uscan = new DiscListener(nsd, "_uscan._tcp", found, finish);
        final DiscListener ipp = new DiscListener(nsd, "_ipp._tcp", found, finish);

        try {
            nsd.discoverServices("_uscan._tcp", NsdManager.PROTOCOL_DNS_SD, uscan);
        } catch (Exception e) {
            Log.w(TAG, "uscan 发现失败", e);
        }
        lives.add(uscan);
        try {
            nsd.discoverServices("_ipp._tcp", NsdManager.PROTOCOL_DNS_SD, ipp);
        } catch (Exception e) {
            Log.w(TAG, "ipp 发现失败", e);
        }
        lives.add(ipp);

        // 最多等 4.5 秒，有多少算多少
        main.postDelayed(finish::run, 4500);
    }

    /** 一个服务类型一个 listener，找到设备就记 IP，两个都扫完或超时就回结果 */
    private final class DiscListener implements NsdManager.DiscoveryListener {
        private final NsdManager nsd;
        private final String type;
        private final List<String> found;
        private final Runnable onDone;

        DiscListener(NsdManager nsd, String type, List<String> found, Runnable onDone) {
            this.nsd = nsd;
            this.type = type;
            this.found = found;
            this.onDone = onDone;
        }

        @Override public void onDiscoveryStarted(String serviceType) {}

        @Override
        public void onStartDiscoveryFailed(String serviceType, int errorCode) {
            Log.w(TAG, type + " 发现启动失败：" + errorCode);
        }

        @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

        @Override
        public void onDiscoveryStopped(String serviceType) {}

        @Override public void onServiceLost(NsdServiceInfo info) {}

        @Override
        public void onServiceFound(NsdServiceInfo info) {
            try {
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo i, int e) {}

                    @Override
                    public void onServiceResolved(NsdServiceInfo resolved) {
                        String host = resolved.getHost() == null ? null
                                : resolved.getHost().getHostAddress();
                        if (host != null) {
                            synchronized (found) {
                                if (!found.contains(host)) found.add(host);
                            }
                            onDone.run();
                        }
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------- 状态 ----------------

    public void status(final String ip, final Callback<String> cb) {
        pool.execute(() -> {
            HttpURLConnection c = null;
            try {
                c = open("http://" + ip + "/eSCL/ScannerStatus", "GET", null);
                int code = c.getResponseCode();
                if (code != 200) {
                    post(() -> cb.onError("打印机返回 HTTP " + code + "，可能不支持 eSCL 扫描"));
                    return;
                }
                String xml = readAll(c.getInputStream());
                String state = tag(xml, "pwg:State");
                if (state == null) state = tag(xml, "State");
                String maker = tag(xml, "pwg:MakeAndModel");
                if (maker == null) maker = tag(xml, "MakeAndModel");
                final String msg = (state == null ? "未知状态" : translate(state))
                        + (maker == null ? "" : " · " + maker);
                post(() -> cb.onResult(msg));
            } catch (Exception e) {
                post(() -> cb.onError("连接失败：" + e.getMessage()));
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }

    // ---------------- 扫描 ----------------

    public void scan(final String ip, final int dpi, final boolean color, final Callback<byte[]> cb) {
        pool.execute(() -> {
            HttpURLConnection c = null;
            try {
                int w = Math.round(8.27f * dpi);   // A4，单位像素
                int h = Math.round(11.69f * dpi);
                String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<scan:ScanSettings xmlns:scan=\"" + ESCL_NS + "\" "
                        + "xmlns:pwg=\"http://www.pwg.org/schemas/2010/12/sm\">"
                        + "<pwg:Version>2.63</pwg:Version>"
                        + "<pwg:ScanRegions><pwg:ScanRegion>"
                        + "<pwg:Height>" + h + "</pwg:Height>"
                        + "<pwg:Width>" + w + "</pwg:Width>"
                        + "<pwg:XOffset>0</pwg:XOffset><pwg:YOffset>0</pwg:YOffset>"
                        + "</pwg:ScanRegion></pwg:ScanRegions>"
                        + "<pwg:InputSource>Platen</pwg:InputSource>"
                        + "<scan:DocumentFormatExt>image/jpeg</scan:DocumentFormatExt>"
                        + "<scan:XResolution>" + dpi + "</scan:XResolution>"
                        + "<scan:YResolution>" + dpi + "</scan:YResolution>"
                        + "<scan:ColorMode>" + (color ? "RGB24" : "Grayscale8") + "</scan:ColorMode>"
                        + "<scan:CompressionFactor>25</scan:CompressionFactor>"
                        + "</scan:ScanSettings>";

                c = open("http://" + ip + "/eSCL/ScanJobs", "POST", body);
                int code = c.getResponseCode();
                if (code != 201 && code != 200) {
                    post(() -> cb.onError("创建扫描任务失败：HTTP " + code));
                    return;
                }
                String job = c.getHeaderField("Location");
                if (job == null || job.isEmpty()) {
                    post(() -> cb.onError("打印机没有返回任务地址"));
                    return;
                }
                if (!job.startsWith("http")) {
                    job = "http://" + ip + (job.startsWith("/") ? job : "/" + job);
                }

                // 扫描是异步的，这里轮询取文档
                byte[] data = null;
                for (int i = 0; i < 90 && data == null; i++) {
                    HttpURLConnection g = null;
                    try {
                        g = open(job + "/NextDocument", "GET", null);
                        int gc = g.getResponseCode();
                        if (gc == 200) {
                            data = readBytes(g.getInputStream());
                        } else if (gc == 404 || gc == 503 || gc == 500) {
                            // 打印头还在走、扫描仪忙的时候，这些都会出现，等一会儿再问
                            Thread.sleep(800);
                        } else {
                            final int fc = gc;
                            post(() -> cb.onError("取扫描结果失败：HTTP " + fc));
                            return;
                        }
                    } finally {
                        if (g != null) g.disconnect();
                    }
                }
                if (data == null) {
                    post(() -> cb.onError("扫描超时：请确认纸上没有卡纸，且扫描头未在忙"));
                    return;
                }
                final byte[] out = data;
                post(() -> cb.onResult(out));
            } catch (Exception e) {
                post(() -> cb.onError("扫描失败：" + e.getMessage()));
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }

    // ---------------- 工具 ----------------

    private HttpURLConnection open(String url, String method, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(180000);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", "*/*");
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(bytes);
            }
        }
        return c;
    }

    private String readAll(InputStream in) throws Exception {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private byte[] readBytes(InputStream in) throws Exception {
        try (InputStream is = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    /** 从 XML 文本里抓第一个同名标签的值，避免为此引入解析器依赖 */
    private String tag(String xml, String name) {
        int s = xml.indexOf("<" + name + ">");
        if (s < 0) return null;
        s += name.length() + 2;
        int e = xml.indexOf("</" + name + ">", s);
        if (e < 0) return null;
        return xml.substring(s, e).trim();
    }

    private String translate(String state) {
        switch (state) {
            case "Idle": return "空闲，可以扫描";
            case "Processing": return "正在处理";
            case "Testing": return "自检中";
            case "Stopped": return "已停止（检查面板提示）";
            default: return state;
        }
    }

    private void post(Runnable r) {
        main.post(r);
    }
}