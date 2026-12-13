package top.spco.kiko.session;

import top.spco.kiko.config.KikoTelemetry;
import org.sqlite.JDBC;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * 历史数据库事务原子回滚、遥测异步落盘重试文件及幂等恢复测试。
 */
public final class HistoryWriteChecks {
    private HistoryWriteChecks() {}

    public static void check(Path root) throws Exception {
        Path file = root.resolve("retry.sqlite3");
        Path pending = root.resolve("retry.sqlite3.pending");
        try (var history = new KikoHistory(file);
             var other = new JDBC().connect("jdbc:sqlite:" + file, new Properties());
             var sql = other.createStatement()) {
            long chat = history.active("owner", "player").id();
            String failHeader = "CREATE TRIGGER fail_header BEFORE UPDATE ON chats BEGIN SELECT RAISE(ABORT,'test'); END";

            // begin 更新会话头失败时回滚整个轮次插入
            sql.execute(failHeader);
            try { history.begin(chat, "prompt"); throw new AssertionError("expected begin failure"); }
            catch (SQLException expected) {}
            assert history.counts(chat, Long.MAX_VALUE).total() == 0;
            sql.execute("DROP TRIGGER fail_header");

            // finish 更新会话头失败时保持轮次处于 running 状态
            long turn = history.begin(chat, "prompt");
            sql.execute(failHeader);
            try { history.finish(turn, "prompt", "done"); throw new AssertionError("expected finish failure"); }
            catch (SQLException expected) {}
            try (var row = sql.executeQuery("SELECT status FROM turns")) { assert row.next() && row.getString(1).equals("running"); }
            sql.execute("DROP TRIGGER fail_header");
            history.finish(turn, "prompt", "done");

            // 遥测入库失败时原位保留内存快照，并由 TelemetryWriter 落盘为待重试 JSON 文件
            var calls = new KikoTelemetry("main");
            calls.recordTool("m", "test", "ok", 1);
            try (var step = calls.beginStep("等待服务器调度", "fixture")) { }
            sql.execute("CREATE TRIGGER fail_tool BEFORE INSERT ON tool_calls BEGIN SELECT RAISE(ABORT,'test'); END");
            try { history.recordTelemetry("owner", "player", chat, turn, calls); throw new AssertionError("expected write failure"); }
            catch (SQLException expected) {}
            assert calls.toolCallsSnapshot().size() == 1;
            assert calls.timingsSnapshot().size() == 1;
            try (var writer = new TelemetryWriter(file)) { writer.submit("owner", "player", chat, turn, calls); }
            assert calls.toolCallsSnapshot().isEmpty();
            List<Path> saved;
            try (var paths = Files.list(pending)) { saved = paths.toList(); }
            assert saved.size() == 1 : saved;
            Path retry = saved.getFirst();
            String backup = Files.readString(retry);

            // 重启恢复后自动补偿入库并删除重试文件；模拟提交后删除文件前崩溃，重放仍保持幂等不重复
            sql.execute("DROP TRIGGER fail_tool");
            try (var writer = new TelemetryWriter(file)) { }
            assert !Files.exists(retry);
            Files.writeString(retry, backup);
            try (var writer = new TelemetryWriter(file)) { }
            try (var row = sql.executeQuery("SELECT count(*) FROM tool_calls")) { assert row.next() && row.getInt(1) == 1; }
            assert history.listTimings(chat, turn, turn, false).size() == 1 : "Recovered stages must not be duplicated";

            // 外部写锁阻塞 SQLite 时，submit 不阻塞调用线程并将批次安全转存为重试文件
            sql.execute("BEGIN IMMEDIATE");
            calls.recordTool("m", "locked", "ok", 1);
            try (var writer = new TelemetryWriter(file)) {
                long start = System.nanoTime();
                writer.submit("owner", "player", chat, turn, calls);
                assert System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2);
                boolean spooled = false;
                long deadline = start + TimeUnit.SECONDS.toNanos(30);
                try {
                    while (!spooled && System.nanoTime() < deadline) {
                        try (var paths = Files.newDirectoryStream(pending, "*.json")) { spooled = paths.iterator().hasNext(); }
                        if (!spooled) Thread.sleep(25);
                    }
                } finally {
                    sql.execute("ROLLBACK");
                }
                assert spooled : "SQLite writer lock did not produce a durable retry file";
            }
            try (var row = sql.executeQuery("SELECT count(*) FROM tool_calls WHERE tool='locked'")) {
                assert row.next() && row.getInt(1) == 1;
            }
        } finally {
            if (Files.isDirectory(pending)) {
                try (var paths = Files.list(pending)) { for (Path item : paths.toList()) Files.delete(item); }
                Files.delete(pending);
            }
            Files.deleteIfExists(file);
        }
    }
}
