package top.spco.kiko.session;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoTelemetry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

/**
 * 麦泽对话数据库（{@code kiko-chats.sqlite3}）表结构初始化、列自动迁移与遥测批次写入辅助类。
 */
final class KikoHistorySchema {
    private KikoHistorySchema() {}

    /**
     * 初始化 WAL 模式、全部业务表、向前兼容列与查询索引。
     */
    static void initSchema(Statement s) throws SQLException {
        s.execute("PRAGMA journal_mode=WAL");
        s.execute("""
            CREATE TABLE IF NOT EXISTS chats(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                owner TEXT NOT NULL,
                model TEXT NOT NULL,
                active INTEGER NOT NULL,
                owner_name TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """);
        ensureColumn(s, "chats", "owner_name", "TEXT NOT NULL DEFAULT ''");
        ensureColumn(s, "chats", "created_at", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn(s, "chats", "updated_at", "INTEGER NOT NULL DEFAULT 0");
        s.execute("CREATE UNIQUE INDEX IF NOT EXISTS selected_chat ON chats(owner) WHERE active=1");
        s.execute("CREATE INDEX IF NOT EXISTS chats_updated ON chats(updated_at DESC, id DESC)");

        s.execute("""
            CREATE TABLE IF NOT EXISTS turns(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                chat INTEGER NOT NULL REFERENCES chats ON DELETE CASCADE,
                prompt TEXT NOT NULL,
                answer TEXT NOT NULL,
                model TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'completed',
                created_at INTEGER NOT NULL DEFAULT 0,
                finished_at INTEGER NOT NULL DEFAULT 0
            )
            """);
        ensureColumn(s, "turns", "model", "TEXT NOT NULL DEFAULT ''");
        ensureColumn(s, "turns", "status", "TEXT NOT NULL DEFAULT 'completed'");
        ensureColumn(s, "turns", "created_at", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn(s, "turns", "finished_at", "INTEGER NOT NULL DEFAULT 0");
        s.execute("CREATE INDEX IF NOT EXISTS chat_turns ON turns(chat,id)");
        s.execute("CREATE INDEX IF NOT EXISTS turns_time ON turns(created_at)");
        s.execute("CREATE INDEX IF NOT EXISTS turns_model_time ON turns(model, created_at)");

        s.execute("""
            CREATE TABLE IF NOT EXISTS chat_notes(
                chat INTEGER PRIMARY KEY REFERENCES chats ON DELETE CASCADE,
                through_turn INTEGER NOT NULL,
                note TEXT NOT NULL,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """);
        ensureColumn(s, "chat_notes", "updated_at", "INTEGER NOT NULL DEFAULT 0");

        s.execute("""
            CREATE TABLE IF NOT EXISTS model_calls(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                owner TEXT NOT NULL,
                owner_name TEXT NOT NULL DEFAULT '',
                chat INTEGER NOT NULL DEFAULT 0,
                turn INTEGER NOT NULL DEFAULT 0,
                source TEXT NOT NULL,
                provider TEXT NOT NULL,
                model TEXT NOT NULL,
                response_model TEXT NOT NULL DEFAULT '',
                input_tokens INTEGER NOT NULL DEFAULT 0,
                cached_input_tokens INTEGER NOT NULL DEFAULT 0,
                cache_write_tokens INTEGER NOT NULL DEFAULT 0,
                output_tokens INTEGER NOT NULL DEFAULT 0,
                reasoning_tokens INTEGER NOT NULL DEFAULT 0,
                web_searches INTEGER NOT NULL DEFAULT 0,
                cost_nanos INTEGER,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL
            )
            """);
        ensureColumn(s, "model_calls", "response_model", "TEXT NOT NULL DEFAULT ''");
        s.execute("CREATE INDEX IF NOT EXISTS model_calls_time ON model_calls(created_at)");
        s.execute("CREATE INDEX IF NOT EXISTS model_calls_model_time ON model_calls(model, created_at)");
        s.execute("CREATE INDEX IF NOT EXISTS model_calls_turn ON model_calls(turn) WHERE turn>0");
        s.execute("CREATE INDEX IF NOT EXISTS model_calls_chat_turn ON model_calls(chat, turn) WHERE turn>0");
        s.execute("CREATE INDEX IF NOT EXISTS model_calls_chat_id ON model_calls(chat, id)");

        s.execute("""
            CREATE TABLE IF NOT EXISTS tool_calls(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                owner TEXT NOT NULL,
                owner_name TEXT NOT NULL DEFAULT '',
                chat INTEGER NOT NULL DEFAULT 0,
                turn INTEGER NOT NULL DEFAULT 0,
                source TEXT NOT NULL,
                model TEXT NOT NULL,
                tool TEXT NOT NULL,
                status TEXT NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                arguments TEXT NOT NULL DEFAULT '',
                output TEXT NOT NULL DEFAULT ''
            )
            """);
        ensureColumn(s, "tool_calls", "arguments", "TEXT NOT NULL DEFAULT ''");
        ensureColumn(s, "tool_calls", "output", "TEXT NOT NULL DEFAULT ''");
        s.execute("CREATE INDEX IF NOT EXISTS tool_calls_time ON tool_calls(created_at)");
        s.execute("CREATE INDEX IF NOT EXISTS tool_calls_model_time ON tool_calls(model, created_at)");
        s.execute("CREATE INDEX IF NOT EXISTS tool_calls_tool_time ON tool_calls(tool, created_at)");
        s.execute("CREATE INDEX IF NOT EXISTS tool_calls_turn ON tool_calls(turn) WHERE turn>0");
        s.execute("CREATE INDEX IF NOT EXISTS tool_calls_chat_id ON tool_calls(chat, id)");
        s.execute("CREATE INDEX IF NOT EXISTS tool_calls_chat_turn ON tool_calls(chat, turn)");
        s.execute("CREATE TABLE IF NOT EXISTS timing_steps(id INTEGER PRIMARY KEY AUTOINCREMENT, chat INTEGER NOT NULL, turn INTEGER NOT NULL, data TEXT NOT NULL)");
        s.execute("CREATE INDEX IF NOT EXISTS timing_steps_chat_turn ON timing_steps(chat, turn)");
        s.execute("CREATE INDEX IF NOT EXISTS timing_steps_chat_id ON timing_steps(chat, id)");
    }

    private static void ensureColumn(Statement s, String table, String column, String definition) throws SQLException {
        try (var r = s.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (r.next()) {
                if (column.equalsIgnoreCase(r.getString("name"))) return;
            }
        }
        s.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    /**
     * 在单个 SQLite 事务内幂等写入模型请求、工具调用与阶段计时批次。
     */
    static void insertTelemetryInTransaction(KikoHistory history, Connection db, String cleanOwner, String cleanName,
                                             long chat, long turn, KikoTelemetry.Batch batch, String recoveryId)
        throws SQLException {
        if (recoveryId != null) {
            // 防止事务已提交但重试文件尚未删除前意外崩溃导致的重复计费入库。
            try (var schema = db.createStatement()) {
                schema.execute("CREATE TABLE IF NOT EXISTS telemetry_recovered(id TEXT PRIMARY KEY)");
            }
            if (history.update("INSERT OR IGNORE INTO telemetry_recovered(id) VALUES(?)", recoveryId) == 0) return;
        }
        if (chat > 0 && !cleanName.isBlank()) {
            history.update("UPDATE chats SET owner_name=? WHERE id=? AND owner_name!=?", cleanName, chat, cleanName);
        }
        var models = batch.models();
        if (!models.isEmpty()) {
            try (var insert = db.prepareStatement("""
                    INSERT INTO model_calls(created_at,owner,owner_name,chat,turn,source,provider,model,response_model,
                        input_tokens,cached_input_tokens,cache_write_tokens,output_tokens,reasoning_tokens,
                        web_searches,cost_nanos,duration_ms,status)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                for (var call : models) {
                    insert.setLong(1, call.createdAt());
                    insert.setString(2, cleanOwner);
                    insert.setString(3, cleanName);
                    insert.setLong(4, Math.max(0L, chat));
                    insert.setLong(5, Math.max(0L, turn));
                    insert.setString(6, call.source());
                    insert.setString(7, call.provider());
                    insert.setString(8, call.model());
                    insert.setString(9, call.responseModel() == null ? "" : call.responseModel());
                    insert.setLong(10, call.inputTokens());
                    insert.setLong(11, call.cachedInputTokens());
                    insert.setLong(12, call.cacheWriteTokens());
                    insert.setLong(13, call.outputTokens());
                    insert.setLong(14, call.reasoningTokens());
                    insert.setInt(15, call.webSearches());
                    if (call.costNanos() == null) insert.setNull(16, Types.INTEGER);
                    else insert.setLong(16, call.costNanos());
                    insert.setLong(17, call.durationMs());
                    insert.setString(18, call.status());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
        var tools = batch.tools();
        if (!tools.isEmpty()) {
            try (var insert = db.prepareStatement("""
                    INSERT INTO tool_calls(created_at,owner,owner_name,chat,turn,source,model,tool,status,duration_ms,arguments,output)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                for (var call : tools) {
                    insert.setLong(1, call.createdAt());
                    insert.setString(2, cleanOwner);
                    insert.setString(3, cleanName);
                    insert.setLong(4, Math.max(0L, chat));
                    insert.setLong(5, Math.max(0L, turn));
                    insert.setString(6, call.source());
                    insert.setString(7, call.model());
                    insert.setString(8, call.tool());
                    insert.setString(9, call.status());
                    insert.setLong(10, call.durationMs());
                    insert.setString(11, call.arguments() == null ? "" : call.arguments());
                    insert.setString(12, call.output() == null ? "" : call.output());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
        for (var timing : batch.timings()) {
            history.update("INSERT INTO timing_steps(chat,turn,data) VALUES(?,?,?)",
                Math.max(0L, chat), Math.max(0L, turn), OpenAi.JSON.toJson(timing));
        }
    }
}
