package top.spco.kiko.config;

import top.spco.kiko.ai.KikoModelPrices;
import top.spco.kiko.ai.OpenAi;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 采集单轮任务执行过程中的模型调用明细、工具输入输出回执与各阶段耗时（支持主代理、子代理与工作分身共享汇聚）。
 */
public final class KikoTelemetry {
    public static final int MAX_TOOL_PAYLOAD_CHARS = 32_768;
    private static final Logger LOG = LogUtils.getLogger();

    /**
     * 单次模型调用返回的 Token 用量与联网搜索次数明细。
     */
    public record Usage(
        long inputTokens,
        long cachedInputTokens,
        long cacheWriteTokens,
        long outputTokens,
        long reasoningTokens,
        int webSearches,
        boolean present
    ) {
        public static final Usage EMPTY = new Usage(0, 0, 0, 0, 0, 0, false);
    }

    /**
     * 单次模型 API 请求遥测记录（含本地估算费用纳美元 {@code costNanos}）。
     */
    public record ModelCall(
        long createdAt,
        String source,
        String provider,
        String model,
        long inputTokens,
        long cachedInputTokens,
        long cacheWriteTokens,
        long outputTokens,
        long reasoningTokens,
        int webSearches,
        Long costNanos,
        long durationMs,
        String status,
        String responseModel
    ) {
        public ModelCall(
            long createdAt, String source, String provider, String model,
            long inputTokens, long cachedInputTokens, long cacheWriteTokens,
            long outputTokens, long reasoningTokens, int webSearches,
            Long costNanos, long durationMs, String status
        ) {
            this(createdAt, source, provider, model, inputTokens, cachedInputTokens, cacheWriteTokens,
                outputTokens, reasoningTokens, webSearches, costNanos, durationMs, status, "");
        }
    }

    /**
     * 单次工具调用记录（参数与结果超过 {@link #MAX_TOOL_PAYLOAD_CHARS} 时自动截断）。
     */
    public record ToolCall(
        long createdAt,
        String source,
        String model,
        String tool,
        String status,
        long durationMs,
        String arguments,
        String output
    ) {}

    /**
     * 诊断阶段耗时记录（涵盖输入计数、模型请求、实体排队、世界动作等待等阶段）。
     */
    public record Timing(
        String id,
        String source,
        String name,
        String detail,
        long startedAt,
        long finishedAt,
        long durationMs,
        String status
    ) {}

    /**
     * 待持久化入库的一批遥测数据快照。
     */
    public record Batch(List<ModelCall> models, List<ToolCall> tools, List<Timing> timings) {
        public Batch {
            timings = timings == null ? List.of() : timings;
        }

        public Batch(List<ModelCall> models, List<ToolCall> tools) {
            this(models, tools, List.of());
        }
    }

    private static final class Calls {
        List<ModelCall> models = new ArrayList<>();
        List<ToolCall> tools = new ArrayList<>();
        List<Timing> timings = new ArrayList<>();
        final LinkedHashMap<String, Step> active = new LinkedHashMap<>();
    }

    private final String source;
    private final Calls calls;

    public KikoTelemetry(String source) {
        this(source, new Calls());
    }

    private KikoTelemetry(String source, Calls calls) {
        this.source = source;
        this.calls = calls;
    }

    /**
     * 派生子来源遥测视图（如子代理或工作分身），底层共享同一结果容器以便统一落库。
     */
    public KikoTelemetry withSource(String childSource) {
        return childSource.equals(source) ? this : new KikoTelemetry(childSource, calls);
    }

    public String source() {
        return source;
    }

    /**
     * 记录阶段耗时，只有 DEBUG 级别才输出逐步诊断日志。
     */
    public Step beginStep(String name, String detail) {
        var step = new Step(name, detail);
        synchronized (calls) {
            calls.active.put(step.id, step);
        }
        LOG.debug("麦泽计时 开始 id={} source={} stage={} detail={}", step.id, source, name, detail);
        return step;
    }

    /**
     * 单个进行中的计时阶段句柄，支持通过 {@code try-with-resources} 自动收尾。
     */
    public final class Step implements AutoCloseable {
        private final String id = UUID.randomUUID().toString();
        private final String name;
        private String detail;
        private final long startedAt = System.currentTimeMillis();
        private final long startedNanos = System.nanoTime();
        private boolean finished;

        private Step(String name, String detail) {
            this.name = name;
            this.detail = detail;
        }

        public void detail(String value) {
            synchronized (calls) {
                if (!finished) {
                    detail = value;
                }
            }
        }

        private Timing snapshot(long endedAt, String status) {
            return new Timing(
                id, source, name, detail, startedAt, endedAt,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), status
            );
        }

        public void failed(Throwable failure) {
            while (failure.getCause() != null
                && (failure instanceof ExecutionException
                    || failure instanceof CompletionException
                    || failure instanceof IllegalStateException)) {
                failure = failure.getCause();
            }
            String reason = failure.getClass().getSimpleName();
            if (failure instanceof OpenAi.HttpStatusException http) {
                reason += " HTTP " + http.status;
            }
            synchronized (calls) {
                if (finished) return;
                detail += " · " + reason;
                boolean cancelled = failure instanceof InterruptedException || failure instanceof CancellationException;
                finish(cancelled ? "cancelled" : "failed");
            }
        }

        public void finish(String status) {
            synchronized (calls) {
                if (finished) return;
                finished = true;
                var timing = snapshot(System.currentTimeMillis(), status);
                calls.active.remove(id);
                calls.timings.add(timing);
                LOG.debug("麦泽计时 结束 id={} source={} stage={} elapsedMs={} status={} detail={}",
                    id, source, name, timing.durationMs(), status, detail);
            }
        }

        @Override
        public void close() {
            finish("completed");
        }
    }

    public List<Timing> timingsSnapshot() {
        synchronized (calls) {
            var result = new ArrayList<>(calls.timings);
            for (var step : calls.active.values()) {
                result.add(step.snapshot(0L, "running"));
            }
            return List.copyOf(result);
        }
    }

    public void recordModel(String callSource, String provider, String model, String responseModel,
                            Usage usage, long durationMs, String status) {
        Usage actual = usage == null ? Usage.EMPTY : usage;
        Long costNanos = actual.present()
            ? KikoModelPrices.estimateNanos(model, responseModel, actual.inputTokens(), actual.cachedInputTokens(), actual.outputTokens())
            : null;
        var call = new ModelCall(
            System.currentTimeMillis(),
            callSource == null || callSource.isEmpty() ? source : callSource,
            provider == null ? "" : provider,
            model == null ? "" : model,
            actual.inputTokens(),
            actual.cachedInputTokens(),
            actual.cacheWriteTokens(),
            actual.outputTokens(),
            actual.reasoningTokens(),
            actual.webSearches(),
            costNanos,
            Math.max(0L, durationMs),
            status,
            responseModel == null ? "" : responseModel
        );
        synchronized (calls) {
            calls.models.add(call);
        }
    }

    public void recordTool(String model, String tool, String status, long durationMs) {
        recordTool(model, tool, status, durationMs, "", "");
    }

    public void recordTool(String model, String tool, String status, long durationMs, String arguments, String output) {
        var call = new ToolCall(
            System.currentTimeMillis(),
            source,
            model == null ? "" : model,
            tool == null ? "" : tool,
            status,
            Math.max(0L, durationMs),
            clipPayload(arguments),
            clipPayload(output)
        );
        synchronized (calls) {
            calls.tools.add(call);
        }
    }

    public static String clipPayload(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.length() <= MAX_TOOL_PAYLOAD_CHARS) return raw;
        return raw.substring(0, MAX_TOOL_PAYLOAD_CHARS) + "\n...(已截断，原长 " + raw.length() + " 字符)";
    }

    public Batch takeBatch() {
        synchronized (calls) {
            var batch = new Batch(calls.models, calls.tools, calls.timings);
            calls.models = new ArrayList<>();
            calls.tools = new ArrayList<>();
            calls.timings = new ArrayList<>();
            return batch;
        }
    }

    public void restore(Batch batch) {
        synchronized (calls) {
            calls.models.addAll(0, batch.models());
            calls.tools.addAll(0, batch.tools());
            calls.timings.addAll(0, batch.timings());
        }
    }

    public List<ModelCall> modelCallsSnapshot() {
        synchronized (calls) {
            return List.copyOf(calls.models);
        }
    }

    public List<ToolCall> toolCallsSnapshot() {
        synchronized (calls) {
            return List.copyOf(calls.tools);
        }
    }

    /**
     * 从统一模型响应 JSON 中提取输入/缓存/输出/思考 Token 与联网搜索次数。
     */
    public static Usage parseUsage(JsonObject reply) {
        if (reply == null) return Usage.EMPTY;
        int webSearches = 0;
        if (reply.get("output") instanceof JsonArray output) {
            for (JsonElement element : output) {
                if (element instanceof JsonObject item
                    && item.get("type") instanceof JsonPrimitive type
                    && type.isString()
                    && "web_search_call".equals(type.getAsString())) {
                    webSearches++;
                }
            }
        }
        if (!(reply.get("usage") instanceof JsonObject usage)) {
            return new Usage(0, 0, 0, 0, 0, webSearches, false);
        }
        long input = nonNegative(usage, "input_tokens", "prompt_tokens");
        long cached = 0;
        long cacheWrite = 0;
        JsonObject inputDetails = objectField(usage, "input_tokens_details", "prompt_tokens_details");
        if (inputDetails != null) {
            cached = nonNegative(inputDetails, "cached_tokens");
            cacheWrite = nonNegative(inputDetails, "cache_creation_tokens");
        }
        cached = Math.min(cached, input);
        cacheWrite = Math.min(cacheWrite, Math.max(0L, input - cached));

        long output = nonNegative(usage, "output_tokens", "completion_tokens");
        long reasoning = 0;
        JsonObject outputDetails = objectField(usage, "output_tokens_details", "completion_tokens_details");
        if (outputDetails != null) {
            reasoning = Math.min(nonNegative(outputDetails, "reasoning_tokens"), output);
        }
        if (usage.has("web_search_requests")) {
            long reportedSearches = nonNegative(usage, "web_search_requests");
            webSearches = (int) Math.min(Integer.MAX_VALUE, Math.max(webSearches, reportedSearches));
        }
        return new Usage(input, cached, cacheWrite, output, reasoning, webSearches, true);
    }

    public static String classifyToolResult(Object result) {
        if (result == null) return "ok";
        JsonElement tree = OpenAi.JSON.toJsonTree(result);
        if (tree instanceof JsonObject obj) {
            if (obj.has("error")) return "error";
            if (obj.has("skipped")) return "skipped";
        }
        return "ok";
    }

    private static JsonObject objectField(JsonObject parent, String primary, String fallback) {
        if (parent.get(primary) instanceof JsonObject obj) return obj;
        if (parent.get(fallback) instanceof JsonObject obj) return obj;
        return null;
    }

    public static long nonNegative(JsonObject obj, String... names) {
        for (String name : names) {
            JsonElement value = obj.get(name);
            if (value instanceof JsonPrimitive primitive && primitive.isNumber()) {
                try {
                    long parsed = primitive.getAsBigDecimal().longValueExact();
                    if (parsed >= 0) return parsed;
                } catch (ArithmeticException | NumberFormatException _) {
                }
            }
        }
        return 0L;
    }
}
