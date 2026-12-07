package com.kipicjoe.wow;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 数据包导入：tar.zst 流式解到目标目录。
 *
 * 三条硬性约束（都踩过坑）：
 *  1) 不落中间 .tar —— data 解压后 3.1GB，落盘撑爆存储
 *  2) 不从 cacheDir 中转 —— 1.2GB 的包复制一份直接吃掉两倍空间，这是 data 导入失败的根因
 *  3) 必须消费 zstd 的 stderr —— 不读会写满 64KB 管道缓冲，zstd 阻塞，主线程等 stdout 也阻塞，双向死锁
 */
public class DataImporter {

    public interface Progress {
        /** @param msg 当前动作  @param pct 0-100，负数表示不确定 */
        void step(String msg, int pct);
    }

    private final ProotLauncher launcher;
    private volatile String lastErr = "";

    public DataImporter(ProotLauncher l) {
        this.launcher = l;
    }

    /** 从本地文件解压 */
    public long extractZst(File src, File dest, TarExtractor.Progress cb) {
        if (src == null || !src.exists()) {
            lastErr = "源文件不存在";
            return -1;
        }
        InputStream in = null;
        try {
            in = new FileInputStream(src);
            return extractZstStream(in, dest, cb);
        } catch (Exception e) {
            lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
            return -1;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * 从任意流解压 —— SAF 的 URI 流直接喂给 zstd 的 stdin，省掉 cacheDir 中转。
     * @return 解压条目数；失败返回 -1，原因在 lastErr
     */
    public long extractZstStream(final InputStream src, File dest, final TarExtractor.Progress cb) {
        File base = launcher.getBase();
        File zstd = new File(launcher.nativeLibDir(), "libzstd.so");
        File ld = new File(launcher.nativeLibDir(), "libld.so");
        if (!zstd.exists() || !ld.exists()) {
            lastErr = "lib/arm64-v8a 里的 zstd 或 ld 缺失: zstd=" + zstd.exists()
                    + " ld=" + ld.exists();
            return -1;
        }
        if (dest == null) {
            lastErr = "目标目录为空";
            return -1;
        }

        dest.mkdirs();
        if (!dest.exists()) {
            lastErr = "无法创建目标目录 " + dest.getAbsolutePath();
            return -1;
        }

        // 空间预检：至少要有 512MB 余量（data 包需要 3.1GB，但这里只做底线判断）
        long free = dest.getUsableSpace();
        if (free > 0 && free < 512L * 1024 * 1024) {
            lastErr = "存储空间不足，剩余 " + (free / 1024 / 1024) + " MB";
            return -1;
        }

        Process p = null;
        Thread feeder = null;
        Thread errEater = null;
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        try {
            ProcessBuilder pb = new ProcessBuilder(
                    ld.getAbsolutePath(),
                    "--library-path", base.getAbsolutePath(),
                    zstd.getAbsolutePath(),
                    "-d", "-c");
            // SIGSYS(退出码 159) 的主因：glibc 2.35+ 启动时调 rseq()，
            // Android 的 seccomp 白名单里没有它，直接 KILL。
            // 关掉 rseq 后 glibc 退回普通互斥实现，解压行为不受影响。
            pb.environment().put("GLIBC_TUNABLES", "glibc.pthread.rseq=0");
            // 沙箱里找不到 TERM/HOME 之类时部分库会走异常分支，补上最低限度
            pb.environment().put("HOME", "/root");
            pb.environment().put("PATH", "/usr/bin:/bin");
            p = pb.start();
            final Process fp = p;

            // 1) 喂 stdin —— 独立线程，否则与主线程读 stdout 互等
            feeder = new Thread(new Feeder(p, src), "zstd-feed");
            feeder.start();

            // 2) 消费 stderr —— 不读会死锁
            errEater = new Thread(new ErrEater(p, errBuf), "zstd-err");
            errEater.start();

            // 3) 主线程解 tar
            long n = TarExtractor.extract(p.getInputStream(), dest, cb);

            // 4) 等 zstd 退出并检查退出码
            int code = p.waitFor();
            try { feeder.join(3000); } catch (Exception ignored) {}
            try { errEater.join(3000); } catch (Exception ignored) {}

            if (code != 0) {
                String err = errBuf.toString().trim();
                lastErr = "zstd 退出码 " + code + (err.isEmpty() ? "" : "：" + err);
                return -1;
            }
            if (n <= 0) {
                lastErr = "tar 条目数为 0（包可能是空的或损坏）";
                return -1;
            }
            return n;

        } catch (Exception e) {
            lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
            return -1;
        } finally {
            if (feeder != null) try { feeder.join(2000); } catch (Exception ignored) {}
            if (errEater != null) try { errEater.join(2000); } catch (Exception ignored) {}
            if (p != null) try { p.destroy(); } catch (Exception ignored) {}
        }
    }

    public String lastError() {
        return lastErr == null ? "" : lastErr;
    }

    /** 三个包的目标目录（相对于 rootfs 根） */
    public File targetFor(String kind) {
        File rootfs = launcher.getRootfs();
        if ("rootfs".equals(kind)) return rootfs;
        if ("db".equals(kind)) return new File(rootfs, "root/wow/db");
        if ("data".equals(kind)) return new File(rootfs, "root/wow/data");
        return null;
    }

    /** 检查某个包是否已经导入过（标志文件） */
    public boolean isImported(String kind) {
        return new File(launcher.getBase(), ".imported-" + kind).exists();
    }

    /**
     * 用目录内容判断是否真的解压过 —— 标志文件先写了但解压中途失败的情况要能识别。
     * data 有 22286 个条目，中途失败不会写标志文件，但目录可能半满。
     */
    public boolean hasContent(String kind) {
        File d = targetFor(kind);
        if (d == null || !d.exists()) return false;
        if ("data".equals(kind)) {
            // 两个关键哨兵：DBC 最关键的一张表 + maps 目录
            return new File(d, "Data/dbc/Map.dbc").exists()
                    && new File(d, "Data/maps").isDirectory();
        }
        if ("db".equals(kind)) {
            return new File(d, "data/mysql").isDirectory();
        }
        return true;
    }

    public void markImported(String kind) {
        try {
            new File(launcher.getBase(), ".imported-" + kind).createNewFile();
        } catch (Exception ignored) {}
    }

    /** 把输入流喂给 zstd 的 stdin —— 必须是 static 具名类，匿名类会让 d8 崩 */
    static class Feeder implements Runnable {
        private final Process p;
        private final InputStream src;

        Feeder(Process p, InputStream s) {
            this.p = p;
            this.src = s;
        }

        public void run() {
            OutputStream os = null;
            try {
                os = p.getOutputStream();
                byte[] b = new byte[256 * 1024];
                int r;
                while ((r = src.read(b)) > 0) os.write(b, 0, r);
                os.flush();
            } catch (Exception ignored) {
            } finally {
                if (os != null) try { os.close(); } catch (Exception ignored) {}
                try { src.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** 消费 zstd 的 stderr —— 不读会写满管道缓冲导致死锁 */
    static class ErrEater implements Runnable {
        private final Process p;
        private final ByteArrayOutputStream buf;

        ErrEater(Process p, ByteArrayOutputStream b) {
            this.p = p;
            this.buf = b;
        }

        public void run() {
            InputStream es = null;
            try {
                es = p.getErrorStream();
                byte[] b = new byte[8192];
                int r;
                while ((r = es.read(b)) > 0) {
                    if (buf.size() < 8192) buf.write(b, 0, r);
                }
            } catch (Exception ignored) {
            } finally {
                if (es != null) try { es.close(); } catch (Exception ignored) {}
            }
        }
    }
}
