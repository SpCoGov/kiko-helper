package top.spco.kiko.session;

import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.KikoModelPrices;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoTelemetry;
import com.google.gson.JsonArray;
import org.sqlite.JDBC;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 麦泽对话历史、滚动摘要笔记与调用遥测的 SQLite 持久化仓库（{@code kiko-chats.sqlite3}）。
 *
 * <p>采用 WAL 模式支持多线程并发只读与单写通道协作，负责维护对话与轮次状态机、自动分批归纳历史摘要，
 * 并将建表迁移与多维统计查询分别委托给 {@link KikoHistorySchema} 与 {@link KikoHistoryAnalytics}。
 */
public final class KikoHistory implements AutoCloseable {
    public record Chat(long id) {}
    public record Note(long through, String text) {}
    public record ChatNote(long chatId, long throughTurn, String text, long updatedAt) {}
    public record Counts(int total, int summarized) {
        public int pending() { return total - summarized; }
    }
    public record ContextStamp(long chatId, int totalTurns, long lastTurnId, long lastFinishedAt,
                               long noteThrough, long noteUpdatedAt) {
        public static final ContextStamp NEW_CHAT = new ContextStamp(0L, 0, 0L, 0L, 0L, 0L);
    }
    public record ChatSummary(long id, String owner, String ownerName, String model, boolean active,
                              long createdAt, long updatedAt, int turnCount, String preview) {}
    public record TurnRecord(long id, long chatId, String owner, String ownerName, String prompt, String answer,
                             String model, String status, long createdAt, long finishedAt) {}
    public record HistoryItem(long id, boolean active, int turnCount, String preview) {}
    public record TranscriptTurn(long id, String prompt, String answer, String model, String status) {}
    public record TranscriptPage(int page, int totalPages, int totalTurns, List<TranscriptTurn> turns) {}
    public record TurnTiming(long turnId, KikoTelemetry.Timing timing) {}
    public record UsageSummary(long requests, long completedRequests, long failedRequests,
                               long inputTokens, long cachedInputTokens, long cacheWriteTokens,
                               long outputTokens, long reasoningTokens, long webSearches,
                               long pricedRequests, long unpricedRequests, long costNanos) {
        public String costUsd() {
            return KikoModelPrices.formatUsd(costNanos);
        }
    }
    public record ModelUsageRow(String model, UsageSummary usage, String responseModel) {
        public ModelUsageRow(String model, UsageSummary usage) {
            this(model, usage, "");
        }
    }
    public record SourceUsageRow(String source, UsageSummary usage) {}
    public record OwnerUsageRow(String owner, String ownerName, long turnCount, UsageSummary usage) {}
    public record TimelineBucket(long bucketStart, long requests, long inputTokens, long cachedInputTokens,
                                 long outputTokens, long costNanos) {}
    public record ModelCallRecord(long id, long createdAt, String owner, String ownerName, long chatId, long turnId,
                                  String source, String provider, String model, long inputTokens, long cachedInputTokens,
                                  long cacheWriteTokens, long outputTokens, long reasoningTokens, int webSearches,
                                  Long costNanos, long durationMs, String status) {}
    public record ToolCallRecord(long id, long createdAt, String owner, String ownerName, long chatId, long turnId,
                                 String source, String model, String tool, String status, long durationMs,
                                 String arguments, String output) {
        public ToolCallRecord(long id, long createdAt, String owner, String ownerName, long chatId, long turnId,
                              String source, String model, String tool, String status, long durationMs) {
            this(id, createdAt, owner, ownerName, chatId, turnId, source, model, tool, status, durationMs, "", "");
        }
    }
    public record ToolCallStub(long id, long createdAt, String owner, String ownerName, long chatId, long turnId,
                               String source, String model, String tool, String status, long durationMs,
                               String arguments, boolean ioDeferred, int argLength, int outputLength) {}
    public record ChatUsageAggregate(long requests, long totalIn, long totalCached, long totalOut, long totalCostNanos,
                                     long lastMainInput, long lastMainCached, long lastMainOutput,
                                     long lastMainTurn, long lastMainCreatedAt) {
        public ChatUsageAggregate(long requests, long totalIn, long totalCached, long totalOut, long totalCostNanos,
                                  long lastMainInput, long lastMainCached, long lastMainOutput) {
            this(requests, totalIn, totalCached, totalOut, totalCostNanos, lastMainInput, lastMainCached, lastMainOutput, 0L, 0L);
        }
    }
    public record SkillCallStatRow(long chatId, String tool, String status, long createdAt, String arguments) {}
    public record DbStats(long pageCount, long pageSize, long freelistCount, long chatCount, long turnCount,
                          long noteCount, long modelCallCount, long toolCallCount) {}
    public record ToolSummary(String tool, long calls, long okCalls, long errorCalls,
                              long skippedCalls, long limitCalls, long totalDurationMs) {}

    private record Folded(Note note, JsonArray input) {}

    private record Turn(long id, String prompt, String answer, long createdAt, long finishedAt) {
        public void appendTo(JsonArray input) {
            String userPrefix = formatTimeTag(createdAt);
            String assistantPrefix = formatTimeTag(finishedAt > 0L ? finishedAt : createdAt);
            input.add(OpenAi.JSON.toJsonTree(Map.of("role", "user", "content", userPrefix + prompt)));
            input.add(OpenAi.JSON.toJsonTree(Map.of("role", "assistant", "content", assistantPrefix + answer)));
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    private static final Set<Path> INITIALIZED_FILES = ConcurrentHashMap.newKeySet();
    private static final DateTimeFormatter TURN_TIME =
        DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final Connection db;
    // 活跃时间戳按连接实例隔离即可：服务器重启后所有玩家都会重新登录建立新会话活动记录。
    private final Map<String, Long> lastPlayerActivity = new HashMap<>();

    public KikoHistory(Path file) throws SQLException {
        Path normalized = file.toAbsolutePath().normalize();
        boolean alreadyInit = false;
        try {
            alreadyInit = INITIALIZED_FILES.contains(normalized)
                && Files.isRegularFile(normalized)
                && Files.size(normalized) > 0L;
        } catch (IOException ignored) {
        }
        db = new JDBC().connect("jdbc:sqlite:" + normalized, new Properties());
        try (var s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("PRAGMA foreign_keys=ON");
            if (!alreadyInit) {
                KikoHistorySchema.initSchema(s);
                INITIALIZED_FILES.add(normalized);
            }
        } catch (SQLException e) {
            try { db.close(); } catch (SQLException sup) { e.addSuppressed(sup); }
            throw e;
        }
    }

    Connection connection() {
        return db;
    }

    PreparedStatement query(String sql, Object... values) throws SQLException {
        var s = db.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            return s;
        } catch (SQLException | RuntimeException e) {
            try { s.close(); } catch (SQLException sup) { e.addSuppressed(sup); }
            throw e;
        }
    }

    int update(String sql, Object... values) throws SQLException {
        try (var s = query(sql, values)) { return s.executeUpdate(); }
    }

    private <T> T transaction(SqlWork<T> work) throws SQLException {
        db.setAutoCommit(false);
        try {
            T value = work.run();
            db.commit();
            return value;
        } catch (SQLException | RuntimeException failed) {
            try { db.rollback(); } catch (SQLException rollback) { failed.addSuppressed(rollback); }
            throw failed;
        } finally {
            db.setAutoCommit(true);
        }
    }

    public Chat active(String owner) throws SQLException {
        return active(owner, "");
    }

    public Chat active(String owner, String ownerName) throws SQLException {
        Chat chat = findActive(owner);
        if (chat != null) {
            if (ownerName != null && !ownerName.isBlank()) {
                update("UPDATE chats SET owner_name=? WHERE id=? AND owner_name!=?", ownerName, chat.id(), ownerName);
            }
            return chat;
        }
        select(owner, ownerName, 0);
        return findActive(owner);
    }

    public Chat findActive(String owner) throws SQLException {
        try (var s = query("SELECT id FROM chats WHERE owner=? AND active=1", owner); var r = s.executeQuery()) {
            return r.next() ? new Chat(r.getLong(1)) : null;
        }
    }

    boolean ownsChat(String owner,long id) throws SQLException {
        try(var s=query("SELECT 1 FROM chats WHERE owner=? AND id=?",owner,id);var r=s.executeQuery()){
            return r.next();
        }
    }

    public Chat inputChat(String owner, int idleMinutes, long now) throws SQLException {
        return hasRecentActivity(owner, idleMinutes, now) ? findActive(owner) : null;
    }

    boolean hasRecentActivity(String owner, int idleMinutes, long now) {
        Long last = lastPlayerActivity.get(owner);
        return last != null && now - last < TimeUnit.MINUTES.toNanos(idleMinutes);
    }

    public Chat playerChat(String owner, boolean question, int idleMinutes, long now) throws SQLException {
        return playerChat(owner, "", question, idleMinutes, now);
    }

    public Chat playerChat(String owner, String ownerName, boolean question, int idleMinutes, long now) throws SQLException {
        Chat chat = question ? inputChat(owner, idleMinutes, now) : findActive(owner);
        String cleanName = ownerName == null ? "" : ownerName;
        if (chat == null) {
            select(owner, cleanName, 0);
            chat = active(owner, cleanName);
            playerActive(owner, now);
        } else {
            if (!cleanName.isBlank()) {
                update("UPDATE chats SET owner_name=? WHERE id=? AND owner_name!=?", cleanName, chat.id(), cleanName);
            }
            if (question) lastPlayerActivity.merge(owner, now, Math::max);
        }
        return chat;
    }

    public void playerActive(String owner, long now) {
        lastPlayerActivity.merge(owner, now, Math::max);
    }

    public void playerLeft(String owner) {
        lastPlayerActivity.remove(owner);
    }

    public boolean select(String owner, long id) throws SQLException {
        return select(owner, "", id);
    }

    public boolean select(String owner, String ownerName, long id) throws SQLException {
        long nowMillis = System.currentTimeMillis();
        String cleanName = ownerName == null ? "" : ownerName;
        db.setAutoCommit(false);
        try {
            update("UPDATE chats SET active=0 WHERE owner=? AND active=1", owner);
            if (id == 0) {
                update("INSERT INTO chats(owner,model,active,owner_name,created_at,updated_at) VALUES(?,'',1,?,?,?)",
                    owner, cleanName, nowMillis, nowMillis);
            } else if (update("""
                    UPDATE chats SET active=1,
                        owner_name=CASE WHEN ?!='' THEN ? ELSE owner_name END,
                        updated_at=?
                    WHERE owner=? AND id=?
                    """, cleanName, cleanName, nowMillis, owner, id) == 0) {
                db.rollback();
                return false;
            }
            db.commit();
            return true;
        } catch (SQLException e) {
            try { db.rollback(); } catch (SQLException sup) { e.addSuppressed(sup); }
            throw e;
        } finally {
            try { db.setAutoCommit(true); } catch (SQLException ignored) {}
        }
    }

    public boolean delete(String owner, long id) throws SQLException {
        return update("DELETE FROM chats WHERE owner=? AND id=?", owner, id) == 1;
    }

    public long begin(long chat, String prompt) throws SQLException {
        return begin(chat, prompt, System.currentTimeMillis());
    }

    public long begin(long chat, String prompt, long createdAt) throws SQLException {
        return transaction(() -> {
            long turnId;
            try (var s = query("""
                    INSERT INTO turns(chat,prompt,answer,model,status,created_at,finished_at)
                    VALUES(?,?,?,'','running',?,0) RETURNING id
                    """, chat, prompt, "未确认完成。如服务曾中断，请先核实已执行的操作。", createdAt);
                 var r = s.executeQuery()) {
                if (!r.next()) throw new SQLException("无法登记新任务。");
                turnId = r.getLong(1);
            }
            update("UPDATE chats SET updated_at=? WHERE id=?", createdAt, chat);
            return turnId;
        });
    }

    public void finish(long turn, String prompt, String answer) throws SQLException {
        finish(turn, prompt, answer, "", "completed", System.currentTimeMillis());
    }

    public void finish(KikoJob<?> job, String status, String answer, long finishedAt) throws SQLException {
        String extra = String.join("\n", job.consumedSnapshot());
        String prompt = extra.isEmpty() ? job.prompt : job.prompt + "\n" + extra;
        String reply = switch (status) {
            case "failed" -> job.formatInterruptedAnswer("请求失败：" + answer);
            case "cancelled" -> job.formatInterruptedAnswer(answer);
            default -> answer;
        };
        finish(job.turn, prompt, reply, job.model, status, finishedAt);
    }

    public void finish(long turn, String prompt, String answer, String model, String status, long finishedAt) throws SQLException {
        String cleanModel = model == null ? "" : model;
        String cleanStatus = status == null || status.isEmpty() ? "completed" : status;
        transaction(() -> {
            update("UPDATE turns SET prompt=?,answer=?,model=?,status=?,finished_at=? WHERE id=?",
                prompt, answer, cleanModel, cleanStatus, finishedAt, turn);
            update("""
                UPDATE chats SET model=CASE WHEN ?!='' THEN ? ELSE model END, updated_at=?
                WHERE id=(SELECT chat FROM turns WHERE id=?)
                """, cleanModel, cleanModel, finishedAt, turn);
            return null;
        });
    }

    public void recordTelemetry(String owner, String ownerName, long chat, long turn, KikoTelemetry telemetry) throws SQLException {
        if (telemetry == null) return;
        var batch = telemetry.takeBatch();
        try {
            writeTelemetry(owner, ownerName, chat, turn, batch, null);
        } catch (SQLException | RuntimeException failed) {
            telemetry.restore(batch);
            throw failed;
        }
    }

    void writeTelemetry(String owner, String ownerName, long chat, long turn,
                        KikoTelemetry.Batch batch, String recoveryId) throws SQLException {
        String cleanOwner = owner == null ? "" : owner;
        String cleanName = ownerName == null ? "" : ownerName;
        if (batch.models().isEmpty() && batch.tools().isEmpty() && batch.timings().isEmpty()) {
            if (chat > 0 && !cleanName.isBlank()) {
                update("UPDATE chats SET owner_name=? WHERE id=? AND owner_name!=?", cleanName, chat, cleanName);
            }
            return;
        }
        transaction(() -> {
            KikoHistorySchema.insertTelemetryInTransaction(this, db, cleanOwner, cleanName, chat, turn, batch, recoveryId);
            return null;
        });
    }

    public List<TurnTiming> listTimings(long chat, long minTurn, long maxTurn, boolean includeUnattached) throws SQLException {
        var result = new ArrayList<TurnTiming>();
        try (var query = query("SELECT turn,data FROM timing_steps WHERE chat=? AND ((turn>=? AND turn<=?) OR (? AND turn=0)) ORDER BY id",
                chat, minTurn, maxTurn, includeUnattached);
             var rows = query.executeQuery()) {
            while (rows.next()) {
                result.add(new TurnTiming(rows.getLong(1), OpenAi.JSON.fromJson(rows.getString(2), KikoTelemetry.Timing.class)));
            }
        }
        return result;
    }

    public long maxChatTimingId(long chat) throws SQLException {
        try (var query = query("SELECT COALESCE(MAX(id),0) FROM timing_steps WHERE chat=?", chat); var rows = query.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0L;
        }
    }

    public static String formatTimeTag(long epochMillis) {
        return epochMillis > 0L ? "[" + TURN_TIME.format(Instant.ofEpochMilli(epochMillis)) + "] " : "";
    }

    public JsonArray context(long chat, long beforeTurn, int rawTurns, ContextCompression compression)
        throws SQLException, IOException, InterruptedException {
        if (rawTurns == 0) return new JsonArray();
        return fold(chat, beforeTurn, rawTurns, compression).input();
    }

    public Note compact(long chat, ContextCompression compression) throws SQLException, IOException, InterruptedException {
        return fold(chat, Long.MAX_VALUE, 0, compression).note();
    }

    private Note note(long chat, long beforeTurn) throws SQLException {
        try (var s = query("SELECT through_turn,note FROM chat_notes WHERE chat=?", chat); var r = s.executeQuery()) {
            if (r.next() && r.getLong(1) < beforeTurn) return new Note(r.getLong(1), r.getString(2));
        }
        return new Note(0, "");
    }

    public ChatNote chatNote(long chat) throws SQLException {
        try (var s = query("SELECT through_turn,note,updated_at FROM chat_notes WHERE chat=?", chat); var r = s.executeQuery()) {
            return r.next() ? new ChatNote(chat, r.getLong(1), r.getString(2), r.getLong(3)) : null;
        }
    }

    public Counts counts(long chat, long beforeTurn) throws SQLException {
        try (var s = query("""
                SELECT count(*), count(CASE WHEN t.id<=n.through_turn THEN 1 END)
                FROM turns t LEFT JOIN chat_notes n ON n.chat=t.chat WHERE t.chat=? AND t.id<?
                """, chat, beforeTurn); var r = s.executeQuery()) {
            r.next();
            return new Counts(r.getInt(1), r.getInt(2));
        }
    }

    public ContextStamp contextStamp(long chat) throws SQLException {
        if (chat <= 0) return ContextStamp.NEW_CHAT;
        int total = 0;
        long lastTurn = 0L;
        long lastFinished = 0L;
        try (var s = query("SELECT count(*), coalesce(max(id), 0), coalesce(max(finished_at), 0) FROM turns WHERE chat=?", chat);
             var r = s.executeQuery()) {
            if (r.next()) {
                total = r.getInt(1);
                lastTurn = r.getLong(2);
                lastFinished = r.getLong(3);
            }
        }
        long through = 0L;
        long noteUpdated = 0L;
        try (var s = query("SELECT through_turn, updated_at FROM chat_notes WHERE chat=?", chat);
             var r = s.executeQuery()) {
            if (r.next()) {
                through = r.getLong(1);
                noteUpdated = r.getLong(2);
            }
        }
        return new ContextStamp(chat, total, lastTurn, lastFinished, through, noteUpdated);
    }

    /**
     * 生成供 {@code /kiko context} 与侧栏基准计数使用的纯只读上下文快照，不触发任何摘要生成请求或写库操作。
     */
    public JsonArray preview(long chat, int rawTurns) throws SQLException {
        var input = new JsonArray();
        if (rawTurns == 0) return input;
        var saved = note(chat, Long.MAX_VALUE);
        if (!saved.text().isEmpty()) input.add(ContextCompression.noteMessage(saved.text()));
        try (var s = query("""
                SELECT id,prompt,answer,created_at,finished_at FROM (SELECT id,prompt,answer,created_at,finished_at FROM turns WHERE chat=? AND id>?
                ORDER BY id DESC LIMIT ?) ORDER BY id
                """, chat, saved.through(), rawTurns); var r = s.executeQuery()) {
            while (r.next()) new Turn(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5)).appendTo(input);
        }
        return input;
    }

    private Folded fold(long chat, long beforeTurn, int rawTurns, ContextCompression compression)
        throws SQLException, IOException, InterruptedException {
        var saved = note(chat, beforeTurn);
        long through = saved.through();
        String note = saved.text();
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            List<Turn> turns = new ArrayList<>();
            try (var s = query("SELECT id,prompt,answer,created_at,finished_at FROM turns WHERE chat=? AND id>? AND id<? ORDER BY id LIMIT ?",
                    chat, through, beforeTurn, rawTurns + 128); var r = s.executeQuery()) {
                while (r.next()) turns.add(new Turn(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5)));
            }
            var input = new JsonArray();
            if (turns.size() <= rawTurns) {
                if (!note.isEmpty()) input.add(ContextCompression.noteMessage(note));
                for (var turn : turns) turn.appendTo(input);
                return new Folded(new Note(through, note), input);
            }
            // 一次合并至少半个窗口的已完成旧轮次，避免之后每新说一句话都额外请求一次摘要模型。
            int archiveCount = Math.max(turns.size() - rawTurns, (rawTurns + 1) / 2);
            var older = turns.subList(0, archiveCount);
            for (var turn : older) turn.appendTo(input);
            note = compression.summarize(note, input);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            through = older.getLast().id();
            if (rawTurns > 0) saveNote(chat, new Note(through, note));
        }
    }

    public void saveNote(long chat, Note note) throws SQLException {
        saveNote(chat, note, System.currentTimeMillis());
    }

    public void saveNote(long chat, Note note, long updatedAt) throws SQLException {
        update("""
            INSERT INTO chat_notes(chat,through_turn,note,updated_at) SELECT id,?,?,? FROM chats WHERE id=?
            ON CONFLICT(chat) DO UPDATE SET through_turn=excluded.through_turn,note=excluded.note,updated_at=excluded.updated_at
            WHERE excluded.through_turn>chat_notes.through_turn
            """, note.through(), note.text(), updatedAt, chat);
    }

    public String list(String owner, String search) throws SQLException {
        String sql = """
            SELECT c.id, c.active, COALESCE((SELECT substr(prompt, 1, 45) FROM turns WHERE chat=c.id ORDER BY id LIMIT 1), '新对话')
            FROM chats c WHERE owner=? AND (?='' OR EXISTS (SELECT 1 FROM turns WHERE chat=c.id AND (instr(prompt, ?)>0 OR instr(answer, ?)>0)))
            ORDER BY c.id DESC LIMIT 20
            """;
        var lines = new ArrayList<String>();
        try (var s = query(sql, owner, search, search, search); var r = s.executeQuery()) {
            while (r.next()) lines.add("#" + r.getLong(1) + (r.getBoolean(2) ? "（当前）" : " ") + r.getString(3));
        }
        return lines.isEmpty() ? "没有匹配的对话。" : String.join("\n", lines);
    }

    public String transcript(long chat, int page) throws SQLException {
        var lines = new ArrayList<String>();
        try (var s = query("SELECT prompt,answer FROM turns WHERE chat=? ORDER BY id DESC LIMIT 5 OFFSET ?", chat, (page - 1L) * 5);
             var r = s.executeQuery()) {
            while (r.next()) lines.add("你：" + r.getString(1) + "\n麦泽：" + r.getString(2));
        }
        return lines.isEmpty() ? "这页没有记录。" : String.join("\n", lines.reversed());
    }

    public List<HistoryItem> listItems(String owner, String search) throws SQLException {
        String sql = """
            SELECT c.id, c.active,
                   (SELECT count(*) FROM turns t WHERE t.chat=c.id),
                   COALESCE((SELECT substr(prompt, 1, 45) FROM turns WHERE chat=c.id ORDER BY id LIMIT 1), '新对话')
            FROM chats c WHERE owner=? AND (?='' OR EXISTS (SELECT 1 FROM turns WHERE chat=c.id AND (instr(prompt, ?)>0 OR instr(answer, ?)>0)))
            ORDER BY c.id DESC LIMIT 20
            """;
        var items = new ArrayList<HistoryItem>();
        try (var s = query(sql, owner, search, search, search); var r = s.executeQuery()) {
            while (r.next()) {
                items.add(new HistoryItem(r.getLong(1), r.getBoolean(2), r.getInt(3), r.getString(4)));
            }
        }
        return items;
    }

    public Map<String, Object> readChat(String player, long chatId, int page) throws SQLException {
        if (player == null || player.isBlank() || chatId <= 0 || page < 1) {
            return Map.of("error", "请提供完整玩家名、有效会话 ID 和从 1 开始的页码。");
        }
        var chat = findChatSummary(chatId);
        if (chat == null || !player.strip().equalsIgnoreCase(chat.ownerName())) {
            return Map.of("error", "找不到该玩家名与会话 ID 对应的记录，请核对两者是否匹配。");
        }
        var transcript = transcriptPage(chatId, page);
        return Map.of("chat_id", chatId, "player", chat.ownerName(), "page", transcript.page(),
            "total_pages", transcript.totalPages(), "total_turns", transcript.totalTurns(), "turns", transcript.turns());
    }

    public TranscriptPage transcriptPage(long chat, int page) throws SQLException {
        int total = 0;
        try (var s = query("SELECT count(*) FROM turns WHERE chat=?", chat); var r = s.executeQuery()) {
            if (r.next()) total = r.getInt(1);
        }
        int totalPages = Math.max(1, (total + 4) / 5);
        var rows = new ArrayList<TranscriptTurn>();
        try (var s = query("SELECT id,prompt,answer,model,status FROM turns WHERE chat=? ORDER BY id DESC LIMIT 5 OFFSET ?",
                chat, (page - 1L) * 5);
             var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new TranscriptTurn(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)));
            }
        }
        return new TranscriptPage(page, totalPages, total, rows.reversed());
    }

    // ---- 委托至 KikoHistoryAnalytics 的管理后台多维查询入口 ----

    public List<ChatSummary> listAllChats(long fromMillis, long toMillis, String model, String owner, String keyword,
                                          int limit, int offset) throws SQLException {
        return listAllChats(fromMillis, toMillis, model, owner, Set.of(), keyword, limit, offset);
    }

    public List<ChatSummary> listAllChats(long fromMillis, long toMillis, String model, String owner,
                                          Collection<String> extraOwnerIds, String keyword,
                                          int limit, int offset) throws SQLException {
        return KikoHistoryAnalytics.listAllChats(this, fromMillis, toMillis, model, owner, extraOwnerIds, keyword, limit, offset);
    }

    public int countAllChats(long fromMillis, long toMillis, String model, String owner, String keyword) throws SQLException {
        return countAllChats(fromMillis, toMillis, model, owner, Set.of(), keyword);
    }

    public int countAllChats(long fromMillis, long toMillis, String model, String owner,
                             Collection<String> extraOwnerIds, String keyword) throws SQLException {
        return KikoHistoryAnalytics.countAllChats(this, fromMillis, toMillis, model, owner, extraOwnerIds, keyword);
    }

    public ChatSummary findChatSummary(long chatId) throws SQLException {
        return KikoHistoryAnalytics.findChatSummary(this, chatId);
    }

    public List<TurnRecord> listTurns(long chatId, long fromMillis, long toMillis, String model) throws SQLException {
        return KikoHistoryAnalytics.listTurns(this, chatId, fromMillis, toMillis, model);
    }

    public UsageSummary summarizeUsage(long fromMillis, long toMillis, String model) throws SQLException {
        return KikoHistoryAnalytics.summarizeUsage(this, fromMillis, toMillis, model);
    }

    public List<ModelUsageRow> usageByModel(long fromMillis, long toMillis) throws SQLException {
        return KikoHistoryAnalytics.usageByModel(this, fromMillis, toMillis);
    }

    public List<ToolSummary> summarizeTools(long fromMillis, long toMillis, String model) throws SQLException {
        return KikoHistoryAnalytics.summarizeTools(this, fromMillis, toMillis, model);
    }

    public List<SourceUsageRow> usageBySource(long fromMillis, long toMillis, String model) throws SQLException {
        return KikoHistoryAnalytics.usageBySource(this, fromMillis, toMillis, model);
    }

    public List<OwnerUsageRow> usageByOwner(long fromMillis, long toMillis, String model, int limit) throws SQLException {
        return KikoHistoryAnalytics.usageByOwner(this, fromMillis, toMillis, model, limit);
    }

    public List<TimelineBucket> usageTimeline(long fromMillis, long toMillis, String model, long bucketMillis) throws SQLException {
        return usageTimeline(fromMillis, toMillis, model, bucketMillis, 0);
    }

    public List<TimelineBucket> usageTimeline(long fromMillis, long toMillis, String model, long bucketMillis,
                                              int tzOffsetMinutes) throws SQLException {
        return KikoHistoryAnalytics.usageTimeline(this, fromMillis, toMillis, model, bucketMillis, tzOffsetMinutes);
    }

    public List<String> knownModels() throws SQLException {
        return KikoHistoryAnalytics.knownModels(this);
    }

    public List<TurnRecord> listChatTurnsWindow(long chatId, long beforeTurnId, int limit) throws SQLException {
        return KikoHistoryAnalytics.listChatTurnsWindow(this, chatId, beforeTurnId, limit);
    }

    public int countChatTurnsBefore(long chatId, long beforeTurnId) throws SQLException {
        return KikoHistoryAnalytics.countChatTurnsBefore(this, chatId, beforeTurnId);
    }

    public long maxChatTurnFinishedAt(long chatId) throws SQLException {
        return KikoHistoryAnalytics.maxChatTurnFinishedAt(this, chatId);
    }

    public long maxChatModelCallId(long chatId) throws SQLException {
        return KikoHistoryAnalytics.maxChatModelCallId(this, chatId);
    }

    public long maxChatToolCallId(long chatId) throws SQLException {
        return KikoHistoryAnalytics.maxChatToolCallId(this, chatId);
    }

    public ChatUsageAggregate summarizeChatModelCalls(long chatId) throws SQLException {
        return KikoHistoryAnalytics.summarizeChatModelCalls(this, chatId);
    }

    public List<ModelCallRecord> listChatModelCalls(long chatId) throws SQLException {
        return KikoHistoryAnalytics.listChatModelCalls(this, chatId);
    }

    public List<ModelCallRecord> listChatModelCallsWindow(long chatId, long minTurnId, long maxTurnId, boolean includeUnattached)
        throws SQLException {
        return KikoHistoryAnalytics.listChatModelCallsWindow(this, chatId, minTurnId, maxTurnId, includeUnattached);
    }

    public List<ModelCallRecord> recentModelCalls(long fromMillis, long toMillis, String model, int limit) throws SQLException {
        return KikoHistoryAnalytics.recentModelCalls(this, fromMillis, toMillis, model, limit);
    }

    public List<ToolCallRecord> listChatToolCalls(long chatId) throws SQLException {
        return KikoHistoryAnalytics.listChatToolCalls(this, chatId);
    }

    public List<ToolCallRecord> listChatToolCallsWindow(long chatId, long minTurnId, long maxTurnId, boolean includeUnattached)
        throws SQLException {
        return KikoHistoryAnalytics.listChatToolCallsWindow(this, chatId, minTurnId, maxTurnId, includeUnattached);
    }

    public List<ToolCallStub> listChatToolCallStubsWindow(long chatId, long minTurnId, long maxTurnId, boolean includeUnattached)
        throws SQLException {
        return KikoHistoryAnalytics.listChatToolCallStubsWindow(this, chatId, minTurnId, maxTurnId, includeUnattached);
    }

    public ToolCallRecord findToolCall(long id) throws SQLException {
        return KikoHistoryAnalytics.findToolCall(this, id);
    }

    public List<ToolCallRecord> listTurnToolCalls(long chatId, long turnId) throws SQLException {
        return KikoHistoryAnalytics.listTurnToolCalls(this, chatId, turnId);
    }

    public List<ToolCallRecord> recentToolCalls(long fromMillis, long toMillis, String model, String tool, int limit)
        throws SQLException {
        return KikoHistoryAnalytics.recentToolCalls(this, fromMillis, toMillis, model, tool, limit);
    }

    public Map<String, String> knownChatOwners() throws SQLException {
        return KikoHistoryAnalytics.knownChatOwners(this);
    }

    public void prepareSkillStatsIndex() throws SQLException {
        KikoHistoryAnalytics.prepareSkillStatsIndex(this);
    }

    public long latestSkillCallId() throws SQLException {
        return KikoHistoryAnalytics.latestSkillCallId(this);
    }

    public List<SkillCallStatRow> listSkillStatRows(long fromMillis, long toMillis, String model) throws SQLException {
        return KikoHistoryAnalytics.listSkillStatRows(this, fromMillis, toMillis, model);
    }

    public List<ToolCallRecord> recentSkillToolCalls(long fromMillis, long toMillis, String model, int limit) throws SQLException {
        return KikoHistoryAnalytics.recentSkillToolCalls(this, fromMillis, toMillis, model, limit);
    }

    public DbStats databaseStats() throws SQLException {
        return KikoHistoryAnalytics.databaseStats(this);
    }

    @Override
    public void close() throws SQLException {
        db.close();
    }
}
