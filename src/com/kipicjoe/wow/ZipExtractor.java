package com.kipicjoe.wow;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 纯 Java 的 zip 解压器。
 *
 * 为什么用它而不是 zstd：
 *   zstd 是 glibc 动态二进制，在 Android 上会因为 seccomp 拦截
 *   （rseq / clone3 / mprotect 加执行权限）收到 SIGSYS(31)，退出码 159。
 *   而 java.util.zip 是 ART 运行时自带的实现，跑在 App 自己的进程里，
 *   不 fork、不 exec、不碰 seccomp，永远不会出这类问题。
 *
 * 代价：zip 的 deflate 压缩率低于 zstd，同样内容包会大 40%~70%。
 */
public class ZipExtractor {

    /** 进度回调，每 500 个条目一次 */
    public interface Progress {
        void onProgress(long entries);
    }

    /** 最近一次失败原因 */
    private String lastErr = "";

    public String lastError() { return lastErr; }

    /**
     * 从流里解 zip 到 dest。
     * @return 解出的文件数；失败返回 -1
     */
    public long extract(InputStream src, File dest, Progress cb) {
        lastErr = "";
        if (src == null) { lastErr = "输入流为空"; return -1; }
        if (dest == null) { lastErr = "目标目录为空"; return -1; }
        if (!dest.exists() && !dest.mkdirs()) {
            lastErr = "无法创建目标目录: " + dest.getAbsolutePath();
            return -1;
        }

        ZipInputStream zis = null;
        long n = 0;
        String destPath;
        try {
            destPath = dest.getCanonicalPath();
        } catch (IOException e) {
            lastErr = "目标路径解析失败: " + e.getMessage();
            return -1;
        }

        try {
            zis = new ZipInputStream(new BufferedInputStream(src, 1 << 20));
            byte[] buf = new byte[1 << 20];
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                if (name == null || name.length() == 0) continue;

                File out = new File(dest, name);
                // 防路径逃逸：解出来的绝对路径必须在 dest 下面
                if (!out.getCanonicalPath().startsWith(destPath + File.separator)
                        && !out.getCanonicalPath().equals(destPath)) {
                    continue;
                }

                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }

                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();

                FileOutputStream fos = null;
                try {
                    fos = new FileOutputStream(out);
                    int len;
                    while ((len = zis.read(buf)) > 0) {
                        fos.write(buf, 0, len);
                    }
                } catch (IOException ioe) {
                    lastErr = "写入失败 " + name + ": " + ioe.getMessage();
                    return -1;
                } finally {
                    if (fos != null) try { fos.close(); } catch (IOException ignored) {}
                }

                // zip 不保存 Unix 权限位，边解边补 x 位，
                // 免得解完一半失败时留下不可执行的 rootfs。
                maybeExec(out, name);
                zis.closeEntry();
                n++;
                if (cb != null && n % 500 == 0) cb.onProgress(n);
            }
        } catch (IOException e) {
            lastErr = "zip 解析失败（第 " + n + " 个条目后）: " + e.getMessage();
            return -1;
        } catch (Throwable t) {
            lastErr = "解压异常: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            return -1;
        } finally {
            if (zis != null) try { zis.close(); } catch (IOException ignored) {}
        }

        if (n == 0) {
            lastErr = "zip 里没有任何条目（文件可能不是 zip，或已损坏）";
            return -1;
        }
        return n;
    }

    /**
     * zip 不携带 Unix 权限位（ZipInputStream 拿不到 external attributes），
     * 解压出来的文件一律是 644。rootfs 里的二进制和 .so 必须补回 755，
     * 否则 proot 报 "'/bin/sh' is not executable"。
     */
    private static void maybeExec(java.io.File f, String name) {
        boolean want = false;
        if (name.startsWith("usr/bin/") || name.startsWith("usr/sbin/")
                || name.startsWith("bin/") || name.startsWith("sbin/")) want = true;
        if (name.contains(".so")) want = true;
        if (!want) return;
        f.setExecutable(true, false);
        f.setReadable(true, false);
        if (!f.canExecute()) {
            try { android.system.Os.chmod(f.getAbsolutePath(), 0755); } catch (Throwable ignored) { }
        }
    }
}
