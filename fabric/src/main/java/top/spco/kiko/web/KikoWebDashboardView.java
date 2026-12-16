package top.spco.kiko.web;

import top.spco.kiko.ai.KikoModelPrices;
import top.spco.kiko.ai.KikoQuota;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.web.KikoWebServer.Backend;
import top.spco.kiko.web.KikoWebServer.LiveJob;
import top.spco.kiko.web.KikoWebServer.LiveSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Web 管理后台的仪表盘总览、时间序列分桶、工具调用排行及额度计费视图构建器。
 */
final class KikoWebDashboardView {
    private static final Logger LOG = LoggerFactory.getLogger(KikoWebDashboardView.class);
    private static final long QUOTA_CACHE_TTL_MILLIS = 60_000L;

    private record QuotaCache(long fetchedAt, KikoAiConfig config, JsonObject payload) {}

    private final Backend backend;
    private final OpenAi.Transport quotaTransport;
    private volatile QuotaCache quotaCache;

    KikoWebDashboardView(Backend backend, OpenAi.Transport quotaTransport) {
        this.backend = backend;
        this.quotaTransport = quotaTransport;
    }

    /**
     * 构建 {@code /api/dashboard} 全站总览、实时任务、时间趋势与多维统计 JSON。
     */
    JsonObject buildDashboard(Map<String, String> params, long now) {
        long from = KikoWebServer.longParam(params, "from", 0L);
        long to = KikoWebServer.longParam(params, "to", 0L);
        String model = params.getOrDefault("model", "").strip();

        var out = new JsonObject();
        out.addProperty("serverTime", now);

        LiveSnapshot live = backend.liveSnapshot();
        Map<String, String> names = backend.knownPlayerNames();
        KikoAiConfig ai = KikoWebServer.loadAiConfig(backend);

        var service = new JsonObject();
        service.addProperty("status", live.serviceStatus());
        service.addProperty("enabled", live.serviceEnabled());
        service.addProperty("onlinePlayers", live.onlinePlayers());
        service.addProperty("onlineFakePlayers", live.onlineFakePlayers());
        if (ai != null) {
            service.addProperty("activeProfile", ai.activeProfile());
            service.add("profiles", OpenAi.JSON.toJsonTree(ai.profiles()));
            service.addProperty("provider", ai.provider());
            service.addProperty("defaultModel", ai.defaultModel());
            service.add("configuredModels", OpenAi.JSON.toJsonTree(ai.models()));
            service.add("subagentModels", OpenAi.JSON.toJsonTree(ai.subagentModels()));
            service.addProperty("webSearch", ai.webSearch());
            service.addProperty("mcwWiki", ai.mcwWiki());
            service.addProperty("compactThresholdTokens", ai.compactThresholdTokens());
            service.addProperty("historyTurns", ai.historyTurns());
            service.addProperty("maxToolCalls", ai.maxToolCalls());
            service.addProperty("maxWorkers", ai.maxWorkers());
        } else {
            service.addProperty("activeProfile", "");
            service.add("profiles", new JsonArray());
            service.addProperty("provider", "");
            service.addProperty("defaultModel", "");
            service.add("configuredModels", new JsonArray());
            service.add("subagentModels", new JsonArray());
            service.addProperty("webSearch", false);
            service.addProperty("mcwWiki", false);
        }
        out.add("service", service);

        var liveJobs = new JsonArray();
        for (LiveJob job : live.jobs()) {
            var item = new JsonObject();
            item.addProperty("owner", job.owner());
            item.addProperty("ownerName", KikoWebServer.displayName(job.owner(), job.ownerName(), names));
            item.addProperty("online", job.online());
            item.addProperty("kind", job.kind());
            item.addProperty("chatId", job.chatId());
            item.addProperty("turnId", job.turnId());
            item.addProperty("prompt", job.prompt());
            item.addProperty("model", job.model());
            item.addProperty("activity", job.activity());
            item.addProperty("progress", job.progress());
            item.addProperty("modelRound", job.modelRound());
            item.addProperty("elapsedSeconds", job.elapsedSeconds());
            item.add("queued", OpenAi.JSON.toJsonTree(job.queued()));
            item.addProperty("inboxWaiting", job.inboxWaiting());
            if (job.inputTokens() >= 0) {
                item.addProperty("inputTokens", job.inputTokens());
                item.addProperty("inputEstimated", job.inputEstimated());
            }
            liveJobs.add(item);
        }
        out.add("liveJobs", liveJobs);

        Set<String> allModels = new LinkedHashSet<>();
        if (ai != null) {
            allModels.addAll(ai.models());
            for (String sub : ai.subagentModels()) {
                if (!sub.isBlank()) allModels.add(sub);
            }
        }

        Path chatsDb = backend.storagePaths().chatsDb();
        int tzOffset = Math.clamp((int) KikoWebServer.longParam(params, "tzOffset", 0L), -840, 840);
        long bucketMillis = chooseBucketMillis(from, to, now);
        if (chatsDb != null && Files.isRegularFile(chatsDb)) {
            try (var history = new KikoHistory(chatsDb)) {
                allModels.addAll(history.knownModels());
                var summary = history.summarizeUsage(from, to, model);
                var byModelRows = history.usageByModel(from, to);

                long cacheSavedNanos = 0L;
                var byModelJson = new JsonArray();
                for (var row : byModelRows) {
                    if (!model.isEmpty() && !model.equals(row.model())) continue;
                    String priceKey = pricedModelKey(row.model(), row.responseModel());
                    long saved = KikoModelPrices.estimateCacheSavedNanos(priceKey, row.usage().cachedInputTokens());
                    cacheSavedNanos += saved;
                    JsonObject entry = usageToJson(row.usage());
                    entry.addProperty("model", row.model());
                    entry.addProperty("cacheSavedNanos", saved);
                    entry.addProperty("cacheSavedUsd", KikoModelPrices.formatUsd(saved));
                    JsonObject rate = KikoModelPrices.rate(priceKey);
                    entry.add("unitPrice", rate != null ? rate : JsonNull.INSTANCE);
                    byModelJson.add(entry);
                }
                // 当启用单模型筛选时，仍在独立字段保留全模型分布供对比展示
                var allModelsBreakdownJson = new JsonArray();
                for (var row : byModelRows) {
                    String priceKey = pricedModelKey(row.model(), row.responseModel());
                    long saved = KikoModelPrices.estimateCacheSavedNanos(priceKey, row.usage().cachedInputTokens());
                    JsonObject entry = usageToJson(row.usage());
                    entry.addProperty("model", row.model());
                    entry.addProperty("cacheSavedNanos", saved);
                    entry.addProperty("cacheSavedUsd", KikoModelPrices.formatUsd(saved));
                    JsonObject rate = KikoModelPrices.rate(priceKey);
                    entry.add("unitPrice", rate != null ? rate : JsonNull.INSTANCE);
                    allModelsBreakdownJson.add(entry);
                }

                JsonObject usageJson = usageToJson(summary);
                usageJson.addProperty("cacheSavedNanos", cacheSavedNanos);
                usageJson.addProperty("cacheSavedUsd", KikoModelPrices.formatUsd(cacheSavedNanos));
                out.add("usage", usageJson);
                out.add("byModel", byModelJson);
                out.add("allModelsBreakdown", allModelsBreakdownJson);

                var bySourceJson = new JsonArray();
                for (var row : history.usageBySource(from, to, model)) {
                    JsonObject entry = usageToJson(row.usage());
                    entry.addProperty("source", row.source());
                    bySourceJson.add(entry);
                }
                out.add("bySource", bySourceJson);

                var byOwnerJson = new JsonArray();
                for (var row : history.usageByOwner(from, to, model, 50)) {
                    JsonObject entry = usageToJson(row.usage());
                    entry.addProperty("owner", row.owner());
                    entry.addProperty("ownerName", KikoWebServer.displayName(row.owner(), row.ownerName(), names));
                    entry.addProperty("online", live.onlineOwners().contains(row.owner()));
                    entry.addProperty("turnCount", row.turnCount());
                    byOwnerJson.add(entry);
                }
                out.add("byOwner", byOwnerJson);

                var timeline = new JsonObject();
                timeline.addProperty("bucketMillis", bucketMillis);
                var rawBuckets = history.usageTimeline(from, to, model, bucketMillis, tzOffset);
                timeline.add("buckets", buildTimelineJson(rawBuckets, from, to, now, bucketMillis, tzOffset));
                out.add("timeline", timeline);

                var toolsJson = new JsonArray();
                for (var t : history.summarizeTools(from, to, model)) {
                    var item = new JsonObject();
                    item.addProperty("tool", t.tool());
                    item.addProperty("calls", t.calls());
                    item.addProperty("okCalls", t.okCalls());
                    item.addProperty("errorCalls", t.errorCalls());
                    item.addProperty("skippedCalls", t.skippedCalls());
                    item.addProperty("limitCalls", t.limitCalls());
                    item.addProperty("totalDurationMs", t.totalDurationMs());
                    item.addProperty("avgDurationMs", t.calls() > 0 ? Math.round((double) t.totalDurationMs() / t.calls()) : 0L);
                    toolsJson.add(item);
                }
                out.add("tools", toolsJson);

                var recentJson = new JsonArray();
                for (var c : history.recentModelCalls(from, to, model, 40)) {
                    recentJson.add(KikoWebServer.modelCallToJson(c, names));
                }
                out.add("recentCalls", recentJson);

                var recentToolsJson = new JsonArray();
                for (var tc : history.recentToolCalls(from, to, model, "", 40)) {
                    recentToolsJson.add(KikoWebServer.toolCallToJson(tc, names));
                }
                out.add("recentToolCalls", recentToolsJson);
            } catch (SQLException failure) {
                LOG.warn("读取管理面板仪表盘统计失败", failure);
                populateEmptyAnalytics(out, bucketMillis);
            }
        } else {
            populateEmptyAnalytics(out, bucketMillis);
        }

        out.add("knownModels", OpenAi.JSON.toJsonTree(allModels));
        return out;
    }

    /**
     * 按工具名称与时间窗口查询最新工具调用流水（{@code /api/tools/calls}）。
     */
    JsonObject buildToolCalls(Map<String, String> params) {
        long from = KikoWebServer.longParam(params, "from", 0L);
        long to = KikoWebServer.longParam(params, "to", 0L);
        String model = params.getOrDefault("model", "").strip();
        String tool = params.getOrDefault("tool", "").strip();
        int limit = Math.clamp((int) KikoWebServer.longParam(params, "limit", 50L), 1, 150);

        var out = new JsonObject();
        var arr = new JsonArray();
        Path chatsDb = backend.storagePaths().chatsDb();
        if (chatsDb != null && Files.isRegularFile(chatsDb)) {
            Map<String, String> names = backend.knownPlayerNames();
            try (var history = new KikoHistory(chatsDb)) {
                for (var tc : history.recentToolCalls(from, to, model, tool, limit)) {
                    arr.add(KikoWebServer.toolCallToJson(tc, names));
                }
            } catch (SQLException ignored) {
            }
        }
        out.add("calls", arr);
        return out;
    }

    /**
     * 构建本地模型价格核算与官方项目账单视图（{@code /api/quota}）。
     */
    JsonObject buildQuota(Map<String, String> params, long now) {
        long from = KikoWebServer.longParam(params, "from", 0L);
        long to = KikoWebServer.longParam(params, "to", 0L);
        String model = params.getOrDefault("model", "").strip();
        boolean forceRefresh = "true".equalsIgnoreCase(params.getOrDefault("refresh", "false"));

        var out = new JsonObject();
        out.addProperty("priceSnapshotDate", KikoModelPrices.snapshotDate());

        Path chatsDb = backend.storagePaths().chatsDb();
        if (chatsDb != null && Files.isRegularFile(chatsDb)) {
            try (var history = new KikoHistory(chatsDb)) {
                var summary = history.summarizeUsage(from, to, model);
                var byModelRows = history.usageByModel(from, to);
                long savedTotal = 0L;
                var modelsArr = new JsonArray();
                for (var row : byModelRows) {
                    if (!model.isEmpty() && !model.equals(row.model())) continue;
                    String priceKey = pricedModelKey(row.model(), row.responseModel());
                    long saved = KikoModelPrices.estimateCacheSavedNanos(priceKey, row.usage().cachedInputTokens());
                    savedTotal += saved;
                    JsonObject entry = usageToJson(row.usage());
                    entry.addProperty("model", row.model());
                    entry.addProperty("cacheSavedUsd", KikoModelPrices.formatUsd(saved));
                    JsonObject rate = KikoModelPrices.rate(priceKey);
                    entry.add("unitPrice", rate != null ? rate : JsonNull.INSTANCE);
                    modelsArr.add(entry);
                }
                JsonObject local = usageToJson(summary);
                local.addProperty("cacheSavedUsd", KikoModelPrices.formatUsd(savedTotal));
                local.add("byModel", modelsArr);
                out.add("local", local);
            } catch (SQLException ignored) {
            }
        }
        if (!out.has("local")) {
            JsonObject local = usageToJson(new KikoHistory.UsageSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
            local.addProperty("cacheSavedUsd", "0.000000");
            local.add("byModel", new JsonArray());
            out.add("local", local);
        }

        out.add("official", readOfficialQuota(forceRefresh, now));
        return out;
    }

    private JsonObject readOfficialQuota(boolean forceRefresh, long now) {
        KikoAiConfig ai = KikoWebServer.loadAiConfig(backend);
        QuotaCache prev = quotaCache;
        if (!forceRefresh && prev != null && prev.config().equals(ai) && now - prev.fetchedAt() < QUOTA_CACHE_TTL_MILLIS) {
            return prev.payload().deepCopy();
        }
        boolean configured = ai != null && ((!ai.openAiProjectId().isEmpty() && !ai.openAiAdminKey().isEmpty())
            || ai.quotaSnapshot() != null);
        var official = new JsonObject();
        official.addProperty("configured", configured);
        official.addProperty("fetchedAt", now);
        if (!configured) {
            official.add("report", JsonNull.INSTANCE);
            official.add("error", JsonNull.INSTANCE);
            return official;
        }
        try {
            OpenAi.Transport effectiveTransport = quotaTransport != null ? quotaTransport : OpenAi.transport(ai);
            JsonObject report = KikoQuota.readConfigured(ai, Instant.ofEpochMilli(now), effectiveTransport);
            official.add("report", report);
            official.add("error", JsonNull.INSTANCE);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            official.add("report", JsonNull.INSTANCE);
            official.addProperty("error", "查询官方额度被中断。");
        } catch (IOException failure) {
            official.add("report", JsonNull.INSTANCE);
            official.addProperty("error", failure.getMessage());
        }
        quotaCache = new QuotaCache(now, ai, official);
        return official.deepCopy();
    }

    private static void populateEmptyAnalytics(JsonObject out, long bucketMillis) {
        JsonObject empty = usageToJson(new KikoHistory.UsageSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        empty.addProperty("cacheSavedNanos", 0L);
        empty.addProperty("cacheSavedUsd", "0.000000");
        out.add("usage", empty);
        out.add("byModel", new JsonArray());
        out.add("allModelsBreakdown", new JsonArray());
        out.add("bySource", new JsonArray());
        out.add("byOwner", new JsonArray());
        var timeline = new JsonObject();
        timeline.addProperty("bucketMillis", bucketMillis);
        timeline.add("buckets", new JsonArray());
        out.add("timeline", timeline);
        out.add("tools", new JsonArray());
        out.add("recentCalls", new JsonArray());
        out.add("recentToolCalls", new JsonArray());
    }

    static long chooseBucketMillis(long from, long to, long now) {
        long end = to > 0 ? to : now;
        if (from <= 0 || end <= from) return 86_400_000L;
        long span = end - from;
        if (span <= 6L * 3600_000L) return 10L * 60_000L;
        if (span <= 48L * 3600_000L) return 3600_000L;
        if (span <= 14L * 86_400_000L) return 6L * 3600_000L;
        return 86_400_000L;
    }

    private static JsonObject usageToJson(KikoHistory.UsageSummary u) {
        var json = new JsonObject();
        json.addProperty("requests", u.requests());
        json.addProperty("completedRequests", u.completedRequests());
        json.addProperty("failedRequests", u.failedRequests());
        json.addProperty("inputTokens", u.inputTokens());
        json.addProperty("cachedInputTokens", u.cachedInputTokens());
        json.addProperty("cacheWriteTokens", u.cacheWriteTokens());
        json.addProperty("outputTokens", u.outputTokens());
        json.addProperty("reasoningTokens", u.reasoningTokens());
        json.addProperty("webSearches", u.webSearches());
        json.addProperty("pricedRequests", u.pricedRequests());
        json.addProperty("unpricedRequests", u.unpricedRequests());
        json.addProperty("costNanos", u.costNanos());
        json.addProperty("costUsd", u.costUsd());
        return json;
    }

    private static String pricedModelKey(String model, String responseModel) {
        if (KikoModelPrices.rate(model) != null) return model;
        if (responseModel != null && !responseModel.isBlank() && KikoModelPrices.rate(responseModel) != null) {
            return responseModel;
        }
        return model;
    }

    /**
     * 对时间序列分桶补齐空桶（最多 200 个连续桶），确保趋势柱状图时间轴均匀连续。
     */
    private static JsonArray buildTimelineJson(List<KikoHistory.TimelineBucket> rawBuckets,
                                               long from, long to, long now, long bucketMillis, int tzOffsetMinutes) {
        long step = Math.max(60_000L, bucketMillis);
        long end = to > 0 ? to : now;
        if (from > 0 && end >= from) {
            long shiftMs = Math.clamp(tzOffsetMinutes, -840, 840) * 60_000L;
            long firstBucket = Math.floorDiv(from - shiftMs, step) * step + shiftMs;
            long lastBucket = Math.floorDiv(end - shiftMs, step) * step + shiftMs;
            long count = (lastBucket - firstBucket) / step + 1;
            if (count >= 1 && count <= 200) {
                Map<Long, KikoHistory.TimelineBucket> byStart = new HashMap<>();
                for (var b : rawBuckets) byStart.put(b.bucketStart(), b);
                var filled = new JsonArray();
                for (long ts = firstBucket; ts <= lastBucket; ts += step) {
                    var b = byStart.get(ts);
                    filled.add(timelineBucketToJson(b != null ? b : new KikoHistory.TimelineBucket(ts, 0, 0, 0, 0, 0)));
                }
                return filled;
            }
        }
        var arr = new JsonArray();
        for (var b : rawBuckets) {
            arr.add(timelineBucketToJson(b));
        }
        return arr;
    }

    private static JsonObject timelineBucketToJson(KikoHistory.TimelineBucket b) {
        var item = new JsonObject();
        item.addProperty("bucketStart", b.bucketStart());
        item.addProperty("requests", b.requests());
        item.addProperty("inputTokens", b.inputTokens());
        item.addProperty("cachedInputTokens", b.cachedInputTokens());
        item.addProperty("outputTokens", b.outputTokens());
        item.addProperty("costNanos", b.costNanos());
        item.addProperty("costUsd", KikoModelPrices.formatUsd(b.costNanos()));
        return item;
    }
}
