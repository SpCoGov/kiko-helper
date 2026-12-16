package top.spco.kiko.session;

import com.google.gson.JsonObject;

import static top.spco.kiko.session.AgentStore.num;

/**
 * 一次唤醒只使用一种时钟。日历沿用服务器时区，相对等待绑定存档中的主世界累计游戏刻。
 * 两者都为零表示没有定时唤醒，手动等待仍需用户操作。
 *
 * @param millis 日历时间的 Unix 毫秒时间戳
 * @param tick 相对等待的目标游戏刻
 */
record AgentWake(long millis, long tick) {
    /** 无自动唤醒。 */
    static final AgentWake NONE = new AgentWake(0, 0);

    /** 保证日历时间和目标游戏刻互斥。 */
    AgentWake {
        if (millis < 0 || tick < 0 || (millis > 0 && tick > 0))
            throw new IllegalArgumentException("唤醒时间不能同时指定日期和游戏刻。");
    }

    /**
     * 读取一条任务的唤醒计划。
     * @param task 原始任务或对外快照
     * @return 与当前任务相同的唤醒计划
     */
    static AgentWake from(JsonObject task) {
        return new AgentWake(num(task, "wake"), num(task, "wake_tick"));
    }

    /**
     * 从当前游戏刻起安排等待。
     * @param current 当前累计游戏刻
     * @param seconds 已校验的游戏秒数，零表示手动等待
     * @return 唤醒计划
     */
    static AgentWake after(long current, long seconds) {
        return new AgentWake(0, GameTicks.target(current, seconds));
    }

    /**
     * 判断是否有自动唤醒。
     * @return 日历或游戏刻已设置时为真
     */
    boolean scheduled() {
        return millis > 0 || tick > 0;
    }

    /**
     * 按各自的时钟检查是否到期。
     * @param now 当前 Unix 毫秒时间戳
     * @param current 当前累计游戏刻
     * @return 已设置且到期时为真
     */
    boolean due(long now, long current) {
        return (millis > 0 && millis <= now) || (tick > 0 && tick <= current);
    }

    /**
     * 展示日历时刻或相对于快照的剩余游戏时间。
     * @param current 快照对应的累计游戏刻
     * @return 可直接用于命令或面板的等待提示
     */
    String display(long current) {
        return tick > 0 ? GameTicks.remaining(tick, current) : millis > 0 ? AgentSchedule.show(millis) : "";
    }
}
