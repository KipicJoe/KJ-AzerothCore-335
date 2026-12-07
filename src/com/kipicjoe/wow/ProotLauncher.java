package com.kipicjoe.wow;

import android.content.Context;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * proot 启动器
 *
 * APK 里不能直接 exec assets 里的文件，必须先解压到 filesDir 并 chmod。
 * Android 的 /data/data/<pkg>/files 是可执行的（不像 sdcard 挂了 noexec）。
 */
public class ProotLauncher {

    /** 最近一次失败原因，给 UI 展示 */
    public volatile String launcherErr = "";


    private final Context ctx;
    private final File base;      // filesDir/proot
    private final File rootfs;    // filesDir/rootfs
    private Process proc;

    public ProotLauncher(Context c) {
        ctx = c;
        base = new File(c.getFilesDir(), "proot");
        rootfs = new File(c.getFilesDir(), "rootfs");
    }

    /** 首次运行：把 assets/proot 下的运行时解压出来（proot + zstd + 依赖库） */
    public boolean ensureBinaries() {
        // bionic 版 proot 及其两个依赖全部从 lib/arm64-v8a 加载，
        // 不再需要从 assets 解压 glibc 运行时。
        String dir = nativeLibDir();
        String[] need = { "libproot.so", "libtalloc.so", "libandroid-shmem.so", "libproot_loader.so" };
        StringBuilder miss = new StringBuilder();
        for (String n : need) {
            File f = new File(dir, n);
            if (!f.exists() || f.length() == 0) {
                if (miss.length() > 0) miss.append(", ");
                miss.append(n);
            }
        }
        if (miss.length() > 0) {
            launcherErr = "缺少 " + miss + "（nativeLibraryDir=" + dir + "）";
            return false;
        }
        launcherErr = "";
        ensureFsLayout();
        enforceExec();
        return true;
    }

    /** rootfs 缺 bin/sbin（Debian merged-usr 符号链接没进 tar），补上 */
    private void ensureFsLayout() {
        try {
            File bin = new File(rootfs, "bin");
            if (!bin.exists()) {
                try { android.system.Os.symlink("usr/bin", bin.getAbsolutePath()); }
                catch (Throwable t) { bin.mkdirs(); }
            }
            File sbin = new File(rootfs, "sbin");
            if (!sbin.exists()) {
                try { android.system.Os.symlink("usr/sbin", sbin.getAbsolutePath()); }
                catch (Throwable t) { sbin.mkdirs(); }
            }
        } catch (Throwable ignored) { }
    }

    /**
     * 首次运行：把 assets/server 下的配置与 lua 脚本铺进 rootfs。
     *
     * rootfs.tar.zst 里只有二进制，没有任何 .conf —— 不铺这一步，worldserver 起来会因为
     * 找不到配置文件直接退出。已存在的文件不覆盖，保留用户改动。
     */
    public boolean ensureServerConfig() {
        File serverDir = new File(rootfs, "root/wow/server");
        File etcDir = new File(serverDir, "etc");
        File modDir = new File(etcDir, "modules");
        File luaDir = new File(serverDir, "lua_scripts");
        File logDir = new File(serverDir, "logs");
        File binDir = new File(serverDir, "bin");
        modDir.mkdirs();
        luaDir.mkdirs();
        logDir.mkdirs();
        binDir.mkdirs();

        boolean ok = true;
        ok &= putIfMissing("server/etc/authserver.conf",
                new File(etcDir, "authserver.conf"));
        ok &= putIfMissing("server/etc/worldserver.conf",
                new File(etcDir, "worldserver.conf"));
        ok &= putIfMissing("server/etc/modules/mod_eluna.conf",
                new File(modDir, "mod_eluna.conf"));
        ok &= putIfMissing("server/etc/modules/mod_eluna.conf.dist",
                new File(modDir, "mod_eluna.conf.dist"));
        ok &= putIfMissing("server/etc/modules/playerbots.conf",
                new File(modDir, "playerbots.conf"));
        ok &= putIfMissing("server/etc/modules/playerbots.conf.dist",
                new File(modDir, "playerbots.conf.dist"));
        ok &= putIfMissing("server/lua_scripts/hello.lua",
                new File(luaDir, "hello.lua"));
        return ok;
    }

    private boolean putIfMissing(String asset, File out) {
        if (out.exists() && out.length() > 0) return true;
        return copyAsset(asset, out);
    }

    private boolean copyAsset(String asset, File out) {        InputStream in = null;
        FileOutputStream os = null;
        try {
            in = ctx.getAssets().open(asset);
            os = new FileOutputStream(out);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.flush();
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            close(in); close(os);
        }
    }

    private void close(java.io.Closeable c) {
        if (c != null) try { c.close(); } catch (IOException ignored) {}
    }

    /**
     * 在沙箱里执行命令。
     * 用自带 ld 调用 proot（Android 上没有 /lib/ld-linux-aarch64.so.1）
     */
    public Process execInRootfs(String cmd) throws IOException {
        // bionic proot（INTERP=/system/bin/linker64）直接 exec；
        // rootfs 内的 glibc 程序靠静态 loader 解决 INTERP 问题（PROOT_LOADER）。
        String lib = nativeLibDir();
        File tmp = new File(ctx.getCacheDir(), "proot-tmp");
        if (!tmp.exists()) tmp.mkdirs();

        List<String> args = new ArrayList<String>();
        args.add(new File(lib, "libproot.so").getAbsolutePath());
        args.add("-r");  args.add(rootfs.getAbsolutePath());
        args.add("-0");
        args.add("-w");  args.add("/root");
        args.add("--kill-on-exit");
        args.add("-b");  args.add("/dev");
        args.add("/bin/sh"); args.add("-c"); args.add(cmd);

        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        Map<String, String> e = pb.environment();
        e.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
        e.put("PROOT_LOADER", new File(lib, "libproot_loader.so").getAbsolutePath());
        /* 关键：这两个必须是【沙箱内】的路径，不能是手机上的绝对路径。
           proot 只做文件系统重映射，不会改写环境变量的值 —— 传
           /data/user/0/com.kipicjoe.wow/files/rootfs/... 进去，沙箱里的
           libcrypto 按这个字符串找不到文件，于是只加载 default provider，
           RC4 不可用，worldserver 一初始化会话加密就 ARC4.cpp:27 assert 崩。 */
        e.put("OPENSSL_CONF", "/root/wow/server/openssl.cnf");
        e.put("OPENSSL_MODULES", "/usr/lib/ossl-modules");
        e.put("LD_LIBRARY_PATH", lib);
        e.put("TMPDIR", "/tmp");
            e.put("TMP", "/tmp");
            e.put("HOME", "/root");
            e.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        return pb.start();
    }

    /** 读进程输出（供日志面板用） */
    public static String drain(Process p) {
        StringBuilder sb = new StringBuilder();
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int lines = 0;
            while ((line = r.readLine()) != null && lines++ < 500) {
                sb.append(line).append('\n');
            }
        } catch (IOException ignored) {
        } finally {
            if (r != null) try { r.close(); } catch (IOException ignored) {}
        }
        return sb.toString();
    }


    /** 抓输出的读取线程 —— 必须是 static 具名类 */
    static class Reader implements Runnable {
        private final Process p;
        private final StringBuilder sb;

        Reader(Process p, StringBuilder sb) {
            this.p = p;
            this.sb = sb;
        }

        public void run() {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            } catch (Exception ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 执行命令并抓取输出，带 5 秒超时。
     * 用于 pidof / pkill 这类需要看返回值的短命令。
     */
    public String execInRootfsCapture(String cmd) {
        Process p = null;
        StringBuilder sb = new StringBuilder();
        Thread t = null;
        try {
            p = execInRootfs(cmd);
            t = new Thread(new Reader(p, sb), "exec-cap");
            t.start();
            boolean done = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                try { p.destroyForcibly(); } catch (Exception ignored) {}
            }
            try { t.join(1200); } catch (Exception ignored) {}
            return sb.toString();
        } catch (Exception e) {
            return "";
        } finally {
            if (p != null) try { p.destroy(); } catch (Exception ignored) {}
        }
    }

    /** Android 解压后的 native 库目录，这里的文件允许 exec */

    /** 用 assets 里的模板整份覆盖已安装配置（服务端配置由本 App 独占，不做用户自定义保留） */
    public boolean overwriteConf(String rel) {
        try {
            java.io.InputStream in = ctx.getAssets().open("server/" + rel);
            File out = new File(rootfs, "root/wow/server/" + rel);
            File d = out.getParentFile(); if (d != null && !d.exists()) d.mkdirs();
            java.io.FileOutputStream fo = new java.io.FileOutputStream(out, false);
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) fo.write(b, 0, n);
            fo.close(); in.close();
            return true;
        } catch (Throwable t) { launcherErr = "overwriteConf " + rel + ": " + t; return false; }
    }

    /** 强制写死某个配置项（覆盖已安装的旧配置） */
    public void forceConf(String rel, String key, String val) {
        File f = new File(rootfs, rel);
        if (!f.exists()) return;
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            StringBuilder sb = new StringBuilder(); String line; boolean hit = false;
            while ((line = r.readLine()) != null) {
                if (line.trim().startsWith(key)) { sb.append(key).append(" = ").append(val); hit = true; }
                else sb.append(line);
                sb.append("\n");
            }
            r.close();
            if (!hit) sb.append(key).append(" = ").append(val).append("\n");
            java.io.OutputStreamWriter w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8");
            w.write(sb.toString()); w.close();
        } catch (Throwable t) { }
    }


    /** worldserver 的模块更新器会找 modules/mod-playerbots/data/sql，建好空目录让它无文件可更 */
    public void ensureModuleSqlDirs() {
        String[] d = {"playerbots", "characters", "world"};
        for (String k : d) {
            new File(rootfs, "root/wow/modules/mod-playerbots/data/sql/" + k + "/base").mkdirs();
            new File(rootfs, "root/wow/modules/mod-playerbots/data/sql/" + k + "/updates").mkdirs();
        }
    }

    /** OpenSSL 3 把 RC4 放进 legacy provider，不激活就 ARC4 构造断言失败 -> worldserver SIGSEGV */
    public void ensureOpenSsl() {
        try {
            // OpenSSL 会在 <prefix>/lib/ossl-modules 与多架构目录下找模块，两个位置都铺一份
            String[] dirs = {"usr/lib/ossl-modules", "usr/lib/aarch64-linux-gnu/ossl-modules",
                             "usr/local/lib/ossl-modules", "usr/lib64/ossl-modules"};
            for (String d : dirs) {
                File modDir = new File(rootfs, d);
                modDir.mkdirs();
                File legacy = new File(modDir, "legacy.so");
                if (!legacy.exists() || legacy.length() == 0) {
                    java.io.InputStream in = ctx.getAssets().open("ossl/legacy.so");
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(legacy);
                    byte[] b = new byte[8192]; int n;
                    while ((n = in.read(b)) > 0) fo.write(b, 0, n);
                    fo.close(); in.close();
                    legacy.setReadable(true, false);
                }
            }
            File cnf = new File(rootfs, "root/wow/server/openssl.cnf");
            cnf.getParentFile().mkdirs();
            File sysCnf = new File(rootfs, "etc/ssl/openssl.cnf");
            sysCnf.getParentFile().mkdirs();
            // Debian 的 OPENSSLDIR 是 /usr/lib/ssl，默认配置文件是那里指向 /etc/ssl 的符号链接。
            // env.zip 里符号链接没打进去，所以这里直接写成实体文件，不依赖链接存在。
            File libCnf = new File(rootfs, "usr/lib/ssl/openssl.cnf");
            libCnf.getParentFile().mkdirs();
            String txt = "openssl_conf = openssl_init\n[openssl_init]\nproviders = provider_sect\n"
                       + "[provider_sect]\ndefault = default_sect\nlegacy = legacy_sect\n"
                       + "[default_sect]\nactivate = 1\n[legacy_sect]\nactivate = 1\n";
            java.io.FileOutputStream cf = new java.io.FileOutputStream(cnf);
            cf.write(txt.getBytes("UTF-8")); cf.close();
            java.io.FileOutputStream cf2 = new java.io.FileOutputStream(sysCnf);
            cf2.write(txt.getBytes("UTF-8")); cf2.close();
            java.io.FileOutputStream cf3 = new java.io.FileOutputStream(libCnf);
            cf3.write(txt.getBytes("UTF-8")); cf3.close();
        } catch (Throwable t) { launcherErr = "OpenSSL 配置失败: " + t; }
    }

    /** AC 的更新器只认名字叫 mysql 的可执行文件；rootfs 里叫 mariadb，建个别名给它 */
    public void ensureMysqlAlias() {
        File dir = new File(rootfs, "usr/bin");
        File mariadb = new File(dir, "mariadb");
        File mysql = new File(dir, "mysql");
        if (!mariadb.exists()) { launcherErr = "mariadb 客户端缺失: " + mariadb.getAbsolutePath(); return; }
        if (mysql.exists()) return;
        try { android.system.Os.symlink("mariadb", mysql.getAbsolutePath()); }
        catch (Throwable t) {
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(mariadb);
                java.io.FileOutputStream fo = new java.io.FileOutputStream(mysql);
                byte[] b = new byte[65536]; int n;
                while ((n = in.read(b)) > 0) fo.write(b, 0, n);
                fo.close(); in.close();
                android.system.Os.chmod(mysql.getAbsolutePath(), 0755);
            } catch (Throwable t2) { launcherErr = "建 mysql 别名失败: " + t2; }
        }
    }

    public String nativeLibDir() {
        return ctx.getApplicationInfo().nativeLibraryDir;
    }


    /** 把 rootfs 里的二进制与共享库统一补成 0755（Zip 解压不带权限位） */
    public int forceExecAll() {
        int n = 0;
        String[] dirs = {"usr/bin", "usr/sbin", "bin", "sbin", "usr/lib", "usr/libexec"};
        for (String d : dirs) n += chmodDir(new File(rootfs, d));
        return n;
    }

    private int chmodDir(File d) {
        if (d == null || !d.exists()) return 0;
        if (d.isFile()) return chmodOne(d);
        File[] fs = d.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (f.isDirectory()) n += chmodDir(f);
            else n += chmodOne(f);
        }
        return n;
    }

    private int chmodOne(File f) {
        try {
            String n = f.getName();
            boolean isLib = (n.startsWith("lib") && n.indexOf(".so") >= 0) || n.indexOf(".so.") > 0;
            boolean isBin = !isLib;
            if (!isBin && !isLib) return 0;
            android.system.Os.chmod(f.getAbsolutePath(), 0755);
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public File getRootfs() { return rootfs; }

    public String getLauncherErr() { return launcherErr == null ? "" : launcherErr; }

    /** 进沙箱跑一条探针命令，返回 exit + 前 400 字节输出 */
    public String runRootfsProbe() {
        try {
            // rootfs 里没有 uname/ls/head，只有 dash 的内建 echo 和 test。
            // 用纯 shell 内建做探针：能返回就说明 loader + rootfs 都通了。
            Process p = execInRootfs("echo PROBE_ALIVE; test -x /usr/sbin/mariadbd && echo MARIADBD_OK || echo MARIADBD_MISSING; test -x /usr/bin/worldserver && echo WORLD_OK || echo WORLD_MISSING");
            byte[] buf = new byte[400];
            int n = p.getInputStream().read(buf);
            boolean done = p.waitFor(12000, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!done) { p.destroyForcibly(); return "超时 12000ms"; }
            int code = p.exitValue();
            String out = n > 0 ? new String(buf, 0, n, "UTF-8").replace("\n", " | ").trim() : "(无输出)";
            return "exit=" + code + " out=" + out;
        } catch (Throwable e) {
            return "异常: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }
    public File getBase()   { return base; }

    /** 读真实权限位；失败返回 -1 */
    public int modeOf(String path) {
        try { return android.system.Os.stat(path).st_mode & 07777; }
        catch (Throwable t) { return -1; }
    }

    /** 最近一次权限修复报告，给自检页看 */
    public volatile String permReport = "";

    /**
     * 把 rootfs 里所有可执行目录补成 755。
     *
     * 关键点（上一版为什么没生效）：
     *   - 原实现把整个 for 循环包在一个 catch 里，第一个文件抛异常就整目录放弃；
     *   - File.setExecutable() 失败只返回 false，不抛异常，代码却继续往下走；
     *   - 判断用 canExecute()，它走 access(X_OK)，在有 SELinux 标签的环境里不可靠。
     * 现在改为：逐文件 Os.chmod，再用 Os.stat 读回 st_mode 校验，失败的单独记录。
     */
    public String enforceExec() {
        String[] dirs = { "usr/bin", "usr/sbin", "bin", "sbin", "lib", "usr/lib", "usr/lib64" };
        java.util.ArrayList<String> failed = new java.util.ArrayList<String>();
        int[] seen = { 0 };
        int[] fixed = { 0 };
        for (int i = 0; i < dirs.length; i++) {
            execDir(new java.io.File(rootfs, dirs[i]), 0, fixed, seen, failed);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("扫描 ").append(seen[0]).append(" 个文件，补 x 位 ").append(fixed[0]).append(" 个");
        if (!failed.isEmpty()) {
            sb.append("，失败 ").append(failed.size()).append(" 个：").append(failed.get(0));
            launcherErr = sb.toString();
        } else {
            launcherErr = "";
        }
        permReport = sb.toString();
        return permReport;
    }

    private void execDir(java.io.File d, int depth, int[] fixed, int[] seen, java.util.List<String> failed) {
        if (depth > 6 || d == null || !d.isDirectory()) return;
        java.io.File[] kids = d.listFiles();
        if (kids == null) return;
        for (int i = 0; i < kids.length; i++) {
            java.io.File k = kids[i];
            if (k.isDirectory()) { execDir(k, depth + 1, fixed, seen, failed); continue; }
            String p = k.getAbsolutePath();
            seen[0]++;
            int m = modeOf(p);
            if (m < 0) { failed.add(p + " stat 失败"); continue; }
            if ((m & 0111) != 0) continue;                  // 已经可执行，不动
            try {
                android.system.Os.chmod(p, 0755);
                fixed[0]++;
            } catch (Throwable t) {
                failed.add(p + " chmod: " + t.getMessage());
                continue;
            }
            int m2 = modeOf(p);
            if (m2 < 0 || (m2 & 0111) == 0) {
                failed.add(p + " 仍无 x（mode=" + (m2 < 0 ? "?" : Integer.toOctalString(m2)) + "）");
            }
        }
    }

    /** 首次启动：把随 APK 打包的 env.zip 铺进 rootfs（环境内置，不再导入） */
    /** rootfs 是否真的完整：只认几个关键文件，光有 sh 不算数。 */
    private static final String[] ROOTFS_NEED = {
            "usr/bin/sh", "usr/bin/worldserver", "usr/sbin/mariadbd", "usr/lib/libc.so.6"
    };

    private boolean rootfsComplete() {
        for (String rel : ROOTFS_NEED) {
            File f = new File(rootfs, rel);
            if (!f.isFile() || f.length() <= 0) return false;
        }
        return true;
    }

    public boolean ensureRootfsFromAsset() {
        // 以前只认 usr/bin/sh 一个文件：解压解到一半失败、留下的残rootfs
        // 会被当成"已经就绪"，后面每条命令都报 not found。
        if (rootfsComplete()) return true;

        // 59MB 的 asset 不能用"普通流 + 边解压边读"来碰运气：
        // openFd() 只对 STORED 的 asset 有效，拿到的是 fd + 偏移，
        // 直接交给 FileInputStream，内存占用是常数，也不经过
        // AssetManager 的解压缓冲；取不到 fd 才退回 open() 流。
        java.io.InputStream in = null;
        android.content.res.AssetFileDescriptor afd = null;
        String how = "未打开";
        try {
            try {
                afd = ctx.getAssets().openFd("env.zip");
                // createInputStream() 把 [startOffset, startOffset+length) 这个
                // 窗口包成流，正好对着 APK 里那段 STORED 数据，不用自己算偏移。
                in = afd.createInputStream();
                how = "openFd " + afd.getLength() + "B";
            } catch (Throwable t1) {
                how = "open() 流（openFd 不可用：" + t1.getClass().getSimpleName() + "）";
                in = ctx.getAssets().open("env.zip");
            }
            ZipExtractor zx = new ZipExtractor();
            long n = zx.extract(in, rootfs, null);
            if (n <= 0) {
                launcherErr = "env.zip 解压失败（" + how + "）：" + zx.lastError();
                return false;
            }
            int fx = forceExecAll();
            if (!rootfsComplete()) {
                launcherErr = "env.zip 只解出 " + n + " 个文件（" + how
                        + "），关键文件仍缺失，下次启动会重新解压";
                return false;
            }
            launcherErr = "env.zip 解出 " + n + " 个文件（" + how + "），补权限 " + fx + " 个";
            return true;
        } catch (Throwable t) {
            String m = t.getMessage();
            launcherErr = "env.zip 解压异常（" + how + "）："
                    + t.getClass().getSimpleName() + (m == null ? "" : " " + m);
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
            if (afd != null) try { afd.close(); } catch (Throwable ignored) { }
        }
    }

}
