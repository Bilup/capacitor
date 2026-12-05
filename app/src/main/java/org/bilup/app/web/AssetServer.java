package org.bilup.app.web;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.bilup.app.core.BilupLog;
import org.bilup.app.storage.ProjectStore;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 本地资源服务。
 *
 * 为什么不用 file:// ：file:// 下 Worker、fetch、IndexedDB、CORS 的行为和 http(s) 不一致，
 * 而 scratch-gui 里这三样全都重度使用。用一个虚拟 https 源（bilup.local）把所有资源
 * 从 shouldInterceptRequest 里喂进去，Web 层就完全不知道自己不在服务器上。
 * 这是"不改前端代码就能跑起来"的前提。
 *
 * 三个资源区：
 *   /                    → APK 内的 assets/www（页面与脚本）
 *   /__blob/<md5>.<ext>  → 导入时解出来的素材（文件名与 sb3 的 md5ext 一致）
 *   /__project/<id>/...  → 作品结构 project.json
 */
public final class AssetServer {

    public static final String HOST = "bilup.local";
    public static final String BASE_URL = "https://" + HOST + "/";

    private static final String ASSET_ROOT = "www/";

    /** 注入到每个 HTML 文档 <head> 末尾的桥脚本标签。 */
    private static final String SHIM_TAG = "<script src=\"/bilup-bridge.js\"></script>";

    private final Context app;

    public AssetServer(Context context) {
        this.app = context.getApplicationContext();
    }

    /** 只处理自己的虚拟源；其它域名返回 null，交给 WebView 走真实网络。 */
    public WebResourceResponse handle(WebResourceRequest request) {
        Uri url = request.getUrl();
        if (url == null || !HOST.equalsIgnoreCase(url.getHost())) {
            return null;
        }
        String path = url.getPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        try {
            if (path.startsWith("/__blob/")) {
                return serveBlob(path.substring("/__blob/".length()), url.getQueryParameter("ext"));
            }
            if (path.startsWith("/__project/")) {
                return serveProject(path);
            }
            return serveAsset(path);
        } catch (Throwable t) {
            BilupLog.e("AssetServer", "handle " + path + " failed", t);
            return text(500, "Internal Error");
        }
    }

    // ------------------------------------------------------------ 页面资源

    private WebResourceResponse serveAsset(String path) throws IOException {
        String rel = path.startsWith("/") ? path.substring(1) : path;
        if (rel.contains("..") || rel.indexOf('\0') >= 0) {
            return text(400, "Bad Request");
        }
        if (rel.isEmpty()) {
            rel = "index.html";
        }
        // 目录请求（编辑器产物里的 /assets/ 之类）按 index.html 处理
        if (rel.endsWith("/")) {
            rel = rel + "index.html";
        }

        String mime = mimeOf(rel);
        boolean isHtml = "text/html".equals(mime);

        InputStream in = openAsset(ASSET_ROOT + rel);
        if (in == null && !hasExtension(rel)) {
            // 无扩展名路由：/editor → editor.html（scratch-gui 的 wildcard 路由依赖原始 URL，
            // 这里只在资源层改写，地址栏保持不变，前端仍能按 pathname 判断页面类型）
            in = openAsset(ASSET_ROOT + rel + ".html");
            if (in != null) {
                mime = "text/html";
                isHtml = true;
            }
        }
        if (in == null && !hasExtension(rel)) {
            // SPA 回退
            in = openAsset(ASSET_ROOT + "index.html");
            if (in != null) {
                mime = "text/html";
                isHtml = true;
            }
        }
        if (in == null) {
            return notFound(rel);
        }
        if (isHtml) {
            return htmlWithShim(in, cacheControl(rel, true));
        }
        return response(mime, in, cacheControl(rel, false));
    }

    /**
     * 给每个 HTML 文档注入桥脚本。
     *
     * 为什么在服务层注入，而不是改 scratch-gui 的构建产物：
     *   构建产物是外部仓库生成的，一旦我们在里面塞东西，就等于给上游加了一个
     *   必须同步维护的分支。放在这里注入，scratch-gui 可以完全按原样构建，
     *   换版本也不用改一行。
     *
     * 注入点选在 </head> 之前：此时 body 还没开始解析，桥一定先于任何业务脚本就绪。
     */
    private WebResourceResponse htmlWithShim(InputStream in, String cacheControl) throws IOException {
        byte[] data = readAll(in, 4 * 1024 * 1024);
        String html = new String(data, "UTF-8");
        int idx = indexOfIgnoreCase(html, "</head>");
        if (idx >= 0) {
            html = html.substring(0, idx) + SHIM_TAG + html.substring(idx);
        } else {
            html = SHIM_TAG + html;
        }
        byte[] out = html.getBytes("UTF-8");
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", cacheControl);
        headers.put("Content-Length", Integer.toString(out.length));
        WebResourceResponse r = new WebResourceResponse("text/html", "utf-8",
                new ByteArrayInputStream(out));
        r.setResponseHeaders(headers);
        return r;
    }

    private static int indexOfIgnoreCase(String haystack, String needle) {
        int max = haystack.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(16 * 1024);
        byte[] buf = new byte[16 * 1024];
        int n;
        int total = 0;
        try {
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) {
                    throw new IOException("HTML 文档超过 " + max + " 字节");
                }
                bos.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        return bos.toByteArray();
    }

    private InputStream openAsset(String path) {
        try {
            return app.getAssets().open(path);
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ 素材与作品

    /**
     * 素材请求。
     *
     * 主形式是 `/__blob/<md5>.<ext>` —— 与 sb3 里的 md5ext 完全一致，
     * 所以 scratch-vm 走标准 web store（assetHost）就能直接取到，不需要任何
     * 自定义 storage helper。`?ext=` 只是兼容旧写法的兜底。
     */
    private WebResourceResponse serveBlob(String rest, String extParam) throws IOException {
        String name = rest;
        if (name.indexOf('.') < 0 && extParam != null && !extParam.isEmpty()) {
            name = name + "." + extParam.toLowerCase(Locale.US);
        }
        File f = ProjectStore.blobOrNull(app, name);
        if (f == null) {
            // 少数第三方工具导出的 sb3 会写成大写扩展名（ABC.PNG），
            // 而落盘时统一转了小写。这里补一次小写重试，免得因此判定整包加载失败。
            String lower = name.toLowerCase(Locale.US);
            if (!lower.equals(name)) {
                f = ProjectStore.blobOrNull(app, lower);
            }
        }
        if (f == null) {
            return text(404, "Blob Not Found");
        }
        // 文件名就是内容哈希 ⇒ 内容变了名字必变 ⇒ 可以永久缓存
        return response(mimeOf(name), new FileInputStream(f),
                "public, max-age=31536000, immutable");
    }

    private WebResourceResponse serveProject(String path) throws IOException {
        // /__project/<id>/project.json
        String rest = path.substring("/__project/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return text(400, "Bad Request");
        }
        String id = rest.substring(0, slash);
        String what = rest.substring(slash + 1);
        if (id.contains("..") || id.contains("/")) {
            return text(400, "Bad Request");
        }
        if ("project.json".equals(what)) {
            File f = ProjectStore.snapshotFile(app, id);
            if (!f.exists()) {
                return text(404, "Project Not Found");
            }
            return response("application/json", new FileInputStream(f), "no-cache");
        }
        if ("meta".equals(what)) {
            File f = new File(ProjectStore.projectDir(app, id), "meta.properties");
            if (!f.exists()) {
                return text(404, "Project Not Found");
            }
            return response("text/plain", new FileInputStream(f), "no-cache");
        }
        return text(404, "Not Found");
    }

    // ------------------------------------------------------------ 工具

    private WebResourceResponse response(String mime, InputStream in, String cacheControl) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", cacheControl);
        // WebView 对本地源的 CORS 判定比较严格，显式放开同源子资源
        headers.put("Access-Control-Allow-Origin", "*");
        boolean text = mime.startsWith("text/") || mime.contains("json")
                || mime.contains("javascript") || mime.contains("xml") || mime.contains("svg");
        WebResourceResponse r = new WebResourceResponse(mime, text ? "utf-8" : null, in);
        r.setResponseHeaders(headers);
        return r;
    }

    private WebResourceResponse text(int status, String body) {
        WebResourceResponse r = new WebResourceResponse("text/plain", "utf-8",
                new ByteArrayInputStream(body.getBytes()));
        r.setStatusCodeAndReasonPhrase(status, body);
        return r;
    }

    private WebResourceResponse notFound(String rel) {
        String html = "<!doctype html><meta charset=utf-8>"
                + "<body style=\"font:14px -apple-system,sans-serif;padding:24px;color:#888\">"
                + "<p>资源不存在：<code>" + escape(rel) + "</code></p>"
                + "<p>如果这是应用首页，说明 APK 里的 Web 构建产物缺失（assets/www 为空）。</p>";
        return new WebResourceResponse("text/html", "utf-8",
                new ByteArrayInputStream(html.getBytes()));
    }

    /**
     * 缓存策略。
     *
     * 带 contenthash 的构建产物可以永久缓存；没有哈希的文件只给 1 小时，
     * 否则应用升级后用户可能长时间看到旧脚本 —— 这类问题排查起来极其痛苦。
     */
    private String cacheControl(String rel, boolean isHtml) {
        if (isHtml) {
            return "no-cache";
        }
        String name = rel;
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.matches(".*[.-][0-9a-f]{8,}\\.[a-z0-9]+$")) {
            return "public, max-age=31536000, immutable";
        }
        return "public, max-age=3600";
    }

    private static boolean hasExtension(String rel) {
        int slash = rel.lastIndexOf('/');
        int dot = rel.lastIndexOf('.');
        return dot > slash;
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String mimeOf(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".html") || n.endsWith(".htm")) {
            return "text/html";
        }
        if (n.endsWith(".js") || n.endsWith(".mjs")) {
            return "text/javascript";
        }
        if (n.endsWith(".css")) {
            return "text/css";
        }
        if (n.endsWith(".json")) {
            return "application/json";
        }
        if (n.endsWith(".map")) {
            return "application/json";
        }
        if (n.endsWith(".svg")) {
            return "image/svg+xml";
        }
        if (n.endsWith(".png")) {
            return "image/png";
        }
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (n.endsWith(".gif")) {
            return "image/gif";
        }
        if (n.endsWith(".webp")) {
            return "image/webp";
        }
        if (n.endsWith(".ico")) {
            return "image/x-icon";
        }
        if (n.endsWith(".woff2")) {
            return "font/woff2";
        }
        if (n.endsWith(".woff")) {
            return "font/woff";
        }
        if (n.endsWith(".ttf")) {
            return "font/ttf";
        }
        if (n.endsWith(".wasm")) {
            return "application/wasm";
        }
        if (n.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (n.endsWith(".wav")) {
            return "audio/wav";
        }
        if (n.endsWith(".ogg") || n.endsWith(".oga")) {
            return "audio/ogg";
        }
        if (n.endsWith(".m4a")) {
            return "audio/mp4";
        }
        if (n.endsWith(".txt")) {
            return "text/plain";
        }
        return "application/octet-stream";
    }

    /** 供上层拼页面 URL。 */
    public static String pageUrl(String page, String query) {
        StringBuilder sb = new StringBuilder(BASE_URL);
        if (page != null && !page.isEmpty()) {
            sb.append(page);
        }
        if (query != null && !query.isEmpty()) {
            sb.append('?').append(query);
        }
        return sb.toString();
    }
}
