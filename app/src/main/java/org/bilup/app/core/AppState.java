package org.bilup.app.core;

import android.content.Context;

import org.bilup.app.storage.AtomicFiles;

import java.io.File;
import java.io.IOException;
import java.util.Properties;

/**
 * 跨进程的键值状态。
 *
 * 为什么不用 SharedPreferences：它在每个进程里有一份独立的内存缓存。
 * 本应用是双进程（:main / :editor），守护进程写的"上次崩溃了"编辑器进程读不到，
 * 这类 bug 表现为"安全模式永远不生效"，且极难定位。
 *
 * 这里每次读都读盘、每次写都原子替换，一致性靠文件系统保证。
 * 单次读写都是几百字节，开销可以忽略。
 *
 * 并发说明：两个进程同时写仍有理论上的丢失窗口（读-改-写不是原子的）。
 * 因此约定：只有"事件型"数据写这里（崩溃计数、上次作品、开关），
 * 真正的作品数据一律走 ProjectStore（各自独立的原子文件，互不覆盖）。
 */
public final class AppState {

    public static final String KEY_LAST_PROJECT_ID = "last.project.id";
    public static final String KEY_LAST_PROJECT_TITLE = "last.project.title";
    public static final String KEY_LAST_SAVE_SEQ = "last.save.seq";
    public static final String KEY_CONSECUTIVE_CRASHES = "crash.consecutive";
    public static final String KEY_LAST_CRASH_AT = "crash.last.at";
    public static final String KEY_LAST_CRASH_KIND = "crash.last.kind";
    public static final String KEY_LAST_CRASH_STAGE = "crash.last.stage";
    public static final String KEY_LITE_MODE = "ui.lite";
    public static final String KEY_IMPORT_IN_PROGRESS = "import.in.progress";

    private static final Object LOCK = new Object();
    private static File stateFile;

    private AppState() {
    }

    public static void init(Context context) {
        synchronized (LOCK) {
            File dir = new File(context.getFilesDir(), "state");
            if (!dir.exists() && !dir.mkdirs()) {
                BilupLog.w("AppState", "cannot create state dir");
            }
            stateFile = new File(dir, "app-state.properties");
        }
    }

    private static Properties load() {
        Properties p = new Properties();
        File f = stateFile;
        if (f == null || !f.exists()) {
            return p;
        }
        try {
            String text = AtomicFiles.readText(f);
            if (text != null) {
                p.load(new java.io.StringReader(text));
            }
        } catch (IOException | RuntimeException e) {
            // 状态文件坏了不能影响启动：当作空状态继续，下次写会自愈
            BilupLog.w("AppState", "load failed: " + e);
        }
        return p;
    }

    private static void store(Properties p) {
        File f = stateFile;
        if (f == null) {
            return;
        }
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            p.store(sw, null);
            AtomicFiles.writeText(f, sw.toString());
        } catch (IOException | RuntimeException e) {
            BilupLog.w("AppState", "store failed: " + e);
        }
    }

    public static String getString(Context context, String key, String def) {
        synchronized (LOCK) {
            String v = load().getProperty(key);
            return v == null ? def : v;
        }
    }

    public static void putString(Context context, String key, String value) {
        synchronized (LOCK) {
            Properties p = load();
            if (value == null) {
                p.remove(key);
            } else {
                p.setProperty(key, value);
            }
            store(p);
        }
    }

    public static int getInt(Context context, String key, int def) {
        String v = getString(context, key, null);
        if (v == null) {
            return def;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static void putInt(Context context, String key, int value) {
        putString(context, key, Integer.toString(value));
    }

    public static long getLong(Context context, String key, long def) {
        String v = getString(context, key, null);
        if (v == null) {
            return def;
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static void putLong(Context context, String key, long value) {
        putString(context, key, Long.toString(value));
    }

    public static boolean getBool(Context context, String key, boolean def) {
        return "1".equals(getString(context, key, def ? "1" : "0"));
    }

    public static void putBool(Context context, String key, boolean value) {
        putString(context, key, value ? "1" : "0");
    }

    public static void remove(Context context, String key) {
        putString(context, key, null);
    }
}
