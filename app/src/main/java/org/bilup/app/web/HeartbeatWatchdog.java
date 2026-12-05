package org.bilup.app.web;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.bilup.app.core.BilupLog;

/**
 * 心跳看门狗：检测「WebView 主线程被卡死」。
 *
 * 为什么要它：ANR 要等 5 秒才触发，而用户在这 5 秒里只会疯狂点击然后强杀应用。
 * 我们自己检测能早 2~3 秒介入（reload / 回守护页），观感完全不同。
 *
 * 两个必须遵守的细节：
 *  1. **心跳必须由页面主线程发出**（不是 Worker）。主线程被 warp 死循环卡住时，
 *     Worker 里的定时器照常跳 —— 那样看门狗永远不会触发，等于没装。
 *  2. **检测必须在独立线程做**。如果检测也挂在主线程上，主线程卡住时检测同样停摆，
 *     自己监视自己是无效的。
 *
 * 局限（如实说明）：检测线程发现卡死后，无法直接调用 WebView 的 API（要求 UI 线程）。
 * 所以这里只负责"发现 + 上报"，真正的恢复动作由 UI 线程在解冻后执行。
 * 若主线程永久卡死，最终仍会由系统 ANR 兜底。
 */
public final class HeartbeatWatchdog {

    public interface Callback {
        void onStall(long gapMs);
    }

    private static final String NAME = "bilup-watchdog";
    private static final long TICK_MS = 1000L;
    private static final long TIMEOUT_MS = 8000L;

    private final Callback callback;
    private final Object lock = new Object();

    private HandlerThread thread;
    private Handler handler;
    private volatile long lastBeat;
    private volatile boolean pageReady;
    private volatile boolean running;
    private volatile boolean reported;

    public HeartbeatWatchdog(Callback callback) {
        this.callback = callback;
    }

    public void start() {
        synchronized (lock) {
            if (running) {
                return;
            }
            thread = new HandlerThread(NAME);
            thread.start();
            handler = new Handler(thread.getLooper());
            lastBeat = SystemClock.elapsedRealtime();
            running = true;
            reported = false;
            handler.postDelayed(tick, TICK_MS);
        }
    }

    public void stop() {
        synchronized (lock) {
            running = false;
            if (handler != null) {
                handler.removeCallbacksAndMessages(null);
                handler = null;
            }
            if (thread != null) {
                thread.quitSafely();
                thread = null;
            }
        }
    }

    /** 页面开始加载：重置计时，加载期间的卡顿不算卡死（解码/解析本来就要时间）。 */
    public void onPageStarted() {
        pageReady = false;
        lastBeat = SystemClock.elapsedRealtime();
        reported = false;
    }

    /** 页面可交互：从这里开始才计时。 */
    public void onPageReady() {
        lastBeat = SystemClock.elapsedRealtime();
        pageReady = true;
        reported = false;
    }

    /** JS 每秒调一次（来自页面主线程）。 */
    public void beat() {
        lastBeat = SystemClock.elapsedRealtime();
        reported = false;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            long gap = SystemClock.elapsedRealtime() - lastBeat;
            if (pageReady && !reported && gap > TIMEOUT_MS) {
                reported = true;
                BilupLog.w("Watchdog", "main thread stalled " + gap + "ms");
                try {
                    callback.onStall(gap);
                } catch (Throwable t) {
                    BilupLog.e("Watchdog", "callback failed", t);
                }
            }
            Handler h = handler;
            if (h != null) {
                h.postDelayed(this, TICK_MS);
            }
        }
    };
}
