package top.spco.kiko.session;

import java.math.BigDecimal;

/** 任务和限时行为共用的游戏时间换算。只接受主世界累计游戏刻，不受日夜变化或服务器 TPS 影响。 */
final class GameTicks {
    /** 每个游戏秒固定包含的游戏刻数。 */
    static final int PER_SECOND = 20;
    /** 只提供换算方法。 */
    private GameTicks() {}

    /**
     * 将正整数游戏秒换算成目标游戏刻。
     * @param current 当前累计游戏刻
     * @param seconds 已校验的等待秒数，零表示不限时
     * @return 目标游戏刻，未设置时为零
     */
    static long target(long current, long seconds) {
        return seconds == 0 ? 0 : Math.addExact(current, Math.multiplyExact(seconds, PER_SECOND));
    }

    /**
     * 按实际游戏进度显示倒计时，不推测现实完成时刻。
     * @param target 目标游戏刻
     * @param current 当前游戏刻
     * @return 剩余游戏刻和对应的游戏秒数
     */
    static String remaining(long target, long current) {
        long left = Math.max(0, target - current);
        if (left == 0) return "已到期";
        var seconds = BigDecimal.valueOf(left).divide(BigDecimal.valueOf(PER_SECOND));
        return "还剩 " + left + " tick（" + seconds.toPlainString() + " 游戏秒）";
    }
}
