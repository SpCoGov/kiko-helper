package top.spco.kiko.session;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.sqlite.JDBC;

import java.nio.file.Path;
import java.sql.*;
import java.util.Properties;
import java.util.function.LongSupplier;

import static top.spco.kiko.session.AgentStore.num;
import static top.spco.kiko.session.AgentStore.str;

/**
 * 管理单个存档的 SQLite 连接和事务。
 * <p>调用方通过 {@link AgentStore} 串行访问。同一请求涉及的任务、记忆与执行记录共用该连接。
 */
final class AgentDatabase implements AutoCloseable {
    /** 将 JDBC 返回的非空列值转换为 JSON，不改变结果集列名。 */
    private static final Gson JSON = new Gson();
    /** 从一个父编号递归列出未归档的后代。结果不包含起点，首个参数是父任务编号。 */
    static final String DESCENDANTS = """
        WITH RECURSIVE family(id) AS (
          SELECT id FROM tasks WHERE parent=? AND retired=0
          UNION ALL SELECT t.id FROM tasks t JOIN family f ON t.parent=f.id WHERE t.retired=0
        )
        """;

    /** 开启 WAL 和外键检查的存档连接，由本对象负责关闭。 */
    private final Connection connection;
    /** 供日历、租约和历史记录共用的现实时间。 */
    private final LongSupplier clock;
    /** 服务端主线程发布的存档累计游戏刻。 */
    private final LongSupplier gameClock;

    /**
     * 打开任务库并设置两秒忙等待、预写日志和外键检查。初始化失败时关闭连接。
     *
     * @param path 当前世界的 SQLite 任务库文件路径
     * @param clock 提供 Unix 毫秒时间戳的时钟
     * @param gameClock 提供当前累计游戏刻的时钟
     * @throws SQLException 连接或配置 SQLite 失败
     */
    AgentDatabase(Path path, LongSupplier clock, LongSupplier gameClock) throws SQLException {
        this.clock = clock;
        this.gameClock = gameClock;
        connection = new JDBC().connect("jdbc:sqlite:" + path.toAbsolutePath(), new Properties());
        try (var s = connection.createStatement()) {
            s.execute("PRAGMA busy_timeout=2000");
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA foreign_keys=ON");
        } catch (SQLException | RuntimeException | Error ex) {
            try {
                close();
            } catch (SQLException failure) {
                ex.addSuppressed(failure);
            }
            throw ex;
        }
    }

    /**
     * 可以抛出受检 SQL 异常的事务操作。操作内不得等待模型或游戏刻，也不得再次开启事务。
     *
     * @param <T> 操作结果类型
     */
    @FunctionalInterface
    interface Work<T> {
        /**
         * 在已开启的事务中执行一次业务操作。
         *
         * @return 交给事务调用方的结果
         * @throws SQLException 当前操作不能完成，需要回滚
         */
        T run() throws SQLException;
    }

    /**
     * 在一个短事务内执行操作并提交。操作或提交失败时回滚，回滚失败时关闭连接并保留原始异常。
     *
     * @param <T> 操作的返回类型
     * @param work 在当前连接上执行的操作
     * @return 操作的结果，仅在提交成功后返回
     * @throws IllegalStateException 调用方已经在事务中
     * @throws SQLException 操作、提交或恢复自动提交模式失败
     */
    <T> T transaction(Work<T> work) throws SQLException {
        if (!connection.getAutoCommit()) throw new IllegalStateException("任务库不允许嵌套事务。");
        connection.setAutoCommit(false);
        T result;
        try {
            result = work.run();
            connection.commit();
        } catch (SQLException | RuntimeException | Error ex) {
            try {
                connection.rollback();
                connection.setAutoCommit(true);
            } catch (SQLException failure) {
                // 回滚本身失败时，重新开启自动提交可能提交残留操作。关闭故障连接并保留原始异常。
                ex.addSuppressed(failure);
                try { close(); } catch (SQLException closeFailure) { ex.addSuppressed(closeFailure); }
            }
            throw ex;
        }
        connection.setAutoCommit(true);
        return result;
    }

    /**
     * 关闭该存档的数据库连接。
     *
     * @throws SQLException 关闭连接失败
     */
    @Override public void close() throws SQLException {
        connection.close();
    }

    /**
     * 读取当前连接使用的时钟。
     *
     * @return 当前 Unix 毫秒时间戳
     */
    long now() {
        return clock.getAsLong();
    }

    /**
     * 读取最近的游戏刻，停服、空服暂停和冻结期间游戏刻停止增长。
     * @return 主世界累计游戏刻
     */
    long tick() {
        return gameClock.getAsLong();
    }

    /**
     * 创建预编译语句并按位置绑定参数。成功后由调用方关闭语句，绑定失败时在此处关闭。
     *
     * @param sql 含占位符的内部 SQL 语句
     * @param values 按占位符顺序绑定的值
     * @return 已绑定所有值的语句
     * @throws SQLException 准备或绑定参数失败
     */
    private PreparedStatement statement(String sql, Object... values) throws SQLException {
        var query = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) query.setObject(i + 1, values[i]);
            return query;
        } catch (SQLException | RuntimeException ex) {
            try {
                query.close();
            } catch (SQLException failure) {
                ex.addSuppressed(failure);
            }
            throw ex;
        }
    }

    /**
     * 执行不返回结果集的语句。多次相关写入由外层 {@link #transaction} 一起提交。
     *
     * @param sql 含占位符的内部 SQL 语句
     * @param values 按占位符顺序绑定的值
     * @return JDBC 报告的受影响行数
     * @throws SQLException 执行更新或建表语句失败
     */
    int change(String sql, Object... values) throws SQLException {
        try (var q = statement(sql, values)) {
            return q.executeUpdate();
        }
    }

    /**
     * 读完并关闭结果集，使用 SQL 列别名作为键，省略值为 SQL NULL 的列。
     *
     * @param sql 含占位符的内部 SQL 语句
     * @param values 按占位符顺序绑定的值
     * @return 按查询顺序排列的独立 JSON 行，未命中时为空数组
     * @throws SQLException 查询或读取结果集失败
     */
    JsonArray rows(String sql, Object... values) throws SQLException {
        var result = new JsonArray();
        try (var q = statement(sql, values);
        var r = q.executeQuery()) {
            var meta = r.getMetaData();
            while (r.next()) {
                var row = new JsonObject();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    Object value = r.getObject(i);
                    if (value != null) row.add(meta.getColumnLabel(i), JSON.toJsonTree(value));
                }
                result.add(row);
            }
        }
        return result;
    }

    /**
     * 取查询的第一行。需要校验唯一性时，应由调用方或数据库约束保证。
     *
     * @param sql 含占位符的内部 SQL 语句
     * @param values 按占位符顺序绑定的值
     * @return 查询结果中的首行
     * @throws IllegalArgumentException 没有匹配记录
     * @throws SQLException 查询记录失败
     */
    JsonObject one(String sql, Object... values) throws SQLException {
        var list = rows(sql, values);
        if (list.isEmpty()) throw new IllegalArgumentException("找不到这条记录。");
        return list.get(0).getAsJsonObject();
    }

    /**
     * 获取本连接最近插入的行号。应紧接着对应的插入语句调用。
     *
     * @return SQLite 的 {@code last_insert_rowid()}
     * @throws SQLException 读取行号失败
     */
    long lastId() throws SQLException {
        return num(one("SELECT last_insert_rowid() AS id"), "id");
    }

    /**
     * 加载内部使用的原始任务行。该行可能含有执行令牌和待验证的经验，外部展示请用 {@link AgentQueries#task(long)}。
     *
     * @param id 任务编号
     * @return 尚未展开规则或裁剪内部字段的任务行
     * @throws IllegalArgumentException 任务不存在
     * @throws SQLException 读取任务失败
     */
    JsonObject taskRow(long id) throws SQLException {
        return one("SELECT * FROM tasks WHERE id=?", id);
    }

    /**
     * 查询领取成功的任务归属。
     *
     * @param id 任务编号
     * @return 任务的委托人身份标识
     * @throws IllegalArgumentException 找不到任务
     * @throws SQLException 读取委托人失败
     */
    String taskOwner(long id) throws SQLException {
        return str(one("SELECT owner FROM tasks WHERE id=?", id), "owner");
    }

    /**
     * 为身份保存最新的有效显示名，忽略空名、与身份相同的名称和未变更的名称。
     *
     * @param owner 身份标识
     * @param name 本次观察到的显示名，允许为空
     * @throws SQLException 更新身份索引失败
     */
    void identity(String owner, String name) throws SQLException {
        if (name == null || name.isBlank() || name.equals(owner)) return;
        change("""
            INSERT INTO identities(owner,name) VALUES(?,?)
            ON CONFLICT(owner) DO UPDATE SET name=excluded.name WHERE name!=excluded.name
            """, owner, name);
    }

    /**
     * 仅为尚未完成的操作意图补写回执，迟到的重复回执不会覆盖已确认结果。
     *
     * @param entry 执行记录编号
     * @param result 已处理敏感内容的结果摘要
     * @throws SQLException 更新执行记录失败
     */
    void receipt(long entry, String result) throws SQLException {
        change("UPDATE executions SET result=?,finished=? WHERE id=? AND finished IS NULL", result, now(), entry);
    }

    /**
     * 取消指定任务下仍待答复的问题，保留已回答的问题。
     *
     * @param id 任务编号
     * @throws SQLException 取消待答问题失败
     */
    void cancelQuestions(long id) throws SQLException {
        change("UPDATE agent_questions SET state='cancelled',updated=? WHERE task=? AND state='pending'", now(), id);
    }

    /**
     * 记录任务最近关联到的会话。无有效会话编号时跳过。
     *
     * @param id 任务编号
     * @param chat 原会话编号，零表示无关联会话
     * @throws SQLException 更新任务和会话的关联失败
     */
    void link(long id, long chat) throws SQLException {
        if (chat > 0) change("INSERT OR REPLACE INTO task_chats VALUES(?,?,?)", id, chat, now());
    }

    /**
     * 追加一条执行历史。传入空引用的结果会留下未完成的操作意图，收到回执后由 {@link #receipt} 关闭。
     *
     * @param id 任务编号
     * @param actor 操作人身份标识
     * @param kind 事件或工具名
     * @param detail 操作说明或参数摘要
     * @param result 已知的结果摘要，{@code null} 表示仍待回执
     * @return 新执行记录的编号，可用来补写回执
     * @throws SQLException 写入执行记录或读取编号失败
     */
    long log(long id, String actor, String kind, String detail, String result) throws SQLException {
        change("INSERT INTO executions(task,actor,kind,detail,result,created,finished) VALUES(?,?,?,?,?,?,?)",
            id, actor, kind, detail, result, now(), result == null ? null : now());
        return lastId();
    }
}
