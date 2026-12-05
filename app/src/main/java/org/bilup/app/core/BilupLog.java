package org.bilup.app.core;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 轻量文件日志。
 *
 * 为什么不用 Timber/Logcat：用户设备上没有 adb，"闪退"排查唯一能拿到的现场就是本地文件。
 * 每次上报或用户反馈时把这个文件带回来，比猜测有效得多。
 *
 * 约束：
 * · 单文件上限 512KB，超了轮转一份（只留一代，避免无限增长吃满用户存储）；
 * · 全部 synchronized + 单次 append 写入，崩在写日志中间最多丢一行；
 * · 崩溃处理器里也会调用它，所以这里绝不允许抛异常。
 */
public final class BilupLog {

    private static final String TAG = "Bilup";
    private static final long MAX_BYTES = 512 * 1024L;
    private static final Object LOCK = new Object();

    private static File logFile;
    private static volatile boolean ready;

    private BilupLog() {
    }

    public static void init(Context context) {
        synchronized (LOCK) {
            File dir = new File(context.getFilesDir(), "logs");
            if (!dir.exists() && !dir.mkdirs()) {
                return;
            }
            logFile = new File(dir, "app.log");
            ready = true;
        }
    }

    public static void i(String tag, String msg) {
        Log.i(TAG, tag + ": " + msg);
        write("I", tag, msg, null);
    }

    public static void w(String tag, String msg) {
        Log.w(TAG, tag + ": " + msg);
        write("W", tag, msg, null);
    }

    public static void e(String tag, String msg) {
        Log.e(TAG, tag + ": " + msg);
        write("E", tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        Log.e(TAG, tag + ": " + msg, t);
        write("E", tag, msg, t);
    }

    private static void write(String level, String tag, String msg, Throwable t) {
        if (!ready) {
            return;
        }
        String time = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        StringBuilder sb = new StringBuilder(160);
        sb.append(time).append(' ').append(level).append('/').append(tag).append(": ").append(msg);
        if (t != null) {
            sb.append(" | ").append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
            StackTraceElement[] st = t.getStackTrace();
            int n = Math.min(st.length, 8);
            for (int i = 0; i < n; i++) {
                sb.append("\n    at ").append(st[i].toString());
            }
        }
        sb.append('\n');

        synchronized (LOCK) {
            FileOutputStream out = null;
            try {
                if (logFile.length() > MAX_BYTES) {
                    File old = new File(logFile.getParentFile(), "app.log.1");
                    if (old.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    logFile.renameTo(old);
                }
                out = new FileOutputStream(logFile, true);
                out.write(sb.toString().getBytes("UTF-8"));
            } catch (IOException | RuntimeException ignored) {
                // 日志失败绝不影响主流程
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    /** 当前日志文件，供"反馈问题"时导出。可能为 null（未初始化）。 */
    public static File currentFile() {
        return logFile;
    }
}
