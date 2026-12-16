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
 * <p>外部调用使用 {@link #call}。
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
    /** 与任务共用事务的长期记忆组件。 */
    private final AgentMemories memories;
    /** 生成任务和问题快照的查询组件。 */
    private final AgentQueries queries;

    /**
     * 使用系统时钟打开存档。自动补齐旧库字段，并在同一启动事务中恢复上次中断的执行。
     * <p>每个世界应复用一个实例。重新打开会按重启处理仍在运行的步骤。
     *
     * @param path 当前世界的 SQLite 任务库文件路径
     * @throws SQLException 打开、初始化或恢复任务库失败
     */
    public AgentStore(Path path) throws SQLException {
        this(path, System::currentTimeMillis);
    }

    /**
     * 使用指定时钟打开存档，方便在测试中重现定时、租约到期和重启恢复。
     *
     * @param path 当前世界的 SQLite 任务库文件路径
     * @param clock 提供 Unix 毫秒时间戳的时钟
     * @throws SQLException 打开数据库、迁移表结构或恢复执行权失败
     */
    AgentStore(Path path, LongSupplier clock) throws SQLException {
        db = new AgentDatabase(path, clock);
        try {
            memories = new AgentMemories(db);
            queries = new AgentQueries(db);
            db.transaction(() -> {
                AgentSchema.migrate(db);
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
     * 将以秒为单位的相对时间转换为毫秒，并限制最大延迟。
     *
     * @param p 调用方提交的参数对象
     * @param field 请求中保存秒数的字段名
     * @return 延迟毫秒数，缺失时为零
     * @throws IllegalArgumentException 秒数不是整数或超出零至 315360000 的范围
     */
    static long delay(JsonObject p, String field) {
        long seconds = num(p, field);
        require(seconds >= 0 && seconds <= 315360000, "时间应为 0 到 315360000 秒。");
        return seconds * 1000;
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
