package org.bilup.app.web;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.bilup.app.core.BilupLog;

/**
 * WebViewClient：路由 + 渲染进程生死接管。
 *
 * 这个类上最重要的一行是 {@link #onRenderProcessGone} 的 `return true`。
 * 默认返回 false 时，Android 的行为是「把宿主 App 一起杀掉」——
 * 用户看到的就是"闪退"。返回 true 表示"我接管了"，于是应用还活着，
 * 我们可以回到守护页给用户一个体面的提示。
 *
 * 换句话说：大作品把渲染进程撑爆是硬件事实，改不了；
 * 但"整个应用消失"是我们自己的选择，可以改。
 */
public class BilupWebViewClient extends WebViewClient {

    public interface Listener {
        /** 渲染进程死亡。didCrash=true 是真的崩了，false 是被系统回收。 */
        void onRendererGone(boolean didCrash);

        void onPageReady();

        void onLoadError(String description);
    }

    private final Context app;
    private final AssetServer assets;
    private final Listener listener;

    /** 当前页面的源，供 JS 桥判断调用方合法性（跨线程读，保持 volatile）。 */
    private volatile String currentOrigin = "";

    public BilupWebViewClient(Context context, AssetServer assets, Listener listener) {
        this.app = context.getApplicationContext();
        this.assets = assets;
        this.listener = listener;
    }

    public String currentOrigin() {
        return currentOrigin;
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        WebResourceResponse local = assets.handle(request);
        if (local != null) {
            return local;
        }
        return super.shouldInterceptRequest(view, request);
    }

    @Override
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        Uri url = request.getUrl();
        if (url == null) {
            return false;
        }
        if (AssetServer.HOST.equalsIgnoreCase(url.getHost())) {
            // 站内跳转（含 wildcard 路由）交给 WebView 自己处理
            return false;
        }
        // 外链一律丢给系统浏览器：不要在我们的 WebView 里加载任意网页。
        // 这既是安全边界，也是稳定性边界——外部页面的内存与崩溃不受我们控制。
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, url);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(i);
        } catch (Throwable t) {
            BilupLog.w("WebViewClient", "无法打开外部链接: " + url);
        }
        return true;
    }

    @Override
    public void onPageStarted(WebView view, String url, Bitmap favicon) {
        super.onPageStarted(view, url, favicon);
        currentOrigin = originOf(url);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        super.onPageFinished(view, url);
        currentOrigin = originOf(url);
        if (listener != null) {
            listener.onPageReady();
        }
    }

    @Override
    public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        super.onReceivedError(view, request, error);
        if (request.isForMainFrame()) {
            String desc = error == null ? "unknown" : (error.getErrorCode() + " " + error.getDescription());
            BilupLog.e("WebViewClient", "main frame error: " + desc);
            if (listener != null) {
                listener.onLoadError(desc);
            }
        }
    }

    @Override
    public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
        boolean didCrash = detail != null && detail.didCrash();
        BilupLog.e("WebViewClient", "renderer gone, didCrash=" + didCrash);
        if (listener != null) {
            try {
                listener.onRendererGone(didCrash);
            } catch (Throwable t) {
                BilupLog.e("WebViewClient", "listener failed", t);
            }
        }
        // ★ 必须 true。false = 让系统连宿主一起杀掉 = 用户眼里的"闪退"。
        return true;
    }

    private static String originOf(String url) {
        if (url == null) {
            return "";
        }
        Uri u = Uri.parse(url);
        String scheme = u.getScheme();
        String host = u.getHost();
        if (scheme == null || host == null) {
            return "";
        }
        return scheme + "://" + host;
    }
}
