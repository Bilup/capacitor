package org.bilup.app;

import android.app.Activity;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.bilup.app.core.AppState;
import org.bilup.app.core.BilupLog;
import org.bilup.app.core.CrashLog;
import org.bilup.app.core.MemoryBudget;
import org.bilup.app.web.AssetServer;
import org.bilup.app.web.BilupWebViewClient;
import org.bilup.app.web.Bridge;
import org.bilup.app.web.HeartbeatWatchdog;

/**
 * 编辑器进程。
 *
 * 这个 Activity 里有一个刻意的设计：**它随时准备去死**。
 * 渲染进程被撑爆时，我们不去"抢救"，而是干净地退出、回到守护页、
 * 把"上次是怎么死的"记下来。下一次用更低的配置再试。
 *
 * 原因是 Android 上不存在"抢救一个 OOM 的 WebView"这回事：
 * 渲染进程一死，WebView 对象就永久失效，唯一正确做法是换一个新实例（新进程）。
 */
public class EditorActivity extends Activity
        implements BilupWebViewClient.Listener, Bridge.Host {

    public static final String EXTRA_PROJECT = "bilup.projectId";
    public static final String EXTRA_LEVEL = "bilup.level";

    private static final String STAGE = "edit";

    private WebView webView;
    private HeartbeatWatchdog watchdog;
    private BilupWebViewClient client;
    private Bridge bridge;

    private String projectId = "";
    private String level = "full";

    private boolean destroyed;
    private int stallCount;
    private long lastStallAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = safe(getIntent().getStringExtra(EXTRA_PROJECT));
        level = safe(getIntent().getStringExtra(EXTRA_LEVEL));
        if (level.isEmpty()) {
            level = "full";
        }

        BilupLog.i("Editor", "open project=" + projectId + " level=" + level
                + " pss=" + MemoryBudget.currentPssMb(this) + "MB");

        // 记住"上次打开的是谁"，崩溃后守护页才知道该提示哪个作品
        AppState.putString(this, AppState.KEY_LAST_PROJECT_ID, projectId);

        buildWebView();
        loadPage();
    }

    private void buildWebView() {
        WebView wv = new WebView(this);

        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 作品播放/运行不依赖用户手势，否则 Web Audio 在 Android 上会被静默挂起
        s.setMediaPlaybackRequiresUserGesture(false);
        // 安全与稳定性：本地源不需要读任意文件，一律关掉
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        // 缩放手势留给作品自己（stage 缩放由 JS 处理），系统缩放会抢事件
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        // 系统字体放大不应改变编辑器布局（很多 ROM 默认 1.15x，会把工具栏挤乱）
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        wv.setBackgroundColor(0xFF0F1115);
        wv.setVerticalScrollBarEnabled(false);
        wv.setHorizontalScrollBarEnabled(false);

        // 老机器多任务时，渲染进程优先被回收；IMPORTANT 能显著降低"切回来白屏"的概率
        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);

        boolean debuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        WebView.setWebContentsDebuggingEnabled(debuggable);

        applyInsets(wv);

        setContentView(wv);
        webView = wv;

        AssetServer assets = new AssetServer(this);
        client = new BilupWebViewClient(this, assets, this);
        wv.setWebViewClient(client);

        watchdog = new HeartbeatWatchdog(new HeartbeatWatchdog.Callback() {
            @Override
            public void onStall(long gapMs) {
                handleStall(gapMs);
            }
        });

        bridge = new Bridge(this, client, watchdog, this, projectId, level);
        wv.addJavascriptInterface(bridge, Bridge.JS_NAME);
    }

    /**
     * 处理系统栏与输入法占位。
     * targetSdk 35 起 Android 15 强制全屏铺满，不做这一步 WebView 会被状态栏压住，
     * 编辑器顶部的菜单栏点不到。
     *
     * 这里刻意用已废弃的 getSystemWindowInsetTop/Bottom，而不是
     * WindowInsets.getInsets(Type)：后者是 API 30 才有的类型，
     * 出现在方法体里会让 26~29 的机器在类校验阶段就有加载风险。
     * 废弃 API 在 35 上仍然正确返回数值，是这里更安全的选择。
     */
    @SuppressWarnings("deprecation")
    private void applyInsets(WebView wv) {
        wv.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top = insets.getSystemWindowInsetTop();
                int bottom = insets.getSystemWindowInsetBottom();
                v.setPadding(0, top, 0, bottom);
                return insets;
            }
        });
    }

    private void loadPage() {
        String query = "project=" + android.net.Uri.encode(projectId) + "&level=" + level;
        // 加载 editor 路由而不是 index.html：
        // 开了社区首页的构建里 index.html 是社区页，非要 editor 才是编辑器。
        // AssetServer 会把 /editor 映射到 editor.html；没有构建产物时回退到占位页。
        String url = AssetServer.pageUrl("editor", query);
        BilupLog.i("Editor", "load " + url);
        if (watchdog != null) {
            watchdog.onPageStarted();
        }
        try {
            webView.loadUrl(url);
        } catch (Throwable t) {
            BilupLog.e("Editor", "loadUrl failed", t);
            goGuard("load_failed");
        }
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
        }
        if (watchdog != null) {
            watchdog.start();
            // 只重置计时，不改 pageReady 状态：从对话框/后台回来时页面其实还活着，
            // 若在这里调 onPageStarted 会把 pageReady 打回 false，看门狗就再也不工作了。
            watchdog.beat();
        }
    }

    @Override
    protected void onPause() {
        // 顺序反了会误报：先停看门狗，再暂停 WebView
        if (watchdog != null) {
            watchdog.stop();
        }
        if (webView != null) {
            webView.onPause();
            webView.pauseTimers();
        }
        super.onPause();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 系统内存吃紧时主动让 WebView 还一部分：比等它被 LMK 杀掉强
        if (webView == null) {
            return;
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            try {
                webView.freeMemory();
            } catch (Throwable ignored) {
            }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            try {
                webView.clearCache(false); // 只清内存缓存，不动磁盘
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (webView != null) {
            try {
                webView.freeMemory();
                webView.clearCache(false);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (watchdog != null) {
            watchdog.stop();
            watchdog = null;
        }
        if (bridge != null) {
            bridge.detach();
        }
        if (webView != null) {
            try {
                webView.removeJavascriptInterface(Bridge.JS_NAME);
                // 先换掉 WebViewClient 再销毁：防止销毁过程中渲染进程的回调
                // 打到已经进入销毁流程的 Activity 上
                webView.setWebViewClient(new android.webkit.WebViewClient());
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable t) {
                BilupLog.w("Editor", "webView destroy failed: " + t);
            }
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // 先让 Web 层把快照刷下去（最多等 400ms），再退出。
        // 不这么做的话，用户"编辑完直接返回"会丢掉最后几秒的修改。
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        try {
            webView.evaluateJavascript(
                    "window.__bilupFlush ? window.__bilupFlush() : null", null);
        } catch (Throwable ignored) {
        }
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) {
                    finish();
                }
            }
        }, 600);
    }

    // ------------------------------------------------------------ 回调

    @Override
    public void onRendererGone(boolean didCrash) {
        String detail = "pss=" + MemoryBudget.currentPssMb(this) + "MB level=" + level
                + " project=" + projectId;
        CrashLog.record(this,
                didCrash ? CrashLog.KIND_RENDERER_CRASH : CrashLog.KIND_RENDERER_KILLED,
                STAGE, detail);
        BilupLog.e("Editor", "renderer gone didCrash=" + didCrash + " " + detail);
        goGuard(didCrash ? "renderer_crash" : "renderer_killed");
    }

    @Override
    public void onPageReady() {
        if (watchdog != null) {
            watchdog.onPageReady();
        }
    }

    @Override
    public void onLoadError(String description) {
        CrashLog.record(this, CrashLog.KIND_IMPORT_FAILED, "load", description);
        goGuard("load_error");
    }

    @Override
    public void onExitRequested(String reason) {
        BilupLog.i("Editor", "exit requested: " + reason);
        finish();
    }

    // ------------------------------------------------------------ 内部

    /**
     * 主线程卡死。
     *
     * 第一次：reload（作品快照在 5 秒内一定已经落盘，损失可接受）。
     * 一分钟内第二次：不再挣扎，回守护页并降级重开——
     * 说明这个作品在这台机器上就是跑不动，再重启也是同样的结果。
     */
    private void handleStall(long gapMs) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                long now = SystemClock.elapsedRealtime();
                if (now - lastStallAt > 120_000L) {
                    stallCount = 0;
                }
                lastStallAt = now;
                stallCount++;

                CrashLog.record(EditorActivity.this, CrashLog.KIND_HEARTBEAT_STALL, STAGE,
                        "gap=" + gapMs + "ms n=" + stallCount + " level=" + level);

                if (stallCount >= 2 || webView == null) {
                    goGuard("stall");
                    return;
                }
                try {
                    android.widget.Toast.makeText(EditorActivity.this,
                            "界面无响应，正在恢复…", android.widget.Toast.LENGTH_SHORT).show();
                    webView.reload();
                } catch (Throwable t) {
                    goGuard("stall_reload_failed");
                }
            }
        });
    }

    /** 回到守护页。这是"不闪退"的落点：用户看到的永远是一个页面，不是桌面。 */
    private void goGuard(String reason) {
        if (destroyed || isFinishing()) {
            return;
        }
        destroyed = true;
        try {
            Intent i = new Intent(this, GuardActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra(GuardActivity.EXTRA_REASON, reason);
            startActivity(i);
        } catch (Throwable t) {
            BilupLog.e("Editor", "cannot return to guard", t);
        }
        finish();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
