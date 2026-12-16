package top.spco.kiko.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.sqlite.JDBC;
import top.spco.kiko.KikoChecks;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;

/** 用独立 SQLite 连接在事务中途注入故障，验证真实的回滚、执行权和版本。 */
public final class AgentStateChecks {
    private static final Actor OWNER = new Actor("alice", "小林", 21, 1, false);
    private static final long START = 1_800_000_000_000L;

    private AgentStateChecks() {}

    public static List<KikoChecks.Suite> suites(Path root) {
        return List.of(
            new KikoChecks.Suite("任务状态与检查点协议", AgentStateChecks::protocol),
            new KikoChecks.Suite("回答与长期记忆的原子性", () -> answerRollback(root.resolve("answer-atomic.db"))),
            new KikoChecks.Suite("执行权与物资预留回滚", () -> runRollback(root.resolve("run-atomic.db"))),
            new KikoChecks.Suite("父任务恢复与快照版本", () -> resumeParent(root.resolve("parent-state.db"))),
            new KikoChecks.Suite("重启恢复失败后重试", () -> restart(root.resolve("restart-atomic.db"))),
            new KikoChecks.Suite("游戏刻、现实日历与停服恢复", () -> gameTimers(root.resolve("agent-ticks.db"))),
            new KikoChecks.Suite("旧版等待与超时迁移", () -> timerMigration(root.resolve("agent-timer-upgrade.db"))),
            new KikoChecks.Suite("旧库增量升级与二次打开", () -> migration(root.resolve("agent-legacy.db")))
        );
    }

    private static JsonObject args(String fields) {
        return JsonParser.parseString("{" + fields + "}").getAsJsonObject();
    }

    private static JsonObject task(AgentStore store, long id) throws SQLException {
        return store.call(OWNER, "task", args("id:" + id));
    }

    private static JsonObject create(AgentStore store, String extra) throws SQLException {
        return store.call(OWNER, "create", args("title:'盘点',goal:'检查东站',acceptance:'实测库存'" + extra));
    }

    private static Run claim(AgentStore store, JsonObject task) throws SQLException {
        var run = store.claim(num(task, "id"), num(task, "version"));
        assert run != null;
        return run;
    }

    static void fixture(Path file, String... statements) throws SQLException {
        try (var connection = new JDBC().connect("jdbc:sqlite:" + file.toAbsolutePath(), new Properties());
             var statement = connection.createStatement()) {
            for (String sql : statements) statement.executeUpdate(sql);
        }
    }

    private static long scalar(Path file, String sql) throws SQLException {
        try (var connection = new JDBC().connect("jdbc:sqlite:" + file.toAbsolutePath(), new Properties());
             var statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            if (!result.next()) throw new AssertionError("缺少测试数据");
            return result.getLong(1);
        }
    }

    private static void expectAbort(KikoChecks.Check action) throws Exception {
        try {
            action.run();
            throw new AssertionError("没有触发预期的数据库故障");
        } catch (SQLException expected) {
            if (!expected.getMessage().contains("fixture-abort")) throw expected;
        }
    }

    private static void protocol() {
        var accepted = Set.of("queued", "waiting", "completed", "review", "failed", "paused");
        assert AgentTaskState.values().length == 13;
        for (var state : AgentTaskState.values()) {
            assert AgentTaskState.parse(state.code) == state;
            assert !state.label.isBlank() && AgentCommands.label(state.code).equals(state.label);
            assert state.terminal() == (state == COMPLETED || state == CANCELLED);
            assert state.checkpointAllowed() == accepted.contains(state.code);
            if (state.checkpointAllowed()) assert AgentTaskState.checkpoint(state.code) == state;
        }
        for (String state : List.of("running", "blocked", "waiting_children", "COMPLETED", "nonexistent")) {
            try {
                AgentTaskState.checkpoint(state);
                throw new AssertionError(state);
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().equals("未知结束状态。");
            }
        }
    }

    private static void answerRollback(Path file) throws Exception {
        try (var store = new AgentStore(file, () -> START, () -> 500)) {
            var waiting = store.suspend(OWNER, null, "安排送货", true, args("""
                progress:'等候目的地',questions:[{mode:'text',question:'交货地点',options:[]}]
                """));
            long id = num(waiting, "id");
            var question = store.pending(OWNER.id()).get(0).getAsJsonObject();
            var answer = args("answer:'东站',scope:'remember'");
            answer.addProperty("id", num(question, "id"));
            answer.addProperty("version", num(waiting, "version"));
            fixture(file, """
                CREATE TRIGGER reject_answer BEFORE UPDATE OF state ON tasks
                WHEN OLD.state='waiting_user' AND NEW.state='queued'
                  AND EXISTS(SELECT 1 FROM agent_questions WHERE task=NEW.id AND state='answered')
                  AND EXISTS(SELECT 1 FROM memory_revisions WHERE task=NEW.id)
                BEGIN SELECT RAISE(ABORT, 'fixture-abort'); END
                """);
            expectAbort(() -> store.call(OWNER, "answer", answer));
            assert task(store, id).equals(waiting);
            assert store.pending(OWNER.id()).size() == 1;
            assert scalar(file, "SELECT count(*) FROM memories") == 0;
            assert scalar(file, "SELECT count(*) FROM memory_revisions") == 0;
            fixture(file, "DROP TRIGGER reject_answer");
            var resumed = store.call(OWNER, "answer", answer);
            assert of(resumed) == QUEUED && num(resumed, "version") == num(waiting, "version") + 1;
            assert store.pending(OWNER.id()).isEmpty();
            assert scalar(file, "SELECT count(*) FROM memory_revisions") == 1;
        }
    }

    private static void runRollback(Path file) throws Exception {
        try (var store = new AgentStore(file, () -> START, () -> 500)) {
            var run = claim(store, create(store, ",steps:'清点'"));
            long version = run.version();
            assert store.reserve(run, "east", "glass", 64, 32) == 32;
            var before = task(store, run.task());
            var checks = args("checks:[{type:'inventory',item:'glass',value:64}]");
            fixture(file, """
                CREATE TRIGGER reject_log BEFORE INSERT ON executions
                WHEN NEW.kind='criteria' OR (NEW.kind='checkpoint' AND NOT EXISTS (
                    SELECT 1 FROM reservations WHERE task=NEW.task))
                BEGIN SELECT RAISE(ABORT, 'fixture-abort'); END
                """);
            expectAbort(() -> store.bindChecks(run, checks));
            assert run.version() == version && store.valid(run);
            assert task(store, run.task()).equals(before);
            expectAbort(() -> store.finish(run, "queued", "第一次盘点", 1, 0));
            assert task(store, run.task()).equals(before) && store.valid(run);
            assert store.free(0, "east", "glass", 64) == 32;
            fixture(file, "DROP TRIGGER reject_log");
            store.bindChecks(run, checks);
            assert run.version() == version + 1 && store.renew(run);
            assert store.free(0, "east", "glass", 64) == 32;
            store.finish(run, "queued", "第一次盘点", 1, 0);
            assert !store.valid(run) && !store.renew(run) && !store.hasReservations();
            assert of(task(store, run.task())) == QUEUED;
        }
    }

    private static void resumeParent(Path file) throws Exception {
        try (var store = new AgentStore(file, () -> START, () -> 500)) {
            var root = create(store, ",nodes:[{key:'a',title:'东站',goal:'盘点',acceptance:'记录'}]");
            long id = num(root, "id");
            assert of(root) == WAITING_CHILDREN;
            var pause = args("id:" + id + ",version:" + num(root, "version"));
            var paused = store.call(OWNER, "pause", pause);
            assert of(paused) == PAUSED;
            fixture(file, "CREATE TABLE state_writes(before TEXT,after TEXT)", """
                CREATE TRIGGER count_writes AFTER UPDATE OF state ON tasks
                WHEN NEW.parent=0
                BEGIN INSERT INTO state_writes VALUES(OLD.state,NEW.state); END
                """);
            var resume = args("id:" + id + ",version:" + num(paused, "version"));
            var resumed = store.call(OWNER, "resume", resume);
            assert of(resumed) == WAITING_CHILDREN;
            // 一次修改，一次子计划快照刷新。沿用旧库版本语义，只写一次最终状态。
            assert num(resumed, "version") == num(paused, "version") + 2;
            assert scalar(file, "SELECT count(*) FROM state_writes") == 1;
            assert scalar(file, "SELECT count(*) FROM state_writes WHERE before='paused' AND after='waiting_children'") == 1;
            assert store.claim(id, num(resumed, "version")) == null;
            assert store.eligible().size() == 1;
        }
    }

    /** 两种时钟独立推进，验证重启、极低 TPS、手动暂停及切换计时方式。 */
    private static void gameTimers(Path file) throws Exception {
        var wall = new AtomicLong(START);
        var ticks = new AtomicLong(3_000_000_000L);
        long first = ticks.get();
        var date = java.time.Instant.ofEpochMilli(START + 60_000).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime();
        try (var db = new AgentStore(file, wall::get, ticks::get)) {
            var relative = create(db, ",seconds:1");
            var absolute = create(db, ",start_at:'" + date + "'");
            assert num(relative, "wake_tick") == first + 20 && num(relative, "wake") == 0;
            assert num(absolute, "wake") == START + 60_000 && num(absolute, "wake_tick") == 0;
            assert db.nextTick() == first + 20 && !db.pendingExecution();
            assert num(db.call(OWNER, "tasks", args("view:'timers'")), "total") == 2;
            ticks.addAndGet(19);
            assert db.eligible().isEmpty() && db.waitingStatus().contains("1 tick");
            assert db.claim(1, num(relative, "version")) == null;
        }
        wall.addAndGet(86_400_000);
        try (var db = new AgentStore(file, wall::get, ticks::get)) {
            assert db.eligible().size() == 1 && db.nextTick() == first + 20;
            db.finish(claim(db, task(db, 2)), "completed", "日历已唤醒", 0, 0);
            assert !db.pendingExecution();
            ticks.incrementAndGet();
            assert db.pendingExecution() && db.nextTick() == Long.MAX_VALUE;
            var run = claim(db, task(db, 1));
            assert !AgentWake.from(task(db, 1)).scheduled();
            db.finish(run, "waiting", "等待下一步", 0, 1);
            var paused = db.call(OWNER, "pause", task(db, 1));
            ticks.addAndGet(20);
            assert db.eligible().isEmpty();
            assert of(db.call(OWNER, "resume", paused)) == QUEUED;
            db.finish(claim(db, task(db, 1)), "completed", "完成", 0, 0);
            var longest = create(db, ",seconds:315360000");
            assert num(longest, "wake_tick") == ticks.get() + 6_307_200_000L;
            var change = args("id:3,version:1,start_at:'2099-01-01T08:00'");
            var calendar = db.call(OWNER, "reschedule", change);
            assert num(calendar, "wake_tick") == 0 && num(calendar, "wake") > wall.get();
            assert db.nextTick() == Long.MAX_VALUE;
            var back = db.call(OWNER, "reschedule", args("id:3,version:2,seconds:5"));
            assert num(back, "wake") == 0 && num(back, "wake_tick") == ticks.get() + 100;
            assert !AgentWake.from(db.call(OWNER, "wake", back)).scheduled();
        }
    }

    /** 复现旧库的时间列和索引，验证向上取整、已到期的等待、日期保留和幂等升级。 */
    private static void timerMigration(Path file) throws Exception {
        fixture(file, """
            CREATE TABLE tasks(
                id INTEGER PRIMARY KEY, owner TEXT, name TEXT, chat INTEGER, title TEXT, goal TEXT, acceptance TEXT,
                priority INTEGER, offline INTEGER, state TEXT, progress TEXT DEFAULT '', reason TEXT DEFAULT '',
                wake INTEGER DEFAULT 0, version INTEGER DEFAULT 1, token TEXT DEFAULT '', lease INTEGER DEFAULT 0,
                last_run INTEGER DEFAULT 0, created INTEGER, updated INTEGER, checked INTEGER DEFAULT 0,
                start_at TEXT DEFAULT '', deadline INTEGER DEFAULT 0, probe_after INTEGER DEFAULT 0)
            """, "CREATE INDEX agent_probe_queue ON tasks(state,probe_after)", """
            INSERT INTO tasks(id,state,wake,start_at,deadline,probe_after) VALUES
              (1,'waiting',1800000000051,'',0,0),
              (2,'waiting',1800000060000,'2027-01-15T08:01',0,0),
              (3,'waiting_condition',0,'',1800000001000,1800000000050),
              (4,'waiting',1799999999000,'',0,0),
              (5,'waiting',0,'',0,0)
            """);
        try (var db = new AgentStore(file, () -> START, () -> 400)) {
            assert AgentWake.from(task(db, 1)).equals(new AgentWake(0, 402));
            assert AgentWake.from(task(db, 2)).equals(new AgentWake(START + 60_000, 0));
            assert num(task(db, 3), "deadline_tick") == 420 && num(task(db, 3), "probe_after_tick") == 401;
            assert db.nextTick() == 401;
            assert db.eligible().size() == 1 && num(db.eligible().get(0).getAsJsonObject(), "id") == 4;
            assert !AgentWake.from(task(db, 5)).scheduled();
        }
        try (var db = new AgentStore(file, () -> START + 600_000, () -> 401)) {
            assert db.nextTick() == 402 && num(task(db, 3), "deadline_tick") == 420;
            assert db.eligible().size() == 2;
        }
    }

    /** 旧任务库没有计划、周期、条件和暂挂字段，问题也没有回答范围。 */
    private static void migration(Path file) throws Exception {
        fixture(file, """
            CREATE TABLE tasks(
                id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT, chat INTEGER,
                title TEXT, goal TEXT, acceptance TEXT, priority INTEGER, offline INTEGER, state TEXT,
                progress TEXT DEFAULT '', reason TEXT DEFAULT '', wake INTEGER DEFAULT 0, version INTEGER,
                token TEXT DEFAULT '', lease INTEGER DEFAULT 0, last_run INTEGER DEFAULT 0,
                created INTEGER, updated INTEGER, checked INTEGER DEFAULT 0)
            """, """
            INSERT INTO tasks(id,owner,name,chat,title,goal,acceptance,priority,offline,state,wake,version,created,updated)
            VALUES(71,'alice','小林',21,'旧计划','补货','确认',1,0,'paused',1800000060000,7,1,1),
                  (72,'alice','小林',21,'旧问题','等待决定','确认',1,0,'waiting_user',0,3,1,1)
            """, """
            CREATE TABLE agent_questions(
                id INTEGER PRIMARY KEY AUTOINCREMENT, task INTEGER REFERENCES tasks, chat INTEGER,
                turn INTEGER, mode TEXT, question TEXT, options TEXT, recommended INTEGER,
                reason TEXT, state TEXT, answer TEXT, answered_by TEXT, created INTEGER, updated INTEGER)
            """, """
            INSERT INTO agent_questions VALUES(91,72,21,1,'text','目的地','[]',0,'','pending','','',1,1)
            """, "CREATE VIEW agent_unlocked AS SELECT id FROM tasks");
        try (var store = new AgentStore(file, () -> START, () -> 500)) {
            var old = task(store, 71);
            assert of(old) == PAUSED && num(old, "version") == 7;
            assert str(old, "kind").equals("task") && str(old, "schedule").equals("once");
            assert old.getAsJsonArray("checks").isEmpty() && old.getAsJsonArray("conditions").isEmpty();
            assert num(old, "retry_limit") == 2 && num(old, "retry_seconds") == 30;
            var resumed = store.call(OWNER, "resume", args("id:71,version:7"));
            assert of(resumed) == WAITING && num(resumed, "wake_tick") == 1700 && num(resumed, "wake") == 0;
            assert str(store.pending(OWNER.id()).get(0).getAsJsonObject(), "scope").equals("task");
            assert of(store.call(OWNER, "answer", args("id:91,version:3,answer:'东站'"))) == QUEUED;
        }
        try (var reopened = new AgentStore(file, () -> START, () -> 500)) {
            assert of(task(reopened, 71)) == WAITING && num(task(reopened, 71), "version") == 8;
            assert reopened.pending(OWNER.id()).isEmpty();
            assert reopened.nextTick() == 1700;
            var answer = task(reopened, 72).getAsJsonArray("questions").get(0).getAsJsonObject();
            assert str(answer, "answer").equals("东站") && str(answer, "scope").equals("task");
            assert scalar(file, "SELECT count(*) FROM tasks") == 2;
            assert scalar(file, "SELECT count(*) FROM sqlite_master WHERE name='agent_unlocked'") == 0;
        }
    }

    private static void restart(Path file) throws Exception {
        long id;
        try (var store = new AgentStore(file, () -> START, () -> 500)) {
            var run = claim(store, create(store, ""));
            id = run.task();
            store.intent(run, "take_from_container", "东站");
            assert store.reserve(run, "east", "glass", 64, 10) == 10;
        }
        fixture(file, """
            CREATE TRIGGER reject_cleanup BEFORE DELETE ON reservations
            WHEN EXISTS(SELECT 1 FROM tasks WHERE id=OLD.task AND state='review')
            BEGIN SELECT RAISE(ABORT, 'fixture-abort'); END
            """);
        expectAbort(() -> {
            try (var ignored = new AgentStore(file, () -> START, () -> 500)) {
                throw new AssertionError("重启时应撤销失效预留");
            }
        });
        assert scalar(file, "SELECT count(*) FROM tasks WHERE state='running' AND token!=''") == 1;
        assert scalar(file, "SELECT count(*) FROM reservations") == 1;
        fixture(file, "DROP TRIGGER reject_cleanup");
        try (var store = new AgentStore(file, () -> START, () -> 500)) {
            var task = task(store, id);
            assert of(task) == REVIEW && num(task, "checked") == 1;
            assert store.eligible().isEmpty() && !store.hasReservations();
            assert scalar(file, "SELECT count(*) FROM tasks WHERE token!='' OR lease!=0") == 0;
        }
    }
}
