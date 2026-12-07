package com.kipicjoe.wow;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;

/**
 * 数据库访问封装。
 *
 * 为什么走 mariadb CLI 而不是 JDBC：
 *  1. APK 里带 mysql-connector-jar 会额外增加 800KB，且需要处理 Class.forName
 *  2. 沙箱内的 mariadb 客户端已经存在（rootfs 打包时带上）
 *  3. SQL 写临时文件再重定向，避免引号/中文转义问题
 *
 * 11.3.4 起：连接方式可自适应。
 *
 * 11.3 只走 unix socket（/root/wow/db/run/mysqld.sock）。真机上出现过
 * 「数据库明明在跑（3306 在听、认证服也起来了）、可注册账号和装备查询都报
 * 连不上数据库」的情况 —— 认证服走的是 TCP 127.0.0.1:3306，而这边走 socket，
 * 两者不是一条路。现在先试 TCP（认证服已经证过这条路可用），失败再退回 socket，
 * 并记住成功的那一种；两种都失败时把 mariadb 的原话整句带回界面。
 *
 * 所有方法都是同步阻塞的，调用方必须放在工作线程里。
 */
public class DbHelper {

    /** 与 authserver.conf / worldserver.conf 里的连接串保持一致 */
    private static final String SOCK = "/root/wow/db/run/mysqld.sock";
    private static final String DB_HOST = "127.0.0.1";
    private static final int DB_PORT = 3306;
    private static final String DB_USER = "acore";
    /* 数据库密码：改成你自己 mariadb 里的密码（示例仓库统一写成 xxxxx） */
    private static final String DB_PASS = "xxxxx";

    /** 用绝对路径 —— rootfs 的 PATH 不一定带 /usr/bin */
    private static final String CLIENT = "/usr/bin/mariadb";

    /** ""（未定）/ "tcp" / "sock"，进程内缓存，成功一次就一直用 */
    private static volatile String mode = "";

    /** 最后一次失败的原因（给调用方拼提示用） */
    public String lastErr = "";

    private final ProotLauncher launcher;

    public DbHelper(ProotLauncher l) {
        this.launcher = l;
    }

    /** 查询：返回 TSV（每行一个结果，字段用 \t 分隔），失败返回空串 */
    public String query(String db, String sql) {
        Res r = exec(db, sql, "--batch", "--skip-column-names");
        return r.ok() ? r.out.trim() : "";
    }

    /** 写入：返回是否成功（rc == 0） */
    public boolean update(String db, String sql) {
        return exec(db, sql).ok();
    }

    /** 单值查询：返回第一行第一列，失败返回 null */
    public String scalar(String db, String sql) {
        String out = query(db, sql);
        if (out == null || out.length() == 0) return null;
        int nl = out.indexOf('\n');
        String line = nl >= 0 ? out.substring(0, nl) : out;
        int tab = line.indexOf('\t');
        return tab >= 0 ? line.substring(0, tab) : line;
    }

    /** 整数查询 */
    public int intScalar(String db, String sql, int def) {
        String s = scalar(db, sql);
        if (s == null) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** 连得上吗（走一次 SELECT 1） */
    public boolean ping() {
        return exec("acore_auth", "SELECT 1;").ok();
    }

    /** 一次执行的结构化结果：返回码 + 标准输出 + 标准错误 */
    public static class Res {
        public int rc = -1;
        public String out = "";
        public String err = "";
        public boolean ok() { return rc == 0; }

        /** 压缩成一行给界面看 */
        public String brief() { return brief(200); }

        public String brief(int max) {
            String e = err == null ? "" : err.trim().replace('\n', ' ');
            if (e.length() == 0) e = out == null ? "" : out.trim().replace('\n', ' ');
            if (e.length() == 0) return "rc=" + rc + "（没有输出）";
            if (e.length() > max) e = e.substring(0, max) + "…";
            return e;
        }
    }

    /** 执行 SQL（默认 batch 模式，适合单独的写/建表语句） */
    public Res exec(String db, String sql) {
        return exec(db, sql, "--batch");
    }

    /**
     * 执行 SQL 且把 stderr 带回来。
     *
     * 老的 update() 用 2>/dev/null 把 mariadb 的报错全丢了，界面只剩一句
     * "写库失败" —— 到底是表不存在、列不存在、还是连不上，谁都看不出来。
     * 这里走一个脚本：先跑 SQL，再回显 rc / stdout / stderr。
     */
    public Res exec(String db, String sql, String... flags) {
        File qf = writeTemp(sql);
        if (qf == null) {
            Res res = new Res();
            res.err = "临时文件写入失败（rootfs/tmp 不可写）";
            return res;
        }
        String cached = mode;
        String[] tries = cached.length() > 0 ? new String[]{cached} : new String[]{"tcp", "sock"};
        Res last = null;
        for (int i = 0; i < tries.length; i++) {
            Res r = runOnce(db, tries[i], flags);
            if (r.ok()) {
                mode = tries[i];
                lastErr = "";
                return r;
            }
            last = r;
            if (cached.length() > 0) break;   // 已经定过的路子不再换
        }
        if (last == null) last = new Res();
        lastErr = last.brief(300);
        return last;
    }

    /**
     * 连接诊断：客户端在不在、socket 文件在不在、两种连接方式各自的真实回话。
     * 真机上排查「数据库在跑但连不上」就靠这一段。
     */
    public String diag() {
        StringBuilder sb = new StringBuilder();
        File cli = new File(launcher.getRootfs(), "usr/bin/mariadb");
        File sk = new File(launcher.getRootfs(), "root/wow/db/run/mysqld.sock");
        sb.append("客户端 /usr/bin/mariadb：").append(cli.isFile() ? "在" : "缺失");
        if (cli.isFile()) sb.append("（").append(cli.length()).append(" B）");
        sb.append("；socket 文件 ").append(sk.exists() ? "在" : "不存在");
        sb.append("；当前方式：").append(mode.length() == 0 ? "未定" : mode);

        String keep = mode;
        mode = "";
        String[] order = {"tcp", "sock"};
        for (int i = 0; i < order.length; i++) {
            Res r = runOnce("acore_auth", order[i], new String[]{"--batch", "--skip-column-names"});
            sb.append("\n").append(order[i]).append(" → rc=").append(r.rc).append("  ")
              .append(r.ok() ? "SELECT 1 成功" : r.brief(160));
        }
        mode = keep;
        return sb.toString();
    }

    // ---- 内部 ----

    private Res runOnce(String db, String m, String... flags) {
        Res res = new Res();
        try {
            StringBuilder cmd = new StringBuilder(CLIENT);
            cmd.append(' ');
            for (int i = 0; i < flags.length; i++) cmd.append(flags[i]).append(' ');
            cmd.append("--default-character-set=utf8mb4 ");
            if ("tcp".equals(m)) {
                cmd.append("--protocol=tcp -h").append(DB_HOST).append(" -P").append(DB_PORT).append(' ');
            } else {
                cmd.append("--protocol=socket").append(" --socket=").append(SOCK).append(' ');
            }
            cmd.append("-u").append(DB_USER).append(" -p").append(DB_PASS).append(' ')
               .append(db)
               .append(" < /tmp/dsh-query.sql")
               .append(" > /tmp/dsh-out.txt 2> /tmp/dsh-err.txt; echo RC=$?");

            /* rootfs 里只有 sh/dash/mariadb/server 这几个二进制，**没有 cat**。
               旧实现用 `cat /tmp/dsh-out.txt` 把结果回显到管道，于是每条查询都
               变成「/bin/sh: 1: cat: not found」、rc=1、输出空 —— 界面就表现成
               「account 表是空的」「item_template 读不到」。改成只回一个 RC，
               stdout/stderr 由 Java 直接读文件（rootfs/tmp 就在本应用目录下）。 */
            File fo = new File(launcher.getRootfs(), "tmp/dsh-out.txt");
            File fe = new File(launcher.getRootfs(), "tmp/dsh-err.txt");
            if (fo.exists()) fo.delete();
            if (fe.exists()) fe.delete();

            Process p = launcher.execInRootfs(cmd.toString());
            String all = ProotLauncher.drain(p);
            p.waitFor();
            if (all != null) {
                int k = all.lastIndexOf("RC=");
                if (k >= 0) {
                    String num = all.substring(k + 3).trim().split("\\s+")[0];
                    try { res.rc = Integer.parseInt(num); } catch (Throwable ignored) {}
                }
            }
            res.out = readSmall(fo);
            res.err = readSmall(fe);
            return res;
        } catch (Throwable t) {
            res.err = String.valueOf(t);
            return res;
        }
    }

    /** 读文本文件（最多 1MB），不存在返回空串 */
    private static String readSmall(File f) {
        if (f == null || !f.isFile()) return "";
        java.io.InputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[65536];
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 1048576) break;
            }
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }

    /** 把 SQL 写到 rootfs/tmp/dsh-query.sql，供重定向读取 */
    private File writeTemp(String sql) {
        try {
            File dir = new File(launcher.getRootfs(), "tmp");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = new File(dir, "dsh-query.sql");
            Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8");
            try {
                w.write(sql == null ? "" : sql);
                w.write("\n");
            } finally {
                w.close();
            }
            return f;
        } catch (Exception e) {
            return null;
        }
    }
}
