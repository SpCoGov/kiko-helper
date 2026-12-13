package top.spco.kiko.session;

import top.spco.kiko.session.KikoHistory.ChatSummary;
import top.spco.kiko.session.KikoHistory.ChatUsageAggregate;
import top.spco.kiko.session.KikoHistory.DbStats;
import top.spco.kiko.session.KikoHistory.ModelCallRecord;
import top.spco.kiko.session.KikoHistory.ModelUsageRow;
import top.spco.kiko.session.KikoHistory.OwnerUsageRow;
import top.spco.kiko.session.KikoHistory.SkillCallStatRow;
import top.spco.kiko.session.KikoHistory.SourceUsageRow;
import top.spco.kiko.session.KikoHistory.TimelineBucket;
import top.spco.kiko.session.KikoHistory.ToolCallRecord;
import top.spco.kiko.session.KikoHistory.ToolCallStub;
import top.spco.kiko.session.KikoHistory.ToolSummary;
import top.spco.kiko.session.KikoHistory.TurnRecord;
import top.spco.kiko.session.KikoHistory.UsageSummary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 面向管理面板（Web 仪表盘、对话审计、工具回执与存储统计）的 SQLite 多维聚合查询实现。
 *
 * <p>由 {@link KikoHistory} 委托调用，保持公共 API 与事务边界不变，并复用对话列表与总数的多条件筛选子句。
 */
final class KikoHistoryAnalytics {
    private static final String SKILL_CALL_FILTER = """
        (tool IN ('load_skill', 'create_skill', 'inspect_skill', 'update_skill', 'set_skill_scope', 'delete_skill')
                   OR (tool='manage_kiko' AND instr(arguments, '"SKILL_')>0))
        """.strip();

    /**
     * 对话列表分页查询与总数统计共享的 24 参数多维筛选条件（支持归属人/昵称集、提示词/工具内容关键词、时间窗与实际调用模型过滤）。
     */
    private static final String CHAT_FILTER_WHERE = """
        WHERE (?='' OR lower(c.owner)=lower(?) OR instr(lower(c.owner_name), lower(?))>0
               OR (?!= '' AND instr(?, '|' || lower(c.owner) || '|')>0))
          AND (?=''
               OR EXISTS (SELECT 1 FROM turns t WHERE t.chat=c.id AND (instr(lower(t.prompt), lower(?))>0 OR instr(lower(t.answer), lower(?))>0))
               OR EXISTS (SELECT 1 FROM tool_calls tc WHERE tc.chat=c.id AND (instr(lower(tc.tool), lower(?))>0 OR instr(lower(tc.arguments), lower(?))>0)))
          AND (
              (?<=0 AND ?<=0 AND ?='')
              OR EXISTS (
                  SELECT 1 FROM turns t WHERE t.chat=c.id
                  AND (?<=0 OR (t.created_at>0 AND t.created_at>=?))
                  AND (?<=0 OR (t.created_at>0 AND t.created_at<=?))
                  AND (?='' OR t.model=? OR EXISTS (SELECT 1 FROM model_calls mc WHERE mc.chat=t.chat AND mc.turn=t.id AND mc.model=?))
              )
              OR EXISTS (
                  SELECT 1 FROM model_calls mc WHERE mc.chat=c.id
                  AND (?<=0 OR (mc.created_at>0 AND mc.created_at>=?))
                  AND (?<=0 OR (mc.created_at>0 AND mc.created_at<=?))
                  AND (?='' OR mc.model=?)
              )
              OR (?='' AND NOT EXISTS (SELECT 1 FROM turns t WHERE t.chat=c.id)
                  AND (?<=0 OR (c.created_at>0 AND c.created_at>=?))
                  AND (?<=0 OR (c.created_at>0 AND c.created_at<=?)))
          )
        """;

    private KikoHistoryAnalytics() {}

    private static String encodeOwnerSet(Collection<String> extraOwnerIds) {
        if (extraOwnerIds == null || extraOwnerIds.isEmpty()) return "";
        var sb = new StringBuilder("|");
        for (String id : extraOwnerIds) {
            if (id != null && !id.isBlank()) {
                sb.append(id.strip().toLowerCase(Locale.ROOT)).append('|');
            }
        }
        return sb.length() <= 1 ? "" : sb.toString();
    }

    private static Object[] chatFilterParams(long fromMillis, long toMillis, String model, String owner,
                                             Collection<String> extraOwnerIds, String keyword, Object... tail) {
        String m = model == null ? "" : model.strip();
        String o = owner == null ? "" : owner.strip();
        String ownerSet = encodeOwnerSet(extraOwnerIds);
        String k = keyword == null ? "" : keyword.strip();
        Object[] base = {
            o, o, o, ownerSet, ownerSet,
            k, k, k, k, k,
            fromMillis, toMillis, m,
            fromMillis, fromMillis, toMillis, toMillis, m, m, m,
            fromMillis, fromMillis, toMillis, toMillis, m, m,
            m, fromMillis, fromMillis, toMillis, toMillis
        };
        if (tail.length == 0) return base;
        Object[] combined = new Object[base.length + tail.length];
        System.arraycopy(base, 0, combined, 0, base.length);
        System.arraycopy(tail, 0, combined, base.length, tail.length);
        return combined;
    }

    static List<ChatSummary> listAllChats(KikoHistory h, long fromMillis, long toMillis, String model, String owner,
                                          Collection<String> extraOwnerIds, String keyword,
                                          int limit, int offset) throws SQLException {
        String sql = """
            SELECT c.id, c.owner, c.owner_name, c.model, c.active, c.created_at, c.updated_at,
                   (SELECT count(*) FROM turns t WHERE t.chat=c.id),
                   COALESCE((SELECT substr(prompt, 1, 45) FROM turns WHERE chat=c.id ORDER BY id LIMIT 1), '新对话')
            FROM chats c
            """ + CHAT_FILTER_WHERE + """
            ORDER BY c.updated_at DESC, c.id DESC
            LIMIT ? OFFSET ?
            """;
        var rows = new ArrayList<ChatSummary>();
        Object[] params = chatFilterParams(fromMillis, toMillis, model, owner, extraOwnerIds, keyword,
            Math.max(1, limit), Math.max(0, offset));
        try (var s = h.query(sql, params); var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new ChatSummary(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                    r.getBoolean(5), r.getLong(6), r.getLong(7), r.getInt(8), r.getString(9)));
            }
        }
        return rows;
    }

    static int countAllChats(KikoHistory h, long fromMillis, long toMillis, String model, String owner,
                             Collection<String> extraOwnerIds, String keyword) throws SQLException {
        String sql = "SELECT count(*) FROM chats c\n" + CHAT_FILTER_WHERE;
        Object[] params = chatFilterParams(fromMillis, toMillis, model, owner, extraOwnerIds, keyword);
        try (var s = h.query(sql, params); var r = s.executeQuery()) {
            return r.next() ? r.getInt(1) : 0;
        }
    }

    static ChatSummary findChatSummary(KikoHistory h, long chatId) throws SQLException {
        String sql = """
            SELECT c.id, c.owner, c.owner_name, c.model, c.active, c.created_at, c.updated_at,
                   (SELECT count(*) FROM turns t WHERE t.chat=c.id),
                   COALESCE((SELECT substr(prompt, 1, 45) FROM turns WHERE chat=c.id ORDER BY id LIMIT 1), '新对话')
            FROM chats c WHERE c.id=?
            """;
        try (var s = h.query(sql, chatId); var r = s.executeQuery()) {
            return r.next() ? new ChatSummary(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                r.getBoolean(5), r.getLong(6), r.getLong(7), r.getInt(8), r.getString(9)) : null;
        }
    }

    static List<TurnRecord> listTurns(KikoHistory h, long chatId, long fromMillis, long toMillis, String model) throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT t.id, t.chat, c.owner, c.owner_name, t.prompt, t.answer, t.model, t.status, t.created_at, t.finished_at
            FROM turns t JOIN chats c ON c.id=t.chat
            WHERE (?<=0 OR t.chat=?)
              AND (?<=0 OR (t.created_at>0 AND t.created_at>=?))
              AND (?<=0 OR (t.created_at>0 AND t.created_at<=?))
              AND (?='' OR t.model=? OR EXISTS (SELECT 1 FROM model_calls mc WHERE mc.chat=t.chat AND mc.turn=t.id AND mc.model=?))
            ORDER BY t.id ASC
            """;
        var rows = new ArrayList<TurnRecord>();
        try (var s = h.query(sql, chatId, chatId, fromMillis, fromMillis, toMillis, toMillis, m, m, m);
             var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new TurnRecord(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
                    r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getLong(9), r.getLong(10)));
            }
        }
        return rows;
    }

    static UsageSummary summarizeUsage(KikoHistory h, long fromMillis, long toMillis, String model) throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT count(*),
                   count(CASE WHEN status='completed' THEN 1 END),
                   count(CASE WHEN status!='completed' THEN 1 END),
                   COALESCE(sum(input_tokens), 0),
                   COALESCE(sum(cached_input_tokens), 0),
                   COALESCE(sum(cache_write_tokens), 0),
                   COALESCE(sum(output_tokens), 0),
                   COALESCE(sum(reasoning_tokens), 0),
                   COALESCE(sum(web_searches), 0),
                   count(CASE WHEN cost_nanos IS NOT NULL THEN 1 END),
                   count(CASE WHEN cost_nanos IS NULL THEN 1 END),
                   COALESCE(sum(cost_nanos), 0)
            FROM model_calls
            WHERE (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            """;
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m); var r = s.executeQuery()) {
            r.next();
            return readUsageSummary(r, 1);
        }
    }

    static List<ModelUsageRow> usageByModel(KikoHistory h, long fromMillis, long toMillis) throws SQLException {
        String sql = """
            SELECT model,
                   count(*),
                   count(CASE WHEN status='completed' THEN 1 END),
                   count(CASE WHEN status!='completed' THEN 1 END),
                   COALESCE(sum(input_tokens), 0),
                   COALESCE(sum(cached_input_tokens), 0),
                   COALESCE(sum(cache_write_tokens), 0),
                   COALESCE(sum(output_tokens), 0),
                   COALESCE(sum(reasoning_tokens), 0),
                   COALESCE(sum(web_searches), 0),
                   count(CASE WHEN cost_nanos IS NOT NULL THEN 1 END),
                   count(CASE WHEN cost_nanos IS NULL THEN 1 END),
                   COALESCE(sum(cost_nanos), 0) AS total_cost,
                   COALESCE(MAX(CASE WHEN response_model!='' THEN response_model END), '')
            FROM model_calls
            WHERE (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
            GROUP BY model
            ORDER BY total_cost DESC, (COALESCE(sum(input_tokens), 0) + COALESCE(sum(output_tokens), 0)) DESC, model ASC
            """;
        var rows = new ArrayList<ModelUsageRow>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis); var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new ModelUsageRow(r.getString(1), readUsageSummary(r, 2), r.getString(14)));
            }
        }
        return rows;
    }

    private static UsageSummary readUsageSummary(ResultSet r, int start) throws SQLException {
        return new UsageSummary(
            r.getLong(start),
            r.getLong(start + 1),
            r.getLong(start + 2),
            r.getLong(start + 3),
            r.getLong(start + 4),
            r.getLong(start + 5),
            r.getLong(start + 6),
            r.getLong(start + 7),
            r.getLong(start + 8),
            r.getLong(start + 9),
            r.getLong(start + 10),
            r.getLong(start + 11)
        );
    }

    static List<ToolSummary> summarizeTools(KikoHistory h, long fromMillis, long toMillis, String model) throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT tool,
                   count(*) AS total_calls,
                   count(CASE WHEN status='ok' THEN 1 END),
                   count(CASE WHEN status='error' THEN 1 END),
                   count(CASE WHEN status='skipped' THEN 1 END),
                   count(CASE WHEN status='limit' THEN 1 END),
                   COALESCE(sum(duration_ms), 0)
            FROM tool_calls
            WHERE (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            GROUP BY tool
            ORDER BY total_calls DESC, tool ASC
            """;
        var rows = new ArrayList<ToolSummary>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m); var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new ToolSummary(
                    r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4),
                    r.getLong(5), r.getLong(6), r.getLong(7)
                ));
            }
        }
        return rows;
    }

    static List<SourceUsageRow> usageBySource(KikoHistory h, long fromMillis, long toMillis, String model) throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT source,
                   count(*),
                   count(CASE WHEN status='completed' THEN 1 END),
                   count(CASE WHEN status!='completed' THEN 1 END),
                   COALESCE(sum(input_tokens), 0),
                   COALESCE(sum(cached_input_tokens), 0),
                   COALESCE(sum(cache_write_tokens), 0),
                   COALESCE(sum(output_tokens), 0),
                   COALESCE(sum(reasoning_tokens), 0),
                   COALESCE(sum(web_searches), 0),
                   count(CASE WHEN cost_nanos IS NOT NULL THEN 1 END),
                   count(CASE WHEN cost_nanos IS NULL THEN 1 END),
                   COALESCE(sum(cost_nanos), 0) AS total_cost
            FROM model_calls
            WHERE (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            GROUP BY source
            ORDER BY total_cost DESC, count(*) DESC, source ASC
            """;
        var rows = new ArrayList<SourceUsageRow>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m); var r = s.executeQuery()) {
            while (r.next()) rows.add(new SourceUsageRow(r.getString(1), readUsageSummary(r, 2)));
        }
        return rows;
    }

    static List<OwnerUsageRow> usageByOwner(KikoHistory h, long fromMillis, long toMillis, String model, int limit) throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT mc.owner,
                   COALESCE(MAX(CASE WHEN mc.owner_name!='' THEN mc.owner_name END), ''),
                   count(DISTINCT CASE WHEN mc.turn>0 THEN (mc.chat || ':' || mc.turn) END),
                   count(*),
                   count(CASE WHEN mc.status='completed' THEN 1 END),
                   count(CASE WHEN mc.status!='completed' THEN 1 END),
                   COALESCE(sum(mc.input_tokens), 0),
                   COALESCE(sum(mc.cached_input_tokens), 0),
                   COALESCE(sum(mc.cache_write_tokens), 0),
                   COALESCE(sum(mc.output_tokens), 0),
                   COALESCE(sum(mc.reasoning_tokens), 0),
                   COALESCE(sum(mc.web_searches), 0),
                   count(CASE WHEN mc.cost_nanos IS NOT NULL THEN 1 END),
                   count(CASE WHEN mc.cost_nanos IS NULL THEN 1 END),
                   COALESCE(sum(mc.cost_nanos), 0) AS total_cost
            FROM model_calls mc
            WHERE (?<=0 OR mc.created_at>=?)
              AND (?<=0 OR mc.created_at<=?)
              AND (?='' OR mc.model=?)
            GROUP BY mc.owner
            ORDER BY total_cost DESC, (COALESCE(sum(mc.input_tokens), 0) + COALESCE(sum(mc.output_tokens), 0)) DESC, count(*) DESC
            LIMIT ?
            """;
        var rows = new ArrayList<OwnerUsageRow>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m, Math.max(1, limit));
             var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new OwnerUsageRow(r.getString(1), r.getString(2), r.getLong(3), readUsageSummary(r, 4)));
            }
        }
        return rows;
    }

    /**
     * 按浏览器本地时区偏移对齐时间桶边界（例如 UTC+8 传入 {@code -480}，使按天分桶对齐本地零点）。
     */
    static List<TimelineBucket> usageTimeline(KikoHistory h, long fromMillis, long toMillis, String model,
                                              long bucketMillis, int tzOffsetMinutes) throws SQLException {
        String m = model == null ? "" : model.strip();
        long step = Math.max(60_000L, bucketMillis);
        long shiftMs = Math.clamp(tzOffsetMinutes, -840, 840) * 60_000L;
        String sql = """
            SELECT (((created_at - ?) / ?) * ? + ?) AS bucket_start,
                   count(*),
                   COALESCE(sum(input_tokens), 0),
                   COALESCE(sum(cached_input_tokens), 0),
                   COALESCE(sum(output_tokens), 0),
                   COALESCE(sum(cost_nanos), 0)
            FROM model_calls
            WHERE created_at>0
              AND (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            GROUP BY bucket_start
            ORDER BY bucket_start ASC
            """;
        var rows = new ArrayList<TimelineBucket>();
        try (var s = h.query(sql, shiftMs, step, step, shiftMs, fromMillis, fromMillis, toMillis, toMillis, m, m);
             var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new TimelineBucket(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6)));
            }
        }
        return rows;
    }

    static List<String> knownModels(KikoHistory h) throws SQLException {
        String sql = """
            SELECT model FROM model_calls WHERE model!=''
            UNION
            SELECT model FROM turns WHERE model!=''
            ORDER BY 1 ASC
            """;
        var models = new ArrayList<String>();
        try (var s = h.query(sql); var r = s.executeQuery()) {
            while (r.next()) models.add(r.getString(1));
        }
        return models;
    }

    static List<TurnRecord> listChatTurnsWindow(KikoHistory h, long chatId, long beforeTurnId, int limit) throws SQLException {
        String sql = """
            SELECT t.id, t.chat, c.owner, c.owner_name, t.prompt, t.answer, t.model, t.status, t.created_at, t.finished_at
            FROM turns t JOIN chats c ON c.id=t.chat
            WHERE t.chat=? AND (?<=0 OR t.id<?)
            ORDER BY t.id DESC
            LIMIT ?
            """;
        var rows = new ArrayList<TurnRecord>();
        try (var s = h.query(sql, chatId, beforeTurnId, beforeTurnId, Math.max(1, limit));
             var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new TurnRecord(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
                    r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getLong(9), r.getLong(10)));
            }
        }
        return rows.reversed();
    }

    static int countChatTurnsBefore(KikoHistory h, long chatId, long beforeTurnId) throws SQLException {
        if (beforeTurnId <= 0) return 0;
        try (var s = h.query("SELECT count(*) FROM turns WHERE chat=? AND id<?", chatId, beforeTurnId);
             var r = s.executeQuery()) {
            return r.next() ? r.getInt(1) : 0;
        }
    }

    static long maxChatTurnFinishedAt(KikoHistory h, long chatId) throws SQLException {
        try (var s = h.query("SELECT COALESCE(MAX(finished_at), 0) FROM turns WHERE chat=?", chatId);
             var r = s.executeQuery()) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }

    static long maxChatModelCallId(KikoHistory h, long chatId) throws SQLException {
        try (var s = h.query("SELECT COALESCE(MAX(id), 0) FROM model_calls WHERE chat=?", chatId);
             var r = s.executeQuery()) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }

    static long maxChatToolCallId(KikoHistory h, long chatId) throws SQLException {
        try (var s = h.query("SELECT COALESCE(MAX(id), 0) FROM tool_calls WHERE chat=?", chatId);
             var r = s.executeQuery()) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }

    static ChatUsageAggregate summarizeChatModelCalls(KikoHistory h, long chatId) throws SQLException {
        long requests = 0L, totalIn = 0L, totalCached = 0L, totalOut = 0L, totalCost = 0L;
        try (var s = h.query("""
            SELECT count(*), COALESCE(sum(input_tokens), 0), COALESCE(sum(cached_input_tokens), 0),
                   COALESCE(sum(output_tokens), 0), COALESCE(sum(cost_nanos), 0)
            FROM model_calls WHERE chat=?
            """, chatId); var r = s.executeQuery()) {
            if (r.next()) {
                requests = r.getLong(1);
                totalIn = r.getLong(2);
                totalCached = r.getLong(3);
                totalOut = r.getLong(4);
                totalCost = r.getLong(5);
            }
        }
        long lastIn = -1L, lastCached = 0L, lastOut = 0L, lastTurn = 0L, lastCreatedAt = 0L;
        try (var s = h.query("""
            SELECT input_tokens, cached_input_tokens, output_tokens, turn, created_at
            FROM model_calls
            WHERE chat=? AND source='main' AND input_tokens>0
            ORDER BY id DESC LIMIT 1
            """, chatId); var r = s.executeQuery()) {
            if (r.next()) {
                lastIn = r.getLong(1);
                lastCached = r.getLong(2);
                lastOut = r.getLong(3);
                lastTurn = r.getLong(4);
                lastCreatedAt = r.getLong(5);
            }
        }
        return new ChatUsageAggregate(requests, totalIn, totalCached, totalOut, totalCost,
            lastIn, lastCached, lastOut, lastTurn, lastCreatedAt);
    }

    static List<ModelCallRecord> listChatModelCalls(KikoHistory h, long chatId) throws SQLException {
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, provider, model,
                   input_tokens, cached_input_tokens, cache_write_tokens, output_tokens, reasoning_tokens,
                   web_searches, cost_nanos, duration_ms, status
            FROM model_calls WHERE chat=? ORDER BY id ASC
            """;
        var rows = new ArrayList<ModelCallRecord>();
        try (var s = h.query(sql, chatId); var r = s.executeQuery()) {
            while (r.next()) rows.add(readModelCall(r));
        }
        return rows;
    }

    static List<ModelCallRecord> listChatModelCallsWindow(KikoHistory h, long chatId, long minTurnId, long maxTurnId,
                                                          boolean includeUnattached) throws SQLException {
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, provider, model,
                   input_tokens, cached_input_tokens, cache_write_tokens, output_tokens, reasoning_tokens,
                   web_searches, cost_nanos, duration_ms, status
            FROM model_calls
            WHERE chat=? AND ((?<=? AND turn>=? AND turn<=?) OR (?=1 AND turn<=0))
            ORDER BY id ASC
            """;
        var rows = new ArrayList<ModelCallRecord>();
        try (var s = h.query(sql, chatId, minTurnId, maxTurnId, minTurnId, maxTurnId, includeUnattached ? 1 : 0);
             var r = s.executeQuery()) {
            while (r.next()) rows.add(readModelCall(r));
        }
        return rows;
    }

    static List<ModelCallRecord> recentModelCalls(KikoHistory h, long fromMillis, long toMillis, String model, int limit)
        throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, provider, model,
                   input_tokens, cached_input_tokens, cache_write_tokens, output_tokens, reasoning_tokens,
                   web_searches, cost_nanos, duration_ms, status
            FROM model_calls
            WHERE (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            ORDER BY id DESC LIMIT ?
            """;
        var rows = new ArrayList<ModelCallRecord>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m, Math.max(1, limit));
             var r = s.executeQuery()) {
            while (r.next()) rows.add(readModelCall(r));
        }
        return rows;
    }

    private static ModelCallRecord readModelCall(ResultSet r) throws SQLException {
        long rawCost = r.getLong(16);
        Long costNanos = r.wasNull() ? null : rawCost;
        return new ModelCallRecord(
            r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6),
            r.getString(7), r.getString(8), r.getString(9), r.getLong(10), r.getLong(11),
            r.getLong(12), r.getLong(13), r.getLong(14), r.getInt(15), costNanos, r.getLong(17), r.getString(18)
        );
    }

    static List<ToolCallRecord> listChatToolCalls(KikoHistory h, long chatId) throws SQLException {
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
            FROM tool_calls WHERE chat=? ORDER BY id ASC
            """;
        var rows = new ArrayList<ToolCallRecord>();
        try (var s = h.query(sql, chatId); var r = s.executeQuery()) {
            while (r.next()) rows.add(readToolCall(r));
        }
        return rows;
    }

    static List<ToolCallRecord> listChatToolCallsWindow(KikoHistory h, long chatId, long minTurnId, long maxTurnId,
                                                        boolean includeUnattached) throws SQLException {
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
            FROM tool_calls
            WHERE chat=? AND ((?<=? AND turn>=? AND turn<=?) OR (?=1 AND turn<=0))
            ORDER BY id ASC
            """;
        var rows = new ArrayList<ToolCallRecord>();
        try (var s = h.query(sql, chatId, minTurnId, maxTurnId, minTurnId, maxTurnId, includeUnattached ? 1 : 0);
             var r = s.executeQuery()) {
            while (r.next()) rows.add(readToolCall(r));
        }
        return rows;
    }

    static List<ToolCallStub> listChatToolCallStubsWindow(KikoHistory h, long chatId, long minTurnId, long maxTurnId,
                                                          boolean includeUnattached) throws SQLException {
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms,
                   CASE WHEN length(arguments) <= 16384 THEN arguments ELSE substr(arguments, 1, 16384) END,
                   length(arguments), length(output)
            FROM tool_calls
            WHERE chat=? AND ((?<=? AND turn>=? AND turn<=?) OR (?=1 AND turn<=0))
            ORDER BY id ASC
            """;
        var rows = new ArrayList<ToolCallStub>();
        try (var s = h.query(sql, chatId, minTurnId, maxTurnId, minTurnId, maxTurnId, includeUnattached ? 1 : 0);
             var r = s.executeQuery()) {
            while (r.next()) {
                int argLen = r.getInt(13);
                int outLen = r.getInt(14);
                rows.add(new ToolCallStub(
                    r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
                    r.getLong(5), r.getLong(6), r.getString(7), r.getString(8),
                    r.getString(9), r.getString(10), r.getLong(11),
                    r.getString(12), argLen > 16384 || outLen > 0, argLen, outLen
                ));
            }
        }
        return rows;
    }

    static ToolCallRecord findToolCall(KikoHistory h, long id) throws SQLException {
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
            FROM tool_calls WHERE id=?
            """;
        try (var s = h.query(sql, id); var r = s.executeQuery()) {
            return r.next() ? readToolCall(r) : null;
        }
    }

    static List<ToolCallRecord> listTurnToolCalls(KikoHistory h, long chatId, long turnId) throws SQLException {
        String sql = turnId > 0
            ? """
                SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
                FROM tool_calls WHERE chat=? AND turn=? ORDER BY id ASC
                """
            : """
                SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
                FROM tool_calls WHERE chat=? AND turn<=0 ORDER BY id ASC
                """;
        var rows = new ArrayList<ToolCallRecord>();
        try (var s = turnId > 0 ? h.query(sql, chatId, turnId) : h.query(sql, chatId);
             var r = s.executeQuery()) {
            while (r.next()) rows.add(readToolCall(r));
        }
        return rows;
    }

    static List<ToolCallRecord> recentToolCalls(KikoHistory h, long fromMillis, long toMillis, String model, String tool, int limit)
        throws SQLException {
        String m = model == null ? "" : model.strip();
        String tl = tool == null ? "" : tool.strip();
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
            FROM tool_calls
            WHERE (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
              AND (?='' OR tool=?)
            ORDER BY id DESC LIMIT ?
            """;
        var rows = new ArrayList<ToolCallRecord>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m, tl, tl, Math.max(1, limit));
             var r = s.executeQuery()) {
            while (r.next()) rows.add(readToolCall(r));
        }
        return rows;
    }

    static Map<String, String> knownChatOwners(KikoHistory h) throws SQLException {
        String sql = """
            SELECT owner, COALESCE(MAX(CASE WHEN owner_name!='' THEN owner_name END), '')
            FROM chats
            GROUP BY owner
            ORDER BY MAX(updated_at) DESC, MAX(id) DESC
            LIMIT 200
            """;
        var map = new LinkedHashMap<String, String>();
        try (var s = h.query(sql); var r = s.executeQuery()) {
            while (r.next()) {
                String owner = r.getString(1);
                String name = r.getString(2);
                if (owner != null && !owner.isBlank()) {
                    map.put(owner, name == null ? "" : name);
                }
            }
        }
        return map;
    }

    static void prepareSkillStatsIndex(KikoHistory h) throws SQLException {
        try (var s = h.connection().createStatement()) {
            s.execute("CREATE INDEX IF NOT EXISTS skill_calls_id ON tool_calls(id) WHERE " + SKILL_CALL_FILTER);
        }
    }

    static long latestSkillCallId(KikoHistory h) throws SQLException {
        try (var s = h.query("SELECT coalesce(max(id), 0) FROM tool_calls WHERE " + SKILL_CALL_FILTER);
             var r = s.executeQuery()) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    static List<SkillCallStatRow> listSkillStatRows(KikoHistory h, long fromMillis, long toMillis, String model) throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT chat, tool, status, created_at, arguments
            FROM tool_calls
            WHERE %s
              AND (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            ORDER BY id ASC
            """.formatted(SKILL_CALL_FILTER);
        var rows = new ArrayList<SkillCallStatRow>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m); var r = s.executeQuery()) {
            while (r.next()) {
                rows.add(new SkillCallStatRow(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5)));
            }
        }
        return rows;
    }

    static List<ToolCallRecord> recentSkillToolCalls(KikoHistory h, long fromMillis, long toMillis, String model, int limit)
        throws SQLException {
        String m = model == null ? "" : model.strip();
        String sql = """
            SELECT id, created_at, owner, owner_name, chat, turn, source, model, tool, status, duration_ms, arguments, output
            FROM tool_calls
            WHERE %s
              AND (?<=0 OR created_at>=?)
              AND (?<=0 OR created_at<=?)
              AND (?='' OR model=?)
            ORDER BY id DESC LIMIT ?
            """.formatted(SKILL_CALL_FILTER);
        var rows = new ArrayList<ToolCallRecord>();
        try (var s = h.query(sql, fromMillis, fromMillis, toMillis, toMillis, m, m, Math.max(1, limit));
             var r = s.executeQuery()) {
            while (r.next()) rows.add(readToolCall(r));
        }
        return rows;
    }

    private static ToolCallRecord readToolCall(ResultSet r) throws SQLException {
        return new ToolCallRecord(
            r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
            r.getLong(5), r.getLong(6), r.getString(7), r.getString(8),
            r.getString(9), r.getString(10), r.getLong(11),
            r.getString(12), r.getString(13)
        );
    }

    static DbStats databaseStats(KikoHistory h) throws SQLException {
        long pageCount = pragmaLong(h, "page_count");
        long pageSize = pragmaLong(h, "page_size");
        long freelist = pragmaLong(h, "freelist_count");
        return new DbStats(
            pageCount, pageSize, freelist,
            scalarCount(h, "chats"),
            scalarCount(h, "turns"),
            scalarCount(h, "chat_notes"),
            scalarCount(h, "model_calls"),
            scalarCount(h, "tool_calls")
        );
    }

    private static long pragmaLong(KikoHistory h, String name) throws SQLException {
        try (var s = h.connection().createStatement(); var r = s.executeQuery("PRAGMA " + name)) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }

    private static long scalarCount(KikoHistory h, String table) throws SQLException {
        try (var s = h.connection().createStatement(); var r = s.executeQuery("SELECT count(*) FROM " + table)) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }
}
