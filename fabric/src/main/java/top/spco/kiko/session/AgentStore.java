package top.spco.kiko.session;

import com.google.gson.*;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 管理一个世界的任务、会话续接和长期记忆。游戏命令、Web 面板和后台执行器共用这个实例。
 * <p>同一存档的操作在实例锁内串行执行。涉及多张表的修改由同一事务提交，模型请求、游戏刻和玩家输入在锁外等待。
 * <p>外部调用使用 {@link #call}。后台先通过 {@link #claim} 领取步骤，写回时必须仍持有有效的 {@link Run}。任务表的写入集中在 {@link AgentTaskTransitions}。
 */
public final class AgentStore implements AutoCloseable {
    /** Kiko 自主事件、机器人自身记忆和未指定委托人的 Web 新任务所用的身份。 */
    public static final String SELF = "kiko:events";
    /** 归属于当前世界的共享记忆所用的身份。 */
    public static final String WORLD = "world";

    /** 识别常见的密钥、密码和登录码格式，用于拒绝敏感字段或省略日志内容。 */
    private static final Pattern SECRET = Pattern.compile("(?i)(?:api[_-]?key|password|passwd|token|密码|登录码|密钥)\\s*[:=：]|\\bsk-[a-zA-Z0-9_-]{12,}|bearer\\s+\\S+");

    /**
     * 一次请求的身份快照。归属按稳定标识判断，相同用户在不同对话中仍使用同一身份。
     *
     * @param id 玩家、桥接用户或系统的稳定标识
     * @param name 显示名，缺失时使用标识
     * @param chat 会话编号，无会话时为零
     * @param turn 产生本次操作的对话轮次编号，无对应轮次时为零
     * @param admin 调用入口已经核实的管理员权限
     */
    public record Actor(String id, String name, long chat, long turn, boolean admin) {
        /**
         * 创建操作人快照并为缺失的显示名提供回退值。
         *
         * @param id 非空身份标识
         * @param name 可为空的显示名
         * @param chat 所属会话编号
         * @param turn 来源轮次编号
         * @param admin 已核实的管理员权限
         * @throws IllegalArgumentException 身份标识为空或只含空白
         */
        public Actor {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("缺少执行身份");
            if (name == null || name.isBlank()) name = id;
        }

        /**
         * 为已通过管理面板鉴权的请求创建管理员身份。
         *
         * @return 没有绑定玩家会话的 Web 管理员
         */
        public static Actor web() {
            return new Actor("web:admin", "Web 管理员", 0, 0, true);
        }
    }

    /**
     * 标识一次成功领取的任务步骤。实例持有执行令牌，不能仅凭任务编号重建。
     * <p>首次补充验收规则成功后由 {@link AgentStore#bindChecks} 同步版本。其他执行者或人工变更可使本凭据失效，写回前须重新检查。
     */
    public static final class Run {
        /** 领取到的任务编号。 */
        private final long task;
        /** 仅供存储层核验的随机令牌，以及该任务的委托人标识。 */
        private final String token, owner;
        /** 最近一次成功提交后该执行者持有的任务版本。 */
        private volatile long version;

        /**
         * 记录领取结果，仅在成功写入执行权后调用。
         *
         * @param task 任务编号
         * @param token 本次领取生成的随机执行令牌
         * @param owner 委托人身份标识
         * @param version 领取后生效的任务版本
         */
        private Run(long task, String token, String owner, long version) {
            this.task = task;
            this.token = token;
            this.owner = owner;
            this.version = version;
        }

        /**
         * 取得本步骤所对应的任务。
         *
         * @return 任务编号
         */
        public long task() {
            return task;
        }

        /**
         * 取得本执行者持有的版本。要判断当前是否还能写入，请使用 {@link AgentStore#valid}。
         *
         * @return 领取时或补充验收规则后的版本号
         */
        public long version() {
            return version;
        }

        /**
         * 取得任务的归属身份。
         *
         * @return 委托人的稳定标识
         */
        public String owner() {
            return owner;
        }
    }

    /** 表示请求所依据的记录或执行权已失效，或同一记录已存在。调用方应获取最新快照再决定是否重试。 */
    public static class Conflict extends IllegalStateException {
        /**
         * 创建可反馈给调用方的冲突提示。
         *
         * @param message 冲突原因以及建议的后续操作
         */
        public Conflict(String message) {
            super(message);
        }
    }

    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;
    /** 管理容器中物资预留与扣减的组件。 */
    private final AgentReservations reservations;
    /** 与任务共用事务的长期记忆组件。 */
    private final AgentMemories memories;
    /** 统一更新任务版本、执行权和状态的写入组件。 */
    private final AgentTaskTransitions states;
    /** 检查依赖并向上汇总子任务进度的计划组件。 */
    private final AgentPlans plans;
    /** 生成任务和问题快照的查询组件。 */
    private final AgentQueries queries;
    /** 处理执行进度、失败与交付的组件。 */
    private final AgentProgress progress;
    /** 处理等待条件和验收规则的组件。 */
    private final AgentFlow flow;
    /** 校验手工操作并计算目标状态的编辑组件。 */
    private final AgentTaskEditor editor;
    /** 处理用户答复和原会话续接的组件。 */
    private final AgentContinuations continuations;

    /**
     * 使用系统时间和游戏时钟打开存档。自动补齐旧库字段，并在同一启动事务中恢复上次中断的执行。
     * <p>每个世界应复用一个实例。重新打开会按重启处理仍在运行的步骤。
     *
     * @param path 当前世界的 SQLite 任务库文件路径
     * @param gameClock 当前存档的主世界累计游戏刻，打开时须已加载
     * @throws SQLException 打开、初始化或恢复任务库失败
     */
    public AgentStore(Path path, LongSupplier gameClock) throws SQLException {
        this(path, System::currentTimeMillis, gameClock);
    }

    /**
     * 使用指定时钟打开存档，方便在测试中重现定时、租约到期和重启恢复。
     *
     * @param path 当前世界的 SQLite 任务库文件路径
     * @param clock 提供 Unix 毫秒时间戳的时钟
     * @param gameClock 提供主世界累计游戏刻的时钟
     * @throws SQLException 打开数据库、迁移表结构或恢复执行权失败
     */
    AgentStore(Path path, LongSupplier clock, LongSupplier gameClock) throws SQLException {
        db = new AgentDatabase(path, clock, gameClock);
        try {
            reservations = new AgentReservations(db);
            memories = new AgentMemories(db);
            states = new AgentTaskTransitions(db, reservations);
            plans = new AgentPlans(db, states);
            queries = new AgentQueries(db);
            progress = new AgentProgress(db, states, plans, memories);
            flow = new AgentFlow(db, states, plans, progress);
            editor = new AgentTaskEditor(db, states, plans, flow, progress);
            continuations = new AgentContinuations(db, states, plans, flow, memories, queries);
            db.transaction(() -> {
                AgentSchema.migrate(db);
                states.recover(true);
                return null;
            });
        } catch (SQLException | RuntimeException | Error ex) {
            try {
                db.close();
            } catch (SQLException failure) {
                ex.addSuppressed(failure);
            }
            throw ex;
        }
    }

    /**
     * 关闭当前存档的连接。调用方须先结束使用此实例的后台工作。
     *
     * @throws SQLException 关闭数据库连接失败
     */
    @Override public synchronized void close() throws SQLException {
        db.close();
    }

    /**
     * 在一次事务中处理任务、问题或记忆请求，并返回本次操作的结果。
     * <p>读取列表可用 {@code tasks} 或 {@code memories}，读取详情可用 {@code task}、{@code question} 或 {@code memory}。编辑时应回传最新快照中的 {@code id} 和 {@code version}。
     * <p>例如选择 {@code answer} 并设置 {@code scope=remember} 时，记忆修订、问题答复与任务唤醒会一起提交或回滚。
     *
     * @param actor 经入口验证的身份和当前会话
     * @param action 操作名，例如 {@code create}、{@code pause} 或 {@code answer}
     * @param p 请求字段，具体字段取决于操作
     * @return 查询分页、记录快照或操作结果，具体结构取决于操作
     * @throws IllegalArgumentException 操作名、字段、权限或当前任务状态不符合要求
     * @throws AgentStore.Conflict 版本已过期、问题已处理或出现重复记录
     * @throws SQLException 读写或提交任务库失败
     */
    public synchronized JsonObject call(Actor actor, String action, JsonObject p) throws SQLException {
        return db.transaction(() -> switch (action) {
            case "tasks", "memories" -> queries.search(actor, p, action.equals("tasks"));
            case "task" -> queries.task(num(p, "id"));
            case "memory" -> memories.memory(num(p, "id"));
            case "create" -> queries.task(editor.create(actor, p));
            case "plan", "criteria", "condition" -> queries.task(flow.configure(actor, action, p));
            case "answer" -> queries.task(continuations.answer(actor, p));
            case "question" -> queries.question(num(p, "id"));
            case "edit", "pause", "resume", "cancel", "link", "share", "review", "complete", "verify",
                "retry", "wake", "reschedule" -> queries.task(editor.modify(actor, action, p));
            case "remember", "correct", "forget", "confirm" -> memories.remember(actor, action, p);
            default -> throw new IllegalArgumentException("未知的任务或记忆操作。");
        });
    }

    /**
     * 记录身份最近使用的有效名称，供按名称查询任务和记忆。名称变化不会改变记录归属。
     *
     * @param owner 玩家或外部用户的稳定标识
     * @param name 当前显示名，空值和与标识相同的名称会被忽略
     * @throws SQLException 更新名称索引失败
     */
    public synchronized void identity(String owner, String name) throws SQLException {
        db.identity(owner, name);
    }

    /**
     * 为当前轮次准备背景资料。自动召回仅包含本人的未完成任务、当前会话的答复以及适用的本人、机器人和世界记忆。
     * <p>返回值应作为参考资料传给模型，不授予新的操作权限。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param prompt 用于评估记忆相关性的当前输入
     * @return 带有资料来源提示的上下文，无相关内容时返回空串
     * @throws SQLException 读取任务、答复或记忆失败
     */
    public synchronized String recall(Actor actor, String prompt) throws SQLException {
        return memories.recall(actor, prompt);
    }

    /**
     * 列出仍需答复的问题，按问题编号从小到大排列。
     *
     * @param owner 委托人标识，{@code *} 表示所有人
     * @return 最多 50 条带任务版本和选项的问题
     * @throws SQLException 查询待答问题失败
     */
    synchronized JsonArray pending(String owner) throws SQLException {
        return queries.pending(owner);
    }

    /**
     * 按是否需要用户回答选择提问或定时等待。条件等待请使用带工具名的重载。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param run 后台执行凭据，前台首次挂起时为 {@code null}
     * @param original 前台任务的原始请求
     * @param asking 为真时提问，为假时按时间等待
     * @param args 进度及问题或唤醒设置
     * @return 挂起后的任务快照
     * @throws IllegalArgumentException 会话、身份或等待参数不符合要求
     * @throws AgentStore.Conflict 后台执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized JsonObject suspend(Actor actor, Run run, String original, boolean asking, JsonObject args) throws SQLException {
        return suspend(actor, run, original, asking ? "ask_user" : "wait_for", args);
    }

    /**
     * 挂起当前步骤，或为前台对话新建可恢复的记录。等待期间释放执行权和物资预留。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param run 当前执行凭据，前台首次挂起时为 {@code null}
     * @param original 首次挂起前的用户请求
     * @param tool {@code ask_user}、{@code wait_for} 或 {@code wait_until}
     * @param args 包含进度及相应问题、定时或条件的工具参数
     * @return 包含等待状态和已登记问题的任务快照
     * @throws IllegalArgumentException 身份不符、参数无效或存在未核实的操作
     * @throws AgentStore.Conflict 后台执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized JsonObject suspend(Actor actor, Run run, String original, String tool, JsonObject args) throws SQLException {
        return db.transaction(() -> {
            if (run != null) check(run);
            return queries.task(continuations.suspend(actor, run, original, tool, args));
        });
    }

    /**
     * 在验证执行权后构造恢复原会话的提示，包含等待前进度及已回答的问题。
     *
     * @param run 当前步骤的执行凭据
     * @return 仅用于原委托人原会话的提示文本
     * @throws IllegalArgumentException 任务不是会话续接记录
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized String continuation(Run run) throws SQLException {
        check(run);
        return continuations.continuation(run);
    }

    /**
     * 为已领取的步骤加载精简快照，隔离上一周期的历史确认。
     *
     * @param run 当前步骤的执行凭据
     * @return 裁剪后的执行上下文，修改它不会写回数据库
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized JsonObject executionTask(Run run) throws SQLException {
        check(run);
        return queries.executionTask(run);
    }

    /**
     * 领取前回收过期的执行权和预留，并推进已到期且仍有未完成分支的父任务。
     *
     * @throws SQLException 恢复执行权或推进定时计划失败
     */
    private void prepareQueue() throws SQLException {
        db.transaction(() -> {
            states.recover(false);
            plans.startDue();
            return null;
        });
    }

    /**
     * 查询常规轮询之间需要调度的目标游戏刻。
     * @return 最近的未来目标刻，没有时为 {@link Long#MAX_VALUE}
     * @throws SQLException 读取调度时间失败
     */
    synchronized long nextTick() throws SQLException {
        return AgentQueue.nextTick(db);
    }

    /**
     * 读取后台等待原因，供状态面板展示。
     *
     * @return 验收、现场等待、计时、提问或空闲的中文提示
     * @throws SQLException 查询队列状态失败
     */
    synchronized String waitingStatus() throws SQLException {
        return AgentQueue.waitingStatus(db);
    }

    /**
     * 刷新队列并查看候选任务。该列表尚未经过在线身份过滤，也不会持有执行权。
     *
     * @return 按优先级和上次执行时间排序的前 32 个候选项
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized JsonArray eligible() throws SQLException {
        prepareQueue();
        return AgentQueue.head(db);
    }

    /**
     * 按当前可用身份选择一个候选任务。选择与领取之间可能有其他请求提交，必须再调用 {@link #claim}。
     *
     * @param audience 包含在线身份、忙碌任务和上次执行人的调度快照
     * @return 含编号和版本的候选快照，无合适任务时为 {@code null}
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized JsonObject select(AgentQueue.Audience audience) throws SQLException {
        prepareQueue();
        return AgentQueue.select(db, audience);
    }

    /**
     * 判断是否存在满足队列条件的任务，不检查委托人的在线状态。
     *
     * @return 有候选任务时为真
     * @throws SQLException 读取队列失败
     */
    synchronized boolean pendingExecution() throws SQLException {
        return AgentQueue.pending(db);
    }

    /**
     * 按编号和版本原子领取任务，同时记录执行历史并刷新父计划。
     *
     * @param id 任务编号
     * @param version 调用方读取的任务版本
     * @return 本次执行凭据，版本不符或任务已不可领取时返回 {@code null}
     * @throws SQLException 领取、记录历史或汇总计划失败
     */
    synchronized Run claim(long id, long version) throws SQLException {
        return db.transaction(() -> {
            String token = UUID.randomUUID().toString();
            if (!states.claim(id, version, token)) return null;
            String owner = db.taskOwner(id);
            db.log(id, SELF, "claim", "领取执行步骤", AgentTaskState.RUNNING.code);
            plans.settle(id);
            return new Run(id, token, owner, version + 1);
        });
    }

    /**
     * 核对版本、令牌、租期和整条祖先链，不延长租期。
     *
     * @param r 当前步骤的执行凭据
     * @return 凭据仍可用于该步骤时为真
     * @throws SQLException 核验执行权失败
     */
    synchronized boolean valid(Run r) throws SQLException {
        return states.valid(r.task, r.version, r.token);
    }

    /**
     * 仅在执行权仍有效时延长租期，不改变任务版本。
     *
     * @param r 当前步骤的执行凭据
     * @return 续租成功时为真，失败时执行者应停止本步骤
     * @throws SQLException 更新租约失败
     */
    synchronized boolean renew(Run r) throws SQLException {
        return states.renew(r.task, r.version, r.token);
    }

    /**
     * 要求执行权仍然有效。需要把检查和多项写入一起提交时使用 {@link #withRun}。
     *
     * @param r 当前步骤的执行凭据
     * @throws AgentStore.Conflict 任务已被修改、租约过期或上级计划已暂停
     * @throws SQLException 查询执行权失败
     */
    synchronized void check(Run r) throws SQLException {
        if (!valid(r)) throw new Conflict("执行权已失效，停止当前步骤。");
    }

    /**
     * 执行会改变游戏世界的工具前先登记操作意图。直到 {@link #receipt} 写入结果之前，中断恢复会要求核实该操作。
     *
     * @param r 当前步骤的执行凭据
     * @param tool 工具名
     * @param args 工具参数文本，写入前会截短或省略敏感内容
     * @return 待回填的执行记录编号
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 登记操作意图失败
     */
    synchronized long intent(Run r, String tool, String args) throws SQLException {
        check(r);
        return db.log(r.task(), SELF, tool, excerpt(args), null);
    }

    /**
     * 回填操作结果。即使原步骤已失去执行权，迟到的回执仍可关闭原记录，已完成的记录不会被覆盖。
     *
     * @param entry {@link #intent} 返回的执行记录编号
     * @param result 工具实际返回的结果
     * @throws SQLException 更新回执失败
     */
    synchronized void receipt(long entry, String result) throws SQLException {
        db.receipt(entry, excerpt(result));
    }

    /**
     * 将只读工具调用及结果作为一条已完成的记录保存。
     *
     * @param r 当前步骤的执行凭据
     * @param tool 工具名
     * @param args 工具参数文本
     * @param result 实测或查询结果
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 保存观察结果失败
     */
    synchronized void observation(Run r, String tool, String args, String result) throws SQLException {
        check(r);
        db.log(r.task(), SELF, tool, excerpt(args), excerpt(result));
    }

    /**
     * 将执行权检查和后续写入放入同一事务，避免在检查通过后提交过期步骤。
     *
     * @param <T> 操作的返回类型
     * @param run 当前步骤的执行凭据
     * @param work 在当前连接上执行的操作
     * @return 事务成功提交后的操作结果
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 执行操作或提交事务失败
     */
    private <T> T withRun(Run run, AgentDatabase.Work<T> work) throws SQLException {
        return db.transaction(() -> {
            check(run);
            return work.run();
        });
    }

    /**
     * 把中断的会话续接转为待核实，防止重启后自动重复回复。
     *
     * @param run 当前步骤的执行凭据
     * @param reason 写入任务记录的原因
     * @throws AgentStore.Conflict 执行权已失效或任务不属于会话续接
     * @throws SQLException 保存中断状态或历史失败
     */
    synchronized void interruptedChat(Run run, String reason) throws SQLException {
        withRun(run, () -> {
            states.interruptChat(run.task, excerpt(reason));
            db.log(run.task, SELF, "checkpoint", excerpt(reason), AgentTaskState.REVIEW.code);
            return null;
        });
    }

    /**
     * 取出本轮到期的条件或验收检查，在释放存档锁后进行世界采样。
     *
     * @return 最多 24 个包含版本和规则的采样请求
     * @throws SQLException 读取待采样任务失败
     */
    synchronized List<AgentFlow.Probe> dueProbes() throws SQLException {
        return flow.due();
    }

    /**
     * 判断采样目标是否仍有效。采样完成后 {@link #sampled} 还会在事务内复查。
     *
     * @param probe 采样开始前保存的任务和版本快照
     * @return 版本、状态与父链仍允许本次检查时为真
     * @throws SQLException 核对采样目标失败
     */
    synchronized boolean applies(AgentFlow.Probe probe) throws SQLException {
        return flow.applies(probe);
    }

    /**
     * 在事务中复查采样依据并处理等待、重试或验收。过时的结果会被丢弃。
     *
     * @param probe 采样开始前保存的任务和版本快照
     * @param result 游戏线程对该次请求采集的实测报告
     * @return 需要告知用户的结果摘要，无需通知或结果过期时为空串
     * @throws SQLException 读取任务或写回采样结果失败
     */
    synchronized String sampled(AgentFlow.Probe probe, AgentRules.Report result) throws SQLException {
        return db.transaction(() -> flow.sampled(probe, result));
    }

    /**
     * 由执行者提交子计划。成功后原执行权失效，后续工作由计划调度。
     *
     * @param r 当前步骤的执行凭据
     * @param p 包含节点、依赖及调整说明的计划参数
     * @throws IllegalArgumentException 计划存在循环依赖、覆盖已完成工作或不满足重排条件
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized void installPlan(Run r, JsonObject p) throws SQLException {
        withRun(r, () -> {
            flow.install(r, p);
            return null;
        });
    }

    /**
     * 为独立任务首次补充可实测的验收条件。仅在事务提交后推进凭据版本，提交失败时保留原版本。
     *
     * @param r 当前步骤的执行凭据
     * @param p 包含非空 {@code checks} 数组的工具参数
     * @throws IllegalArgumentException 条件无效、已经绑定或任务不允许补充条件
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized void bindChecks(Run r, JsonObject p) throws SQLException {
        withRun(r, () -> {
            flow.bind(r, p);
            return null;
        });
        r.version++;
    }

    /**
     * 检查当前任务是否配置了自动验收规则。
     *
     * @param r 当前步骤的执行凭据
     * @return 提交完成后还需实测时为真
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 查询验收规则失败
     */
    synchronized boolean needsVerification(Run r) throws SQLException {
        check(r);
        return progress.verifying(r.task);
    }

    /**
     * 登记本次执行失败，依据失败类型、重试预算和未确认操作决定下一步。
     *
     * @param r 当前步骤的执行凭据
     * @param kind 执行器上报的失败类别
     * @param detail 失败原因及已完成操作
     * @throws IllegalArgumentException 类别未知或未说明原因
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized void failure(Run r, String kind, String detail) throws SQLException {
        withRun(r, () -> {
            progress.failure(r, kind, detail);
            return null;
        });
    }

    /**
     * 不附带经验摘要地提交一个步骤检查点。最终状态由 {@link AgentProgress#finish} 决定。
     *
     * @param r 当前步骤的执行凭据
     * @param next 请求的检查点状态码
     * @param progress 本步骤的实际进展
     * @param done 已完成的最后一个步骤序号，从一开始，零表示不推进
     * @param seconds 等待时长，单位为游戏秒，零表示不设定时唤醒
     * @throws IllegalArgumentException 状态、进度、等待时长或交付条件无效
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized void finish(Run r, String next, String progress, int done, long seconds) throws SQLException {
        finish(r, next, progress, done, seconds, "");
    }

    /**
     * 提交步骤检查点和可选经验。未确认的操作会阻止自动交付，启用实测的任务要先通过验收。
     *
     * @param r 当前步骤的执行凭据
     * @param next 请求的检查点状态码
     * @param progress 本步骤的实际进展
     * @param done 已完成的最后一个步骤序号，从一开始，零表示不推进
     * @param seconds 等待时长，单位为游戏秒，零表示不设定时唤醒
     * @param lesson 待核实的经验摘要，空串表示没有经验
     * @return 处理后的状态码，可能是待核实、验收中或下一周期的等待状态
     * @throws IllegalArgumentException 状态、进度、等待时长或交付条件无效
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 读写当前存档的数据库失败
     */
    synchronized String finish(Run r, String next, String progress, int done, long seconds, String lesson) throws SQLException {
        return withRun(r, () -> this.progress.finish(r, next, progress, done, seconds, lesson));
    }

    /**
     * 检查是否有尚未到期的物资预留。
     *
     * @return 至少存在一项有效预留时为真
     * @throws SQLException 查询预留失败
     */
    synchronized boolean hasReservations() throws SQLException {
        return reservations.any();
    }

    /**
     * 检查其他任务是否占用指定容器中的任意物品。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @return 存在其他任务的未过期预留时为真
     * @throws SQLException 查询资源占用失败
     */
    synchronized boolean reservedByOther(long task, String resource) throws SQLException {
        return reservations.heldByOther(task, resource);
    }

    /**
     * 在执行权保护下按可用数量预留物品。同一任务对同种物品的正数预留会替换原值。
     *
     * @param r 当前步骤的执行凭据
     * @param resource 容器或库存的资源标识
     * @param item 物品标识
     * @param available 现场可用的物品数量
     * @param count 本次希望预留的非负数量
     * @return 本次实际分配的数量
     * @throws AgentStore.Conflict 执行权已失效
     * @throws SQLException 统计占用或保存预留失败
     */
    synchronized int reserve(Run r, String resource, String item, int available, int count) throws SQLException {
        return withRun(r, () -> reservations.reserve(r.task, resource, item, available, count));
    }

    /**
     * 从现场数量中扣除其他任务对同一物品的有效预留。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @param item 物品标识
     * @param available 现场可用的物品数量
     * @return 可供本任务使用的非负数量
     * @throws SQLException 统计物资预留失败
     */
    synchronized int free(long task, String resource, String item, int available) throws SQLException {
        return reservations.free(task, resource, item, available);
    }

    /**
     * 查询任务在指定资源中仍然有效的预留。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @return 物品标识列表，任务编号为零或没有预留时为空
     * @throws SQLException 读取预留物品失败
     */
    synchronized List<String> reservedItems(long task, String resource) throws SQLException {
        return reservations.items(task, resource);
    }

    /**
     * 按实际取出的数量批量扣减预留，未取出的物品与原到期时间保持不变。
     *
     * @param run 当前步骤的执行凭据
     * @param resource 容器或库存的资源标识
     * @param moved 物品标识到实际取出数量的映射，空映射直接返回
     * @throws AgentStore.Conflict 需要扣减但执行权已失效
     * @throws SQLException 扣减或提交预留失败
     */
    synchronized void consumeReserved(Run run, String resource, Map<String, Integer> moved) throws SQLException {
        if (moved.isEmpty()) return;
        withRun(run, () -> {
            reservations.consume(run.task, resource, moved);
            return null;
        });
    }

    /**
     * 读取十进制长整数，缺少字段时兼容旧记录的零值。
     *
     * @param p 调用方提交的参数对象
     * @param k 字段名
     * @return 解析出的整数，字段不存在时为零
     * @throws IllegalArgumentException 值无法解析为长整数
     */
    static long num(JsonObject p, String k) {
        if (!p.has(k)) return 0;
        try {
            return Long.parseLong(p.get(k).getAsString());
        }
        catch (RuntimeException ex) {
            throw new IllegalArgumentException("请输入整数 " + k);
        }
    }

    /**
     * 读取 JSON 基本值的文本并移除首尾空白。
     *
     * @param p 调用方提交的参数对象
     * @param k 字段名
     * @return 字段文本，缺失时为空串
     * @throws IllegalArgumentException 字段存在但不是基本值
     */
    static String str(JsonObject p, String k) {
        if (!p.has(k)) return "";
        if (!p.get(k).isJsonPrimitive()) throw new IllegalArgumentException("格式错误 " + k);
        return p.get(k).getAsString().strip();
    }

    /**
     * 校验准备保存的文本，阻止明显的凭据进入持久化记录。
     *
     * @param p 调用方提交的参数对象
     * @param k 字段名
     * @param max 允许的最大字符串长度
     * @param required 是否要求非空白文本
     * @return 去除首尾空白后的字段值
     * @throws IllegalArgumentException 字段类型、必填性、长度或敏感内容校验失败
     */
    static String field(JsonObject p, String k, int max, boolean required) {
        String v = str(p, k);
        if (v.isBlank() && required) throw new IllegalArgumentException("请填写 " + k);
        if (v.length() > max) throw new IllegalArgumentException(k + " 最多 " + max + " 字符。");
        if (sensitive(v)) throw new IllegalArgumentException("请勿保存密钥、密码或登录码。");
        return v;
    }

    /**
     * 检查请求或当前状态是否满足业务条件。
     *
     * @param ok 必须满足的条件
     * @param message 不满足时展示的说明
     * @throws IllegalArgumentException 条件为假
     */
    static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    /**
     * 检查请求携带的版本与当前记录是否一致。
     *
     * @param p 含 {@code version} 的请求
     * @param row 数据库中的最新记录
     * @throws AgentStore.Conflict 版本不一致，调用方应先重新读取记录
     * @throws IllegalArgumentException 版本值无法解析为整数
     */
    static void checkVersion(JsonObject p, JsonObject row) {
        if (num(p, "version") != num(row, "version")) throw new Conflict("记录已更新，请刷新后按最新版本操作。");
    }

    /**
     * 校验用户指定的时长。任务和记忆分别按游戏刻和现实时间换算。
     *
     * @param p 调用方提交的参数对象
     * @param field 请求中保存秒数的字段名
     * @return 延迟秒数，缺失时为零
     * @throws IllegalArgumentException 秒数不是整数或超出零至 315360000 的范围
     */
    static long delaySeconds(JsonObject p, String field) {
        long seconds = num(p, field);
        require(seconds >= 0 && seconds <= 315360000, "时间应为 0 到 315360000 秒。");
        return seconds;
    }

    /**
     * 解析请求指定的归属。此方法只解析名称，授权由具体操作检查。
     *
     * @param p 调用方提交的参数对象
     * @param actor 当前操作人的身份和会话上下文
     * @return 请求指定的身份，缺省或为 {@code me} 时取当前操作人
     */
    static String owner(JsonObject p, Actor actor) {
        String id = str(p, "owner");
        return id.isEmpty() || id.equals("me") ? actor.id : id;
    }

    /**
     * 识别请求中的布尔开关，兼容数字形式的旧数据。
     *
     * @param p 调用方提交的参数对象
     * @param key 字段名
     * @return 字段文本为 {@code true} 或 {@code 1} 时为真
     * @throws IllegalArgumentException 字段存在但不是基本值
     */
    static boolean flag(JsonObject p, String key) {
        return "true".equals(str(p, key)) || "1".equals(str(p, key));
    }

    /**
     * 匹配常见凭据格式，供输入校验和日志摘要共用。
     *
     * @param value 待检查的文本
     * @return 命中敏感信息模式时为真
     */
    static boolean sensitive(String value) {
        return SECRET.matcher(value).find();
    }

    /**
     * 生成持久化历史所需的短文本。命中敏感格式时省略整段内容。
     *
     * @param value 待记录的非空引用文本
     * @return 省略提示、原文或前 1400 个字符加省略号
     */
    static String excerpt(String value) {
        if (sensitive(value)) return "含敏感字段，已省略";
        return value.length() > 1400 ? value.substring(0, 1400) + "…" : value;
    }
}
