package top.spco.kiko.ai;

import top.spco.kiko.config.KikoAiConfig;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * OpenAI 官方组织用量与账单额度读取器（支持在线 Admin API 查询或读取离线 {@code quota_snapshot} 快照文件）。
 */
public final class KikoQuota {
    private KikoQuota() {}

    public static JsonObject readConfigured(KikoAiConfig config, Instant now, OpenAi.Transport transport)
        throws IOException, InterruptedException {
        JsonObject report;
        if (config != null && (!config.openAiProjectId().isEmpty() || !config.openAiAdminKey().isEmpty())) {
            if (config.openAiProjectId().isEmpty() || config.openAiAdminKey().isEmpty())
                throw new IOException("请在 ai.toml 中同时设置 openai_project_id 和 openai_admin_key。");
            try {
                report = read(config.openAiProjectId(), config.openAiAdminKey(), now, transport);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("请检查 ai.toml 中的 OpenAI 项目 ID 和管理员密钥格式。");
            }
        } else {
            if (config == null || config.quotaSnapshot() == null)
                throw new IOException("请在 ai.toml 中设置 openai_project_id 和 openai_admin_key，或设置 quota_snapshot。");
            try {
                report = JsonParser.parseString(Files.readString(config.quotaSnapshot())).getAsJsonObject();
            } catch (IOException | JsonParseException | IllegalStateException invalid) {
                throw new IOException("无法读取额度快照。请检查 quota_snapshot 指向的 JSON 文件。");
            }
        }
        JsonObject result = new JsonObject();
        for (String field : List.of("startTime", "endTime", "completions", "costs")) {
            if (!report.has(field) || report.get(field).isJsonNull()) throw new IOException("用量报告格式不受支持。");
            result.add(field, report.get(field));
        }
        for (String field : List.of("projectSpendLimit", "estimatedCompletionCost")) {
            if (report.get(field) instanceof JsonObject value) result.add(field, value);
        }
        return result;
    }

    public static JsonObject read(String project, String adminKey, Instant now, OpenAi.Transport transport)
        throws IOException, InterruptedException {
        if (project == null || !project.matches("proj_[a-zA-Z0-9_-]+")) {
            throw new IllegalArgumentException("请提供有效的 OpenAI 项目 ID（proj_ 开头）。");
        }
        if (adminKey == null || adminKey.isBlank()) throw new IllegalArgumentException("请在 ai.toml 中设置 openai_admin_key。");

        Instant end = now.truncatedTo(ChronoUnit.SECONDS);
        Instant start = end.atOffset(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        String query = "?start_time=" + start.getEpochSecond() + "&end_time=" + end.getEpochSecond()
            + "&bucket_width=1d&limit=31&project_ids%5B%5D=" + project + "&group_by%5B%5D=project_id";
        long requests = 0, inputTokens = 0, outputTokens = 0;
        Map<String, BigDecimal> totals = new TreeMap<>();
        List<JsonObject> usage = List.of();
        if (start.isBefore(end)) {
            String usageQuery = query + "&group_by%5B%5D=model&group_by%5B%5D=batch&group_by%5B%5D=service_tier";
            usage = rows("usage/completions", usageQuery, project, adminKey, transport);
            for (JsonObject row : usage) {
                requests = Math.addExact(requests, count(row.get("num_model_requests")));
                inputTokens = Math.addExact(inputTokens, count(row.get("input_tokens")));
                outputTokens = Math.addExact(outputTokens, count(row.get("output_tokens")));
            }
            for (JsonObject row : rows("costs", query, project, adminKey, transport)) {
                JsonObject amount = row.getAsJsonObject("amount");
                String currency = amount.get("currency").getAsString().toLowerCase(Locale.ROOT);
                if (!currency.matches("[a-z]{3}")) throw new IOException("OpenAI 返回了无效的货币代码。");
                totals.merge(currency, amount.get("value").getAsBigDecimal(), BigDecimal::add);
            }
        }
        Map<String, String> costs = new TreeMap<>();
        totals.forEach((currency, value) -> costs.put(currency, dollars(value)));
        var report = OpenAi.JSON.toJsonTree(Map.of(
            "projectId", project, "startTime", start.toString(), "endTime", end.toString(), "costs", costs,
            "completions", Map.of("requests", requests, "inputTokens", inputTokens, "outputTokens", outputTokens)
        )).getAsJsonObject();
        report.add("projectSpendLimit", readSpendLimit(project, adminKey, totals.get("usd"), transport));
        if (totals.isEmpty() && requests > 0) report.add("estimatedCompletionCost", estimate(usage, requests));
        return report;
    }

    private static JsonObject readSpendLimit(String project, String key, BigDecimal reportedUsd, OpenAi.Transport transport)
        throws InterruptedException {
        var uri = OpenAi.DEFAULT_BASE_URL.resolve("organization/projects/" + project + "/spend_limit");
        var result = new JsonObject();
        result.addProperty("status", "unavailable");
        try {
            var response = transport.send(OpenAi.request(uri, key, Duration.ofSeconds(10)).GET().build());
            if (response.status() != 200) {
                result.addProperty("httpStatus", response.status());
                if (response.status() == 404
                    && JsonParser.parseString(response.body()) instanceof JsonObject body
                    && body.get("error") instanceof JsonObject error
                    && "No project spend limit is configured.".equalsIgnoreCase(text(error, "message").strip())) {
                    result.addProperty("status", "not_configured");
                }
                return result;
            }
            var value = JsonParser.parseString(response.body()).getAsJsonObject();
            if (!"project.spend_limit".equals(text(value, "object")) || !"USD".equalsIgnoreCase(text(value, "currency"))
                || !"month".equals(text(value, "interval"))) return result;
            if (!(value.get("enforcement") instanceof JsonObject enforcement)) return result;
            String state = text(enforcement, "status");
            if (!state.equals("enforcing") && !state.equals("inactive")) return result;
            BigDecimal threshold = BigDecimal.valueOf(count(value.get("threshold_amount")), 2);
            result.addProperty("status", state);
            result.addProperty("monthlyLimitUsd", threshold.toPlainString());
            if (state.equals("enforcing") && reportedUsd != null) {
                result.addProperty("remainingByReportedCostsUsd", dollars(threshold.subtract(reportedUsd).max(BigDecimal.ZERO)));
            }
        } catch (IOException | JsonParseException | IllegalStateException | ArithmeticException invalid) {
            // 项目月度限额未配置或查询失败时不应阻断基础用量报表的正常展示。
        }
        return result;
    }

    private static JsonObject estimate(List<JsonObject> usage, long totalRequests) throws IOException {
        BigDecimal total = BigDecimal.ZERO;
        long pricedRequests = 0;
        for (var row : usage) {
            BigDecimal amount;
            try { amount = estimateRow(row); }
            catch (IOException | ArithmeticException invalid) { continue; }
            if (amount == null) continue;
            total = total.add(amount);
            pricedRequests += count(row.get("num_model_requests"));
        }
        var result = new JsonObject();
        if (pricedRequests > 0) result.addProperty("usd", dollars(total));
        result.addProperty("pricedRequests", pricedRequests);
        result.addProperty("unpricedRequests", totalRequests - pricedRequests);
        result.addProperty("priceSnapshotDate", KikoModelPrices.snapshotDate());
        return result;
    }

    private static BigDecimal estimateRow(JsonObject row) throws IOException {
        String model = text(row, "model");
        if (model.isEmpty()) return null;
        String tier = text(row, "service_tier");
        if (!tier.isEmpty() && !tier.equals("default") && !tier.equals("standard")) return null;
        var batch = row.get("batch");
        if (batch != null && !batch.isJsonNull()
            && (!(batch instanceof JsonPrimitive flag) || !flag.isBoolean() || flag.getAsBoolean())) return null;
        for (String field : List.of("input_audio_tokens", "input_cached_audio_tokens", "output_audio_tokens",
            "input_image_tokens", "input_cached_image_tokens", "output_image_tokens")) {
            if (optionalCount(row, field) > 0) return null;
        }
        var price = KikoModelPrices.rate(model);
        if (price == null) return null;
        long input = count(row.get("input_tokens"));
        long cached = optionalCount(row, "input_cached_tokens");
        if (cached > input || (cached > 0 && !price.has("cached_input"))) return null;
        BigDecimal total = price.get("input").getAsBigDecimal().multiply(BigDecimal.valueOf(input - cached))
            .add(price.get("output").getAsBigDecimal().multiply(BigDecimal.valueOf(count(row.get("output_tokens")))));
        if (cached > 0) total = total.add(price.get("cached_input").getAsBigDecimal().multiply(BigDecimal.valueOf(cached)));
        // 在费率目录细化缓存写入档位前，未单列的缓存写入按基础输入费率保守折算。
        return total.movePointLeft(6);
    }

    private static long optionalCount(JsonObject row, String field) throws IOException {
        var value = row.get(field);
        return value == null || value.isJsonNull() ? 0 : count(value);
    }

    private static String text(JsonObject row, String field) {
        var value = row.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }

    private static String dollars(BigDecimal value) {
        return value.setScale(6, RoundingMode.HALF_UP).toPlainString();
    }

    private static List<JsonObject> rows(String resource, String query, String project, String key, OpenAi.Transport transport)
        throws IOException, InterruptedException {
        List<JsonObject> rows = new ArrayList<>();
        Set<String> usedCursors = new HashSet<>();
        String nextPage = "";
        while (true) {
            String path = "organization/" + resource + query + nextPage;
            JsonObject response = OpenAi.read(transport, OpenAi.request(OpenAi.DEFAULT_BASE_URL.resolve(path), key, Duration.ofSeconds(10)).GET().build(),
                "OpenAI " + resource + " 查询");
            for (JsonElement bucket : response.getAsJsonArray("data")) {
                for (JsonElement entry : bucket.getAsJsonObject().getAsJsonArray("results")) {
                    JsonObject row = entry.getAsJsonObject();
                    JsonElement rowProject = row.get("project_id");
                    if (rowProject == null || !rowProject.isJsonPrimitive() || !project.equals(rowProject.getAsString())) {
                        throw new IOException("OpenAI 返回了无法核对项目归属的数据。");
                    }
                    rows.add(row);
                }
            }
            JsonElement hasMore = response.get("has_more");
            if (hasMore == null || !hasMore.isJsonPrimitive() || !hasMore.getAsJsonPrimitive().isBoolean()) {
                throw new IOException("OpenAI 返回了无效的分页数据。");
            }
            if (!hasMore.getAsBoolean()) return rows;
            JsonElement cursor = response.get("next_page");
            if (cursor == null || !cursor.isJsonPrimitive() || !cursor.getAsJsonPrimitive().isString()
                || cursor.getAsString().isBlank() || !usedCursors.add(cursor.getAsString())) {
                throw new IOException("OpenAI 返回了无效的分页游标。");
            }
            nextPage = "&page=" + URLEncoder.encode(cursor.getAsString(), StandardCharsets.UTF_8);
        }
    }

    private static long count(JsonElement value) throws IOException {
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                long count = value.getAsBigDecimal().longValueExact();
                if (count >= 0) return count;
            } catch (ArithmeticException | NumberFormatException ignored) {
            }
        }
        throw new IOException("OpenAI 返回了无效的用量。");
    }
}
