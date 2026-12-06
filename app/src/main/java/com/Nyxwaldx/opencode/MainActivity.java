package com.Nyxwaldx.opencode;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.CheckBox;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public class MainActivity extends Activity {

    private static final String TAG = "OCMain";
    private static final int BG = 0xFF0B0E14;
    private static final int KEY_BG = 0xFF1A2130;
    private static final int KEY_BG_ACCENT = 0xFF17324F;
    private static final int KEY_FG = 0xFFC9D1D9;
    private static final int KEY_FG_ACCENT = 0xFF79C0FF;

    /** Always points at the active tab's container. */
    private Container container;
    private TextView btnFiles;
    private WebView web;
    private TextView overlay;
    private TextView title;
    private LinearLayout macroBar;
    private LinearLayout keyBar;
    private LinearLayout tabBar;
    private List<Macros.Macro> macros;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Session> sessions = new ArrayList<>();
    /** Serialises the one-time unpack across tabs; never waited on forever. */
    private final ReentrantLock prepareLock = new ReentrantLock();
    private volatile Session active;
    private int nextTabId = 1;
    private volatile boolean updating;

    /** Each tab is an independent wtermd + proot + shell. */
    private static final int MAX_TABS = 6;

    /** Background keep-alive settings (foreground service + wake lock). */
    static final String PREF_BG = "oc_bg";
    static final String KEY_BG_ENABLED = "enabled";
    static final String KEY_BG_WAKE = "wake";
    /** While in background we stop pumping output into the WebView; cap the backlog. */
    private static final int MAX_BG_BUFFER = 4 * 1024 * 1024;
    private static final byte[] BG_TRUNCATED =
            "\r\n[后台输出过多，已丢弃较早内容]\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private boolean bgEnabled = true;
    private boolean bgWake = true;
    private volatile boolean inForeground = true;
    private BroadcastReceiver stopAllReceiver;

    /** Version bundled in this APK's assets (kept in sync by the build script). */
    private static final String BUILD_VERSION = "2.4.4";
    private volatile boolean pageReady;
    private volatile String pageError = "";
    private volatile String pageLoadMode = "";
    private int cols = 80, rows = 24;
    private float fontSize = 13f;

    // ------------------------------------------------------------------ setup

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF0B0E14);
        getWindow().setNavigationBarColor(BG);

        overlay = findViewById(R.id.overlay);
        title = findViewById(R.id.title);
        macroBar = findViewById(R.id.macroBar);
        keyBar = findViewById(R.id.keyBar);
        tabBar = findViewById(R.id.tabBar);
        web = findViewById(R.id.web);

        macros = Macros.load(this);
        fontSize = getSharedPreferences("oc_ui", MODE_PRIVATE).getFloat("font", 13f);

        SharedPreferences bg = getSharedPreferences(PREF_BG, MODE_PRIVATE);
        bgEnabled = bg.getBoolean(KEY_BG_ENABLED, true);
        bgWake = bg.getBoolean(KEY_BG_WAKE, true);
        // Create the channel now (while visible) so the system permission
        // prompt, if any, shows up here instead of when we go to background.
        OcKeepAliveService.ensureChannel(this);
        registerStopAllReceiver();

        setupWeb();
        buildKeyBar();
        buildMacroBar();

        btnFiles = findViewById(R.id.btnFiles);
        btnFiles.setOnClickListener(v -> showTransferMenu());
        btnFiles.setOnLongClickListener(v -> {
            showExportRoots();
            return true;
        });
        findViewById(R.id.btnKb).setOnClickListener(v -> showKeyboard());
        findViewById(R.id.btnPaste).setOnClickListener(v -> pasteToTerminal());
        findViewById(R.id.btnMenu).setOnClickListener(v -> showMenu());

        loadTerminalPage();

        // If the page never finishes, nothing ever asks for a session and the
        // overlay would sit on its initial text forever. Some virtualised
        // environments ship no usable WebView at all.
        ui.postDelayed(() -> {
            if (pageReady || isFinishing()) return;
            overlay.setVisibility(View.VISIBLE);
            overlay.setText("终端界面没有加载出来（WebView 未就绪）。\n\n"
                    + (pageError.isEmpty() ? "" : "错误：" + pageError + "\n\n")
                    + "部分虚拟化 / 分身环境会缺失或禁用系统 WebView，界面因此空白。\n"
                    + "请安装或更新「Android System WebView」（或 Chrome），"
                    + "或把本应用安装到系统本体后重试。\n\n点此重试 / 诊断");
            overlay.setOnClickListener(v -> showPageFailure());
        }, 12000);
    }

    private void setupWeb() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(false);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setBackgroundColor(BG);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                pageError = "";
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                pageError = "加载错误 " + error.getErrorCode() + ": "
                        + error.getDescription() + " @ " + request.getUrl();
                Log.w(TAG, pageError);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                view.evaluateJavascript("OC.setFont(" + fontSize + ")", null);
                ensureStarted();
            }
        });

        // Terminal size drives the pty window size (soft keyboard shows/hides).
        web.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            boolean changed = (r - l) != (or - ol) || (b - t) != (ob - ot);
            if (pageReady && changed) {
                ui.postDelayed(() -> web.evaluateJavascript("OC.fit()", null), 80);
            }
        });
    }

    /**
     * Loads the terminal page with every resource inlined. Virtualised
     * sandboxes often break file:///android_asset/... sub-resource loading,
     * which leaves a black WebView and never fires onPageFinished.
     */
    private void loadTerminalPage() {
        try {
            String html = readAssetText("web/index.html");
            String css = readAssetText("web/xterm.css");
            String js = readAssetText("web/xterm.js");
            String fit = readAssetText("web/addon-fit.js");
            html = html.replace("<link rel=\"stylesheet\" href=\"xterm.css\">",
                    "<style>\n" + css.replace("</style", "<\\/style") + "\n</style>");
            html = html.replace("<script src=\"xterm.js\"></script>",
                    "<script>\n" + js.replace("</script", "<\\/script") + "\n</script>");
            html = html.replace("<script src=\"addon-fit.js\"></script>",
                    "<script>\n" + fit.replace("</script", "<\\/script") + "\n</script>");
            pageLoadMode = "内联资源";
            web.loadDataWithBaseURL("https://opencode.local/", html,
                    "text/html", "UTF-8", null);
        } catch (Exception e) {
            pageLoadMode = "file:// 回退";
            pageError = "读取页面资源失败: " + e;
            Log.w(TAG, "inline terminal page failed", e);
            web.loadUrl("file:///android_asset/web/index.html");
        }
    }

    private String readAssetText(String name) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = getAssets().open(name)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ---------------------------------------------------------------- lifecycle

    private final class Session {
        final int id;
        final Container container;
        final ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        String name;
        boolean flushScheduled;
        volatile boolean starting;
        volatile boolean exited;
        volatile long lastStatusAt;
        int exitCode;

        Session(int id) {
            this.id = id;
            this.container = new Container(MainActivity.this, "s" + id);
            this.name = "终端 " + id;
        }
    }

    private Session byId(int id) {
        for (Session s : sessions) if (s.id == id) return s;
        return null;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void ensureStarted() {
        if (sessions.isEmpty()) {
            newTab();
            return;
        }
        Session s = active == null ? sessions.get(0) : active;
        if (!s.container.isRunning() && !s.starting) startSession(s);
    }

    /** Opens a new tab with its own shell. Shared /root and /sdcard, private /tmp. */
    private void newTab() {
        if (sessions.size() >= MAX_TABS) {
            toast("最多 " + MAX_TABS + " 个标签页");
            return;
        }
        final Session s = new Session(nextTabId++);
        sessions.add(s);
        web.evaluateJavascript("OC.newTab(" + s.id + "," + cols + "," + rows + ")", null);
        activate(s);
        startSession(s);
    }

    private void activate(Session s) {
        if (s == null) return;
        active = s;
        container = s.container;
        web.evaluateJavascript("OC.activate(" + s.id + ")", null);
        buildTabBar();
        if (s.exited) {
            overlay.setVisibility(View.VISIBLE);
            overlay.setText("会话已结束（退出码 " + s.exitCode + "）\n\n点这里重新启动");
            overlay.setOnClickListener(v -> {
                overlay.setOnClickListener(null);
                restart(s);
            });
            title.setText(s.name + " · 已退出 (" + s.exitCode + ")");
        } else if (s.container.isRunning()) {
            overlay.setVisibility(View.GONE);
            overlay.setOnClickListener(null);
            title.setText(s.name + " · OpenCode");
        } else {
            title.setText(s.name);
        }
    }

    private void restart(final Session s) {
        s.exited = false;
        s.exitCode = 0;
        overlay.setVisibility(View.GONE);
        web.evaluateJavascript("OC.clear()", null);
        startSession(s);
    }

    private void closeTab(final Session s) {
        final int idx = sessions.indexOf(s);
        if (idx < 0) return;
        sessions.remove(s);
        web.evaluateJavascript("OC.closeTab(" + s.id + ")", null);
        new Thread(() -> {
            s.container.stop();
            s.container.cleanup();
        }, "oc-close-" + s.id).start();

        if (sessions.isEmpty()) {
            active = null;
            container = null;
            newTab();
            return;
        }
        if (s == active) {
            activate(sessions.get(Math.min(idx, sessions.size() - 1)));
        } else {
            buildTabBar();
        }
    }

    private void closeAllTabs() {
        for (Session s : new ArrayList<>(sessions)) {
            s.container.stop();
            web.evaluateJavascript("OC.closeTab(" + s.id + ")", null);
        }
        sessions.clear();
        active = null;
        container = null;
        if (tabBar != null) tabBar.removeAllViews();
    }

    private void cycleTab(int delta) {
        if (sessions.size() < 2 || active == null) return;
        int idx = sessions.indexOf(active);
        int next = ((idx + delta) % sessions.size() + sessions.size()) % sessions.size();
        activate(sessions.get(next));
    }

    private void buildTabBar() {
        if (tabBar == null) return;
        tabBar.removeAllViews();
        for (final Session s : sessions) {
            TextView tv = new TextView(this);
            tv.setText(s.name);
            tv.setSingleLine(true);
            tv.setTextSize(12f);
            boolean on = (s == active);
            tv.setTextColor(on ? 0xFFE6EDF3 : 0xFF7D8590);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(12), dp(6), dp(12), dp(6));
            tv.setFocusable(false);
            tv.setFocusableInTouchMode(false);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(on ? 0xFF1F2937 : 0x00000000);
            bg.setCornerRadius(dp(8));
            tv.setBackground(bg);
            tv.setOnClickListener(v -> activate(s));
            tv.setOnLongClickListener(v -> {
                showTabMenu(s);
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(4);
            tabBar.addView(tv, lp);
        }

        TextView add = new TextView(this);
        add.setText("＋");
        add.setTextSize(13f);
        add.setTextColor(KEY_FG_ACCENT);
        add.setGravity(Gravity.CENTER);
        add.setPadding(dp(10), dp(4), dp(10), dp(4));
        add.setFocusable(false);
        add.setFocusableInTouchMode(false);
        add.setOnClickListener(v -> newTab());
        tabBar.addView(add);

        int count = tabBar.getChildCount();
        if (count > 0) {
            final View last = tabBar.getChildAt(count - 1);
            last.post(() -> {
                HorizontalScrollView hs = (HorizontalScrollView) tabBar.getParent();
                if (hs != null) hs.smoothScrollTo(last.getRight(), 0);
            });
        }
    }

    private void showTabMenu(final Session s) {
        final String[] items = {"重命名", "关闭标签页", "新建标签页"};
        new AlertDialog.Builder(this)
                .setTitle(s.name)
                .setItems(items, (d, w) -> {
                    if (w == 0) renameTab(s);
                    else if (w == 1) closeTab(s);
                    else newTab();
                })
                .show();
    }

    private void renameTab(final Session s) {
        final EditText et = new EditText(this);
        et.setText(s.name);
        et.setSingleLine(true);
        et.setSelection(et.getText().length());
        int pad = dp(20);
        et.setPadding(pad, dp(8), pad, dp(8));
        new AlertDialog.Builder(this)
                .setTitle("重命名标签页")
                .setView(et)
                .setPositiveButton("确定", (d, w) -> {
                    String v = et.getText().toString().trim();
                    if (!v.isEmpty()) {
                        s.name = v;
                        if (s == active) title.setText(v + " · OpenCode");
                        buildTabBar();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startSession(final Session s) {
        if (s.starting || s.container.isRunning()) return;
        s.starting = true;
        s.exited = false;
        s.lastStatusAt = System.currentTimeMillis();
        watchStart(s);
        new Thread(() -> {
            boolean locked = false;
            try {
                if (s == active) {
                    ui.post(() -> {
                        overlay.setVisibility(View.VISIBLE);
                        overlay.setText("正在准备容器…");
                    });
                }
                // Only the first tab pays the unpack cost; the rest reuse it.
                // A wedged prepare must not queue every later tab behind it.
                try {
                    locked = prepareLock.tryLock(90, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!locked) {
                    throw new IOException("另一个标签页卡在容器准备阶段，等待 90 秒仍未结束。\n\n"
                            + "请关闭其他标签页，或重启本应用后重试。");
                }
                try {
                    if (!s.container.isPrepared()) {
                        s.container.prepare(listenerFor(s));
                    }
                } finally {
                    prepareLock.unlock();
                    locked = false;
                }
                s.container.start(cols, rows, listenerFor(s));
                s.starting = false;
                ui.post(() -> {
                    buildTabBar();
                    updateKeepAlive();
                    if (s == active) {
                        overlay.setVisibility(View.GONE);
                        overlay.setOnClickListener(null);
                        title.setText(s.name + " · OpenCode");
                        web.evaluateJavascript("OC.fit()", null);
                        web.requestFocus();
                    }
                });
            } catch (Exception e) {
                s.starting = false;
                s.exited = true;
                s.exitCode = -1;
                Log.e(TAG, "start failed", e);
                final String detail = e.getMessage() == null ? e.toString() : e.getMessage();
                ui.post(() -> {
                    buildTabBar();
                    if (s == active) {
                        String head = detail.split("\n", 2)[0];
                        overlay.setVisibility(View.VISIBLE);
                        overlay.setText("启动失败\n\n" + head + "\n\n点此查看详情 / 重试");
                        overlay.setOnClickListener(v -> {
                            overlay.setOnClickListener(null);
                            showStartFailure(detail, s);
                        });
                    }
                });
            }
        }, "oc-start-" + s.id).start();
    }

    /**
     * Surfaces a hint when a tab sits on "preparing" with zero progress.
     * Unpacking genuinely takes a while, but every stage reports progress, so
     * 30 s of silence means something below us is stuck.
     */
    private void watchStart(final Session s) {
        final long begin = System.currentTimeMillis();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!s.starting) return;
                long idle = System.currentTimeMillis() - Math.max(s.lastStatusAt, begin);
                if (idle < 30000) {
                    ui.postDelayed(this, 5000);
                    return;
                }
                if (s == active) {
                    overlay.setVisibility(View.VISIBLE);
                    overlay.setText("已经在「准备容器」停留超过 30 秒，没有任何进展。\n\n"
                            + "可能是另一个标签页仍在准备，也可能是当前运行环境阻止了"
                            + "本地进程启动（VirtualPlay、双开助手这类虚拟化环境最常见）。\n\n"
                            + "点此查看诊断信息");
                    overlay.setOnClickListener(v -> showDiagnostics());
                }
            }
        }, 10000);
    }

    private void showPageFailure() {
        new AlertDialog.Builder(this)
                .setTitle("终端页面未加载")
                .setMessage("加载方式: " + pageLoadMode
                        + "\n页面就绪: " + pageReady
                        + "\n错误: " + (pageError.isEmpty() ? "无" : pageError)
                        + "\n\nWebView: " + webViewInfo())
                .setPositiveButton("重试加载", (d, w) -> {
                    pageReady = false;
                    overlay.setVisibility(View.VISIBLE);
                    overlay.setText("正在重新加载终端…");
                    loadTerminalPage();
                })
                .setNeutralButton("诊断信息", (d, w) -> showDiagnostics())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showStartFailure(String detail, final Session s) {
        new AlertDialog.Builder(this)
                .setTitle("启动失败")
                .setMessage(detail)
                .setPositiveButton("重试", (d, w) -> restart(s))
                .setNeutralButton("复制", (d, w) -> copyText(detail))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyText(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("OpenCode", text));
        toast("已复制到剪贴板");
    }

    private Container.Listener listenerFor(final Session s) {
        return new Container.Listener() {
            @Override
            public void onStatus(String text, int percent) {
                s.lastStatusAt = System.currentTimeMillis();
                ui.post(() -> {
                    if (s != active) return;
                    overlay.setVisibility(View.VISIBLE);
                    overlay.setText(statusText(text, percent));
                });
            }

            @Override
            public void onOutput(byte[] data) {
                queueOutput(s, data);
            }

            @Override
            public void onExit(int code) {
                if (updating) {
                    s.starting = false;
                    return;
                }
                s.exited = true;
                s.exitCode = code;
                ui.post(() -> {
                    buildTabBar();
                    updateKeepAlive();
                    if (s != active) return;
                    overlay.setVisibility(View.VISIBLE);
                    overlay.setText("会话已结束（退出码 " + code + "）\n\n点这里重新启动");
                    overlay.setOnClickListener(v -> {
                        overlay.setOnClickListener(null);
                        restart(s);
                    });
                    title.setText(s.name + " · 已退出 (" + code + ")");
                });
            }

            @Override
            public void onLog(String msg) {
                Log.i(TAG, "[tab" + s.id + "] " + msg);
            }
        };
    }

    // ------------------------------------------------- background keep-alive

    private void registerStopAllReceiver() {
        stopAllReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !OcKeepAliveService.ACTION_STOP_ALL.equals(i.getAction())) return;
                for (Session s : sessions) {
                    s.exited = true;
                    s.exitCode = -1;
                }
                OcKeepAliveService.stop(MainActivity.this);
                buildTabBar();
                if (active != null) activate(active);
                toast("已停止全部会话");
                // Killing proot can take a moment; never block the UI thread.
                final List<Session> copy = new ArrayList<>(sessions);
                new Thread(() -> stopAllParallel(copy, 4000), "oc-stop-all").start();
            }
        };
        IntentFilter f = new IntentFilter(OcKeepAliveService.ACTION_STOP_ALL);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stopAllReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stopAllReceiver, f);
        }
    }

    private int runningCount() {
        int n = 0;
        for (Session s : sessions) if (s.container.isRunning()) n++;
        return n;
    }

    /** Runs the foreground service only while we are invisible and have work to do. */
    private void updateKeepAlive() {
        int n = runningCount();
        if (!inForeground && bgEnabled && n > 0) {
            OcKeepAliveService.start(this, n, bgWake);
        } else {
            OcKeepAliveService.stop(this);
        }
    }

    /** Drains output that accumulated while the WebView was hidden. */
    private void flushAll() {
        for (Session s : new ArrayList<>(sessions)) {
            synchronized (s.out) {
                if (s.out.size() == 0 || s.flushScheduled) continue;
                s.flushScheduled = true;
            }
            ui.post(() -> flushOutput(s));
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        inForeground = true;
        OcKeepAliveService.stop(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        inForeground = true;
        flushAll();
        if (pageReady) web.evaluateJavascript("OC.fit()", null);
    }

    @Override
    protected void onStop() {
        inForeground = false;
        updateKeepAlive();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        inForeground = false;
        OcKeepAliveService.stop(this);
        if (stopAllReceiver != null) {
            try {
                unregisterReceiver(stopAllReceiver);
            } catch (Exception ignored) {
            }
            stopAllReceiver = null;
        }
        // Killing proot can take seconds per tab; do them together and bound
        // the wait so the main thread never trips an ANR watchdog.
        stopAllParallel(1200);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && imm.isAcceptingText()) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
                return;
            }
        }
        showMenu();
    }

    /** Physical keyboard fallback: forward unhandled keys straight to the pty. */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && container != null && container.isRunning()) {
            int meta = event.getMetaState();
            boolean ctrl = (meta & KeyEvent.META_CTRL_ON) != 0;
            boolean alt = (meta & KeyEvent.META_ALT_ON) != 0;
            if (alt && keyCode >= KeyEvent.KEYCODE_1 && keyCode <= KeyEvent.KEYCODE_9) {
                runMacro(keyCode - KeyEvent.KEYCODE_1);
                return true;
            }
            // Ctrl+Tab / Ctrl+Shift+Tab walk the tabs (desktop habit, unused by
            // the shell).
            if (ctrl && keyCode == KeyEvent.KEYCODE_TAB) {
                boolean back = (meta & KeyEvent.META_SHIFT_ON) != 0;
                cycleTab(back ? -1 : 1);
                return true;
            }
            if (ctrl && keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
                container.send(new byte[]{(byte) (keyCode - KeyEvent.KEYCODE_A + 1)});
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------------------ output

    private void queueOutput(Session s, byte[] data) {
        synchronized (s.out) {
            s.out.write(data, 0, data.length);
            // While hidden nothing drains the buffer, so keep it bounded: a
            // long build log must not be able to OOM the process.
            if (s.out.size() > MAX_BG_BUFFER) {
                byte[] all = s.out.toByteArray();
                int keep = MAX_BG_BUFFER / 2;
                s.out.reset();
                s.out.write(BG_TRUNCATED, 0, BG_TRUNCATED.length);
                s.out.write(all, all.length - keep, keep);
            }
        }
        // No JS pumping in background: it burns battery, and some ROMs pause
        // the WebView anyway. onStart() flushes everything we kept.
        if (inForeground && !s.flushScheduled) {
            s.flushScheduled = true;
            ui.postDelayed(() -> flushOutput(s), 16);
        }
    }

    private void flushOutput(Session s) {
        s.flushScheduled = false;
        if (!pageReady) {
            if (!inForeground) return;   // onStart() will flush once the page is back
            // Keep buffering until the xterm page is alive.
            ui.postDelayed(() -> {
                s.flushScheduled = true;
                flushOutput(s);
            }, 50);
            return;
        }
        if (!inForeground) {
            // Hidden: hold the bytes (bounded in queueOutput) until onStart().
            return;
        }
        // Cap each bridge call: a single huge evalJavascript string can stall
        // the WebView. xterm keeps partial UTF-8 sequences across writes, so
        // slicing mid-character is safe.
        final int limit = 192 * 1024;
        byte[] chunk;
        synchronized (s.out) {
            if (s.out.size() == 0) return;
            byte[] all = s.out.toByteArray();
            s.out.reset();
            if (all.length > limit) {
                chunk = java.util.Arrays.copyOf(all, limit);
                s.out.write(all, limit, all.length - limit);
            } else {
                chunk = all;
            }
        }
        String b64 = Base64.encodeToString(chunk, Base64.NO_WRAP);
        web.evaluateJavascript("OC.write(" + s.id + ",'" + b64 + "')", null);
        synchronized (s.out) {
            if (s.out.size() > 0 && !s.flushScheduled) {
                s.flushScheduled = true;
                ui.postDelayed(() -> flushOutput(s), 8);
            }
        }
    }

    // ---------------------------------------------------------------- keyboard

    private void showKeyboard() {
        web.requestFocus();
        web.evaluateJavascript("OC.focus()", null);
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private String readClip() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        ClipData cd = cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0) return "";
        CharSequence t = cd.getItemAt(0).coerceToText(this);
        return t == null ? "" : t.toString();
    }

    private void writeClip(String s) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("opencode", s));
    }

    private void pasteToTerminal() {
        String s = readClip();
        if (s == null || s.isEmpty()) {
            toast("剪贴板为空");
            return;
        }
        sendText(s);
    }

    /** Sends keystrokes to the active tab, ignoring taps while no tab exists. */
    private void sendText(String s) {
        Container c = container;
        if (c != null) c.sendText(s);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------- keys

    private TextView makeKey(String label, boolean accent, View.OnClickListener click, View.OnLongClickListener longClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(accent ? KEY_FG_ACCENT : KEY_FG);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        // Buttons must not steal focus from the terminal, otherwise the soft
        // keyboard collapses on every tap.
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        tv.setIncludeFontPadding(false);
        int padH = (int) (11 * getResources().getDisplayMetrics().density);
        int padV = (int) (9 * getResources().getDisplayMetrics().density);
        tv.setPadding(padH, padV, padH, padV);
        tv.setMinWidth((int) (44 * getResources().getDisplayMetrics().density));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(accent ? KEY_BG_ACCENT : KEY_BG);
        bg.setCornerRadius(9 * getResources().getDisplayMetrics().density);
        bg.setStroke(1, accent ? 0xFF2D5C8A : 0xFF232C3D);
        tv.setBackground(bg);
        tv.setOnClickListener(click);
        if (longClick != null) tv.setOnLongClickListener(longClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int m = (int) (3 * getResources().getDisplayMetrics().density);
        lp.setMargins(m, m, m, m);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void buildKeyBar() {
        keyBar.removeAllViews();
        addKey("Esc", "\u001b", false);
        addKey("Tab", "\t", false);
        keyBar.addView(makeKey("Ctrl", true, v -> showComboPanel(true), null));
        keyBar.addView(makeKey("Alt", true, v -> showComboPanel(false), null));
        addKey("←", "\u001b[D", false);
        addKey("↑", "\u001b[A", false);
        addKey("↓", "\u001b[B", false);
        addKey("→", "\u001b[C", false);
        addKey("Home", "\u001b[H", false);
        addKey("End", "\u001b[F", false);
        addKey("PgUp", "\u001b[5~", false);
        addKey("PgDn", "\u001b[6~", false);
        addKey("/", "/", false);
        addKey("|", "|", false);
        addKey("-", "-", false);
        addKey("~", "~", false);
        addKey("\\", "\\", false);
        addKey("^C", "\u0003", true);
        addKey("⏎", "\r", true);
        keyBar.addView(makeKey("中文输入", true, v -> showInputDialog(), null));
    }

    private void addKey(String label, String payload, boolean accent) {
        keyBar.addView(makeKey(label, accent, v -> sendText(payload), null));
    }

    private void buildMacroBar() {
        macroBar.removeAllViews();
        macroBar.addView(makeKey("▶ opencode", true, v -> {
            sendText("opencode\r");
        }, null));
        for (int i = 0; i < macros.size(); i++) {
            final int idx = i;
            Macros.Macro m = macros.get(i);
            TextView tv = makeKey(m.label, false,
                    v -> runMacro(idx),
                    v -> {
                        showMacroEditor(idx);
                        return true;
                    });
            macroBar.addView(tv);
        }
        macroBar.addView(makeKey("＋", true, v -> showMacroEditor(-1), null));
    }

    private void runMacro(int idx) {
        if (idx < 0 || idx >= macros.size()) return;
        Macros.Macro m = macros.get(idx);
        if (Macros.KIND_PASTE.equals(m.kind)) {
            pasteToTerminal();
        } else {
            container.send(Macros.decode(m.payload));
        }
    }

    /** Ctrl/Alt chord picker — makes <leader> combos reachable from a soft keyboard. */
    private void showComboPanel(boolean ctrl) {
        String[] letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".split("");
        String[] extra = ctrl
                ? new String[]{"[", "]", "\\", "/", "@", "^", "_", "空格"}
                : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "0", ".", "-"};
        String[] all = new String[letters.length - 1 + extra.length];
        System.arraycopy(letters, 1, all, 0, letters.length - 1);
        System.arraycopy(extra, 0, all, letters.length - 1, extra.length);

        int cols = 6;
        int rowsN = (int) Math.ceil(all.length / (float) cols);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (14 * getResources().getDisplayMetrics().density);
        grid.setPadding(pad, pad, pad, pad);
        grid.setBackgroundColor(0xFF141A24);

        LinearLayout row = null;
        for (int i = 0; i < all.length; i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                grid.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            final String k = all[i];
            TextView tv = makeKey((ctrl ? "^" : "⌥") + k, true, v -> {
                sendChord(ctrl, k);
                if (comboDialog != null) comboDialog.dismiss();
            }, null);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) tv.getLayoutParams();
            lp.weight = 1;
            lp.width = 0;
            tv.setLayoutParams(lp);
            row.addView(tv);
        }
        // fill the last row so buttons keep their width
        int rem = all.length % cols;
        if (rem != 0 && row != null) {
            for (int i = 0; i < cols - rem; i++) {
                View spacer = new View(this);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                spacer.setLayoutParams(lp);
                row.addView(spacer);
            }
        }

        comboDialog = new AlertDialog.Builder(this)
                .setTitle(ctrl ? "Ctrl + 组合键" : "Alt + 组合键")
                .setView(grid)
                .setNegativeButton("关闭", null)
                .create();
        comboDialog.show();
    }

    private AlertDialog comboDialog;

    private void sendChord(boolean ctrl, String k) {
        if (ctrl) {
            if (k.equals("空格")) {
                container.send(new byte[]{0});
                return;
            }
            char c = k.charAt(0);
            int code;
            if (c >= 'A' && c <= 'Z') code = c - 'A' + 1;
            else if (k.equals("[")) code = 0x1b;
            else if (k.equals("\\")) code = 0x1c;
            else if (k.equals("]")) code = 0x1d;
            else if (k.equals("^")) code = 0x1e;
            else if (k.equals("_") || k.equals("/")) code = 0x1f;
            else if (k.equals("@")) code = 0x00;
            else code = c;
            container.send(new byte[]{(byte) code});
        } else {
            container.send(new byte[]{0x1b});
            sendText(k);
        }
    }

    // ------------------------------------------------------------------ input

    private void showInputDialog() {
        EditText et = new EditText(this);
        et.setHint("输入文本后发送到终端（支持中文）");
        et.setMinLines(2);
        et.setMaxLines(6);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setTextColor(0xFFE6EDF3);
        et.setHintTextColor(0xFF6E7681);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        et.setPadding(p, p, p, p);

        new AlertDialog.Builder(this)
                .setTitle("发送到终端")
                .setView(et)
                .setPositiveButton("发送并回车", (d, w) -> {
                    sendText(et.getText().toString());
                    container.send(new byte[]{'\r'});
                })
                .setNeutralButton("仅发送", (d, w) -> sendText(et.getText().toString()))
                .setNegativeButton("取消", null)
                .show();
    }

    // ----------------------------------------------------------------- editors

    private void showMacroEditor(int idx) {
        Macros.Macro cur = idx >= 0 && idx < macros.size() ? macros.get(idx) : null;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p, p, p);

        EditText label = new EditText(this);
        label.setHint("按钮文字，例如 ^X n 新会话");
        label.setText(cur != null ? cur.label : "");
        label.setTextColor(0xFFE6EDF3);
        box.addView(label);

        EditText payload = new EditText(this);
        payload.setHint("发送内容，支持 \\x18 \\e \\r \\n，例如 \\x18n");
        payload.setText(cur != null ? cur.payload : "");
        payload.setTextColor(0xFFE6EDF3);
        payload.setTypeface(android.graphics.Typeface.MONOSPACE);
        box.addView(payload);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(idx >= 0 ? "编辑快捷键" : "新建快捷键")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    String lb = label.getText().toString().trim();
                    String pl = payload.getText().toString();
                    if (lb.isEmpty()) lb = pl;
                    if (cur != null) {
                        cur.label = lb;
                        cur.payload = pl;
                    } else {
                        macros.add(new Macros.Macro(lb, pl, Macros.KIND_BYTES));
                    }
                    Macros.save(this, macros);
                    buildMacroBar();
                })
                .setNegativeButton("取消", null);
        if (cur != null) {
            b.setNeutralButton("删除", (d, w) -> {
                macros.remove(idx);
                Macros.save(this, macros);
                buildMacroBar();
            });
        }
        b.show();
    }

    private void showMenu() {
        final String[] items = {
                "＋ 新建标签页",
                "重命名当前标签页",
                "关闭当前标签页",
                "▶ 启动 OpenCode",
                "粘贴",
                "复制所选",
                "字号 +",
                "字号 −",
                "管理快捷键…",
                "重置快捷键为默认",
                "重置容器…（清空 /root / 重装系统）",
                "诊断信息",
                "检查 OpenCode 更新…",
                "⚙ 配置中心：API Key / AGENTS.md / 模型",
                "关于 / 快捷键说明",
                "📌 后台运行设置（保活 / 常驻通知）"
        };
        new AlertDialog.Builder(this)
                .setTitle("OpenCode 容器 · " + sessions.size() + " 个标签")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            newTab();
                            break;
                        case 1:
                            if (active != null) renameTab(active);
                            break;
                        case 2:
                            if (active != null) closeTab(active);
                            break;
                        case 3:
                            if (container != null) sendText("opencode\r");
                            break;
                        case 4:
                            pasteToTerminal();
                            break;
                        case 5: {
                            String sel = "";
                            web.evaluateJavascript("OC.getSelection()", value -> {
                                if (value != null && value.length() > 2) {
                                    String text = value.substring(1, value.length() - 1)
                                            .replace("\\n", "\n").replace("\\\"", "\"");
                                    writeClip(text);
                                    toast("已复制 " + text.length() + " 字符");
                                } else {
                                    toast("没有选中内容");
                                }
                            });
                            break;
                        }
                        case 6:
                            setFont(fontSize + 1);
                            break;
                        case 7:
                            setFont(Math.max(8, fontSize - 1));
                            break;
                        case 8:
                            showMacroList();
                            break;
                        case 9:
                            Macros.reset(this);
                            macros = Macros.load(this);
                            buildMacroBar();
                            toast("已恢复默认快捷键");
                            break;
                        case 10:
                            confirmReset();
                            break;
                        case 11:
                            showDiagnostics();
                            break;
                        case 12:
                            checkUpdate();
                            break;
                        case 13:
                            showConfigCenter();
                            break;
                        case 14:
                            showHelp();
                            break;
                        case 15:
                            showBackgroundSettings();
                            break;
                    }
                })
                .show();
    }

    private void showMacroList() {
        String[] names = new String[macros.size()];
        for (int i = 0; i < macros.size(); i++) {
            names[i] = macros.get(i).label + "    " + macros.get(i).payload;
        }
        new AlertDialog.Builder(this)
                .setTitle("点击编辑")
                .setItems(names, (d, which) -> showMacroEditor(which))
                .setNeutralButton("新建", (d, w) -> showMacroEditor(-1))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void setFont(float size) {
        fontSize = size;
        getSharedPreferences("oc_ui", MODE_PRIVATE).edit().putFloat("font", size).apply();
        web.evaluateJavascript("OC.setFont(" + size + ")", null);
    }

    private void confirmReset() {
        final String[] modes = {
                "① 清空 /root（最快，保留系统与已装软件）",
                "② 重装系统（保留 OpenCode 引擎，约 10–30 秒）",
                "③ 彻底重装（连引擎一起重解，最慢）"
        };
        new AlertDialog.Builder(this)
                .setTitle("重置容器")
                .setItems(modes, (d, which) -> {
                    if (which == 0) {
                        new AlertDialog.Builder(this)
                                .setTitle("清空 /root？")
                                .setMessage("将删除 /root 下的全部文件（代码、登录凭据、会话记录、AGENTS.md）。\n\n"
                                        + "系统本身与已装的软件包不受影响，几秒内完成。\n所有标签页都会被关闭。")
                                .setPositiveButton("清空", (dd, ww) -> doReset(0))
                                .setNegativeButton("取消", null)
                                .show();
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle(which == 2 ? "彻底重装？" : "重装系统？")
                                .setMessage("将删除 rootfs 与 /root 下的所有文件（包括代码与登录凭据）。\n\n"
                                        + (which == 2
                                        ? "连 245 MB 的 OpenCode 引擎也会重新解压，通常需要 1 分钟以上。"
                                        : "保留已经解压好的 OpenCode 引擎，只重装 Alpine 系统，通常 10–30 秒。")
                                        + "\n\n所有标签页都会被关闭。")
                                .setPositiveButton("重装", (dd, ww) -> doReset(which))
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** mode: 0 = 只清 /root, 1 = 重装系统, 2 = 重装系统 + 引擎. */
    private void doReset(final int mode) {
        new Thread(() -> {
            ui.post(() -> {
                overlay.setVisibility(View.VISIBLE);
                overlay.setOnClickListener(null);
                overlay.setText("正在停止所有会话…");
            });
            // All tabs stop in parallel; worst case ~4 s instead of 5 s x tabs.
            stopAllParallel(4000);
            try {
                Container c = active != null ? active.container
                        : new Container(MainActivity.this, "reset");
                c.factoryReset(new Container.Listener() {
                    @Override
                    public void onStatus(String text, int percent) {
                        ui.post(() -> {
                            overlay.setVisibility(View.VISIBLE);
                            overlay.setOnClickListener(null);
                            overlay.setText(statusText(text, percent));
                        });
                    }

                    @Override
                    public void onOutput(byte[] data) {
                    }

                    @Override
                    public void onExit(int code) {
                    }

                    @Override
                    public void onLog(String msg) {
                    }
                }, mode >= 1, mode == 2);
                ui.post(() -> {
                    overlay.setVisibility(View.GONE);
                    closeAllTabs();
                    newTab();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    overlay.setVisibility(View.GONE);
                    toast("重置失败：" + e.getMessage());
                });
            }
        }, "oc-reset").start();
    }

    /** Stops every tab at the same time, bounded by an overall deadline. */
    private void stopAllParallel(final long timeoutMs) {
        stopAllParallel(new ArrayList<>(sessions), timeoutMs);
    }

    private void stopAllParallel(List<Session> copy, final long timeoutMs) {
        List<Thread> threads = new ArrayList<>(copy.size());
        for (final Session s : copy) {
            Thread t = new Thread(() -> {
                try {
                    s.container.stop(timeoutMs);
                } catch (Exception ignored) {
                }
            }, "oc-stop-" + s.id);
            t.start();
            threads.add(t);
        }
        long deadline = System.currentTimeMillis() + timeoutMs + 500;
        for (Thread t : threads) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            try {
                t.join(left);
            } catch (InterruptedException ignored) {
                break;
            }
        }
    }

    /** -1 means "indeterminate": show the text without a bogus percentage. */
    private String statusText(String text, int percent) {
        return percent < 0 ? text : text + "\n\n" + percent + "%";
    }

    // ---------------------------------------------------------- file transfer

    private static final int REQ_IMPORT = 1001;
    private static final int REQ_EXPORT = 1002;
    private static final int REQ_EXPORT_ZIP = 1003;

    /** The file picked in /sdcard that we are about to write to the tablet. */
    private File exportSource;

    /** Directory being zipped, and the name it should get on the tablet. */
    private File zipSource;
    private String zipBaseName;
    private volatile boolean zipCancel;

    /**
     * Single tap on ⇄ shows both directions; long press jumps straight to export.
     * Long-press-only made the export side practically undiscoverable.
     */
    private void showTransferMenu() {
        new AlertDialog.Builder(this)
                .setTitle("文件互传")
                .setItems(new String[]{
                        "导入：平板 → 容器 /sdcard",
                        "导出：容器 → 平板（文件或整个项目）"
                }, (d, w) -> {
                    if (w == 0) importFiles();
                    else showExportRoots();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * Pick one or more files from the tablet's storage and copy them into the
     * container's /sdcard. Works without any network or extra permission: the
     * system picker hands us a readable URI.
     */
    private void importFiles() {
        if (container == null) {
            toast("容器尚未就绪");
            return;
        }
        container.shareDir().mkdirs();
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Exception e) {
            toast("没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;

        if (req == REQ_IMPORT) {
            List<Uri> uris = new ArrayList<>();
            ClipData cd = data.getClipData();
            if (cd != null) {
                for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) copyIntoContainer(uris);
        } else if (req == REQ_EXPORT && data.getData() != null) {
            File src = exportSource;
            exportSource = null;
            if (src != null) writeToTablet(src, data.getData());
        } else if (req == REQ_EXPORT_ZIP && data.getData() != null) {
            File dir = zipSource;
            String base = zipBaseName;
            zipSource = null;
            zipBaseName = null;
            if (dir != null) writeZipToTablet(dir, base == null ? dir.getName() : base, data.getData());
        }
    }

    private void copyIntoContainer(final List<Uri> uris) {
        overlay.setOnClickListener(null);
        overlay.setVisibility(View.VISIBLE);
        overlay.setText("正在导入文件…\n\n0 / " + uris.size());
        new Thread(() -> {
            List<String> ok = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            long total = 0;
            for (int i = 0; i < uris.size(); i++) {
                final int n = i + 1;
                ui.post(() -> overlay.setText("正在导入文件…\n\n" + n + " / " + uris.size()));
                try {
                    String name = copyOne(uris.get(i), container.shareDir());
                    ok.add(name);
                    total += new File(container.shareDir(), name).length();
                } catch (Exception e) {
                    failed.add(describe(uris.get(i)));
                }
            }
            final long bytes = total;
            ui.post(() -> {
                overlay.setVisibility(View.GONE);
                StringBuilder sb = new StringBuilder();
                if (!ok.isEmpty()) {
                    sb.append("已导入 ").append(ok.size()).append(" 个文件（")
                            .append(human(bytes)).append("）到容器内 /sdcard/\n\n");
                    int show = Math.min(ok.size(), 6);
                    for (int i = 0; i < show; i++) sb.append("· ").append(ok.get(i)).append("\n");
                    if (ok.size() > show) sb.append("· …共 ").append(ok.size()).append(" 个\n");
                    sb.append("\n容器内路径：/sdcard/").append(ok.get(0))
                      .append(ok.size() > 1 ? " 等" : "");
                }
                if (!failed.isEmpty()) {
                    sb.append("\n\n失败：").append(failed.size()).append(" 个（")
                            .append(failed.get(0)).append("）");
                }
                new AlertDialog.Builder(this)
                        .setTitle(ok.isEmpty() ? "导入失败" : "导入完成")
                        .setMessage(sb.toString())
                        .setPositiveButton("好", null)
                        .show();
            });
        }, "oc-import").start();
    }

    /** Copies one URI into dir and returns the final file name. */
    private String copyOne(Uri uri, File dir) throws IOException {
        String name = displayName(uri);
        if (name == null || name.trim().isEmpty()) {
            name = "file-" + System.currentTimeMillis();
        }
        name = name.replace('/', '_').replace('\\', '_');
        File out = uniqueFile(dir, name);
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("无法读取该文件");
        try {
            OutputStream os = new FileOutputStream(out);
            try {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                os.flush();
            } finally {
                os.close();
            }
        } finally {
            in.close();
        }
        return out.getName();
    }

    private String displayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String v = c.getString(idx);
                    if (v != null && !v.isEmpty()) return v;
                }
            }
        } catch (Exception ignored) {
        }
        String p = uri.getLastPathSegment();
        if (p == null) return null;
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    private String describe(Uri uri) {
        String n = displayName(uri);
        return n == null ? uri.toString() : n;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, base + "-" + System.currentTimeMillis() + ext);
    }

    private static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0);
        return String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0);
    }

    /**
     * Export entry point. Everything under /root, /sdcard and the current tab's
     * /tmp is scanned, because the AI may have written its output to any of them
     * and a folder without a project marker still has to be reachable.
     */
    private void showExportRoots() {
        if (container == null) {
            toast("容器尚未就绪");
            return;
        }
        final List<File> roots = exportRoots();
        // Scanning walks real directory trees: keep it off the UI thread or a big
        // repo under /root can freeze the app for several seconds.
        overlay.setOnClickListener(null);
        overlay.setText("正在扫描容器…");
        overlay.setVisibility(View.VISIBLE);
        new Thread(() -> {
            final List<ProjectFinder.Project> projects = ProjectFinder.scan(roots, 3, 10);
            ui.post(() -> {
                overlay.setVisibility(View.GONE);
                showExportMenu(projects, roots);
            });
        }, "oc-scan").start();
    }

    private void showExportMenu(final List<ProjectFinder.Project> projects, final List<File> roots) {
        List<String> labels = new ArrayList<>();
        List<Integer> actions = new ArrayList<>();
        if (!projects.isEmpty()) {
            labels.add("📦  最近的项目与文件夹（" + projects.size() + " 个）");
            actions.add(0);
        }
        labels.add("🕒  最近修改的文件     不确定在哪就用这个");
        actions.add(1);
        labels.add("📂  浏览 /root          主目录");
        actions.add(2);
        labels.add("📂  浏览 /sdcard        导入的文件、AI 输出");
        actions.add(3);
        labels.add("📂  浏览 /tmp           当前标签的临时目录");
        actions.add(4);

        new AlertDialog.Builder(this)
                .setTitle("从容器导出")
                .setItems(labels.toArray(new String[0]), (d, w) -> {
                    int a = actions.get(w);
                    if (a == 0) showProjectList(projects, roots);
                    else if (a == 1) showRecentFiles(roots);
                    else if (a == 2) showExportBrowser(container.homeDir());
                    else if (a == 3) showExportBrowser(container.shareDir());
                    else showExportBrowser(container.guestTmpDir());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private List<File> exportRoots() {
        List<File> roots = new ArrayList<>();
        roots.add(container.homeDir());
        roots.add(container.shareDir());
        File t = container.guestTmpDir();
        if (t != null) roots.add(t);
        return roots;
    }

    /** Newest files anywhere in the container — shows where the AI actually wrote. */
    private void showRecentFiles(final List<File> roots) {
        overlay.setOnClickListener(null);
        overlay.setText("正在查找最近修改的文件…");
        overlay.setVisibility(View.VISIBLE);
        new Thread(() -> {
            final List<File> files = ProjectFinder.recentFiles(roots, 4, 25);
            ui.post(() -> {
                overlay.setVisibility(View.GONE);
                showRecentFilesList(files);
            });
        }, "oc-recent").start();
    }

    private void showRecentFilesList(final List<File> files) {
        if (files.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("没找到任何文件")
                    .setMessage("容器里还没有可导出的文件。\n\n"
                            + "让 AI 在容器里创建文件后（比如 /root 下），再回到这里。\n"
                            + "注意：/tmp 里的东西关掉标签页就没了，重要文件请让 AI 写到 /root 或 /sdcard。")
                    .setPositiveButton("好", null)
                    .show();
            return;
        }
        String[] items = new String[files.size()];
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            items[i] = f.getName() + "    " + human(f.length()) + " · " + ago(f.lastModified())
                    + "\n" + containerPath(f.getParentFile());
        }
        new AlertDialog.Builder(this)
                .setTitle("最近修改的文件")
                .setItems(items, (d, w) -> {
                    final File f = files.get(w);
                    new AlertDialog.Builder(this)
                            .setTitle(f.getName())
                            .setMessage(containerPath(f) + "\n\n" + human(f.length()))
                            .setPositiveButton("⬇ 导出这个文件", (dd, ww) -> startExport(f))
                            .setNeutralButton("打开所在文件夹", (dd, ww) -> showExportBrowser(f.getParentFile()))
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("返回", (d, w) -> showExportRoots())
                .show();
    }

    /** Lists detected projects; tap one to zip it or dig into it. */
    private void showProjectList(final List<ProjectFinder.Project> projects, final List<File> roots) {
        final String[] items = new String[projects.size()];
        for (int i = 0; i < projects.size(); i++) {
            ProjectFinder.Project p = projects.get(i);
            String kind = p.hasMarker() ? p.marker : "文件夹";
            items[i] = p.dir.getName() + "    [" + kind + "]\n"
                    + p.files + " 个文件 · " + human(p.bytes) + " · " + ago(p.modified)
                    + "    " + containerPath(p.dir);
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要导出的项目")
                .setItems(items, (d, w) -> {
                    final ProjectFinder.Project p = projects.get(w);
                    new AlertDialog.Builder(this)
                            .setTitle(p.dir.getName())
                            .setMessage(containerPath(p.dir)
                                    + "\n\n" + p.files + " 个文件 · " + human(p.bytes)
                                    + "\n最近修改 " + ago(p.modified)
                                    + "\n\n打包成 ZIP 后解压即完整目录，.git 也在里面。")
                            .setPositiveButton("⬇ 打包为 ZIP", (dd, ww) -> startZipExport(p.dir))
                            .setNeutralButton("浏览文件", (dd, ww) -> showExportBrowser(p.dir))
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("返回", (d, w) -> showExportRoots())
                .show();
    }

    /** "3 天前" style label for a timestamp. */
    private static String ago(long t) {
        if (t <= 0) return "未知时间";
        long d = System.currentTimeMillis() - t;
        if (d < 60_000L) return "刚刚";
        if (d < 3_600_000L) return (d / 60_000L) + " 分钟前";
        if (d < 86_400_000L) return (d / 3_600_000L) + " 小时前";
        if (d < 30L * 86_400_000L) return (d / 86_400_000L) + " 天前";
        return (d / (30L * 86_400_000L)) + " 个月前";
    }

    /** Directory browser: tap a folder to enter, tap a file to export it. */
    private void showExportBrowser(final File dir) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) {
            toast("无法读取该目录");
            return;
        }
        File[] all = dir.listFiles();
        List<File> dirs = new ArrayList<>();
        List<File> files = new ArrayList<>();
        if (all != null) {
            Arrays.sort(all);
            for (File f : all) {
                if (f.getName().startsWith(".")) continue;   // .git 之类不列出来，减少干扰
                if (f.isDirectory()) dirs.add(f);
                else if (f.isFile()) files.add(f);
            }
        }

        List<String> labels = new ArrayList<>();
        List<Object> targets = new ArrayList<>();

        labels.add("⬇  打包整个文件夹（ZIP）");
        targets.add("ZIP");

        boolean atRoot = dir.equals(container.shareDir()) || dir.equals(container.homeDir())
                || dir.equals(container.guestTmpDir());
        if (!atRoot && dir.getParentFile() != null) {
            labels.add("↩  返回上级");
            targets.add("UP");
        }
        for (File d : dirs) {
            labels.add("📁  " + d.getName());
            targets.add(d);
        }
        for (File f : files) {
            labels.add("📄  " + f.getName() + "    " + human(f.length()));
            targets.add(f);
        }
        if (dirs.isEmpty() && files.isEmpty()) {
            labels.add("（空文件夹）");
            targets.add("NONE");
        }

        new AlertDialog.Builder(this)
                .setTitle("导出 · " + containerPath(dir))
                .setItems(labels.toArray(new String[0]), (dlg, w) -> {
                    Object t = targets.get(w);
                    if ("ZIP".equals(t)) startZipExport(dir);
                    else if ("UP".equals(t)) showExportBrowser(dir.getParentFile());
                    else if ("NONE".equals(t)) { }
                    else {
                        File f = (File) t;
                        if (f.isDirectory()) showExportBrowser(f);
                        else startExport(f);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private String containerPath(File f) {
        String p = f.getAbsolutePath();
        File tmp = container.guestTmpDir();
        if (tmp != null) {
            String tp = tmp.getAbsolutePath();
            if (p.equals(tp)) return "/tmp";
            if (p.startsWith(tp + File.separator)) return "/tmp/" + p.substring(tp.length() + 1);
        }
        String share = container.shareDir().getAbsolutePath();
        String home = container.homeDir().getAbsolutePath();
        if (p.equals(share)) return "/sdcard";
        if (p.startsWith(share + File.separator)) return "/sdcard/" + p.substring(share.length() + 1);
        if (p.equals(home)) return "/root";
        if (p.startsWith(home + File.separator)) return "/root/" + p.substring(home.length() + 1);
        return p;
    }

    private void startZipExport(final File dir) {
        // Whole-home zips drag in session databases and caches: ask first.
        if (dir.equals(container.homeDir())) {
            new AlertDialog.Builder(this)
                    .setTitle("打包整个 /root？")
                    .setMessage("这里包含所有项目，也包含 opencode 的会话记录、"
                            + "登录态与缓存（.local、.cache），体积可能很大。\n\n"
                            + "只想取某个项目的话，先进入该文件夹再打包更合适。")
                    .setPositiveButton("仍要打包", (d, w) -> doStartZipExport(dir))
                    .setNegativeButton("返回", null)
                    .show();
            return;
        }
        doStartZipExport(dir);
    }

    private void doStartZipExport(File dir) {
        zipSource = dir;
        zipBaseName = dir.equals(container.shareDir()) ? "sdcard"
                : dir.equals(container.homeDir()) ? "root"
                : dir.equals(container.guestTmpDir()) ? "tmp" : dir.getName();
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_TITLE, zipBaseName + ".zip");
        try {
            startActivityForResult(i, REQ_EXPORT_ZIP);
        } catch (Exception e) {
            toast("没有可用的保存位置");
        }
    }

    /** Streams the folder straight into a zip at the picked URI — no temp copy. */
    private void writeZipToTablet(final File dir, final String base, final Uri dst) {
        zipCancel = false;
        overlay.setOnClickListener(v -> {
            zipCancel = true;
            overlay.setText("正在取消…");
        });
        overlay.setVisibility(View.VISIBLE);
        overlay.setText("正在打包 " + containerPath(dir) + "…\n\n0 个文件");
        new Thread(() -> {
            ZipPacker.Result res = null;
            String err = null;
            try (OutputStream os = getContentResolver().openOutputStream(dst)) {
                if (os == null) throw new IOException("无法创建文件");
                res = ZipPacker.pack(dir, base, os,
                        (n, b) -> ui.post(() ->
                                overlay.setText("正在打包…\n\n" + n + " 个文件 · " + human(b))),
                        () -> zipCancel);
            } catch (Exception e) {
                err = zipCancel ? "已取消" : e.getMessage();
            }
            final String ferr = err;
            final int n = res == null ? 0 : res.files;
            final long b = res == null ? 0 : res.bytes;
            ui.post(() -> {
                overlay.setOnClickListener(null);
                overlay.setVisibility(View.GONE);
                if (ferr == null) {
                    new AlertDialog.Builder(this)
                            .setTitle("导出完成")
                            .setMessage("已打包 " + n + " 个文件（" + human(b) + "）\n\n"
                                    + "在平板的文件管理器里解压 " + base + ".zip，就能看到完整的项目结构。")
                            .setPositiveButton("好", null)
                            .show();
                } else {
                    toast("导出失败：" + ferr);
                }
            });
        }, "oc-zip").start();
    }

    private void startExport(File f) {
        exportSource = f;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/octet-stream");
        i.putExtra(Intent.EXTRA_TITLE, f.getName());
        try {
            startActivityForResult(i, REQ_EXPORT);
        } catch (Exception e) {
            toast("没有可用的保存位置");
        }
    }

    private void writeToTablet(File src, Uri dst) {
        new Thread(() -> {
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = getContentResolver().openOutputStream(dst)) {
                if (out == null) throw new IOException("无法写入");
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                out.flush();
                ui.post(() -> toast("已保存 " + src.getName()));
            } catch (Exception e) {
                ui.post(() -> toast("导出失败：" + e.getMessage()));
            }
        }, "oc-export").start();
    }

    // ----------------------------------------------------------------- update

    private String installedVersion() {
        return getSharedPreferences("oc_ui", MODE_PRIVATE).getString("oc_ver", BUILD_VERSION);
    }

    private void checkUpdate() {
        toast("检查更新中…");
        new Thread(() -> {
            try {
                String[] latest = Updater.latest();
                String cur = installedVersion();
                ui.post(() -> showUpdateDialog(cur, latest[0], latest[1]));
            } catch (Exception e) {
                ui.post(() -> toast("检查失败：" + e.getMessage()));
            }
        }, "oc-check").start();
    }

    private void showUpdateDialog(String cur, String latest, String url) {
        if (Updater.compare(cur, latest) >= 0) {
            new AlertDialog.Builder(this)
                    .setTitle("已是最新")
                    .setMessage("当前版本 " + cur + " 已是 GitHub 上的最新正式版。")
                    .setPositiveButton("好", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("发现新版本 " + latest)
                .setMessage("当前 " + cur + "  →  最新 " + latest
                        + "\n\n将下载约 125 MB 并替换容器内的引擎，完成后终端会自动重启。")
                .setPositiveButton("升级", (d, w) -> doUpdate(latest, url))
                .setNegativeButton("取消", null)
                .show();
    }

    private void doUpdate(String version, String url) {
        updating = true;
        overlay.setOnClickListener(null);
        overlay.setVisibility(View.VISIBLE);
        overlay.setText("正在升级 OpenCode…\n\n准备中");
        new Thread(() -> {
            try {
                stopAllParallel(4000);
                updating = true;
                Updater.install(version, url,
                        new java.io.File(getFilesDir(), "bin"),
                        new java.io.File(getFilesDir(), "tmp"),
                        new Updater.Cb() {
                            @Override
                            public void onStatus(String text, int percent) {
                                ui.post(() -> overlay.setText("正在升级 OpenCode…\n\n" + text + "  " + percent + "%"));
                            }

                            @Override
                            public void onDone(String v) {
                                ui.post(() -> {
                                    getSharedPreferences("oc_ui", MODE_PRIVATE).edit().putString("oc_ver", v).apply();
                                    updating = false;
                                    overlay.setVisibility(View.GONE);
                                    toast("已升级到 " + v);
                                    closeAllTabs();
                                    newTab();
                                });
                            }

                            @Override
                            public void onError(String msg) {
                                ui.post(() -> {
                                    updating = false;
                                    overlay.setVisibility(View.GONE);
                                    toast("升级失败：" + msg);
                                    closeAllTabs();
                                    newTab();
                                });
                            }
                        });
            } catch (Exception e) {
                ui.post(() -> {
                    updating = false;
                    overlay.setVisibility(View.GONE);
                    toast("升级失败：" + e.getMessage());
                    closeAllTabs();
                    newTab();
                });
            }
        }, "oc-update").start();
    }

    // ------------------------------------------------------------ config UI

    /** Callback for the small text dialogs below. */
    private interface TextCallback {
        void onText(String text) throws Exception;
    }

    /**
     * Callback for the multi-line editor. Returns true to close the editor and
     * false to keep it open (after, for example, showing a confirm dialog of its
     * own). Avoids the old throw-a-magic-string hack for that control flow.
     */
    private interface EditorCallback {
        boolean onSave(String text) throws Exception;
    }

    /**
     * Everything that used to require typing commands inside the container:
     * API keys, default model, AGENTS.md, custom agent files.
     */
    private void showConfigCenter() {
        if (container == null) {
            toast("容器尚未就绪");
            return;
        }
        String[] items = {
                "🔑  API Key：配置 / 更换 / 删除",
                "🤖  默认模型（provider/model）",
                "📝  全局 AGENTS.md（对所有项目生效）",
                "📝  项目 AGENTS.md（只对该项目生效）",
                "🧩  自定义 Agent（agents/*.md）",
                "🧾  原始 opencode.json",
                "📂  配置文件位置与状态"
        };
        new AlertDialog.Builder(this)
                .setTitle("配置中心")
                .setItems(items, (d, w) -> {
                    switch (w) {
                        case 0: showApiKeys(); break;
                        case 1: editDefaultModel(); break;
                        case 2: editGlobalAgents(); break;
                        case 3: editProjectAgents(); break;
                        case 4: showAgentFiles(); break;
                        case 5: showRawConfig(); break;
                        default: showConfigPaths(); break;
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** Loads config, explaining the JSONC case instead of silently failing. */
    private Map<String, Object> loadConfigOrExplain() {
        File f = OcConfig.file(container.homeDir());
        try {
            return OcConfig.load(f);
        } catch (IllegalArgumentException e) {
            new AlertDialog.Builder(this)
                    .setTitle("配置文件无法结构化编辑")
                    .setMessage(e.getMessage()
                            + "\n\nopencode 支持 JSONC（带 // 注释），这里只能安全解析纯 JSON。"
                            + "请改用「原始 opencode.json」直接编辑文本。")
                    .setPositiveButton("去改文本", (d, w) -> showRawConfig())
                    .setNegativeButton("取消", null)
                    .show();
            return null;
        }
    }

    private boolean saveConfig(Map<String, Object> root) {
        try {
            OcConfig.save(OcConfig.file(container.homeDir()), root);
            return true;
        } catch (IOException e) {
            toast("保存失败：" + e.getMessage());
            return false;
        }
    }

    private void afterConfigSaved() {
        toast("已保存 · 重启 opencode 后生效（退出 TUI 再运行，或关掉标签页新建）");
    }

    // ------------------------------------------------------------ API keys

    private void showApiKeys() {
        final Map<String, Object> root = loadConfigOrExplain();
        if (root == null) return;

        List<OcConfig.Provider> ps = OcConfig.presets();
        List<String> labels = new ArrayList<>();
        for (OcConfig.Provider p : ps) {
            String key = OcConfig.apiKey(root, p.id);
            labels.add(p.label + "    " + (key.isEmpty() ? "未配置" : "已配置 " + OcConfig.mask(key)));
        }
        labels.add("＋  自定义服务（OpenAI 兼容：baseURL + 模型）");

        new AlertDialog.Builder(this)
                .setTitle("API Key")
                .setItems(labels.toArray(new String[0]), (d, w) -> {
                    if (w == ps.size()) showCustomProvider();
                    else askApiKey(root, ps.get(w));
                })
                .setNegativeButton("返回", (d, w) -> showConfigCenter())
                .show();
    }

    private void askApiKey(final Map<String, Object> root, final OcConfig.Provider p) {
        final String current = OcConfig.apiKey(root, p.id);
        if (!current.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle(p.label)
                    .setMessage("当前：" + OcConfig.mask(current)
                            + "\n写入位置：providers." + p.id + ".settings.apiKey")
                    .setPositiveButton("更换", (d, w) -> promptApiKey(root, p))
                    .setNeutralButton("删除", (d, w) -> {
                        OcConfig.clearApiKey(root, p.id);
                        if (saveConfig(root)) {
                            toast("已删除 " + p.label + " 的 Key");
                            showApiKeys();
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        promptApiKey(root, p);
    }

    private void promptApiKey(final Map<String, Object> root, final OcConfig.Provider p) {
        inputDialog(p.label + " API Key",
                "写入 providers." + p.id + ".settings.apiKey\n"
                        + "对应环境变量：" + p.env + "（写在配置里更省事，明文保存在 App 私有目录）",
                "", text -> {
                    String v = text.trim();
                    if (v.isEmpty()) throw new IllegalArgumentException("没有输入内容");
                    OcConfig.setApiKey(root, p.id, v);
                    if (!saveConfig(root)) return;
                    if (OcConfig.model(root).isEmpty() && p.hintModel != null) {
                        // Never write a model silently: a fixed id can be wrong
                        // for a given engine build, so prefill it into an input
                        // the user can correct or blank out before it is saved.
                        new AlertDialog.Builder(this)
                                .setTitle("顺便设个默认模型？")
                                .setMessage("当前没有默认模型。下面只是示例，"
                                        + "如果和你的引擎版本对不上，请直接改；留空则跳过。")
                                .setPositiveButton("设置", (dd, ww) ->
                                        inputDialog("默认模型",
                                                "格式 provider/model，例如 " + p.hintModel
                                                        + "。留空表示不设置，改用 TUI 里的 /models 选择。",
                                                p.hintModel, model -> {
                                                    OcConfig.setModel(root, model.trim());
                                                    if (saveConfig(root)) afterConfigSaved();
                                                }))
                                .setNegativeButton("以后再说", (dd, ww) -> afterConfigSaved())
                                .show();
                    } else {
                        afterConfigSaved();
                    }
                });
    }

    /** Registers an OpenAI-compatible endpoint (DeepSeek proxy, vLLM, one-api...). */
    private void showCustomProvider() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, dp(6), pad, 0);

        EditText id = field("标识（英文小写，如 acme）", "");
        EditText name = field("显示名（可留空）", "");
        EditText base = field("baseURL（如 https://api.deepseek.com/v1）", "");
        EditText model = field("模型 ID（如 deepseek-chat）", "");
        EditText key = field("API Key", "");
        for (EditText e : new EditText[]{id, name, base, model, key}) box.addView(e);

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("自定义 OpenAI 兼容服务")
                .setMessage("会写入 providers.<标识>，package 用 openai-compatible，同时登记一个模型。")
                .setView(box)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();

        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String pid = id.getText().toString().trim().toLowerCase();
                    String url = base.getText().toString().trim();
                    String mid = model.getText().toString().trim();
                    if (!pid.matches("[a-z0-9][a-z0-9._-]*")) {
                        toast("标识只能用英文小写、数字、点、横线");
                        return;
                    }
                    if (url.isEmpty() || mid.isEmpty()) {
                        toast("baseURL 和模型 ID 必填");
                        return;
                    }
                    Map<String, Object> root = loadConfigOrExplain();
                    if (root == null) return;
                    OcConfig.addCustomProvider(root, pid, name.getText().toString(),
                            url, mid, key.getText().toString());
                    if (!saveConfig(root)) return;
                    dlg.dismiss();
                    afterConfigSaved();
                    toast("已添加 " + pid + "/" + mid);
                }));
        dlg.show();
    }

    // --------------------------------------------------------------- model

    private void editDefaultModel() {
        final Map<String, Object> root = loadConfigOrExplain();
        if (root == null) return;
        String cur = OcConfig.model(root);
        inputDialog("默认模型",
                "格式 provider/model，例如 anthropic/claude-sonnet-5-5。留空则清除（改用 /models 里选的）。",
                cur, text -> {
                    OcConfig.setModel(root, text.trim());
                    if (saveConfig(root)) afterConfigSaved();
                });
    }

    // ------------------------------------------------------------ agents.md

    private static final String AGENTS_TEMPLATE =
            "# 全局规则\n\n"
                    + "- 用中文回答。\n"
                    + "- 改代码前先读相关文件，不要凭猜测修改。\n"
                    + "- 回复简洁，不要复述已经说过的内容。\n";

    private void editGlobalAgents() {
        final File f = OcConfig.globalAgents(container.homeDir());
        String text = OcConfig.readText(f, 512 * 1024);
        boolean fresh = text.isEmpty();
        editTextDialog("全局 AGENTS.md",
                fresh ? "文件还不存在，保存后创建。" : "路径：~/.config/opencode/AGENTS.md",
                fresh ? AGENTS_TEMPLATE : text,
                body -> {
                    OcConfig.writeText(f, body);
                    afterConfigSaved();
                    return true;
                });
    }

    private void editProjectAgents() {
        overlay.setOnClickListener(null);
        overlay.setText("正在扫描项目…");
        overlay.setVisibility(View.VISIBLE);
        new Thread(() -> {
            final List<ProjectFinder.Project> projects =
                    ProjectFinder.scan(container.homeDir(), 3, 20);
            ui.post(() -> {
                overlay.setVisibility(View.GONE);
                pickProjectForAgents(projects);
            });
        }, "oc-agents").start();
    }

    private void pickProjectForAgents(final List<ProjectFinder.Project> projects) {
        if (projects.isEmpty()) {
            toast("没找到项目目录，先在 /root 下建一个");
            return;
        }
        String[] items = new String[projects.size()];
        for (int i = 0; i < projects.size(); i++) {
            ProjectFinder.Project p = projects.get(i);
            items[i] = p.dir.getName() + "    " + containerPath(p.dir);
        }
        new AlertDialog.Builder(this)
                .setTitle("为哪个项目写 AGENTS.md")
                .setItems(items, (d, w) -> {
                    final File dir = projects.get(w).dir;
                    final File f = new File(dir, "AGENTS.md");
                    String text = OcConfig.readText(f, 512 * 1024);
                    boolean fresh = text.isEmpty();
                    editTextDialog(dir.getName() + " / AGENTS.md",
                            fresh ? "保存后创建 " + containerPath(f) : "路径：" + containerPath(f),
                            fresh ? "# " + dir.getName() + " 项目规则\n\n- \n" : text,
                            body -> {
                                OcConfig.writeText(f, body);
                                afterConfigSaved();
                                return true;
                            });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ----------------------------------------------------------- agent files

    private void showAgentFiles() {
        final File dir = OcConfig.agentsDir(container.homeDir());
        File[] all = dir.listFiles();
        final List<File> files = new ArrayList<>();
        if (all != null) {
            Arrays.sort(all);
            for (File f : all) if (f.isFile() && f.getName().endsWith(".md")) files.add(f);
        }
        List<String> labels = new ArrayList<>();
        labels.add("＋  新建 Agent");
        for (File f : files) labels.add("🤖  " + f.getName() + "    " + human(f.length()));

        new AlertDialog.Builder(this)
                .setTitle("自定义 Agent")
                .setItems(labels.toArray(new String[0]), (d, w) -> {
                    if (w == 0) newAgentFile(dir);
                    else editAgentFile(files.get(w - 1));
                })
                .setNegativeButton("返回", (d, w) -> showConfigCenter())
                .show();
    }

    private void newAgentFile(final File dir) {
        inputDialog("新建 Agent", "文件名，例如 reviewer.md（会自动补 .md）", "",
                text -> {
                    String name = text.trim();
                    if (name.isEmpty()) throw new IllegalArgumentException("没有输入文件名");
                    if (!name.endsWith(".md")) name += ".md";
                    if (name.contains("/")) throw new IllegalArgumentException("文件名不能带斜杠");
                    final File f = new File(dir, name);
                    if (f.exists()) throw new IllegalArgumentException("同名文件已存在");
                    String body = "---\n"
                            + "description: 什么时候该用这个 agent\n"
                            + "mode: subagent\n"
                            + "---\n\n"
                            + "你是一个专注于该任务的助手。\n";
                    OcConfig.writeText(f, body);
                    afterConfigSaved();
                    editAgentFile(f);
                });
    }

    private void editAgentFile(final File f) {
        new AlertDialog.Builder(this)
                .setTitle(f.getName())
                .setItems(new String[]{"✏️ 编辑", "🗑 删除"}, (d, w) -> {
                    if (w == 0) {
                        String text = OcConfig.readText(f, 512 * 1024);
                        editTextDialog(f.getName(), "路径：~/.config/opencode/agents/" + f.getName(),
                                text, body -> {
                                    OcConfig.writeText(f, body);
                                    afterConfigSaved();
                                    return true;
                                });
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("删除 " + f.getName() + "？")
                                .setPositiveButton("删除", (dd, ww) -> {
                                    if (f.delete()) toast("已删除");
                                    else toast("删除失败");
                                    showAgentFiles();
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // -------------------------------------------------------------- raw json

    private void showRawConfig() {
        final File f = OcConfig.file(container.homeDir());
        String text = OcConfig.readText(f, 2 << 20);
        if (text.isEmpty()) {
            text = "{\n  \"$schema\": \"https://opencode.ai/config.json\"\n}\n";
        }
        editTextDialog("opencode.json", "路径：~/.config/opencode/opencode.json", text,
                body -> {
                    try {
                        MiniJson.parseObject(body);
                    } catch (IllegalArgumentException e) {
                        // Keep the editor open behind this warning so "返回修改"
                        // leaves the user exactly where they were.
                        new AlertDialog.Builder(this)
                                .setTitle("不是合法 JSON")
                                .setMessage(e.getMessage()
                                        + "\n\n如果是 JSONC（含注释），可以照样保存；opencode 能读，"
                                        + "但配置中心的其他功能将无法解析它。")
                                .setPositiveButton("仍然保存", (d, w) -> {
                                    try {
                                        OcConfig.writeText(f, body);
                                        afterConfigSaved();
                                    } catch (IOException io) {
                                        toast("保存失败：" + io.getMessage());
                                    }
                                })
                                .setNegativeButton("返回修改", null)
                                .show();
                        return false;   // editor stays open; the dialog above handles it
                    }
                    OcConfig.writeText(f, body);
                    afterConfigSaved();
                    return true;
                });
    }

    private void showConfigPaths() {
        File cfg = OcConfig.file(container.homeDir());
        File ag = OcConfig.globalAgents(container.homeDir());
        File ad = OcConfig.agentsDir(container.homeDir());
        int configured = 0;
        String model = "";
        try {
            Map<String, Object> root = OcConfig.load(cfg);
            model = OcConfig.model(root);
            for (OcConfig.Provider p : OcConfig.presets()) {
                if (!OcConfig.apiKey(root, p.id).isEmpty()) configured++;
            }
        } catch (IllegalArgumentException ignored) {
            // JSONC or broken: counts stay at zero, the path is still useful.
        }
        StringBuilder sb = new StringBuilder();
        sb.append("opencode.json\n").append(containerPath(cfg)).append("\n\n");
        sb.append("AGENTS.md\n").append(containerPath(ag)).append("\n\n");
        sb.append("agents/\n").append(containerPath(ad)).append("\n\n");
        sb.append("已配置 Key：").append(configured).append(" 个服务商\n");
        sb.append("默认模型：").append(model.isEmpty() ? "（未设置，用 /models 选）" : model);

        new AlertDialog.Builder(this)
                .setTitle("配置文件位置")
                .setMessage(sb.toString())
                .setPositiveButton("好", null)
                .show();
    }

    // ------------------------------------------------------- dialog helpers

    private EditText field(String hint, String initial) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(initial);
        e.setSingleLine(true);
        e.setTextSize(13);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        e.setLayoutParams(lp);
        return e;
    }

    private void inputDialog(String title, String message, String initial, final TextCallback cb) {
        final EditText et = field("", initial);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(et);

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setView(box)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();

        dlg.setOnShowListener(d -> {
            et.requestFocus();
            dlg.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    cb.onText(et.getText().toString());
                    dlg.dismiss();
                } catch (Exception e) {
                    toast(e.getMessage() == null ? "保存失败" : e.getMessage());
                }
            });
        });
        dlg.show();
    }

    /** Monospace multi-line editor sized to roughly half the screen. */
    private void editTextDialog(String title, String hint, String initial, final EditorCallback cb) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, dp(6), pad, 0);

        if (hint != null && !hint.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText(hint);
            tv.setTextSize(11);
            tv.setTextColor(0xFF8B949E);
            tv.setPadding(0, 0, 0, dp(6));
            box.addView(tv);
        }

        final EditText et = new EditText(this);
        et.setText(initial);
        et.setTextSize(12);
        et.setTypeface(android.graphics.Typeface.MONOSPACE);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setBackgroundColor(0xFF0F141C);
        et.setTextColor(0xFFE6EDF3);
        et.setPadding(dp(8), dp(8), dp(8), dp(8));
        et.setHorizontallyScrolling(false);

        ScrollView sv = new ScrollView(this);
        sv.addView(et, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.52);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h));

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();

        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    boolean close;
                    try {
                        close = cb.onSave(et.getText().toString());
                    } catch (Exception e) {
                        toast(e.getMessage() == null ? "保存失败" : e.getMessage());
                        return;
                    }
                    if (close) dlg.dismiss();
                }));
        dlg.show();
    }

    private void showBackgroundSettings() {
        final SharedPreferences prefs = getSharedPreferences(PREF_BG, MODE_PRIVATE);

        final CheckBox cbRun = new CheckBox(this);
        cbRun.setText("切到后台时保持会话运行（前台服务）");
        cbRun.setChecked(prefs.getBoolean(KEY_BG_ENABLED, true));

        final CheckBox cbWake = new CheckBox(this);
        cbWake.setText("后台保持 CPU 唤醒（长任务更稳，略耗电）");
        cbWake.setChecked(prefs.getBoolean(KEY_BG_WAKE, true));

        TextView note = new TextView(this);
        note.setText("· 切到后台或锁屏后，通知栏会出现一条常驻通知；点「停止全部」可结束所有标签页。\n"
                + "· 后台输出先缓存（每个会话上限 4 MB），回到 App 时补齐；超出上限会丢弃较早内容。\n"
                + "· 国产 ROM（小米 / 华为 / OPPO / vivo 等）请在系统设置里再允许「后台运行 / 自启动」，"
                + "否则仍可能被系统清掉。\n"
                + "· 从最近任务里划掉本应用会结束会话，避免下次打开时残留重复进程。");
        note.setTextSize(12.5f);
        note.setTextColor(0xFF8B949E);
        note.setLineSpacing(dp(2), 1f);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(cbRun, new LinearLayout.LayoutParams(-1, -2));
        box.addView(cbWake, new LinearLayout.LayoutParams(-1, -2));
        box.addView(note, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sv = new ScrollView(this);
        sv.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("后台运行")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> {
                    bgEnabled = cbRun.isChecked();
                    bgWake = cbWake.isChecked();
                    prefs.edit()
                            .putBoolean(KEY_BG_ENABLED, bgEnabled)
                            .putBoolean(KEY_BG_WAKE, bgWake)
                            .apply();
                    updateKeepAlive();
                    toast(bgEnabled ? "后台保活已开启" : "后台保活已关闭");
                })
                .setNeutralButton("电池优化设置", (d, w) -> openBatterySettings())
                .setNegativeButton("取消", null)
                .show();
    }

    private void openBatterySettings() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                android.os.PowerManager pm =
                        (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    toast("已经忽略电池优化，无需再设置");
                    return;
                }
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
                return;
            }
        } catch (Exception ignored) {
            // Some ROMs do not export that activity; fall through.
        }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            toast("打不开系统设置，请手动在「电池」里允许本应用后台运行");
        }
    }

    private void showDiagnostics() {
        final String report = "WebView: " + webViewInfo()
                + "\n页面就绪: " + pageReady
                + "\n加载方式: " + pageLoadMode
                + "\n页面错误: " + (pageError.isEmpty() ? "无" : pageError)
                + "\n\n" + (container == null ? "容器未初始化" : container.selfTest());
        new AlertDialog.Builder(this)
                .setTitle("诊断信息")
                .setMessage(report)
                .setPositiveButton("复制", (d, w) -> copyText(report))
                .setNegativeButton("关闭", null)
                .show();
    }

    private String webViewInfo() {
        if (Build.VERSION.SDK_INT < 26) return "未知（API " + Build.VERSION.SDK_INT + "）";
        try {
            android.content.pm.PackageInfo pi = WebView.getCurrentWebViewPackage();
            if (pi == null) return "缺失";
            return pi.packageName + " " + pi.versionName;
        } catch (Throwable t) {
            return "读取失败: " + t.getClass().getSimpleName();
        }
    }

    private void showHelp() {
        new AlertDialog.Builder(this)
                .setTitle("快捷键说明")
                .setMessage(
                        "屏幕键条：Esc / Tab / Ctrl / Alt / 方向键 / Home / End / PgUp / PgDn\n\n" +
                                "Ctrl、Alt 会弹出组合键面板，用于输入手机软键盘打不出的组合键。\n\n" +
                                "OpenCode 的 leader 键是 Ctrl+X，因此「新会话」= ^X 然后 n，已做成独立按钮：\n" +
                                "  ^X n 新会话   ^X m 模型列表   ^X a Agent 列表\n" +
                                "  ^X l 会话列表  ^X u 撤销       ^X c 压缩上下文\n\n" +
                                "Shift+Tab 切换 Agent；Ctrl+J 在输入框内换行；Esc 中断回答。\n\n" +
                                "物理键盘：Alt+1..9 触发第 N 个宏，Ctrl+字母 直接透传。\n\n" +
                                "长按任意宏按钮可修改它发送的内容（支持 \\x18 这类转义）。\n\n" +
                                "后台：切走或锁屏后会话继续运行，通知栏可一键停止全部。\n" +
                                "设置入口：菜单 → 📌 后台运行设置。\n\n" +
                                "虚拟化/分身：本应用需要执行私有目录里的 proot、wtermd。\n" +
                                "VirtualPlay、双开助手、平行空间这类环境常常禁止或阻塞该操作，\n" +
                                "表现为一直停在「准备容器」。请装到系统本体；要虚拟机请用 VMOS。\n" +
                                "遇到问题时：菜单 → 诊断信息 → 复制，把内容发出来。\n\n" +
                                "首次使用请先执行：opencode auth login")
                .setPositiveButton("好", null)
                .show();
    }

    // ------------------------------------------------------------------ bridge

    private class Bridge {
        @JavascriptInterface
        public void ready() {
            ui.post(() -> {
                pageReady = true;
                ensureStarted();
            });
        }

        @JavascriptInterface
        public void send(int tabId, String b64) {
            Session s = byId(tabId);
            if (s == null) return;
            try {
                s.container.send(Base64.decode(b64, Base64.NO_WRAP));
            } catch (IllegalArgumentException ignored) {
            }
        }

        @JavascriptInterface
        public void resize(int tabId, int c, int r) {
            if (active != null && active.id == tabId) {
                cols = c;
                rows = r;
            }
            Session s = byId(tabId);
            if (s != null) s.container.resize(c, r);
        }

        @JavascriptInterface
        public void log(String msg) {
            Log.i("OCWeb", msg);
        }

        @JavascriptInterface
        public String clipboard() {
            return readClip();
        }

        @JavascriptInterface
        public void setClipboard(String s) {
            writeClip(s);
        }

        @JavascriptInterface
        public void macro(int i) {
            ui.post(() -> runMacro(i));
        }

        @JavascriptInterface
        public void askInput() {
            ui.post(MainActivity.this::showInputDialog);
        }

        @JavascriptInterface
        public void paste() {
            ui.post(MainActivity.this::pasteToTerminal);
        }

        @JavascriptInterface
        public void toastMsg(String s) {
            ui.post(() -> toast(s));
        }

        @JavascriptInterface
        public void title(int tabId, String t) {
            Session s = byId(tabId);
            if (s == null || s != active || t == null) return;
            ui.post(() -> title.setText(s.name + " · " + t));
        }
    }
}
