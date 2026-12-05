package org.bilup.app.core;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Debug;

/**
 * 内存预算。
 *
 * 核心认知：能不能打开一个作品，不取决于 sb3 文件多大，
 * 取决于「解码放大后的字节数」是否落在本机给得起的预算内。
 *
 * 位图是 10~30 倍放大器（一张 960x720 造型解码后 2.7MB），
 * 音频更狠（44.1kHz 立体声 float32 ≈ 352KB/秒，3 分钟就是 63MB）。
 * 所以预检算的是"解码后"，不是"压缩后"。
 */
public final class MemoryBudget {

    private MemoryBudget() {
    }

    /** 本进程可用的 Java 堆上限（MB），已含 largeHeap 的加成。 */
    public static int heapClassMb(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return 192;
            }
            return am.getLargeMemoryClass() > 0 ? am.getLargeMemoryClass() : am.getMemoryClass();
        } catch (Throwable t) {
            return 192;
        }
    }

    public static boolean isLowRam(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            return am != null && am.isLowRamDevice();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 一次会话（宿主 App + WebView 渲染进程）的目标内存上限，单位 MB。
     *
     * 这是经验值，不是系统 API 给的真值 —— Android 没有"我能用多少内存"的公开接口。
     * 取值依据：低端机（heapClass 192/256）上 app+renderer 总 PSS 超过 600MB
     * 就很容易被前台 LMK 盯上；8GB 机型给到 900MB 仍有余量。
     *
     * 上线后必须用真机 dumpsys meminfo 校准这张表，别当成真理。
     */
    public static int sessionBudgetMb(Context context) {
        if (isLowRam(context)) {
            return 420;
        }
        int heap = heapClassMb(context);
        if (heap <= 192) {
            return 450;
        }
        if (heap <= 256) {
            return 600;
        }
        if (heap <= 384) {
            return 750;
        }
        return 900;
    }

    /** 当前进程 PSS（MB）。取不到返回 -1，调用方不要把 -1 当成 0 用。 */
    public static int currentPssMb(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return -1;
            }
            Debug.MemoryInfo[] infos = am.getProcessMemoryInfo(new int[]{android.os.Process.myPid()});
            if (infos == null || infos.length == 0) {
                return -1;
            }
            return infos[0].getTotalPss() / 1024;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 预检估算 vs 预算的比值。>1 表示大概率会 OOM。 */
    public static double pressure(Context context, long estPeakBytes) {
        long budgetBytes = (long) sessionBudgetMb(context) * 1024L * 1024L;
        return (double) estPeakBytes / (double) budgetBytes;
    }
}
