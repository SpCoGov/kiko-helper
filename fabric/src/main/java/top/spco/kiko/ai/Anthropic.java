package top.spco.kiko.ai;

import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * Anthropic Messages API（{@code /v1/messages}）协议适配器。
 *
 * <p>负责将内部统一的 Responses 请求与工具定义转换为 Claude 原生格式，自动挂载提示词缓存断点（{@code ephemeral}）、
 * 保护签名推理块（{@code thinking}）在助手消息首块位置不变，并将响应与用量归一化回内部协议。
 */
public final class Anthropic {
    public static final URI DEFAULT_BASE_URL = URI.create("https://api.anthropic.com/v1/");
    public static final int DEFAULT_UNLIMITED_MAX_TOKENS = 32768;
    public static final int NON_STREAMING_MAX_TOKENS = 16384;

    private Anthropic() {}

    public static int defaultMaxTokens(String model) {
        if (model != null) {
            String lower = model.toLowerCase(Locale.ROOT);
            if (lower.startsWith("claude-3-5-")) return 8192;
            if (lower.startsWith("claude-3-") && !lower.startsWith("claude-3-7-")) return 4096;
        }
        return DEFAULT_UNLIMITED_MAX_TOKENS;
    }

    public static JsonObject post(boolean count, JsonObject body, KikoAiConfig config, OpenAi.Transport transport,
                           String operation, Duration timeout) throws IOException, InterruptedException {
        return post(count, body, config, config.reasoningEffort(), transport, operation, timeout);
    }

    public static JsonObject post(boolean count, JsonObject body, KikoAiConfig config, String effort,
                           OpenAi.Transport transport, String operation, Duration timeout)
        throws IOException, InterruptedException {
        if (config.apiKey().chars().anyMatch(c -> c < 33 || c > 126)) throw new IOException("Anthropic API 密钥格式无效。");
        var nativeBody = request(body, count, effort == null ? "" : effort, config.maxToolCalls());
        var builder = HttpRequest.newBuilder(config.baseUrl().resolve(count ? "messages/count_tokens" : "messages"))
            .timeout(timeout).header("x-api-key", config.apiKey()).header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json");
        // 麦泽会在后续轮次收起首轮控制工具并压缩旧历史，允许 Claude 仅丢弃绑定在旧前缀上的推理块。
        if (DEFAULT_BASE_URL.equals(config.baseUrl())
            && nativeBody.get("model").getAsString().matches("claude-(haiku|sonnet|opus)-5-5(-[0-9]{8})?")
            && replaysThinking(nativeBody.getAsJsonArray("messages"))) {
            builder.header("anthropic-beta", "thinking-binding-controls-2026-08-01");
            nativeBody.add("thinking", OpenAi.JSON.toJsonTree(Map.of("type", "adaptive",
                "block_binding", Map.of("prefix_mismatch_behavior", "drop_block"))));
        }
        if (nativeBody.get("stream") instanceof JsonPrimitive s && s.isBoolean() && s.getAsBoolean()) {
            builder.header("Accept", "text/event-stream");
        }
        var req = builder.POST(HttpRequest.BodyPublishers.ofString(nativeBody.toString())).build();
        var reply = OpenAi.read(transport, req, operation);
        return count ? reply : response(reply);
    }

    private static boolean replaysThinking(JsonArray messages) {
        for (var message : messages) {
            for (var block : message.getAsJsonObject().getAsJsonArray("content")) {
                String type = block.getAsJsonObject().get("type").getAsString();
                if (type.equals("thinking") || type.equals("redacted_thinking")) return true;
            }
        }
        return false;
    }

    public static JsonObject request(JsonObject body, boolean count, String effort) {
        int maxUses = body.get("max_tool_calls") instanceof JsonPrimitive n && n.isNumber() ? n.getAsInt() : 0;
        return request(body, count, effort, maxUses);
    }

    public static JsonObject request(JsonObject body, boolean count, String effort, int webSearchMaxUses) {
        var request = new JsonObject();
        request.add("model", body.get("model"));
        JsonElement instructions = body.get("instructions");
        if (!count && instructions instanceof JsonPrimitive sys && sys.isString() && !sys.getAsString().isBlank()) {
            var sysBlock = text(sys.getAsString());
            sysBlock.add("cache_control", ephemeralCache());
            var sysArray = new JsonArray();
            sysArray.add(sysBlock);
            request.add("system", sysArray);
        } else {
            request.add("system", instructions);
        }
        var messages = new JsonArray();
        JsonElement input = body.get("input");
        if (input.isJsonPrimitive()) append(messages, "user", text(input.getAsString()));
        else {
            var items = input.getAsJsonArray();
            for (int i = 0; i < items.size(); i++) {
                var item = items.get(i).getAsJsonObject();
                if (item.has("anthropic_content")) {
                    for (var block : item.getAsJsonArray("anthropic_content")) append(messages, "assistant", block);
                } else if (item.has("type") && "function_call_output".equals(item.get("type").getAsString())) {
                    var result = new JsonObject();
                    result.addProperty("type", "tool_result");
                    result.add("tool_use_id", item.get("call_id"));
                    result.add("content", item.get("output"));
                    append(messages, "user", result);
                } else if (item.has("role") && item.get("content").isJsonPrimitive()) {
                    // 历史摘要或中途压缩可能把助手角色摘要置于带签名推理块的助手轮次之前；将其归入 user 侧以保持签名块完整位于助手消息首位。
                    String role = item.get("role").getAsString();
                    boolean nextIsAnthropicAssistant = i + 1 < items.size()
                        && items.get(i + 1).isJsonObject()
                        && items.get(i + 1).getAsJsonObject().has("anthropic_content");
                    if (messages.isEmpty() || ("assistant".equals(role) && nextIsAnthropicAssistant)) {
                        role = "user";
                    }
                    append(messages, role, text(item.get("content").getAsString()));
                }
            }
        }
        // 新对话首次预览上下文窗口时消息列表为空，count_tokens 接口要求至少包含一条消息。
        if (messages.isEmpty() && count) append(messages, "user", text("…"));
        if (!count) markLastUserBlockCached(messages);
        request.add("messages", messages);

        if (body.has("tools") && !body.getAsJsonArray("tools").isEmpty()) {
            var tools = new JsonArray();
            for (var value : body.getAsJsonArray("tools")) {
                var definition = value.getAsJsonObject();
                var tool = new JsonObject();
                if ("web_search".equals(definition.get("type").getAsString())) {
                    tool.addProperty("type", "web_search_20250305");
                    tool.addProperty("name", "web_search");
                    if (webSearchMaxUses > 0) tool.addProperty("max_uses", webSearchMaxUses);
                } else {
                    tool.add("name", definition.get("name"));
                    tool.add("description", definition.get("description"));
                    tool.add("input_schema", definition.get("parameters"));
                }
                tools.add(tool);
            }
            if (!count) {
                int cacheIdx = -1;
                for (int i = 0; i < tools.size(); i++) {
                    var candidate = tools.get(i).getAsJsonObject();
                    boolean isWebSearch = candidate.get("type") instanceof JsonPrimitive tp
                        && "web_search_20250305".equals(tp.getAsString());
                    boolean isCore = candidate.get("name") instanceof JsonPrimitive nm
                        && KikoTools.isCoreTool(nm.getAsString());
                    if (isWebSearch || isCore) cacheIdx = i;
                }
                if (cacheIdx < 0) cacheIdx = tools.size() - 1;
                tools.get(cacheIdx).getAsJsonObject().add("cache_control", ephemeralCache());
            }
            request.add("tools", tools);
            String choice = body.has("tool_choice") ? body.get("tool_choice").getAsString() : "auto";
            var selection = new JsonObject();
            selection.addProperty("type", choice.equals("required") ? "any" : choice);
            if (!choice.equals("none")) selection.addProperty("disable_parallel_tool_use", true);
            request.add("tool_choice", selection);
        }
        boolean forcedToolChoice = body.get("tool_choice") instanceof JsonPrimitive tc
            && "required".equals(tc.getAsString());
        if (!effort.isEmpty() && !forcedToolChoice) {
            request.add("output_config", OpenAi.JSON.toJsonTree(Map.of("effort", effort)));
        }
        if (!count) {
            int configured = body.get("max_output_tokens") instanceof JsonPrimitive n && n.isNumber() ? n.getAsInt() : 0;
            String modelName = body.get("model") instanceof JsonPrimitive m && m.isString() ? m.getAsString() : "";
            int effectiveMaxTokens = configured > 0 ? configured : defaultMaxTokens(modelName);
            request.addProperty("max_tokens", effectiveMaxTokens);
            if (body.has("stream")) request.add("stream", body.get("stream"));
            else if (effectiveMaxTokens > NON_STREAMING_MAX_TOKENS) request.addProperty("stream", true);
        }
        return request;
    }

    private static JsonObject ephemeralCache() {
        var cache = new JsonObject();
        cache.addProperty("type", "ephemeral");
        return cache;
    }

    private static void markLastUserBlockCached(JsonArray messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i).getAsJsonObject();
            if (!"user".equals(message.get("role").getAsString())) continue;
            var content = message.getAsJsonArray("content");
            for (int j = content.size() - 1; j >= 0; j--) {
                var block = content.get(j).getAsJsonObject();
                String type = block.get("type") instanceof JsonPrimitive t ? t.getAsString() : "";
                boolean nonEmpty = ("text".equals(type) && block.get("text") instanceof JsonPrimitive txt && !txt.getAsString().isBlank())
                    || ("tool_result".equals(type) && block.get("content") instanceof JsonPrimitive out && !out.getAsString().isEmpty());
                if (nonEmpty) {
                    block.add("cache_control", ephemeralCache());
                    return;
                }
            }
            return;
        }
    }

    private static JsonObject text(String value) {
        var block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", value);
        return block;
    }

    private static void append(JsonArray messages, String role, JsonElement block) {
        JsonObject last = messages.isEmpty() ? null : messages.get(messages.size() - 1).getAsJsonObject();
        if (last == null || !role.equals(last.get("role").getAsString())) {
            last = new JsonObject();
            last.addProperty("role", role);
            last.add("content", new JsonArray());
            messages.add(last);
        }
        last.getAsJsonArray("content").add(block);
    }

    public static final class FailedReplyException extends IOException {
        public final JsonObject reply;

        public FailedReplyException(String message, JsonObject reply) {
            super(message);
            this.reply = reply;
        }
    }

    public static JsonObject normalizeUsage(JsonObject raw) {
        long uncached = KikoTelemetry.nonNegative(raw, "input_tokens");
        long cacheWrite = KikoTelemetry.nonNegative(raw, "cache_creation_input_tokens");
        long cacheRead = KikoTelemetry.nonNegative(raw, "cache_read_input_tokens");
        long totalInput = Math.addExact(Math.addExact(uncached, cacheWrite), cacheRead);
        long output = KikoTelemetry.nonNegative(raw, "output_tokens");
        var normalized = new JsonObject();
        normalized.addProperty("input_tokens", totalInput);
        var inputDetails = new JsonObject();
        inputDetails.addProperty("cached_tokens", cacheRead);
        inputDetails.addProperty("cache_creation_tokens", cacheWrite);
        normalized.add("input_tokens_details", inputDetails);
        normalized.addProperty("output_tokens", output);
        var outputDetails = new JsonObject();
        outputDetails.addProperty("reasoning_tokens", 0L);
        normalized.add("output_tokens_details", outputDetails);
        if (raw.get("server_tool_use") instanceof JsonObject serverTools) {
            long searches = KikoTelemetry.nonNegative(serverTools, "web_search_requests");
            if (searches > 0) normalized.addProperty("web_search_requests", searches);
        }
        return normalized;
    }

    private static void attachMetadata(JsonObject source, JsonObject target) {
        if (source.get("model") instanceof JsonPrimitive model && model.isString()) target.add("model", model);
        if (source.get("usage") instanceof JsonObject rawUsage) target.add("usage", normalizeUsage(rawUsage));
    }

    public static JsonObject response(JsonObject reply) throws IOException {
        if (reply.get("error") instanceof JsonObject error) {
            String type = error.get("type") instanceof JsonPrimitive value && value.isString()
                ? value.getAsString() : "unknown_error";
            String message = switch (type) {
                case "overloaded_error" -> "Claude 服务繁忙，请稍后再试。";
                case "rate_limit_error" -> "Claude 请求已达速率限制，请稍后再试。";
                case "api_error" -> "Claude 服务出错，请稍后再试。";
                default -> "Claude 请求失败。";
            };
            // 上游错误详情可能回显玩家输入内容，对公屏与日志仅暴露受控的错误类型标识。
            throw new IOException(message + "（" + (type.matches("[a-z_]{1,64}") ? type : "unknown_error") + "）");
        }
        if (!(reply.get("content") instanceof JsonArray content) || !reply.has("stop_reason") || reply.get("stop_reason").isJsonNull())
            throw new IOException("Anthropic 返回了不完整的消息。");
        var result = new JsonObject();
        attachMetadata(reply, result);
        String stop = reply.get("stop_reason").getAsString();
        if (stop.equals("refusal")) throw new FailedReplyException("Anthropic 拒绝了这次请求。", result);
        if (stop.equals("max_tokens")) {
            result.addProperty("status", "incomplete");
            result.add("incomplete_details", OpenAi.JSON.toJsonTree(Map.of("reason", "max_output_tokens")));
            throw new FailedReplyException("Claude 达到了 max_output_tokens 上限，回复未完成。可缩小任务或调高该配置。", result);
        }
        result.addProperty("status", switch (stop) {
            case "end_turn", "tool_use", "stop_sequence", "pause_turn" -> "completed";
            default -> "incomplete";
        });
        if (stop.equals("pause_turn")) result.addProperty("paused", true);
        var output = new JsonArray();
        result.add("output", output);
        // 完整保留原始助手内容块数组，以便后续轮次原样回传签名推理块、tool_use ID 及暂停中的联网搜索状态。
        var original = new JsonObject();
        original.addProperty("type", "reasoning");
        original.add("anthropic_content", content);
        output.add(original);
        for (var value : content) {
            var block = value.getAsJsonObject();
            var item = new JsonObject();
            switch (block.get("type").getAsString()) {
                case "text" -> {
                    var part = text(block.get("text").getAsString());
                    part.addProperty("type", "output_text");
                    var annotations = new JsonArray();
                    if (block.get("citations") instanceof JsonArray citations) for (var citation : citations) {
                        var source = citation.getAsJsonObject();
                        if (!source.has("url")) continue;
                        var annotation = new JsonObject();
                        annotation.addProperty("type", "url_citation");
                        annotation.add("url", source.get("url"));
                        if (source.has("title")) annotation.add("title", source.get("title"));
                        annotations.add(annotation);
                    }
                    part.add("annotations", annotations);
                    var parts = new JsonArray();
                    parts.add(part);
                    item.addProperty("type", "message");
                    item.add("content", parts);
                }
                case "tool_use" -> {
                    if (block.has("invalid_input_json") && block.get("invalid_input_json").getAsBoolean()) {
                        throw new FailedReplyException("Claude 返回的工具调用参数 JSON 未完整生成，请缩小任务或重试。", result);
                    }
                    item.addProperty("type", "function_call");
                    item.add("call_id", block.get("id"));
                    item.add("name", block.get("name"));
                    JsonObject inputObj = block.get("input") instanceof JsonObject obj ? obj : new JsonObject();
                    item.addProperty("arguments", inputObj.toString());
                }
                case "web_search_tool_result" -> {
                    if (block.get("content") instanceof JsonArray results) for (var resultBlock : results) {
                        if (!(resultBlock instanceof JsonObject source) || !source.has("url")) continue;
                        var link = new JsonObject();
                        link.addProperty("type", "web_search_source");
                        link.add("url", source.get("url"));
                        if (source.has("title")) link.add("title", source.get("title"));
                        output.add(link);
                    }
                    continue;
                }
                case "server_tool_use" -> {
                    if (!"web_search".equals(block.get("name").getAsString())) continue;
                    item.addProperty("type", "web_search_call");
                    if (block.get("input") instanceof JsonObject inputObj) {
                        var action = new JsonObject();
                        action.addProperty("type", "search");
                        if (inputObj.has("query")) action.add("query", inputObj.get("query"));
                        item.add("action", action);
                    }
                }
                default -> { continue; }
            }
            output.add(item);
        }
        return result;
    }
}
