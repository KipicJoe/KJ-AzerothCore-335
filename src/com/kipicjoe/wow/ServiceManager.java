package com.kipicjoe.wow;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * 三段式服务管理：mariadbd -> authserver -> worldserver
 *
 * 启动顺序有依赖：worldserver 启动即连 auth 库，DB 没就绪会直接退出。
 * 停止顺序反过来：先 SIGTERM worldserver（要存盘），再 authserver，最后 mariadbd。
 */
public class ServiceManager {

    public static final int ST_DOWN    = 0;
    public static final int ST_STARTING= 1;
    public static final int ST_UP      = 2;
    public static final int ST_ERROR   = 3;

    private final ProotLauncher launcher;
    private final File run;      // rootfs/run，放 pid 文件
    private final File logs;

    private Process dbProc, authProc, worldProc;

    /** 最近一次启动失败抓到的服务端输出，UI 直接展示 */
    public volatile String lastStartErr = "";
    /** 进程自身 stdout/stderr（proot 的报错在这里，不写进 mariadb.log） */
    private volatile StringBuilder procOut = new StringBuilder();
    private volatile Thread drainThread = null;

    static class Drain implements Runnable {
        private final java.io.InputStream in;
        private final StringBuilder sb;
        Drain(java.io.InputStream in, StringBuilder sb) { this.in = in; this.sb = sb; }
        public void run() {
            byte[] buf = new byte[2048];
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    synchronized (sb) {
                        if (sb.length() < 8000) sb.append(new String(buf, 0, n, "UTF-8"));
                    }
                }
            } catch (Throwable ignored) { }
        }
    }

    /** 在沙盒里跑一条命令，最多等 ms 毫秒，返回它自己说的话（这条用于诊断） */
    public String probe(String cmd, int ms) {
        Process p = null;
        StringBuilder sb = new StringBuilder();
        try {
            p = launcher.execInRootfs(cmd);
            final java.io.InputStream in = p.getInputStream();
            final StringBuilder buf = new StringBuilder();
            Thread t = new Thread(new Drain(in, buf), "probe-drain");
            t.setDaemon(true); t.start();
            boolean finished = p.waitFor(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!finished) { p.destroy(); sb.append("(超时 ").append(ms / 1000).append("s 未结束，已强杀) "); }
            try { t.join(1500); } catch (Throwable ignored) { }
            String o = buf.toString().trim();
            sb.append(o.length() == 0 ? "(无输出)" : o);
            if (sb.length() > 500) return sb.substring(0, 500);
            return sb.toString();
        } catch (Throwable e) {
            return "异常: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally { if (p != null) try { p.destroy(); } catch (Throwable ignored) { } }
    }

    /** 供登录页调用：把服务要用的目录先建好 */
    void prepareDirs2() {
        String[] dirs = { "root/wow/db/data", "root/wow/db/tmp", "root/wow/db/run",
                          "root/wow/data", "root/wow/server/logs", "root/wow/server/etc",
                          "root/wow/server/lua_scripts", "tmp", "dev", "proc", "sys" };
        StringBuilder sb = new StringBuilder();
        for (String d : dirs) {
            File f = new File(launcher.getRootfs(), d);
            if (!f.isDirectory() && !f.mkdirs()) sb.append(d).append(" ");
        }
        ev(sb.length() == 0 ? "目录      : 全部就绪" : "目录建不起来: " + sb);
    }

    /* ============================================================
     * 第 0 步：沙箱
     *
     * 11.3 及以前，ServerStarter 里写的是 `s.sandboxCheck();` —— 返回值直接丢掉，
     * 于是沙箱根本没起来也照样去拉 mariadbd，用户看到的永远是
     * 「[db] 启动失败」+「(无日志)」。沙箱必须是启动链的第一步，而且必须挡住后面两步。
     * 这里把它做成一个带步骤名的原子动作，失败时能说清楚卡在哪一步。
     * ============================================================ */

    /** Bootstrap 与「启动服务器」可能并发进来，解压 rootfs 必须串行 */
    private static final Object BOOT_LOCK = new Object();

    /**
     * 启动沙箱本体。
     * @return {ok, step, err}，ok 为 "1" 表示沙箱可执行且 proot 能带起 glibc 程序
     */
    public String[] bootSandbox() {
        synchronized (BOOT_LOCK) {
            String step = "安装运行时";
            try {
                if (!launcher.ensureBinaries())
                    return bootFail(step, "运行时二进制缺失：" + launcher.getLauncherErr());
                step = "检查空间";
                // env.zip 解出来约 130MB；手机上多半死在"空间不足"，
                // 不先说清楚就会表现为一句莫名的"解压失败"。
                // 只在确实需要解压时检查，已经铺好的机器不该被这条拦住。
                File shMark = new File(launcher.getRootfs(), "usr/bin/sh");
                if (!(shMark.isFile() && shMark.length() > 0)) {
                    long free = 0L;
                    try {
                        File p = launcher.getRootfs().getParentFile();
                        free = (p != null ? p : launcher.getRootfs()).getUsableSpace();
                    } catch (Throwable ignored) { }
                    if (free > 0L && free < 300L * 1024 * 1024) {
                        return bootFail(step, "内部存储可用空间只有 " + (free / 1048576L)
                                + "MB，解压沙箱至少要 300MB，先清理空间再启动");
                    }
                }
                step = "解压 rootfs";
                if (!launcher.ensureRootfsFromAsset())
                    return bootFail(step, "内置环境解压失败：" + launcher.getLauncherErr());
                step = "补可执行权限";
                launcher.forceExecAll();
                step = "铺服务端配置";
                try {
                    launcher.ensureMysqlAlias();
                    launcher.ensureOpenSsl();
                    {
                        File lf = new File(launcher.getRootfs(), "usr/lib/ossl-modules/legacy.so");
                        File cf = new File(launcher.getRootfs(), "root/wow/server/openssl.cnf");
                        ev("[sbx] openssl：legacy.so " + (lf.isFile() ? lf.length() + " B" : "缺失")
                         + "，openssl.cnf " + (cf.isFile() ? cf.length() + " B" : "缺失"));
                    }
                    launcher.ensureServerConfig();
                    launcher.overwriteConf("etc/authserver.conf");
                    launcher.overwriteConf("etc/worldserver.conf");
                    launcher.overwriteConf("etc/modules/playerbots.conf");
                    launcher.ensureModuleSqlDirs();
                    /* 旧的运行期 conf 可能把 SOAP 关着（或者 IP 写成 0.0.0.0），
                       那样世界服起来了 7878 也不监听，GM 页就永远连不上。
                       这里不看模板，直接写死三项。 */
                    launcher.forceConf("root/wow/server/etc/worldserver.conf", "SOAP.Enabled", "1");
                    launcher.forceConf("root/wow/server/etc/worldserver.conf", "SOAP.IP", "\"127.0.0.1\"");
                    launcher.forceConf("root/wow/server/etc/worldserver.conf", "SOAP.Port", "7878");
                } catch (Throwable t) {
                    ev("[sbx] 配置铺开异常（不阻断）：" + t);
                }
                step = "准备目录";
                prepareDirs2();
                step = "检查文件";
                if (!sandboxCheck())
                    return bootFail(step, "rootfs 里有 0 字节或缺失的文件，见上面清单");
                step = "探针 /bin/sh";
                String sh = probe("/bin/sh -c 'echo SBX_OK'", 20000);
                if (sh == null || sh.indexOf("SBX_OK") < 0)
                    return bootFail(step, "沙箱里跑不通 shell：" + sh);
                step = "探针 mariadbd";
                String mv = probe("/usr/sbin/mariadbd --version", 30000);
                if (mv == null || mv.indexOf("mariadbd") < 0)
                    ev("[sbx] 警告：mariadbd --version 没回话（" + mv + "），数据库那一步再看");
                ev("[sbx] 沙箱已启动：proot + glibc 可用");
                return new String[] { "1", "完成", "" };
            } catch (Throwable t) {
                return bootFail(step, t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
    }

    private String[] bootFail(String step, String err) {
        ev("[sbx] 失败于「" + step + "」：" + err);
        return new String[] { "0", step, err };
    }

    /**
     * 数据库能不能启动 —— 先看数据在不在。
     * 没有 root/wow/db/data/mysql 的话 mariadbd 必然秒退，
     * 与其等 90 秒超时再报「启动失败」，不如立刻说清楚是数据没导入。
     * @return 空串表示没问题，否则是给人看的原因
     */
    public String dbDataMissingReason() {
        File d = new File(launcher.getRootfs(), "root/wow/db/data");
        if (!d.isDirectory()) return "数据库数据未导入：root/wow/db/data 不存在。先到「数据库」页导入 db 数据包。";
        if (!new File(d, "mysql").isDirectory())
            return "数据库数据未导入：root/wow/db/data 里没有 mysql 库。先到「数据库」页导入 db 数据包。";
        if (!new File(d, "ibdata1").isFile())
            ev("[db] 注意：datadir 里没有 ibdata1，可能是 file-per-table 布局或数据没解完");
        return "";
    }

    /** 第一步：确认沙盒本体在（proot + rootfs + shell + 服务器二进制） */
    boolean sandboxCheck() {
        File rfs = launcher.getRootfs();
        ev("── 第1步：检查沙盒 ──");
        ev("rootfs      : " + rfs.getAbsolutePath() + "  存在=" + rfs.isDirectory());
        File lib = new File(launcher.nativeLibDir());
        File proot = new File(lib, "libproot.so");
        File loader = new File(lib, "libproot_loader.so");
        ev("nativeLib   : " + lib.getAbsolutePath());
        ev("proot       : " + proot.length() + " B  存在=" + proot.isFile());
        ev("proot loader: " + loader.length() + " B  存在=" + loader.isFile());

        boolean ok = true;
        String[] need = { "bin/sh", "usr/sbin/mariadbd", "usr/bin/mariadbd",
                          "usr/bin/authserver", "usr/bin/worldserver" };
        for (String rel : need) {
            File f = new File(rfs, rel);
            String mode;
            try { mode = Integer.toOctalString(android.system.Os.stat(f.getAbsolutePath()).st_mode & 07777); }
            catch (Throwable t) { mode = "无"; }
            ev("  /" + rel + "  " + f.length() + " B  权限 " + mode);
            if (rel.equals("usr/bin/mariadbd")) continue;   // 与 usr/sbin 二选一即可
            if (!f.isFile() || f.length() == 0) ok = false;
        }
        if (!new File(rfs, "usr/sbin/mariadbd").isFile() && !new File(rfs, "usr/bin/mariadbd").isFile()) ok = false;
        File ul = new File(rfs, "usr/lib");
        int libs = ul.isDirectory() ? (ul.list() == null ? 0 : ul.list().length) : 0;
        ev("usr/lib     : " + libs + " 个");
        ev("沙盒检查    : " + (ok ? "通过" : "不通过（上面有 0 字节或缺失的文件）"));
        return ok;
    }

    private File nativeLib() { return new File(launcher.getRootfs().getParentFile().getParentFile(), "lib"); }

    /** 启动事件流水：全部落进 start.log，界面直接读这个文件 */
    void ev(String m) {
        try {
            java.io.File f = new java.io.File(launcher.getRootfs().getParentFile(), "start.log");
            java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("HH:mm:ss");
            java.io.PrintWriter w = new java.io.PrintWriter(
                    new java.io.OutputStreamWriter(new java.io.FileOutputStream(f, true), "UTF-8"));
            w.println(df.format(new java.util.Date()) + "  " + m);
            w.close();
        } catch (Throwable ignored) { }
    }

    /** 起进程并开始收它的输出 */
    /** 把子进程输出同时写进 procOut 与日志文件（不依赖沙盒内 shell 重定向） */
    static class Pump implements Runnable {
        private final java.io.InputStream in;
        private final StringBuilder sb;
        private final File f;
        Pump(java.io.InputStream in, StringBuilder sb, File f) { this.in = in; this.sb = sb; this.f = f; }
        public void run() {
            byte[] b = new byte[2048];
            int n;
            java.io.FileOutputStream fo = null;
            try { if (f != null) { File d = f.getParentFile(); if (d != null && !d.exists()) d.mkdirs(); fo = new java.io.FileOutputStream(f, false); } }
            catch (Throwable t) { }
            try {
                while ((n = in.read(b)) > 0) {
                    synchronized (sb) { if (sb.length() < 8000) sb.append(new String(b, 0, n, "UTF-8")); }
                    if (fo != null) { try { fo.write(b, 0, n); fo.flush(); } catch (Throwable t) { } }
                }
            } catch (Throwable t) { }
            try { if (fo != null) fo.close(); } catch (Throwable t) { }
        }
    }

    private Process launch(String cmd, File logF) {
        if (drainThread != null) { try { drainThread.interrupt(); } catch (Throwable ignored) { } }
        procOut = new StringBuilder();
        ev("launch: " + (cmd.length() > 160 ? cmd.substring(0, 160) + "..." : cmd));
        Process p;
        try {
            p = launcher.execInRootfs(cmd);
        } catch (Throwable e) {
            synchronized (procOut) { procOut.append("起不来进程: ").append(e.toString()); }
            return null;
        }
        if (p == null) { ev("launch 失败：进程为 null"); return null; }
        ev("进程已启动");
        Thread t = new Thread(new Pump(p.getInputStream(), procOut, logF), "pump");
        t.setDaemon(true);
        t.start();
        drainThread = t;
        return p;
    }

    /** 失败时把「日志文件」和「进程输出」拼在一起，永远返回非空串 */
    private String failMsg(String key, int lines) {
        String t = "";
        try { t = tailKey(key, lines); } catch (Throwable ignored) { }
        String o;
        synchronized (procOut) { o = procOut.toString().trim(); }
        StringBuilder b = new StringBuilder();
        b.append("[").append(key).append("] 启动失败\n");
        b.append("---- 日志文件 ----\n");
        b.append(t == null || t.trim().length() == 0 ? "(空，日志没写出来)" : t.trim()).append("\n");
        b.append("---- 进程输出(proot/系统) ----\n");
        b.append(o.length() == 0 ? "(空)" : o);
        String msg = b.toString();
        ev("FAIL " + key + ": " + msg.replace("\n", " | "));
        // 落盘：JS 那条链路再出问题，也能在下次打开时读到
        try {
            java.io.File f = new java.io.File(launcher.getRootfs().getParentFile(), "last_error.txt");
            java.io.PrintWriter w = new java.io.PrintWriter(
                    new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8"));
            w.print(msg); w.close();
        } catch (Throwable ignored) { }
        return msg;
    }
    /** 最近一次 realmlist 同步结果 */
    public volatile String lastRealm = "";

    /** 数据库是否对局域网开放；false = 只听 127.0.0.1 */
    private boolean dbExpose = false;

    /** 日志保留小时数 */
    public static final int LOG_KEEP_HOURS = 50;

    public void setDbExpose(boolean v) { dbExpose = v; }
    public boolean isDbExpose() { return dbExpose; }

    public ServiceManager(Context c, ProotLauncher l) {
        launcher = l;
        run  = new File(l.getRootfs(), "run");
        // 日志目录必须是服务端真正写的那一个。
        // 11.3 及以前这里是 rootfs/logs，而 launch() 写的是
        // rootfs/root/wow/server/logs/*.log —— tail() 永远读不到文件，
        // 界面就永远显示「(无日志)」，把 mariadbd 的真实报错全吞掉了。
        logs = new File(l.getRootfs(), "root/wow/server/logs");
        run.mkdirs();
        logs.mkdirs();
    }

    /** 端口探测：走 /proc/net/tcp 读十六进制（不依赖 netcat） */
    /**
     * 端口是否处于 LISTEN。
     *
     * 只看 /proc/net/tcp 会误判 —— Android 上这张表包含整机所有进程的监听，
     * 而我们需要的是「本 App 沙箱内起的服务」。所以这里只做快速预筛，
     * 真正的判定交给 pidOf()（见 isDbUp 等）。
     */
    /** 先真连一次（Android 10+ 会屏蔽 /proc/net/tcp，只靠读表必然误判） */
    public static boolean portOpen(int port) {
        if (tcpConnect("127.0.0.1", port, 400)) return true;
        return portOpenIn("/proc/net/tcp", port) || portOpenIn("/proc/net/tcp6", port);
    }

    static boolean tcpConnect(String host, int port, int ms) {
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress(host, port), ms);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable t) { }
        }
    }

    private static boolean portOpenIn(String path, int port) {
        RandomAccessFile f = null;
        try {
            f = new RandomAccessFile(path, "r");
            String line;
            f.readLine();
            String hex = String.format(":%04X", port);
            while ((line = f.readLine()) != null) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 4) continue;
                // p[1]=local_address  p[3]=st，0A 才是 LISTEN
                if (p[1].endsWith(hex) && "0A".equals(p[3])) return true;
            }
        } catch (Exception ignored) {
        } finally {
            if (f != null) try { f.close(); } catch (Exception ignored) {}
        }
        return false;
    }

    /**
     * 沙箱内某个进程是否活着。
     * 用 pidof —— toybox 自带，比 /proc 扫描可靠，且只认沙箱 namespace 里的进程。
     */
    public boolean pidOf(String name) {
        return !findPids(name).isEmpty();
    }

    /** 清理上次运行遗留的孤儿进程（App 重装后沙箱进程不会自动退出） */
    public void killOrphans() {
        // 原来用 pkill，但 rootfs 里没有 pkill —— 从未真正执行过。
        // 上一版残留的 mariadbd 一直持有 aria_log_control 的文件锁，
        // 新实例因此报 "Can't lock aria control file ... error: 11"。
        killAll(4000, "mariadbd", "authserver", "worldserver", "libproot.so");
    }

    public static boolean portOpenFallback(int port) {
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (s != null) try { s.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * 三个服务是否真的在跑。
     *
     * 必须双条件：进程存在 AND 端口 LISTEN。
     * 只看端口会被整机监听误判（用户实测：什么都没导入，界面上数据库和认证服却显示「运行中」，
     * 那是上一版 APK 遗留的孤儿进程占着 3306/3724）。
     */
    // 双条件：沙箱内真有这个进程，且端口真的在听。
    // 只看端口会把上一版遗留的孤儿进程误判成"运行中"（这正是 3.x 时的假绿灯）。
    public boolean isDbUp()    { return !findPids("mariadbd").isEmpty()    && portOpen(3306); }
    public boolean isAuthUp()  { return !findPids("authserver").isEmpty()  && portOpen(3724); }
    public boolean isWorldUp() { return !findPids("worldserver").isEmpty() && portOpen(8085); }

    /** 启动数据库，等到 3306 可连 */
    public boolean startDb(int timeoutMs) {
        if (isDbUp()) return true;
        try {
            // 关键：先把可能还活着的老 mariadbd 杀干净并等锁释放，
            // 否则新实例会报 "Can't lock aria control file ... error: 11" 并重试 30 秒。
            launcher.enforceExec();     // 服务启动前再补一次，防止导入后没重启 App
            killAll(4000, "mariadbd");
            prepareDirs();
            try { Thread.sleep(600); } catch (Throwable ignored) { }
            String cmd = "exec /usr/sbin/mariadbd --datadir=/root/wow/db/data "
                       + "--tmpdir=/root/wow/db/tmp "
                       + "--socket=/root/wow/db/run/mysqld.sock --port=3306 "
                       + "--bind-address=" + (dbExpose ? "0.0.0.0" : "127.0.0.1") + " "
                       + "--user=root --skip-name-resolve --innodb-use-native-aio=0 --innodb-buffer-pool-size=128M "
                       + "--innodb-buffer-pool-load-at-startup=0 --innodb-fast-shutdown=0 "
                      ;
            dbProc = launch(cmd, new File(launcher.getRootfs(), "root/wow/server/logs/mariadb.log"));
            long end = System.currentTimeMillis() + timeoutMs;
            long lastTick = 0;
            while (System.currentTimeMillis() < end) {
                if (isDbUp()) { ev("[db] 3306 已就绪"); return true; }
                if (dbProc != null && !dbProc.isAlive()) { ev("mariadbd 已退出"); lastStartErr = failMsg("db", 12); break; }
                long now = System.currentTimeMillis();
                if (now - lastTick > 15000) {           // 每 15 秒报一次进度，不再静默
                    lastTick = now;
                    String tail = tailKey("db", 1);
                    String po = procOut == null ? "" : procOut.toString().trim();
                    if (po.length() > 300) po = po.substring(po.length() - 300);
                    ev("[db] 等待 3306 … " + ((now - (end - timeoutMs)) / 1000) + "s"
                       + (tail != null && tail.length() > 0 ? " | 日志:" + tail.trim()
                          : " | 无日志" + (po.length() > 0 ? " | proot:" + po : "")));
                }
                Thread.sleep(500);
            }
            if (!isDbUp()) {                        // 超时也要留证据，不能空手返回
                ev("mariadbd 600 秒内没监听 3306");
                lastStartErr = failMsg("db", 20);
            }
        } catch (Exception ignored) {}
        return isDbUp();
    }

    /** 启动认证服，等到 3724 可连 */
    /**
     * 启动认证服之前，把 realmlist.address 改成手机当前的局域网 IP。
     *
     * 为什么必须有：acore_auth.realmlist 是随 db.zip 一起带过来的快照，
     * 里面的 address 是打包那台机器的地址。手机换了网络之后，
     * 客户端拿到的就是这个过期地址，表现是「能登录、进不去世界」。
     * 开发机上是靠手动跑 update-realm.sh 解决的，APK 里必须自己写。
     */
    public String syncRealm(String ip) {
        if (ip == null || ip.length() == 0) return "跳过：取不到本机 IP";
        String sql = "UPDATE realmlist SET address='" + ip + "', localAddress='" + ip
                   + "', port=8085, gamebuild=12340 WHERE id=1;";
        try {
            // ServiceManager 自己没有 DbHelper，按需建一个（它只持有 launcher 引用，很轻）
            boolean ok = new DbHelper(launcher).update("acore_auth", sql);
            return ok ? ("realmlist → " + ip + ":8085") : "realmlist 写入失败（mariadb 客户端返回非 0）";
        } catch (Throwable t) {
            return "realmlist 写入异常: " + t.getMessage();
        }
    }

    public boolean startAuth(int timeoutMs) {
        if (isAuthUp()) return true;
        try {
            prepareDirs();
            String cmd = "cd /root/wow/server && exec /usr/bin/authserver -c etc/authserver.conf "
                      ;
            authProc = launch(cmd, new File(launcher.getRootfs(), "root/wow/server/logs/auth.log"));
            long end = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < end) {
                if (isAuthUp()) return true;
                if (authProc != null && !authProc.isAlive()) { lastStartErr = failMsg("auth", 12); break; }
                Thread.sleep(500);
            }
        } catch (Exception ignored) {}
        return isAuthUp();
    }

    /** 启动世界服，等到 8085 可连（地图加载约 50s） */
    public boolean startWorld(int timeoutMs) {
        if (isWorldUp()) return true;
        try {
            prepareDirs();
            String cmd = "cd /root/wow/server && exec /usr/bin/worldserver -c etc/worldserver.conf "
                      ;
            worldProc = launch(cmd, new File(launcher.getRootfs(), "root/wow/server/logs/world.log"));
            long end = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < end) {
                if (isWorldUp()) return true;
                if (worldProc != null && !worldProc.isAlive()) { lastStartErr = failMsg("world", 15); break; }
                Thread.sleep(1000);
            }
        } catch (Exception ignored) {}
        return isWorldUp();
    }

    /** 反序停止：world -> auth -> db */
    /**
     * 在线玩家数。AzerothCore 用 characters.online=1 标记在线，这个值是权威的。
     * 查不到就当 0 返回 —— 停服流程不能因为一次查询失败就永远卡住。
     */
    /**
     * IP 诊断：把「本机地址 / realmlist 里写的地址 / 端口监听」三处摆在一起比。
     * 客户端连不上世界的绝大多数情况，就是 realmlist.address 和本机地址对不上。
     */
    public String diagIp(String ip) {
        StringBuilder b = new StringBuilder();
        b.append("=== IP 诊断 ===\n");
        b.append("本机 IPv4        : ").append(ip == null || ip.length() == 0 ? "未取到" : ip).append("\n");
        b.append("\n");

        String addr = null, local = null, port = null, build = null;
        boolean dbUp = portOpen(3306);
        if (!dbUp) {
            b.append("realmlist            : 读不到（数据库没启动，3306 未监听）\n");
            b.append("                      先点「启动服务器」，再回来点这个诊断\n");
            b.append("\n");
            b.append("3306 数据库          : 未监听\n");
            b.append("3724 认证服          : ").append(portOpen(3724) ? "监听中" : "未监听").append("\n");
            b.append("8085 世界服          : ").append(portOpen(8085) ? "监听中" : "未监听").append("\n");
            b.append("\n");
            b.append("客户端 realmlist.wtf 应填: ").append(ip == null || ip.length() == 0 ? "(先取到本机 IP)" : ip).append("\n");
            return b.toString();
        }
        try {
            DbHelper d = new DbHelper(launcher);
            addr  = d.scalar("acore_auth", "SELECT address FROM realmlist WHERE id=1;");
            local = d.scalar("acore_auth", "SELECT localAddress FROM realmlist WHERE id=1;");
            port  = d.scalar("acore_auth", "SELECT port FROM realmlist WHERE id=1;");
            build = d.scalar("acore_auth", "SELECT gamebuild FROM realmlist WHERE id=1;");
        } catch (Throwable t) {
            b.append("查库失败         : ").append(t.getMessage()).append("\n");
        }
        b.append("realmlist.address    : ").append(addr == null ? "(查不到，数据库可能没起)" : addr).append("\n");
        b.append("realmlist.localAddress: ").append(local == null ? "-" : local).append("\n");
        b.append("realmlist.port       : ").append(port == null ? "-" : port).append("\n");
        b.append("realmlist.gamebuild  : ").append(build == null ? "-" : build).append("\n");
        b.append("\n");

        boolean same = addr != null && ip != null && addr.trim().equals(ip.trim());
        b.append("地址一致性       : ").append(same ? "[OK] 一致，客户端能连上" : "[!!] 不一致，客户端会连到旧地址").append("\n");
        if (!same && addr != null && ip != null && ip.length() > 0) {
            b.append("                  建议：点一次「重」重启服务器，会把 realmlist 刷成当前 IP\n");
        }
        b.append("\n");
        b.append("3306 数据库      : ").append(portOpen(3306) ? "监听中" : "未监听").append("\n");
        b.append("3724 认证服      : ").append(portOpen(3724) ? "监听中" : "未监听").append("\n");
        b.append("8085 世界服      : ").append(portOpen(8085) ? "监听中" : "未监听").append("\n");
        b.append("\n");
        b.append("配置目录         : /root/wow/server/etc\n");
        b.append("配置里的绑定     : BindIP=0.0.0.0（对外可连），数据库连接走 127.0.0.1 回环\n");
        b.append("客户端 realmlist.wtf 应填: ").append(ip == null || ip.length() == 0 ? "(先取到本机 IP)" : ip).append("\n");
        return b.toString();
    }

    public int onlineCount() {
        try {
            String v = new DbHelper(launcher).scalar("acore_characters",
                    "SELECT COUNT(*) FROM characters WHERE online=1;");
            if (v == null) return 0;
            return Integer.parseInt(v.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 在线角色里有多少是 mod-playerbots 的机器人。
     * 机器人也是真角色、online=1，所以「20 人在线」往往全是机器人 —— 界面要能区分，
     * 否则用户会以为有人在玩，还担心停服会踢人。
     */
    public int onlineBots() {
        try {
            DbHelper db = new DbHelper(launcher);
            String ids = db.query("acore_auth",
                "SELECT id FROM account WHERE username LIKE 'RNDBOT%' OR username LIKE 'BOT%';");
            if (ids == null || ids.trim().isEmpty()) return 0;
            StringBuilder in = new StringBuilder();
            for (String l : ids.split("\n")) {
                l = l.trim();
                if (l.length() == 0) continue;
                if (in.length() > 0) in.append(',');
                in.append(l);
            }
            if (in.length() == 0) return 0;
            String v = db.scalar("acore_characters",
                "SELECT COUNT(*) FROM characters WHERE online=1 AND account IN (" + in + ");");
            return v == null ? 0 : Integer.parseInt(v.trim());
        } catch (Throwable t) { return 0; }
    }

    public void stopAll() {
        // 原来靠 pkill，rootfs 里没有这个命令，所以根本没停过。
        // 反序：world(存盘 6s) -> auth(3s) -> db(4s)，再 KILL 兜底。
        killPids(findPids("worldserver"), 15);
        waitGone("worldserver", 6000);
        killPids(findPids("authserver"), 15);
        waitGone("authserver", 3000);
        killPids(findPids("mariadbd"), 15);
        waitGone("mariadbd", 4000);
        killAll(2000, "worldserver", "authserver", "mariadbd", "libproot.so");
    }

    private void waitGone(String key, int ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (findPids(key).isEmpty()) return;
            try { Thread.sleep(150); } catch (Throwable ignored) { }
        }
    }

    /** 健康检查，DB 挂了就重启（accept 崩坏自愈） */
    public boolean checkDbHealth() {
        if (isDbUp()) return true;
        stopNamed("mariadbd");
        return startDb(30000);
    }

    public void stopNamed(String name) {
        killAll(3000, name);
    }

    /**
     * 这行是不是噪音。
     *
     * bot 的 RPG 日志（做任务、随机传送、复活、排战场）一秒钟几十条，
     * 会把真正有用的启动信息和报错冲走；Eluna 每次脚本回调也打一行。
     * 两类都滤掉，出错关键字单独放行。
     */
    private static boolean isNoise(String line) {
        // 出错行永远保留
        if (line.contains("ERROR") || line.contains("FATAL")
                || line.contains("Warning") || line.contains("worldserver-daemon")
                || line.contains("World Initialized") || line.contains("logged in")
                || line.contains("DatabasePool")) {
            return false;
        }
        if (line.indexOf("[New RPG]") >= 0) return true;
        if (line.indexOf("Random teleporting bot") >= 0) return true;
        if (line.indexOf("[Playerbot]") >= 0) return true;
        if (line.indexOf("Playerbots:") >= 0) return true;
        if (line.indexOf("auto released") >= 0) return true;
        if (line.indexOf("releases spirit") >= 0) return true;
        if (line.indexOf("revives at spirit healer") >= 0) return true;
        if (line.indexOf("BG Queue check") >= 0) return true;
        if (line.indexOf("LFG Queue check") >= 0) return true;
        if (line.indexOf("bot ") >= 0 && line.indexOf("select random grind") >= 0) return true;
        if (line.indexOf("[Eluna]") >= 0) return true;
        if (line.indexOf("Eluna:") >= 0) return true;
        return false;
    }

    /**
     * 删除超过 hours 小时的日志文件。
     * 返回删除的文件数。
     */
    public int cleanLogs(int hours) {
        if (hours <= 0) hours = LOG_KEEP_HOURS;
        long cutoff = System.currentTimeMillis() - (long) hours * 3600_000L;
        int n = 0;
        File[] fs = logs.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (!f.isFile()) continue;
            if (f.lastModified() < cutoff) {
                if (f.delete()) n++;
            }
        }
        return n;
    }

    /** 只在启动时自动清一次，避免每次开界面都扫盘 */
    public int autoClean() {
        return cleanLogs(LOG_KEEP_HOURS);
    }

    /** 读日志尾部（已滤掉 bot 与 Eluna 噪音） */
    /** 键名 → 真实日志文件名 */
    public String tailKey(String key, int lines) {
        String f = "world.log";
        if ("db".equals(key)) f = "mariadb.log";
        else if ("auth".equals(key)) f = "auth.log";
        else if ("world".equals(key)) f = "world.log";
        return tail(f, lines);
    }

    /** 兼容旧版本遗留的 rootfs/logs，新路径没有文件时回退过去看一眼 */
    private File logFile(String logName) {
        File f = new File(logs, logName);
        if (f.isFile() && f.length() > 0) return f;
        File old = new File(launcher.getRootfs(), "logs/" + logName);
        if (old.isFile() && old.length() > 0) return old;
        return f;
    }

    /** 日志目录（界面显示用） */
    public String logDirPath() { return logs.getAbsolutePath(); }

    /** 日志文件名归一：界面可能传 'worldserver' / 'db' / 'world.log' 三种写法 */
    private static String logFileName(String n) {
        if (n == null || n.trim().length() == 0) return "world.log";
        n = n.trim();
        if (n.indexOf('.') > 0) return n;
        if ("db".equals(n) || "mariadbd".equals(n) || "mysql".equals(n) || "mariadb".equals(n)) return "mariadb.log";
        if ("auth".equals(n) || "authserver".equals(n)) return "auth.log";
        if ("world".equals(n) || "worldserver".equals(n)) return "world.log";
        return n + ".log";
    }

    public String tail(String logName, int lines) {
        logName = logFileName(logName);
        StringBuilder sb = new StringBuilder();
        java.io.BufferedReader r = null;
        try {
            File f = logFile(logName);
            if (!f.exists()) return "(无日志)";
            r = new java.io.BufferedReader(new java.io.FileReader(f));
            List<String> ring = new ArrayList<String>();
            String line;
            while ((line = r.readLine()) != null) {
                if (isNoise(line)) continue;
                ring.add(line);
                if (ring.size() > lines) ring.remove(0);
            }
            for (String s : ring) sb.append(s).append('\n');
        } catch (Exception e) {
            return "ERR: " + e.getMessage();
        } finally {
            if (r != null) try { r.close(); } catch (IOException ignored) {}
        }
        return sb.toString();
    }

    /** 直接跑 mariadbd（不带 &），抓它头几秒的真实输出，用于诊断起不来的原因 */
    public String diagDb(int seconds) {
        StringBuilder sb = new StringBuilder();
        Process p = null;
        try {
            // 关键：先把可能还活着的老 mariadbd 杀干净并等锁释放，
            // 否则新实例会报 "Can't lock aria control file ... error: 11" 并重试 30 秒。
            launcher.enforceExec();     // 服务启动前再补一次，防止导入后没重启 App
            killAll(4000, "mariadbd");
            prepareDirs();
            try { Thread.sleep(600); } catch (Throwable ignored) { }
            String cmd = "exec /usr/sbin/mariadbd --datadir=/root/wow/db/data "
                       + "--tmpdir=/root/wow/db/tmp "
                       + "--socket=/root/wow/db/run/mysqld.sock --port=3306 "
                       + "--user=root --skip-name-resolve --innodb-use-native-aio=0 "
                       + "--innodb-buffer-pool-size=128M 2>&1";
            p = launcher.execInRootfs(cmd);
            StringBuilder buf = new StringBuilder();
            Thread t = new Thread(new DiagReader(p.getInputStream(), buf));
            t.start();
            Thread.sleep(seconds * 1000L);
            try { p.destroy(); } catch (Throwable ignored) { }
            t.join(2000);
            sb.append(buf);
        } catch (Throwable e) {
            sb.append("diag 异常: ").append(e);
        } finally {
            try { if (p != null) p.destroy(); } catch (Throwable ignored) { }
        }
        if (sb.length() == 0) sb.append("(无输出 —— 进程没有任何 stderr/stdout 就退出了)");
        return sb.toString();
    }
    /** d8 8.2.2 处理匿名 Runnable 会崩，所有 reader 必须是具名 static 类 */
    static class DiagReader implements Runnable {
        private final java.io.InputStream in;
        private final StringBuilder buf;
        DiagReader(java.io.InputStream in, StringBuilder buf) { this.in = in; this.buf = buf; }
        public void run() {
            try {
                byte[] b = new byte[4096];
                int r;
                while ((r = in.read(b)) > 0) {
                    buf.append(new String(b, 0, r));
                    if (buf.length() > 12000) break;
                }
            } catch (Throwable ignored) { }
        }
    }
    /**
     * rootfs 里没有 coreutils —— mkdir/rm 都不存在（诊断输出第一行就是
     * "/bin/sh: 1: mkdir: not found"）。所以目录准备一律在 Java 侧做。
     */
    private void prepareDirs() {
        java.io.File r = launcher.getRootfs();
        for (String d : new String[]{
                "root/wow/db/run", "root/wow/db/tmp", "root/wow/server/logs",
                "root/wow/server/etc", "root/wow/server/lua_scripts", "tmp" }) {
            try { new java.io.File(r, d).mkdirs(); } catch (Throwable ignored) { }
        }
        for (String f : new String[]{
                "root/wow/db/data/ibtmp1", "root/wow/db/run/mysqld.sock",
                "root/wow/db/run/mysqld.sock.lock" }) {
            try {
                java.io.File x = new java.io.File(r, f);
                if (x.exists()) x.delete();
            } catch (Throwable ignored) { }
        }
    }
    /* ============================================================
     * rootfs 里只有 10 个可执行文件：
     *   authserver worldserver mariadbd mariadb mariadb-install-db
     *   mariadb-upgrade mariadb-admin mysqld_safe dash sh
     * 没有 pidof / pkill / kill / ps / mkdir / rm / tail / uname / ls。
     * 所以一切「进程管理」和「目录准备」都必须用 Java 原生 API，
     * 不能再靠 shell 命令，否则就是静默失败。
     * ============================================================ */

    /** 读 /proc/<pid>/cmdline，失败返回空串 */
    private String readCmdline(java.io.File procDir) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(new java.io.File(procDir, "cmdline"));
            byte[] b = new byte[512];
            int r = in.read(b);
            if (r <= 0) return "";
            StringBuilder sb = new StringBuilder(r);
            for (int i = 0; i < r; i++) {
                char c = (char) (b[i] & 0xFF);
                sb.append(c == 0 ? ' ' : c);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }

    /** 扫描 /proc，返回 cmdline 含任一关键字的 pid（排除自己） */
    public java.util.List<Integer> findPids(String... keys) {
        java.util.List<Integer> out = new java.util.ArrayList<Integer>();
        int self = android.os.Process.myPid();
        java.io.File[] ps = new java.io.File("/proc").listFiles();
        if (ps == null) return out;
        for (int i = 0; i < ps.length; i++) {
            String n = ps[i].getName();
            if (n.isEmpty() || !Character.isDigit(n.charAt(0))) continue;
            int pid;
            try { pid = Integer.parseInt(n); } catch (Throwable t) { continue; }
            if (pid == self) continue;
            String cmd = readCmdline(ps[i]);
            if (cmd.length() == 0) continue;
            for (int k = 0; k < keys.length; k++) {
                if (cmd.contains(keys[k])) { out.add(Integer.valueOf(pid)); break; }
            }
        }
        return out;
    }

    /** 直接 kill（signal 9 = KILL，15 = TERM） */
    private int killPids(java.util.List<Integer> pids, int sig) {
        int n = 0;
        for (int i = 0; i < pids.size(); i++) {
            try {
                android.system.Os.kill(pids.get(i).intValue(), sig);
                n++;
            } catch (Throwable ignored) { }
        }
        return n;
    }

    /** 杀光所有匹配的进程，并等到它们真的消失（最多 waitMs） */
    public int killAll(int waitMs, String... keys) {
        java.util.List<Integer> pids = findPids(keys);
        if (pids.isEmpty()) return 0;
        killPids(pids, 9);
        long end = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < end) {
            if (findPids(keys).isEmpty()) break;
            try { Thread.sleep(150); } catch (Throwable ignored) { }
        }
        java.util.List<Integer> left = findPids(keys);
        if (!left.isEmpty()) killPids(left, 9);
        return pids.size();
    }

    /** 当前残留的服务端进程数（自检用） */
    public int countResidual() {
        return findPids("mariadbd", "authserver", "worldserver", "libproot.so").size();
    }
    /* ===================== 三项完整性诊断 =====================
     * 全部走 java.io.File / FileInputStream，不依赖 rootfs 里的任何命令。
     * 每项都给「实测值 / 期望值 / 判定」，避免再出现"看着像正常"的误判。
     * ========================================================= */

    /** 递归数文件，超过 cap 就停（大目录不需要精确到最后） */
    private int countTree(java.io.File d, int cap, int depth) {
        if (d == null || depth > 8 || !d.isDirectory()) return 0;
        java.io.File[] kids = d.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (int i = 0; i < kids.length; i++) {
            if (kids[i].isDirectory()) n += countTree(kids[i], cap, depth + 1);
            else n++;
            if (n >= cap) return cap;
        }
        return n;
    }

    private long sizeOf(java.io.File f) {
        try { return f.exists() ? f.length() : -1L; } catch (Throwable t) { return -1L; }
    }

    /** 一行判定 */
    private void chk(StringBuilder sb, String label, String actual, String expect, boolean ok) {
        sb.append(ok ? "  [OK]   " : "  [!!]   ")
          .append(label);
        int pad = 22 - label.length();
        for (int i = 0; i < pad; i++) sb.append(' ');
        sb.append(actual);
        if (expect.length() > 0) sb.append("   (期望 ").append(expect).append(')');
        sb.append('\n');
    }

    /** 从 assets/manifest 读一份清单；读不到就返回空表（不阻断其它检查） */
    private java.util.List<String> loadManifest(android.content.res.AssetManager am, String name) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        if (am == null) return out;
        java.io.BufferedReader br = null;
        try {
            br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(am.open("manifest/" + name), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.length() > 0) out.add(line);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) { }
        }
        return out;
    }

    /** 单项文件：存在？够大？可执行？返回 1 表示有问题 */
    private int one(StringBuilder sb, String block, java.io.File f, String showPath,
                    long minSize, boolean needExec, int[] acc) {
        boolean ok = f.exists() && f.length() >= minSize;
        int mode = f.exists() ? launcher.modeOf(f.getAbsolutePath()) : -1;
        String modeStr = mode < 0 ? "?" : ("0" + Integer.toOctalString(mode));
        String why = "";
        if (!f.exists()) why = "缺失";
        else if (f.length() < minSize) why = "不完整";
        else if (needExec && ((mode & 0111) == 0)) { ok = false; why = "无执行权限"; }
        sb.append(ok ? "  [OK]   " : "  [!!]   ").append(block).append("  ");
        if (ok) {
            sb.append(showPath).append("  ").append(f.length()).append(" B");
            if (needExec) sb.append("  权限 ").append(modeStr);
        } else {
            sb.append("缺 ").append(showPath).append("  → ").append(why);
            if (f.exists()) sb.append("（实际 ").append(f.length()).append(" B，权限 ").append(modeStr).append("）");
        }
        sb.append('\n');
        if (acc != null) { acc[0]++; if (!ok) acc[1]++; }
        return ok ? 0 : 1;
    }

    /** 清单比对：逐条查在不在，缺的按名字列出来。返回缺失个数 */
    private int againstManifest(StringBuilder sb, String block, java.io.File base,
                                android.content.res.AssetManager am, String manifestName,
                                String showPrefix, int[] acc) {
        java.util.List<String> list = loadManifest(am, manifestName);
        if (list.isEmpty()) {
            sb.append("  [--]   ").append(block).append("  清单未内置，跳过逐个点名\n");
            return 0;
        }
        java.util.ArrayList<String> miss = new java.util.ArrayList<String>();
        for (int i = 0; i < list.size(); i++) {
            if (!new java.io.File(base, list.get(i)).exists()) miss.add(list.get(i));
        }
        int total = list.size();
        int good = total - miss.size();
        sb.append(miss.isEmpty() ? "  [OK]   " : "  [!!]   ").append(block).append("  ")
          .append("实有 ").append(good).append(" / 应有 ").append(total);
        if (!miss.isEmpty()) sb.append("，缺 ").append(miss.size()).append(" 个");
        sb.append('\n');
        int shown = 0;
        for (int i = 0; i < miss.size() && shown < 40; i++, shown++) {
            sb.append("         MISSING: ").append(showPrefix).append(miss.get(i)).append('\n');
        }
        if (miss.size() > shown) {
            sb.append("         …… 其余 ").append(miss.size() - shown).append(" 个未列出\n");
        }
        if (acc != null) { acc[0] += total; acc[1] += miss.size(); }
        return miss.size();
    }

    private String blockSum(int[] a) {
        return "  ── 本块合计：应有 " + a[0] + " 个，缺 " + a[1] + " 个";
    }

    public String diagAll(android.content.res.AssetManager am) {
        StringBuilder sb = new StringBuilder();
        java.io.File rootfs = launcher.getRootfs();
        int bad = 0;
        int[] grand = { 0, 0 };

        /* ---------- 1 运行环境 ---------- */
        sb.append("=== 1 / 3   运行环境 env ===\n");
        try {
            sb.append("  [--]   env  权限自愈  ").append(launcher.enforceExec()).append('\n');
            int[] a = { 0, 0 };
            String[][] bins = {
                { "bin/sh",             "100000" },
                { "usr/sbin/mariadbd",  "20000000" },
                { "usr/bin/worldserver","30000000" },
                { "usr/bin/authserver", "2000000" },
                { "usr/bin/mariadb",    "100000" },
                { "usr/bin/dash",       "100000" },
            };
            int binOk = 0;
            for (int i = 0; i < bins.length; i++) {
                int r = one(sb, "env", new java.io.File(rootfs, bins[i][0]), bins[i][0],
                            Long.parseLong(bins[i][1]), true, a);
                if (r == 0) binOk++;
                bad += r;
            }
            sb.append(binOk == bins.length ? "  [OK]   " : "  [!!]   ")
              .append("env  二进制  实有 ").append(binOk).append(" / 应有 ").append(bins.length).append('\n');
            bad += againstManifest(sb, "env usr/lib", new java.io.File(rootfs, "usr/lib"), am, "libtree.txt", "usr/lib/", a);
            java.io.File[] skel = { new java.io.File(rootfs, "root/wow/db"),
                                    new java.io.File(rootfs, "root/wow/server"),
                                    new java.io.File(rootfs, "root/wow/data") };
            String[] skelName = { "root/wow/db", "root/wow/server", "root/wow/data" };
            int skelOk = 0;
            for (int i = 0; i < skel.length; i++) {
                boolean ok = skel[i].isDirectory();
                if (ok) skelOk++;
                sb.append(ok ? "  [OK]   " : "  [!!]   ").append("env  ")
                  .append(ok ? "目录存在  " : "缺目录  ").append(skelName[i]).append('\n');
                if (!ok) bad++;
            }
            sb.append(blockSum(a)).append("，目录 ").append(skelOk).append("/3\n");
            grand[0] += a[0]; grand[1] += a[1];
        } catch (Throwable t) {
            sb.append("  环境检查异常: ").append(t).append('\n'); bad++;
        }

        /* ---------- 2 数据库 ---------- */
        sb.append("\n=== 2 / 3   数据库 db ===\n");
        try {
            int[] a = { 0, 0 };
            java.io.File data = new java.io.File(rootfs, "root/wow/db/data");
            // MariaDB 11.x 默认 innodb_log_files_in_group=1，只有 ib_logfile0；
            // 开发机上那个 ib_logfile1 是历史残留，不该当作必备项（4.2 误报就出在这）。
            String[][] crit = { { "ibdata1", "10000000" }, { "ib_logfile0", "100000000" },
                                { "aria_log_control", "1" } };
            int critOk = 0;
            for (int i = 0; i < crit.length; i++) {
                int r = one(sb, "db ", new java.io.File(data, crit[i][0]), crit[i][0],
                            Long.parseLong(crit[i][1]), false, a);
                if (r == 0) critOk++;
                bad += r;
            }
            sb.append(critOk == crit.length ? "  [OK]   " : "  [!!]   ")
              .append("db   关键文件  实有 ").append(critOk).append(" / 应有 ").append(crit.length).append('\n');
            bad += againstManifest(sb, "db 库表", data, am, "db.txt", "", a);
            int res = countResidual();
            sb.append(res == 0 ? "  [OK]   " : "  [!!]   ").append("db  残留服务进程  ").append(res).append('\n');
            if (res != 0) bad++;
            sb.append(blockSum(a)).append('\n');
            grand[0] += a[0]; grand[1] += a[1];
        } catch (Throwable t) {
            sb.append("  数据库检查异常: ").append(t).append('\n'); bad++;
        }

        /* ---------- 3 地图数据 ---------- */
        sb.append("\n=== 3 / 3   地图数据 worldserver ===\n");
        try {
            int[] a = { 0, 0 };
            java.io.File dd = new java.io.File(rootfs, "root/wow/data/Data");
            if (!dd.isDirectory()) {
                sb.append("  [!!]   data  缺目录  root/wow/data/Data\n");
                bad++;
            } else {
                bad += againstManifest(sb, "data dbc", new java.io.File(dd, "dbc"), am, "dbc.txt", "Data/dbc/", a);
                bad += againstManifest(sb, "data maps", new java.io.File(dd, "maps"), am, "maps-root.txt", "Data/maps/", a);
                bad += againstManifest(sb, "data vmaps", new java.io.File(dd, "vmaps"), am, "vmaps.txt", "Data/vmaps/", a);
                bad += againstManifest(sb, "data mmaps", new java.io.File(dd, "mmaps"), am, "mmaps.txt", "Data/mmaps/", a);
                sb.append(blockSum(a)).append('\n');
            }
            grand[0] += a[0]; grand[1] += a[1];
        } catch (Throwable t) {
            sb.append("  地图检查异常: ").append(t).append('\n'); bad++;
        }

        sb.append('\n');
        if (bad == 0) sb.append("=== 结论：三项全部完整，没有缺失文件 ===\n");
        else sb.append("=== 结论：共 ").append(bad).append(" 项异常，按上面 [!!] 行处理 ===\n");
        return sb.toString();
    }

    /** 建号：verifier = g^x mod N；x = SHA1(salt || SHA1(USER:PASS)) 小端 */
    /* ══════════════ 账号（SRP6） ══════════════ */

    private static final java.math.BigInteger SRP_N =
        new java.math.BigInteger("894B645E89E1535BBDAD5B8B290650530801B18EBFBF5E8FAB3C82872A3E9BB7", 16);

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02X", x));
        return s.toString();
    }

    /** 32 字节随机 salt */
    private static byte[] srpSalt() {
        byte[] salt = new byte[32];
        new java.security.SecureRandom().nextBytes(salt);
        return salt;
    }

    /**
     * SRP6 verifier（与 AzerothCore 的 AccountMgr::CalculateVerifier 等价）：
     *   h1 = SHA1(UPPER(user) + ":" + UPPER(pass))
     *   x  = LE(SHA1(salt || h1))
     *   v  = 7^x mod N
     *   verifier = v 的 32 字节小端
     * 逐字节 shiftRight 取，别用 BigInteger.toByteArray() 反转（33 字节时会错位）。
     */
    private static String srpVerifierHex(String user, String pass, byte[] salt) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
        byte[] h1 = md.digest((user.toUpperCase() + ":" + pass.toUpperCase()).getBytes("UTF-8"));
        md.reset(); md.update(salt); md.update(h1);
        byte[] hx = md.digest();
        byte[] rev = new byte[hx.length];
        for (int i = 0; i < hx.length; i++) rev[i] = hx[hx.length - 1 - i];
        java.math.BigInteger x = new java.math.BigInteger(1, rev);
        java.math.BigInteger v = java.math.BigInteger.valueOf(7).modPow(x, SRP_N);
        byte[] vb = new byte[32];
        for (int i = 0; i < 32; i++) vb[i] = v.shiftRight(8 * i).byteValue();
        return hex(vb);
    }

    /** account_access 的等级列：老核心叫 gmlevel，新核心叫 SecurityLevel */
    /**
     * 写 GM 等级并【读回校验】。
     *
     * 上一版只发一条 INSERT、不看结果，于是 account_access 写失败时界面照样
     * 显示 OK —— 账号建出来了、等级却是 0，登录后所有 GM 命令都回「你不是
     * GM」，SOAP 也一直 401。这里先删后插、按实际存在的列拼 SQL、再查回来。
     */
    private String setAccess(DbHelper db, String up, int gm) {
        String col = accountAccessCol(db);
        if (col.length() == 0) return "没有 account_access 表，GM 等级设不上";
        int hasComment = db.intScalar("acore_auth",
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='acore_auth'"
          + " AND TABLE_NAME='account_access' AND COLUMN_NAME='comment';", 0);
        db.exec("acore_auth",
            "DELETE FROM account_access WHERE id=(SELECT id FROM account WHERE username='" + up + "');");
        String sql = "INSERT INTO account_access (id," + col + ",RealmID"
            + (hasComment > 0 ? ",comment" : "") + ") SELECT id," + gm + ",-1"
            + (hasComment > 0 ? ",'app'" : "") + " FROM account WHERE username='" + up + "';";
        DbHelper.Res r = db.exec("acore_auth", sql);
        if (!r.ok()) return "GM 等级写入失败：" + r.brief();
        int got = db.intScalar("acore_auth",
            "SELECT IFNULL(MAX(a." + col + "),0) FROM account_access a JOIN account ac ON ac.id=a.id"
          + " WHERE ac.username='" + up + "';", -1);
        return got >= gm ? ("GM=" + got) : ("GM 等级校验失败（读到 " + got + "）");
    }

    private String accountAccessCol(DbHelper db) {
        String c = db.scalar("acore_auth",
            "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='acore_auth'"
          + " AND TABLE_NAME='account_access' AND COLUMN_NAME IN ('gmlevel','SecurityLevel') LIMIT 1;");
        return (c == null || c.trim().isEmpty()) ? "" : c.trim();
    }

    private boolean accountExists(DbHelper db, String upUser) {
        String id = db.scalar("acore_auth", "SELECT id FROM account WHERE username='" + upUser + "';");
        return id != null && id.trim().length() > 0;
    }

    /**
     * 建号。
     *
     * 11.3 的老实现：DbHelper.update() 把 mariadb 的报错 2>/dev/null 丢干净，
     * 界面只剩"写库失败"；而两条 INSERT 不是原子的——账号写进去了、权限那句
     * 写失败（比如列名是 SecurityLevel），整体照样报失败，再点一次又变成
     * "账号已存在"，用户永远判断不出到底成没成。这里把每一步分开做、分开报，
     * 失败时把 mariadb 的原话带回界面。
     */
    public String registerAccount(String user, String pass, int gm) {
        if (user == null || pass == null) return "参数为空";
        user = user.trim();
        if (user.length() < 3 || user.length() > 16) return "账号长度需 3~16 位";
        if (!user.matches("[A-Za-z0-9_]+")) return "账号只能用字母数字下划线";
        if (pass.length() < 4 || pass.length() > 16) return "密码长度需 4~16 位";
        final String up = user.toUpperCase();
        DbHelper db = new DbHelper(launcher);

        DbHelper.Res probe = db.exec("acore_auth", "SELECT 1;");
        if (!probe.ok()) {
            return "连不上数据库：先把服务器启动到「数据库」这一步再来建号\n"
                 + "连接诊断：" + db.diag();
        }

        try {
            if (accountExists(db, up)) {
                /* 已存在就不要再报一句「已存在」拉倒 —— 直接按这次选的等级和密码
                   重设一遍，并把结果读回来。用户改 GM 等级就走这条路径。 */
                String acc = setAccess(db, up, gm);
                String pw = setPassword(user, pass);
                ev("[注册] " + up + " 已存在，重设为 " + acc + " / 密码 " + pw);
                if (!acc.startsWith("GM=")) return "账号已存在，但 " + acc;
                if (!"OK".equals(pw)) return "GM 已设为 " + acc + "，但密码没改成：" + pw;
                return "OK（已存在，已重设为 " + acc + " 并重置密码）";
            }
            byte[] salt = srpSalt();
            String vHex = srpVerifierHex(user, pass, salt);
            String sql = "INSERT INTO account (username,salt,verifier,expansion) VALUES ('"
                + up + "',UNHEX('" + hex(salt) + "'),UNHEX('" + vHex + "'),2);";
            DbHelper.Res r = db.exec("acore_auth", sql);
            if (!r.ok()) return "账号写入失败：" + r.brief();

            String acc = setAccess(db, up, gm);
            ev("[注册] " + up + " 建号成功，" + acc);
            return acc.startsWith("GM=") ? "OK" : ("OK（账号已建，但 " + acc + "）");
        } catch (Throwable t) {
            String m = String.valueOf(t);
            return m.contains("Duplicate") ? "账号已存在" : ("异常: " + m);
        }
    }

    /** 改密码（SOAP 自愈也用这个） */
    public String setPassword(String user, String pass) {
        if (user == null || pass == null) return "参数为空";
        final String up = user.trim().toUpperCase();
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_auth", "SELECT 1;") == null)
            return "连不上数据库\n" + db.diag();
        try {
            byte[] salt = srpSalt();
            String vHex = srpVerifierHex(user, pass, salt);
            DbHelper.Res r = db.exec("acore_auth",
                "UPDATE account SET salt=UNHEX('" + hex(salt) + "'), verifier=UNHEX('" + vHex
              + "'), failed_logins=0, locked=0 WHERE username='" + up + "';");
            return r.ok() ? "OK" : ("改密失败：" + r.brief());
        } catch (Throwable t) {
            return "异常: " + t;
        }
    }

    /**
     * SOAP 自愈：GM 页的所有命令都走 http://127.0.0.1:7878，用 Basic 认证，
     * 账号密码是写死在客户端的 ACORE/KIPICJOE。库里没有这个账号、或它没有
     * GM 权限，SOAP 就只会回 401 —— 界面上表现为"GM 命令没反应"。
     * 世界服起来之前把这一步做掉，命令才有地方落地。
     */
    public String ensureSoapAccount() {
        final String SOAP_USER = "ACORE";
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_auth", "SELECT 1;") == null) return "数据库未就绪";
        try {
            if (!accountExists(db, SOAP_USER)) {
                String r = registerAccount("acore", "xxxxx", 3);
                ev("[soap] 建 GM 账号 ACORE：" + r);
            }
            String acc = setAccess(db, SOAP_USER, 3);
            String pw = setPassword("acore", "xxxxx");
            ev("[soap] " + acc + " / 密码 " + pw);
            if (!acc.startsWith("GM=")) return acc;
            if (!"OK".equals(pw)) return "密码校准失败：" + pw;
            return soapAccountInfo();
        } catch (Throwable t) { return "异常: " + t; }
    }

    /** LIKE 里的通配符要先转义，否则用户输入 % 就是全表扫描 */
    private static String escLike(String q) {
        return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("'", "''");
    }

    /**
     * 装备检索：全表模糊（英文名 + 描述 + 中文名 + 编号）。
     *
     * 11.3 的老实现只查 item_template.name/description —— 那是英文列，
     * 中文名在 item_template_locale 里，所以中文关键词一条都搜不出来；
     * 而且没有总数，最多 40 条，看不出"到底有没有"。
     */
    public String itemSearch(String q, String mode) {
        q = q == null ? "" : q.trim();
        if (q.isEmpty()) return "";
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_world", "SELECT 1;") == null)
            return "[数据库未就绪] 装备表在 acore_world，先把服务器启动到「数据库」这一步";

        boolean numeric = q.matches("\\d+");
        String w = escLike(q);
        boolean wantId = "id".equals(mode) || ("auto".equals(mode) && numeric);
        boolean exact = "exact".equals(mode);

        int hasLocale = db.intScalar("acore_world",
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='acore_world'"
          + " AND TABLE_NAME='item_template_locale' AND COLUMN_NAME='Name_loc1';", 0);

        String join = hasLocale > 0
            ? " LEFT JOIN item_template_locale l ON l.ID=it.entry AND l.locale IN ('zhCN','zhTW') " : "";
        String where;
        if (wantId) {
            where = "it.entry=" + q;
        } else if (exact) {
            where = "(it.name='" + w + "'" + (hasLocale > 0 ? " OR l.Name_loc1='" + w + "'" : "") + ")";
        } else {
            where = "(it.name LIKE '%" + w + "%' OR it.description LIKE '%" + w + "%'"
                  + (hasLocale > 0 ? " OR l.Name_loc1 LIKE '%" + w + "%' OR l.Description_loc1 LIKE '%" + w + "%'" : "")
                  + ")";
        }
        String base = " FROM item_template it" + join + " WHERE " + where;

        long left = 0;
        try { left = Long.parseLong(db.scalar("acore_world", "SELECT COUNT(*) " + base + ";").trim()); }
        catch (Throwable ignored) { }

        /* 数字在 auto 模式下先按编号；编号查不到就退回模糊（有装备名字就是数字） */
        if (wantId && left == 0 && "auto".equals(mode)) {
            where = "(it.name LIKE '%" + w + "%' OR it.entry=" + q + ")";
            base = " FROM item_template it" + join + " WHERE " + where;
            try { left = Long.parseLong(db.scalar("acore_world", "SELECT COUNT(*) " + base + ";").trim()); }
            catch (Throwable ignored) { }
        }
        if (left == 0) return "[没有匹配的装备] 关键词：" + q + (hasLocale > 0 ? "（已含中文名）" : "（该库无中文名表）");

        String sql = "SELECT it.entry,it.name,"
            + (hasLocale > 0 ? "IFNULL(l.Name_loc1,'')," : "'' ,")
            + "it.ItemLevel,it.Quality,it.RequiredLevel,"
            + "LEFT(REPLACE(REPLACE(it.description,'\\r',' '),'\\n',' '),120)"
            + base + " ORDER BY it.ItemLevel DESC, it.entry ASC LIMIT 200;";
        String r = db.query("acore_world", sql);
        if (r == null || r.trim().isEmpty()) return "[没有匹配的装备]";
        StringBuilder sb = new StringBuilder();
        sb.append("匹配 ").append(left).append(" 条");
        if (left > 200) sb.append("，按物品等级只显示前 200 条，加个更精确的词能缩小范围");
        sb.append("  [编号] 名称 | 中文名 | 等级 | 品质 | 需要等级 | 描述\n");
        sb.append(stripColors(r));
        return sb.toString();
    }

    /**
     * 装备候选列表：给"装备属性修改"页用。
     * 老实现是 name LIKE ... LIMIT 1 —— 只回一条，中文名还查不到（中文在
     * item_template_locale.Name_loc1），用户根本没法在几千件装备里挑。
     * 这里回最多 60 条候选，前端列出来点一条再进编辑。
     */
    /**
     * GM 通道诊断。三件事分开报，别用一句"世界服没跑"糊过去：
     * 进程、端口（8085 业务 / 7878 SOAP）、SOAP 账号，外加 world.log 里
     * 与 SOAP 相关的最后几行 —— 那几行通常直接写着为什么没监听。
     */
    public String gmDiag() {
        StringBuilder b = new StringBuilder();
        java.util.List<Integer> wp = findPids("worldserver");
        b.append("世界服进程：").append(wp.isEmpty() ? "没有" : wp.toString());
        b.append("　8085：").append(portOpen(8085) ? "监听" : "未监听");
        b.append("　7878：").append(portOpen(7878) ? "监听" : "未监听");
        b.append('\n');
        b.append("SOAP 账号：").append(soapAccountInfo());
        b.append('\n');
        String lg = logGrep("world", "SOAP", 3);
        if (lg == null || lg.trim().isEmpty()) {
            b.append("SOAP 日志：（world.log 里没有 SOAP 相关行；世界服可能还没走到读配置那一步）");
        } else {
            b.append("SOAP 日志：").append(lg.replace("\n", "\n   "));
        }
        return b.toString();
    }

    /** ACORE 这个 SOAP 账号在库里到底存不存在、GM 等级多少 */
    /** 列出账号和 GM 等级；q 非空时按名字模糊过滤 —— 让用户自己确认号在不在、等级是不是 3 */
    public String accountList(String q) {
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_auth", "SELECT 1;") == null) {
            return "库没起来，读不到 account 表。\n连接诊断：" + db.diag();
        }
        String col = accountAccessCol(db);
        if (col.length() == 0) return "account_access 表读不到";
        q = q == null ? "" : q.trim();
        String where = "";
        if (q.length() > 0) {
            String w = escLike(q);
            where = " WHERE a.username LIKE '%" + w + "%'";
        }
        String tsv = db.query("acore_auth",
            "SELECT a.id,a.username,IFNULL(MAX(g." + col + "),0) FROM account a "
          + "LEFT JOIN account_access g ON g.id=a.id" + where
          + " GROUP BY a.id,a.username ORDER BY a.id DESC LIMIT 40;");
        String tail = db.lastErr == null ? "" : db.lastErr;
        if (tsv == null || tsv.trim().isEmpty()) {
            if (tail.length() > 0) return "查询失败：" + tail;
            return (q.length() > 0 ? ("没有账号名包含「" + q + "」") : "account 表是空的（还没建过号）");
        }
        StringBuilder b = new StringBuilder();
        b.append(q.length() > 0 ? ("名字含「" + q + "」的账号：\n") : "最近 40 个账号：\n");
        int gm3 = 0, total = 0;
        for (String line : tsv.split("\n")) {
            if (line == null || line.trim().isEmpty()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 3) continue;
            total++;
            String lv = f[2].trim();
            if ("3".equals(lv)) gm3++;
            b.append("  ").append(f[0]).append("  ").append(f[1]).append("  GM=").append(lv).append("\n");
        }
        b.append("共 ").append(total).append(" 个，其中 GM3 有 ").append(gm3).append(" 个（列 ").append(col).append("）");
        return b.toString();
    }

    public String soapAccountInfo() {
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_auth", "SELECT 1;") == null) return "库没起来，读不到 account 表";
        String col = accountAccessCol(db);
        if (col == null || col.length() == 0) return "account_access 表读不到（库未导入或列名不认识）";
        String tsv = db.query("acore_auth",
                "SELECT a.username,IFNULL(g." + col + ",-1) FROM account a "
              + "LEFT JOIN account_access g ON g.id=a.id AND g.RealmID=-1 "
              + "WHERE a.username='ACORE' LIMIT 1;");
        if (tsv == null) return "查询失败（" + col + "）";
        tsv = tsv.trim();
        if (tsv.isEmpty()) return "account 里没有 ACORE（启动服务器时会自动建）";
        String[] f = tsv.split("\t", -1);
        String lv = f.length > 1 ? f[1].trim() : "?";
        return "ACORE 存在，GM 等级 " + lv + "（" + col + "；需要 >= 3）";
    }

    /** 取某个服务日志里含 needle 的最后 max 行 */
    public String logGrep(String name, String needle, int max) {
        try {
            File f = logFile(name);
            if (f == null || !f.isFile()) return "";
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
            long len = raf.length();
            int back = (int) Math.min(len, 256 * 1024);
            byte[] buf = new byte[back];
            raf.seek(len - back);
            raf.readFully(buf);
            raf.close();
            String txt = new String(buf, "UTF-8");
            String[] lines = txt.split("\n");
            StringBuilder sb = new StringBuilder();
            int cnt = 0;
            for (int i = lines.length - 1; i >= 0 && cnt < max; i--) {
                if (lines[i].indexOf(needle) >= 0) {
                    sb.insert(0, (cnt == 0 ? "" : "\n") + lines[i].trim());
                    cnt++;
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "(读日志失败: " + t + ")";
        }
    }

    /** 连接诊断（给数据库页/注册弹窗用） */
    public String dbDiag() {
        try { return new DbHelper(launcher).diag(); }
        catch (Throwable t) { return "诊断失败: " + t; }
    }

    /**
     * 装备查不到时，把"为什么"讲清楚：world 库通不通、item_template 多少行、
     * 有没有中文名表、这条关键词命中几行。以前一律返回 []，界面只能说"没有匹配"。
     */
    public String itemWhy(String q) {
        q = q == null ? "" : q.trim();
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_world", "SELECT 1;") == null) {
            return "world 库连不上：数据库没起，或者 acore_world 还没导入。\n"
                 + "连接诊断：" + db.diag();
        }
        StringBuilder b = new StringBuilder();
        int rows = db.intScalar("acore_world", "SELECT COUNT(*) FROM item_template;", -1);
        b.append("item_template ").append(rows < 0 ? "读不到" : (rows + " 行"));
        if (rows < 0) b.append("（").append(db.lastErr).append("）");

        String m = localeMode(db);
        if ("none".equals(m)) {
            b.append("；中文名表：没有 item_template_locale");
        } else {
            int locRows = "name".equals(m)
                ? db.intScalar("acore_world", "SELECT COUNT(*) FROM item_template_locale WHERE locale='zhCN';", -1)
                : db.intScalar("acore_world", "SELECT COUNT(*) FROM item_template_locale;", -1);
            b.append("；中文名表：").append("name".equals(m) ? "locale 表 Name 列 / zhCN " : "Name_loc1 列 ")
             .append(locRows < 0 ? "读不到" : (locRows + " 行"));
        }
        if (q.isEmpty()) return b.toString();

        String w = escLike(q);
        int hitName = db.intScalar("acore_world",
                "SELECT COUNT(*) FROM item_template WHERE name LIKE '%" + w + "%';", -1);
        b.append("；英文名命中 ").append(hitName < 0 ? ("失败 " + db.lastErr) : String.valueOf(hitName));
        if (!"none".equals(m)) {
            String cn = cnExpr(m);
            String extra = "name".equals(m) ? " AND locale='zhCN'" : "";
            int hitCn = db.intScalar("acore_world",
                    "SELECT COUNT(*) FROM item_template_locale WHERE " + cn + " LIKE '%" + w + "%'" + extra + ";", -1);
            b.append("；中文名命中 ").append(hitCn < 0 ? ("失败 " + db.lastErr) : String.valueOf(hitCn));
        }
        if (q.matches("\\d+")) {
            int byId = db.intScalar("acore_world", "SELECT COUNT(*) FROM item_template WHERE entry=" + q + ";", -1);
            b.append("；entry=").append(q).append(" 命中 ").append(byId < 0 ? "?" : String.valueOf(byId));
        }
        return b.toString();
    }

    /**
     * 中文表结构探测。AzerothCore 现代的 item_template_locale 是
     * (ID, locale, Name, Description)，中文名在 locale='zhCN' 的 Name 里；
     * 老式 Trinity 派生库是 Name_loc1 这种每语言一列。两种都要认。
     * 返回 "name" / "loc1" / "none"。
     */
    private String localeMode(DbHelper db) {
        int hasName = db.intScalar("acore_world",
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='acore_world'"
          + " AND TABLE_NAME='item_template_locale' AND COLUMN_NAME='Name';", 0);
        int hasLocale = db.intScalar("acore_world",
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='acore_world'"
          + " AND TABLE_NAME='item_template_locale' AND COLUMN_NAME='locale';", 0);
        if (hasName > 0 && hasLocale > 0) return "name";
        int hasLoc1 = db.intScalar("acore_world",
            "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='acore_world'"
          + " AND TABLE_NAME='item_template_locale' AND COLUMN_NAME='Name_loc1';", 0);
        if (hasLoc1 > 0) return "loc1";
        return "none";
    }

    private String cnJoin(String m) {
        if ("name".equals(m)) return " LEFT JOIN item_template_locale l ON l.ID=it.entry AND l.locale='zhCN' ";
        if ("loc1".equals(m)) return " LEFT JOIN item_template_locale l ON l.ID=it.entry ";
        return "";
    }

    private String cnExpr(String m) {
        if ("name".equals(m)) return "IFNULL(l.Name,'')";
        if ("loc1".equals(m)) return "IFNULL(l.Name_loc1,'')";
        return "''";
    }

    public String itemCandidates(String q) {
        q = q == null ? "" : q.trim();
        if (q.isEmpty()) return "[]";
        DbHelper db = new DbHelper(launcher);
        if (db.scalar("acore_world", "SELECT 1;") == null) return "[]";
        String m = localeMode(db);
        String w = escLike(q);
        String cn = cnExpr(m);
        String cond = "it.name LIKE '%" + w + "%'";
        if (!"none".equals(m)) cond += " OR " + cn + " LIKE '%" + w + "%'";
        if (q.matches("\\d+")) cond += " OR it.entry=" + q;
        String sql = "SELECT it.entry,it.name," + cn + ",it.ItemLevel,it.Quality"
            + " FROM item_template it" + cnJoin(m)
            + " WHERE (" + cond + ")"
            + " ORDER BY (" + cn + " LIKE '" + w + "%') DESC, it.ItemLevel DESC, it.entry ASC"
            + " LIMIT 60;";
        String tsv = db.query("acore_world", sql);
        if (tsv == null || tsv.trim().isEmpty()) return "[]";
        String[] lines = tsv.split("\n");
        StringBuilder sb = new StringBuilder("[");
        int n = 0;
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 5) continue;
            if (n++ > 0) sb.append(',');
            sb.append("{\"entry\":").append(numOr0(f[0]))
              .append(",\"name\":\"").append(MainActivity.esc(f[1]))
              .append("\",\"cname\":\"").append(MainActivity.esc(f[2]))
              .append("\",\"ilvl\":").append(numOr0(f[3]))
              .append(",\"quality\":").append(numOr0(f[4])).append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    private static String numOr0(String s) {
        try { return String.valueOf(Integer.parseInt(s.trim())); } catch (Throwable t) { return "0"; }
    }

    /** 去掉魔兽富文本颜色码 |cffa335ee ... |r，并把制表符换成易读分隔 */
    private static String stripColors(String t) {
        if (t == null) return "";
        String o = t.replaceAll("\\|c[0-9a-fA-F]{8}", "").replace("|r", "").replace("|H", "");
        return o;
    }

}
