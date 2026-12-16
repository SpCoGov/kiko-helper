package top.spco.kiko.session;

import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import static top.spco.kiko.session.AgentStore.*;

/**
 * 持久化任务和会话续接的状态。数据库和工具接口使用 {@link #code}，游戏内提示使用 {@link #label}。
 * <p>这里处理不访问数据库的恢复规则。依赖关系由 {@link AgentPlans} 判断，实际写入由 {@link AgentTaskTransitions} 完成。
 */
enum AgentTaskState {
    /** 已进入队列，仍需检查祖先、授权和执行者可用性。 */
    QUEUED("待执行"),
    /** 已由一个执行者领取，受令牌、版本和租期保护。 */
    RUNNING("执行中"),
    /** 等待定时唤醒，唤醒时间为零时留待手动处理。 */
    WAITING("等待时间"),
    /** 尚有需要用户或管理员回答的问题。 */
    WAITING_USER("待回答"),
    /** 等待服务端采样确认现场条件，超时后需要核实。 */
    WAITING_CONDITION("等待条件"),
    /** 等待当前计划的子任务推进或交付。 */
    WAITING_CHILDREN("等待子任务"),
    /** 尚有前置分支未完成或已归档。 */
    BLOCKED("等待前置"),
    /** 等待按验收规则复查现场，可能处于重试前检查阶段。 */
    VERIFYING("等待验收"),
    /** 已人工暂停，恢复时需考虑原有等待条件。 */
    PAUSED("已暂停"),
    /** 需要核实操作、进度或现场后再决定是否继续。 */
    REVIEW("待核实"),
    /** 本次执行失败，允许符合条件的人工恢复或上级重排。 */
    FAILED("失败"),
    /** 已完成最终交付的终态。 */
    COMPLETED("已完成"),
    /** 已取消的终态，仍保留历史记录。 */
    CANCELLED("已取消");

    /** 从持久化的小写名称到枚举值的只读映射。 */
    private static final Map<String, AgentTaskState> BY_CODE = Arrays.stream(values())
        .collect(Collectors.toUnmodifiableMap(state -> state.code, state -> state));

    /** 与当前语言环境无关的持久化状态码。 */
    final String code = name().toLowerCase(Locale.ROOT);
    /** 游戏命令展示的中文状态名。 */
    final String label;

    /**
     * 定义状态的中文显示名，状态码由枚举常量名生成。
     *
     * @param label 用于游戏内反馈的名称
     */
    AgentTaskState(String label) {
        this.label = label;
    }

    /**
     * 严格解析任务状态。用于业务判断时不会将未知值当作已取消。
     *
     * @param code 数据库或工具中的小写状态码
     * @return 匹配的状态
     * @throws IllegalArgumentException 状态码未知
     */
    static AgentTaskState parse(String code) {
        var state = BY_CODE.get(code);
        if (state != null) return state;
        throw new IllegalArgumentException("未知任务状态 " + code);
    }

    /**
     * 从任务快照的 {@code state} 字段解析当前状态。
     *
     * @param task 原始任务行或对外快照
     * @return 当前状态
     * @throws IllegalArgumentException 状态字段缺失、格式不正确或无法识别
     */
    static AgentTaskState of(JsonObject task) {
        return parse(str(task, "state"));
    }

    /**
     * 将状态码转换为游戏内提示。为兼容旧版命令，仅在展示时将未知值显示为已取消。
     *
     * @param code 待展示的状态码
     * @return 中文状态名
     */
    static String labelOf(String code) {
        return BY_CODE.getOrDefault(code, CANCELLED).label;
    }

    /**
     * 校验执行者通过检查点提交的目标，排除只能由调度器或专用操作设置的状态。
     *
     * @param code 工具提交的小写状态码
     * @return 允许由执行者请求的状态
     * @throws IllegalArgumentException 状态码未知或不能通过检查点提交
     */
    static AgentTaskState checkpoint(String code) {
        var state = BY_CODE.get(code);
        if (state != null && state.checkpointAllowed()) return state;
        throw new IllegalArgumentException("未知结束状态。");
    }

    /**
     * 判断任务是否已经结束，失败和待核实仍可人工处理。
     *
     * @return 已完成或已取消时为真
     */
    boolean terminal() {
        return this == COMPLETED || this == CANCELLED;
    }

    /**
     * 判断当前状态是否暂时覆盖了原有的等待或验收状态。
     *
     * @return 暂停或待核实时为真
     */
    boolean suspended() {
        return this == PAUSED || this == REVIEW;
    }

    /**
     * 判断后台工作结束后是否需要向委托人发送结果通知。
     *
     * @return 已完成、待核实或失败时为真
     */
    boolean needsNotice() {
        return this == COMPLETED || this == REVIEW || this == FAILED;
    }

    /**
     * 判断该状态能否作为普通步骤检查点的请求值。
     *
     * @return 允许通过 {@link #checkpoint} 提交时为真
     */
    boolean checkpointAllowed() {
        return switch (this) {
            case QUEUED, WAITING, COMPLETED, REVIEW, FAILED, PAUSED -> true;
            default -> false;
        };
    }

    /**
     * 解码暂停前的状态。
     *
     * @param task 含 {@code suspended_state} 的任务行
     * @return 保存的状态，字段为空、缺失或无法识别时返回 {@code null}
     */
    static AgentTaskState saved(JsonObject task) {
        return BY_CODE.get(str(task, "suspended_state"));
    }

    /**
     * 把可选的暂挂状态转换为数据库字段值。
     *
     * @param state 暂停前的状态，允许为 {@code null}
     * @return 状态码，未暂挂时为空串
     */
    static String savedCode(AgentTaskState state) {
        return state == null ? "" : state.code;
    }

    /**
     * 找出暂停、复核或修改计划时应保留的等待。旧库没有暂挂字段时以正的唤醒时间识别定时等待。
     *
     * @param task 操作前的任务行
     * @return 原有时间等待、条件等待或验收状态，没有需要恢复的状态时为 {@code null}
     */
    static AgentTaskState hold(JsonObject task) {
        var current = of(task);
        var prior = current.suspended() ? saved(task) : current;
        if (prior == WAITING || prior == WAITING_CONDITION || prior == VERIFYING) return prior;
        return AgentWake.from(task).scheduled() ? WAITING : null;
    }

    /**
     * 计算安装子计划后的父状态，优先保留暂停和已有等待。
     *
     * @param task 安装计划前的父任务行
     * @return 保留的状态或 {@link #WAITING_CHILDREN}
     */
    static AgentTaskState afterPlan(JsonObject task) {
        if (of(task) == PAUSED) return PAUSED;
        var prior = hold(task);
        return prior == null ? WAITING_CHILDREN : prior;
    }

    /**
     * 确定恢复时的初始目标状态。已到期的计时器可以排队，手动等待和其他检查应保留。
     *
     * @param task 恢复前的任务行
     * @param now 当前 Unix 毫秒时间戳
     * @param tick 当前累计游戏刻
     * @return 应用前置依赖和重试规则前的目标状态
     */
    static AgentTaskState afterPause(JsonObject task, long now, long tick) {
        var prior = hold(task);
        if (prior == WAITING && AgentWake.from(task).due(now, tick)) return QUEUED;
        return prior == null ? QUEUED : prior;
    }

    /**
     * 为新任务或编辑后的任务选择基础状态，人工暂停优先于定时等待。
     *
     * @param paused 是否请求暂停
     * @param wake 唤醒计划
     * @return 暂停、时间等待或排队状态
     */
    static AgentTaskState initial(boolean paused, AgentWake wake) {
        return paused ? PAUSED : wake.scheduled() ? WAITING : QUEUED;
    }

    /**
     * 计算编辑后的唤醒时间。明确的正延迟优先，其次是变更后的日历起点，其他编辑保留原绝对时间。
     *
     * @param task 编辑前的任务行
     * @param schedule 编辑后的日历计划
     * @param seconds 新延迟游戏秒数，零表示未指定
     * @param now 当前 Unix 毫秒时间戳
     * @param tick 当前累计游戏刻
     * @return 编辑后应保存的唤醒计划
     */
    static AgentWake editedWake(JsonObject task, AgentSchedule schedule, long seconds, long now, long tick) {
        if (seconds > 0) return AgentWake.after(tick, seconds);
        if (!schedule.start().isEmpty() && !schedule.equals(AgentSchedule.from(task)))
            return new AgentWake(schedule.next(now), 0);
        return AgentWake.from(task);
    }

    /**
     * 判断交付后是否需要再安排一轮。
     *
     * @param task 含固定间隔和日历频率的任务行
     * @return 设有正的固定间隔或非单次日历计划时为真
     */
    static boolean recurring(JsonObject task) {
        return num(task, "repeat_seconds") > 0 || !str(task, "schedule").equals("once");
    }

    /**
     * 计算本轮交付后的唤醒时间。固定间隔从本次交付起算，日历计划由其时区和频率决定。
     *
     * @param task 本轮完成前的任务行
     * @param now 本轮交付的 Unix 毫秒时间戳
     * @param tick 本轮交付时的累计游戏刻
     * @return 下一轮的唤醒计划，单次任务返回 {@link AgentWake#NONE}
     */
    static AgentWake nextCycle(JsonObject task, long now, long tick) {
        if (!recurring(task)) return AgentWake.NONE;
        long interval = num(task, "repeat_seconds");
        return interval > 0 ? AgentWake.after(tick, interval) : new AgentWake(AgentSchedule.from(task).next(now), 0);
    }
}
