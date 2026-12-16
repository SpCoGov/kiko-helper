package top.spco.kiko.web;

import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoModelPrices;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoEventHistory;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.web.KikoWebServer.Backend;
import top.spco.kiko.web.KikoWebServer.LiveJob;
import top.spco.kiko.web.KikoWebServer.LiveSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Web 管理后台的对话分页列表、单段对话详情（含修订指纹、滑窗轮次与按需工具 IO）视图构建器。
 */
final class KikoWebChatView {
    private static final Logger LOG = LoggerFactory.getLogger(KikoWebChatView.class);
    private static final String CRASH_RECOVERY_PLACEHOLDER = "未确认完成。如服务曾中断，请先核实已执行的操作。";

    private record SkillsMetaCache(long fetchedAt, Path skillsDir, SkillCatalog catalog,
                                   List<SkillCatalog.SkillDetail> details) {}

    private final Backend backend;
    private volatile SkillsMetaCache skillsMetaCache;

    KikoWebChatView(Backend backend) {
        this.backend = backend;
    }

    void invalidateSkillsMetaCache() {
        skillsMetaCache = null;
    }

    private SkillsMetaCache loadSkillsMeta(Path skillsDir, long now) {
        SkillsMetaCache prev = skillsMetaCache;
        if (prev != null && Objects.equals(prev.skillsDir(), skillsDir) && now - prev.fetchedAt() < 5_000L) {
            return prev;
        }
        SkillCatalog catalog = null;
        try {
            catalog = SkillCatalog.load(skillsDir);
        } catch (IOException ignored) {
        }
        List<SkillCatalog.SkillDetail> details = SkillCatalog.inspectAll(skillsDir);
        var next = new SkillsMetaCache(now, skillsDir, catalog, details);
        skillsMetaCache = next;
        return next;
    }

    /**
     * 构建所有用户对话分页列表（{@code /api/chats}）。
     */
    JsonObject buildChatsList(Map<String, String> params) {
        long from = KikoWebServer.longParam(params, "from", 0L);
        long to = KikoWebServer.longParam(params, "to", 0L);
        String model = params.getOrDefault("model", "").strip();
        String owner = params.getOrDefault("owner", "").strip();
        String keyword = params.getOrDefault("q", "").strip();
        int limit = Math.clamp((int) KikoWebServer.longParam(params, "limit", 30L), 1, 100);
        int offset = Math.max(0, (int) KikoWebServer.longParam(params, "offset", 0L));

        var out = new JsonObject();
        out.addProperty("limit", limit);
        out.addProperty("offset", offset);

        Path chatsDb = backend.storagePaths().chatsDb();
        if (chatsDb == null || !Files.isRegularFile(chatsDb)) {
            out.addProperty("total", 0);
            out.add("chats", new JsonArray());
            return out;
        }

        LiveSnapshot live = backend.liveSnapshot();
        Map<String, String> names = backend.knownPlayerNames();
        Set<String> extraOwnerIds = resolveMatchingOwnerIds(owner, names);

        try (var history = new KikoHistory(chatsDb)) {
            int total = history.countAllChats(from, to, model, owner, extraOwnerIds, keyword);
            if (total == 0 && offset > 0) {
                offset = 0;
                out.addProperty("offset", 0);
            } else if (offset >= total && total > 0) {
                offset = ((total - 1) / limit) * limit;
                out.addProperty("offset", offset);
            }
            var list = history.listAllChats(from, to, model, owner, extraOwnerIds, keyword, limit, offset);
            var arr = new JsonArray();
            for (var c : list) {
                var item = chatSummaryToJson(c, names, live.onlineOwners());
                if (KikoEventHistory.OWNER.equals(c.owner())) {
                    var latest = history.listChatTurnsWindow(c.id(), 0, 1);
                    item.addProperty("preview", eventPreview(lastEventPrompt(latest)));
                }
                arr.add(item);
            }
            out.addProperty("total", total);
            out.add("chats", arr);
        } catch (SQLException failure) {
            LOG.warn("读取对话列表失败", failure);
            out.addProperty("total", 0);
            out.add("chats", new JsonArray());
        }
        return out;
    }

    /**
     * 构建单段对话的完整详情（{@code /api/chats/detail}），支持增量修订校验、历史轮次向上翻页与实时遥测合并。
     */
    JsonObject buildChatDetail(long chatId, Map<String, String> params, long now) throws IOException {
        Path chatsDb = backend.storagePaths().chatsDb();
        if (chatsDb == null || !Files.isRegularFile(chatsDb)) return null;

        String clientRev = params.getOrDefault("rev", "").strip();
        int turnLimit = (int) Math.clamp(KikoWebServer.longParam(params, "turnLimit", 0L), 0L, 500L);
        long beforeTurnParam = Math.max(0L, KikoWebServer.longParam(params, "beforeTurn", 0L));
        boolean omitToolIo = "1".equals(params.get("omitToolIo")) || "true".equalsIgnoreCase(params.get("omitToolIo"));
        boolean onlyTurns = "1".equals(params.get("onlyTurns")) || "true".equalsIgnoreCase(params.get("onlyTurns"));
        boolean windowed = turnLimit > 0 || beforeTurnParam > 0;

        LiveSnapshot live = onlyTurns
            ? new LiveSnapshot("", true, 0, 0, List.of(), Set.of())
            : backend.liveSnapshot();
        Map<String, String> names = onlyTurns ? Map.of() : backend.knownPlayerNames();
        try (var history = new KikoHistory(chatsDb)) {
            var summary = history.findChatSummary(chatId);
            if (summary == null) return null;

            LiveJob activeJob = null;
            for (LiveJob j : live.jobs()) {
                if (j.chatId() == chatId) {
                    activeJob = j;
                    break;
                }
            }

            KikoAiConfig ai = onlyTurns ? null : KikoWebServer.loadAiConfig(backend);
            Path cfgDir = onlyTurns ? null : backend.storagePaths().configDir();
            Path skillsDir = cfgDir == null ? null : cfgDir.resolve("skills");
            SkillsMetaCache skillsMeta = onlyTurns ? null : loadSkillsMeta(skillsDir, now);
            boolean ownerOnline = !onlyTurns && live.onlineOwners().contains(summary.owner());
            String resolvedOwnerName = summary.ownerName();
            if (!onlyTurns && (resolvedOwnerName == null || resolvedOwnerName.isBlank())) {
                resolvedOwnerName = names.getOrDefault(summary.owner().toLowerCase(Locale.ROOT), "");
            }

            String chatSkillsIndex = "";
            int chatBuiltinSkillsCount = 0;
            int chatCustomSkillsCount = 0;
            int chatScopedSkillsCount = 0;
            if (!onlyTurns && skillsMeta != null) {
                if (skillsMeta.catalog() != null) {
                    chatSkillsIndex = skillsMeta.catalog().forOwner(summary.owner(), resolvedOwnerName).index();
                }
                for (var sd : skillsMeta.details()) {
                    if (!sd.enabled() || !sd.error().isEmpty()) continue;
                    if (!SkillCatalog.matchesUser(sd.allowedUsers(), summary.owner(), resolvedOwnerName)) continue;
                    if (sd.builtin() && !sd.overridden()) chatBuiltinSkillsCount++;
                    else chatCustomSkillsCount++;
                    if (!sd.allowedUsers().isEmpty()) chatScopedSkillsCount++;
                }
            }

            var note = history.chatNote(chatId);
            String revision;
            if (activeJob == null) {
                long maxTurnFin = history.maxChatTurnFinishedAt(chatId);
                long maxModelId = history.maxChatModelCallId(chatId);
                long maxToolId = history.maxChatToolCallId(chatId);
                String envSig = onlyTurns ? "" : Integer.toString(Objects.hash(
                    resolvedOwnerName,
                    ownerOnline,
                    chatSkillsIndex,
                    chatBuiltinSkillsCount,
                    chatCustomSkillsCount,
                    chatScopedSkillsCount,
                    ai != null ? ai.activeProfile() : "",
                    ai != null ? ai.defaultModel() : "",
                    ai != null ? ai.compactThresholdTokens() : 0,
                    ai != null ? ai.historyTurns() : 0,
                    ai != null ? ai.maxToolCalls() : 0,
                    ai != null ? ai.maxOutputTokens() : 0,
                    ai != null ? ai.contextWindows() : Map.of()
                ));
                revision = summary.updatedAt() + ":" + summary.turnCount() + ":" + summary.active() + ":" + summary.model()
                    + ":" + (note != null ? note.updatedAt() + ":" + note.throughTurn() : "0")
                    + ":" + maxTurnFin + ":" + maxModelId + ":" + maxToolId + ":" + history.maxChatTimingId(chatId) + ":" + envSig;
                if (beforeTurnParam > 0) revision += ":before:" + beforeTurnParam + ":" + turnLimit;
                if (!onlyTurns && !clientRev.isEmpty() && clientRev.equals(revision)) {
                    var unchanged = new JsonObject();
                    unchanged.addProperty("unchanged", true);
                    unchanged.addProperty("revision", revision);
                    return unchanged;
                }
            } else {
                revision = "live:" + now + ":" + activeJob.turnId() + ":" + activeJob.modelRound() + ":" + activeJob.elapsedSeconds();
            }

            List<KikoHistory.TurnRecord> turns;
            int olderTurnsCount;
            if (windowed) {
                int effectiveLimit = turnLimit > 0 ? turnLimit : 30;
                turns = history.listChatTurnsWindow(chatId, beforeTurnParam, effectiveLimit);
                olderTurnsCount = turns.isEmpty() ? 0 : history.countChatTurnsBefore(chatId, turns.getFirst().id());
            } else {
                turns = history.listTurns(chatId, 0, 0, "");
                olderTurnsCount = 0;
            }

            long minTurn = turns.isEmpty() ? 1L : turns.getFirst().id();
            long maxTurn = turns.isEmpty() ? 0L : turns.getLast().id();
            boolean includeUnattached = !onlyTurns;

            List<KikoHistory.ModelCallRecord> modelCalls = windowed
                ? history.listChatModelCallsWindow(chatId, minTurn, maxTurn, includeUnattached)
                : history.listChatModelCalls(chatId);

            KikoTelemetry liveTelemetry = !onlyTurns && activeJob != null ? backend.liveChatTelemetry(chatId) : null;
            List<KikoTelemetry.ModelCall> liveModelSnap = liveTelemetry != null ? liveTelemetry.modelCallsSnapshot() : List.of();
            List<KikoTelemetry.ToolCall> liveToolSnap = liveTelemetry != null ? liveTelemetry.toolCallsSnapshot() : List.of();

            Map<Long, JsonArray> modelsByTurn = new HashMap<>();
            var unattachedModels = new JsonArray();
            for (var mc : modelCalls) {
                JsonObject mcJson = KikoWebServer.modelCallToJson(mc, names);
                if (mc.turnId() > 0) {
                    modelsByTurn.computeIfAbsent(mc.turnId(), ignored -> new JsonArray()).add(mcJson);
                } else {
                    unattachedModels.add(mcJson);
                }
            }
            long liveTurnId = activeJob != null ? activeJob.turnId() : 0L;
            String liveOwner = summary.owner();
            String liveOwnerName = summary.ownerName();
            if (!onlyTurns) {
                for (var mc : liveModelSnap) {
                    JsonObject mcJson = liveModelCallToJson(mc, liveOwner, liveOwnerName, chatId, liveTurnId, names);
                    if (liveTurnId > 0) {
                        modelsByTurn.computeIfAbsent(liveTurnId, ignored -> new JsonArray()).add(mcJson);
                    } else {
                        unattachedModels.add(mcJson);
                    }
                }
            }

            Map<Long, JsonArray> toolsByTurn = new HashMap<>();
            var unattachedTools = new JsonArray();
            if (omitToolIo) {
                for (var tc : history.listChatToolCallStubsWindow(chatId, minTurn, maxTurn, includeUnattached)) {
                    JsonObject tcJson = KikoWebServer.toolCallStubToJson(tc, names);
                    if (tc.turnId() > 0) {
                        toolsByTurn.computeIfAbsent(tc.turnId(), ignored -> new JsonArray()).add(tcJson);
                    } else {
                        unattachedTools.add(tcJson);
                    }
                }
            } else {
                List<KikoHistory.ToolCallRecord> toolCalls = windowed
                    ? history.listChatToolCallsWindow(chatId, minTurn, maxTurn, includeUnattached)
                    : history.listChatToolCalls(chatId);
                for (var tc : toolCalls) {
                    JsonObject tcJson = KikoWebServer.toolCallToJson(tc, names);
                    if (tc.turnId() > 0) {
                        toolsByTurn.computeIfAbsent(tc.turnId(), ignored -> new JsonArray()).add(tcJson);
                    } else {
                        unattachedTools.add(tcJson);
                    }
                }
            }
            if (!onlyTurns) {
                for (var tc : liveToolSnap) {
                    JsonObject tcJson = liveToolCallToJson(tc, liveOwner, liveOwnerName, chatId, liveTurnId, names);
                    if (liveTurnId > 0) {
                        toolsByTurn.computeIfAbsent(liveTurnId, ignored -> new JsonArray()).add(tcJson);
                    } else {
                        unattachedTools.add(tcJson);
                    }
                }
            }

            Map<Long, JsonArray> timingsByTurn = new HashMap<>();
            for (var entry : history.listTimings(chatId, minTurn, maxTurn, includeUnattached)) {
                timingsByTurn.computeIfAbsent(entry.turnId(), ignored -> new JsonArray()).add(OpenAi.JSON.toJsonTree(entry.timing()));
            }
            if (liveTelemetry != null) {
                for (var timing : liveTelemetry.timingsSnapshot()) {
                    timingsByTurn.computeIfAbsent(liveTurnId, ignored -> new JsonArray()).add(OpenAi.JSON.toJsonTree(timing));
                }
            }

            var turnsJson = new JsonArray();
            for (var t : turns) {
                var tj = new JsonObject();
                tj.addProperty("id", t.id());
                tj.addProperty("prompt", t.prompt());
                String answerText = t.answer();
                if ("running".equals(t.status()) && CRASH_RECOVERY_PLACEHOLDER.equals(answerText)
                    && ((activeJob != null && activeJob.turnId() == t.id()) || "读取中".equals(live.serviceStatus()))) {
                    answerText = "";
                }
                tj.addProperty("answer", answerText);
                tj.addProperty("model", t.model());
                tj.addProperty("status", t.status());
                tj.addProperty("createdAt", t.createdAt());
                tj.addProperty("finishedAt", t.finishedAt());
                tj.add("modelCalls", modelsByTurn.getOrDefault(t.id(), new JsonArray()));
                tj.add("toolCalls", toolsByTurn.getOrDefault(t.id(), new JsonArray()));
                tj.add("timings", timingsByTurn.getOrDefault(t.id(), new JsonArray()));
                turnsJson.add(tj);
            }

            var out = new JsonObject();
            out.addProperty("revision", revision);
            out.add("unattachedTimings", timingsByTurn.getOrDefault(0L, new JsonArray()));
            out.addProperty("firstTurnIndex", olderTurnsCount);
            out.addProperty("olderTurnsCount", olderTurnsCount);
            out.addProperty("hasOlderTurns", olderTurnsCount > 0);
            out.addProperty("oldestTurnId", turns.isEmpty() ? 0L : turns.getFirst().id());

            if (onlyTurns) {
                out.add("turns", turnsJson);
                return out;
            }

            out.add("chat", chatSummaryToJson(summary, names, live.onlineOwners()));
            if (note != null) {
                var noteJson = new JsonObject();
                noteJson.addProperty("throughTurn", note.throughTurn());
                noteJson.addProperty("text", note.text());
                noteJson.addProperty("updatedAt", note.updatedAt());
                out.add("note", noteJson);
            } else {
                out.add("note", JsonNull.INSTANCE);
            }

            String effectiveModel = activeJob != null && !activeJob.model().isBlank() ? activeJob.model()
                : !summary.model().isBlank() ? summary.model()
                : ai != null ? ai.defaultModel() : "";

            // 系统提示词与当前对话玩家可用的技能检索目录（跨 5s 刷新复用缓存）
            var sysPromptJson = new JsonObject();
            sysPromptJson.addProperty("model", effectiveModel);
            boolean event = KikoEventHistory.OWNER.equals(summary.owner());
            if (event) {
                var muted = lastEventPrompt(turns).get("public_chat_disabled");
                sysPromptJson.addProperty("permissionKnown", muted != null && muted.isJsonPrimitive());
                sysPromptJson.addProperty("text", KikoAgent.worldEventInstructions(
                    muted != null && muted.isJsonPrimitive() && muted.getAsBoolean()));
            } else {
                sysPromptJson.addProperty("text", KikoAgent.instructions(effectiveModel, ai, null));
            }
            sysPromptJson.addProperty("enabledSkills", chatSkillsIndex);
            sysPromptJson.addProperty("builtinSkillsCount", chatBuiltinSkillsCount);
            sysPromptJson.addProperty("customSkillsCount", chatCustomSkillsCount);
            sysPromptJson.addProperty("scopedSkillsCount", chatScopedSkillsCount);
            out.add("systemPrompt", sysPromptJson);

            out.add("contextWindow", buildContextWindowJson(history, chatId, activeJob, liveModelSnap, ai, effectiveModel, event));
            out.add("turns", turnsJson);
            out.add("unattachedModelCalls", unattachedModels);
            out.add("unattachedToolCalls", unattachedTools);
            return out;
        } catch (SQLException failure) {
            LOG.warn("读取对话 #{} 详情失败", chatId, failure);
            throw new IOException("读取对话数据库失败。", failure);
        }
    }

    private static JsonObject buildContextWindowJson(KikoHistory history, long chatId, LiveJob activeJob,
                                                     List<KikoTelemetry.ModelCall> liveModelSnap,
                                                     KikoAiConfig ai, String effectiveModel, boolean event) throws SQLException {
        long beforeTurn = activeJob != null && activeJob.turnId() > 0 ? activeJob.turnId() : Long.MAX_VALUE;
        var counts = history.counts(chatId, beforeTurn);
        var agg = history.summarizeChatModelCalls(chatId);

        long lastInputTokens = -1L;
        long lastCachedTokens = 0L;
        long lastOutputTokens = 0L;
        boolean inputEstimated = false;
        String tokenSource = "尚无模型请求计数";
        if (activeJob != null && activeJob.inputTokens() >= 0) {
            lastInputTokens = activeJob.inputTokens();
            inputEstimated = activeJob.inputEstimated();
            tokenSource = inputEstimated ? "当前任务实时估算" : "当前任务实时计数";
            for (int i = liveModelSnap.size() - 1; i >= 0; i--) {
                var mc = liveModelSnap.get(i);
                if ("main".equals(mc.source()) && mc.inputTokens() > 0) {
                    lastCachedTokens = mc.cachedInputTokens();
                    lastOutputTokens = mc.outputTokens();
                    break;
                }
            }
        } else if (agg.lastMainInput() > 0) {
            lastInputTokens = agg.lastMainInput();
            lastCachedTokens = agg.lastMainCached();
            lastOutputTokens = agg.lastMainOutput();
            tokenSource = "最近一轮主模型输入";
        }

        long totalIn = agg.totalIn();
        long totalCached = agg.totalCached();
        long totalOut = agg.totalOut();
        long totalCostNanos = agg.totalCostNanos();
        for (var mc : liveModelSnap) {
            totalIn += mc.inputTokens();
            totalCached += mc.cachedInputTokens();
            totalOut += mc.outputTokens();
            if (mc.costNanos() != null) totalCostNanos += mc.costNanos();
        }

        int compactThreshold = ai != null ? ai.compactThresholdTokens() : 32000;
        int maxOutputTokens = ai != null ? ai.maxOutputTokens() : KikoAiConfig.DEFAULT_MAX_OUTPUT_TOKENS;
        int maxToolCalls = ai != null ? ai.maxToolCalls() : KikoAgent.MAX_TOOL_CALLS;
        int historyTurnsLimit = event ? 0 : ai != null ? ai.historyTurns() : 5;
        Integer modelWindow = ai != null && !effectiveModel.isEmpty() ? ai.contextWindows().get(effectiveModel) : null;

        var ctxJson = new JsonObject();
        ctxJson.addProperty("model", effectiveModel);
        ctxJson.addProperty("lastInputTokens", lastInputTokens);
        ctxJson.addProperty("lastCachedTokens", lastCachedTokens);
        ctxJson.addProperty("lastOutputTokens", lastOutputTokens);
        ctxJson.addProperty("inputEstimated", inputEstimated);
        ctxJson.addProperty("tokenSource", tokenSource);
        ctxJson.addProperty("compactThresholdTokens", compactThreshold);
        if (lastInputTokens >= 0 && compactThreshold > 0) {
            ctxJson.addProperty("compactPercent", Math.round((lastInputTokens * 1000.0) / compactThreshold) / 10.0);
            ctxJson.addProperty("remainingBeforeCompact", Math.max(0L, compactThreshold - lastInputTokens));
        } else {
            ctxJson.add("compactPercent", JsonNull.INSTANCE);
            ctxJson.add("remainingBeforeCompact", JsonNull.INSTANCE);
        }
        if (modelWindow != null && modelWindow > 0) {
            ctxJson.addProperty("modelWindowTokens", modelWindow);
            if (lastInputTokens >= 0) {
                ctxJson.addProperty("modelWindowPercent", Math.round((lastInputTokens * 1000.0) / modelWindow) / 10.0);
            } else {
                ctxJson.add("modelWindowPercent", JsonNull.INSTANCE);
            }
        } else {
            ctxJson.add("modelWindowTokens", JsonNull.INSTANCE);
            ctxJson.add("modelWindowPercent", JsonNull.INSTANCE);
        }
        ctxJson.addProperty("maxOutputTokens", maxOutputTokens);
        ctxJson.addProperty("maxToolCalls", maxToolCalls);
        ctxJson.addProperty("historyTurnsLimit", historyTurnsLimit);
        ctxJson.addProperty("totalTurns", counts.total());
        ctxJson.addProperty("summarizedTurns", counts.summarized());
        ctxJson.addProperty("pendingTurns", event ? 0 : counts.pending());
        ctxJson.addProperty("carriedRawTurns", historyTurnsLimit == 0 ? 0 : Math.min(historyTurnsLimit, counts.pending()));
        ctxJson.addProperty("willFoldBeforeNextTurn", historyTurnsLimit > 0 && counts.pending() > historyTurnsLimit);
        ctxJson.addProperty("sessionRequests", agg.requests() + liveModelSnap.size());
        ctxJson.addProperty("sessionInputTokens", totalIn);
        ctxJson.addProperty("sessionCachedTokens", totalCached);
        ctxJson.addProperty("sessionOutputTokens", totalOut);
        ctxJson.addProperty("sessionCostUsd", KikoModelPrices.formatUsd(totalCostNanos));
        return ctxJson;
    }

    /**
     * 按单条记录 ID 或会话轮次按需读取完整工具调用参数与返回内容（{@code /api/tools/io}）。
     */
    JsonObject buildToolCallIo(Map<String, String> params) throws IOException {
        Path chatsDb = backend.storagePaths().chatsDb();
        if (chatsDb == null || !Files.isRegularFile(chatsDb)) return null;

        long id = KikoWebServer.longParam(params, "id", 0L);
        long chatId = KikoWebServer.longParam(params, "chatId", 0L);
        boolean hasTurn = params.containsKey("turnId");
        long turnId = KikoWebServer.longParam(params, "turnId", 0L);

        try (var history = new KikoHistory(chatsDb)) {
            if (id > 0) {
                var tc = history.findToolCall(id);
                if (tc == null) return null;
                var json = new JsonObject();
                json.addProperty("id", tc.id());
                json.addProperty("arguments", tc.arguments() == null ? "" : tc.arguments());
                json.addProperty("output", tc.output() == null ? "" : tc.output());
                return json;
            }
            if (chatId > 0 && hasTurn) {
                var items = new JsonArray();
                for (var tc : history.listTurnToolCalls(chatId, turnId)) {
                    var json = new JsonObject();
                    json.addProperty("id", tc.id());
                    json.addProperty("arguments", tc.arguments() == null ? "" : tc.arguments());
                    json.addProperty("output", tc.output() == null ? "" : tc.output());
                    items.add(json);
                }
                var out = new JsonObject();
                out.add("items", items);
                return out;
            }
            return null;
        } catch (SQLException failure) {
            LOG.warn("按需读取工具调用内容失败", failure);
            throw new IOException("读取工具调用数据库失败。", failure);
        }
    }

    private static JsonObject lastEventPrompt(List<KikoHistory.TurnRecord> turns) {
        if (!turns.isEmpty()) {
            try {
                var value = JsonParser.parseString(turns.getLast().prompt());
                if (value.isJsonObject()) return value.getAsJsonObject();
            } catch (JsonParseException ignored) {
                // 旧记录可能只有文本，仍可按原文查看。
            }
        }
        return new JsonObject();
    }

    private static String eventPreview(JsonObject prompt) {
        int attacks = 0, hunger = 0;
        if (prompt.get("events") instanceof JsonArray events) {
            for (var el : events) {
                if (!(el instanceof JsonObject e) || !(e.get("event") instanceof JsonPrimitive kind)) continue;
                if ("attacked".equals(kind.getAsString())) attacks++;
                if ("hunger".equals(kind.getAsString())) hunger++;
            }
        }
        if (attacks + hunger == 0) return "麦泽的世界事件记录";
        return "最近一轮 · " + (attacks > 0 ? "被攻击 " + attacks + " 次" : "")
            + (attacks > 0 && hunger > 0 ? " · " : "") + (hunger > 0 ? "饥饿度下降 " + hunger + " 次" : "");
    }

    private static JsonObject chatSummaryToJson(KikoHistory.ChatSummary c, Map<String, String> names, Set<String> online) {
        var json = new JsonObject();
        json.addProperty("id", c.id());
        json.addProperty("owner", c.owner());
        json.addProperty("ownerName", KikoWebServer.displayName(c.owner(), c.ownerName(), names));
        json.addProperty("online", online.contains(c.owner()));
        json.addProperty("model", c.model());
        json.addProperty("active", c.active());
        json.addProperty("createdAt", c.createdAt());
        json.addProperty("updatedAt", c.updatedAt());
        json.addProperty("turnCount", c.turnCount());
        json.addProperty("preview", c.preview());
        return json;
    }

    private static JsonObject liveModelCallToJson(KikoTelemetry.ModelCall c, String owner, String ownerName,
                                                  long chatId, long turnId, Map<String, String> names) {
        var json = new JsonObject();
        json.addProperty("id", 0L);
        json.addProperty("createdAt", c.createdAt());
        json.addProperty("owner", owner);
        json.addProperty("ownerName", KikoWebServer.displayName(owner, ownerName, names));
        json.addProperty("chatId", chatId);
        json.addProperty("turnId", turnId);
        json.addProperty("source", c.source());
        json.addProperty("provider", c.provider());
        json.addProperty("model", c.model());
        json.addProperty("inputTokens", c.inputTokens());
        json.addProperty("cachedInputTokens", c.cachedInputTokens());
        json.addProperty("cacheWriteTokens", c.cacheWriteTokens());
        json.addProperty("outputTokens", c.outputTokens());
        json.addProperty("reasoningTokens", c.reasoningTokens());
        json.addProperty("webSearches", c.webSearches());
        json.addProperty("priced", c.costNanos() != null);
        json.addProperty("costUsd", c.costNanos() == null ? "0.000000" : KikoModelPrices.formatUsd(c.costNanos()));
        json.addProperty("durationMs", c.durationMs());
        json.addProperty("status", c.status());
        return json;
    }

    private static JsonObject liveToolCallToJson(KikoTelemetry.ToolCall c, String owner, String ownerName,
                                                 long chatId, long turnId, Map<String, String> names) {
        var json = new JsonObject();
        json.addProperty("id", 0L);
        json.addProperty("createdAt", c.createdAt());
        json.addProperty("owner", owner);
        json.addProperty("ownerName", KikoWebServer.displayName(owner, ownerName, names));
        json.addProperty("chatId", chatId);
        json.addProperty("turnId", turnId);
        json.addProperty("source", c.source());
        json.addProperty("model", c.model());
        json.addProperty("tool", c.tool());
        json.addProperty("status", c.status());
        json.addProperty("durationMs", c.durationMs());
        json.addProperty("arguments", c.arguments() == null ? "" : c.arguments());
        json.addProperty("output", c.output() == null ? "" : c.output());
        return json;
    }

    private static Set<String> resolveMatchingOwnerIds(String query, Map<String, String> knownNames) {
        if (query == null || query.isBlank()) return Set.of();
        String lower = query.strip().toLowerCase(Locale.ROOT);
        var ids = new LinkedHashSet<String>();
        if ("console".contains(lower)) ids.add("console");
        if (knownNames != null) {
            for (var entry : knownNames.entrySet()) {
                String name = entry.getValue();
                if (name != null && name.toLowerCase(Locale.ROOT).contains(lower)) {
                    ids.add(entry.getKey());
                }
            }
        }
        return ids;
    }
}
