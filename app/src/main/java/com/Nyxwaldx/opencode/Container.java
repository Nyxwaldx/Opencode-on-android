package com.Nyxwaldx.opencode;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Owns the on-disk container layout and the wtermd child process.
 *
 * <pre>
 * files/
 *   bin/     proot, loader, libtalloc, libandroid-shmem, wtermd, opencode
 *   rootfs/  Alpine minirootfs
 *   home/    bind-mounted on /root (persistent, shared by all tabs)
 *   share/   bind-mounted on /sdcard (shared by all tabs)
 *   tmp/<id>/proot   PROOT_TMP_DIR, one per tab
 *   tmp/<id>/guest   bind-mounted on /tmp, one per tab
 * </pre>
 */
public final class Container {

    private static final String TAG = "OCContainer";

    public interface Listener {
        void onStatus(String text, int percent);

        void onOutput(byte[] data);

        void onExit(int code);

        void onLog(String msg);
    }

    private final Context app;
    private final File files;
    private final File bin;
    private final File rootfs;
    private final File home;
    private final File share;
    private final File tmpRoot;
    private final File tmp;
    private final File guestTmp;

    private Process proc;
    private OutputStream stdin;
    private Thread reader;
    private Thread errReader;
    private volatile boolean running;

    /** Result of the last start-up probe, shown in the diagnostics dialog. */
    private volatile String envReport = "(尚未探测)";
    /** Last stage reached, so a stuck startup can be located remotely. */
    private volatile String stage = "未开始";

    public Container(Context ctx, String tabId) {
        this.app = ctx.getApplicationContext();
        this.files = app.getFilesDir();
        this.bin = new File(files, "bin");
        this.rootfs = new File(files, "rootfs");
        this.home = new File(files, "home");
        this.share = new File(files, "share");
        this.tmpRoot = new File(files, "tmp/" + tabId);
        this.tmp = new File(tmpRoot, "proot");
        this.guestTmp = new File(tmpRoot, "guest");
    }

    /** Removes this tab's private temp dirs (call after {@link #stop()}). */
    public void cleanup() {
        deleteTree(tmpRoot);
    }

    public File homeDir() {
        return home;
    }

    /** Files dropped from a PC over the LAN; bind-mounted at /sdcard. */
    public File shareDir() {
        return share;
    }

    /** This tab's /tmp inside the guest; wiped when the tab closes. */
    public File guestTmpDir() {
        return guestTmp;
    }

    public boolean isPrepared() {
        return new File(rootfs, ".oc_installed").exists() && new File(bin, "opencode").exists();
    }

    // ---------------------------------------------------------------- install

    /** Idempotent first-run unpack; safe to call on every launch. */
    public void prepare(Listener l) throws IOException {
        // The engine alone expands to 245 MB; leave headroom for the rootfs and
        // session data so we fail with a readable message instead of ENOSPC.
        long free = app.getFilesDir().getUsableSpace();
        if (free > 0 && free < (320L << 20)) {
            throw new IOException("存储空间不足：需要约 320 MB 可用空间，当前仅 "
                    + (free >> 20) + " MB");
        }
        bin.mkdirs();
        home.mkdirs();
        share.mkdirs();
        tmp.mkdirs();
        guestTmp.mkdirs();

        stage = "复制运行时组件";
        String[] bins = {"proot", "proot-loader", "libtalloc.so.2", "libandroid-shmem.so", "wtermd"};
        for (int i = 0; i < bins.length; i++) {
            stage = "复制 " + bins[i];
            l.onStatus("解压运行时组件 " + (i + 1) + "/" + bins.length, 2 + i * 2);
            File out = new File(bin, bins[i]);
            copyAsset("bin/" + bins[i], out, -1);
            out.setExecutable(true, false);
            out.setReadable(true, false);
        }

        // Prove that this environment still lets us exec a bundled binary before
        // we spend a minute unpacking 245 MB. Virtualising sandboxes (VirtualPlay,
        // dual-app helpers, parallel spaces) redirect the data dir and often
        // block or deadlock on exec of app-private files; without this probe the
        // UI would sit on "preparing" forever with nothing to report.
        stage = "检查运行环境";
        l.onStatus("检查运行环境…", 12);
        Run pr = runBounded(new String[]{new File(bin, "proot").getAbsolutePath(), "--version"},
                bin, bin.getAbsolutePath(), 8000);
        if (pr.failed()) {
            throw new IOException(execBlockedMessage("proot 无法执行", pr));
        }
        envReport = buildEnvReport(pr.out.trim());
        l.onLog("probe: " + envReport.replace('\n', ' '));

        if (!new File(rootfs, ".oc_installed").exists()) {
            deleteTree(rootfs);
            rootfs.mkdirs();
            stage = "展开 rootfs";
            l.onStatus("展开 Alpine rootfs…", 14);
            long[] last = {0};
            try (InputStream in = app.getAssets().open("rootfs.tar.gz")) {
                TarGz.extractAsset(in, rootfs, done -> {
                    if (done - last[0] > (2L << 20)) {
                        last[0] = done;
                        // rootfs expands to ~16 MB; creep 14% -> 24% by bytes.
                        int pct = 14 + (int) Math.min(10, (done >> 20) / 2);
                        l.onStatus("展开 Alpine rootfs… " + (done >> 20) + " MB", pct);
                    }
                });
            }
            writeText(new File(rootfs, ".oc_installed"), "1");
        }

        File opencode = new File(bin, "opencode");
        if (!opencode.exists() || opencode.length() < 50L * 1024 * 1024) {
            stage = "解压引擎";
            l.onStatus("解压 OpenCode 引擎…", 25);
            File part = new File(bin, "opencode.part");
            AssetManager am = app.getAssets();
            try (InputStream raw = am.open("opencode.gz");
                 GZIPInputStream in = new GZIPInputStream(raw, 1 << 16);
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                long done = 0, last = 0;
                int r;
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    done += r;
                    if (done - last > (8L << 20)) {
                        last = done;
                        int pct = 25 + (int) (done * 45 / (245L << 20));
                        l.onStatus("解压 OpenCode 引擎… " + (done >> 20) + " MB", Math.min(pct, 70));
                    }
                }
                out.getFD().sync();
            }
            if (opencode.exists()) //noinspection ResultOfMethodCallIgnored
                opencode.delete();
            if (!part.renameTo(opencode)) {
                // Redirected / sandboxed filesystems sometimes refuse rename
                // across their virtual mount points; fall back to a plain copy
                // instead of failing after unpacking 245 MB.
                try (InputStream in = new FileInputStream(part);
                     FileOutputStream out = new FileOutputStream(opencode)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                if (opencode.length() < 50L * 1024 * 1024) {
                    throw new IOException("cannot install opencode");
                }
            }
            opencode.setExecutable(true, false);
        }

        stage = "配置网络";
        l.onStatus("配置网络…", 72);
        writeResolvConf();

        stage = "就绪";
        l.onStatus("就绪", 100);
        l.onLog("prepare done");
    }

    /**
     * Runs a command with a hard wall-clock cap. A sandbox that intercepts
     * {@code execve} can leave {@code Process.start()} blocked forever, so the
     * call happens on a throw-away daemon thread that we simply stop waiting on.
     */
    private static Run runBounded(String[] cmd, File dir, String libPath, long timeoutMs) {
        final Run r = new Run();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread t = new Thread(() -> {
            Process p = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                if (dir != null) pb.directory(dir);
                pb.redirectErrorStream(true);
                if (libPath != null) pb.environment().put("LD_LIBRARY_PATH", libPath);
                p = pb.start();
                try (InputStream in = p.getInputStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        synchronized (buf) {
                            if (buf.size() < 16384) buf.write(b, 0, n);
                        }
                    }
                }
                if (p.waitFor(2, TimeUnit.SECONDS)) r.exit = p.exitValue();
            } catch (Exception e) {
                synchronized (buf) {
                    try {
                        buf.write(("ERR " + e.getClass().getSimpleName() + ": " + e.getMessage())
                                .getBytes("UTF-8"));
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                if (p != null) p.destroy();
            }
        }, "oc-probe");
        t.setDaemon(true);
        t.start();
        try {
            t.join(timeoutMs);
        } catch (InterruptedException ignored) {
        }
        synchronized (buf) {
            r.out = new String(buf.toByteArray());
        }
        if (t.isAlive()) r.timedOut = true;
        return r;
    }

    private static final class Run {
        boolean timedOut;
        int exit = -1;
        String out = "";

        /**
         * Conservative: exit codes vary between proot builds, so only clearly
         * bad outcomes count as failure. Anything ambiguous is reported later
         * by the real launch instead of blocking every installation.
         */
        boolean failed() {
            if (timedOut) return true;
            String s = out == null ? "" : out;
            if (s.startsWith("ERR ")) return true;
            String low = s.toLowerCase();
            return low.contains("cannot link") || low.contains("permission denied")
                    || low.contains("exec format error");
        }
    }

    /** Starts a child process, but never blocks the caller for more than {@code timeoutMs}. */
    private Process startBounded(final ProcessBuilder pb, long timeoutMs) throws IOException {
        final Process[] ref = new Process[1];
        final IOException[] err = new IOException[1];
        Thread t = new Thread(() -> {
            try {
                ref[0] = pb.start();
            } catch (IOException e) {
                err[0] = e;
            }
        }, "oc-spawn");
        t.setDaemon(true);
        t.start();
        try {
            t.join(timeoutMs);
        } catch (InterruptedException ignored) {
        }
        if (t.isAlive()) return null;          // execve is wedged somewhere below us
        if (err[0] != null) throw err[0];
        if (ref[0] == null) throw new IOException("进程未能启动（未知原因）");
        return ref[0];
    }

    private String execBlockedMessage(String what, Run r) {
        StringBuilder sb = new StringBuilder();
        sb.append("无法在当前环境运行容器进程（").append(what).append("）。\n\n");
        if (r.timedOut) {
            sb.append("进程启动后 8 秒没有任何响应，疑似被执行环境阻塞。\n\n");
        } else if (r.out != null && !r.out.trim().isEmpty()) {
            sb.append("系统返回：\n").append(trimOutput(r.out)).append("\n\n");
        } else {
            sb.append("系统返回：退出码 ").append(r.exit).append("，无输出。\n\n");
        }
        sb.append("最常见的原因是：本应用被安装在 VirtualPlay、双开助手、平行空间这类")
                .append("“虚拟化 / 分身”环境里。它们会把应用数据目录重定向，并且通常禁止")
                .append("（或极不稳定地）执行数据目录里的本地程序 proot / wtermd，")
                .append("所以容器无法启动。\n\n")
                .append("建议：退出分身空间，把本应用直接安装到系统本体后重新打开。")
                .append("如果在虚拟机里使用，请选能提供完整 Android 系统的方案（如 VMOS），")
                .append("而不是应用级分身。");
        return sb.toString();
    }

    private static String trimOutput(String s) {
        String v = s.trim();
        if (v.length() > 600) v = v.substring(0, 600) + "…";
        return v;
    }

    /**
     * Capability report for the diagnostics dialog. Deliberately does not spawn
     * anything: the probe result is cached from {@link #prepare(Listener)} so
     * opening the dialog can never freeze the UI thread.
     */
    public String selfTest() {
        StringBuilder sb = new StringBuilder();
        sb.append("应用: ").append(app.getPackageName()).append('\n');
        sb.append("UID: ").append(android.os.Process.myUid())
                .append("（应用声明 ").append(app.getApplicationInfo().uid).append("）\n");
        sb.append("数据目录: ").append(files.getAbsolutePath()).append('\n');
        try {
            String c = files.getCanonicalPath();
            if (!c.equals(files.getAbsolutePath())) sb.append("真实路径: ").append(c).append('\n');
        } catch (IOException ignored) {
        }
        String hint = envHint();
        if (hint.length() > 0) sb.append("环境提示: ").append(hint).append('\n');
        sb.append("可用空间: ").append(files.getUsableSpace() >> 20).append(" MB\n");
        File p = new File(bin, "proot");
        sb.append("proot: ").append(p.exists()
                ? (p.length() + " B, exec=" + p.canExecute()) : "缺失").append('\n');
        sb.append("wtermd: exec=").append(new File(bin, "wtermd").canExecute()).append('\n');
        sb.append("rootfs: ").append(new File(rootfs, ".oc_installed").exists() ? "已安装" : "未安装")
                .append(", sh=").append(new File(rootfs, "bin/sh").exists()).append('\n');
        sb.append("引擎: ").append(new File(bin, "opencode").length() >> 20).append(" MB\n");
        sb.append("当前阶段: ").append(stage).append('\n');
        sb.append("启动探测: ").append(envReport);
        return sb.toString();
    }

    private String buildEnvReport(String prootVersion) {
        StringBuilder sb = new StringBuilder();
        sb.append("proot 可执行");
        if (prootVersion != null && !prootVersion.isEmpty()) sb.append("（").append(prootVersion).append("）");
        String hint = envHint();
        if (hint.length() > 0) sb.append("；").append(hint);
        return sb.toString();
    }

    /** Heuristics for "this app is running inside a virtualised sandbox". */
    private String envHint() {
        StringBuilder sb = new StringBuilder();
        String path = files.getAbsolutePath();
        String pkg = app.getPackageName();
        if (!path.contains("/" + pkg + "/")) {
            sb.append("数据目录不在本应用包名下；");
        }
        String lower = path.toLowerCase();
        String[] marks = {"/virtual/", "/dual/", "/clone/", "/parallel/", "/sandbox/", "/multi/"};
        for (String m : marks) {
            if (lower.contains(m)) {
                sb.append("路径疑似分身空间；");
                break;
            }
        }
        if (android.os.Process.myUid() != app.getApplicationInfo().uid) {
            sb.append("UID 与应用声明不一致；");
        }
        return sb.toString();
    }

    private void writeResolvConf() {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                LinkProperties lp = cm.getLinkProperties(cm.getActiveNetwork());
                if (lp != null) {
                    for (InetAddress a : lp.getDnsServers()) {
                        String h = a.getHostAddress();
                        if (h != null && !h.contains(":")) {
                            sb.append("nameserver ").append(h).append('\n');
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "dns lookup failed", e);
        }
        if (sb.length() == 0) {
            sb.append("nameserver 223.5.5.5\nnameserver 1.1.1.1\n");
        }
        try {
            writeText(new File(rootfs, "etc/resolv.conf"), sb.toString());
        } catch (IOException e) {
            Log.w(TAG, "resolv.conf write failed", e);
        }
    }

    // ------------------------------------------------------------------ start

    /**
     * One-time rescue for installs that predate the /root bind mount.
     *
     * <p>Pre-1.6.2 builds passed no {@code -home} to wtermd, so the guest's
     * {@code /root} was the plain directory inside rootfs. Everything the user
     * did there — {@code .local/share/opencode} sessions and auth, project
     * folders, dotfiles — lives in {@code rootfs/root}. Now that {@code home} is
     * mounted over {@code /root}, that copy would be shadowed. We copy it into
     * {@code home} without overwriting anything already there (the config
     * center may have written fresh files), then leave a marker so it runs once.
     */
    private void migrateLegacyHome(Listener l) {
        File marker = new File(home, ".oc_home_migrated");
        if (marker.exists()) return;
        home.mkdirs();
        File legacy = new File(rootfs, "root");
        if (legacy.isDirectory() && legacy.list() != null && legacy.list().length > 0) {
            // Only worth announcing when there is actually something to move.
            l.onStatus("迁移旧数据到 /root…", 99);
            l.onLog("migrating legacy /root into home/");
            mergeInto(legacy, home);
        }
        try {
            writeText(marker, "1");
        } catch (IOException ignored) {
            // Marker is best-effort; a failed write only means we retry next boot.
        }
    }

    /** Copies files from {@code src} to {@code dst} only when absent; recurses into dirs. */
    private static void mergeInto(File src, File dst) {
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File target = new File(dst, k.getName());
            if (k.isDirectory()) {
                target.mkdirs();
                mergeInto(k, target);
            } else if (k.isFile()) {
                if (target.exists()) continue;      // config center / newer data wins
                try (InputStream in = new FileInputStream(k);
                     OutputStream out = new FileOutputStream(target)) {
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
                } catch (IOException ignored) {
                    // Skip unreadable entries; never abort the whole startup.
                }
            }
        }
    }

    public void start(int cols, int rows, Listener l) throws IOException {
        stop();
        // Older builds never mounted home on /root, so every session, login
        // token and project the user created actually landed in rootfs/root.
        // Move that aside into home before the mount hides it, or upgrading
        // would look like all data vanished.
        migrateLegacyHome(l);
        List<String> cmd = new ArrayList<>();
        cmd.add(new File(bin, "wtermd").getAbsolutePath());
        cmd.add("-root"); cmd.add(rootfs.getAbsolutePath());
        cmd.add("-proot"); cmd.add(new File(bin, "proot").getAbsolutePath());
        cmd.add("-loader"); cmd.add(new File(bin, "proot-loader").getAbsolutePath());
        cmd.add("-libdir"); cmd.add(bin.getAbsolutePath());
        cmd.add("-tmpdir"); cmd.add(tmp.getAbsolutePath());
        cmd.add("-home"); cmd.add(home.getAbsolutePath());
        cmd.add("-sdcard"); cmd.add(share.getAbsolutePath());
        // Per-tab /tmp keeps the bun runtime cache and temp files of concurrent
        // tabs from clobbering each other. The bin dir stays shared so
        // `oc-update` rewrites the real, persistent binary.
        tmp.mkdirs();
        guestTmp.mkdirs();
        cmd.add("-bind"); cmd.add(bin.getAbsolutePath() + ":/opt/oc/bin;"
                + guestTmp.getAbsolutePath() + ":/tmp");
        cmd.add("-workdir"); cmd.add("/root");
        cmd.add("-shell"); cmd.add("/bin/sh");
        cmd.add("-cols"); cmd.add(String.valueOf(cols));
        cmd.add("-rows"); cmd.add(String.valueOf(rows));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(bin);
        pb.redirectErrorStream(false);
        Map<String, String> env = pb.environment();
        env.put("LD_LIBRARY_PATH", bin.getAbsolutePath());
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());

        stage = "启动 wtermd";
        proc = startBounded(pb, 15000);
        if (proc == null) {
            throw new IOException("启动 wtermd 超时：系统在 15 秒内没有完成进程创建。\n\n"
                    + "常见于 VirtualPlay、双开助手、平行空间等虚拟化环境，"
                    + "它们会阻塞应用私有目录中程序的执行。\n\n"
                    + "请退出分身空间，把本应用安装到系统本体后重试。");
        }
        stdin = proc.getOutputStream();
        running = true;

        reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"), 1 << 16)) {
                String line;
                while ((line = br.readLine()) != null) {
                    dispatch(line, l);
                }
            } catch (IOException e) {
                if (running) l.onLog("stdout closed: " + e.getMessage());
            }
        }, "oc-stdout");
        reader.setDaemon(true);
        reader.start();

        errReader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getErrorStream(), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) {
                    Log.w(TAG, "stderr: " + line);
                }
            } catch (IOException ignored) {
            }
        }, "oc-stderr");
        errReader.setDaemon(true);
        errReader.start();
    }

    private void dispatch(String line, Listener l) {
        String t = field(line, "t");
        if (t == null) return;
        switch (t) {
            case "out": {
                String d = field(line, "d");
                if (d != null && !d.isEmpty()) {
                    try {
                        l.onOutput(Base64.decode(d, Base64.NO_WRAP));
                    } catch (IllegalArgumentException e) {
                        l.onLog("bad base64 from pty");
                    }
                }
                break;
            }
            case "exit":
                l.onExit(parseInt(field(line, "code")));
                break;
            case "err":
                l.onLog("runtime: " + field(line, "msg"));
                break;
            default:
                break;
        }
    }

    private static int parseInt(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String field(String json, String key) {
        String needle = "\"" + key + "\":\"";
        int i = json.indexOf(needle);
        if (i >= 0) {
            int start = i + needle.length();
            int end = start;
            StringBuilder sb = new StringBuilder();
            while (end < json.length() && json.charAt(end) != '"') {
                char c = json.charAt(end);
                if (c == '\\' && end + 1 < json.length()) {
                    char n = json.charAt(end + 1);
                    switch (n) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        default: sb.append(n);
                    }
                    end += 2;
                    continue;
                }
                sb.append(c);
                end++;
            }
            return sb.toString();
        }
        // numeric fields are emitted unquoted
        needle = "\"" + key + "\":";
        i = json.indexOf(needle);
        if (i >= 0) {
            int start = i + needle.length();
            int end = start;
            while (end < json.length() && "-0123456789".indexOf(json.charAt(end)) >= 0) end++;
            return json.substring(start, end);
        }
        return null;
    }

    // ------------------------------------------------------------------ io

    public void send(byte[] data) {
        if (data == null || data.length == 0) return;
        String b64 = Base64.encodeToString(data, Base64.NO_WRAP);
        writeLine("{\"t\":\"in\",\"d\":\"" + b64 + "\"}");
    }

    public void sendText(String s) {
        if (s != null && !s.isEmpty()) send(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public void resize(int cols, int rows) {
        if (cols <= 0 || rows <= 0) return;
        writeLine("{\"t\":\"resize\",\"c\":" + cols + ",\"r\":" + rows + "}");
    }

    private void writeLine(String s) {
        OutputStream out = stdin;
        if (out == null) return;
        try {
            synchronized (this) {
                out.write(s.getBytes("UTF-8"));
                out.write('\n');
                out.flush();
            }
        } catch (IOException e) {
            running = false;
        }
    }

    public boolean isRunning() {
        return running && proc != null && proc.isAlive();
    }

    public void stop() {
        stop(5000);
    }

    /** Same as {@link #stop()}, but gives proot at most {@code waitMs} to exit. */
    public void stop(long waitMs) {
        running = false;
        try {
            if (stdin != null) {
                stdin.write("{\"t\":\"kill\"}\n".getBytes("UTF-8"));
                stdin.flush();
            }
        } catch (IOException ignored) {
        }
        Process p = proc;
        if (p != null) {
            try {
                if (!p.waitFor(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                p.destroyForcibly();
            }
            proc = null;
        }
        stdin = null;
    }

    // ---------------------------------------------------------------- helpers

    private void copyAsset(String name, File out, int expectSize) throws IOException {
        try (InputStream in = app.getAssets().open(name);
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
        }
    }

    private static void writeText(File f, String s) throws IOException {
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(s.getBytes("UTF-8"));
        }
    }

    /**
     * Deletes a tree. Uses {@code lstat} so symlinks are removed, not followed:
     * the Alpine rootfs is mostly absolute symlinks (/bin/busybox) that would
     * otherwise be treated as "missing" and left behind, or worse, resolved
     * against the host when the target happens to exist.
     */
    public static void deleteTree(File f) {
        deleteTree(f, null, 0, null, null, null);
    }

    private static void deleteTree(File f, long[] done, long total, Listener l,
                                   String label, long[] lastReport) {
        if (f == null) return;
        boolean dir;
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            dir = OsConstants.S_ISDIR(st.st_mode);
        } catch (ErrnoException e) {
            return;                       // already gone
        }
        if (dir) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteTree(k, done, total, l, label, lastReport);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        if (done != null) {
            done[0]++;
            long now = System.currentTimeMillis();
            if (l != null && now - lastReport[0] > 120) {
                lastReport[0] = now;
                l.onStatus(label + "（" + done[0] + " / " + total + " 项）", -1);
            }
        }
    }

    private static long countTree(File f) {
        if (f == null) return 0;
        boolean dir;
        try {
            StructStat st = Os.lstat(f.getAbsolutePath());
            dir = OsConstants.S_ISDIR(st.st_mode);
        } catch (ErrnoException e) {
            return 0;
        }
        long n = 1;
        if (dir) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) n += countTree(k);
        }
        return n;
    }

    /**
     * Resets the container.
     *
     * @param wipeRootfs reinstall the Alpine system (slow-ish); otherwise only
     *                   the user's /root is cleared
     * @param wipeEngine also drop the 245 MB opencode binary and unpack it
     *                   again — only useful when the engine itself is broken
     */
    public void factoryReset(Listener l, boolean wipeRootfs, boolean wipeEngine) throws IOException {
        if (!wipeRootfs) {
            // Clearing /root only: nothing on the system side changes, so skip
            // the whole unpack path (this is what makes "quick reset" instant).
            long total = Math.max(1, countTree(home));
            deleteTree(home, new long[]{0}, total, l, "正在清空 /root…", new long[]{0});
            home.mkdirs();
            l.onStatus("就绪", 100);
            return;
        }
        long total = countTree(rootfs) + countTree(home);
        long[] done = {0};
        long[] last = {0};
        deleteTree(rootfs, done, total, l, "正在删除系统文件…", last);
        deleteTree(home, done, total, l, "正在删除系统文件…", last);
        if (wipeEngine) deleteTree(new File(bin, "opencode"));
        prepare(l);
    }
}
