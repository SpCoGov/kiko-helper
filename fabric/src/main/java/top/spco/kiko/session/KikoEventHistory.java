package top.spco.kiko.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.OpenAi;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** 基于事件会话的轮次统计。按轮次归集，避免同一批中的多个事件和工具重复计费。 */
public final class KikoEventHistory {
    public static final String OWNER = KikoWorldEvents.OWNER;

    private KikoEventHistory() {}

    private static final String BATCHES = """
        WITH batches AS (
            SELECT t.id, t.chat, t.created_at, t.status, t.model,
                   sum(e.value ->> '$.event' = 'attacked') AS attacks,
                   sum(e.value ->> '$.event' = 'hunger') AS hunger,
                   max(0, coalesce(t.prompt ->> '$.omitted', 0)) AS omitted
            FROM chats c JOIN turns t ON t.chat=c.id
            JOIN json_each(CASE WHEN json_valid(t.prompt) THEN t.prompt END, '$.events') e
            WHERE c.owner=? AND (?<=0 OR t.created_at>=?) AND (?<=0 OR t.created_at<=?)
              AND e.type='object'
            GROUP BY t.id
            HAVING attacks>0 OR hunger>0
        )
        SELECT b.*, count(m.id) AS requests, sum(m.input_tokens) AS inputs,
               sum(m.cached_input_tokens) AS cached, sum(m.output_tokens) AS outputs,
               sum(m.cost_nanos) AS nanos, count(m.id)-count(m.cost_nanos) AS unpriced,
               (SELECT group_concat(tc.tool) FROM tool_calls tc
                WHERE tc.chat=b.chat AND tc.turn=b.id AND tc.status='ok'
                  AND tc.tool NOT IN ('parallel_research','escalate_task','manage_kiko')
                  AND NOT (tc.tool='manage_event_subscriptions' AND
                      CASE WHEN json_valid(tc.arguments) THEN coalesce(tc.arguments ->> '$.action','') ELSE '' END='status')
               ) AS tools
        FROM batches b LEFT JOIN model_calls m ON m.chat=b.chat AND m.turn=b.id AND m.turn>0
             AND (?='' OR m.model=?)
        GROUP BY b.id
        HAVING ?='' OR b.model=? OR count(m.id)>0
        ORDER BY b.id DESC
        """;

    private record Usage(long requests, long input, long cached, long output, long costNanos, long unpriced) {}
    private static final class Totals {
        long attacks, hunger, omitted, notifications, skipped, responses, messages;
        long requests, input, cached, output, costNanos, unpriced;

        void add(Batch batch) {
            attacks += batch.attacks;
            hunger += batch.hunger;
            omitted += batch.omitted;
            if ("skipped".equals(batch.status)) skipped++;
            else notifications++;
            if (!batch.actions.isEmpty()) responses++;
            messages += batch.actions.getOrDefault("send_public_chat", 0);
            var usage = batch.usage;
            requests += usage.requests;
            input += usage.input;
            cached += usage.cached;
            output += usage.output;
            costNanos += usage.costNanos;
            unpriced += usage.unpriced;
        }
    }

    private record Batch(long chat, long turn, long createdAt, String status, long attacks, long hunger,
                         long omitted, Map<String, Integer> actions, Usage usage) {
        String kind() {
            return attacks == 0 ? "hunger" : hunger == 0 ? "attacked" : "mixed";
        }

        boolean matches(String filter) {
            return switch (filter) {
                case "attacked" -> attacks > 0;
                case "hunger" -> hunger > 0;
                case "mixed" -> attacks > 0 && hunger > 0;
                default -> true;
            };
        }
    }

    public static JsonObject read(KikoHistory history, long from, long to, String model, long bucketMs,
                                  int tzOffset, String filter, int limit, int offset) throws SQLException {
        var total = new Totals();
        var byType = new LinkedHashMap<String, Totals>();
        var timeline = new TreeMap<Long, Map<String, Totals>>();
        var page = new LinkedHashMap<Long, JsonObject>();
        int matched = 0;
        long shift = tzOffset * 60_000L;
        if (history != null) {
            try (var s = history.query(BATCHES, OWNER, from, from, to, to, model, model, model, model);
                 var r = s.executeQuery()) {
                while (r.next()) {
                    var actions = new LinkedHashMap<String, Integer>();
                    String tools = r.getString("tools");
                    if (tools != null) {
                        for (String tool : tools.split(",")) {
                            if (!KikoAgent.isReadOnlyTool(tool)) actions.merge(tool, 1, Integer::sum);
                        }
                    }
                    var usage = new Usage(r.getLong("requests"), r.getLong("inputs"), r.getLong("cached"),
                        r.getLong("outputs"), r.getLong("nanos"), r.getLong("unpriced"));
                    var batch = new Batch(r.getLong("chat"), r.getLong("id"), r.getLong("created_at"),
                        r.getString("status"), r.getLong("attacks"), r.getLong("hunger"), r.getLong("omitted"), actions, usage);
                    total.add(batch);
                    byType.computeIfAbsent(batch.kind(), k -> new Totals()).add(batch);
                    long time = Math.floorDiv(batch.createdAt - shift, bucketMs) * bucketMs + shift;
                    timeline.computeIfAbsent(time, k -> new LinkedHashMap<>())
                        .computeIfAbsent(batch.kind(), k -> new Totals()).add(batch);
                    if (!batch.matches(filter)) continue;
                    if (matched++ >= offset && page.size() < limit) {
                        page.put(batch.turn, OpenAi.JSON.toJsonTree(batch).getAsJsonObject());
                    }
                }
            }
            // 只有本页需要完整通知，不扫描所有回答或工具输出。
            if (!page.isEmpty()) {
                String ids = String.join(",", java.util.Collections.nCopies(page.size(), "?"));
                try (var s = history.query("SELECT id, prompt, substr(answer,1,160) FROM turns WHERE id IN (" + ids + ")",
                         page.keySet().toArray()); var r = s.executeQuery()) {
                    while (r.next()) {
                        var row = page.get(r.getLong(1));
                        row.add("events", JsonParser.parseString(r.getString(2)).getAsJsonObject().get("events"));
                        row.addProperty("preview", r.getString(3));
                    }
                }
            }
        }
        return OpenAi.JSON.toJsonTree(Map.of("summary", total, "byType", byType, "timeline", timeline,
            "bucketMs", bucketMs, "history", page.values(), "matched", matched, "limit", limit, "offset", offset))
            .getAsJsonObject();
    }
}
