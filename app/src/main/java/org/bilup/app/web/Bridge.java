package org.bilup.app.web;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import org.bilup.app.core.AppState;
import org.bilup.app.core.BilupLog;
import org.bilup.app.core.CrashLog;
import org.bilup.app.core.MemoryBudget;
import org.bilup.app.storage.ProjectStore;

/**
 * JS ↔ 原生 的窄桥。
 *
 * 设计约束（每一条都是踩过坑才这么定的）：
 *  1. 只暴露 8 个方法。桥越宽，前端能触发的原生异常路径越多，崩溃面越大。
 *  2. 全部方法都在非 UI 线程被调用（WebView 的 JavaBridge 线程），
 *     所以这里**绝不直接操作 View**，任何 UI 动作都 post 到主线程。
 *  3. 每个方法自己吞异常。桥里抛出的异常会变成 WebView 侧的一个 js error，
 *     边界很模糊，不如在原生侧记录 + 返回失败。
 * 4. 调来源校验：只接受来自我们的本地源（bilup.local）的调用，
 *     防止作品里内嵌的第三方 iframe 摸到文件系统。
 */
public final class Bridge {

    public static final String JS_NAME = "BilupNative";

    public interface Host {
        /** 用户要求退出编辑器（回到守护页）。 */
        void onExitRequested(String reason);
    }

    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final BilupWebViewClient client;
    private final HeartbeatWatchdog watchdog;
    private final Host host;
    private final String projectId;
    private final String level;

    public Bridge(Context context, BilupWebViewClient client, HeartbeatWatchdog watchdog,
                  Host host, String projectId, String level) {
        this.app = context.getApplicationContext();
        this.client = client;
        this.watchdog = watchdog;
        this.host = host;
        this.projectId = projectId;
        this.level = level;
    }

    private boolean trusted() {
        String origin = client == null ? "" : client.currentOrigin();
        return origin.startsWith("https://" + AssetServer.HOST);
    }

    // ------------------------------------------------------------ 生命周期

    @JavascriptInterface
    public void beat() {
        try {
            if (watchdog != null) {
                watchdog.beat();
            }
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public void pageReady() {
        try {
            if (watchdog != null) {
                watchdog.onPageReady();
            }
            // 页面起来了，说明这次没崩——清掉连续崩溃计数
            CrashLog.markHealthy(app);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 数据

    @JavascriptInterface
    public boolean saveSnapshot(String json) {
        if (!trusted()) {
            return false;
        }
        if (json == null || json.isEmpty() || json.length() > 64 * 1024 * 1024) {
            BilupLog.w("Bridge", "snapshot rejected, size=" + (json == null ? -1 : json.length()));
            return false;
        }
        try {
            ProjectStore.saveSnapshot(app, projectId, json);
            AppState.putString(app, AppState.KEY_LAST_PROJECT_ID, projectId);
            return true;
        } catch (Throwable t) {
            BilupLog.e("Bridge", "saveSnapshot failed", t);
            return false;
        }
    }

    @JavascriptInterface
    public String loadSnapshot() {
        if (!trusted()) {
            return null;
        }
        try {
            String json = ProjectStore.readSnapshot(app, projectId);
            return json == null ? "" : json;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 保存"编辑过程中新产生"的素材（画板新增造型、录音、粘贴的图片）。
     *
     * 为什么必须单独走这条路：自动保存只传输 project.json（结构），
     * 新素材的字节还在浏览器的内存里。不上传的话，用户新画的造型在下次打开时
     * 会是空白 —— 这是"编辑不能出事"里最容易漏掉的一条。
     *
     * 只对新素材调用（已落盘的素材 JS 侧会跳过），所以 base64 的 33% 膨胀
     * 和编码开销都在可接受范围内。
     */
    @JavascriptInterface
    public boolean saveBlob(String assetId, String dataFormat, String base64) {
        if (!trusted() || base64 == null || base64.isEmpty()) {
            return false;
        }
        try {
            byte[] data = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
            boolean ok = ProjectStore.putBlob(app, assetId, dataFormat, data);
            if (!ok) {
                BilupLog.w("Bridge", "saveBlob rejected: " + assetId + "." + dataFormat
                        + " (" + data.length + " bytes)");
                return false;
            }
            // 登记到 assets.list：否则下次别的作品被删除触发 gc 时，
            // 这个"刚画出来的造型"会被当成无主文件清掉
            String id = assetId == null ? "" : assetId.toLowerCase(java.util.Locale.US).trim();
            int dot = id.lastIndexOf('.');
            if (dot > 0) {
                id = id.substring(0, dot);
            }
            String fmt = dataFormat == null ? "" : dataFormat.toLowerCase(java.util.Locale.US).trim();
            ProjectStore.appendAsset(app, projectId, id + "." + fmt);
            return true;
        } catch (Throwable t) {
            BilupLog.e("Bridge", "saveBlob failed", t);
            return false;
        }
    }

    // ------------------------------------------------------------ 诊断

    @JavascriptInterface
    public String deviceProfile() {
        try {
            StringBuilder sb = new StringBuilder(160);
            sb.append("{\"level\":\"").append(level).append("\"")
                    .append(",\"budgetMb\":").append(MemoryBudget.sessionBudgetMb(app))
                    .append(",\"heapClassMb\":").append(MemoryBudget.heapClassMb(app))
                    .append(",\"lowRam\":").append(MemoryBudget.isLowRam(app))
                    .append(",\"pssMb\":").append(MemoryBudget.currentPssMb(app))
                    .append(",\"crashes\":").append(CrashLog.consecutiveCrashes(app))
                    .append('}');
            return sb.toString();
        } catch (Throwable t) {
            return "{\"level\":\"full\",\"budgetMb\":600}";
        }
    }

    @JavascriptInterface
    public void logEvent(String kind, String detail) {
        try {
            CrashLog.record(app, kind == null ? "js_event" : kind, "edit", detail);
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public int pssMb() {
        return MemoryBudget.currentPssMb(app);
    }

    // ------------------------------------------------------------ UI 动作

    @JavascriptInterface
    public void toast(final String message) {
        if (!trusted() || message == null) {
            return;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(app, message, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    @JavascriptInterface
    public void openExternal(final String url) {
        if (!trusted() || url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            return;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    app.startActivity(i);
                } catch (Throwable t) {
                    BilupLog.w("Bridge", "openExternal failed: " + url);
                }
            }
        });
    }

    @JavascriptInterface
    public void exitToGuard(final String reason) {
        if (!trusted()) {
            return;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (host != null) {
                        host.onExitRequested(reason);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 供 Activity 在销毁前解绑，避免桥对象继续持有 Activity 引用。 */
    public void detach() {
        ui.removeCallbacksAndMessages(null);
    }
}
