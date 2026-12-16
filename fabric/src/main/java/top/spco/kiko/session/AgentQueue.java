package top.spco.kiko.session;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

/** 查询调度候选和等待原因。领取、续租和现场采样共用 {@link #UNLOCKED} 中的祖先约束。 */
final class AgentQueue {
    /** 仅提供静态队列查询，不持有存档连接。 */
    private AgentQueue() {}

    /** 将身份集合编码为 SQLite {@code json_each} 可读取的数组。 */
    private static final Gson JSON = new Gson();

    // 外层表固定为 tasks。顶层任务无需递归，子任务逐层验证父状态和每一层的前置项。
    /** 针对外层 {@code tasks} 表的可执行性条件。子任务逐级核查父状态和前置分支，顶层任务无需递归。 */
    static final String UNLOCKED = """
        (tasks.retired=0 AND tasks.state NOT IN ('completed','cancelled') AND
         (tasks.parent=0 OR NOT EXISTS (
            WITH RECURSIVE path(id,parent) AS (
                SELECT tasks.id,tasks.parent
                UNION ALL
                SELECT a.id,a.parent FROM tasks a JOIN path c ON a.id=c.parent WHERE c.parent>0
            )
            SELECT 1 FROM path c LEFT JOIN tasks p ON p.id=c.parent
            WHERE c.parent>0 AND (p.id IS NULL OR p.state!='waiting_children' OR p.checked!=0 OR p.retired!=0
                OR EXISTS (SELECT 1 FROM task_dependencies d JOIN tasks r ON r.id=d.prerequisite
                           WHERE d.task=c.id AND (r.state!='completed' OR r.retired!=0)))
         )))
        """;

    /** 领取条件。调用方绑定当前毫秒时间戳，尚有子任务的定时父任务到期后先由计划组件推进。 */
    static final String READY = """
        checked=0 AND (state='queued' OR (state='waiting' AND wake>0 AND wake<=?
            AND (replan_reason!='' OR NOT EXISTS (
                SELECT 1 FROM tasks c WHERE c.parent=tasks.id AND c.retired=0 AND c.state!='completed'
            )))) AND
        """ + UNLOCKED;

    /** 只选择调度和领取所需字段的基础查询，不包含令牌或用户输入的完整目标。 */
    private static final String CANDIDATES = """
        SELECT id,owner,name,title,offline,version,priority,kind,chat,parent,root_id FROM tasks WHERE
        """ + READY;


    /**
     * 一次调度使用的在线身份和忙碌任务快照。聊天桥上的回复渠道只用于会话续接。
     *
     * @param players 在线玩家身份集合
     * @param chats 能接收原会话回复的身份集合
     * @param activeOwner 当前占用执行槽的委托人，无人时为空串
     * @param activeRoot 当前执行所在任务树的根编号，无任务树时为零
     * @param activeTask 正在执行的任务编号，无任务时为零
     * @param lastOwner 上次调度的委托人，同优先级下优先轮换
     */
    record Audience(Set<String> players, Set<String> chats, String activeOwner,
                    long activeRoot, long activeTask, String lastOwner) {
        /**
         * 复制身份集合，避免在线名单在选择过程中被其他操作修改。
         *
         * @param players 在线玩家身份集合
         * @param chats 能接收原会话回复的身份集合
         * @param activeOwner 当前占用执行槽的委托人，无人时为空串
         * @param activeRoot 当前执行所在任务树的根编号，无任务树时为零
         * @param activeTask 正在执行的任务编号，无任务时为零
         * @param lastOwner 上次调度的委托人，同优先级下优先轮换
         */
        Audience {
            players = Set.copyOf(players);
            chats = Set.copyOf(chats);
        }
    }

    /**
     * 先过滤可执行身份、忙碌任务和未授权的离线委托，再按优先级和轮换顺序选取一项。
     * <p>同一委托人可以并发执行同一任务树中的独立分支。查询不授予执行权。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param audience 包含在线身份、忙碌任务和上次执行人的调度快照
     * @return 候选任务的调度字段，没有合适任务时为 {@code null}
     * @throws SQLException 选择候选任务失败
     */
    static JsonObject select(AgentDatabase db, Audience audience) throws SQLException {
        var independent = new HashSet<>(audience.players);
        independent.add(AgentStore.SELF);
        independent.add("console");
        var rows = db.rows(CANDIDATES + """
            AND state IN ('queued','waiting')
            AND ((kind='chat' AND owner IN (SELECT value FROM json_each(?)))
              OR (kind!='chat' AND (offline=1 OR owner IN (SELECT value FROM json_each(?)))))
            AND id!=? AND (owner!=? OR (root_id>0 AND root_id=?))
            ORDER BY priority DESC,(owner=?),last_run,id LIMIT 1
            """, db.now(), JSON.toJson(audience.chats), JSON.toJson(independent),
            audience.activeTask, audience.activeOwner, audience.activeRoot, audience.lastOwner);
        return rows.isEmpty() ? null : rows.get(0).getAsJsonObject();
    }

    /**
     * 按优先级、上次执行时间和编号列出队首候选项，不限制在线身份。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @return 最多 32 个候选任务的调度字段
     * @throws SQLException 读取候选队列失败
     */
    static JsonArray head(AgentDatabase db) throws SQLException {
        return db.rows(CANDIDATES + " AND state IN ('queued','waiting') ORDER BY priority DESC,last_run,id LIMIT 32", db.now());
    }

    /**
     * 检查是否存在能进入领取阶段的任务，不预先加载任务详情或过滤在线身份。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @return 有任务满足 {@link #READY} 时为真
     * @throws SQLException 检查队列失败
     */
    static boolean pending(AgentDatabase db) throws SQLException {
        return !db.rows("SELECT 1 FROM tasks WHERE " + READY + " LIMIT 1", db.now()).isEmpty();
    }

    /**
     * 为后台空闲时的界面选择一条等待提示。优先展示验收和条件等待，再考虑定时和用户答复。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @return 可以直接展示的中文状态文本
     * @throws SQLException 读取等待原因或下次唤醒时间失败
     */
    static String waitingStatus(AgentDatabase db) throws SQLException {
        String gate = " AND " + AgentQueue.UNLOCKED;
        long next = AgentStore.num(db.one("SELECT coalesce(min(wake),0) wake FROM tasks WHERE state='waiting' AND wake>0" + gate), "wake");
        if (!db.rows("SELECT 1 FROM tasks WHERE state='verifying'" + gate + " LIMIT 1").isEmpty()) return "正在核对验收条件";
        if (!db.rows("SELECT 1 FROM tasks WHERE state='waiting_condition'" + gate + " LIMIT 1").isEmpty()) return "等待现场条件满足";
        if (next > 0) return "下次唤醒 · " + AgentSchedule.show(next);
        return db.rows("SELECT 1 FROM tasks WHERE state='waiting_user' LIMIT 1").isEmpty() ? "等待新任务" : "等待用户回答";
    }
}
