package org.bilup.app.storage;

import android.content.Context;
import android.net.Uri;

import org.bilup.app.core.BilupLog;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 作品存储。
 *
 * 目录布局：
 *   files/projects/<id>/project.json     作品结构（不含素材字节）
 *   files/projects/<id>/meta.properties  标题、时间、素材数、预估峰值
 *   files/projects/<id>/assets.list      该作品引用到的素材文件名（GC 用）
 *   files/blobs/<md5>.<ext>              素材
 *
 * 为什么素材文件名就是 sb3 里的 md5ext：
 *   project.json 里每个造型/声音记的是 `md5ext`（如 "a1b2....png"），
 *   scratch-vm 会用 storage.load(type, md5, ext) 去取，最终拼成
 *   `/__blob/<md5>.<ext>`。文件名与这个约定对齐之后，AssetServer 不需要映射表，
 *   vm 也不需要自定义 storage helper —— 少一层，就少一处会出错的地方。
 *
 *   代价：放弃"按内容去重/校验"。同一个素材在 sb3 里本来就只有一个 md5，收益不大；
 *   换来的是"路径不会错"，更值。
 */
public final class ProjectStore {

    public interface Progress {
        void onStage(String stage, int done, int total);
    }

    public static final class Project {
        public String id;
        public String title;
        public long updatedAt;
        public int assetCount;
        public long estPeakBytes;

        public long estPeakMb() {
            return estPeakBytes / 1024 / 1024;
        }
    }

    /**
     * 合法素材名：`<stem>.<ext>`。
     *
     * stem 里刻意不允许出现 '.'，这样 ".." 就不可能被拼出来（路径穿越防线）；
     * 同时对 sb3 的常规形式（32 位 md5 + 扩展名）完全放行。
     * 不合规的名字不会写盘，改为落成 sha256 命名的文件。
     */
    private static final Pattern ASSET_NAME = Pattern.compile("^[a-z0-9_-]{1,40}\\.[a-z0-9]{1,8}$");
    private static final Pattern MD5_ONLY = Pattern.compile("^[0-9a-f]{32}$");
    private static final Pattern FORMAT = Pattern.compile("^[a-z0-9]{1,8}$");

    private ProjectStore() {
    }

    // ---------------------------------------------------------------- 路径

    public static File projectsRoot(Context c) {
        File d = new File(c.getFilesDir(), "projects");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    public static File blobsRoot(Context c) {
        File d = new File(c.getFilesDir(), "blobs");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    public static File projectDir(Context c, String id) {
        return new File(projectsRoot(c), id);
    }

    public static File snapshotFile(Context c, String id) {
        return new File(projectDir(c, id), "project.json");
    }

    /** 素材文件。name 必须是 `<md5>.<ext>`，非法返回 null（防路径穿越）。 */
    public static File blobFile(Context c, String name) {
        if (name == null) {
            return null;
        }
        if (!ASSET_NAME.matcher(name).matches()) {
            return null;
        }
        return new File(blobsRoot(c), name);
    }

    public static boolean isSafeAssetName(String name) {
        return name != null && name.length() <= 48 && ASSET_NAME.matcher(name).matches();
    }

    // ---------------------------------------------------------------- 导入

    /**
     * 从外部 URI 导入 sb3。
     *
     * 内存特性：全程流式。一个 300MB 的作品，峰值内存只有几百 KB（缓冲区），
     * 而不是把整个文件读进 byte[]。这是"打开大作品不闪退"的第一道闸门。
     *
     * 必须在后台线程调用。
     */
    public static Project importSb3(Context c, Uri uri, String displayName, Progress progress)
            throws IOException {

        File tmp = new File(c.getCacheDir(), "import-" + System.currentTimeMillis() + ".sb3");
        try {
            // 1) 流式落到缓存（SAF 的 URI 不支持随机访问，而预检需要 ZipFile）
            InputStream in = null;
            try {
                in = c.getContentResolver().openInputStream(uri);
                if (in == null) {
                    throw new IOException("无法读取该文件");
                }
                copy(in, new FileOutputStream(tmp));
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            // 2) 预检：只读中央目录 + 每个 PNG 的 24 字节头，几毫秒
            Sb3Preflight.Result pre = Sb3Preflight.inspect(tmp);
            if (pre.totalUncompressed > 1536L * 1024 * 1024) {
                throw new IOException("作品解压后超过 1.5GB，超出单次导入上限");
            }

            // 3) 建目录
            String id = "p" + System.currentTimeMillis()
                    + Integer.toHexString(new java.util.Random().nextInt(0xFFFF));
            File dir = projectDir(c, id);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建作品目录");
            }

            // 4) 逐条解压
            Set<String> assets = new HashSet<>();
            unpack(c, tmp, dir, assets, progress, pre.entryCount);

            // 5) 写 meta / assets.list（原子写）
            writeAssetsList(dir, assets);
            Project p = new Project();
            p.id = id;
            p.title = cleanTitle(displayName);
            p.updatedAt = System.currentTimeMillis();
            p.assetCount = assets.size();
            p.estPeakBytes = pre.estPeakBytes();
            writeMeta(dir, p);

            BilupLog.i("ProjectStore", "imported " + id + " :: " + pre.summary());
            return p;
        } finally {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void unpack(Context c, File sb3, File projectDir,
                               Set<String> outAssets, Progress progress, int total)
            throws IOException {

        ZipFile zip = new ZipFile(sb3);
        try {
            Enumeration<? extends ZipEntry> en = zip.entries();
            int done = 0;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName();
                if (name.startsWith("__MACOSX") || name.endsWith(".DS_Store")) {
                    continue;
                }
                done++;
                if (progress != null && (done % 8 == 0 || done == total)) {
                    progress.onStage("unpack", done, total);
                }

                if ("project.json".equals(name)) {
                    InputStream in = zip.getInputStream(e);
                    try {
                        AtomicFiles.writeBytes(new File(projectDir, "project.json"),
                                readAll(in, 64 * 1024 * 1024));
                    } finally {
                        in.close();
                    }
                    continue;
                }

                String stored = extractAsset(c, zip, e);
                if (stored != null) {
                    outAssets.add(stored);
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 解压单个 entry 到 blobs，返回落盘的文件名。
     *
     * 优先用 sb3 里的原始名字（md5.ext）—— 这样 project.json 里的 md5ext
     * 可以直接当 URL 用。名字不合规时才退回"算 sha256 自己命名"，
     * 保证任何畸形 sb3 都不会写到非法路径上。
     */
    private static String extractAsset(Context c, ZipFile zip, ZipEntry e) throws IOException {
        String base = basename(e.getName()).toLowerCase(Locale.US);
        boolean canonical = isSafeAssetName(base);
        String target = base;

        File tmp = new File(blobsRoot(c), ".tmp-" + System.nanoTime());
        MessageDigest md = canonical ? null : sha256();
        InputStream in = new BufferedInputStream(zip.getInputStream(e), 64 * 1024);
        OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 64 * 1024);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (md != null) {
                    md.update(buf, 0, n);
                }
            }
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }

        if (!canonical) {
            String ext = extensionOf(base);
            target = hex(md.digest()) + (ext.isEmpty() ? "" : "." + ext);
        }

        File dest = new File(blobsRoot(c), target);
        if (dest.exists()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        } else if (!tmp.renameTo(dest)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("blob rename failed: " + target);
        }
        return target;
    }

    /**
     * 写入"编辑过程中新产生"的素材（画板新增造型、录音等）。
     *
     * 为什么需要它：自动保存只序列化 project.json（结构），素材字节还在浏览器里。
     * 不上传的话，用户新画的造型下次打开会变成空白 ——
     * 这是"编辑不能出事"里最容易被忽略的一条。
     */
    public static boolean putBlob(Context c, String assetId, String dataFormat, byte[] data) {
        if (data == null || data.length == 0) {
            return false;
        }
        String fmt = dataFormat == null ? "" : dataFormat.toLowerCase(Locale.US).trim();
        String name = toAssetName(assetId, fmt);
        if (name == null) {
            BilupLog.w("ProjectStore", "reject blob id=" + assetId + " fmt=" + fmt);
            return false;
        }
        try {
            AtomicFiles.writeBytes(new File(blobsRoot(c), name), data);
            return true;
        } catch (IOException e) {
            BilupLog.e("ProjectStore", "putBlob failed " + name, e);
            return false;
        }
    }

    private static String toAssetName(String assetId, String fmt) {
        if (!FORMAT.matcher(fmt).matches()) {
            return null;
        }
        String id = assetId == null ? "" : assetId.toLowerCase(Locale.US).trim();
        int dot = id.lastIndexOf('.');
        if (dot > 0) {
            id = id.substring(0, dot);
        }
        return MD5_ONLY.matcher(id).matches() ? (id + "." + fmt) : null;
    }

    /**
     * 把新素材登记进该作品的 assets.list。
     *
     * 不登记的话，下次删除任意作品触发 gc 时，这些"刚画出来的造型"会被当成
     * 无主文件清掉 —— 表现是用户过几天发现造型丢了，而且极难归因。
     *
     * @return 是否新增（已存在返回 false）
     */
    public static boolean appendAsset(Context c, String projectId, String name) {
        if (projectId == null || name == null || !isSafeAssetName(name)) {
            return false;
        }
        File list = new File(projectDir(c, projectId), "assets.list");
        try {
            String text = AtomicFiles.readText(list);
            StringBuilder sb = new StringBuilder(text == null ? "" : text);
            if (text != null && text.contains(name + "\n")) {
                return false;
            }
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
                sb.append('\n');
            }
            sb.append(name).append('\n');
            AtomicFiles.writeText(list, sb.toString());
            return true;
        } catch (IOException e) {
            BilupLog.w("ProjectStore", "appendAsset failed: " + name);
            return false;
        }
    }

    // ---------------------------------------------------------------- 读取

    public static List<Project> list(Context c) {
        List<Project> result = new ArrayList<>();
        File[] dirs = projectsRoot(c).listFiles();
        if (dirs == null) {
            return result;
        }
        for (File d : dirs) {
            if (!d.isDirectory()) {
                continue;
            }
            Project p = readMeta(d);
            if (p != null) {
                result.add(p);
            }
        }
        Collections.sort(result, new Comparator<Project>() {
            @Override
            public int compare(Project a, Project b) {
                return Long.compare(b.updatedAt, a.updatedAt);
            }
        });
        return result;
    }

    public static Project find(Context c, String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        return readMeta(projectDir(c, id));
    }

    public static String readSnapshot(Context c, String id) {
        try {
            return AtomicFiles.readText(snapshotFile(c, id));
        } catch (IOException e) {
            BilupLog.w("ProjectStore", "read snapshot failed: " + e);
            return null;
        }
    }

    public static void saveSnapshot(Context c, String id, String json) throws IOException {
        AtomicFiles.writeText(snapshotFile(c, id), json);
        Project p = readMeta(projectDir(c, id));
        if (p != null) {
            p.updatedAt = System.currentTimeMillis();
            writeMeta(projectDir(c, id), p);
        }
    }

    public static boolean delete(Context c, String id) {
        File dir = projectDir(c, id);
        if (dir.exists()) {
            AtomicFiles.deleteRecursive(dir);
        }
        gc(c);
        return !dir.exists();
    }

    /**
     * 清理没有任何作品引用的素材。
     *
     * 注意：新上传的素材（putBlob）要等下次 saveSnapshot 时才会进入 assets.list，
     * 所以**绝不能在自动保存过程中调用 gc** —— 那会把刚上传的素材删掉。
     * 只在"删除作品"之后调用，此时没有并发写入。
     */
    public static int gc(Context c) {
        Set<String> referenced = new HashSet<>();
        File[] dirs = projectsRoot(c).listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) {
                    continue;
                }
                try {
                    String text = AtomicFiles.readText(new File(d, "assets.list"));
                    if (text == null) {
                        continue;
                    }
                    for (String line : text.split("\n")) {
                        String t = line.trim();
                        if (!t.isEmpty()) {
                            referenced.add(t);
                        }
                    }
                } catch (IOException ignored) {
                }
            }
        }
        int removed = 0;
        File[] blobs = blobsRoot(c).listFiles();
        if (blobs != null) {
            for (File b : blobs) {
                if (!b.isFile()) {
                    continue;
                }
                String n = b.getName();
                if (n.startsWith(".tmp-")) {
                    //noinspection ResultOfMethodCallIgnored
                    b.delete();
                    continue;
                }
                if (!referenced.contains(n) && b.delete()) {
                    removed++;
                }
            }
        }
        if (removed > 0) {
            BilupLog.i("ProjectStore", "gc removed " + removed + " blobs");
        }
        return removed;
    }

    // ---------------------------------------------------------------- meta

    private static void writeMeta(File dir, Project p) {
        Properties props = new Properties();
        props.setProperty("id", p.id);
        props.setProperty("title", p.title == null ? "" : p.title);
        props.setProperty("updatedAt", Long.toString(p.updatedAt));
        props.setProperty("assetCount", Integer.toString(p.assetCount));
        props.setProperty("estPeakBytes", Long.toString(p.estPeakBytes));
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            props.store(sw, "bilup project meta");
            AtomicFiles.writeText(new File(dir, "meta.properties"), sw.toString());
        } catch (IOException | RuntimeException e) {
            BilupLog.w("ProjectStore", "write meta failed: " + e);
        }
    }

    private static Project readMeta(File dir) {
        File f = new File(dir, "meta.properties");
        if (!f.exists()) {
            return null;
        }
        try {
            String text = AtomicFiles.readText(f);
            if (text == null) {
                return null;
            }
            Properties props = new Properties();
            props.load(new java.io.StringReader(text));
            Project p = new Project();
            p.id = props.getProperty("id", dir.getName());
            p.title = props.getProperty("title", "");
            p.updatedAt = parseLong(props.getProperty("updatedAt"), 0L);
            p.assetCount = (int) parseLong(props.getProperty("assetCount"), 0L);
            p.estPeakBytes = parseLong(props.getProperty("estPeakBytes"), 0L);
            return p;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void writeAssetsList(File dir, Set<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            sb.append(n).append('\n');
        }
        try {
            AtomicFiles.writeText(new File(dir, "assets.list"), sb.toString());
        } catch (IOException e) {
            BilupLog.w("ProjectStore", "write assets.list failed: " + e);
        }
    }

    // ---------------------------------------------------------------- 工具

    private static String basename(String path) {
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        return FORMAT.matcher(ext).matches() ? ext : "";
    }

    private static String cleanTitle(String displayName) {
        if (displayName == null || displayName.trim().isEmpty()) {
            return "未命名作品";
        }
        String t = displayName.trim();
        if (t.toLowerCase(Locale.US).endsWith(".sb3")) {
            t = t.substring(0, t.length() - 4);
        }
        return t.length() > 80 ? t.substring(0, 80) : t;
    }

    private static long parseLong(String s, long def) {
        if (s == null) {
            return def;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) {
                throw new IOException("project.json 超过 " + (max / 1024 / 1024) + "MB，疑似损坏");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        try {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 给 AssetServer 用：按文件名定位素材。 */
    public static File blobOrNull(Context c, String name) {
        File f = blobFile(c, name);
        return (f != null && f.exists()) ? f : null;
    }

    public static boolean exists(Context c, String id) {
        return id != null && snapshotFile(c, id).exists();
    }
}
