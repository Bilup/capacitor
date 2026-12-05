package org.bilup.app.core;

/**
 * 恢复策略：把"连续崩溃次数"翻译成"下次该怎么开"。
 *
 * 关键设计：这不是"重试到成功"，而是**逐级降配**。
 *   L0 正常 → L1 精简（关 WebGL/降分辨率） → L2 安全（纯 2D、不加载扩展）
 *   L3 拒绝打开该作品，但**应用绝不崩**
 *
 * 最后一级是刻意留的：有些作品在这台设备上就是打不开，
 * 与其反复重启让用户以为应用坏了，不如明确告诉他"这个作品太大了"。
 * 用户能接受"打不开"，不能接受"点一下就闪退"。
 */
public final class RecoveryPolicy {

    public enum Level {
        /** 正常打开 */
        NORMAL,
        /** 精简：渲染分辨率封顶 1x、不开 WebGL、音频不预载 */
        LITE,
        /** 安全：纯 Canvas 2D、禁用项目内扩展、克隆上限 100 */
        SAFE,
        /** 拒绝：该作品在本机预算内不可打开，只允许导出/在电脑上打开 */
        REFUSE
    }

    private RecoveryPolicy() {
    }

    public static Level decide(int consecutiveCrashes, double memoryPressure) {
        // 连续崩过 3 次以上：先降级再试，不直接拒绝（可能是偶发）
        if (consecutiveCrashes >= 3) {
            return Level.SAFE;
        }
        if (consecutiveCrashes >= 1) {
            return Level.LITE;
        }
        if (memoryPressure > 1.6) {
            return Level.REFUSE;
        }
        if (memoryPressure > 0.9) {
            return Level.LITE;
        }
        return Level.NORMAL;
    }

    /** 传给 Web 层的等级标识，JS 侧据此关特性。 */
    public static String param(Level level) {
        switch (level) {
            case LITE:
                return "lite";
            case SAFE:
                return "safe";
            case REFUSE:
                return "refuse";
            default:
                return "full";
        }
    }

    /** 给用户看的说明。措辞刻意具体：告诉他"发生了什么"，而不是"出错了"。 */
    public static String explain(Level level, String projectTitle) {
        String name = projectTitle == null ? "这个作品" : ("《" + projectTitle + "》");
        switch (level) {
            case LITE:
                return "上次打开" + name + "时内存不足。本次将以精简模式打开（画质降低，编辑功能不受影响）。";
            case SAFE:
                return name + "连续导致内存不足，本次已改用兼容模式（关闭部分特效）。";
            case REFUSE:
                return name + "的体积超出本机可用的内存预算，直接打开大概率会崩溃。"
                        + "建议在电脑上打开，或先在电脑上精简素材后再导入。";
            default:
                return "";
        }
    }
}
