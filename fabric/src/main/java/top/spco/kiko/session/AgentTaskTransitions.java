package top.spco.kiko.session;

import com.google.gson.JsonObject;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;

/**
 * 集中处理 {@code tasks} 表的写入，调用方负责授权、选择目标状态及开启事务。
 * <p>常规变更经过 {@link #moveIf}，同步推进版本、撤销旧执行权并释放物资。领取、续租、重启恢复和批量解锁在各自的 SQL 中处理前置条件。
 * <p>保存中间读数、编辑任务字段和刷新父计划快照有不同的版本规则，不能把每次写库都当作一次状态转换。
 */
final class AgentTaskTransitions {
    /** 单次领取或续租的有效时长，单位为毫秒。 */
    private static final long LEASE_MS = 120_000;
    /** 核对编号、版本、令牌、运行状态和租期后，再检查祖先链的 SQL 条件。 */
    private static final String CURRENT_RUN = """
        id=? AND version=? AND token=? AND state='running' AND lease>? AND
        """ + AgentQueue.UNLOCKED;

    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 管理容器中物资预留与扣减的组件。 */
    private final AgentReservations reservations;

    /**
     * 将任务写入与物资预留绑定到同一个存档事务。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param reservations 管理容器中物资预留与扣减的组件
     */
    AgentTaskTransitions(AgentDatabase db, AgentReservations reservations) {
        this.db = db;
        this.reservations = reservations;
    }

    /**
     * 有条件地变更一个未归档、未结束的任务。更新命中后释放预留，取消时同时关闭未决问题。
     * <p>附加 SQL 只允许本类的固定片段。来自用户或模型的数据通过占位符绑定。
     *
     * @param id 任务编号
     * @param next 目标状态，不能为 {@link AgentTaskState#RUNNING}
     * @param guard 附加的固定筛选条件，含开头的 {@code AND} 或为空串
     * @param fields 内部提供的附加赋值片段，不含开头的逗号
     * @param values 与附加赋值占位符顺序一致的参数
     * @return 任务行已更新时为真，未命中时不处理预留和问题
     * @throws IllegalArgumentException 尝试绕过领取进入运行态
     * @throws SQLException 更新任务、释放预留或取消问题失败
     */
    private boolean moveIf(long id, AgentTaskState next, String guard, String fields, Object... values)
        throws SQLException {
        if (next == RUNNING) throw new IllegalArgumentException("只能通过领取操作进入执行态。");
        var args = new ArrayList<Object>(values.length + 3);
        args.add(next.code);
        args.add(db.now());
        Collections.addAll(args, values);
        args.add(id);
        String sql = "UPDATE tasks SET state=?, version=version+1, updated=?, token='', lease=0"
            + (fields.isEmpty() ? "" : ", " + fields)
            + " WHERE id=? AND retired=0 AND state NOT IN ('completed','cancelled')" + guard;
        int changed = db.change(sql, args.toArray());
        if (changed == 0) return false;
        reservations.release(id);
        if (next == CANCELLED) db.cancelQuestions(id);
        return true;
    }

    /**
     * 提交要求成功的状态变更，未命中时中止外层事务。
     *
     * @param id 任务编号
     * @param next 本次操作决定的目标状态
     * @param fields 内部提供的附加赋值片段，不含开头的逗号
     * @param values 按占位符顺序绑定的值
     * @throws AgentStore.Conflict 任务不存在、已归档或已经结束
     * @throws IllegalArgumentException 目标是只能通过领取进入的运行态
     * @throws SQLException 读写当前存档的数据库失败
     */
    private void move(long id, AgentTaskState next, String fields, Object... values) throws SQLException {
        if (!moveIf(id, next, "", fields, values)) throw new Conflict("任务状态已变化，请刷新后再试。");
    }

    // 新建任务。单独委托、会话续接和子计划各有不同的初始约束。
    /**
     * 创建和编辑独立任务时共用的已校验字段。
     *
     * @param title 显示标题
     * @param goal 任务目标
     * @param acceptance 交付验收说明
     * @param priority 优先级，零至三，值越大越优先
     * @param offline 是否允许委托人离线时继续执行
     */
    record Details(String title, String goal, String acceptance, int priority, boolean offline) {}

    /**
     * 创建顶层独立任务并保存计时设置。会话关联、步骤和历史由调用方在同一事务内登记。
     *
     * @param owner 委托人身份标识
     * @param name 委托人的显示名
     * @param chat 原会话编号，零表示无关联会话
     * @param details 经过校验的标题、目标、验收说明和执行设置
     * @param state 按暂停标志和唤醒时间决定的初始状态
     * @param wake 日历或游戏刻唤醒计划
     * @param timer 解析后的日历计划与时区
     * @param repeat 固定重复间隔，单位为秒，零表示不按固定间隔重复
     * @return 新任务的编号
     * @throws SQLException 插入任务或获取编号失败
     */
    long create(String owner, String name, long chat, Details details, AgentTaskState state, AgentWake wake,
                AgentSchedule timer, long repeat) throws SQLException {
        long now = db.now();
        db.change("""
            INSERT INTO tasks(owner,name,chat,title,goal,acceptance,priority,offline,state,wake,wake_tick,created,updated,
                repeat_seconds,start_at,schedule,zone)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, owner, name, chat, details.title, details.goal, details.acceptance, details.priority,
            details.offline ? 1 : 0, state.code, wake.millis(), wake.tick(), now, now, repeat, timer.start(), timer.frequency(), timer.zone());
        return db.lastId();
    }

    /**
     * 为前台首次等待创建续接记录。后续提问或等待复用同一任务编号。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param prompt 最初的用户请求，保存时会截短或省略敏感内容
     * @param state 首次挂起的基础状态
     * @return 新建的会话续接任务编号
     * @throws SQLException 保存会话续接记录失败
     */
    long createChat(Actor actor, String prompt, AgentTaskState state) throws SQLException {
        long now = db.now();
        db.change("""
            INSERT INTO tasks(owner,name,chat,title,goal,acceptance,priority,offline,state,created,updated,kind)
            VALUES(?,?,?,?,?,'回到原会话，按最新要求继续',1,0,?,?,?,'chat')
            """, actor.id(), actor.name(), actor.chat(), "继续对话 #" + actor.chat(), excerpt(prompt), state.code, now, now);
        return db.lastId();
    }

    /**
     * 创建当前计划的子任务，继承委托人、会话、优先级、离线授权和重试设置。
     *
     * @param parent 父任务原始行
     * @param root 整棵任务树的根编号
     * @param node 已校验的节点定义
     * @param state 根据前置任务决定的初始状态
     * @return 新增子任务编号
     * @throws SQLException 保存子任务或获取编号失败
     */
    long createChild(JsonObject parent, long root, AgentPlanDiff.Node node, AgentTaskState state) throws SQLException {
        long now = db.now();
        db.change("""
            INSERT INTO tasks(owner,name,chat,title,goal,acceptance,priority,offline,state,created,updated,
                parent,root_id,depth,node_key,checks,retry_limit,retry_seconds,fallback)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, str(parent, "owner"), str(parent, "name"), num(parent, "chat"),
            node.title(), node.goal(), node.acceptance(), num(parent, "priority"), num(parent, "offline"),
            state.code, now, now, num(parent, "id"), root, num(parent, "depth") + 1,
            node.key(), node.checks(), num(parent, "retry_limit"), num(parent, "retry_seconds"), node.fallback());
        return db.lastId();
    }

    // 只有暴露给调度器的可执行任务能领取，续租不改变版本。
    /**
     * 以一条带版本和可执行性条件的更新领取任务。成功时建立租约、推进版本并清除旧唤醒时间。
     *
     * @param id 任务编号
     * @param version 调用方读取的任务版本
     * @param token 本次领取生成的随机执行令牌
     * @return 恰好一行被更新时为真，竞争失败时为假
     * @throws SQLException 领取任务失败
     */
    boolean claim(long id, long version, String token) throws SQLException {
        long now = db.now();
        return db.change("""
            UPDATE tasks SET state='running',version=version+1,lease=?,token=?,last_run=?,updated=?,wake=0,wake_tick=0
            WHERE id=? AND version=? AND
            """ + AgentQueue.READY, now + LEASE_MS, token, now, now, id, version, now, db.tick()) == 1;
    }

    /**
     * 检查令牌是否仍属于该版本且尚未过期，并确认父链允许执行。
     *
     * @param id 任务编号
     * @param version 调用方读取的任务版本
     * @param token 本次领取生成的随机执行令牌
     * @return 当前执行权仍有效时为真
     * @throws SQLException 核对执行权失败
     */
    boolean valid(long id, long version, String token) throws SQLException {
        return !db.rows("SELECT 1 FROM tasks WHERE " + CURRENT_RUN, id, version, token, db.now()).isEmpty();
    }

    /**
     * 从当前时刻起重新计算租期，既不推进版本，也不恢复过期的执行权。
     *
     * @param id 任务编号
     * @param version 调用方读取的任务版本
     * @param token 本次领取生成的随机执行令牌
     * @return 续租成功时为真，执行权已失效时为假
     * @throws SQLException 更新租期失败
     */
    boolean renew(long id, long version, String token) throws SQLException {
        long now = db.now();
        return db.change("UPDATE tasks SET lease=? WHERE " + CURRENT_RUN,
            now + LEASE_MS, id, version, token, now) == 1;
    }

    /**
     * 恢复中断的步骤并回收无效预留。会话续接和缺少操作回执的任务进入待核实，其他普通任务重新排队。
     *
     * @param restart 启动时为真，接管所有旧执行权。正常调度时为假，只回收已到期的执行权
     * @throws SQLException 恢复执行权或清理预留失败
     */
    void recover(boolean restart) throws SQLException {
        long now = db.now();
        long cutoff = restart ? Long.MAX_VALUE : now;
        if (!db.rows("SELECT 1 FROM tasks WHERE state='running' AND lease<=? LIMIT 1", cutoff).isEmpty()) {
            db.change("""
                UPDATE tasks SET checked=(kind='chat' OR EXISTS(SELECT 1 FROM executions WHERE task=tasks.id AND finished IS NULL)),
                    state=CASE WHEN kind='chat' OR EXISTS(SELECT 1 FROM executions WHERE task=tasks.id AND finished IS NULL)
                    THEN 'review' ELSE 'queued' END,token='',lease=0,reason='执行中断，先核对现场及回执。',updated=?,version=version+1
                WHERE state='running' AND lease<=?
                """, now, cutoff);
        }
        reservations.expire();
    }

    // 会话与普通任务共用的挂起、回答和中断。
    /**
     * 将续接进度和唤醒设置一起写入，普通等待期间不再占有执行权。
     *
     * @param id 任务编号
     * @param state 等待答复或等待时间的状态
     * @param wake 日历或游戏刻唤醒计划
     * @param progress 恢复时需要的进度说明
     * @param reason 写入任务记录的原因
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void suspend(long id, AgentTaskState state, AgentWake wake, String progress, String reason) throws SQLException {
        move(id, state, "wake=?,wake_tick=?,progress=?,reason=?", wake.millis(), wake.tick(), progress, reason);
    }

    /**
     * 按剩余问题数保留等待或回到队列。若任务已离开待答状态，拒绝写入并使本次答复回滚。
     *
     * @param id 任务编号
     * @param pending 是否仍有未回答的问题
     * @throws AgentStore.Conflict 任务已变化或要求人工核实
     * @throws SQLException 读写当前存档的数据库失败
     */
    void answer(long id, boolean pending) throws SQLException {
        if (!moveIf(id, pending ? WAITING_USER : QUEUED, " AND state='waiting_user' AND checked=0",
                "reason=?", pending ? "等待其余问题的回答。" : "已收到全部回答，准备继续。")) {
            throw new Conflict("任务状态已变化，请刷新后再试。");
        }
    }

    /**
     * 将中断的原会话续接标为待核实，避免重复发出答复。
     *
     * @param id 任务编号
     * @param reason 写入任务记录的原因
     * @throws AgentStore.Conflict 记录已结束、已归档或并非会话续接
     * @throws SQLException 读写当前存档的数据库失败
     */
    void interruptChat(long id, String reason) throws SQLException {
        if (!moveIf(id, REVIEW, " AND kind='chat'", "reason=?,checked=1", reason)) {
            throw new Conflict("会话续接已变化。");
        }
    }


    // 人工修改先完成授权和依赖判断，最终状态只提交一次。
    /**
     * 一次写入人工操作的最终状态，包括被暂停遮盖的等待或验收状态。
     *
     * @param id 任务编号
     * @param state 目标任务状态
     * @param reason 写入任务记录的原因
     * @param wake 日历或游戏刻唤醒计划
     * @param checked 是否需要先由人工核实
     * @param suspended 恢复时要还原的状态，没有时为 {@code null}
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void manual(long id, AgentTaskState state, String reason, AgentWake wake, boolean checked, AgentTaskState suspended)
        throws SQLException {
        move(id, state, "reason=?,wake=?,wake_tick=?,checked=?,suspended_state=?", reason, wake.millis(), wake.tick(),
            checked ? 1 : 0, savedCode(suspended));
    }

    /**
     * 暂存编辑后的内容和调度字段。调用方还须在同一事务中调用 {@link #manual} 提交最终状态和版本。
     *
     * @param id 任务编号
     * @param details 经过校验的标题、目标、验收说明和执行设置
     * @param timer 解析后的日历计划与时区
     * @param repeat 固定重复间隔，单位为秒，零表示不按固定间隔重复
     * @throws SQLException 读写当前存档的数据库失败
     */
    void edit(long id, Details details, AgentSchedule timer, long repeat) throws SQLException {
        db.change("""
            UPDATE tasks SET title=?,goal=?,acceptance=?,priority=?,offline=?,
                start_at=?,schedule=?,zone=?,repeat_seconds=? WHERE id=?
            """, details.title, details.goal, details.acceptance, details.priority, details.offline ? 1 : 0,
            timer.start(), timer.frequency(), timer.zone(), repeat, id);
    }

    /**
     * 目标改变后清除旧验收结果、失败上下文和待写经验，并按需要标记重新规划。
     *
     * @param id 任务编号
     * @param checks 仍适用的验收规则数组，空数组表示清除规则
     * @param keepWait 是否保留现场等待条件和截止时间
     * @param replan 旧子树是否已归档且需要重新规划
     * @throws SQLException 读写当前存档的数据库失败
     */
    void resetGoal(long id, String checks, boolean keepWait, boolean replan) throws SQLException {
        db.change("""
            UPDATE tasks SET checks=?,check_result='',failure_kind='',retries=0,pending_lesson='',
                check_stage='',probe_after_tick=0 WHERE id=?
            """, checks, id);
        if (!keepWait) db.change("UPDATE tasks SET wait_result='',conditions='[]',deadline_tick=0 WHERE id=?", id);
        if (replan) {
            db.change("UPDATE tasks SET replan_reason='目标有变，检查旧分支的交付记录后制定剩余计划。',replans=0 WHERE id=?", id);
        }
    }

    /**
     * 将父任务的新优先级应用于未结束的后代。只允许收紧子任务的离线授权。
     *
     * @param parent 父任务编号
     * @param settings 父任务编辑后的执行设置
     * @throws SQLException 读写当前存档的数据库失败
     */
    void inherit(long parent, Details settings) throws SQLException {
        db.change(AgentDatabase.DESCENDANTS + """
            UPDATE tasks SET offline=min(offline,?),priority=?,updated=?,version=version+1
            WHERE id IN (SELECT id FROM family) AND state NOT IN ('completed','cancelled')
            """, parent, settings.offline ? 1 : 0, settings.priority, db.now());
    }

    /**
     * 清除下次采样时间、等待截止时间和待验收的经验，不改动已完成的历史。
     *
     * @param id 任务编号
     * @throws SQLException 读写当前存档的数据库失败
     */
    void clearPending(long id) throws SQLException {
        db.change("UPDATE tasks SET probe_after_tick=0,deadline_tick=0,pending_lesson='' WHERE id=?", id);
    }

    /**
     * 清零重试与自动重排计数，按恢复策略决定是否进入重试前复查。
     *
     * @param id 任务编号
     * @param verifyFirst 是否要求重新检查现场后再尝试执行
     * @throws SQLException 读写当前存档的数据库失败
     */
    void resetAttempts(long id, boolean verifyFirst) throws SQLException {
        db.change("""
            UPDATE tasks SET retries=0,replans=0,failure_kind='',check_stage=?,probe_after_tick=0 WHERE id=?
            """, verifyFirst ? "before_retry" : "", id);
        if (verifyFirst) clearPending(id);
    }

    // 配置、实测和等待。记录中间读数不推进版本，以免无故使编辑表单过期。
    /**
     * 只修改提交了新值的策略字段。验收条件实际发生变化时清除与旧条件关联的读数和重试状态。
     *
     * @param id 任务编号
     * @param limit 自动重试上限，{@code null} 表示沿用
     * @param interval 首次重试间隔秒数，{@code null} 表示沿用
     * @param fallback 备用方案文本，{@code null} 表示沿用
     * @param checks 验收规则数组文本，{@code null} 表示沿用，空数组表示移除
     * @throws SQLException 读写当前存档的数据库失败
     */
    void policy(long id, Integer limit, Integer interval, String fallback, String checks) throws SQLException {
        if (limit != null) db.change("UPDATE tasks SET retry_limit=? WHERE id=?", limit, id);
        if (interval != null) db.change("UPDATE tasks SET retry_seconds=? WHERE id=?", interval, id);
        if (fallback != null) db.change("UPDATE tasks SET fallback=? WHERE id=?", fallback, id);
        if (checks != null) {
            db.change("""
                UPDATE tasks SET checks=?,check_result='',check_stage='',pending_lesson='',retries=0,
                    failure_kind='',probe_after_tick=0,suspended_state=CASE
                    WHEN suspended_state='verifying' AND ?='[]' THEN '' ELSE suspended_state END
                WHERE id=? AND checks!=?
                """, checks, checks, id, checks);
        }
    }

    /**
     * 人工改变验收或重试策略后推进版本。执行中的任务重新排队，以免继续沿用旧策略。
     *
     * @param id 任务编号
     * @param before 修改前的任务状态
     * @throws AgentStore.Conflict 任务已结束或归档
     * @throws SQLException 读写当前存档的数据库失败
     */
    void criteriaChanged(long id, AgentTaskState before) throws SQLException {
        move(id, before == RUNNING ? QUEUED : before, "");
    }

    /**
     * 允许同一执行者首次补充实测规则，保留当前令牌并推进版本。外层事务提交后由 {@link AgentStore#bindChecks} 更新内存中的凭据。
     *
     * @param id 任务编号
     * @param checks 序列化的验收条件数组
     * @throws IllegalArgumentException 任务未在运行、已有规则、处于重排中或属于会话续接
     * @throws SQLException 读写当前存档的数据库失败
     */
    void bindChecks(long id, String checks) throws SQLException {
        int n = db.change("""
            UPDATE tasks SET checks=?,updated=?,version=version+1
            WHERE id=? AND state='running' AND checks='[]' AND kind='task' AND replan_reason=''
            """, checks, db.now(), id);
        require(n == 1, "已经指定验收条件，不可自行替换。");
    }

    /**
     * 安装现场等待并清除旧读数。已暂停的任务保留暂停状态，将条件等待记为恢复目标。
     *
     * @param id 任务编号
     * @param paused 是否保持暂停
     * @param rules 序列化的现场条件数组
     * @param mode 组合方式 {@code all} 或 {@code any}
     * @param deadline 等待截止的游戏刻，零表示不限时
     * @param note 等待原因
     * @param progress 覆盖原进度的文本，{@code null} 时保留原进度
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void waitFor(long id, boolean paused, String rules, String mode, long deadline, String note, String progress)
        throws SQLException {
        move(id, paused ? PAUSED : WAITING_CONDITION, """
            conditions=?,wait_mode=?,deadline_tick=?,probe_after_tick=0,wait_result='',probed_at=0,
            suspended_state=?,wake=0,wake_tick=0,check_stage='',pending_lesson='',reason=?,progress=coalesce(?,progress)
            """, rules, mode, deadline, paused ? WAITING_CONDITION.code : "", note, progress);
    }

    /**
     * 人工解除等待并清空规则和截止时间，明确记录条件未经确认。
     *
     * @param id 任务编号
     * @param next 本次操作决定的目标状态
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void clearWait(long id, AgentTaskState next) throws SQLException {
        move(id, next, """
            suspended_state='',conditions='[]',deadline_tick=0,probe_after_tick=0,wait_result='',
            reason='已手动结束等待，条件未经确认。继续前先核实现场。'
            """);
    }

    /**
     * 保存未满足条件的中间读数和下次采样时间，不推进任务版本。
     *
     * @param id 任务编号
     * @param next 下次允许采样的游戏刻
     * @param now 当前 Unix 毫秒时间戳
     * @param result 序列化的本轮实测报告
     * @throws SQLException 读写当前存档的数据库失败
     */
    void observedWait(long id, long next, long now, String result) throws SQLException {
        db.change("UPDATE tasks SET probe_after_tick=?,probed_at=?,wait_result=? WHERE id=?", next, now, result, id);
    }

    /**
     * 结束现场等待并写入最后一次实测报告。超时转为待核实并保留超时原因。
     *
     * @param id 任务编号
     * @param state 满足条件后的队列或子计划状态，超时时为待核实
     * @param reason 写入任务记录的原因
     * @param result 序列化的本轮实测报告
     * @param now 当前 Unix 毫秒时间戳
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void finishWait(long id, AgentTaskState state, String reason, String result, long now) throws SQLException {
        boolean expired = state == REVIEW;
        move(id, state, "reason=?,wait_result=?,checked=?,probed_at=?,failure_kind=?,probe_after_tick=0,deadline_tick=0",
            reason, result, expired ? 1 : 0, now, expired ? "wait_timeout" : "");
    }

    /**
     * 保存本轮验收读数和实测时间，交付或重试由调用方继续判定。
     *
     * @param id 任务编号
     * @param now 当前 Unix 毫秒时间戳
     * @param result 序列化的本轮验收报告
     * @throws SQLException 读写当前存档的数据库失败
     */
    void observedCheck(long id, long now, String result) throws SQLException {
        db.change("UPDATE tasks SET check_result=?,probed_at=? WHERE id=?", result, now, id);
    }

    /**
     * 进入交付后的实测验收，暂存本轮经验直到通过验收。
     *
     * @param id 任务编号
     * @param progress 申请验收的进度或交付依据
     * @param lesson 待核实的经验摘要，空串表示没有经验
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void verify(long id, String progress, String lesson) throws SQLException {
        move(id, VERIFYING, """
            progress=?,reason='正在按验收条件核对现场。',check_stage='after',
            probe_after_tick=0,deadline_tick=0,wake=0,wake_tick=0,pending_lesson=?
            """, excerpt(progress), excerpt(lesson));
    }

    /**
     * 重试前复查仍有差额时重新排队，清除本次未通过验收的经验。
     *
     * @param id 任务编号
     * @param reason 写入任务记录的原因
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void retryAfterCheck(long id, String reason) throws SQLException {
        move(id, QUEUED, "reason=?,check_stage='',pending_lesson='',probe_after_tick=0", reason);
    }

    /**
     * 保存失败原因和重试预算。实测复查使用采样时间，普通重试使用定时唤醒。
     *
     * @param id 任务编号
     * @param state 失败后决定的等待、验收、失败或待核实状态
     * @param reason 写入任务记录的原因
     * @param kind 失败类别
     * @param tries 已安排的自动重试次数
     * @param stage 下一次验收所处的阶段
     * @param next 下次重试的游戏刻，无重试时为零
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void failure(long id, AgentTaskState state, String reason, String kind, long tries, String stage, long next)
        throws SQLException {
        move(id, state, "reason=?,failure_kind=?,retries=?,check_stage=?,checked=?,probe_after_tick=?,wake=0,wake_tick=?",
            excerpt(reason), kind, tries, stage, state == REVIEW ? 1 : 0,
            state == VERIFYING ? next : 0, state == WAITING ? next : 0);
    }

    /**
     * 持久化普通步骤检查点。有未确认操作时保留核实提示。
     *
     * @param id 任务编号
     * @param state 目标任务状态
     * @param summary 本次步骤的进度摘要
     * @param pending 是否还有未确认的操作
     * @param wake 日历或游戏刻唤醒计划
     * @throws AgentStore.Conflict 任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void checkpoint(long id, AgentTaskState state, String summary, boolean pending, AgentWake wake) throws SQLException {
        move(id, state, "progress=?,reason=?,wake=?,wake_tick=?,checked=?", summary,
            pending ? "存在未确认的操作，请核实后再继续。" : "", wake.millis(), wake.tick(), state == REVIEW ? 1 : 0);
    }

    /**
     * 写入本轮交付结果并清除暂挂、重排和待写经验。安排了下一轮时重置本轮计数。
     *
     * @param row 完成前的任务行
     * @param summary 本次步骤的进度摘要
     * @param wake 下一轮的唤醒计划，单次交付时不安排
     * @return 周期任务返回时间等待，单次任务返回已完成
     * @throws AgentStore.Conflict 任务已结束或归档
     * @throws SQLException 读写当前存档的数据库失败
     */
    AgentTaskState complete(JsonObject row, String summary, AgentWake wake) throws SQLException {
        AgentTaskState target = wake.scheduled() ? WAITING : COMPLETED;
        move(num(row, "id"), target, """
            progress=?,reason='',wake=?,wake_tick=?,checked=0,retries=?,replans=?,failure_kind='',check_stage='',
            probe_after_tick=0,pending_lesson='',replan_reason='',suspended_state=''
            """, summary, wake.millis(), wake.tick(), wake.scheduled() ? 0 : num(row, "retries"), wake.scheduled() ? 0 : num(row, "replans"));
        return target;
    }

    // 子计划共用上述状态变更规则。仅刷新快照、归档和批量解锁不涉及执行权转移。
    /**
     * 提交新子计划，保留适用的暂停和等待状态。人工规划会重置自动重排预算。
     *
     * @param parent 安装前的父任务行
     * @param reason 包含计划规模的说明
     * @param automatic 是否由后台执行者发起
     * @throws AgentStore.Conflict 父任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void plan(JsonObject parent, String reason, boolean automatic) throws SQLException {
        var next = afterPlan(parent);
        var prior = hold(parent);
        move(num(parent, "id"), next, """
            reason=?,replan_reason='',replans=CASE WHEN ?=1 THEN replans ELSE 0 END,suspended_state=?
            """, reason, automatic ? 1 : 0, next == PAUSED && prior != VERIFYING ? savedCode(prior) : "");
    }

    /**
     * 处理上级计划导致的执行权撤销，同时清除旧唤醒时间。
     *
     * @param id 任务编号
     * @param next 本次操作决定的目标状态
     * @param pending 是否还有未确认的操作
     * @param reason 写入任务记录的原因
     * @throws AgentStore.Conflict 分支无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void revoke(long id, AgentTaskState next, boolean pending, String reason) throws SQLException {
        move(id, next, "checked=?,reason=?,wake=0,wake_tick=0", pending ? 1 : 0, reason);
    }

    /**
     * 仅推进版本，让父计划变动前发出的采样结果失效，原等待条件仍保留。
     *
     * @param id 任务编号
     * @throws SQLException 读写当前存档的数据库失败
     */
    void invalidateProbe(long id) throws SQLException {
        db.change("UPDATE tasks SET version=version+1 WHERE id=?", id);
    }

    /**
     * 刷新父任务的更新时间和快照版本，不改变当前状态。
     *
     * @param id 任务编号
     * @throws SQLException 读写当前存档的数据库失败
     */
    void touch(long id) throws SQLException {
        db.change("UPDATE tasks SET version=version+1,updated=? WHERE id=?", db.now(), id);
    }

    /**
     * 归档指定分支及全部未归档后代。调用方先处理仍在运行或待答的分支，历史记录继续保留。
     *
     * @param id 要归档的分支编号，包含该节点本身
     * @throws SQLException 读写当前存档的数据库失败
     */
    void retire(long id) throws SQLException {
        db.change(AgentDatabase.DESCENDANTS + " UPDATE tasks SET retired=1 WHERE id IN (SELECT id FROM family)", id);
        db.change("UPDATE tasks SET retired=1 WHERE id=?", id);
    }

    /**
     * 用户已处理失败分支时，尝试撤销父任务仍未提交的自动重排并归还一次预算。
     *
     * @param parent 父任务编号
     * @return 父状态确实被改回等待子任务时为真
     * @throws SQLException 读写当前存档的数据库失败
     */
    boolean intervention(long parent) throws SQLException {
        return moveIf(parent, WAITING_CHILDREN,
            " AND replan_reason!='' AND state IN ('queued','running') AND checked=0",
            "replan_reason='',replans=max(0,replans-1)");
    }

    /**
     * 定时父任务到期后将控制权交给未完成的子计划。
     *
     * @param id 任务编号
     * @throws AgentStore.Conflict 父任务无法继续修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void startChildren(long id) throws SQLException {
        move(id, WAITING_CHILDREN, "wake=0,wake_tick=0");
    }

    /**
     * 批量解锁本层满足所有依赖的分支，不触碰已归档或主动暂停的分支。
     *
     * @param id 待检查的父任务编号
     * @throws SQLException 读写当前存档的数据库失败
     */
    void unblock(long id) throws SQLException {
        db.change("""
            UPDATE tasks SET state='queued',reason='前置任务已完成。',updated=?,version=version+1
             WHERE parent=? AND retired=0 AND state='blocked' AND NOT EXISTS(
                SELECT 1 FROM task_dependencies d JOIN tasks r ON d.prerequisite=r.id
                WHERE d.task=tasks.id AND (r.state!='completed' OR r.retired=1))
            """, db.now(), id);
    }

    /**
     * 写入父计划汇总。若仍需等待子任务，仅刷新快照和版本，避免再次写入相同状态。
     *
     * @param id 父任务编号
     * @param next 根据子任务结果计算的父状态
     * @param detail 完成比例和待处理事项
     * @param replan 需要重排的原因，无需重排时为空串
     * @param replans 当前已使用的自动重排次数
     * @throws AgentStore.Conflict 父任务需要转移状态但已无法修改
     * @throws SQLException 读写当前存档的数据库失败
     */
    void aggregate(long id, AgentTaskState next, String detail, String replan, long replans) throws SQLException {
        // 父任务仍在等待时只刷新汇总快照，保留旧版的快照版本推进，不重复写入状态和释放预留。
        if (next == WAITING_CHILDREN) {
            db.change("""
                UPDATE tasks SET reason=?,replan_reason=?,replans=?,checked=0,updated=?,version=version+1
                WHERE id=? AND state='waiting_children' AND retired=0
                """, excerpt(detail), excerpt(replan), replans, db.now(), id);
            return;
        }
        move(id, next, "reason=?,replan_reason=?,replans=?,checked=?",
            excerpt(detail), excerpt(replan), replans, next == REVIEW ? 1 : 0);
    }

    /**
     * 标记当前验收纠正阶段已经重排过计划，防止重复提交相同阶段的调整。
     *
     * @param id 任务编号
     * @throws SQLException 读写当前存档的数据库失败
     */
    void correcting(long id) throws SQLException {
        db.change("UPDATE tasks SET check_stage='correcting' WHERE id=?", id);
    }
}
