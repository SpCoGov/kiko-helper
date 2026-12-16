package top.spco.kiko.session;

import com.google.gson.*;
import java.sql.SQLException;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentRules.*;
import static top.spco.kiko.session.AgentTaskState.*;

/** 管理依赖配置、条件等待与实测验收。{@link #due} 提供采样快照，世界读取在存档锁外完成，{@link #sampled} 在事务内复查后写回。 */
final class AgentFlow {
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 统一更新任务版本、执行权和状态的写入组件。 */
    private final AgentTaskTransitions states;
    /** 检查依赖并向上汇总子任务进度的计划组件。 */
    private final AgentPlans plans;
    /** 处理执行进度、失败与交付的组件。 */
    private final AgentProgress progress;

    /**
     * 将任务配置、父链汇总和交付处理接入同一存档事务。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param states 统一更新任务版本、执行权和状态的写入组件
     * @param plans 检查依赖并向上汇总子任务进度的计划组件
     * @param progress 处理执行进度、失败与交付的组件
     */
    AgentFlow(AgentDatabase db, AgentTaskTransitions states, AgentPlans plans, AgentProgress progress) {
        this.db = db;
        this.states = states;
        this.plans = plans;
        this.progress = progress;
    }

    /**
     * 校验并应用请求显式提供的重试与验收字段，省略的配置保持原值。
     *
     * @param id 任务编号
     * @param p 可含重试次数、首次间隔秒数、备用方案和验收条件
     * @throws IllegalArgumentException 次数、间隔、文本长度或条件格式不符合要求
     * @throws SQLException 更新任务策略失败
     */
    void policy(long id, JsonObject p) throws SQLException {
        states.policy(id,
            p.has("retry_limit") ? number(p, "retry_limit", 2, 0, 8) : null,
            p.has("retry_seconds") ? number(p, "retry_seconds", 30, 1, 86400) : null,
            p.has("fallback") ? field(p, "fallback", 500, false) : null,
            p.has("checks") ? AgentRules.parse(p, "checks", false).toString() : null);
    }

    /**
     * 检查可选的计划或规则数组是否明确提供了内容。
     *
     * @param p 待检查的请求
     * @param key 数组字段名
     * @return 字段存在且数组非空时为真
     * @throws IllegalArgumentException 提供了字段但值不是数组
     */
    private static boolean specified(JsonObject p, String key) {
        if (!p.has(key)) return false;
        if (!(p.get(key) instanceof JsonArray a)) throw new IllegalArgumentException(key + " 需要数组。");
        return !a.isEmpty();
    }

    /**
     * 初始化新任务的策略，再按请求安装子计划和等待条件。
     *
     * @param who 任务创建人
     * @param id 新任务编号
     * @param p 创建请求，允许省略计划和条件
     * @throws IllegalArgumentException 计划、等待条件或策略无效
     * @throws SQLException 初始化任务配置失败
     */
    void initialize(Actor who, long id, JsonObject p) throws SQLException {
        policy(id, p);
        if (specified(p, "nodes")) plans.install(db.taskRow(id), p, who.id(), false);
        if (specified(p, "conditions")) startWait(id, p, who.id(), null);
    }

    /**
     * 处理用户对计划、验收策略和等待条件的修改。先检查版本、归属和未决操作，再更新会话关联及上级计划。
     * <p>会话续接只允许修改已有的现场等待。手动清除等待时记录尚未确认条件成立。
     *
     * @param who 当前委托人或管理员
     * @param action {@code plan}、{@code criteria} 或 {@code condition}
     * @param p 含任务编号、预期版本和新配置的请求
     * @return 修改的任务编号
     * @throws IllegalArgumentException 无操作权限、状态不允许修改或配置无效
     * @throws AgentStore.Conflict 提交的任务快照已过期或状态发生变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    long configure(Actor who, String action, JsonObject p) throws SQLException {
        long id = num(p, "id");
        var task = db.taskRow(id);
        checkVersion(p, task);
        require(who.admin() || who.id().equals(str(task, "owner")), "仅委托人或管理员能配置任务的依赖和条件。");
        require((str(task, "kind").equals("task") || action.equals("condition")) && num(task, "retired") == 0,
            "请选择当前计划中的独立任务。");
        var state = of(task);
        boolean waiting = state == WAITING_CONDITION ||
            (state == PAUSED && saved(task) == WAITING_CONDITION);
        if (str(task, "kind").equals("chat")) require(waiting, "只能调整正在等待现场条件的会话。");
        require(!state.terminal() && state != WAITING_USER && state != VERIFYING
            && num(task, "checked") == 0 && !plans.unsettled(id), "请先处理已结束、正在验收、待回答或待核实的任务。");
        switch (action) {
            case "plan" -> {
                require(!plans.missing(id) || state == BLOCKED, "请先处理前置依赖。");
                plans.install(task, p, who.id(), false);
            }
            case "condition" -> {
                require(waiting || (state == PAUSED || !plans.incomplete(id))
                    && str(task, "replan_reason").isEmpty(), "请在具体执行分支设置等待条件，或先暂停父任务。");
                if (str(p, "clear").equals("true")) {
                    require(waiting, "当前任务没有等待中的条件。");
                    var next = state == PAUSED ? PAUSED : plans.incomplete(id) ? WAITING_CHILDREN
                        : plans.missing(id) ? BLOCKED : QUEUED;
                    states.clearWait(id, next);
                    db.log(id, who.id(), "clear_condition", "手动结束等待，未确认条件成立。", next.code);
                    plans.settle(id);
                } else startWait(id, p, who.id(), null);
            }
            case "criteria" -> {
                require(p.has("checks") || p.has("retry_limit") || p.has("retry_seconds") || p.has("fallback"), "未指定验收或重试设置。");
                policy(id, p);
                states.criteriaChanged(id, state);
                db.log(id, who.id(), "criteria", "更新验收与重试策略", excerpt(p.toString()));
                plans.settle(id);
            }
            default -> throw new IllegalArgumentException("无效的任务设置。");
        }
        db.link(id, who.chat());
        plans.intervention(task);
        return id;
    }

    /**
     * 为当前执行者安装新计划。已有完整计划只允许在自动改道或符合要求的验收纠正阶段调整。
     *
     * @param run 已验证的执行凭据
     * @param p 子计划节点及调整原因
     * @throws IllegalArgumentException 不满足重排条件或新计划不合法
     * @throws AgentStore.Conflict 当前任务或分支已无法修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void install(Run run, JsonObject p) throws SQLException {
        var task = db.taskRow(run.task());
        boolean correction = plans.hasChildren(run.task()) && str(task, "replan_reason").isBlank();
        require(!correction || (num(task, "retries") > 0 && !plans.incomplete(run.task())
            && !str(task, "check_result").isBlank() && !str(task, "check_stage").equals("correcting")),
            "当前计划已执行，请按原计划验收。确需变更请说明受阻原因。");
        plans.install(task, p, SELF, true);
        if (correction) states.correcting(run.task());
    }

    /**
     * 为已领取的任务首次安装验收规则，登记历史并刷新父计划快照。
     * <p>凭据版本由外层 {@link AgentStore#bindChecks} 在事务提交后更新。
     *
     * @param run 已验证的执行凭据
     * @param p 含非空 {@code checks} 的请求
     * @throws IllegalArgumentException 规则无效或不能覆盖已有规则
     * @throws SQLException 读写当前存档的数据库失败
     */
    void bind(Run run, JsonObject p) throws SQLException {
        var rules = AgentRules.parse(p, "checks", true);
        states.bindChecks(run.task(), rules.toString());
        db.log(run.task(), SELF, "criteria", "补充可实测的验收条件", excerpt(rules.toString()));
        plans.settle(run.task());
    }

    /**
     * 登记现场等待，保留已有暂停状态。尚未到达的定时启动不能被条件等待替换。
     *
     * @param id 任务编号
     * @param p 含条件、组合方式及可选超时秒数的请求
     * @param by 写入执行历史的操作人标识
     * @param checkpoint 挂起时的新进度，{@code null} 时保留旧进度
     * @throws IllegalArgumentException 任务尚未到期或等待规则无效
     * @throws AgentStore.Conflict 任务状态已变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    void startWait(long id, JsonObject p, String by, String checkpoint) throws SQLException {
        var checks = AgentRules.parse(p, "conditions", true);
        var mode = mode(p);
        long seconds = number(p, "timeout_seconds", 0, 0, 315360000);
        var task = db.taskRow(id);
        var wake = AgentWake.from(task);
        require(!wake.scheduled() || wake.due(db.now(), db.tick()), "此任务已定时，请在到期后设置条件等待。");
        boolean paused = of(task) == PAUSED;
        String note = "等待" + (mode.equals("all") ? "全部" : "任一") + "条件满足。";
        states.waitFor(id, paused, checks.toString(), mode,
            GameTicks.target(db.tick(), seconds), note, checkpoint);
        db.log(id, by, "wait_until", note, excerpt(checks.toString()));
        plans.settle(id);
    }

    /**
     * 锁外采样所需的任务快照。版本与状态用于阻止旧结果覆盖用户修改。
     *
     * @param task 目标任务编号
     * @param version 采样前的任务版本
     * @param state 条件等待或验收状态
     * @param rules 当前需要实测的规则
     * @param mode 条件组合方式，验收固定使用 {@code all}
     * @param deadline 等待截止的游戏刻，零表示不限时
     */
    record Probe(long task, long version, AgentTaskState state, List<Rule> rules, String mode, long deadline) {
        /**
         * 用同一游戏时钟检查发起采样和提交读数时是否超时。
         * @param tick 当前累计游戏刻
         * @return 已超过或到达截止刻时为真
         */
        boolean expired(long tick) {
            return deadline > 0 && tick >= deadline;
        }

        /**
         * 区分普通条件等待与交付验收。
         *
         * @return 当前请求是等待条件检查时为真
         */
        boolean waiting() {
            return state == WAITING_CONDITION;
        }

        /**
         * 判断本批规则是否需要使用较长的等待采样间隔。
         *
         * @return 任意一条规则标为慢速时为真
         */
        boolean slow() {
            return rules.stream().anyMatch(Rule::slow);
        }
    }

    /**
     * 选择能通过祖先约束且已到采样时间的任务，优先处理超过截止时间的等待。
     *
     * @return 最多 24 项采样请求，列表只包含采样所需字段
     * @throws SQLException 读取到期条件或验收规则失败
     */
    List<Probe> due() throws SQLException {
        long tick = db.tick();
        var result = new ArrayList<Probe>();
        for (var e : db.rows("""
            SELECT id,version,state,conditions,checks,wait_mode,deadline_tick FROM tasks
              WHERE state IN ('waiting_condition','verifying') AND checked=0 AND (probe_after_tick<=? OR (deadline_tick>0 AND deadline_tick<=?))
                AND %s
              ORDER BY (deadline_tick>0 AND deadline_tick<=?) DESC, probe_after_tick, id LIMIT 24
            """.formatted(AgentQueue.UNLOCKED), tick, tick, tick)) {
            var t = e.getAsJsonObject();
            var state = of(t);
            boolean wait = state == WAITING_CONDITION;
            result.add(new Probe(num(t, "id"), num(t, "version"), state,
                rules(str(t, wait ? "conditions" : "checks")), wait ? str(t, "wait_mode") : "all", wait ? num(t, "deadline_tick") : 0));
        }
        return result;
    }

    /**
     * 校验快照的版本、状态、核实标记及父链，避免使用流程变更前的采样结果。
     *
     * @param sample 采样前记录的任务快照
     * @return 结果仍能用于该任务时为真
     * @throws SQLException 核验采样目标失败
     */
    boolean applies(Probe sample) throws SQLException {
        return !db.rows("""
            SELECT 1 FROM tasks WHERE id=? AND version=? AND state=? AND checked=0
              AND %s
            """.formatted(AgentQueue.UNLOCKED), sample.task, sample.version, sample.state.code).isEmpty();
    }

    /**
     * 在事务中复核并应用锁外取得的实测报告。条件超时优先于同轮通过结果，未满足的条件只登记读数和下次检查时间。
     * <p>验收通过后统一交付。证据不足时优先重新取证，重试前复查未达标时只安排处理剩余差额。
     *
     * @param probe 采样开始前保存的任务和版本快照
     * @param report 与该快照对应的实测结果
     * @return 需要发给委托人的说明，快照过期或无须通知时为空串
     * @throws AgentStore.Conflict 处理过程中目标已不可修改
     * @throws SQLException 写入读数、推进计划或交付失败
     */
    String sampled(Probe probe, Report report) throws SQLException {
        if (!applies(probe)) return "";
        long id = probe.task, now = db.now();
        var before = db.taskRow(id);
        String detail = excerpt(report.detail());
        if (probe.waiting()) {
            long tick = db.tick();
            boolean expired = probe.expired(tick);
            if (!expired && !report.passed()) {
                states.observedWait(id, GameTicks.target(tick, probe.slow() ? 15 : 1), now, report.json(now));
                return "";
            }
            var state = expired ? REVIEW : plans.incomplete(id) ? WAITING_CHILDREN : QUEUED;
            String reason = expired ? "等待已超时，未确认条件，需核实后继续。" : "条件已满足。" + detail;
            states.finishWait(id, state, reason, report.json(now), now);
            db.log(id, SELF, expired ? "timeout" : "condition_met", reason, detail);
            plans.settle(id);
            return expired ? reason : "";
        }
        states.observedCheck(id, now, report.json(now));
        db.log(id, SELF, "verify", detail, report.status().name());
        if (report.passed()) {
            String summary = excerpt("自动验收通过。" + detail);
            progress.complete(before, summary);
            return summary;
        }
        if (report.status() == Status.UNKNOWN) {
            return progress.fail(before, "unavailable", "暂时无法核实。" + detail, true);
        }
        if (str(before, "check_stage").equals("before_retry")) {
            // 重试前先复查，避免在等待期间真人已经补齐时又执行一次。
            states.retryAfterCheck(id, excerpt("重试前复查仍未达标，只处理差额。" + detail));
            plans.settle(id);
            return "";
        }
        return progress.fail(before, "verification", "验收未通过。" + detail, false);
    }
}
