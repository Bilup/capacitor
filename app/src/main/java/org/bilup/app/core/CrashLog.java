package org.bilup.app.core;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 结构化崩溃事件日志 + 连续崩溃计数。
 *
 * 为什么单独一份而不是塞进 BilupLog：
 * 崩溃事件要能被"机器"读（决定用不用安全模式），而普通日志只给人看。
 * 这里用「单行 JSON」追加，坏行直接跳过，解析不需要任何第三方库。
 *
 * 为什么不用 SharedPreferences 存计数：
 * 本应用是双进程（:main / :editor），SharedPreferences 的进程内缓存会让两个进程读到
 * 不同的值——这是 Android 上非常经典的坑。改用「文件 + 原子写」，两个进程每次都读盘，
 * 一致性靠 rename 的原子性保证。
 */
public final class CrashLog {

    private static final String DIR = "crash";
    private static final String EVENTS = "events.jsonl";
    private static final String COUNTER = "consecutive.json";
    private static final long MAX_EVENTS_BYTES = 256 * 1024L;

    /** 崩溃种类 */
    public static final String KIND_RENDERER_CRASH = "renderer_crash";
    public static final String KIND_RENDERER_KILLED = "renderer_killed";
    public static final String KIND_JAVA_CRASH = "java_crash";
    public static final String KIND_HEARTBEAT_STALL = "heartbeat_stall";
    public static final String KIND_IMPORT_FAILED = "import_failed";
    public static final String KIND_OOM_ADVISORY = "oom_advisory";

    private CrashLog() {
    }

    private static File dir(Context context) {
        File d = new File(context.getFilesDir(), DIR);
        if (!d.exists() && !d.mkdirs()) {
            BilupLog.w("CrashLog", "cannot create " + d);
        }
        return d;
    }

    /**
     * 记录一次事件并累加连续崩溃计数。
     *
     * @param kind  事件种类（上面的常量）
     * @param stage load / run / edit —— 这三段的根因完全不同，必须区分
     * @param extra 附加信息（可以放 PSS、作品 id、WebView 版本）
     */
    public static void record(Context context, String kind, String stage, String extra) {
        try {
            long now = System.currentTimeMillis();
            File f = new File(dir(context), EVENTS);
            if (f.length() > MAX_EVENTS_BYTES) {
                File old = new File(dir(context), "events.old.jsonl");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                f.renameTo(old);
            }
            String line = "{\"t\":" + now
                    + ",\"kind\":\"" + esc(kind) + "\""
                    + ",\"stage\":\"" + esc(stage) + "\""
                    + ",\"proc\":\"" + esc(currentProcessName()) + "\""
                    + ",\"extra\":\"" + esc(extra) + "\"}\n";
            FileOutputStream out = new FileOutputStream(f, true);
            try {
                out.write(line.getBytes("UTF-8"));
            } finally {
                out.close();
            }
            // 只有"真的死过"的事件才累加连续崩溃计数；导入失败这类不算
            boolean fatal = KIND_RENDERER_CRASH.equals(kind)
                    || KIND_RENDERER_KILLED.equals(kind)
                    || KIND_JAVA_CRASH.equals(kind);
            if (fatal) {
                int n = AppState.getInt(context, AppState.KEY_CONSECUTIVE_CRASHES, 0) + 1;
                AppState.putInt(context, AppState.KEY_CONSECUTIVE_CRASHES, n);
                AppState.putLong(context, AppState.KEY_LAST_CRASH_AT, now);
                AppState.putString(context, AppState.KEY_LAST_CRASH_KIND, kind);
                AppState.putString(context, AppState.KEY_LAST_CRASH_STAGE, stage);
            }
        } catch (Throwable t) {
            BilupLog.e("CrashLog", "record failed", t);
        }
    }

    /** 最近一次崩溃距今多久（毫秒）。没崩过返回 Long.MAX_VALUE。 */
    public static long sinceLastCrash(Context context) {
        long at = AppState.getLong(context, AppState.KEY_LAST_CRASH_AT, 0L);
        return at == 0L ? Long.MAX_VALUE : System.currentTimeMillis() - at;
    }

    /**
     * 连续崩溃次数（带衰减）。
     *
     * 衰减是必须的：否则用户打开过一次大作品之后，之后每次启动都会进安全模式，
     * 变成一个永远好不了的"残疾状态"。24 小时无崩溃即清零。
     */
    public static int consecutiveCrashes(Context context) {
        if (sinceLastCrash(context) > 24L * 60 * 60 * 1000) {
            return 0;
        }
        return AppState.getInt(context, AppState.KEY_CONSECUTIVE_CRASHES, 0);
    }

    /** 成功进入编辑器并稳定运行一段时间后调用，用于清零计数。 */
    public static void markHealthy(Context context) {
        AppState.putInt(context, AppState.KEY_CONSECUTIVE_CRASHES, 0);
        AppState.remove(context, AppState.KEY_LAST_CRASH_KIND);
    }

    /** 把事件日志读成人类可读的摘要，用于"反馈问题"页。 */
    public static String dump(Context context, int maxLines) {
        File f = new File(dir(context), EVENTS);
        if (!f.exists()) {
            return "(no crash events)";
        }
        StringBuilder sb = new StringBuilder();
        try {
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                long len = raf.length();
                long from = Math.max(0, len - 64 * 1024);
                raf.seek(from);
                byte[] buf = new byte[(int) (len - from)];
                raf.readFully(buf);
                String[] lines = new String(buf, "UTF-8").split("\n");
                int start = Math.max(0, lines.length - maxLines);
                for (int i = start; i < lines.length; i++) {
                    if (!lines[i].isEmpty()) {
                        sb.append(lines[i]).append('\n');
                    }
                }
            } finally {
                raf.close();
            }
        } catch (IOException | RuntimeException e) {
            return "(read failed: " + e + ")";
        }
        return sb.toString();
    }

    public static String timestamp(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    b.append("\\\"");
                    break;
                case '\\':
                    b.append("\\\\");
                    break;
                case '\n':
                    b.append("\\n");
                    break;
                case '\r':
                    b.append("\\r");
                    break;
                default:
                    if (c < 0x20) {
                        b.append(' ');
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.toString();
    }

    private static String currentProcessName() {
        String n = BilupProcess.name();
        return n == null ? "?" : n;
    }
}
