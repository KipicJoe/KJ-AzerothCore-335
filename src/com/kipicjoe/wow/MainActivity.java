package com.kipicjoe.wow;

import android.app.Activity;
import java.io.File;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebSettings;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

public class MainActivity extends Activity {

    private WebView web;
    private android.view.View tbS1, tbS2, tbS3, tbS4;
    private ProotLauncher launcher;
    private ServiceManager svc;
    private DbHelper db;
    private Bridge bridge;
    private DataImporter importer;
    private boolean preferV6 = false;
    static String[] ipCache = null;
    static long ipCacheTime = 0L;
    private ZipExtractor zipEx;
    private static final int REQ_PICK = 1001;
    private static final int REQ_LUA  = 1002;
    private static final int REQ_KIND = 1003;
    /** importKind() 选中的包种类，等 onActivityResult 取 */
    private volatile String pendingKind = "";
    private final Handler ui = new Handler(Looper.getMainLooper());

    /* ---- 沙箱状态机 ----------------------------------------------
     * 0 = 未启动（红）/ 1 = 启动中（黄）/ 2 = 已启动（绿）
     * 以前沙箱只有"文件在不在"这一个布尔，界面上永远是红或绿，
     * 黄色那一段物理上不存在，用户看不到"正在启动"。
     * 状态只能由真实动作推进：Bootstrap 与 ServerStarter 都走 svc.bootSandbox()。
     * ------------------------------------------------------------ */
    static volatile int SBX = 0;
    static volatile long SBX_T0 = 0L;
    static volatile String SBX_ERR = "";
    /** 启动/停止链互斥：连点启动会起两条链，撞 aria_log_control 锁 */
    private static final java.util.concurrent.atomic.AtomicBoolean CHAIN =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** statusJson 最近一次算出来的四路状态，供 UI 线程刷标题栏方块 */
    static volatile int LAST_SBX = 0, LAST_DB = 0, LAST_AUTH = 0, LAST_WORLD = 0;
    /* 启动链正在拉哪个服务。黄灯（1）不能靠轮询猜，
       必须由启动链自己置位，否则只有红/绿两级跳。 */
    static volatile boolean ST_DB = false, ST_AUTH = false, ST_WORLD = false;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        launcher = new ProotLauncher(this);
        svc = new ServiceManager(this, launcher);
        db = new DbHelper(launcher);
        importer = new DataImporter(launcher);
        zipEx = new ZipExtractor();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);

        // ── 视口这三项必须显式设：默认值在部分 ROM 上会让页面按 980px 布局再缩放，
        //    结果是 CSS 的 100% 高度与屏幕高度对不上，底部栏就会浮在中间。
        s.setUseWideViewPort(true);          // 认 <meta viewport width=device-width>
        s.setLoadWithOverviewMode(true);     // 按设备宽度铺满，不做二次缩放
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);                  // 不受系统字体大小影响，避免布局被撑变形

        web.setInitialScale(0);              // 0 = 交给 viewport meta 决定
        web.setBackgroundColor(0xFF0D1117);  // 没被内容盖住的地方也是深色，不露黑边
        web.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);

        bridge = new Bridge(this);
        web.addJavascriptInterface(bridge, "Android");
        web.setWebViewClient(new AssetClient(this));
        web.loadUrl("file:///android_asset/index.html");

        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF0D1117);
        root.setFitsSystemWindows(false);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        setTitle("KipicJoe 艾泽拉斯 v11.3");
        try {
            android.app.ActionBar ab = getActionBar();
            if (ab != null) {
                ab.setDisplayShowTitleEnabled(false);
                ab.setDisplayShowCustomEnabled(true);
                ab.setCustomView(R.layout.titlebar);
                android.view.View cv = ab.getCustomView();
                if (cv != null) {
                    tbS1 = cv.findViewById(R.id.tb_s1);
                    tbS2 = cv.findViewById(R.id.tb_s2);
                    tbS3 = cv.findViewById(R.id.tb_s3);
                    tbS4 = cv.findViewById(R.id.tb_s4);
                    android.widget.TextView tv = (android.widget.TextView) cv.findViewById(R.id.tb_ver);
                    if (tv != null) tv.setText("v" + new Bridge(this).appVersion());
                }
            }
        } catch (Throwable ignored) { }


        Thread t = new Thread(new Bootstrap(this));
        t.start();
    }

    void callJs(final String expr) {
        ui.post(new JsCall(this, expr));
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    WebResourceResponse serve(String path) {
        if (path == null) return null;
        String name = path;
        if (name.startsWith("/")) name = name.substring(1);
        if (name.isEmpty()) name = "index.html";
        try {
            InputStream in = getAssets().open(name);
            String mime = "application/octet-stream";
            if (name.endsWith(".html")) mime = "text/html";
            else if (name.endsWith(".js")) mime = "application/javascript";
            else if (name.endsWith(".css")) mime = "text/css";
            else if (name.endsWith(".json")) mime = "application/json";
            else if (name.endsWith(".png")) mime = "image/png";
            else if (name.endsWith(".svg")) mime = "image/svg+xml";
            return new WebResourceResponse(mime, "UTF-8", in);
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "UTF-8",
                    new ByteArrayInputStream(("404 " + name).getBytes()));
        }
    }

    // ---- 全部 static（d8 对非 static 嵌套类必崩）----

    /** 启动时清掉上一版 APK 遗留的孤儿进程（重装后沙箱进程不会自动退出） */
    static class OrphanCleaner implements Runnable {
        private final MainActivity host;

        OrphanCleaner(MainActivity h) { host = h; }

        public void run() {
            try {
                host.svc.killOrphans();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * 开机自举：走的就是与「启动服务器」完全相同的第 0 步（沙箱）。
     * 以前这里是"解压 + 存在性检查"，不补权限、不跑探针，
     * 所以沙箱坏了也看不出来；现在统一由 svc.bootSandbox() 给出三态结论。
     */
    static class Bootstrap implements Runnable {
        private final MainActivity host;
        Bootstrap(MainActivity h) { host = h; }
        public void run() {
            SBX = 1; SBX_T0 = System.currentTimeMillis(); SBX_ERR = "";
            host.svc.ev("初始化沙箱环境（内置）…");
            String[] r = host.svc.bootSandbox();
            boolean ok = "1".equals(r[0]);
            SBX_T0 = 0L;
            if (ok) {
                SBX = 2;
                host.svc.ev("沙箱环境已就绪");
                // 每次启动清一次，超过 50 小时的日志文件直接删掉
                try { host.svc.autoClean(); } catch (Throwable ignored) { }
            } else {
                SBX = 0;
                SBX_ERR = "[" + r[1] + "] " + r[2];
                host.svc.ev("内置环境失败: " + SBX_ERR);
            }
            host.callJs("__prootReady(" + ok + ")");
            host.callJs("__status(" + statusJson(host) + ")");
        }
    }

    static void paintTop(android.view.View v, int st) {
        if (v == null) return;
        v.setBackgroundColor(st == 2 ? 0xFF3FB950 : (st == 1 ? 0xFFD29922 : 0xFFF85149));
    }

    /** 标题栏四个方块只能在 UI 线程刷，后台线程一律 post 过来 */
    static class TopPainter implements Runnable {
        private final MainActivity host;
        TopPainter(MainActivity h) { host = h; }
        public void run() {
            paintTop(host.tbS1, LAST_SBX);
            paintTop(host.tbS2, LAST_DB);
            paintTop(host.tbS3, LAST_AUTH);
            paintTop(host.tbS4, LAST_WORLD);
        }
    }

    void paintTopAsync() { ui.post(new TopPainter(this)); }

    /**
     * 启动链推进一步：JS 状态行 + 标题栏四个方块 + 事件框一起走。
     * 以前只推 JS，方块要等整条链跑完才刷一次，于是出现
     * "服务已经在跑、灯还红着"这种对不上的现象。
     */
    static void stageUi(MainActivity h, String k, String v) {
        int st = "running".equals(v) ? 2 : (("starting".equals(v) || "stopping".equals(v)) ? 1 : 0);
        if ("sbx".equals(k)) LAST_SBX = st;
        else if ("db".equals(k)) { LAST_DB = st; ST_DB = (st == 1); }
        else if ("auth".equals(k)) { LAST_AUTH = st; ST_AUTH = (st == 1); }
        else if ("world".equals(k)) { LAST_WORLD = st; ST_WORLD = (st == 1); }
        h.callJs("__stage('" + k + "','" + v + "')");
        h.paintTopAsync();
    }

    /**
     * 沙箱当前状态：状态机 + 磁盘实况取交集。
     * 文件没了/权限掉了就退回 0；正在启动就是 1，不因为文件已在就提前变绿。
     */
    static int sbxLive(MainActivity h) {
        java.io.File shF = new java.io.File(h.launcher.getRootfs(), "usr/bin/sh");
        if (shF.length() <= 0) return 0;
        int md = 0;
        try { md = android.system.Os.stat(shF.getAbsolutePath()).st_mode; } catch (Throwable ignored) { }
        boolean exec = (md & 0111) != 0;
        if (SBX == 1) return 1;                 // 启动中：不许提前变绿
        if (!exec) return 0;                    // 文件在但不可执行 = 没起
        return SBX;                             // 0 或 2 由状态机决定
    }

    static String statusJson(MainActivity h) {
        /* 只有「启动链还在跑」时那三个 ST_* 才算数。链一结束（成功或失败）
           就必须回落到 0，否则停服之后界面会永远停在黄色「启动中…」。 */
        boolean chain = CHAIN.get();
        int db = h.svc.isDbUp() ? 2 : ((chain && ST_DB) ? 1 : 0);
        int au = h.svc.isAuthUp() ? 2 : ((chain && ST_AUTH) ? 1 : 0);
        int wo = h.svc.isWorldUp() ? 2 : ((chain && ST_WORLD) ? 1 : 0);
        int sbx = sbxLive(h);
        LAST_SBX = sbx; LAST_DB = db; LAST_AUTH = au; LAST_WORLD = wo;
        return "{\"sbx\":" + sbx + ",\"db\":" + db + ",\"auth\":" + au + ",\"world\":" + wo
             + ",\"sbxerr\":\"" + esc(SBX_ERR) + "\""
             + ",\"expose\":" + (h.svc.isDbExpose()?1:0) + "}";
    }

    static class JsCall implements Runnable {
        private final MainActivity host;
        private final String expr;
        JsCall(MainActivity h, String e) { host = h; expr = e; }
        public void run() { host.web.evaluateJavascript(expr, null); }
    }

    /** 启动流程：DB -> auth -> world，每步回调 JS */
    /** 把任意字符串包成可安全塞进 evaluateJavascript 的字面量 */
    static String jsStr(String v) {
        if (v == null) return "''";
        StringBuilder b = new StringBuilder("'");
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\' || c == '\'') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("");
            else if (c < 32) b.append(' ');
            else b.append(c);
        }
        return b.append("'").toString();
    }

    static class RegRunner implements Runnable {
        private final MainActivity host; private final String u, p; private final int gm;
        RegRunner(MainActivity h, String u, String p, int gm) { host = h; this.u = u; this.p = p; this.gm = gm; }
        public void run() {
            String r;
            try { r = host.svc.registerAccount(u, p, gm); } catch (Throwable e) { r = "异常: " + e; }
            host.callJs("__regDone(" + jsStr(r) + ")");
        }
    }

    static class CandRunner implements Runnable {
        private final MainActivity host; private final String q;
        CandRunner(MainActivity h, String q) { host = h; this.q = q; }
        public void run() {
            String r;
            try { r = host.svc.itemCandidates(q); } catch (Throwable e) { r = "[]"; }
            host.callJs("__candsDone(" + jsStr(r) + ")");
        }
    }

    static class ItemRunner implements Runnable {
        private final MainActivity host; private final String q, mode;
        ItemRunner(MainActivity h, String q, String m) { host = h; this.q = q; this.mode = m; }
        public void run() {
            String r;
            try { r = host.svc.itemSearch(q, mode); } catch (Throwable e) { r = "[错误] " + e; }
            host.callJs("__itemDone(" + jsStr(r) + ")");
        }
    }

    /**
     * GM 命令通道：AzerothCore 的 SOAP（127.0.0.1:7878，Basic 认证）。
     *
     * 老实现只认 <result> 标签且不做任何错误分类：401（账号/权限不对）、
     * 连不上（世界服没起）、命令不存在（返回文本里带提示）全都落成
     * 一句"（没有返回结果）"，用户根本判断不了"到底能不能用"。
     */
    static class GmSender implements Runnable {
        private final MainActivity host; private final String cmd; private final boolean diag;
        GmSender(MainActivity h, String c) { this(h, c, false); }
        GmSender(MainActivity h, String c, boolean d) { host = h; cmd = c; diag = d; }
        public void run() {
            String out;
            long t0 = System.currentTimeMillis();
            try {
                String esc = cmd.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                String head = "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://schemas.xmlsoap.org/soap/envelope/\""
                    + " xmlns:ns1=\"urn:AC\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
                    + " xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\"><SOAP-ENV:Body><ns1:executeCommand>";
                /* 参数元素必须是**不带命名空间前缀**的 <command>。
                   gSOAP 按 WSDL 生成的 stub 里这个参数是 unqualified 元素，
                   写成 <ns1:command> 时服务端取不到值，于是 notepad 回
                   「Command can not be empty」——这正是 11.3.7 的报错。 */
                String[] bodies = {
                    head + "<command xsi:type=\"xsd:string\">" + esc + "</command></ns1:executeCommand></SOAP-ENV:Body></SOAP-ENV:Envelope>",
                    head + "<ns1:command xsi:type=\"xsd:string\">" + esc + "</ns1:command></ns1:executeCommand></SOAP-ENV:Body></SOAP-ENV:Envelope>"
                };
                String raw = "";
                int code = 0;
                for (int bi = 0; bi < bodies.length; bi++) {
                    java.net.URL u = new java.net.URL("http://127.0.0.1:7878/");
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) u.openConnection();
                    c.setRequestMethod("POST"); c.setDoOutput(true);
                    c.setConnectTimeout(4000); c.setReadTimeout(20000);
                    c.setRequestProperty("Content-Type", "text/xml; charset=utf-8");
                    c.setRequestProperty("SOAPAction", "\"urn:AC#executeCommand\"");
                    c.setRequestProperty("Authorization", "Basic " + android.util.Base64.encodeToString(
                            "acore:kipicjoe".getBytes("UTF-8"), android.util.Base64.NO_WRAP));
                    java.io.OutputStream o = c.getOutputStream();
                    o.write(bodies[bi].getBytes("UTF-8")); o.flush(); o.close();

                    code = c.getResponseCode();
                    java.io.InputStream in = (code >= 400) ? c.getErrorStream() : c.getInputStream();
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    if (in != null) {
                        byte[] b = new byte[4096]; int n;
                        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                        in.close();
                    }
                    raw = bo.toString("UTF-8");
                    if (raw.indexOf("Command can not be empty") < 0) break;   // 换另一种写法再试一次
                }
                // 两种写法都试过，raw 即最后一次响应

                if (code == 401 || code == 403) {
                    out = "SOAP 认证失败（HTTP " + code + "）：世界服在跑，但它不认 acore:kipicjoe，"
                        + "或者这个账号没有 GM 权限。\n"
                        + "现场读库：\n  " + host.svc.soapAccountInfo() + "\n"
                        + "说明：SOAP 走的是固定账号 acore/kipicjoe（不是你在游戏里用的号），"
                        + "它在 acore_auth.account 里必须是 ACC 类型且 account_access 等级 >= 3。";
                } else {
                    int i = raw.indexOf("<result>"), j = raw.indexOf("</result>");
                    String r = (i >= 0 && j > i) ? raw.substring(i + 8, j) : "";
                    if (r.length() == 0) {
                        int fi = raw.indexOf("<faultstring>"), fj = raw.indexOf("</faultstring>");
                        if (fi >= 0 && fj > fi) r = "[SOAP Fault] " + raw.substring(fi + 13, fj);
                    }
                    if (r.length() == 0) r = "（命令已发出，但世界服没有返回文本；HTTP " + code + "）";
                    r = r.replace("<![CDATA[", "").replace("]]>", "");
                    r = r.replace("&lt;", "<").replace("&gt;", ">")
                         .replace("&quot;", "\"").replace("&amp;", "&");
                    /* 世界服的控制台输出用 CRLF 转义回传，直接显示会是一串 &#xD; */
                    r = r.replace("&#xD;", "").replace("&#10;", "\n")
                         .replace("&#13;", "").replace("\r", "");
                    out = r.trim();
                }
            } catch (Throwable e) {
                boolean port = ServiceManager.portOpen(7878);
                String where;
                if (e instanceof java.net.ConnectException) {
                    /* 别把"连不上"直接等同于"世界服没跑"：7878 是 SOAP 线程，
                       SOAP.Enabled=0、线程起失败、世界服还在读地图，都会是这个表现。 */
                    where = "连不上 127.0.0.1:7878。世界服进程：" + (host.svc.isWorldUp() ? "在跑" : "没跑")
                          + "，7878：" + (port ? "在监听" : "没监听")
                          + "。\n世界服在跑却没监听 → SOAP 没起来，看下面诊断里的 SOAP 日志行。";
                } else if (e instanceof java.net.SocketTimeoutException) {
                    where = "7878 连上了但 20 秒没回话 —— 世界服可能卡在启动/存盘。";
                } else {
                    where = "SOAP 调用异常：" + e + "\n7878：" + (port ? "监听中" : "没监听");
                }
                out = "[GM 通道不可用] " + where;
            }
            long ms = System.currentTimeMillis() - t0;
            if (diag) {
                String d;
                try { d = host.svc.gmDiag(); } catch (Throwable t) { d = "诊断失败: " + t; }
                out = d + "\n──────\n" + out;
            }
            host.callJs("__gmDone(" + jsStr(out + "\n(" + ms + "ms · " + (host.svc.isWorldUp() ? "世界服在线" : "世界服离线") + ")") + ")");
        }
    }

    /** 登录页的「启动沙盒」：自检 + 建目录 + 补权限，成功后放行主界面 */
    static class BootRunner implements Runnable {
        private final MainActivity host;
        BootRunner(MainActivity h) { host = h; }
        public void run() {
            boolean ok = false;
            SBX = 1; SBX_T0 = System.currentTimeMillis(); SBX_ERR = "";
            stageUi(host, "sbx", "starting");
            try {
                host.svc.ev("=== 启动沙盒 ===");
                String[] r = host.svc.bootSandbox();
                ok = "1".equals(r[0]);
                if (ok) { SBX = 2; stageUi(host, "sbx", "running"); }
                else {
                    SBX = 0;
                    SBX_ERR = "[" + r[1] + "] " + r[2];
                    stageUi(host, "sbx", "error");
                }
            } catch (Throwable t) {
                SBX = 0; SBX_ERR = String.valueOf(t);
                host.svc.ev("启动沙盒异常: " + t);
                stageUi(host, "sbx", "error");
            } finally {
                SBX_T0 = 0L;
                host.paintTopAsync();
                host.callJs("__status(" + statusJson(host) + ")");
            }
            host.callJs("__bootDone(" + ok + ")");
        }
    }

    /** 沙盒诊断：在沙盒里跑一条最短的命令，看 proot 到底能不能带起 glibc 程序 */
    static class ProbeRunner implements Runnable {
        private final MainActivity host;
        ProbeRunner(MainActivity h) { host = h; }
        public void run() {
            ServiceManager s = host.svc;
            host.launcher.forceExecAll();
            s.ev("════ 沙盒诊断 ════");
            s.ev("-- 探针1：/bin/sh -c echo --");
            s.ev("[壳] " + s.probe("/bin/sh -c 'echo SHELL_ALIVE'", 15000));
            s.ev("-- 探针2：mariadbd --version --");
            s.ev("[版本] " + s.probe("/usr/sbin/mariadbd --version", 30000));
            s.ev("-- 探针3：mariadbd 真启动（20 秒后强杀）--");
            s.ev("[启动] " + s.probe("/usr/sbin/mariadbd --datadir=/root/wow/db/data --tmpdir=/root/wow/db/tmp "
                    + "--socket=/root/wow/db/run/mysqld.sock --port=3307 --user=root --skip-name-resolve "
                    + "--innodb-use-native-aio=0 --innodb-buffer-pool-size=64M", 20000));
            s.ev("════ 诊断结束 ════");
        }
    }

    /** 只跑沙箱那一步，给诊断按钮用 */
    static class SandboxOnlyRunner implements Runnable {
        private final MainActivity host;
        SandboxOnlyRunner(MainActivity h) { host = h; }
        public void run() {
            SBX = 1; SBX_T0 = System.currentTimeMillis(); SBX_ERR = "";
            stageUi(host, "sbx", "starting");
            try {
                String[] r = host.svc.bootSandbox();
                if ("1".equals(r[0])) {
                    SBX = 2;
                    stageUi(host, "sbx", "running");
                } else {
                    SBX = 0;
                    SBX_ERR = "[" + r[1] + "] " + r[2];
                    stageUi(host, "sbx", "error");
                }
            } catch (Throwable t) {
                SBX = 0; SBX_ERR = String.valueOf(t);
                stageUi(host, "sbx", "error");
            } finally {
                SBX_T0 = 0L;
                CHAIN.set(false);
                host.paintTopAsync();
                host.callJs("__status(" + statusJson(host) + ")");
            }
        }
    }

    /**
     * 启动链：沙箱(第0步) -> DB -> auth -> world。
     *
     * 沙箱现在是真正的第一道闸：点「启动服务器」先启动沙箱，
     * 界面上第一格从红(未启动)走到黄(启动中)、再走到绿(已启动)；
     * 沙箱没起来就停在这里，不再拿一个数据库的失败去盖住真正的原因。
     */
    static class ServerStarter implements Runnable {
        private final MainActivity host;
        ServerStarter(MainActivity h) { host = h; }
        public void run() {
            ServiceManager s = host.svc;
            boolean ok = false;
            try {
                /* ---------- 第 0 步：沙箱 ---------- */
                SBX = 1; SBX_T0 = System.currentTimeMillis(); SBX_ERR = "";
                stageUi(host, "sbx", "starting");
                s.ev("=== 第0步：启动沙箱 ===");
                String[] r = s.bootSandbox();
                SBX_T0 = 0L;
                if (!"1".equals(r[0])) {
                    SBX = 0;
                    SBX_ERR = "[" + r[1] + "] " + r[2];
                    stageUi(host, "sbx", "error");
                    host.callJs("__starterr(" + jsStr("沙箱启动失败（" + r[1] + "）：" + r[2]
                            + "\n\n沙箱没起来，数据库/认证服/世界服都不会启动。") + ")");
                    host.callJs("__done(false)");
                    return;
                }
                SBX = 2;
                stageUi(host, "sbx", "running");
                s.ev("沙箱已启动（第0步完成）");

                /* ---------- 第 1 步：数据库 ---------- */
                String why = s.dbDataMissingReason();
                if (why.length() > 0) {
                    stageUi(host, "db", "error");
                    host.callJs("__starterr(" + jsStr(why) + ")");
                    host.callJs("__done(false)");
                    return;
                }
                stageUi(host, "db", "starting");
                boolean db = s.startDb(90000);
                host.callJs("__stage('db','" + (db ? "running" : "error") + "')");
                if (!db) {
                    host.callJs("__starterr(" + jsStr(s.lastStartErr) + ")");
                    host.callJs("__done(false)"); return;
                }

                /* ---------- 第 2 步：认证 ---------- */
                stageUi(host, "auth", "starting");
                // 认证服启动前把 realmlist 指到手机当前 IP（db.zip 里带的是打包机的地址）
                host.svc.lastRealm = s.syncRealm(host.bridge.localIp());
                boolean au = s.startAuth(60000);
                host.callJs("__stage('auth','" + (au ? "running" : "error") + "')");
                if (!au) {
                    host.callJs("__starterr(" + jsStr(s.lastStartErr) + ")");
                    host.callJs("__done(false)"); return;
                }

                /* ---------- 第 3 步：世界服 ---------- */
                /* SOAP 走 127.0.0.1:7878 + Basic 认证，账号写死在客户端里（ACORE/kipicjoe）。
                   库里没这个号或没 GM 权限，GM 页所有命令都只会回 401，
                   所以在世界服起来之前先把它校准好。 */
                s.ev("[soap] 校准 GM 通道：" + s.ensureSoapAccount());
                stageUi(host, "world", "starting");
                boolean wo = s.startWorld(300000);
                host.callJs("__stage('world','" + (wo ? "running" : "error") + "')");
                ok = wo;
                host.callJs("__done(" + wo + ")");
            } catch (Throwable t) {
                s.ev("启动链异常: " + t);
                stageUi(host, "sbx", "error");
                host.callJs("__starterr(" + jsStr("启动链异常: " + t) + ")");
                host.callJs("__done(false)");
            } finally {
                SBX_T0 = 0L;
                CHAIN.set(false);
                host.paintTopAsync();
                host.callJs("__status(" + statusJson(host) + ")");
            }
        }
    }

    static class ServerStopper implements Runnable {
        private final MainActivity host;
        ServerStopper(MainActivity h) { host = h; }
        public void run() {
            try {
                stageUi(host, "world", "stopping");
                host.svc.stopAll();
                // 服务全停之后沙箱本身还在，灯牌只退回三格，沙箱保持状态机值
                host.callJs("__status(" + statusJson(host) + ")");
                // 停止不是失败，不能走 __done(false)，否则界面会弹「启动失败」
                host.callJs("__stopped()");
            } finally {
                CHAIN.set(false);
                /* 关键：不清这三个标志，statusJson 会一直回 1，
                   界面就永远停在黄色「启动中…」——这是上一版「关闭后全变黄」的根因。 */
                ST_DB = false; ST_AUTH = false; ST_WORLD = false;
                LAST_DB = 0; LAST_AUTH = 0; LAST_WORLD = 0;
                try { host.callJs("__status(" + statusJson(host) + ")"); } catch (Throwable ignored) {}
                host.paintTopAsync();
            }
        }
    }

    static class Bridge {
        private final MainActivity host;
        Bridge(MainActivity h) { host = h; }

        @JavascriptInterface
        public String prootVersion() {
            try {
                Process p = host.launcher.execInRootfs("echo PROOT_OK");
                String out = ProotLauncher.drain(p);
                p.waitFor();
                return out.trim();
            } catch (Exception e) {
                return "ERR: " + e.getMessage();
            }
        }

        @JavascriptInterface
        public String binStatus() {
            StringBuilder sb = new StringBuilder("{");
            java.io.File[] fs = host.launcher.getBase().listFiles();
            boolean first = true;
            if (fs != null) {
                for (java.io.File f : fs) {
                    if (!first) sb.append(',');
                    sb.append('"').append(f.getName()).append("\":").append(f.length());
                    first = false;
                }
            }
            sb.append('}');
            return sb.toString();
        }

        @JavascriptInterface
        public String status() {
            String j = statusJson(host);
            host.paintTopAsync();          // 方块在 UI 线程刷，别在 JavaBridge 线程碰 View
            return j;
        }

        @JavascriptInterface
        public void startServer() {
            // 连点会起两条链，第二条必然撞上 aria_log_control 锁并报"数据库启动失败"
            if (!CHAIN.compareAndSet(false, true)) {
                host.callJs("__toast('启动流程已经在跑了，别连点')");
                return;
            }
            Thread t = new Thread(new ServerStarter(host), "starter");
            t.start();
        }

        @JavascriptInterface
        public void stopServer() {
            if (!CHAIN.compareAndSet(false, true)) {
                host.callJs("__toast('启动流程正在收尾，等它结束再停')");
                return;
            }
            Thread t = new Thread(new ServerStopper(host), "stopper");
            t.start();
        }

        /** 沙箱的当前状态（0/1/2）与失败原因，界面用来画第一格 */
        @JavascriptInterface
        public String sandboxState() {
            int v = sbxLive(host);
            return "{\"sbx\":" + v + ",\"err\":\"" + esc(SBX_ERR) + "\"}";
        }

        /** 手动重跑一次沙箱（诊断页用），不走整条启动链 */
        @JavascriptInterface
        /**
         * 运行环境诊断：数据库页「运行环境」下面那行小字用的就是它。
         * 解压失败时必须把 launcherErr 原文摊在界面上——以前只写日志，
         * 界面上永远只有"解压失败"四个字，等于没有信息。
         */
        public String rootfsDiag() {
            try {
                String err = host.launcher.getLauncherErr();
                if (err == null) err = "";
                File rf = host.launcher.getRootfs();
                File sh = new File(rf, "usr/bin/sh");
                long free = 0L;
                try {
                    File p = rf.getParentFile();
                    free = (p != null ? p : rf).getUsableSpace();
                } catch (Throwable ignored) { }
                return (sh.isFile() && sh.length() > 0 ? "OK" : "MISSING")
                        + "|" + (free / 1048576L) + "MB|" + err.replace('\n', ' ');
            } catch (Throwable t) {
                return "ERR|0MB|" + t;
            }
        }

        public void bootSandboxOnly() {
            if (!CHAIN.compareAndSet(false, true)) { host.callJs("__toast('已有流程在跑')"); return; }
            new Thread(new SandboxOnlyRunner(host), "sbx").start();
        }

        @JavascriptInterface
        public String startErr() {
            return host.svc.lastStartErr == null ? "" : host.svc.lastStartErr;
        }

        @JavascriptInterface
        public String tailLog(String name) { return host.svc.tail(name, 120); }

        @JavascriptInterface public void registerAccount(final String u, final String p, final int gm) {
            new Thread(new RegRunner(host, u, p, gm)).start();
        }

        /** 装备候选（模糊、支持中文名）—— 走后台线程，别在 WebView 的 JS 线程上查库 */
        @JavascriptInterface public void itemCandidates(final String q) {
            new Thread(new CandRunner(host, q)).start();
        }

        /** GM 页自检：真的去敲一条 .server info，把结论摆出来 */
        @JavascriptInterface public void gmSelfTest() {
            new Thread(new GmSender(host, ".server info", true)).start();
        }

        /** 装备查不到时把"为什么查不到"摊出来：行数、有没有中文名表、命中多少 */
        @JavascriptInterface public String itemWhy(final String q) {
            try { return host.svc.itemWhy(q); } catch (Throwable e) { return "查询异常: " + e; }
        }

        @JavascriptInterface public String accounts(final String q) {
            try { return host.svc.accountList(q); } catch (Throwable e) { return "查询异常: " + e; }
        }

        @JavascriptInterface public String dbDiag() {
            try { return host.svc.dbDiag(); } catch (Throwable e) { return "诊断异常: " + e; }
        }

        /** 世界服起来前把 SOAP 用的 GM 账号准备好（否则 7878 只会回 401） */
        @JavascriptInterface public String ensureSoapAccount() {
            try { return host.svc.ensureSoapAccount(); } catch (Throwable e) { return "异常: " + e; }
        }

        @JavascriptInterface public void itemSearch(final String q, final String mode) {
            new Thread(new ItemRunner(host, q, mode)).start();
        }

        @JavascriptInterface public void gmCmd(final String c) {
            if (c == null || c.trim().isEmpty()) return;
            new Thread(new GmSender(host, c.trim())).start();
        }

        @JavascriptInterface public String localIp() {
            String v4 = "", v6 = "";
            try {
                java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
                while (nis.hasMoreElements()) {
                    java.net.NetworkInterface ifs = nis.nextElement();
                    if (!ifs.isUp() || ifs.isLoopback()) continue;
                    String nm = ifs.getName();
                    if (!(nm.startsWith("wlan") || nm.startsWith("ap") || nm.startsWith("eth")
                          || nm.startsWith("rmnet") || nm.startsWith("ccmni")
                          || nm.startsWith("radio"))) continue;
                    java.util.Enumeration<java.net.InetAddress> as = ifs.getInetAddresses();
                    while (as.hasMoreElements()) {
                        java.net.InetAddress a = as.nextElement();
                        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                        String h = a.getHostAddress();
                        if (h == null) continue;
                        int pct = h.indexOf('%');
                        if (pct > 0) h = h.substring(0, pct);
                        if (a instanceof java.net.Inet4Address) { if (v4.isEmpty()) v4 = h; }
                        else if (a instanceof java.net.Inet6Address) { if (v6.isEmpty()) v6 = h; }
                    }
                }
            } catch (Throwable ignored) {}
            if (host.preferV6 && !v6.isEmpty()) return v6;
            if (!v4.isEmpty()) return v4;
            if (!v6.isEmpty()) return v6;
            return "未连接网络";
        }

        /** 纯 IPv4（不受 preferV6 影响，扫描专用） */
        private String localIpV4() {
            String[] ips = pickIps();
            return ips[0];
        }

        /** 该 IPv4 属于哪个网卡 */
        private String ifaceOf(String ip) {
            if (ip == null || ip.isEmpty()) return null;
            try {
                java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
                while (nis.hasMoreElements()) {
                    java.net.NetworkInterface ifs = nis.nextElement();
                    if (!ifs.isUp() || ifs.isLoopback()) continue;
                    java.util.Enumeration<java.net.InetAddress> as = ifs.getInetAddresses();
                    while (as.hasMoreElements()) {
                        java.net.InetAddress a = as.nextElement();
                        if (a instanceof java.net.Inet4Address && ip.equals(a.getHostAddress()))
                            return ifs.getName();
                    }
                }
            } catch (Throwable ignored) {}
            return null;
        }

        /** 网络类型 + IPv4 + IPv6 + 当前优先协议 */
        /* ---- 核心 / 线程：核数不写死，每次从这里现测 ---- */
        private File confFile(String name) {
            File d = new File(host.getFilesDir(), "rootfs/root/wow/server/etc");
            return new File(d, name);
        }

        /** 改 conf 里的 key = value，保留注释与缩进 */
        private boolean setConf(File f, String key, int val) {
            try {
                java.util.List<String> out = new java.util.ArrayList<>();
                boolean hit = false;
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                String ln;
                while ((ln = r.readLine()) != null) {
                    String t = ln.trim();
                    if (t.startsWith(key) && t.indexOf('=') > 0 && !t.startsWith("#")) {
                        int eq = ln.indexOf('=');
                        out.add(ln.substring(0, eq + 1) + " " + val);
                        hit = true;
                    } else out.add(ln);
                }
                r.close();
                if (!hit) return false;
                java.io.PrintWriter w = new java.io.PrintWriter(
                        new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8"));
                for (String l : out) w.println(l);
                w.close();
                return true;
            } catch (Throwable t) { return false; }
        }

        private int getConf(File f, String key, int def) {
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                String ln;
                while ((ln = r.readLine()) != null) {
                    String t = ln.trim();
                    if (t.startsWith(key) && t.indexOf('=') > 0 && !t.startsWith("#")) {
                        String v = t.substring(t.indexOf('=') + 1).trim();
                        r.close();
                        return Integer.parseInt(v);
                    }
                }
                r.close();
            } catch (Throwable t) { }
            return def;
        }

        /**
         * CPU 探测。
         *
         * 11.3 的老实现把 online 判断写反了：
         *   if (!c.exists() || !c.canRead()) { online++; continue; }
         * —— 目录不存在 / 读不到，反而算"在线"；而 cpu0 根本没有 online 文件、
         * cpu1..N 有文件时才是在线。结果 8 核机器上"可用核心"恒等于 1，
         * 建议值跟着变成 1，下面的滑杆全被压到 1 核。
         * 现在：先按 sysfs 里真实存在的 cpuN 目录数算总核，再逐核读 online 的内容，
         * cpu0 恒在线；sysfs 读不到时退回 availableProcessors()。
         */
        @JavascriptInterface
        public String cpuInfo() {
            int proc = Runtime.getRuntime().availableProcessors();
            int total = 0, online = 0;
            try {
                java.io.File cpuRoot = new java.io.File("/sys/devices/system/cpu");
                java.io.File[] subs = cpuRoot.listFiles();
                if (subs != null) {
                    for (java.io.File d : subs) {
                        if (!d.isDirectory()) continue;
                        if (!d.getName().matches("cpu\\d+")) continue;
                        total++;
                    }
                }
                for (int i = 0; i < total; i++) {
                    if (i == 0) { online++; continue; }         // cpu0 不能离线
                    java.io.File f = new java.io.File("/sys/devices/system/cpu/cpu" + i + "/online");
                    String v = readSmall(f);
                    if (v == null) { online++; continue; }      // 没有 online 文件 = 常开
                    if ("1".equals(v.trim())) online++;
                }
            } catch (Throwable ignored) { }
            if (total <= 0) { total = proc; online = proc; }
            if (online <= 0) online = total;

            /* 建议值按"物理核数"算，不按瞬时在线数：很多机型的调度器会在空闲时把
               大核 hotplug 掉（online=0），按 online/2 算会把建议值压到 1~2 核。
               8 核→4，6 核→3，4 核→2，和页面提示文案一致 */
            int sug = Math.max(1, total / 2);
            int maxCores = Math.max(1, total - 1);   // 上限至少给系统留 1 核

            File ws = confFile("worldserver.conf");
            int map = getConf(ws, "MapUpdate.Threads", 2);
            int wdb = getConf(ws, "WorldDatabase.WorkerThreads", 1);
            int cdb = getConf(ws, "CharacterDatabase.WorkerThreads", 1);
            int cores = Math.max(1, Math.min(maxCores, (map > 0 ? map : sug)));

            return "{\"total\":" + total + ",\"online\":" + online + ",\"proc\":" + proc
                 + ",\"suggest\":" + sug + ",\"max\":" + maxCores
                 + ",\"saved\":{\"cores\":" + cores + ",\"map\":" + map
                 + ",\"wdb\":" + wdb + ",\"cdb\":" + cdb + "},\"conf\":" + ws.exists() + "}";
        }

        /** 读一个小文本文件（sysfs 的 online 就是 0/1 两个字节） */
        private static String readSmall(File f) {
            if (f == null || !f.isFile() || !f.canRead()) return null;
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
                String s = r.readLine();
                r.close();
                return s == null ? "" : s;
            } catch (Throwable t) {
                return null;
            }
        }

        @JavascriptInterface
        public String saveCpu(int cores, int map, int wdb, int cdb) {
            File ws = confFile("worldserver.conf");
            if (!ws.exists()) return "找不到 worldserver.conf，先导入运行环境";
            int total = Runtime.getRuntime().availableProcessors();
            if (cores < 1) cores = 1;
            if (cores > Math.max(1, total - 1)) cores = Math.max(1, total - 1);
            if (map < 1) map = 1; if (map > cores) map = cores;
            if (wdb < 1) wdb = 1; if (wdb > 4) wdb = 4;
            if (cdb < 1) cdb = 1; if (cdb > 4) cdb = 4;

            boolean a = setConf(ws, "MapUpdate.Threads", map);
            boolean b = setConf(ws, "WorldDatabase.WorkerThreads", wdb);
            boolean c = setConf(ws, "CharacterDatabase.WorkerThreads", cdb);
            if (!a && !b && !c) return "写入失败：这三个键在配置里没找到";
            return "已保存：世界服 " + cores + " 核 / 地图 " + map + " 线程 / 世界库 " + wdb
                 + " / 角色库 " + cdb + "，重启服务器生效";
        }

        @JavascriptInterface
        public void logEvent(String m) {
            try {
                java.io.File f = new java.io.File(host.getFilesDir(), "start.log");
                java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("HH:mm:ss");
                java.io.PrintWriter w = new java.io.PrintWriter(
                        new java.io.OutputStreamWriter(new java.io.FileOutputStream(f, true), "UTF-8"));
                w.println(df.format(new java.util.Date()) + "  " + m);
                w.close();
            } catch (Throwable t) { }
        }

        @JavascriptInterface
        public void sandboxProbe() {
            new Thread(new ProbeRunner(host), "probe").start();
        }

        @JavascriptInterface
        public void sandboxBoot() {
            new Thread(new BootRunner(host), "boot").start();
        }

        @JavascriptInterface
        public String events() {
            try {
                java.io.File f = new java.io.File(host.getFilesDir(), "start.log");
                if (!f.exists()) return "";
                byte[] b = new byte[(int) f.length()];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int off = 0, n;
                while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                in.close();
                String all = new String(b, 0, off, "UTF-8");
                if (all.length() > 12000) all = all.substring(all.length() - 12000);  // 只留尾部
                return all;
            } catch (Throwable t) { return ""; }
        }

        @JavascriptInterface
        public void clearEvents() {
            try { new java.io.File(host.getFilesDir(), "start.log").delete(); } catch (Throwable t) { }
        }

        @JavascriptInterface
        public String lastErr() {
            try {
                java.io.File f = new java.io.File(host.getFilesDir(), "last_error.txt");
                if (!f.exists()) return "";
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] b = new byte[4096]; int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                in.close();
                return new String(bo.toByteArray(), "UTF-8");
            } catch (Throwable t) { return ""; }
        }

        @JavascriptInterface
        public String appVersion() { return "11.3"; }

        @JavascriptInterface
        public String diagIp() {
            try { return host.svc.diagIp(localIp()); }
            catch (Throwable t) { return "IP 诊断失败: " + t.getMessage(); }
        }

        /** 复制到系统剪贴板（WebView 里 execCommand 不一定生效，走原生更稳） */
        @JavascriptInterface
        public boolean copyText(String txt) {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    host.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("diag", txt == null ? "" : txt));
                return true;
            } catch (Throwable t) { return false; }
        }

        @JavascriptInterface
        public int onlineBots() {
            try { return host.svc.onlineBots(); } catch (Throwable t) { return 0; }
        }

        @JavascriptInterface
        public int onlineCount() {
            try { return host.svc.onlineCount(); } catch (Throwable t) { return 0; }
        }

        /** 丢掉 10 秒缓存并重新探一次地址，用于「重启服务器」第一步刷新 IP */
        @JavascriptInterface
        public String clearIp() {
            ipCache = null;
            ipCacheTime = 0L;
            try { return localIp(); } catch (Throwable t) { return ""; }
        }

        @JavascriptInterface
        public String netInfo() {
            String type = "无网络";
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    host.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni != null && ni.isConnected()) {
                    int t = ni.getType();
                    if (t == android.net.ConnectivityManager.TYPE_WIFI) type = "WiFi";
                    else if (t == android.net.ConnectivityManager.TYPE_MOBILE) type = "蜂窝数据";
                    else if (t == android.net.ConnectivityManager.TYPE_ETHERNET) type = "有线";
                    else type = ni.getTypeName();
                }
            } catch (Throwable ignored) {}
            String[] ips = pickIps();
            StringBuilder sb = new StringBuilder();
            sb.append("{\"type\":\"").append(esc(type)).append("\"")
              .append(",\"v4\":\"").append(esc(ips[0])).append("\"")
              .append(",\"v6\":\"").append(esc(ips[1])).append("\"")
              .append(",\"prefer\":\"").append((host.preferV6 ? "v6" : "v4")).append("\"")
              .append("}");
            return sb.toString();
        }

        /** 提取 v4/v6，返回 {v4, v6} */
        private String[] pickIps() {
            long now = System.currentTimeMillis();
            if (ipCache != null && (now - ipCacheTime) < 10000) return ipCache;
            String v4 = "", v6 = "";
            try {
                java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
                while (nis.hasMoreElements()) {
                    java.net.NetworkInterface ifs = nis.nextElement();
                    if (!ifs.isUp() || ifs.isLoopback()) continue;
                    String nm = ifs.getName();
                    if (!(nm.startsWith("wlan") || nm.startsWith("ap") || nm.startsWith("eth")
                          || nm.startsWith("rmnet") || nm.startsWith("ccmni")
                          || nm.startsWith("radio"))) continue;
                    java.util.Enumeration<java.net.InetAddress> as = ifs.getInetAddresses();
                    while (as.hasMoreElements()) {
                        java.net.InetAddress a = as.nextElement();
                        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                        String h = a.getHostAddress();
                        if (h == null) continue;
                        int pct = h.indexOf('%');
                        if (pct > 0) h = h.substring(0, pct);
                        if (a instanceof java.net.Inet4Address) { if (v4.isEmpty()) v4 = h; }
                        else if (a instanceof java.net.Inet6Address) { if (v6.isEmpty()) v6 = h; }
                    }
                }
            } catch (Throwable ignored) {}
            ipCache = new String[] { v4, v6 };
            ipCacheTime = now;
            return ipCache;
        }

        /** 优先协议开关 */
        @JavascriptInterface
        public boolean setPreferV6(boolean on) {
            host.preferV6 = on;
            try {
                host.getSharedPreferences("cfg", 0).edit().putBoolean("preferV6", on).apply();
            } catch (Throwable ignored) {}
            return true;
        }

        /** 环境自检：把每一步的实际结果回传界面，不再猜 */
        @JavascriptInterface
        public String selfTest() {
            StringBuilder sb = new StringBuilder("{");
            String libDir = host.launcher.nativeLibDir();
            sb.append("\"libDir\":\"").append(esc(libDir)).append("\"");

            String[][] items = {
                {"proot",   libDir + "/libproot.so"},
                {"talloc",  libDir + "/libtalloc.so"},
                {"shmem",   libDir + "/libandroid-shmem.so"}
            };
            for (String[] it : items) {
                java.io.File f = new java.io.File(it[1]);
                sb.append(",\"").append(it[0]).append("\":{")
                  .append("\"exists\":").append(f.exists())
                  .append(",\"size\":").append(f.exists() ? f.length() : 0L)
                  .append(",\"canExec\":").append(f.canExecute())
                  .append("}");
            }

            sb.append(",\"prootRun\":\"").append(esc(runBin(libDir + "/libproot.so", "--version", 15000))).append("\"");
            sb.append(",\"rootfsRun\":\"").append(esc(host.launcher.runRootfsProbe())).append("\"");
            sb.append(",\"launcherErr\":\"").append(esc(host.launcher.getLauncherErr())).append("\"");
            java.io.File _sh = new java.io.File(host.launcher.getRootfs(), "bin/sh");
            sb.append(",\"shPerm\":\"").append(_sh.exists() ? ("" + _sh.canExecute()) : "missing").append("\"");
            java.io.File _md = new java.io.File(host.launcher.getRootfs(), "usr/sbin/mariadbd");
            sb.append(",\"mdPerm\":\"").append(_md.exists() ? ("" + _md.canExecute()) : "missing").append("\"");
            sb.append(",\"residual\":").append(host.svc.countResidual());
            sb.append(",\"rootfsFiles\":").append(countFiles(host.launcher.getRootfs())).append("");
            sb.append(",\"dbFiles\":").append(countFiles(new java.io.File(host.launcher.getRootfs(), "root/wow/db/data"))).append("");
            sb.append(",\"dataFiles\":").append(countFiles(new java.io.File(host.launcher.getRootfs(), "root/wow/data"))).append("");
            sb.append("}");
            return sb.toString();
        }

        /** 直接起一个二进制，抓 stdout+stderr 前 400 字节 */
        private String runBin(String path, String arg, int timeoutMs) {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) return "文件不存在: " + path;
            try {
                ProcessBuilder pb = new ProcessBuilder(path, arg);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                byte[] buf = new byte[400];
                int n = p.getInputStream().read(buf);
                boolean done = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (!done) { p.destroyForcibly(); return "超时 " + timeoutMs + "ms"; }
                int code = p.exitValue();
                String out = n > 0 ? new String(buf, 0, n, "UTF-8").trim() : "(无输出)";
                return "exit=" + code + " out=" + out;
            } catch (Throwable e) {
                return "异常: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        }

        private int countFiles(java.io.File d) {
            if (d == null || !d.isDirectory()) return -1;
            java.io.File[] fs = d.listFiles();
            return fs == null ? 0 : fs.length;
        }

        @JavascriptInterface
        public String version() { return "v1.0"; }

        @JavascriptInterface
        public String memInfo() {
            long total = 0, avail = 0;
            java.io.BufferedReader r = null;
            try {
                r = new java.io.BufferedReader(new java.io.FileReader("/proc/meminfo"));
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("MemTotal:")) total = parseKb(line);
                    else if (line.startsWith("MemAvailable:")) avail = parseKb(line);
                }
            } catch (Exception ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (Exception ignored) {}
            }
            if (total <= 0) return "—";
            return mb(total - avail) + " / " + mb(total);
        }

        /** 写 playerbots.conf 的 Min/MaxRandomBots，需重启世界服生效 */
        @JavascriptInterface
        public String setBots(int n) {
            if (n < 10) n = 10;
            if (n > 5000) n = 5000;
            java.io.File conf = new java.io.File(host.launcher.getRootfs(),
                    "root/wow/server/etc/modules/playerbots.conf");
            if (!conf.exists()) return "配置文件不存在";
            java.io.BufferedReader r = null;
            StringBuilder sb = new StringBuilder();
            int hits = 0;
            try {
                r = new java.io.BufferedReader(new java.io.InputStreamReader(
                        new java.io.FileInputStream(conf), "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("AiPlayerbot.MinRandomBots")) {
                        line = "AiPlayerbot.MinRandomBots = " + n;
                        hits++;
                    } else if (line.startsWith("AiPlayerbot.MaxRandomBots")) {
                        line = "AiPlayerbot.MaxRandomBots = " + n;
                        hits++;
                    }
                    sb.append(line).append('\n');
                }
            } catch (Exception e) {
                return "读取失败: " + e.getMessage();
            } finally {
                if (r != null) try { r.close(); } catch (Exception ignored) {}
            }
            if (hits < 2) return "配置项未找到（找到 " + hits + " 个）";
            java.io.Writer w = null;
            try {
                w = new java.io.OutputStreamWriter(
                        new java.io.FileOutputStream(conf), "UTF-8");
                w.write(sb.toString());
            } catch (Exception e) {
                return "写入失败: " + e.getMessage();
            } finally {
                if (w != null) try { w.close(); } catch (Exception ignored) {}
            }
            return "已设为 " + n + " 个，重启世界服生效";
        }

        /** 按 ID 或名称查物品，返回 JSON */
        @JavascriptInterface
        public String findItem(String q) {
            if (q == null) q = "";
            q = q.trim();
            if (q.length() == 0) return "{}";

            String where;
            if (q.matches("\\d+")) {
                where = "entry = " + q;
            } else {
                where = "name LIKE '%" + q.replace("'", "''") + "%'";
            }

            StringBuilder cols = new StringBuilder();
            cols.append("entry,name,Quality,ItemLevel,armor,MaxDurability,")
                .append("dmg_min1,dmg_max1,holy_res,fire_res,nature_res,")
                .append("frost_res,shadow_res,arcane_res,RequiredLevel,AllowableClass");
            for (int i = 1; i <= 10; i++) {
                cols.append(",stat_type").append(i).append(",stat_value").append(i);
            }
            /* item_template 的装备技能是固定的 5 个槽位：spellid_1..5 + trigger/charges/cooldown。
               以前只读不写这 5 组，界面上就没有「技能设置」。 */
            for (int i = 1; i <= 5; i++) {
                cols.append(",spellid_").append(i)
                    .append(",spelltrigger_").append(i)
                    .append(",spellcharges_").append(i)
                    .append(",spellcooldown_").append(i);
            }

            String sql = "SELECT " + cols + " FROM acore_world.item_template WHERE "
                       + where + " LIMIT 1;";
            String tsv = host.db.query("acore_world", sql);
            if (tsv.length() == 0) return "{}";

            String[] f = tsv.split("\t", -1);
            if (f.length < 16) return "{}";

            StringBuilder js = new StringBuilder("{");
            js.append("\"entry\":").append(num(f[0])).append(',');
            js.append("\"name\":\"").append(esc(f[1])).append("\",");
            js.append("\"Quality\":").append(num(f[2])).append(',');
            js.append("\"ItemLevel\":").append(num(f[3])).append(',');
            js.append("\"armor\":").append(num(f[4])).append(',');
            js.append("\"MaxDurability\":").append(num(f[5])).append(',');
            js.append("\"dmg_min1\":").append(num(f[6])).append(',');
            js.append("\"dmg_max1\":").append(num(f[7])).append(',');
            js.append("\"holy_res\":").append(num(f[8])).append(',');
            js.append("\"fire_res\":").append(num(f[9])).append(',');
            js.append("\"nature_res\":").append(num(f[10])).append(',');
            js.append("\"frost_res\":").append(num(f[11])).append(',');
            js.append("\"shadow_res\":").append(num(f[12])).append(',');
            js.append("\"arcane_res\":").append(num(f[13])).append(',');
            js.append("\"RequiredLevel\":").append(num(f[14])).append(',');
            js.append("\"AllowableClass\":").append(num(f[15])).append(',');

            js.append("\"stats\":[");
            for (int i = 0; i < 10; i++) {
                if (i > 0) js.append(',');
                int ti = 16 + i * 2;
                int vi = ti + 1;
                js.append("{\"type\":")
                  .append(ti < f.length ? num(f[ti]) : 0)
                  .append(",\"val\":")
                  .append(vi < f.length ? num(f[vi]) : 0)
                  .append('}');
            }
            js.append(']');   /* 只关 stats 数组；对象还没关，技能字段还得塞在 } 之前 */
            for (int i = 0; i < 5; i++) {
                int b = 36 + i * 4;
                js.append(",\"spellid_").append(i + 1).append("\":").append(b < f.length ? num(f[b]) : 0);
                js.append(",\"spelltrigger_").append(i + 1).append("\":").append(b + 1 < f.length ? num(f[b + 1]) : 0);
                js.append(",\"spellcharges_").append(i + 1).append("\":").append(b + 2 < f.length ? num(f[b + 2]) : 0);
                js.append(",\"spellcooldown_").append(i + 1).append("\":").append(b + 3 < f.length ? num(f[b + 3]) : -1);
            }
            js.append('}');
            return js.toString();
        }

        /** 保存物品属性，入参是 findItem 返回的 JSON（可带 stats 数组） */
        @JavascriptInterface
        public String saveItem(String json) {
            if (json == null || json.length() == 0) return "参数为空";
            try {
                int entry = (int) jlong(json, "entry", 0);
                if (entry <= 0) return "缺少 entry";

                StringBuilder sql = new StringBuilder();
                sql.append("UPDATE acore_world.item_template SET ")
                   .append("name='").append(esc(jstr(json, "name"))).append("',")
                   .append("Quality=").append(jlong(json, "Quality", 0)).append(',')
                   .append("ItemLevel=").append(jlong(json, "ItemLevel", 0)).append(',')
                   .append("armor=").append(jlong(json, "armor", 0)).append(',')
                   .append("MaxDurability=").append(jlong(json, "MaxDurability", 0)).append(',')
                   .append("dmg_min1=").append(jlong(json, "dmg_min1", 0)).append(',')
                   .append("dmg_max1=").append(jlong(json, "dmg_max1", 0)).append(',')
                   .append("holy_res=").append(jlong(json, "holy_res", 0)).append(',')
                   .append("fire_res=").append(jlong(json, "fire_res", 0)).append(',')
                   .append("nature_res=").append(jlong(json, "nature_res", 0)).append(',')
                   .append("frost_res=").append(jlong(json, "frost_res", 0)).append(',')
                   .append("shadow_res=").append(jlong(json, "shadow_res", 0)).append(',')
                   .append("arcane_res=").append(jlong(json, "arcane_res", 0)).append(',')
                   .append("RequiredLevel=").append(jlong(json, "RequiredLevel", 0)).append(',')
                   .append("AllowableClass=").append(jlong(json, "AllowableClass", -1));

                for (int i = 1; i <= 5; i++) {
                    sql.append(",spellid_").append(i).append('=').append(jlong(json, "spellid_" + i, 0))
                       .append(",spelltrigger_").append(i).append('=').append(jlong(json, "spelltrigger_" + i, 0))
                       .append(",spellcharges_").append(i).append('=').append(jlong(json, "spellcharges_" + i, 0))
                       .append(",spellcooldown_").append(i).append('=').append(jlong(json, "spellcooldown_" + i, -1));
                }
                for (int i = 1; i <= 10; i++) {
                    int t = (int) jstat(json, i, true);
                    int v = (int) jstat(json, i, false);
                    sql.append(",stat_type").append(i).append('=').append(t)
                       .append(",stat_value").append(i).append('=').append(v);
                }

                sql.append(" WHERE entry=").append(entry).append(" LIMIT 1;");

                boolean ok = host.db.update("acore_world", sql.toString());
                return ok ? "已保存，重启世界服生效" : "保存失败，查看日志";
            } catch (Exception e) {
                return "异常: " + e.getMessage();
            }
        }

        /** 列出 lua_scripts 目录 */
        /** 可用空间，单位 MB/GB，直接显示在数据包卡片 */
        @JavascriptInterface
        public String freeSpace() {
            try {
                java.io.File f = host.getFilesDir();
                long free = f.getUsableSpace();
                long total = f.getTotalSpace();
                return fmtSize(free) + " / " + fmtSize(total);
            } catch (Exception e) {
                return "未知";
            }
        }

        /** 三包真实状态（按目录内容判断，不看标志文件） */
        @JavascriptInterface
        public String dataState() {
            try {
                /* 运行环境已经打进 APK（assets/env.zip），不再需要"导入"。
                   rootfs 只表示"解出来了没"：解出来=可用，没解出来=下次启动会自动解。
                   这里给 builtin=1，界面直接显示绿字"已集成"。 */
                boolean builtin = true;
                int rootfsReady = host.importer.hasContent("rootfs") ? 1 : 0;
                return "{\"rootfs\":" + (builtin ? 1 : rootfsReady)
                        + ",\"builtin\":" + (builtin ? 1 : 0)
                        + ",\"rootfsReady\":" + rootfsReady
                        + ",\"db\":" + (host.importer.hasContent("db") ? 1 : 0)
                        + ",\"data\":" + (host.importer.hasContent("data") ? 1 : 0) + "}";
            } catch (Exception e) {
                return "{\"rootfs\":1,\"builtin\":1,\"rootfsReady\":0,\"db\":0,\"data\":0}";
            }
        }

        @JavascriptInterface
        public String listLua() {
            java.io.File dir = new java.io.File(host.launcher.getRootfs(),
                    "root/wow/server/lua_scripts");
            if (!dir.exists() || !dir.isDirectory()) return "[]";
            java.io.File[] fs = dir.listFiles();
            if (fs == null) return "[]";
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (java.io.File f : fs) {
                if (f.isDirectory()) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".lua")) continue;
                if (!first) sb.append(',');
                sb.append("{\"name\":\"").append(esc(f.getName()))
                  .append("\",\"size\":").append(f.length()).append('}');
                first = false;
            }
            sb.append(']');
            return sb.toString();
        }

        @JavascriptInterface
        public String reloadEluna() {
            return "请在游戏内执行 .reload eluna";
        }

        /** 数据库是否对局域网开放。切换后需重启数据库才生效 */
        @JavascriptInterface
        public String setDbExpose(boolean v) {
            boolean was = host.svc.isDbExpose();
            host.svc.setDbExpose(v);
            if (was == v) return v ? "已开放" : "已限制本机";
            return v ? "已开放局域网，重启数据库后生效" : "已限制为本机，重启数据库后生效";
        }

        @JavascriptInterface
        public boolean getDbExpose() {
            return host.svc.isDbExpose();
        }

        /** 清理超过 50 小时的日志 */
        @JavascriptInterface
        public String cleanLogs() {
            int n = host.svc.cleanLogs(ServiceManager.LOG_KEEP_HOURS);
            return "已清理 " + n + " 个日志文件";
        }

        /** 异步入口：立刻返回，扫完回调 __scanDone */
        @JavascriptInterface
        public void scanLanAsync() {
            host.ui.post(new ScanRunner(host));
        }

        /** 扫描同网段内开着 3724 的机器（别的 WoW 服务端） */
                /**
         * 扫描同网段 3724。
         * 只扫 IPv4；非 WiFi/以太网直接返回错误（蜂窝网段扫了没意义）。
         * 并发 128、单连接超时 250ms、总等待上限 3s。
         */
        @JavascriptInterface
        public String scanLan() {
            String myIp = localIpV4();
            if (myIp == null || myIp.isEmpty() || !myIp.contains("."))
                return "{\"self\":\"\",\"hosts\":[],\"error\":\"没有 IPv4 地址\"}";

            String iface = ifaceOf(myIp);
            boolean lanLike = iface != null && (iface.startsWith("wlan")
                    || iface.startsWith("eth") || iface.startsWith("ap"));
            if (!lanLike)
                return "{\"self\":\"" + esc(myIp) + "\",\"hosts\":[],"
                     + "\"error\":\"当前是蜂窝网络，同网段扫描不可用；请连 WiFi 后再试\"}";

            int dot = myIp.lastIndexOf('.');
            if (dot < 0) return "{\"self\":\"" + esc(myIp) + "\",\"hosts\":[],\"error\":\"地址异常\"}";
            final String prefix = myIp.substring(0, dot + 1);
            final java.util.List<String> hits =
                java.util.Collections.synchronizedList(new java.util.ArrayList<String>());

            java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(128);
            for (int i = 1; i <= 254; i++) {
                String ip = prefix + i;
                if (ip.equals(myIp)) continue;
                pool.execute(new ScanTask(ip, hits));
            }
            pool.shutdown();
            try {
                pool.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
            pool.shutdownNow();

            StringBuilder sb = new StringBuilder("{\"self\":\"");
            sb.append(esc(myIp)).append("\",\"hosts\":[");
            boolean first = true;
            for (String ip : hits) {
                if (!first) sb.append(',');
                sb.append('"').append(esc(ip)).append('"');
                first = false;
            }
            sb.append("]}");
            return sb.toString();
        }

        /** 删除 lua_scripts 下的某个 .lua */
        @JavascriptInterface
        public String deleteLua(String name) {
            if (name == null || name.length() == 0) return "文件名为空";
            if (name.contains("/") || name.contains("..")) return "非法文件名";
            if (!name.toLowerCase().endsWith(".lua")) return "只允许删除 .lua 文件";
            java.io.File dir = new java.io.File(host.launcher.getRootfs(),
                    "root/wow/server/lua_scripts");
            java.io.File f = new java.io.File(dir, name);
            if (!f.exists()) return "文件不存在";
            return f.delete() ? "已删除 " + name : "删除失败";
        }

        @JavascriptInterface
        public String diagAll() {
            return host.svc.diagAll(host.getAssets());
        }

        @JavascriptInterface
        public String diagDb() {
            return esc(host.svc.diagDb(6));
        }

        /** 按种类导入单个包：rootfs / db / data */
        @JavascriptInterface
        public void importKind(final String kind) {
            // 全程留痕 —— 上一版「点了没反应」完全无法定位，这次每一步都回推到界面
            host.callJs("__toast('收到导入请求: " + esc(String.valueOf(kind)) + "')");
            if (!("rootfs".equals(kind) || "db".equals(kind) || "data".equals(kind))) {
                host.callJs("__toast('未知的数据包种类: " + esc(String.valueOf(kind)) + "')");
                return;
            }
            host.ui.post(new KindPicker(host, kind));
        }

        @JavascriptInterface
        public void importData() {
            host.ui.post(new ImportPicker(host));
        }

        /** 选一个 .lua 导入到 lua_scripts */
        @JavascriptInterface
        public void importLua() {
            host.ui.post(new LuaPicker(host));
        }
    }

    // ---- 小工具 ----

    static long parseKb(String line) {
        try {
            String[] p = line.trim().split("\\s+");
            return Long.parseLong(p[1]);
        } catch (Exception e) {
            return 0;
        }
    }

    static String mb(long kb) {
        long m = kb / 1024;
        return m >= 1024 ? String.format("%.1f GB", m / 1024.0) : (m + " MB");
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        return b.toString();
    }

    static long num(String s) {
        if (s == null || s.length() == 0 || "NULL".equals(s)) return 0;
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** 极简 JSON 字段提取：只处理扁平结构 */
    static String jstr(String json, String key) {
        String pat = "\"" + key + "\":";
        int i = json.indexOf(pat);
        if (i < 0) return "";
        i += pat.length();
        while (i < json.length() && json.charAt(i) == ' ') i++;
        if (i >= json.length() || json.charAt(i) != '"') return "";
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(i + 1);
                if (n == 'n') sb.append('\n');
                else if (n == 't') sb.append('\t');
                else sb.append(n);
                i += 2;
                continue;
            }
            if (c == '"') break;
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    static long jlong(String json, String key, long def) {
        String pat = "\"" + key + "\":";
        int i = json.indexOf(pat);
        if (i < 0) return def;
        i += pat.length();
        while (i < json.length() && json.charAt(i) == ' ') i++;
        int start = i;
        while (i < json.length() && (Character.isDigit(json.charAt(i))
                || json.charAt(i) == '-' || json.charAt(i) == '.')) i++;
        if (i == start) return def;
        try {
            return (long) Double.parseDouble(json.substring(start, i));
        } catch (Exception e) {
            return def;
        }
    }

    /** 取 stats[n-1] 的 type 或 val */
    static long jstat(String json, int n, boolean type) {
        int si = json.indexOf("\"stats\":[");
        if (si < 0) return 0;
        int pos = si + 9;
        for (int k = 1; k < n; k++) {
            int nx = json.indexOf('}', pos);
            if (nx < 0) return 0;
            pos = nx + 1;
        }
        int end = json.indexOf('}', pos);
        if (end < 0) return 0;
        String obj = json.substring(pos, end + 1);
        return jlong(obj, type ? "type" : "val", 0);
    }

    /** 打开系统文件选择器，允许多选 */
    static class ImportPicker implements Runnable {
        private final MainActivity host;
        ImportPicker(MainActivity h) { host = h; }
        public void run() {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                host.startActivityForResult(i, REQ_PICK);
            } catch (Exception e) {
                host.callJs("__toast('无法打开文件选择器')");
            }
        }
    }

    /** 后台解压选中的包 */
    /** 单个包的导入文件选择器 —— 带种类标记，回来时按种类解到对应目录 */
    static class KindPicker implements Runnable {
        private final MainActivity host;
        private final String kind;

        KindPicker(MainActivity h, String k) {
            host = h;
            kind = k;
        }

        public void run() {
            try {
                host.pendingKind = kind;
                Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                it.addCategory(Intent.CATEGORY_OPENABLE);
                it.setType("*/*");
                it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                host.callJs("__toast('正在打开选择器…')");
                host.startActivityForResult(it, REQ_KIND);
            } catch (Throwable e) {
                String m = e.getClass().getSimpleName() + ": " + e.getMessage();
                host.callJs("__importErr('" + esc(kind) + "', '" + esc(m) + "')");
            }
        }
    }

    /** 导入进度回调 —— 必须是 static 具名类，匿名类会让 d8 崩 */
    static class ImportProgress implements TarExtractor.Progress {
        private final MainActivity host;
        private int tick = 0;

        ImportProgress(MainActivity h) { host = h; }

        public void onEntry(String nm, long done) {
            if (++tick % 500 == 0) {
                host.callJs("__toast('已解压 " + done + " 个文件')");
            }
        }
    }

    /** 单包导入：种类由调用方指定，不再靠文件名猜 */
    /** zip 解压进度 —— static 具名类，匿名类会让 d8 崩 */
    static class ZipProgress implements ZipExtractor.Progress {
        private final MainActivity host;
        private long last = 0;

        ZipProgress(MainActivity h) { host = h; }

        public void onProgress(long entries) {
            if (entries - last < 1000) return;
            last = entries;
            host.callJs("__toast('已解压 " + entries + " 个文件')");
        }
    }

    static class SingleRunner implements Runnable {
        private final MainActivity host;
        private final String kind;
        private final Uri uri;

        SingleRunner(MainActivity h, String k, Uri u) {
            host = h;
            kind = k;
            uri = u;
        }

        public void run() {
            host.callJs("__importStart('" + esc(kind) + "')");
            java.io.File dest = host.importer.targetFor(kind);
            if (dest == null) {
                host.callJs("__importErr('" + esc(kind) + "', '未知的数据包种类')");
                return;
            }

            // 按后缀选解压引擎：
            //   .zip  → ZipExtractor（纯 Java，跑在 App 进程里，不 exec 任何二进制）
            //   其他  → zstd（需要 ld + libzstd.so，在 Android 上可能撞 seccomp）
            String nm = "";
            try { nm = displayName(host, uri); } catch (Throwable ignored) {}
            boolean isZip = nm != null && nm.toLowerCase().endsWith(".zip");
            if (nm != null && !nm.isEmpty()) {
                host.callJs("__toast('正在解压: " + esc(nm) + "')");
            }

            java.io.InputStream in = null;
            long n = -1;
            String err = "";
            try {
                in = host.getContentResolver().openInputStream(uri);
                if (in == null) {
                    host.callJs("__importErr('" + esc(kind) + "', '无法打开文件（权限被拒）')");
                    return;
                }
                if (isZip) {
                    n = host.zipEx.extract(in, dest, new ZipProgress(host));
                    if (n < 0) err = host.zipEx.lastError();
                } else {
                    n = host.importer.extractZstStream(in, dest, new ImportProgress(host));
                    if (n < 0) err = host.importer.lastError();
                }
            } catch (Throwable e) {
                err = e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
            }

            if (n >= 0) {
                host.importer.markImported(kind);
                host.callJs("__importOk('" + esc(kind) + "', " + n + ")");
            } else {
                if (err == null || err.isEmpty()) err = "解压失败（无错误信息）";
                host.callJs("__importErr('" + esc(kind) + "', '" + esc(err) + "')");
            }
            host.callJs("__refreshDataState()");
            host.callJs("__status(" + statusJson(host) + ")");
        }
    }

    static class ImportRunner implements Runnable {
        private final MainActivity host;
        private final java.util.ArrayList<Uri> uris;

        ImportRunner(MainActivity h, java.util.ArrayList<Uri> u) {
            host = h;
            uris = u;
        }

        public void run() {
            int ok = 0, skip = 0, fail = 0;
            StringBuilder errs = new StringBuilder();
            for (int i = 0; i < uris.size(); i++) {
                Uri u = uris.get(i);
                String name = displayName(host, u);
                String kind = kindOf(name);
                if (kind == null) { skip++; continue; }

                // 用目录内容判断，而不是只看标志文件 —— 上次半途失败的情况要能重来
                if (host.importer.hasContent(kind)) { skip++; continue; }

                host.callJs("__importErr('')");
                host.callJs("__toast('正在导入 " + esc(name) + "')");

                java.io.File dest = host.importer.targetFor(kind);
                java.io.InputStream in = null;
                long n;
                try {
                    in = host.getContentResolver().openInputStream(u);
                    if (in == null) {
                        fail++;
                        errs.append(name).append(": 无法打开文件").append('\n');
                        continue;
                    }
                    // 关键：流直接喂 zstd 的 stdin，不再复制到 cacheDir
                    n = host.importer.extractZstStream(in, dest, new ImportProgress(host));
                } catch (Exception e) {
                    n = -1;
                } finally {
                    if (in != null) try { in.close(); } catch (Exception ignored) {}
                }

                if (n >= 0) {
                    host.importer.markImported(kind);
                    ok++;
                } else {
                    fail++;
                    errs.append(name).append(": ").append(host.importer.lastError()).append('\n');
                }
            }
            try { host.launcher.forceExecAll(); } catch (Throwable ignored) { }
            host.callJs("__importDone(" + ok + "," + skip + "," + fail + ")");
            if (fail > 0) {
                host.callJs("__importErr('" + esc(errs.toString()) + "')");
                host.callJs("__toast('导入失败，原因见红色提示框', 5000)");
            } else {
                host.callJs("__importErr('')");
            }
            host.callJs("__status(" + statusJson(host) + ")");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;

        if (req == REQ_KIND) {
            android.net.Uri u = data.getData();
            if (u == null) return;
            final String k = pendingKind;
            if (k == null || k.isEmpty()) return;
            new Thread(new SingleRunner(this, k, u)).start();
            return;
        }

        if (req == REQ_LUA) {
            android.net.Uri u = data.getData();
            if (u == null) return;
            String nm = displayName(this, u);
            new Thread(new LuaRunner(this, u, nm)).start();
            return;
        }

        if (req != REQ_PICK) return;

        java.util.ArrayList<Uri> uris = new java.util.ArrayList<Uri>();
        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int i = 0; i < n; i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        new Thread(new ImportRunner(this, uris)).start();
    }

    /** 从 SAF Uri 取文件名 */
    static String displayName(MainActivity h, Uri u) {
        android.database.Cursor c = null;
        try {
            c = h.getContentResolver().query(u, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
        String s = u.getLastPathSegment();
        return s == null ? "unknown.bin" : s;
    }

    /** 按文件名判断包类型 */
    static String kindOf(String name) {
        if (name == null) return null;
        String n = name.toLowerCase();
        if (n.contains("rootfs")) return "rootfs";
        if (n.contains("db") && n.endsWith(".zst")) return "db";
        if (n.contains("data") && n.endsWith(".zst")) return "data";
        return null;
    }

    static boolean copyFromUri(MainActivity h, Uri u, java.io.File out) {
        java.io.InputStream in = null;
        java.io.FileOutputStream os = null;
        try {
            in = h.getContentResolver().openInputStream(u);
            if (in == null) return false;
            os = new java.io.FileOutputStream(out);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (os != null) try { os.close(); } catch (Exception ignored) {}
        }
    }

    /** 后台执行扫描，完成后回调 JS */
    /** 跑在 UI 线程：只负责起工作线程，本身立即返回 */
    static class ScanRunner implements Runnable {
        private final MainActivity host;
        ScanRunner(MainActivity h) { host = h; }
        public void run() {
            new Thread(new ScanWorker(host)).start();
        }
    }

    /** 真正做扫描的线程：不在 UI 线程上，不冻结界面 */
    static class ScanWorker implements Runnable {
        private final MainActivity host;
        ScanWorker(MainActivity h) { host = h; }
        public void run() {
            String json;
            try {
                json = host.bridge.scanLan();
            } catch (Exception e) {
                json = "{\"self\":\"\",\"hosts\":[],\"error\":\"扫描异常: " + esc(String.valueOf(e)) + "\"}";
            }
            host.callJs("__scanDone('" + esc(json) + "')");
        }
    }

    /** 拉起文件选择器选一个 .lua */
    static class LuaPicker implements Runnable {
        private final MainActivity host;
        LuaPicker(MainActivity h) { host = h; }
        public void run() {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                host.startActivityForResult(i, REQ_LUA);
            } catch (Exception e) {
                host.callJs("__toast('打开文件选择器失败')");
            }
        }
    }

    /** 把选中的 .lua 复制进 rootfs/root/wow/server/lua_scripts */
    static class LuaRunner implements Runnable {
        private final MainActivity host;
        private final android.net.Uri uri;
        private final String name;
        LuaRunner(MainActivity h, android.net.Uri u, String n) {
            host = h;
            uri = u;
            name = n;
        }
        public void run() {
            java.io.File dir = new java.io.File(host.launcher.getRootfs(),
                    "root/wow/server/lua_scripts");
            dir.mkdirs();
            String safe = (name == null || name.length() == 0) ? "imported.lua" : name;
            safe = safe.replace("/", "_").replace("\\", "_");
            if (safe.contains("..")) safe = safe.replace("..", "_");
            if (!safe.toLowerCase().endsWith(".lua")) safe = safe + ".lua";

            java.io.File out = new java.io.File(dir, safe);
            java.io.InputStream in = null;
            java.io.OutputStream os = null;
            boolean ok = false;
            long bytes = 0;
            try {
                in = host.getContentResolver().openInputStream(uri);
                os = new java.io.FileOutputStream(out);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    bytes += n;
                }
                ok = true;
            } catch (Exception ignored) {
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
                if (os != null) try { os.close(); } catch (Exception ignored) {}
            }
            if (!ok) out.delete();
            host.callJs("__luaDone(" + ok + ",'" + esc(safe) + "'," + bytes + ")");
        }
    }

    /** 扫一台主机的 3724 */
    static class ScanTask implements Runnable {
        private final String ip;
        private final java.util.List<String> hits;
        ScanTask(String ip, java.util.List<String> hits) {
            this.ip = ip;
            this.hits = hits;
        }
        public void run() {
            java.net.Socket s = new java.net.Socket();
            try {
                s.connect(new java.net.InetSocketAddress(ip, 3724), 250);
                hits.add(ip);
            } catch (Exception ignored) {
            } finally {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    static class AssetClient extends WebViewClient {
        private final MainActivity host;
        AssetClient(MainActivity h) { host = h; }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            String url = r.getUrl().toString();
            if (url.startsWith("file:///android_asset/")) {
                String p = url.substring("file:///android_asset/".length());
                if (p.isEmpty()) p = "index.html";
                return host.serve(p);
            }
            return null;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            return false;
        }
    }

    /** 字节数格式化 */
    static String fmtSize(long b) {
        if (b <= 0) return "0 MB";
        if (b >= 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.1f GB", b / 1073741824.0);
        return (b / 1048576L) + " MB";
    }
}
