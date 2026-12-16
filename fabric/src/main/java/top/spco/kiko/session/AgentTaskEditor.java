package top.spco.kiko.session;

import com.google.gson.*;

import java.sql.SQLException;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;
import top.spco.kiko.session.AgentTaskTransitions.Details;

/**
 * 统一处理命令、Web 和模型发起的任务创建与人工操作。
 * <p>先核对身份和版本，再合并暂停、待核实、重试及依赖约束。请求状态用于操作历史，最终状态由 {@link AgentTaskTransitions#manual} 一次写入。
 */
final class AgentTaskEditor {
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 统一更新任务版本、执行权和状态的写入组件。 */
    private final AgentTaskTransitions states;
    /** 检查依赖并向上汇总子任务进度的计划组件。 */
    private final AgentPlans plans;
    /** 处理等待条件和验收规则的组件。 */
    private final AgentFlow flow;
    /** 处理执行进度、失败与交付的组件。 */
    private final AgentProgress progress;

    /**
     * 组装编辑所需的校验、计划、验收和状态组件，共用存档的外层事务。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param states 统一更新任务版本、执行权和状态的写入组件
     * @param plans 检查依赖并向上汇总子任务进度的计划组件
     * @param flow 处理等待条件和验收规则的组件
     * @param progress 处理执行进度、失败与交付的组件
     */
    AgentTaskEditor(AgentDatabase db, AgentTaskTransitions states, AgentPlans plans,
                    AgentFlow flow, AgentProgress progress) {
        this.db = db;
        this.states = states;
        this.plans = plans;
        this.flow = flow;
        this.progress = progress;
    }

    /**
     * 读取调度优先级，数值越大越优先。
     *
     * @param p 调用方提交的参数对象
     * @return 零到三的优先级，缺失时为零
     * @throws IllegalArgumentException 优先级不是范围内的整数
     */
    private static int priority(JsonObject p) {
        long n = num(p, "priority");
        require(n >= 0 && n <= 3, "优先级为 0 至 3，数字越大越优先。");
        return (int) n;
    }

    /**
     * 校验固定重复间隔，与日历频率的互斥关系由创建或编辑流程另行检查。
     *
     * @param p 调用方提交的参数对象
     * @return 重复间隔秒数，零表示未启用固定间隔
     * @throws IllegalArgumentException 间隔超出时间上限、为负数或介于一至五十九秒
     */
    private static long repeat(JsonObject p) {
        long seconds = delaySeconds(p, "repeat_seconds");
        require(seconds == 0 || seconds >= 60, "重复间隔至少为 60 游戏秒，0 表示单次任务。");
        return seconds;
    }

    /**
     * 按行整理步骤。内容不变时保留原有完成标记，内容改变时按输入顺序从一重新编号。
     *
     * @param id 任务编号
     * @param p 含 {@code steps} 多行文本的请求
     * @throws IllegalArgumentException 文本无效或超过 40 个非空步骤
     * @throws SQLException 读取或替换步骤失败
     */
    private void steps(long id, JsonObject p) throws SQLException {
        var lines = field(p, "steps", 3000, false).lines().map(String::strip).filter(x -> !x.isEmpty()).toList();
        require(lines.size() <= 40, "最多 40 步。");
        var old = db.rows("SELECT text FROM task_steps WHERE task=? ORDER BY pos", id);
        if (old.asList().stream().map(e -> str(e.getAsJsonObject(), "text")).toList().equals(lines)) return;
        db.change("DELETE FROM task_steps WHERE task=?", id);
        int i = 0;
        for (String line : lines) db.change("INSERT INTO task_steps(task,pos,text) VALUES(?,?,?)", id, ++i, line);
    }

    /**
     * 读取标题、目标、验收说明、优先级和离线授权，并检查文本是否适合保存。
     *
     * @param p 调用方提交的参数对象
     * @return 可用于创建和编辑的任务字段
     * @throws IllegalArgumentException 缺少必填项、文本不符合要求或优先级无效
     */
    private static Details details(JsonObject p) {
        return new Details(field(p, "title", 120, true), field(p, "goal", 2000, true),
            field(p, "acceptance", 500, true), priority(p), flag(p, "offline"));
    }

    /**
     * 创建顶层委托。按委托人、目标与日历信息检查重复项，再登记步骤、会话、策略和可选子计划。
     * <p>普通调用者只能为自己创建任务。Web 管理员未指定委托人时归属于 Kiko。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param p 任务内容及可选的定时、步骤、规则与计划参数
     * @return 新任务的编号
     * @throws IllegalArgumentException 委托人、任务内容、计划或时间设置无效
     * @throws AgentStore.Conflict 已存在相同且未结束的顶层委托
     * @throws SQLException 创建任务或初始化附属记录失败
     */
    long create(Actor actor, JsonObject p) throws SQLException {
        String owner = actor.admin() ? owner(p, actor) : actor.id();
        if (owner.equals("web:admin")) owner = SELF;
        require(!owner.equals("*"), "请指定委托人。");
        var timer = AgentSchedule.parse(p);
        var duplicate = db.rows("SELECT id FROM tasks WHERE owner=? AND title=? AND goal=? AND acceptance=? AND start_at=? AND schedule=? AND kind='task' AND parent=0 AND state NOT IN ('completed','cancelled') LIMIT 1",
            owner, str(p, "title"), str(p, "goal"), str(p, "acceptance"), timer.start(), timer.frequency());
        if (!duplicate.isEmpty()) throw new Conflict("已有相同的未结束任务 #" + num(duplicate.get(0).getAsJsonObject(), "id") + "，请先查看。");
        String name = owner.equals(SELF) ? "Kiko" : owner.equals(actor.id()) ? actor.name() : owner;
        long wait = delaySeconds(p, "seconds");
        var wake = wait > 0 ? AgentWake.after(db.tick(), wait) : new AgentWake(timer.next(db.now()), 0);
        var state = initial(flag(p, "paused"), wake);
        long id = states.create(owner, name, actor.chat(), details(p), state, wake, timer, repeat(p));
        steps(id, p);
        db.link(id, actor.chat());
        db.log(id, actor.id(), "create", str(p, "goal"), state.code);
        flow.initialize(actor, id, p);
        return id;
    }

    /**
     * 处理已有任务的操作。关联会话仅登记关联，其余操作要通过权限和版本检查。
     * <p>人工交付由 {@link #deliver} 单独处理。其他修改先生成草稿，对未核实操作和依赖关系作出判断，再写入状态并刷新父计划。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param action 操作名，例如 {@code pause}、{@code retry} 或 {@code edit}
     * @param p 包含任务编号、适用的版本和操作字段的请求
     * @return 操作涉及的任务编号
     * @throws IllegalArgumentException 权限不足、当前状态不允许或参数无效
     * @throws AgentStore.Conflict 任务快照过期或相关分支已变化
     * @throws SQLException 更新任务、执行记录或关联计划失败
     */
    long modify(Actor actor, String action, JsonObject p) throws SQLException {
        long id = num(p, "id");
        var old = db.taskRow(id);
        if (action.equals("link")) {
            require(actor.chat() > 0, "当前没有可关联的会话。");
            db.link(id, actor.chat());
            return id;
        }
        boolean own = actor.admin() || actor.id().equals(str(old, "owner"));
        if (!own) authorizeCollaborator(actor.id(), id, action);
        checkVersion(p, old);
        String reason = field(p, "reason", 500, false);
        validateAction(old, action, p, own, actor.id().equals("web:admin"));
        if (action.equals("complete") || action.equals("verify")) {
            deliver(actor, old, action, reason);
            return id;
        }

        Draft draft = request(old, actor, action, p, own, reason);
        boolean interrupted = "chat".equals(str(old, "kind")) && of(old) == RUNNING;
        if (action.equals("retry")) {
            db.change("UPDATE executions SET result=?,finished=? WHERE task=? AND finished IS NULL",
                draft.reason, db.now(), id);
        } else if (interrupted || plans.unsettled(id) || num(old, "checked") != 0) {
            if (!draft.next.terminal() && draft.next != PAUSED) draft.next = REVIEW;
            draft.checked = true;
        }
        db.link(id, actor.chat());
        // 保留操作历史中的请求状态。依赖、暂挂和复查规则都应用完才写入最终状态。
        db.log(id, actor.id(), action, draft.reason, draft.next.code);
        resolve(old, action, p, draft);
        states.manual(id, draft.next, draft.reason, draft.wake, draft.checked, draft.suspended);
        plans.settle(id);
        plans.intervention(old);
        return id;
    }

    /**
     * 在操作人不是委托人或管理员时检查协作权限。控制者可暂停、恢复或取消，计划协作者只能提交步骤。
     *
     * @param actor 协作者的身份标识
     * @param id 任务编号
     * @param action 请求的操作名
     * @throws IllegalArgumentException 协作角色不允许当前操作
     * @throws SQLException 查询协作者失败
     */
    private void authorizeCollaborator(String actor, long id, String action) throws SQLException {
        var rows = db.rows("SELECT role FROM collaborators WHERE task=? AND actor=?", id, actor);
        var role = rows.isEmpty() ? "" : str(rows.get(0).getAsJsonObject(), "role");
        require((role.equals("control") && Set.of("pause", "resume", "cancel").contains(action))
            || (role.equals("plan") && action.equals("edit")), "无权修改此任务。");
    }

    /**
     * 提交人工交付或请求现场验收。有规则时仍须经过实测，直接交付和周期推进共用 {@link AgentProgress#complete}。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param old 修改前的任务行
     * @param action {@code complete} 或 {@code verify}
     * @param reason 交付依据，实测请求可留空并使用默认说明
     * @throws IllegalArgumentException 缺少所需规则、交付依据或尚有未完成工作
     * @throws AgentStore.Conflict 目标已发生变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    private void deliver(Actor actor, JsonObject old, String action, String reason) throws SQLException {
        long id = num(old, "id");
        boolean measured = progress.verifying(id);
        if (action.equals("verify")) {
            require(measured, "请先设置可实测的验收条件。");
            if (reason.isBlank()) reason = "请求按已设置的条件现场验收。";
        }
        require(!reason.isBlank(), "需要验收依据。");
        db.link(id, actor.chat());
        db.log(id, actor.id(), action, reason, measured ? VERIFYING.code : COMPLETED.code);
        if (measured) progress.verify(id, reason, "");
        else progress.complete(old, reason);
        plans.intervention(old);
    }

    /**
     * 目标变化时校验旧验收规则应当保留、替换还是清空，防止表单无意沿用旧位置和数量。
     *
     * @param old 修改前的任务行
     * @param p 含新目标、规则和 {@code check_policy} 的请求
     * @param web 是否来自须明确选择策略的 Web 面板
     * @throws IllegalArgumentException 策略未知、规则格式无效或提交内容与策略不符
     */
    private void validateChecksEdit(JsonObject old, JsonObject p, boolean web) {
        if (!changedGoal(old, p) || str(old, "checks").equals("[]")) return;
        String decision = str(p, "check_policy");
        var before = JsonParser.parseString(str(old, "checks")).getAsJsonArray();
        var next = AgentRules.parse(p, "checks", false);
        boolean same = next.equals(before);
        switch (decision) {
            case "keep" -> require(next.isEmpty() || same, "保留原条件时不能同时修改规则。");
            case "replace" -> require(!next.isEmpty() && !same, "请更新验收条件，或明确选择保留原条件。");
            case "clear" -> require(next.isEmpty(), "移除自动验收时请清空条件。");
            case "", "auto" -> require(!web && !same, "目标已变化，请明确更新、保留或移除原验收条件。");
            default -> throw new IllegalArgumentException("未知验收条件处理方式。");
        }
    }

    /**
     * 根据任务种类、终态、依赖和待核实情况检查操作前提。对子任务还要核对周期限制和上级离线授权。
     *
     * @param t 修改前的任务行
     * @param action 请求的操作名
     * @param p 调用方提交的参数对象
     * @param own 当前身份是否为委托人或管理员
     * @param web 请求是否来自 Web 面板
     * @throws IllegalArgumentException 任务或其依赖尚不满足操作要求
     * @throws SQLException 核查依赖、祖先或执行回执失败
     */
    private void validateAction(JsonObject t, String action, JsonObject p, boolean own, boolean web) throws SQLException {
        long id = num(t, "id");
        var state = of(t);
        require(!state.terminal(), "已结束的任务不能修改。");
        require(state != WAITING_USER || action.equals("cancel"), "请先回答未决问题，或取消任务。");
        require(!str(t, "kind").equals("chat") || !Set.of("share", "edit", "complete", "verify").contains(action),
            "会话续接只能由原身份继续，可调整唤醒时间或取消。");
        require(num(t, "retired") == 0, "该分支已由新的计划替代。");
        if (action.equals("complete") || action.equals("verify")) {
            require(!plans.incomplete(id) && !plans.missing(id) && str(t, "replan_reason").isEmpty(), "请先处理未完成的子任务和依赖。");
            require(!plans.unsettled(id) && num(t, "checked") == 0, "请先记录现场核实依据，再提交验收。");
            require(Set.of(QUEUED, RUNNING, FAILED).contains(state)
                && !db.rows("SELECT 1 FROM tasks WHERE id=? AND " + AgentQueue.UNLOCKED, id).isEmpty(), "请先恢复任务并满足等待条件。");
        }
        if (action.equals("edit") && own) validateChecksEdit(t, p, web);
        if (action.equals("edit") && own && num(t, "parent") > 0) {
            require(num(p, "repeat_seconds") == 0 && Set.of("once", "").contains(str(p, "schedule")), "子任务不能单独重复。");
            var parent = db.taskRow(num(t, "parent"));
            if (!"1".equals(str(parent, "offline")))
                require(!Set.of("true", "1").contains(str(p, "offline")), "子任务不能扩大父任务的离线授权。");
        }
        if (action.equals("edit") && own && plans.hasChildren(id) && changedGoal(t, p)) {
            require(!plans.unsettled(id) && db.rows(AgentDatabase.DESCENDANTS + """
                SELECT 1 FROM family JOIN tasks t ON t.id=family.id WHERE (t.checked=1 AND t.state!='cancelled')
                OR EXISTS (SELECT 1 FROM executions WHERE task=t.id AND finished IS NULL) LIMIT 1
                """, id).isEmpty(), "子任务尚有未核实的操作，先核实物资去向再改目标。");
        }
        if (state == VERIFYING) require(Set.of("cancel", "pause", "review", "share").contains(action),
            "正在验收。请暂停后再修改。");
    }

    /**
     * 判断是否修改了目标或验收说明，单独改标题不触发旧计划归档。
     *
     * @param before 编辑前的任务行
     * @param p 提交的新任务内容
     * @return 目标或验收说明发生变化时为真
     */
    private static boolean changedGoal(JsonObject before, JsonObject p) {
        return !str(before, "goal").equals(str(p, "goal")) || !str(before, "acceptance").equals(str(p, "acceptance"));
    }

    /** 只在本次事务内存在的修改草稿。请求和依赖检查都结束后再写入最终状态，避免中途先写入排队状态。 */
    private static final class Draft {
        /** 当前拟写入的状态，依赖检查和人工核实可能继续调整它。 */
        AgentTaskState next;
        /** 拟设置的唤醒计划。 */
        AgentWake wake;
        /** 记录到历史及任务行的变更说明。 */
        String reason;
        /** 是否需要人工核实后才能继续提交任务。 */
        boolean checked;
        /** 暂停或复核前保存的等待状态，无需保存时为 {@code null}。 */
        AgentTaskState suspended;
        /** 委托人或管理员编辑的字段，其他操作为 {@code null}。 */
        Details edit;

        /**
         * 从当前记录复制可延续的状态，保留原唤醒时间和核实要求。
         *
         * @param old 修改前的任务行
         * @param reason 写入任务记录的原因
         */
        Draft(JsonObject old, String reason) {
            next = of(old);
            wake = AgentWake.from(old);
            this.reason = reason;
            checked = num(old, "checked") != 0;
            suspended = saved(old);
        }
    }

    /**
     * 将授权后的操作解释为一次修改草稿，并在同一事务中暂存步骤或协作者等关联数据。
     *
     * @param old 修改前的任务行
     * @param actor 当前操作人的身份和会话上下文
     * @param action 请求的操作名
     * @param p 调用方提交的参数对象
     * @param own 当前身份是否为委托人或管理员
     * @param reason 写入任务记录的原因
     * @return 尚待依赖和核实规则修正的目标状态及字段
     * @throws IllegalArgumentException 请求不合法、缺少重试依据或协作权限设置无效
     * @throws SQLException 暂存请求的关联变更失败
     */
    private Draft request(JsonObject old, Actor actor, String action, JsonObject p, boolean own, String reason)
        throws SQLException {
        var draft = new Draft(old, reason);
        long id = num(old, "id");
        switch (action) {
            case "pause" -> {
                draft.next = PAUSED;
                draft.suspended = hold(old);
            }
            case "cancel" -> {
                draft.next = CANCELLED;
                draft.wake = AgentWake.NONE;
            }
            case "wake", "reschedule" -> {
                require(draft.next == WAITING && !draft.checked, "只能调整正在等待的计时器。");
                if (action.equals("wake")) {
                    draft.next = QUEUED;
                    draft.reason = "已手动唤醒。";
                    draft.wake = AgentWake.NONE;
                } else {
                    draft.wake = AgentSchedule.wake(p, db.now(), db.tick());
                    draft.reason = draft.wake.tick() > 0 ? "已改为等待 " + num(p, "seconds") + " 游戏秒。"
                        : "下次唤醒时间改为 " + AgentSchedule.show(draft.wake.millis());
                }
            }
            case "resume", "retry" -> {
                require(Set.of(PAUSED, WAITING, REVIEW, FAILED).contains(draft.next), "当前状态无法恢复。");
                if (draft.checked) require(own && action.equals("retry") && !reason.isEmpty(),
                    "请先核实未确认的操作，再注明核实结果并确认重试。");
                draft.checked = false;
                draft.suspended = null;
                draft.next = afterPause(old, db.now(), db.tick());
                if (draft.next != WAITING) draft.wake = AgentWake.NONE;
            }
            case "review" -> {
                draft.next = REVIEW;
                draft.checked = true;
                draft.suspended = hold(old);
            }
            case "share" -> {
                String member = field(p, "member", 100, true), role = str(p, "role");
                require(Set.of("plan", "control", "none").contains(role), "未知协作权限。");
                db.change("DELETE FROM collaborators WHERE task=? AND actor=?", id, member);
                if (!role.equals("none")) db.change("INSERT INTO collaborators VALUES(?,?,?)", id, member, role);
                draft.reason = member + " · " + role;
                if (draft.next == RUNNING) draft.next = PAUSED;
            }
            case "edit" -> {
                if (own) edit(actor, old, p, draft);
                else {
                    require(p.has("steps"), "只能提交步骤计划。");
                    draft.next = REVIEW;
                    draft.checked = true;
                    draft.suspended = hold(old);
                    draft.reason = "协作者提交了步骤，请委托人核实后继续。";
                }
                if (p.has("steps")) steps(id, p);
            }
            default -> throw new IllegalArgumentException("未知操作。");
        }
        return draft;
    }

    /**
     * 根据表单计算唤醒时间及重复方式，记录目标变化前的验收信息，然后暂存新内容。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param old 修改前的任务行
     * @param p 包含新内容和可选日历设置的请求
     * @param draft 用于保存编辑结果的草稿
     * @throws IllegalArgumentException 任务内容、时间设置或重复方式不合法
     * @throws SQLException 暂存修改或记录目标变更失败
     */
    private void edit(Actor actor, JsonObject old, JsonObject p, Draft draft) throws SQLException {
        long id = num(old, "id");
        var timer = p.has("start_at") || p.has("schedule") ? AgentSchedule.parse(p) : AgentSchedule.from(old);
        draft.wake = editedWake(old, timer, delaySeconds(p, "seconds"), db.now(), db.tick());
        draft.next = initial(flag(p, "paused"), draft.wake);
        long repeat = p.has("repeat_seconds") ? repeat(p) : num(old, "repeat_seconds");
        require(timer.frequency().equals("once") || repeat == 0, "不能设置两种重复方式。");
        if (changedGoal(old, p)) {
            db.log(id, actor.id(), "goal_change", excerpt(str(old, "goal") + "\n" + str(old, "acceptance")),
                excerpt(str(old, "checks")));
        }
        draft.edit = details(p);
        states.edit(id, draft.edit, timer, repeat);
        draft.reason = "已调整目标，继续前重新核对已完成的操作和在途物资。";
    }

    /**
     * 处理暂停、取消、复核对后代的影响，并根据验收规则、前置关系和未完成分支确定最终状态。
     *
     * @param old 修改前的任务行
     * @param action 请求的操作名
     * @param p 调用方提交的参数对象
     * @param draft 直接更新的操作草稿
     * @throws IllegalArgumentException 编辑与当前等待冲突
     * @throws AgentStore.Conflict 关联分支无法修改
     * @throws SQLException 处理子计划或重试设置失败
     */
    private void resolve(JsonObject old, String action, JsonObject p, Draft draft) throws SQLException {
        long id = num(old, "id");
        switch (action) {
            case "cancel" -> {
                plans.stop(id, true, "父任务 #" + id + " 已取消。");
                states.clearPending(id);
            }
            case "pause" -> plans.stop(id, false, "父任务 #" + id + " 已暂停。");
            case "review" -> plans.stop(id, false, "父任务待核实。");
            case "edit" -> {
                plans.stop(id, false, "父任务已调整，先核实现场。");
                if (draft.edit != null) applyEdit(old, p, draft);
            }
            case "resume", "retry" -> {
                if (draft.next != VERIFYING && (action.equals("retry") || of(old) == FAILED)) {
                    boolean verifyFirst = draft.next == QUEUED && progress.verifying(id) && !plans.incomplete(id)
                        && !plans.missing(id) && str(old, "replan_reason").isEmpty();
                    states.resetAttempts(id, verifyFirst);
                    if (verifyFirst) draft.next = VERIFYING;
                }
            }
        }
        if (draft.next == QUEUED) {
            if (plans.missing(id)) draft.next = BLOCKED;
            if (plans.incomplete(id) && str(old, "replan_reason").isEmpty()) draft.next = WAITING_CHILDREN;
        }
    }

    /**
     * 应用目标变更与策略调整。目标改变时归档旧分支并处理原验收规则，保留仍适用的等待，向后代传递优先级和收紧的授权。
     *
     * @param old 修改前的任务行
     * @param p 编辑参数及可选的验收规则处理策略
     * @param draft 已经包含本次编辑字段的草稿
     * @throws IllegalArgumentException 等待或验收尚未结束却指定了新的定时启动
     * @throws AgentStore.Conflict 旧分支无法归档
     * @throws SQLException 应用任务编辑、规则或子计划变更失败
     */
    private void applyEdit(JsonObject old, JsonObject p, Draft draft) throws SQLException {
        long id = num(old, "id");
        var prior = hold(old);
        boolean changed = changedGoal(old, p);
        if (changed) {
            boolean replan = plans.hasChildren(id);
            if (replan) plans.retire(id, "父任务目标已更改，保留旧记录。");
            db.change("UPDATE task_steps SET done=0 WHERE task=?", id);
            boolean keep = str(p, "check_policy").equals("keep");
            states.resetGoal(id, keep ? str(old, "checks") : "[]", prior == WAITING_CONDITION, replan);
            draft.suspended = null;
            if (keep) {
                p = p.deepCopy();
                p.remove("checks");
            }
        }
        flow.policy(id, p);
        boolean verifying = prior == VERIFYING && progress.verifying(id);
        if (prior == VERIFYING && !verifying) draft.suspended = null;
        if (prior == WAITING_CONDITION || (!changed && verifying)
            || (prior == WAITING && !draft.wake.scheduled())) {
            require(!draft.wake.scheduled(), "请先结束当前等待或验收，再改成定时启动。");
            draft.suspended = draft.next.suspended() ? prior : null;
            if (!draft.next.suspended()) draft.next = prior;
        }
        if (draft.edit.offline() != (num(old, "offline") != 0) || draft.edit.priority() != num(old, "priority"))
            states.inherit(id, draft.edit);
    }
}
