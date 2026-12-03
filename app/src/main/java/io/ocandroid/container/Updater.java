package io.ocandroid.container;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * In-app updater for the OpenCode engine.
 *
 * <p>OpenCode 2.x is no longer published to npm; starting with 2.2.0 the
 * binaries live on GitHub Releases ({@code anomalyco/opencode}). So the update
 * channel here queries the GitHub Releases API, picks the
 * {@code opencode-linux-arm64-musl.tar.gz} asset, and swaps it in. Downloads run
 * on the system HTTPS stack, so nothing inside the container needs curl or TLS.
 */
public final class Updater {

    private static final String REPO = "anomalyco/opencode";
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String ASSET = "opencode-linux-arm64-musl.tar.gz";

    public interface Cb {
        void onStatus(String text, int percent);

        void onDone(String version);

        void onError(String msg);
    }

    private Updater() {
    }

    /** Returns [version, assetUrl] of the latest stable release. */
    public static String[] latest() throws IOException {
        HttpURLConnection c = open(API, "application/vnd.github+json");
        try {
            JSONObject o = new JSONObject(readAll(c.getInputStream()));
            String tag = o.getString("tag_name");
            String version = tag.startsWith("v") ? tag.substring(1) : tag;
            JSONArray assets = o.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (ASSET.equals(a.optString("name"))) {
                    return new String[]{version, a.getString("browser_download_url")};
                }
            }
            throw new IOException("该版本没有 arm64-musl 资产");
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("解析发布信息失败: " + e.getMessage());
        } finally {
            c.disconnect();
        }
    }

    /**
     * Downloads and installs {@code version} into {@code binDir}/opencode.
     * The caller must stop the container first.
     */
    public static void install(String version, String url, File binDir, File tmpDir, Cb cb) throws IOException {
        File work = new File(tmpDir, "update");
        Container.deleteTree(work);
        if (!work.mkdirs()) throw new IOException("无法创建临时目录");

        File tgz = new File(work, "oc.tar.gz");
        cb.onStatus("下载 OpenCode " + version + "…", 0);
        download(url, tgz, cb);

        cb.onStatus("解压…", 96);
        TarGz.extract(tgz, work, null);

        // 2.x tarball holds a single top-level "opencode"; older npm layout used
        // package/bin/opencode. Accept either.
        File src = new File(work, "opencode");
        if (!src.exists()) src = new File(work, "package/bin/opencode");
        if (!src.exists() || src.length() < 20L * 1024 * 1024) {
            throw new IOException("升级包内容异常（找不到 opencode 二进制）");
        }

        File dst = new File(binDir, "opencode");
        File staged = new File(binDir, "opencode.new");
        copy(src, staged);
        staged.setExecutable(true, false);
        if (dst.exists() && !dst.delete()) {
            throw new IOException("无法替换旧版本（可能仍在运行，请先关闭终端）");
        }
        if (!staged.renameTo(dst)) {
            throw new IOException("写入新版本失败");
        }
        dst.setExecutable(true, false);
        Container.deleteTree(work);
        cb.onDone(version);
    }

    private static void download(String url, File out, Cb cb) throws IOException {
        HttpURLConnection c = open(url, "application/octet-stream");
        long total = c.getContentLengthLong();
        try (InputStream in = new BufferedInputStream(c.getInputStream(), 1 << 16);
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            long done = 0, last = -1;
            int r;
            while ((r = in.read(buf)) > 0) {
                fos.write(buf, 0, r);
                done += r;
                if (total > 0) {
                    int pct = (int) (done * 95 / total);
                    if (pct != last) {
                        last = pct;
                        cb.onStatus("下载 " + (done >> 20) + " MB / " + (total >> 20) + " MB", pct);
                    }
                }
            }
            fos.getFD().sync();
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String accept) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "OpenCodeContainer-Android");
        c.setRequestProperty("Accept", accept);
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            c.disconnect();
            throw new IOException("HTTP " + code + (code == 403 ? "（GitHub API 限流，请稍后再试）" : ""));
        }
        return c;
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int r;
            while ((r = i.read(b)) > 0) bo.write(b, 0, r);
            return bo.toString("UTF-8");
        }
    }

    private static void copy(File src, File dst) throws IOException {
        try (InputStream in = new BufferedInputStream(new java.io.FileInputStream(src), 1 << 16);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] b = new byte[1 << 16];
            int r;
            while ((r = in.read(b)) > 0) out.write(b, 0, r);
        }
    }

    /** Compares dotted numeric versions; a leading "v" and suffixes are ignored. */
    public static int compare(String a, String b) {
        String[] x = clean(a).split("[.-]");
        String[] y = clean(b).split("[.-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int xi = i < x.length ? num(x[i]) : 0;
            int yi = i < y.length ? num(y[i]) : 0;
            if (xi != yi) return xi < yi ? -1 : 1;
        }
        return 0;
    }

    private static String clean(String s) {
        s = s.trim();
        return s.startsWith("v") ? s.substring(1) : s;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
