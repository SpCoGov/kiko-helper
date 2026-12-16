package top.spco.kiko.session;

import com.google.gson.*;
import java.sql.SQLException;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;

/** 将同一父任务下的分支作为有向无环图管理。安装或更新子计划后沿祖先链汇总，避免遍历其他根任务。 */
final class AgentPlans {
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 统一更新任务版本、执行权和状态的写入组件。 */
    private final AgentTaskTransitions states;

    /**
     * 将依赖查询、任务状态变更和执行历史绑定到同一事务。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param states 统一更新任务版本、执行权和状态的写入组件
     */
    AgentPlans(AgentDatabase db, AgentTaskTransitions states) {
        this.db = db;
        this.states = states;
    }

    /** 依次限制任务树深度、每棵树的活跃计划规模及每个父任务的自动重排次数。 */
    static final int MAX_DEPTH = 4, MAX_TREE = 64, MAX_REPLANS = 2;

    /**
     * 检查任务是否仍有未归档的直接子任务。
     *
     * @param id 任务编号
     * @return 存在子任务时为真，已完成但未归档的节点也计入
     * @throws SQLException 查询子计划失败
     */
    boolean hasChildren(long id) throws SQLException {
        return !db.rows("SELECT 1 FROM tasks WHERE parent=? AND retired=0 LIMIT 1", id).isEmpty();
    }

    /**
     * 判断当前子计划中是否有尚未完成的分支。取消的分支也不能视作已经交付。
     *
     * @param id 任务编号
     * @return 存在未归档且未完成的直接子任务时为真
     * @throws SQLException 查询分支状态失败
     */
    boolean incomplete(long id) throws SQLException {
        return !db.rows("SELECT 1 FROM tasks WHERE parent=? AND retired=0 AND state!='completed' LIMIT 1", id).isEmpty();
    }

    /**
     * 检查指定任务是否仍受同层前置分支阻塞。
     *
     * @param id 任务编号
     * @return 有前置任务未完成或已归档时为真
     * @throws SQLException 查询前置关系失败
     */
    boolean missing(long id) throws SQLException {
        return !db.rows("""
            SELECT 1 FROM task_dependencies d JOIN tasks r ON r.id=d.prerequisite
            WHERE d.task=? AND (r.state!='completed' OR r.retired=1) LIMIT 1
            """, id).isEmpty();
    }

    /**
     * 将新计划和当前子树比对，归档被替代的分支，再按依赖关系创建节点。
     * <p>调用方在同一事务内应用整张图。已完成的工作和可复用的子树保留原编号，任一检查失败时整次变更回滚。
     *
     * @param parent 父任务的原始行
     * @param request 包含子任务节点和可选原因的计划请求
     * @param by 写入执行历史的操作人标识
     * @param automatic 是否由执行者自动规划，自动重排不允许覆盖运行中的后代
     * @throws IllegalArgumentException 计划无效、超过树规模或存在待回答与待核实的工作
     * @throws AgentStore.Conflict 写入时相关任务状态已变化
     * @throws SQLException 读取或应用依赖图失败
     */
    void install(JsonObject parent, JsonObject request, String by, boolean automatic) throws SQLException {
        long id = num(parent, "id");
        require(str(parent, "kind").equals("task"), "会话续接不能拆分，独立项目请创建长期任务。");
        require(num(parent, "depth") < MAX_DEPTH, "子任务过深，请改为同层依赖。");
        require(num(parent, "checked") == 0 && !unsettled(id), "有未确认的操作，先核实再调整计划。");
        String reason = field(request, "reason", 500, false);
        var edges = db.rows("""
            SELECT t.node_key,r.node_key prerequisite FROM task_dependencies d
            JOIN tasks t ON d.task=t.id JOIN tasks r ON d.prerequisite=r.id
            WHERE t.parent=? AND t.retired=0
            """, id);
        var original = db.rows("SELECT * FROM tasks WHERE parent=? AND retired=0", id);
        var diff = AgentPlanDiff.compare(request, original, edges, automatic);
        var ids = new LinkedHashMap<>(diff.retained());
        var nodes = diff.additions();
        if (!original.isEmpty()) {
            require(db.rows(AgentDatabase.DESCENDANTS + """
                SELECT 1 FROM family f JOIN tasks t ON t.id=f.id
                WHERE t.state IN ('waiting_user','review') OR (t.checked=1 AND t.state!='cancelled')
                   OR (t.state='running' AND ?=1) OR EXISTS(
                      SELECT 1 FROM executions WHERE task=f.id AND finished IS NULL)
                LIMIT 1
                """, id, automatic ? 1 : 0).isEmpty(), "请先处理正在执行、待答复或待核实的子任务。");
            retireExcept(id, "已由新计划替代", new HashSet<>(ids.values()));
        }
        long root = num(parent, "root_id") == 0 ? id : num(parent, "root_id");
        require(1 + num(db.one("SELECT count(*) n FROM tasks WHERE root_id=? AND retired=0", root), "n") + nodes.size() <= MAX_TREE,
            "当前任务树超过 " + MAX_TREE + " 个节点。");
        for (var n : nodes.values()) {
            boolean ready = diff.completed().containsAll(n.requires());
            var initial = ready ? QUEUED : BLOCKED;
            long child = states.createChild(parent, root, n, initial);
            ids.put(n.key(), child);
            db.link(child, num(parent, "chat"));
            db.log(child, by, "create", "来自任务 #" + id + " · " + n.key(), initial.code);
        }
        for (var n : nodes.values()) for (String dep : n.requires())
            db.change("INSERT INTO task_dependencies VALUES(?,?)", ids.get(n.key()), ids.get(dep));
        states.plan(parent, "计划包含 " + ids.size() + " 项，保留已完成 " + diff.completed().size() + " 项。" + reason, automatic);
        db.log(id, by, "plan", reason.isBlank() ? "安排子任务" : reason, ids.toString());
        settle(id);
    }

    /**
     * 查找已经登记意图但尚无回执的执行记录。
     *
     * @param id 任务编号
     * @return 至少存在一项未确认操作时为真
     * @throws SQLException 查询执行历史失败
     */
    boolean unsettled(long id) throws SQLException {
        return !db.rows("SELECT 1 FROM executions WHERE task=? AND finished IS NULL LIMIT 1", id).isEmpty();
    }

    /**
     * 因上级变更撤销一个分支的执行权。未被取消的分支有未确认操作时转入待核实，否则重新排队。
     *
     * @param id 任务编号
     * @param why 写入受影响分支的原因
     * @param cancel 是否终止该分支
     * @throws AgentStore.Conflict 分支已不允许修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    private void revoke(long id, String why, boolean cancel) throws SQLException {
        boolean pending = unsettled(id);
        var next = cancel ? CANCELLED : pending ? REVIEW : QUEUED;
        states.revoke(id, next, pending, why);
        db.log(id, SELF, "parent", why, next.code);
    }

    /**
     * 处理指定父任务的后代，不修改父任务本身。取消会终止未结束的分支，暂停或编辑只撤销执行权并使旧采样失效。
     *
     * @param parent 父任务编号
     * @param cancel 是否取消所有尚未结束的后代
     * @param why 写入受影响分支的原因
     * @throws AgentStore.Conflict 后代状态已变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    void stop(long parent, boolean cancel, String why) throws SQLException {
        for (var e : db.rows(AgentDatabase.DESCENDANTS + " SELECT t.id,t.state FROM tasks t JOIN family f ON f.id=t.id", parent)) {
            var row = e.getAsJsonObject();
            var state = of(row);
            if (!cancel && (state == WAITING_CONDITION || state == VERIFYING)) {
                states.invalidateProbe(num(row, "id"));
            } else if (!state.terminal() && (state == RUNNING || cancel)) {
                revoke(num(row, "id"), why, cancel);
            }
        }
    }

    /**
     * 归档该父任务的全部当前子树。保留编号、操作意图、回执和进度供事后查询。
     *
     * @param parent 父任务编号
     * @param why 写入受影响分支的原因
     * @throws AgentStore.Conflict 待归档分支已变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    void retire(long parent, String why) throws SQLException {
        retireExcept(parent, why, Set.of());
    }

    /**
     * 保留指定的直接子任务及其整棵子树，撤销并归档其他分支。
     *
     * @param parent 父任务编号
     * @param why 写入受影响分支的原因
     * @param keep 要原样保留的直接子任务编号集合
     * @throws AgentStore.Conflict 待归档分支已变化
     * @throws SQLException 读写当前存档的数据库失败
     */
    private void retireExcept(long parent, String why, Set<Long> keep) throws SQLException {
        for (var e : db.rows("SELECT id,state FROM tasks WHERE parent=? AND retired=0", parent)) {
            var child = e.getAsJsonObject();
            long id = num(child, "id");
            if (keep.contains(id)) continue;
            stop(id, true, why);
            if (!of(child).terminal()) revoke(id, why, true);
            states.retire(id);
        }
    }

    /**
     * 用户处理失败分支后，尝试撤销父任务尚未提交的自动重排，避免覆盖用户决定。
     *
     * @param prior 人工处置前的子任务行
     * @throws IllegalArgumentException 上级任务存在未核实的操作，应回滚本次变更
     * @throws SQLException 读取或撤销父计划重排失败
     */
    void intervention(JsonObject prior) throws SQLException {
        long id = num(prior, "id"), parent = num(prior, "parent");
        if (parent == 0 || of(prior) != FAILED) return;
        var current = db.one("SELECT state FROM tasks WHERE id=?", id);
        if (of(current) == FAILED) return;
        if (!states.intervention(parent)) return;
        require(!unsettled(parent), "上级任务有未核实操作，请先核实。");
        db.log(parent, SELF, "replan", "用户已处理子任务 #" + id + "，停止本次自动重排。", "waiting_children");
        settle(parent);
    }

    /**
     * 将已到唤醒时间且仍有未完成分支的父任务转为等待子任务。每轮最多处理 32 项。
     *
     * @throws AgentStore.Conflict 选中的父任务已不允许修改
     * @throws SQLException 扫描或启动到期计划失败
     */
    void startDue() throws SQLException {
        var list = db.rows("""
            SELECT id FROM tasks WHERE state='waiting' AND %s AND checked=0
            AND %s
            AND EXISTS(SELECT 1 FROM tasks c WHERE c.parent=tasks.id AND c.retired=0 AND c.state!='completed')
            AND replan_reason=''
            ORDER BY id LIMIT 32
            """.formatted(AgentQueue.DUE, AgentQueue.UNLOCKED), db.now(), db.tick());
        for (var e : list) {
            long id = num(e.getAsJsonObject(), "id");
            states.startChildren(id);
            settle(id);
        }
    }

    /**
     * 从变动节点开始沿祖先链刷新汇总和版本。遇到已归档的分支时停止，正在执行的祖先需重新读取子计划。
     *
     * @param id 本次发生变化的任务编号
     * @throws AgentStore.Conflict 相关分支无法继续修改
     * @throws SQLException 读取父链或写入汇总失败
     */
    void settle(long id) throws SQLException {
        for (int depth = 0; id > 0 && depth <= MAX_DEPTH; depth++) {
            var row = db.one("SELECT parent,state,retired,replans FROM tasks WHERE id=?", id);
            if (num(row, "retired") != 0) return;
            var state = of(row);
            if (state == WAITING_CHILDREN) advance(id, num(row, "replans"));
            else if (depth > 0 && !state.terminal()) {
                // 父任务表单持有整份子计划的快照。暂停、定时和条件等待也必须拒绝过期快照。
                if (state == RUNNING) revoke(id, "子任务已变化，重新读取计划。", false);
                else states.touch(id);
            }
            id = num(row, "parent");
        }
    }

    /**
     * 解锁依赖已满足的子任务并汇总本层进度。全部完成后父任务重新排队检查总目标。
     * <p>只剩失败和受阻节点时按预算决定自动重排或待核实。暂停、取消和待核实的节点保留给用户处理。
     *
     * @param id 等待子任务的父编号
     * @param replans 该父任务已经使用的自动重排次数
     * @throws AgentStore.Conflict 父任务无法继续修改
     * @throws SQLException 更新依赖或汇总状态失败
     */
    private void advance(long id, long replans) throws SQLException {
        states.unblock(id);
        var list = db.rows("""
            SELECT id,state,title,reason,EXISTS(SELECT 1 FROM task_dependencies d JOIN tasks r ON r.id=d.prerequisite
                WHERE d.task=tasks.id AND (r.state!='completed' OR r.retired=1)) AS missing
            FROM tasks WHERE parent=? AND retired=0
            """, id);
        if (list.isEmpty()) return;
        int done = 0, blocked = 0, failed = 0;
        String problem = "";
        for (var e : list) {
            var t = e.getAsJsonObject();
            var state = of(t);
            if (num(t, "missing") != 0 && !state.suspended() && state != CANCELLED && state != WAITING_USER) {
                blocked++;
                continue;
            }
            switch (state) {
                case COMPLETED -> done++;
                case BLOCKED -> blocked++;
                case FAILED -> {
                    failed++;
                    problem = "子任务 #" + num(t, "id") + " " + str(t, "title") + " 失败。" + str(t, "reason");
                }
                case CANCELLED, REVIEW, PAUSED -> problem = "请处理子任务 #" + num(t, "id") + " 的状态或调整计划。";
            }
        }
        String detail = "子任务 " + done + "/" + list.size() + "，还剩 " + (list.size() - done) + " 项。";
        var next = WAITING_CHILDREN;
        String replan = "";
        if (done == list.size()) {
            next = QUEUED;
            detail += "全部分支已完成，准备核对总目标。";
            db.log(id, SELF, "children", detail, next.code);
        } else if (failed > 0 && done + blocked + failed == list.size()) {
            if (replans >= MAX_REPLANS) {
                next = REVIEW;
                detail += "已达自动重排上限。" + problem;
            } else {
                replan = problem + " 保留已完成的工作，调整剩余计划。";
                next = QUEUED;
                detail += replan;
                replans++;
            }
            db.log(id, SELF, "replan", detail, next.code);
        } else if (!problem.isEmpty()) detail += problem;
        states.aggregate(id, next, detail, replan, replans);
    }
}
