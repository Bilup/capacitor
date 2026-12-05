package org.bilup.app.core;

import android.app.ActivityManager;
import android.content.Context;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * 当前进程身份判断。
 *
 * 双进程设计下，几乎所有"该不该做某件事"的判断都依赖"我在哪个进程"：
 * 守护进程不该加载 WebView，编辑器进程不该弹首页——
 * 一旦搞混，就是类加载把 WebView 的 native 库拉进守护进程，或者反过来重复上报。
 *
 * 读取顺序：先 /proc/self/cmdline（微秒级、无需权限），失败再退回 ActivityManager
 * （后者要遍历所有进程，在低端机上能吃掉十几毫秒的启动时间）。
 */
public final class BilupProcess {

    private static volatile String cached;

    private BilupProcess() {
    }

    public static void init(Context context) {
        String name = readCmdline();
        if (name == null) {
            name = resolveViaAm(context);
        }
        cached = name;
    }

    public static String name() {
        return cached;
    }

    private static String readCmdline() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/self/cmdline"), 128);
            StringBuilder sb = new StringBuilder(64);
            int c;
            while ((c = r.read()) > 0) {
                sb.append((char) c);
            }
            String s = sb.toString().trim();
            return s.isEmpty() ? null : s;
        } catch (Throwable t) {
            return null;
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String resolveViaAm(Context context) {
        try {
            int pid = android.os.Process.myPid();
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
                    if (info.pid == pid) {
                        return info.processName;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return context.getPackageName();
    }

    /**
     * 只有两个进程：:main（守护）与 :editor（编辑器）。
     * 用"是不是编辑器进程"来表达，比匹配完整包名稳——
     * debug 变体包名带 .debug 后缀，但进程后缀不变。
     */
    public static boolean isEditor() {
        String n = cached;
        return n != null && n.endsWith(":editor");
    }

    public static boolean isMain() {
        return !isEditor();
    }
}
