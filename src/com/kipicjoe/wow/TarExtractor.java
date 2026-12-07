package com.kipicjoe.wow;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

/**
 * 纯 Java tar 解析器。
 *
 * 为什么不用 shell 的 tar：
 *  Android 的 toybox tar 在 API 24-34 上对 --zstd / 长路径 / PAX 头的支持不一致，
 *  而且 exec 外部 tar 还要处理管道。自己解析 512 字节块最简单可控。
 *
 * 支持：uStar 前缀、GNU 'L' 长文件名、PAX 'x'/'g' 扩展头、目录 '5'、
 *      符号链接 '2'、普通文件 '0'。不支持稀疏文件与硬链接（数据集里没有）。
 */
public class TarExtractor {

    public interface Progress {
        /** @param name 当前文件名  @param done 已完成条目数 */
        void onEntry(String name, long done);
    }

    private static final int BLOCK = 512;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * 解压 tar 流到 dest 目录。
     * @return 解压的条目数
     */
    public static long extract(InputStream in, File dest, Progress cb) throws IOException {
        dest.mkdirs();
        String destCanon = dest.getCanonicalPath();

        byte[] hdr = new byte[BLOCK];
        long count = 0;
        String pendingName = null;
        long pendingSize = -1;

        while (true) {
            int n = readFully(in, hdr);
            if (n < BLOCK) break;
            if (isZeroBlock(hdr)) break;

            String name = cstr(hdr, 0, 100);
            long size = octal(hdr, 124, 12);
            int type = hdr[156] & 0xFF;
            String link = cstr(hdr, 157, 100);
            String prefix = cstr(hdr, 345, 155);
            int mode = (int) octal(hdr, 100, 8);

            // GNU 长文件名：内容就是下一个条目的真实名字
            if (type == 'L') {
                byte[] b = new byte[(int) size];
                readFully(in, b);
                skipPad(in, size);
                pendingName = new String(b, UTF8).replace("\0", "").trim();
                continue;
            }

            // PAX 扩展头
            if (type == 'x' || type == 'g') {
                byte[] b = new byte[(int) size];
                readFully(in, b);
                skipPad(in, size);
                String pax = new String(b, UTF8);
                String pn = paxValue(pax, "path");
                if (pn != null) pendingName = pn;
                String ps = paxValue(pax, "size");
                if (ps != null) {
                    try { pendingSize = Long.parseLong(ps.trim()); } catch (Exception ignored) {}
                }
                continue;
            }

            if (pendingName != null) { name = pendingName; pendingName = null; }
            if (pendingSize >= 0) { size = pendingSize; pendingSize = -1; }
            if (prefix.length() > 0 && !name.startsWith("/")) name = prefix + "/" + name;

            File out = new File(dest, name);
            String outCanon = out.getCanonicalPath();
            // 路径逃逸防护
            if (!outCanon.equals(destCanon) && !outCanon.startsWith(destCanon + File.separator)) {
                skip(in, size);
                skipPad(in, size);
                continue;
            }

            if (type == '5') {
                out.mkdirs();
            } else if (type == '2') {
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try {
                    if (out.exists()) out.delete();
                    createSymlink(link, out.getAbsolutePath());
                } catch (Exception ignored) {
                    // Android 某些分区不允许 symlink，降级为普通文件占位
                }
            } else if (type == '0' || type == 0 || type == '7') {
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                FileOutputStream fos = new FileOutputStream(out);
                try {
                    copy(in, fos, size);
                } finally {
                    fos.close();
                }
                if (mode > 0) {
                    try {
                        out.setExecutable((mode & 0100) != 0, false);
                        out.setReadable((mode & 0400) != 0, false);
                        out.setWritable((mode & 0200) != 0, false);
                    } catch (Exception ignored) {}
                }
            } else {
                skip(in, size);
            }

            skipPad(in, size);
            count++;
            if (cb != null && (count % 200 == 0 || type == '5')) {
                cb.onEntry(name, count);
            }
        }
        if (cb != null) cb.onEntry("", count);
        return count;
    }

    // ── 内部工具 ──

    private static void createSymlink(String target, String linkPath) throws Exception {
        // 反射调用 android.system.Os.symlink，避免 API < 21 的类加载失败
        Class<?> os = Class.forName("android.system.Os");
        os.getMethod("symlink", String.class, String.class)
          .invoke(null, target, linkPath);
    }

    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) break;
            off += r;
        }
        return off;
    }

    private static void copy(InputStream in, FileOutputStream out, long size)
            throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = size;
        while (left > 0) {
            int want = (int) Math.min(buf.length, left);
            int r = in.read(buf, 0, want);
            if (r < 0) break;
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static void skip(InputStream in, long n) throws IOException {
        long left = n;
        byte[] buf = new byte[8192];
        while (left > 0) {
            int want = (int) Math.min(buf.length, left);
            int r = in.read(buf, 0, want);
            if (r < 0) break;
            left -= r;
        }
    }

    private static void skipPad(InputStream in, long size) throws IOException {
        long rem = size % BLOCK;
        if (rem != 0) skip(in, BLOCK - rem);
    }

    private static boolean isZeroBlock(byte[] b) {
        for (int i = 0; i < b.length; i++) if (b[i] != 0) return false;
        return true;
    }

    private static String cstr(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, UTF8);
    }

    private static long octal(byte[] b, int off, int len) {
        String s = cstr(b, off, len).trim();
        if (s.length() == 0) return 0;
        // 二进制修补：有些 tar 用 256 进制（高位置 1）
        if ((b[off] & 0x80) != 0) return 0;
        try {
            return Long.parseLong(s, 8);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String paxValue(String pax, String key) {
        // PAX 格式：<len> <key>=<value>\n
        String needle = " " + key + "=";
        int i = pax.indexOf(needle);
        if (i < 0) return null;
        int start = i + needle.length();
        int end = pax.indexOf('\n', start);
        return end < 0 ? pax.substring(start) : pax.substring(start, end);
    }
}
