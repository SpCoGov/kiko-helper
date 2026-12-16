package top.spco.kiko.session;

import com.google.gson.*;

import java.sql.SQLException;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;

/**
 * 管理会话等待、问题和答复。问题编号指向原任务和原会话，切换当前会话不会改变回答的去向。
 * <p>当用户选择记住答复时，记忆、问题和任务状态由同一个外层事务提交。
 */
final class AgentContinuations {
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 统一更新任务版本、执行权和状态的写入组件。 */
    private final AgentTaskTransitions states;
    /** 检查依赖并向上汇总子任务进度的计划组件。 */
    private final AgentPlans plans;
    /** 处理等待条件和验收规则的组件。 */
    private final AgentFlow flow;
    /** 与任务共用事务的长期记忆组件。 */
    private final AgentMemories memories;
    /** 生成任务和问题快照的查询组件。 */
    private final AgentQueries queries;

    /**
     * 使用共享的记录、任务状态和记忆组件处理回答与续接。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param states 统一更新任务版本、执行权和状态的写入组件
     * @param plans 检查依赖并向上汇总子任务进度的计划组件
     * @param flow 处理等待条件和验收规则的组件
     * @param memories 与任务共用事务的长期记忆组件
     * @param queries 生成任务和问题快照的查询组件
     */
    AgentContinuations(AgentDatabase db, AgentTaskTransitions states, AgentPlans plans,
                       AgentFlow flow, AgentMemories memories, AgentQueries queries) {
        this.db = db;
        this.states = states;
        this.plans = plans;
        this.flow = flow;
        this.memories = memories;
        this.queries = queries;
    }

    /**
     * 解析并记录一条待答问题的回复。最后一题答完才让任务重新排队。
     * <p>默认仅本任务生效。管理员代答和确认类问题仅能用于本次任务。本人选择记住时，记忆来源取自原问题的会话与轮次。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param args 含问题编号、回答和可选版本及作用范围的请求
     * @return 问题所属的任务编号
     * @throws IllegalArgumentException 问题不存在、答复格式无效、无权代答或作用范围不允许
     * @throws AgentStore.Conflict 问题已关闭、任务已变更或保存记忆发生冲突
     * @throws SQLException 提交答复、记忆或任务状态失败
     */
    long answer(Actor actor, JsonObject args) throws SQLException {
        var q = queries.question(num(args, "id"));
        require(actor.admin() || actor.id().equals(str(q, "owner")), "只有委托人或管理员可以回答。");
        if (!str(q, "state").equals("pending")) throw new Conflict("该问题已回答或已取消。");
        if (args.has("version")) checkVersion(args, q);
        String answer = AgentQuestions.resolve(q, args);
        long id = num(q, "task");
        String scope = str(args, "scope");
        if (scope.isEmpty()) scope = "task";
        require(Set.of("task", "chat", "remember").contains(scope), "请选择本次、当前对话或长期记忆。");
        if (!scope.equals("task")) {
            require(actor.id().equals(str(q, "owner")), "代答只对本次任务有效。");
            require(!str(q, "mode").equals("confirm"), "确认只对本次操作有效。");
            if (scope.equals("chat")) require(num(q, "chat") > 0, "该任务没有关联对话。");
            if (scope.equals("remember")) {
                String prompt = str(q, "question");
                if (prompt.length() > 90) throw new IllegalArgumentException("问题太长，请仅回答本次，再单独指定记忆主题。");
                var entry = new JsonObject();
                entry.addProperty("scope", "user");
                entry.addProperty("topic", prompt);
                entry.addProperty("content", answer);
                entry.addProperty("explicit", true);
                entry.addProperty("task", id);
                entry.addProperty("source", "本人明确要求保留问题 #" + num(q, "id") + " 的回答");
                memories.remember(new Actor(actor.id(), actor.name(), num(q, "chat"), num(q, "turn"), false), "remember", entry);
            }
        }
        if (db.change("""
            UPDATE agent_questions SET state='answered',answer=?,answered_by=?,updated=?,scope=?
            WHERE id=? AND state='pending'
            """, answer, actor.id(), db.now(), scope, num(q, "id")) != 1) throw new Conflict("问题已更新。");
        boolean pending = !db.rows("SELECT 1 FROM agent_questions WHERE task=? AND state='pending' LIMIT 1", id).isEmpty();
        states.answer(id, pending);
        db.log(id, actor.id(), "answer", "问题 #" + num(q, "id") + " · " + str(q, "question"), answer);
        plans.settle(id);
        return id;
    }

    /**
     * 登记进度及问题或等待条件。前台首次等待时新建续接记录，后台追问时沿用已领取的任务。
     * <p>调用方先校验执行权。存在未确认的操作时不能直接挂起。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param run 经验证的执行凭据，前台首次挂起时为 {@code null}
     * @param original 创建续接记录所需的初始请求
     * @param tool 提问、定时等待或条件等待工具名
     * @param args 进度以及与工具对应的问题、时间或条件参数
     * @return 挂起的任务编号
     * @throws IllegalArgumentException 没有原会话、身份不符、参数无效或有未确认操作
     * @throws AgentStore.Conflict 任务已不允许挂起
     * @throws SQLException 登记等待、问题或关联历史失败
     */
    long suspend(Actor actor, Run run, String original, String tool, JsonObject args) throws SQLException {
        boolean asking = tool.equals("ask_user"), condition = tool.equals("wait_until");
        String progress = field(args, "progress", 1400, true);
        var questions = asking ? AgentQuestions.validate(args) : List.<JsonObject>of();
        var wake = asking || condition ? AgentWake.NONE : AgentSchedule.wake(args, db.now(), db.tick());
        var state = asking ? WAITING_USER : WAITING;
        long id;
        if (run == null) {
            require(actor.chat() > 0, "没有可继续的会话。");
            require(!SELF.equals(actor.id()), "自主事件请使用长期任务。");
            id = states.createChat(actor, original, state);
            db.link(id, actor.chat());
        } else {
            id = run.task();
            require(actor.id().equals(run.owner()), "任务身份不匹配。");
            require(!plans.unsettled(id), "尚有未核实的操作，请先转入待核实。");
        }
        if (condition) {
            flow.startWait(id, args, actor.id(), progress);
            return id;
        }
        String reason = asking ? "等待委托人回答。" : wake.tick() > 0
            ? "等待 " + num(args, "seconds") + " 游戏秒后继续。" : "将在 " + AgentSchedule.show(wake.millis()) + " 继续。";
        states.suspend(id, state, wake, progress, reason);
        long chat = num(db.one("SELECT chat FROM tasks WHERE id=?", id), "chat");
        for (var q : questions) db.change("""
            INSERT INTO agent_questions(task,chat,turn,mode,question,options,recommended,reason,created,updated)
            VALUES(?,?,?,?,?,?,?,?,?,?)
            """, id, chat, actor.turn(), str(q, "mode"), str(q, "question"), q.get("options").toString(),
            num(q, "recommended"), str(q, "reason"), db.now(), db.now());
        db.log(id, actor.id(), asking ? "ask_user" : "wait_for", progress, reason);
        plans.settle(id);
        return id;
    }

    /**
     * 将原始请求、挂起前进度、最近实测和已答问题整理成续接提示，并保留答复人的身份及作用范围。
     * <p>调用方须将提示交给原会话，此处不切换用户当前选中的对话。
     *
     * @param run 当前步骤的执行凭据
     * @return 供原会话继续执行的提示文本
     * @throws IllegalArgumentException 记录不存在或不属于会话续接
     * @throws SQLException 加载任务详情失败
     */
    String continuation(Run run) throws SQLException {
        var t = queries.task(run.task());
        require("chat".equals(str(t, "kind")), "该任务不属于会话续接。");
        var prompt = new StringBuilder("继续原对话 #").append(num(t, "chat")).append("（记录 #").append(run.task())
            .append("）。这是已唤醒的请求，原来要求的等待已经结束，不要把历史中的等待指令再执行一次。")
            .append("先复查最新现场和用户后续消息，不重做已完成的动作，不要扩大授权。")
            .append("\n最初请求：").append(str(t, "goal")).append("\n暂停前进展与下一步：").append(str(t, "progress"));
        if (t.has("wait_result")) prompt.append("\n服务端最近一次条件检查（执行前重新核实）").append(t.get("wait_result"));
        if (!str(t, "reason").isBlank()) prompt.append("\n最近的调度说明 · ").append(str(t, "reason"));
        for (var entry : t.getAsJsonArray("questions")) {
            var q = entry.getAsJsonObject();
            if ("answered".equals(str(q, "state"))) prompt.append("\n问题 #").append(num(q, "id")).append(" ")
                .append(str(q, "question")).append("\n").append(str(q, "answered_by").equals(run.owner()) ? "用户回答" : "管理员代答")
                .append("（不授予额外权限，范围 ").append(str(q, "scope")).append("）：").append(str(q, "answer"));
        }
        return prompt.toString();
    }
}
