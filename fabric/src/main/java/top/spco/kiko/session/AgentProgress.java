package top.spco.kiko.session;

import com.google.gson.*;

import java.sql.SQLException;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;

/** 处理检查点、失败重试和交付。人工验收、模型提交和服务端实测最终共用 {@link #complete} 的周期与经验写入逻辑。 */
final class AgentProgress {
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 统一更新任务版本、执行权和状态的写入组件。 */
    private final AgentTaskTransitions states;
    /** 检查依赖并向上汇总子任务进度的计划组件。 */
    private final AgentPlans plans;
    /** 与任务共用事务的长期记忆组件。 */
    private final AgentMemories memories;

    /**
     * 复用存档中的状态写入、计划和记忆组件处理步骤收尾。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param states 统一更新任务版本、执行权和状态的写入组件
     * @param plans 检查依赖并向上汇总子任务进度的计划组件
     * @param memories 与任务共用事务的长期记忆组件
     */
    AgentProgress(AgentDatabase db, AgentTaskTransitions states, AgentPlans plans, AgentMemories memories) {
        this.db = db;
        this.states = states;
        this.plans = plans;
        this.memories = memories;
    }

    /**
     * 根据提交的检查点和现场记录决定实际状态。有未确认操作，或请求重新排队但未报告新进度时，任务转入待核实。
     * <p>交付前先检查依赖。有验收条件时暂存进度与经验，只有实测通过后才推进交付。
     *
     * @param run 已核实执行权的步骤
     * @param next 请求的状态码
     * @param progress 实际进度或交付依据
     * @param done 已完成的最后一个步骤序号，从一开始，零表示不推进
     * @param seconds 等待时长，单位为游戏秒，零表示不设定时唤醒
     * @param lesson 待核实的经验摘要，空串表示没有经验
     * @return 保存后的状态码，可能与请求值不同
     * @throws IllegalArgumentException 状态码、等待时间、进度或依赖条件不满足要求
     * @throws AgentStore.Conflict 任务已发生变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    String finish(Run run, String next, String progress, int done, long seconds, String lesson) throws SQLException {
        var requested = AgentTaskState.checkpoint(next);
        require(!progress.isBlank() && seconds >= 0 && seconds <= 315360000, "请填写实际进度和有效等待时间。");
        long id = run.task();
        boolean pending = plans.unsettled(id);
        var state = pending ? REVIEW : requested;
        String summary = excerpt(progress);
        var row = db.taskRow(id);
        if (state == QUEUED && summary.equals(str(row, "progress"))) state = REVIEW;
        if (state == COMPLETED) {
            require(str(row, "replan_reason").isBlank() && !plans.incomplete(id) && !plans.missing(id),
                "必须先处理未完成的计划及其依赖。");
            if (verifying(id)) {
                verify(id, summary, lesson);
                return VERIFYING.code;
            }
            row.addProperty("pending_lesson", excerpt(lesson));
            return complete(row, summary);
        }
        if (state == FAILED) {
            failure(run, "permanent", summary);
            return str(db.one("SELECT state FROM tasks WHERE id=?", id), "state");
        }
        if (!pending && done > 0)
            db.change("UPDATE task_steps SET done=1 WHERE task=? AND pos<=?", id, done);
        var wake = state == WAITING ? AgentWake.after(db.tick(), seconds) : AgentWake.NONE;
        states.checkpoint(id, state, summary, pending, wake);
        db.log(id, SELF, "checkpoint", summary, state.code);
        plans.settle(id);
        return state.code;
    }

    /**
     * 检查任务是否配置了非空的验收规则，不要求当前处于验收阶段。
     *
     * @param id 任务编号
     * @return 有实测规则时为真
     * @throws IllegalArgumentException 任务不存在
     * @throws SQLException 查询验收规则失败
     */
    boolean verifying(long id) throws SQLException {
        return !str(db.one("SELECT checks FROM tasks WHERE id=?", id), "checks").equals("[]");
    }

    /**
     * 将任务转入验收并记录检查点，等待下一轮现场采样。
     *
     * @param id 任务编号
     * @param progress 提交验收的进度或依据
     * @param lesson 待核实的经验摘要，空串表示没有经验
     * @throws IllegalArgumentException 仍有未核实操作、未完成分支或前置依赖
     * @throws AgentStore.Conflict 任务已不可修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void verify(long id, String progress, String lesson) throws SQLException {
        require(!plans.unsettled(id) && !plans.incomplete(id) && !plans.missing(id), "请先完成并核实所有前置工作。");
        states.verify(id, progress, lesson);
        db.log(id, SELF, "checkpoint", excerpt(progress), VERIFYING.code);
        plans.settle(id);
    }

    /**
     * 处理执行器报告的失败。有未完成的操作意图或待调整的计划时按结果不确定处理，避免自动重放。
     *
     * @param run 已验证的步骤凭据
     * @param kind 执行器报告的失败类型
     * @param detail 受阻原因和已完成的操作
     * @throws IllegalArgumentException 类型不支持或没有失败说明
     * @throws AgentStore.Conflict 任务已发生变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    void failure(Run run, String kind, String detail) throws SQLException {
        require(Set.of("transient", "blocked", "permanent", "uncertain", "timeout").contains(kind), "未知失败类型。");
        require(!detail.isBlank(), "请说明受阻原因和已完成的操作。");
        var task = db.taskRow(run.task());
        if (!str(task, "replan_reason").isEmpty()) kind = "uncertain";
        if (plans.unsettled(run.task())) kind = "uncertain";
        fail(task, kind, excerpt(detail), false);
    }

    /**
     * 按失败类型和剩余预算安排重试。间隔按重试次数翻倍，最长一天。有验收规则时先重新取证或检查剩余差额。
     * <p>不确定的结果在无法继续取证时进入待核实，其余不可重试的失败交由上级计划或用户处理。
     *
     * @param task 失败前的任务原始行
     * @param kind 执行或验收失败类别
     * @param detail 可记录的原因
     * @param checkOnly 是否仅重试取证并保留原验收阶段
     * @return 已安排自动重试时为空串，否则为需要通知的失败摘要
     * @throws AgentStore.Conflict 任务已不可修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    String fail(JsonObject task, String kind, String detail, boolean checkOnly) throws SQLException {
        long id = num(task, "id"), tries = num(task, "retries"), limit = num(task, "retry_limit");
        boolean unknown = Set.of("uncertain", "timeout", "unavailable").contains(kind);
        boolean retry = (checkOnly || Set.of("transient", "verification", "blocked").contains(kind)) && tries < limit;
        long next = 0;
        String stage = "", reason = detail;
        var state = unknown ? REVIEW : FAILED;
        if (retry) {
            long delay = Math.min(86400, num(task, "retry_seconds") * (1L << tries));
            next = GameTicks.target(db.tick(), delay);
            tries++;
            state = str(task, "checks").equals("[]") ? WAITING : VERIFYING;
            if (state == VERIFYING) stage = checkOnly ? str(task, "check_stage") : "before_retry";
            String action = checkOnly ? "只重新取证" : state == VERIFYING ? "先复查，仍未达标再调整执行" : "复查现场后重试";
            reason = delay + " 游戏秒后" + action + "（" + tries + "/" + limit + "）。" + detail;
        } else if (unknown) reason = "需要人工核实，停止自动操作。" + detail;
        else if (!kind.equals("permanent")) reason = "已用完自动重试次数。" + detail;
        states.failure(id, state, reason, kind, tries, stage, next);
        db.log(id, SELF, retry ? "auto_retry" : "failure", excerpt(reason), kind);
        plans.settle(id);
        return retry ? "" : excerpt(reason);
    }

    /**
     * 提交已经满足交付条件的一轮任务。单次任务结束，周期任务重置步骤、归档旧子计划并安排下一次唤醒。
     * <p>只有交付成功的经验才会尝试保存为候选记忆。执行记录、步骤、计划和候选经验共享外层事务。
     *
     * @param row 验收前的原始任务行，可含待确认经验
     * @param summary 交付摘要
     * @return 单次任务返回 {@code completed}，周期任务返回 {@code waiting}
     * @throws AgentStore.Conflict 任务已结束或归档
     * @throws SQLException 交付、归档、经验写入或父计划汇总失败
     */
    String complete(JsonObject row, String summary) throws SQLException {
        long id = num(row, "id");
        var wake = AgentTaskState.nextCycle(row, db.now(), db.tick());
        db.change("UPDATE task_steps SET done=1 WHERE task=?", id);
        if (wake.scheduled()) {
            db.log(id, SELF, "cycle", summary, COMPLETED.code);
            db.change("UPDATE task_steps SET done=0 WHERE task=?", id);
            plans.retire(id, "上轮计划已完成。");
        }
        var state = states.complete(row, summary, wake);
        memories.saveLesson(id, str(row, "pending_lesson"));
        db.log(id, SELF, "checkpoint", summary, state.code);
        plans.settle(id);
        return state.code;
    }
}
