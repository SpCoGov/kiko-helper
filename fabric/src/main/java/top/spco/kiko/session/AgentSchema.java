package top.spco.kiko.session;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static top.spco.kiko.session.AgentStore.str;

/** 初始化新库并增量升级旧存档。建表、补齐缺失字段和恢复执行权共用 {@link AgentStore} 的启动事务。 */
final class AgentSchema {
    /** 仅提供静态迁移函数，无需创建实例。 */
    private AgentSchema() {}

    /**
     * 建立任务、答复、物资和记忆所需的表与索引。已有表保留现有记录，可以在每次打开存档时重复调用。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @throws SQLException 检查或更新数据库结构失败，调用方应回滚启动事务
     */
    static void migrate(AgentDatabase db) throws SQLException {
        db.change("""
            CREATE TABLE IF NOT EXISTS tasks(
            id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
            chat INTEGER NOT NULL, title TEXT NOT NULL, goal TEXT NOT NULL, acceptance TEXT NOT NULL,
            priority INTEGER NOT NULL, offline INTEGER NOT NULL, state TEXT NOT NULL, progress TEXT NOT NULL DEFAULT '',
            reason TEXT NOT NULL DEFAULT '', wake INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 1,
            token TEXT NOT NULL DEFAULT '', lease INTEGER NOT NULL DEFAULT 0, last_run INTEGER NOT NULL DEFAULT 0,
            created INTEGER NOT NULL, updated INTEGER NOT NULL, checked INTEGER NOT NULL DEFAULT 0)
            """);
        db.change("CREATE INDEX IF NOT EXISTS task_queue ON tasks(state,wake,priority,last_run)");
        taskColumns(db);
        db.change("""
            CREATE TABLE IF NOT EXISTS agent_questions(
                id INTEGER PRIMARY KEY AUTOINCREMENT, task INTEGER NOT NULL REFERENCES tasks,
                chat INTEGER NOT NULL, turn INTEGER NOT NULL, mode TEXT NOT NULL, question TEXT NOT NULL,
                options TEXT NOT NULL, recommended INTEGER NOT NULL, reason TEXT NOT NULL,
                state TEXT NOT NULL DEFAULT 'pending', answer TEXT NOT NULL DEFAULT '',
                answered_by TEXT NOT NULL DEFAULT '', scope TEXT NOT NULL DEFAULT 'task',
                created INTEGER NOT NULL, updated INTEGER NOT NULL)
            """);
        if (db.rows("SELECT 1 FROM pragma_table_info('agent_questions') WHERE name='scope'").isEmpty())
            db.change("ALTER TABLE agent_questions ADD COLUMN scope TEXT NOT NULL DEFAULT 'task'");
        db.change("CREATE INDEX IF NOT EXISTS open_questions ON agent_questions(task,state,id)");
        db.change("CREATE TABLE IF NOT EXISTS identities(owner TEXT PRIMARY KEY, name TEXT NOT NULL)");
        db.change("CREATE TABLE IF NOT EXISTS task_steps(task INTEGER REFERENCES tasks, pos INTEGER, text TEXT, done INTEGER DEFAULT 0, PRIMARY KEY(task,pos))");
        db.change("CREATE TABLE IF NOT EXISTS task_chats(task INTEGER REFERENCES tasks, chat INTEGER, touched INTEGER, PRIMARY KEY(task,chat))");
        db.change("CREATE TABLE IF NOT EXISTS collaborators(task INTEGER REFERENCES tasks, actor TEXT, role TEXT NOT NULL, PRIMARY KEY(task,actor))");
        db.change("""
            CREATE TABLE IF NOT EXISTS executions(
            id INTEGER PRIMARY KEY AUTOINCREMENT, task INTEGER REFERENCES tasks, actor TEXT, kind TEXT,
            detail TEXT, result TEXT, created INTEGER NOT NULL, finished INTEGER)
            """);
        db.change("CREATE INDEX IF NOT EXISTS task_log ON executions(task,id)");
        db.change("""
            CREATE TABLE IF NOT EXISTS reservations(
            task INTEGER REFERENCES tasks, resource TEXT, item TEXT, count INTEGER CHECK(count>0), expires INTEGER,
            PRIMARY KEY(task,resource,item))
            """);
        db.change("CREATE INDEX IF NOT EXISTS reserved_item ON reservations(resource,item,expires)");
        db.change("""
            CREATE TABLE IF NOT EXISTS memories(
            id INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, owner TEXT NOT NULL, name TEXT NOT NULL,
            topic TEXT NOT NULL, context TEXT NOT NULL, content TEXT NOT NULL, confidence TEXT NOT NULL,
            created INTEGER, updated INTEGER, expires INTEGER DEFAULT 0, version INTEGER DEFAULT 1,
            deleted INTEGER DEFAULT 0, UNIQUE(scope,owner,topic,context))
            """);
        db.change("""
            CREATE TABLE IF NOT EXISTS memory_revisions(
            id INTEGER PRIMARY KEY AUTOINCREMENT, memory INTEGER REFERENCES memories, version INTEGER,
            actor TEXT, chat INTEGER, turn INTEGER, task INTEGER, source TEXT, content TEXT, created INTEGER)
            """);
        db.change("CREATE INDEX IF NOT EXISTS memory_history ON memory_revisions(memory,id)");
        planIndexes(db);
    }

    /**
     * 一次读取现有任务列名，只补齐旧库缺失的日历、计划、实测和重试字段。默认值兼容单次任务和未配置规则的记录。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @throws SQLException 读取列信息或添加缺失字段失败
     */
    private static void taskColumns(AgentDatabase db) throws SQLException {
        var existing = new HashSet<String>();
        for (var e : db.rows("SELECT name FROM pragma_table_info('tasks')")) existing.add(str(e.getAsJsonObject(), "name"));
        if (!existing.contains("repeat_seconds"))
            db.change("ALTER TABLE tasks ADD COLUMN repeat_seconds INTEGER NOT NULL DEFAULT 0");
        for (String name : List.of("kind", "start_at", "schedule", "zone")) {
            String initial = switch (name) {
                case "kind" -> "task";
                case "schedule" -> "once";
                default -> "";
            };
            if (!existing.contains(name)) addTextColumn(db, name, initial);
        }
        for (String name : List.of("parent", "root_id", "depth", "retired", "probed_at",
                "retries", "retry_limit", "retry_seconds", "replans")) {
            int initial = switch (name) {
                case "retry_limit" -> 2;
                case "retry_seconds" -> 30;
                default -> 0;
            };
            if (!existing.contains(name))
                db.change("ALTER TABLE tasks ADD COLUMN " + name + " INTEGER NOT NULL DEFAULT " + initial);
        }
        for (String name : List.of("node_key", "checks", "conditions", "wait_mode", "wait_result", "check_result",
                "failure_kind", "fallback", "replan_reason", "suspended_state", "check_stage", "pending_lesson")) {
            String initial = switch (name) {
                case "checks", "conditions" -> "[]";
                case "wait_mode" -> "all";
                default -> "";
            };
            if (!existing.contains(name)) addTextColumn(db, name, initial);
        }
        if (!existing.contains("wake_tick")) migrateTimers(db, existing);
        db.change("CREATE INDEX IF NOT EXISTS agent_tick_queue ON tasks(state,wake_tick) WHERE wake_tick>0");
        db.change("CREATE INDEX IF NOT EXISTS agent_probe_queue ON tasks(state,probe_after_tick)");
        db.change("CREATE INDEX IF NOT EXISTS agent_deadlines ON tasks(state,deadline_tick) WHERE deadline_tick>0");
    }

    /**
     * 将旧库剩余的现实毫秒向上取整为游戏刻。旧版只有日历锚点能明确标识定时启动，
     * 无锚点的唤醒按剩余时长转换。列变更和数据换算与启动恢复一起提交，重开不会重复折算。
     *
     * @param db 当前存档连接
     * @param existing 升级前的任务字段
     * @throws SQLException 新增字段或换算旧记录失败
     */
    private static void migrateTimers(AgentDatabase db, Set<String> existing) throws SQLException {
        long now = db.now(), tick = db.tick();
        int ms = 1000 / GameTicks.PER_SECOND;
        db.change("ALTER TABLE tasks ADD COLUMN wake_tick INTEGER NOT NULL DEFAULT 0");
        db.change("""
            UPDATE tasks SET wake_tick=max(1, ? + max(0,(wake - ? + ? - 1) / ?)), wake=0
            WHERE wake>0 AND start_at=''
            """, tick, now, ms, ms);
        for (String name : List.of("deadline", "probe_after")) {
            String target = name + "_tick";
            if (existing.contains(name)) {
                db.change("ALTER TABLE tasks RENAME COLUMN " + name + " TO " + target);
                db.change("UPDATE tasks SET " + target + "=max(1, ? + max(0,(" + target
                    + " - ? + ? - 1) / ?)) WHERE " + target + ">0", tick, now, ms, ms);
            } else {
                db.change("ALTER TABLE tasks ADD COLUMN " + target + " INTEGER NOT NULL DEFAULT 0");
            }
        }
    }

    /**
     * 用内部定义的列名和常量默认值添加非空文本列。迁移参数不得来自玩家输入。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @param name 预先定义的任务字段名
     * @param initial 旧记录使用的文本默认值
     * @throws SQLException 添加字段失败
     */
    private static void addTextColumn(AgentDatabase db, String name, String initial) throws SQLException {
        db.change("ALTER TABLE tasks ADD COLUMN " + name + " TEXT NOT NULL DEFAULT '" + initial + "'");
    }

    /**
     * 建立依赖表及父子关系、调度和租期索引，移除旧版全树调度视图。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     * @throws SQLException 创建依赖结构、更新索引或移除旧视图失败
     */
    private static void planIndexes(AgentDatabase db) throws SQLException {
        db.change("CREATE INDEX IF NOT EXISTS task_parent ON tasks(parent,retired)");
        db.change("CREATE UNIQUE INDEX IF NOT EXISTS task_key ON tasks(parent,node_key) WHERE parent>0 AND retired=0");
        db.change("""
            CREATE TABLE IF NOT EXISTS task_dependencies(
            task INTEGER REFERENCES tasks, prerequisite INTEGER REFERENCES tasks,
            PRIMARY KEY(task,prerequisite),CHECK(task<>prerequisite))
            """);
        db.change("CREATE INDEX IF NOT EXISTS task_predecessor ON task_dependencies(prerequisite)");
        db.change("CREATE INDEX IF NOT EXISTS task_dispatch ON tasks(priority DESC,last_run,id) WHERE checked=0 AND state IN ('queued','waiting')");
        db.change("CREATE INDEX IF NOT EXISTS task_expiry ON tasks(lease) WHERE state='running'");
        // 旧版的全树视图不再参与调度。
        db.change("DROP VIEW IF EXISTS agent_unlocked");
    }
}
