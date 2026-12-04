package com.Nyxwaldx.opencode;

import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

/**
 * Minimal streaming tar (ustar/pax/GNU) + gzip extractor.
 *
 * Android ships no tar binary before the container exists, so the rootfs has to
 * be unpacked by the app itself. Handles the subset produced by Alpine's
 * minirootfs: regular files, dirs, symlinks, hardlink-as-copy, pax headers and
 * GNU long names.
 */
public final class TarGz {

    public interface Listener {
        void onProgress(long bytesDone);
    }

    private static final int BLOCK = 512;

    private TarGz() {
    }

    public static void extract(File tarGz, File dest, Listener l) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(tarGz), 1 << 16)) {
            extractStream(in, dest, l);
        }
    }

    public static void extractAsset(InputStream asset, File dest, Listener l) throws IOException {
        extractStream(new BufferedInputStream(asset, 1 << 16), dest, l);
    }

    private static void extractStream(InputStream raw, File dest, Listener l) throws IOException {
        GZIPInputStream gz = new GZIPInputStream(raw, 1 << 16);
        byte[] hdr = new byte[BLOCK];
        long total = 0;
        long lastReport = 0;

        String paxPath = null;
        String paxLink = null;
        long paxSize = -1;

        if (!dest.exists() && !dest.mkdirs()) {
            throw new IOException("cannot create " + dest);
        }
        String destRoot = dest.getCanonicalPath();

        while (true) {
            int n = readFully(gz, hdr, BLOCK);
            if (n == 0) {
                break;
            }
            if (allZero(hdr)) {
                break;
            }
            long size = parseNumber(hdr, 124, 12);
            char type = (char) (hdr[156] & 0xff);

            if (type == 'x' || type == 'g' || type == 'X') {
                byte[] data = new byte[(int) size];
                if (size > 0) {
                    readFully(gz, data, (int) size);
                }
                skipPadding(gz, size);
                total += size;
                if (type != 'g') {
                    String[] kv = parsePax(data);
                    if (kv[0] != null) paxPath = kv[0];
                    if (kv[1] != null) paxLink = kv[1];
                    if (kv[2] != null) {
                        try {
                            paxSize = Long.parseLong(kv[2]);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                continue;
            }
            if (type == 'L' || type == 'K') {
                byte[] data = new byte[(int) size];
                if (size > 0) {
                    readFully(gz, data, (int) size);
                }
                skipPadding(gz, size);
                String s = new String(data, StandardCharsets.UTF_8);
                int z = s.indexOf('\0');
                if (z >= 0) s = s.substring(0, z);
                if (type == 'L') paxPath = s;
                else paxLink = s;
                continue;
            }

            String name = paxPath != null ? paxPath : cstr(hdr, 0, 100);
            String prefix = cstr(hdr, 345, 155);
            if (paxPath == null && prefix.length() > 0) {
                name = prefix + "/" + name;
            }
            String link = paxLink != null ? paxLink : cstr(hdr, 157, 100);
            long realSize = paxSize >= 0 ? paxSize : size;
            int mode = (int) parseNumber(hdr, 100, 8);

            paxPath = null;
            paxLink = null;
            paxSize = -1;

            if (name.isEmpty() || name.equals("./") || name.equals(".")) {
                if (realSize > 0) {
                    skipFully(gz, realSize);
                    skipPadding(gz, realSize);
                }
                continue;
            }
            name = stripLeadingDotSlash(name);
            File out = new File(dest, name);
            String canon = out.getCanonicalPath();
            if (!canon.equals(destRoot) && !canon.startsWith(destRoot + File.separator)) {
                if (realSize > 0) {
                    skipFully(gz, realSize);
                    skipPadding(gz, realSize);
                }
                continue;
            }

            switch (type) {
                case '5':
                    out.mkdirs();
                    break;
                case '2':
                    ensureParent(out);
                    deleteIfExists(out);
                    try {
                        Os.symlink(link, out.getAbsolutePath());
                    } catch (ErrnoException e) {
                        // Fall back to a copy when symlinks are unavailable.
                        writeEmpty(out);
                    }
                    break;
                case '1':
                    ensureParent(out);
                    deleteIfExists(out);
                    copyFile(new File(dest, link), out);
                    break;
                case '0':
                case '\0':
                case '7':
                default:
                    ensureParent(out);
                    deleteIfExists(out);
                    if (realSize > 0) {
                        try (FileOutputStream fos = new FileOutputStream(out)) {
                            copyBytes(gz, fos, realSize);
                            // fsync only the few large payloads: doing it for
                            // every file costs hundreds of ms each on eMMC and
                            // dominated the unpack time.
                            if (realSize >= (1L << 20)) fos.getFD().sync();
                        }
                    } else {
                        writeEmpty(out);
                    }
                    applyMode(out, mode);
                    if (realSize > 0) {
                        skipPadding(gz, realSize);
                        total += realSize;
                        if (l != null && total - lastReport > (4L << 20)) {
                            lastReport = total;
                            l.onProgress(total);
                        }
                    }
                    continue;
            }
            applyMode(out, mode);
            if (realSize > 0) {
                skipFully(gz, realSize);
                skipPadding(gz, realSize);
                total += realSize;
            }
        }
        if (l != null) {
            l.onProgress(total);
        }
    }

    private static void applyMode(File f, int mode) {
        if (mode == 0) return;
        f.setReadable(true, false);
        if ((mode & 0200) != 0) f.setWritable(true, true);
        if ((mode & 0111) != 0) f.setExecutable(true, false);
    }

    private static void writeEmpty(File f) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[0]);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        if (!src.exists()) {
            writeEmpty(dst);
            return;
        }
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        }
    }

    private static void deleteIfExists(File f) {
        if (f.exists() && !f.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static void ensureParent(File f) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.exists() && !p.mkdirs()) {
            throw new IOException("mkdirs failed: " + p);
        }
    }

    private static String stripLeadingDotSlash(String n) {
        while (n.startsWith("./")) n = n.substring(2);
        return n;
    }

    private static String[] parsePax(byte[] data) {
        String path = null, link = null, size = null;
        int off = 0;
        while (off < data.length) {
            int sp = -1;
            for (int i = off; i < data.length && i < off + 24; i++) {
                if (data[i] == ' ') {
                    sp = i;
                    break;
                }
            }
            if (sp < 0) break;
            int len;
            try {
                len = Integer.parseInt(new String(data, off, sp - off, StandardCharsets.US_ASCII).trim());
            } catch (NumberFormatException e) {
                break;
            }
            if (len <= 0 || off + len > data.length) break;
            String rec = new String(data, sp + 1, off + len - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) {
                String k = rec.substring(0, eq);
                String v = rec.substring(eq + 1);
                if (k.equals("path")) path = v;
                else if (k.equals("linkpath")) link = v;
                else if (k.equals("size")) size = v;
            }
            off += len;
        }
        return new String[]{path, link, size};
    }

    private static long parseNumber(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) {
            long v = b[off] & 0x7f;
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xff);
            return v;
        }
        int end = off + len;
        while (off < end && (b[off] == ' ' || b[off] == 0)) off++;
        long v = 0;
        boolean any = false;
        while (off < end) {
            byte c = b[off++];
            if (c < '0' || c > '7') break;
            v = v * 8 + (c - '0');
            any = true;
        }
        return any ? v : 0;
    }

    private static String cstr(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(off + len, b.length);
        while (end < max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static boolean allZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (BLOCK - (size % BLOCK)) % BLOCK;
        skipFully(in, pad);
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        byte[] buf = new byte[4096];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) throw new IOException("unexpected EOF while skipping");
            n -= r;
        }
    }

    private static void copyBytes(InputStream in, FileOutputStream out, long n) throws IOException {
        byte[] buf = new byte[1 << 16];
        while (n > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (r < 0) throw new IOException("unexpected EOF in file body");
            out.write(buf, 0, r);
            n -= r;
        }
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(buf, got, len - got);
            if (r < 0) return got;
            got += r;
        }
        return got;
    }
}
