package org.bilup.app;

import android.app.Application;

import org.bilup.app.core.AppState;
import org.bilup.app.core.BilupLog;
import org.bilup.app.core.BilupProcess;
import org.bilup.app.core.CrashLog;
import org.bilup.app.core.MemoryBudget;

/**
 * 两个进程共用这一个 Application（manifest 里没配 process 属性时会各自实例化一份）。
 * 初始化顺序有讲究：
 *   日志 → 进程身份 → 状态 → 崩溃兜底。
 * 反过来的话，崩溃兜底里想写日志会拿到未初始化的对象。
 */
public class BilupApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();

        BilupLog.init(this);
        BilupProcess.init(this);
        AppState.init(this);

        installCrashHandler();

        BilupLog.i("App", "start proc=" + BilupProcess.name()
                + " heapClass=" + MemoryBudget.heapClassMb(this)
                + "MB budget=" + MemoryBudget.sessionBudgetMb(this) + "MB");
    }

    /**
     * 全局兜底。
     *
     * 注意这里**不阻止进程死亡**——Java 层未捕获异常之后继续跑是不安全的，
     * 强留住的进程状态不可信。真正救命的不是这个 handler，而是双进程：
     * :editor 死了，:main 还活着，用户回到的是一个页面而不是桌面。
     *
     * handler 的职责只有两件：把现场写下来（下次能查）、把计数记上（下次能降配）。
     */
    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                String detail = error.getClass().getName()
                        + ": " + error.getMessage()
                        + " | pss=" + MemoryBudget.currentPssMb(this) + "MB"
                        + " | thread=" + thread.getName()
                        + " | project=" + AppState.getString(this, AppState.KEY_LAST_PROJECT_ID, "-");
                CrashLog.record(this, CrashLog.KIND_JAVA_CRASH, "run", detail);
                BilupLog.e("App", "uncaught in " + thread.getName(), error);
            } catch (Throwable ignored) {
                // 记录失败也必须继续往下走，否则会变成一个静默的死循环
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }
}
