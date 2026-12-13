package com.handmade.hp2721;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 裸写 IPP（Internet Printing Protocol），绕过 Android 的 PrintManager / HP Print Service。
 * 打印机 631 端口直接收 Print-Job，和 AirPrint 用的是同一套协议。
 */
public class IppClient {

    private static final int OP_PRINT_JOB = 0x0002;
    private static final int OP_GET_ATTRS = 0x000B;
    private static final int OP_GET_JOBS = 0x000A;
    private static final int OP_CANCEL_JOB = 0x0008;

    /** 不同机型路径不一样，按顺序试 */
    private static final String[] PATHS = {"/ipp/print", "/ipp/printer"};

    public interface Callback<T> {
        void onResult(T value);
        void onError(String message);
    }

    /** 作业参数：份数、彩色、纸张。打印机不认的时候自动去掉重试 */
    public static class Options {
        public int copies = 1;
        public boolean color = true;
        public String media = "iso_a4_210x297mm";
    }

    public static class Job {
        public int id;
        public String name = "";
        public int state;

        public String stateText() {
            switch (state) {
                case 3: return "等待中";
                case 4: return "等待中（被挂起）";
                case 5: return "正在打印";
                case 6: return "打印已暂停";
                case 7: return "已取消";
                case 8: return "已中止";
                case 9: return "已完成";
                default: return "状态" + state;
            }
        }
    }

    public static class Info {
        public String makeModel = "";
        public int state = -1;
        public List<String> formats = new ArrayList<>();
        public List<String> colorModes = new ArrayList<>();
        public String path = "/ipp/print";

        public boolean supports(String f) {
            for (String s : formats) {
                if (s.equalsIgnoreCase(f)) return true;
            }
            return false;
        }

        public String describe() {
            String st = state == 3 ? "空闲" : state == 4 ? "正在处理" : state == 5 ? "已停止" : "状态" + state;
            return (makeModel.isEmpty() ? "" : makeModel + " · ") + st
                    + "\n直连格式：" + (formats.isEmpty() ? "未声明" : join(formats));
        }

        private static String join(List<String> l) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) b.append(", ");
                b.append(l.get(i));
            }
            return b.toString();
        }
    }

    // ---------------- 对外 ----------------

    /** 查打印机能力：机型、状态、支持的文档格式 */
    public Info probe(String ip) throws Exception {
        return probe(ip, 5000, 90000);
    }

    /**
     * 快速确认「上次用的那台」还在不在：给启动自检用。
     * 超时压到 1.2 秒连接、2.5 秒读，不通就尽快返回，不让人干等 90 秒。
     */
    public Info quickProbe(String ip) throws Exception {
        return probe(ip, 1200, 2500);
    }

    private Info probe(String ip, int connectMs, int readMs) throws Exception {
        Exception last = null;
        for (String path : PATHS) {
            try {
                byte[] req = build(OP_GET_ATTRS, uri(ip, path), null, null, null, null);
                byte[] resp = post("http://" + ip + ":631" + path, req, connectMs, readMs);
                int status = status(resp);
                if (status >= 0x0400) continue;
                Map<String, List<String>> m = parse(resp);
                Info info = new Info();
                info.path = path;
                info.makeModel = nvl(first(m, "printer-make-and-model"));
                List<String> st = m.get("printer-state");
                if (st != null && !st.isEmpty()) {
                    try {
                        info.state = Integer.parseInt(st.get(0));
                    } catch (Exception ignored) {
                    }
                }
                List<String> f = m.get("document-format-supported");
                if (f != null) info.formats.addAll(f);
                List<String> cm = m.get("print-color-mode-supported");
                if (cm != null) info.colorModes.addAll(cm);
                return info;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new IllegalStateException("打印机没有响应 IPP");
    }

    public String print(String ip, String path, byte[] body, String format, String jobName) throws Exception {
        return print(ip, path, body, format, jobName, null);
    }

    /** 直接发一份文档过去，format 必须是 probe() 里声明支持的 */
    public String print(String ip, String path, byte[] body, String format, String jobName,
                        Options opt) throws Exception {
        byte[] resp = post("http://" + ip + ":631" + path,
                build(OP_PRINT_JOB, uri(ip, path), jobName, format, body, opt));
        int status = status(resp);

        // 0x0400 多半是打印机不认 copies / print-color-mode / media 里的某个属性。
        // 但重发前必须确认它没有真的收下，否则会重复出纸。
        if (status == 0x0400 && opt != null) {
            boolean inQueue;
            try {
                inQueue = jobName != null && jobInQueue(ip, path, jobName);
            } catch (Exception e) {
                // 查不到队列 ≠ 打印机没收到。这种情况下重发就会重复出纸，宁可报错让用户看一眼。
                throw new IllegalStateException("打印机回了「参数不支持」，但查队列失败（"
                        + e.getMessage() + "）。为避免重复出纸没有重发，请看一眼打印机面板");
            }
            if (inQueue) {
                return "已提交（打印机不认部分参数，但任务已收下）";
            }
            resp = post("http://" + ip + ":631" + path,
                    build(OP_PRINT_JOB, uri(ip, path), jobName, format, body, null));
            status = status(resp);
        }
        if (status >= 0x0500) {
            // 服务器端错误。HP 固件有个常见毛病：作业已经收进队列开始打了，
            // 响应里却回 server-error-busy(0x0507)。这里绝对不能重发，否则重复出纸。
            // 所以回查一次待处理队列，看我们的任务在不在。
            boolean inQueue = false;
            try {
                inQueue = jobName != null && jobInQueue(ip, path, jobName);
            } catch (Exception ignored) {
                // 查不到也不影响结论：这里本来就不会重发
            }
            if (inQueue) {
                return "打印机回了「忙」，但任务已在队列里，正在出纸";
            }
            throw new IllegalStateException("打印机回 0x" + Integer.toHexString(status)
                    + "（" + statusText(status) + "），没确认收下这个任务");
        }
        if (status >= 0x0400) {
            throw new IllegalStateException("打印机拒绝任务：IPP 状态 0x"
                    + Integer.toHexString(status) + "（" + statusText(status) + "）");
        }
        Map<String, List<String>> m = parse(resp);
        String job = first(m, "job-id");
        return job == null ? "已提交" : "已提交，任务号 " + job;
    }

    // ---------------- IPP 编码 ----------------

    /** Cancel-Job：撤掉队列里还没打完的任务 */
    public String cancelJob(String ip, String path, int jobId) throws Exception {
        byte[] req = buildCancel(uri(ip, path), jobId);
        byte[] resp = post("http://" + ip + ":631" + path, req);
        int s = status(resp);
        if (s >= 0x0400) {
            throw new IllegalStateException("取消失败：0x" + Integer.toHexString(s)
                    + "（" + statusText(s) + "）");
        }
        return "已取消 #" + jobId;
    }

    private static byte[] buildCancel(String printerUri, int jobId) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x02);
        o.write(0x00);
        o.write((OP_CANCEL_JOB >> 8) & 0xFF);
        o.write(OP_CANCEL_JOB & 0xFF);
        o.write(0);
        o.write(0);
        o.write(0);
        o.write(1);

        o.write(0x01);
        str(o, 0x47, "attributes-charset", "utf-8");
        str(o, 0x48, "attributes-natural-language", "zh-cn");
        str(o, 0x45, "printer-uri", printerUri);
        str(o, 0x42, "requesting-user-name", "Android");
        integer(o, "job-id", jobId);
        o.write(0x03);
        return o.toByteArray();
    }

    /** Get-Jobs：确认某个 job-name 是不是已经在打印机队列里。查询失败会抛出，不返回「空队列」 */
    public boolean jobInQueue(String ip, String path, String jobName) throws Exception {
        for (Job j : listJobs(ip, path)) {
            if (j.name != null && !j.name.isEmpty() && (j.name.equals(jobName)
                    || j.name.contains(jobName)
                    || jobName.contains(j.name))) return true;
        }
        return false;
    }

    /** 列出打印机当前未完成的任务。网络/IPP 出错时抛异常，不要静默返回空表 */
    public List<Job> listJobs(String ip, String path) throws Exception {
        List<Job> out = new ArrayList<>();
        byte[] req = build(OP_GET_JOBS, uri(ip, path), null, null, null, null);
        byte[] resp = post("http://" + ip + ":631" + path, req);
        int st = status(resp);
        if (st >= 0x0400) {
            throw new IllegalStateException("查询队列返回 0x" + Integer.toHexString(st));
        }
        Map<String, List<String>> m = parse(resp);
        List<String> ids = m.get("job-id");
        List<String> names = m.get("job-name");
        List<String> states = m.get("job-state");
        if (ids == null) return out;
        for (int i = 0; i < ids.size(); i++) {
            Job j = new Job();
            try {
                j.id = Integer.parseInt(ids.get(i));
            } catch (Exception ignored) {
            }
            if (names != null && i < names.size()) j.name = names.get(i);
            if (states != null && i < states.size()) {
                try {
                    j.state = Integer.parseInt(states.get(i));
                } catch (Exception ignored) {
                }
            }
            out.add(j);
        }
        return out;
    }

    private static String uri(String ip, String path) {
        return "ipp://" + ip + ":631" + path;
    }

    private static byte[] build(int op, String printerUri, String jobName, String format,
                                byte[] body, Options opt) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x02);
        o.write(0x00);
        o.write((op >> 8) & 0xFF);
        o.write(op & 0xFF);
        o.write(0);
        o.write(0);
        o.write(0);
        o.write(1);

        o.write(0x01); // operation-attributes-tag
        str(o, 0x47, "attributes-charset", "utf-8");
        str(o, 0x48, "attributes-natural-language", "zh-cn");
        str(o, 0x45, "printer-uri", printerUri);
        str(o, 0x42, "requesting-user-name", "Android");
        if (op == OP_PRINT_JOB) {
            str(o, 0x42, "job-name", jobName == null ? "job" : jobName);
            str(o, 0x49, "document-format", format);
        }

        if (opt != null) {
            o.write(0x02); // job-attributes-tag
            integer(o, "copies", Math.max(1, opt.copies));
            str(o, 0x44, "print-color-mode", opt.color ? "color" : "monochrome");
            str(o, 0x44, "media", opt.media);
        }

        o.write(0x03); // end-of-attributes-tag
        if (body != null && body.length > 0) {
            o.write(body, 0, body.length);
        }
        return o.toByteArray();
    }

    private static void str(ByteArrayOutputStream o, int tag, String name, String val) {
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        byte[] v = val.getBytes(StandardCharsets.UTF_8);
        o.write(tag);
        o.write((n.length >> 8) & 0xFF);
        o.write(n.length & 0xFF);
        o.write(n, 0, n.length);
        o.write((v.length >> 8) & 0xFF);
        o.write(v.length & 0xFF);
        o.write(v, 0, v.length);
    }

    private static void integer(ByteArrayOutputStream o, String name, int val) {
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        o.write(0x21);
        o.write((n.length >> 8) & 0xFF);
        o.write(n.length & 0xFF);
        o.write(n, 0, n.length);
        o.write(0);
        o.write(4);
        o.write((val >> 24) & 0xFF);
        o.write((val >> 16) & 0xFF);
        o.write((val >> 8) & 0xFF);
        o.write(val & 0xFF);
    }

    // ---------------- HTTP ----------------

    private static byte[] post(String url, byte[] payload) throws Exception {
        return post(url, payload, 5000, 90000);
    }

    private static byte[] post(String url, byte[] payload, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/ipp");
            c.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] r = in == null ? new byte[0] : read(in);
            if (code >= 400) {
                throw new IllegalStateException("打印机 HTTP " + code);
            }
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static byte[] read(InputStream in) throws Exception {
        try (InputStream is = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    // ---------------- IPP 解码 ----------------

    private static int status(byte[] r) {
        if (r.length < 4) throw new IllegalStateException("打印机返回的数据不完整");
        return ((r[2] & 0xFF) << 8) | (r[3] & 0xFF);
    }

    private static Map<String, List<String>> parse(byte[] r) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        int i = 8;
        String lastName = null;
        while (i < r.length) {
            int tag = r[i++] & 0xFF;
            if (tag == 0x03) break;
            if (tag < 0x10) {
                lastName = null;
                continue;
            }
            // 打印机偶尔会回半截数据，这里每一步都做边界检查，避免数组越界
            if (i + 2 > r.length) break;
            int nl = ((r[i] & 0xFF) << 8) | (r[i + 1] & 0xFF);
            i += 2;
            if (i + nl + 2 > r.length) break;
            String name = nl == 0 ? lastName : new String(r, i, nl, StandardCharsets.UTF_8);
            i += nl;
            int vl = ((r[i] & 0xFF) << 8) | (r[i + 1] & 0xFF);
            i += 2;
            if (vl < 0 || i + vl > r.length) break;
            String val;
            if (tag == 0x21 || tag == 0x23) {
                int v = 0;
                for (int k = 0; k < 4 && i + k < r.length; k++) {
                    v = (v << 8) | (r[i + k] & 0xFF);
                }
                val = String.valueOf(v);
            } else if (tag == 0x22) {
                val = String.valueOf(i < r.length && r[i] != 0);
            } else {
                val = new String(r, i, Math.min(vl, r.length - i), StandardCharsets.UTF_8);
            }
            i += vl;
            if (name == null) continue;
            lastName = name;
            List<String> l = m.get(name);
            if (l == null) {
                l = new ArrayList<>();
                m.put(name, l);
            }
            l.add(val);
        }
        return m;
    }

    private static String first(Map<String, List<String>> m, String key) {
        List<String> l = m.get(key);
        return (l == null || l.isEmpty()) ? null : l.get(0);
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private static String statusText(int s) {
        switch (s) {
            case 0x0400: return "请求里有打印机不认的属性";
            case 0x0401: return "需要认证";
            case 0x0402: return "不支持该操作";
            case 0x0405: return "文档格式不支持";
            case 0x0406: return "文档不可读";
            case 0x040B: return "配置有问题";
            case 0x0500: return "打印机内部错误";
            case 0x0501: return "不支持该操作";
            case 0x0502: return "服务不可用";
            case 0x0503: return "IPP 版本不支持";
            case 0x0504: return "设备错误（看面板报错）";
            case 0x0505: return "临时错误";
            case 0x0506: return "暂时不收任务";
            case 0x0507: return "打印机忙";
            case 0x0508: return "任务被取消";
            default: return "错误";
        }
    }
}