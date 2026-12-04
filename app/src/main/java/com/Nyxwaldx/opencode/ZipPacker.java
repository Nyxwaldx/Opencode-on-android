package com.Nyxwaldx.opencode;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 把容器里的一个目录打成 ZIP 流。
 *
 * 刻意不依赖任何 Android API，这样同样的代码可以在 JVM 上直接跑测试——
 * 符号链接、空目录、中文文件名这些边界情况才好验证。
 */
final class ZipPacker {

    interface Progress {
        void onProgress(int files, long bytes);
    }

    interface Cancel {
        boolean isCancelled();
    }

    static final class Result {
        final int files;
        final long bytes;

        Result(int files, long bytes) {
            this.files = files;
            this.bytes = bytes;
        }
    }

    private ZipPacker() {
    }

    /**
     * @param dir    待打包目录
     * @param base   ZIP 内的顶层目录名
     * @param raw    目标流（不会被关闭，由调用方管理）
     */
    static Result pack(File dir, String base, OutputStream raw, Progress progress, Cancel cancel)
            throws IOException {
        if (dir == null || !dir.isDirectory()) throw new IOException("不是文件夹");

        ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(raw, 64 * 1024));
        zos.setLevel(6);

        int[] files = new int[1];
        long[] bytes = new long[1];

        add(zos, dir, base, bytes, files, progress, cancel);
        zos.finish();
        zos.flush();

        return new Result(files[0], bytes[0]);
    }

    private static void add(ZipOutputStream zos, File f, String entry,
                            long[] bytes, int[] files, Progress progress, Cancel cancel)
            throws IOException {
        if (cancel != null && cancel.isCancelled()) throw new IOException("已取消");
        if (isSymlink(f)) return;          // /root 下有符号链接，跳过以免重复或成环

        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids == null || kids.length == 0) {
                zos.putNextEntry(new ZipEntry(entry + "/"));   // 空目录也要保留
                zos.closeEntry();
                return;
            }
            Arrays.sort(kids);
            for (File k : kids) {
                add(zos, k, entry + "/" + k.getName(), bytes, files, progress, cancel);
            }
            return;
        }

        if (!f.isFile()) return;           // 设备文件、FIFO 等一律跳过

        ZipEntry e = new ZipEntry(entry);
        e.setTime(f.lastModified());
        zos.putNextEntry(e);
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) {
                zos.write(buf, 0, r);
                bytes[0] += r;
            }
        }
        zos.closeEntry();

        files[0]++;
        if (progress != null && files[0] % 40 == 0) progress.onProgress(files[0], bytes[0]);
    }

    static boolean isSymlink(File f) {
        try {
            return !f.getCanonicalPath().equals(f.getAbsolutePath());
        } catch (IOException e) {
            return true;
        }
    }
}
