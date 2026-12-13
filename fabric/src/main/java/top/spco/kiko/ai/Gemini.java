package top.spco.kiko.ai;

import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoJob;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Google Gemini 原生 REST API（{@code v1beta/models/{model}:generateContent}）适配器。
 *
 * <p>兼容 Google AI Studio 官方端点及各类第三方兼容网关，自动维护 {@code thoughtSignature} 签名块并在跨模型交接时安全降级无签名历史。
 */
public final class Gemini {
    public static final URI DEFAULT_BASE_URL = URI.create("https://generativelanguage.googleapis.com/v1beta/");
    public static final int NON_STREAMING_MAX_TOKENS = 16384;

    private record CallMeta(String name, String wireId, boolean signatureStripped) {}

    public static final class FailedReplyException extends IOException {
        public final JsonObject reply;

        public FailedReplyException(String message, JsonObject reply) {
            super(message);
            this.reply = reply;
        }
    }

    private Gemini() {}

    public static String cleanModelId(String rawModel) {
        if (rawModel == null) return "";
        String m = rawModel.strip();
        return m.startsWith("models/") ? m.substring("models/".length()) : m;
    }

    public static URI resolveEndpoint(URI baseUrl, String rawModel, String action, String query) {
        String model = cleanModelId(rawModel);
        String encodedModel = URLEncoder.encode(model, StandardCharsets.UTF_8).replace("+", "%20");
        String path = baseUrl.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (!path.endsWith("/")) path = path + "/";

        String suffix;
        if (path.endsWith("/models/")) {
            suffix = encodedModel + ":" + action;
        } else if (path.matches(".*/v[0-9]+(?:alpha|beta)?[0-9]*/$")) {
            suffix = "models/" + encodedModel + ":" + action;
        } else {
            suffix = "v1beta/models/" + encodedModel + ":" + action;
        }
        String fullPath = path + suffix;
        String rawUri = baseUrl.getScheme() + "://" + baseUrl.getRawAuthority() + fullPath
            + (query == null || query.isEmpty() ? "" : "?" + query);
        return URI.create(rawUri);
    }

    private static boolean isOfficialGoogleHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.equals("generativelanguage.googleapis.com") || lower.endsWith(".googleapis.com");
    }

    private static HttpRequest.Builder newAuthenticatedBuilder(URI uri, String apiKey, Duration timeout) throws IOException {
        if (apiKey == null || apiKey.isEmpty() || apiKey.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IOException("Gemini API 密钥格式无效。");
        }
        var builder = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json");
        // 自定义反代网关可能依赖 x-goog-api-key 或 Bearer 令牌鉴权；官方 *.googleapis.com 会拒绝置于 Bearer 中的 AIza 密钥，因此仅对非官方域名附加 Bearer。
        if (!isOfficialGoogleHost(uri.getHost())) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return builder;
    }

    public static JsonObject post(boolean count, JsonObject body, KikoAiConfig config, String effort,
                                  OpenAi.Transport transport, String operation, Duration timeout)
        throws IOException, InterruptedException {
        String modelName = body.get("model") instanceof JsonPrimitive m && m.isString()
            ? m.getAsString() : config.defaultModel();
        var nativeBody = request(body, count, effort == null ? "" : effort);
        if (count) {
            var wrapper = new JsonObject();
            var genReq = nativeBody.deepCopy();
            genReq.addProperty("model", "models/" + cleanModelId(modelName));
            wrapper.add("generateContentRequest", genReq);
            URI uri = resolveEndpoint(config.baseUrl(), modelName, "countTokens", null);
            var req = newAuthenticatedBuilder(uri, config.apiKey(), timeout)
                .POST(HttpRequest.BodyPublishers.ofString(wrapper.toString()))
                .build();
            JsonObject raw = OpenAi.read(transport, req, operation);
            var normalized = new JsonObject();
            if (raw.get("totalTokens") instanceof JsonPrimitive tok && tok.isNumber()) {
                normalized.add("input_tokens", tok);
            } else if (raw.get("input_tokens") instanceof JsonPrimitive tok && tok.isNumber()) {
                normalized.add("input_tokens", tok);
            }
            return normalized;
        }

        int configuredMax = body.get("max_output_tokens") instanceof JsonPrimitive n && n.isNumber() ? n.getAsInt() : 0;
        boolean stream = body.get("stream") instanceof JsonPrimitive s && s.isBoolean()
            ? s.getAsBoolean()
            : (configuredMax == 0 || configuredMax > NON_STREAMING_MAX_TOKENS);

        URI uri = stream
            ? resolveEndpoint(config.baseUrl(), modelName, "streamGenerateContent", "alt=sse")
            : resolveEndpoint(config.baseUrl(), modelName, "generateContent", null);
        var builder = newAuthenticatedBuilder(uri, config.apiKey(), timeout);
        if (stream) {
            builder.header("Accept", "text/event-stream");
        }
        var req = builder.POST(HttpRequest.BodyPublishers.ofString(nativeBody.toString())).build();
        var reply = OpenAi.read(transport, req, operation);
        return response(reply);
    }

    public static JsonObject request(JsonObject body, boolean count, String effort) {
        var request = new JsonObject();
        JsonElement instructions = body.get("instructions");
        if (instructions instanceof JsonPrimitive sys && sys.isString() && !sys.getAsString().isBlank()) {
            var sysObj = new JsonObject();
            var sysParts = new JsonArray();
            sysParts.add(textPart(sys.getAsString()));
            sysObj.add("parts", sysParts);
            request.add("systemInstruction", sysObj);
        }

        var contents = new JsonArray();
        Map<String, CallMeta> callMeta = new LinkedHashMap<>();
        JsonElement input = body.get("input");
        if (input != null && input.isJsonPrimitive()) {
            appendPart(contents, "user", textPart(nonEmptyText(input.getAsString())));
        } else if (input != null && input.isJsonArray()) {
            var items = input.getAsJsonArray();
            for (int i = 0; i < items.size(); i++) {
                if (!(items.get(i) instanceof JsonObject item)) continue;
                if (item.has("gemini_content") && item.get("gemini_content") instanceof JsonArray gParts) {
                    boolean sigStripped = item.get("signature_stripped") instanceof JsonPrimitive ss
                        && ss.isBoolean() && ss.getAsBoolean();
                    if (item.get("call_meta") instanceof JsonObject metaObj) {
                        for (var entry : metaObj.entrySet()) {
                            if (entry.getValue() instanceof JsonObject m) {
                                String name = m.get("name") instanceof JsonPrimitive np && np.isString() ? np.getAsString() : entry.getKey();
                                String wireId = m.get("id") instanceof JsonPrimitive ip && ip.isString() ? ip.getAsString() : "";
                                callMeta.put(entry.getKey(), new CallMeta(name, wireId, sigStripped));
                            }
                        }
                    }
                    if (sigStripped) {
                        // 跨模型升档交接后，将已被剥离签名的历史 functionCall 转为纯文本摘要，避免 Gemini 3 推理模型因缺少 thought_signature 返回 HTTP 400。
                        var summaryLines = new ArrayList<String>();
                        for (JsonElement pe : gParts) {
                            if (!(pe instanceof JsonObject p)) continue;
                            if (p.get("thought") instanceof JsonPrimitive th && th.isBoolean() && th.getAsBoolean()) continue;
                            if (p.get("text") instanceof JsonPrimitive tx && tx.isString() && !tx.getAsString().isBlank()) {
                                summaryLines.add(tx.getAsString());
                            } else if (p.get("functionCall") instanceof JsonObject fc) {
                                String fn = fc.get("name") instanceof JsonPrimitive n ? n.getAsString() : "tool";
                                String fa = fc.get("args") instanceof JsonObject a ? a.toString() : "{}";
                                summaryLines.add("[已调用工具 " + fn + ": " + fa + "]");
                            }
                        }
                        if (!summaryLines.isEmpty()) {
                            appendPart(contents, "model", textPart(String.join("\n", summaryLines)));
                        }
                    } else {
                        for (JsonElement pe : gParts) {
                            if (pe instanceof JsonObject p) {
                                appendPart(contents, "model", p.deepCopy());
                            }
                        }
                    }
                } else if (item.get("type") instanceof JsonPrimitive tp
                    && "function_call_output".equals(tp.getAsString())) {
                    String callId = item.get("call_id") instanceof JsonPrimitive cid ? cid.getAsString() : "";
                    String rawOut = item.get("output") instanceof JsonPrimitive out ? out.getAsString() : "{}";
                    CallMeta meta = callMeta.get(callId);
                    if (meta != null && meta.signatureStripped()) {
                        appendPart(contents, "user", textPart("[工具 " + meta.name() + " 返回结果]: " + rawOut));
                    } else {
                        String toolName = meta != null && !meta.name().isEmpty() ? meta.name() : fallbackToolNameFromId(callId);
                        var fr = new JsonObject();
                        if (meta != null && !meta.wireId().isEmpty()) {
                            fr.addProperty("id", meta.wireId());
                        }
                        fr.addProperty("name", toolName);
                        fr.add("response", toResponseStruct(rawOut));
                        var part = new JsonObject();
                        part.add("functionResponse", fr);
                        appendPart(contents, "user", part);
                    }
                } else if (item.has("role") && item.get("content") instanceof JsonPrimitive cp && cp.isString()) {
                    String rawRole = item.get("role").getAsString();
                    boolean nextIsSignedGeminiModel = i + 1 < items.size()
                        && items.get(i + 1) instanceof JsonObject nextObj
                        && nextObj.has("gemini_content")
                        && !(nextObj.get("signature_stripped") instanceof JsonPrimitive ss && ss.isBoolean() && ss.getAsBoolean());
                    String geminiRole = "assistant".equals(rawRole) && !contents.isEmpty() && !nextIsSignedGeminiModel
                        ? "model" : "user";
                    appendPart(contents, geminiRole, textPart(nonEmptyText(cp.getAsString())));
                }
            }
        }
        if (contents.isEmpty()) {
            appendPart(contents, "user", textPart("…"));
        } else if ("model".equals(contents.get(contents.size() - 1).getAsJsonObject().get("role").getAsString())) {
            appendPart(contents, "user", textPart("请继续。"));
        }
        request.add("contents", contents);

        String choice = body.get("tool_choice") instanceof JsonPrimitive tc && tc.isString() ? tc.getAsString() : "auto";
        boolean forcedToolChoice = "required".equals(choice);

        if (body.get("tools") instanceof JsonArray rawTools && !rawTools.isEmpty()) {
            var declarations = new JsonArray();
            for (JsonElement elem : rawTools) {
                if (!(elem instanceof JsonObject def)) continue;
                String defType = def.get("type") instanceof JsonPrimitive t && t.isString() ? t.getAsString() : "";
                if ("web_search".equals(defType)) {
                    // 将 web_search 暴露为标准函数声明，避免在同一次 GenerateContent 请求中混用原生 googleSearch 与自定义函数触发协议冲突。
                    var wsDecl = new JsonObject();
                    wsDecl.addProperty("name", "web_search");
                    wsDecl.addProperty("description",
                        "使用 Google 联网搜索公开网页与最新外部资料（查 Minecraft 原版词条请优先用 mcw_wiki_search，查模组、社区帖子或外部资讯时调用此工具）。");
                    var queryProp = new JsonObject();
                    queryProp.addProperty("type", "STRING");
                    queryProp.addProperty("description", "公开搜索关键词（不要包含服内坐标或玩家隐私数据）。");
                    var props = new JsonObject();
                    props.add("query", queryProp);
                    var reqArr = new JsonArray();
                    reqArr.add("query");
                    var params = new JsonObject();
                    params.addProperty("type", "OBJECT");
                    params.add("properties", props);
                    params.add("required", reqArr);
                    wsDecl.add("parameters", params);
                    declarations.add(wsDecl);
                } else if (def.has("name")) {
                    var fnDecl = new JsonObject();
                    fnDecl.add("name", def.get("name"));
                    if (def.has("description")) fnDecl.add("description", def.get("description"));
                    if (def.get("parameters") instanceof JsonObject rawParams) {
                        JsonObject sanitized = sanitizeSchema(rawParams);
                        if (sanitized != null && (!(sanitized.get("properties") instanceof JsonObject p) || !p.isEmpty())) {
                            fnDecl.add("parameters", sanitized);
                        }
                    }
                    declarations.add(fnDecl);
                }
            }
            if (!declarations.isEmpty()) {
                var toolObj = new JsonObject();
                toolObj.add("functionDeclarations", declarations);
                var toolsArr = new JsonArray();
                toolsArr.add(toolObj);
                request.add("tools", toolsArr);

                var fnCfg = new JsonObject();
                fnCfg.addProperty("mode", switch (choice) {
                    case "none" -> "NONE";
                    case "required" -> "ANY";
                    default -> "AUTO";
                });
                var toolCfg = new JsonObject();
                toolCfg.add("functionCallingConfig", fnCfg);
                request.add("toolConfig", toolCfg);
            }
        }

        var genConfig = new JsonObject();
        int configuredMax = body.get("max_output_tokens") instanceof JsonPrimitive n && n.isNumber() ? n.getAsInt() : 0;
        if (!count && configuredMax > 0) {
            genConfig.addProperty("maxOutputTokens", configuredMax);
        }
        String modelName = body.get("model") instanceof JsonPrimitive m && m.isString() ? m.getAsString() : "";
        if (!count && effort != null && !effort.isEmpty() && !forcedToolChoice) {
            genConfig.add("thinkingConfig", buildThinkingConfig(modelName, effort));
        }
        if (!genConfig.isEmpty()) {
            request.add("generationConfig", genConfig);
        }
        return request;
    }

    private static JsonObject buildThinkingConfig(String modelName, String effort) {
        String lowerModel = modelName == null ? "" : modelName.toLowerCase(Locale.ROOT);
        var tc = new JsonObject();
        if (lowerModel.contains("gemini-3") || lowerModel.contains("gemini-4")) {
            String level = switch (effort) {
                case "none", "minimal" -> "minimal";
                case "low" -> "low";
                case "medium" -> "medium";
                default -> "high";
            };
            tc.addProperty("thinkingLevel", level);
            tc.addProperty("includeThoughts", !"none".equals(effort));
        } else {
            int budget = switch (effort) {
                case "none" -> 0;
                case "minimal" -> 512;
                case "low" -> 1024;
                case "medium" -> 4096;
                case "high" -> 8192;
                case "xhigh" -> 16384;
                default -> 24576;
            };
            tc.addProperty("thinkingBudget", budget);
            if (budget > 0) {
                tc.addProperty("includeThoughts", true);
            }
        }
        return tc;
    }

    public static JsonObject sanitizeSchema(JsonObject schema) {
        if (schema == null) return null;
        var out = new JsonObject();
        String rawType = schema.get("type") instanceof JsonPrimitive tp && tp.isString()
            ? tp.getAsString().toUpperCase(Locale.ROOT) : "OBJECT";
        out.addProperty("type", rawType);

        if (schema.get("description") instanceof JsonPrimitive desc && desc.isString() && !desc.getAsString().isEmpty()) {
            out.addProperty("description", desc.getAsString());
        }
        if (schema.get("enum") instanceof JsonArray rawEnum && !rawEnum.isEmpty()) {
            var cleanEnum = new JsonArray();
            for (JsonElement el : rawEnum) {
                if (el instanceof JsonPrimitive p && p.isString() && !p.getAsString().isEmpty()) {
                    cleanEnum.add(p.getAsString());
                }
            }
            if (!cleanEnum.isEmpty()) {
                out.add("enum", cleanEnum);
            }
        }
        if ("ARRAY".equals(rawType) && schema.get("items") instanceof JsonObject itemSchema) {
            JsonObject cleanItems = sanitizeSchema(itemSchema);
            if (cleanItems != null) {
                out.add("items", cleanItems);
            }
        }
        if ("OBJECT".equals(rawType)) {
            var cleanProps = new JsonObject();
            if (schema.get("properties") instanceof JsonObject props) {
                for (var entry : props.entrySet()) {
                    if (entry.getValue() instanceof JsonObject propSchema) {
                        JsonObject cleanProp = sanitizeSchema(propSchema);
                        if (cleanProp != null) {
                            cleanProps.add(entry.getKey(), cleanProp);
                        }
                    }
                }
            }
            out.add("properties", cleanProps);
            if (schema.get("required") instanceof JsonArray reqArr && !reqArr.isEmpty()) {
                var cleanReq = new JsonArray();
                for (JsonElement el : reqArr) {
                    if (el instanceof JsonPrimitive p && p.isString() && cleanProps.has(p.getAsString())) {
                        cleanReq.add(p.getAsString());
                    }
                }
                if (!cleanReq.isEmpty()) {
                    out.add("required", cleanReq);
                }
            }
        }
        return out;
    }

    private static JsonObject toResponseStruct(String rawJson) {
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                JsonElement parsed = JsonParser.parseString(rawJson);
                if (parsed.isJsonObject()) return parsed.getAsJsonObject();
                var wrapped = new JsonObject();
                wrapped.add("result", parsed);
                return wrapped;
            } catch (RuntimeException ignored) {
            }
        }
        var fallback = new JsonObject();
        fallback.addProperty("result", rawJson == null ? "" : rawJson);
        return fallback;
    }

    private static String fallbackToolNameFromId(String callId) {
        if (callId != null && callId.startsWith("gcall_")) {
            int sep = callId.indexOf('_', 6);
            if (sep > 6 && sep + 1 < callId.length()) {
                return callId.substring(sep + 1);
            }
        }
        return callId == null || callId.isEmpty() ? "tool" : callId;
    }

    private static String nonEmptyText(String text) {
        return text == null || text.isEmpty() ? "…" : text;
    }

    private static JsonObject textPart(String value) {
        var p = new JsonObject();
        p.addProperty("text", value);
        return p;
    }

    private static void appendPart(JsonArray contents, String role, JsonObject part) {
        JsonObject last = contents.isEmpty() ? null : contents.get(contents.size() - 1).getAsJsonObject();
        if (last == null || !role.equals(last.get("role").getAsString())) {
            last = new JsonObject();
            last.addProperty("role", role);
            last.add("parts", new JsonArray());
            contents.add(last);
        }
        last.getAsJsonArray("parts").add(part);
    }

    public static JsonObject normalizeUsage(JsonObject rawUsage, int webSearches) {
        long prompt = KikoTelemetry.nonNegative(rawUsage, "promptTokenCount");
        long cached = Math.min(prompt, KikoTelemetry.nonNegative(rawUsage, "cachedContentTokenCount"));
        long candidates = KikoTelemetry.nonNegative(rawUsage, "candidatesTokenCount");
        long thoughts = KikoTelemetry.nonNegative(rawUsage, "thoughtsTokenCount");
        long totalOutput = Math.addExact(candidates, thoughts);

        var normalized = new JsonObject();
        normalized.addProperty("input_tokens", prompt);
        var inputDetails = new JsonObject();
        inputDetails.addProperty("cached_tokens", cached);
        inputDetails.addProperty("cache_creation_tokens", 0L);
        normalized.add("input_tokens_details", inputDetails);
        normalized.addProperty("output_tokens", totalOutput);
        var outputDetails = new JsonObject();
        outputDetails.addProperty("reasoning_tokens", thoughts);
        normalized.add("output_tokens_details", outputDetails);
        if (webSearches > 0) {
            normalized.addProperty("web_search_requests", webSearches);
        }
        return normalized;
    }

    public static JsonObject response(JsonObject reply) throws IOException {
        if (reply.get("error") instanceof JsonObject error) {
            String status = error.get("status") instanceof JsonPrimitive st && st.isString()
                ? st.getAsString() : "UNKNOWN";
            String message = switch (status) {
                case "RESOURCE_EXHAUSTED" -> "Gemini 请求已达速率或额度限制，请稍后再试。";
                case "UNAVAILABLE", "DEADLINE_EXCEEDED" -> "Gemini 服务繁忙或响应超时，请稍后再试。";
                case "UNAUTHENTICATED", "PERMISSION_DENIED" -> "Gemini 鉴权失败，请检查密钥或反代登录状态。";
                default -> "Gemini 请求失败。";
            };
            String safeCode = status.matches("[A-Za-z0-9_]{1,64}") ? status : "UNKNOWN";
            throw new IOException(message + "（" + safeCode + "）");
        }

        var result = new JsonObject();
        if (reply.get("modelVersion") instanceof JsonPrimitive mv && mv.isString() && !mv.getAsString().isBlank()) {
            result.addProperty("model", cleanModelId(mv.getAsString()));
        }

        int webSearches = 0;
        JsonObject candidate = (reply.get("candidates") instanceof JsonArray cands && !cands.isEmpty()
            && cands.get(0) instanceof JsonObject first) ? first : null;
        if (candidate != null && candidate.get("groundingMetadata") instanceof JsonObject gm
            && gm.get("webSearchQueries") instanceof JsonArray qArr && !qArr.isEmpty()) {
            webSearches = qArr.size();
        }
        if (reply.get("usageMetadata") instanceof JsonObject rawUsage) {
            result.add("usage", normalizeUsage(rawUsage, webSearches));
        }

        if (reply.get("promptFeedback") instanceof JsonObject pf
            && pf.get("blockReason") instanceof JsonPrimitive br && br.isString() && !br.getAsString().isBlank()) {
            throw new FailedReplyException("Gemini 拦截了本次输入请求（" + br.getAsString() + "）。", result);
        }

        if (candidate == null) {
            throw new IOException("Gemini 返回了空候选结果。");
        }

        String finish = candidate.get("finishReason") instanceof JsonPrimitive fr && fr.isString()
            ? fr.getAsString() : "STOP";
        if ("MAX_TOKENS".equals(finish)) {
            result.addProperty("status", "incomplete");
            result.add("incomplete_details", OpenAi.JSON.toJsonTree(Map.of("reason", "max_output_tokens")));
            throw new FailedReplyException("Gemini 达到了 max_output_tokens 上限，回复未完成。可缩小任务或调高该配置。", result);
        }
        if ("SAFETY".equals(finish) || "RECITATION".equals(finish)
            || "PROHIBITED_CONTENT".equals(finish) || "BLOCKLIST".equals(finish) || "SPII".equals(finish)) {
            throw new FailedReplyException("Gemini 因安全策略中止了回复（" + finish + "）。", result);
        }
        if ("MALFORMED_FUNCTION_CALL".equals(finish)) {
            throw new FailedReplyException("Gemini 生成的工具调用参数格式有误（MALFORMED_FUNCTION_CALL），请重试。", result);
        }

        result.addProperty("status", "completed");
        var output = new JsonArray();
        result.add("output", output);

        JsonArray rawParts = (candidate.get("content") instanceof JsonObject contentObj
            && contentObj.get("parts") instanceof JsonArray pArr) ? pArr : new JsonArray();

        var preservedParts = new JsonArray();
        var callMetaObj = new JsonObject();
        var visibleItems = new ArrayList<JsonObject>();
        int callSeq = 0;

        for (JsonElement elem : rawParts) {
            if (!(elem instanceof JsonObject part)) continue;
            preservedParts.add(part.deepCopy());
            boolean isThought = part.get("thought") instanceof JsonPrimitive th && th.isBoolean() && th.getAsBoolean();
            if (part.get("functionCall") instanceof JsonObject fc && fc.get("name") instanceof JsonPrimitive namePrim) {
                String fnName = namePrim.getAsString();
                String wireId = fc.get("id") instanceof JsonPrimitive idPrim && idPrim.isString() ? idPrim.getAsString() : "";
                String callId = !wireId.isEmpty() ? wireId : ("gcall_" + (++callSeq) + "_" + fnName);

                var metaEntry = new JsonObject();
                metaEntry.addProperty("name", fnName);
                if (!wireId.isEmpty()) metaEntry.addProperty("id", wireId);
                callMetaObj.add(callId, metaEntry);

                var callItem = new JsonObject();
                callItem.addProperty("type", "function_call");
                callItem.addProperty("call_id", callId);
                callItem.addProperty("name", fnName);
                JsonObject argsObj = fc.get("args") instanceof JsonObject obj ? obj : new JsonObject();
                callItem.addProperty("arguments", argsObj.toString());
                visibleItems.add(callItem);
            } else if (!isThought && part.get("text") instanceof JsonPrimitive txt && txt.isString() && !txt.getAsString().isEmpty()) {
                var partOut = new JsonObject();
                partOut.addProperty("type", "output_text");
                partOut.addProperty("text", txt.getAsString());
                partOut.add("annotations", new JsonArray());
                var contentArr = new JsonArray();
                contentArr.add(partOut);
                var msgItem = new JsonObject();
                msgItem.addProperty("type", "message");
                msgItem.add("content", contentArr);
                visibleItems.add(msgItem);
            }
        }

        if (!preservedParts.isEmpty()) {
            var reasoning = new JsonObject();
            reasoning.addProperty("type", "reasoning");
            reasoning.add("gemini_content", preservedParts);
            if (!callMetaObj.isEmpty()) {
                reasoning.add("call_meta", callMetaObj);
            }
            output.add(reasoning);
        }
        for (JsonObject item : visibleItems) {
            output.add(item);
        }
        return result;
    }

    /**
     * 发起独立的 Google Search Grounding 子请求（仅携带 {@code googleSearch} 工具且不含自定义函数声明），
     * 规避 Gemini 端同请求混用内置联网搜索与自定义工具的协议限制。
     */
    public static Map<String, Object> executeWebSearch(String rawArguments, String model, KikoAiConfig config,
                                                       OpenAi.Transport transport, KikoJob<?> job, KikoTelemetry telemetry)
        throws InterruptedException {
        String query = "";
        try {
            JsonObject args = JsonParser.parseString(rawArguments == null ? "{}" : rawArguments).getAsJsonObject();
            if (args.get("query") instanceof JsonPrimitive q && q.isString()) {
                query = q.getAsString().strip();
            }
        } catch (RuntimeException invalid) {
            return Map.of("error", "web_search 参数不是有效的 JSON 对象。");
        }
        if (query.isEmpty()) {
            return Map.of("error", "搜索关键词不能为空。");
        }

        var searchReq = new JsonObject();
        var sys = new JsonObject();
        var sysParts = new JsonArray();
        sysParts.add(textPart("使用 Google 搜索核实用户查询的公开信息，用精炼准确的中文整理关键事实与数据，不要编造。"));
        sys.add("parts", sysParts);
        searchReq.add("systemInstruction", sys);

        var contents = new JsonArray();
        appendPart(contents, "user", textPart(query));
        searchReq.add("contents", contents);

        var googleSearchTool = new JsonObject();
        googleSearchTool.add("googleSearch", new JsonObject());
        var toolsArr = new JsonArray();
        toolsArr.add(googleSearchTool);
        searchReq.add("tools", toolsArr);

        long startedAt = System.nanoTime();
        if (job != null) job.searchActivity(true);
        try {
            URI uri = resolveEndpoint(config.baseUrl(), model, "streamGenerateContent", "alt=sse");
            var req = newAuthenticatedBuilder(uri, config.apiKey(), Duration.ofSeconds(90))
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(searchReq.toString()))
                .build();
            JsonObject raw = OpenAi.read(transport, req, "联网搜索");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

            var answerBuilder = new StringBuilder();
            var sources = new ArrayList<Map<String, String>>();
            int searchCount = 1;

            if (raw.get("candidates") instanceof JsonArray cands && !cands.isEmpty()
                && cands.get(0) instanceof JsonObject cand) {
                if (cand.get("content") instanceof JsonObject content
                    && content.get("parts") instanceof JsonArray parts) {
                    for (JsonElement pe : parts) {
                        if (!(pe instanceof JsonObject p)) continue;
                        boolean isThought = p.get("thought") instanceof JsonPrimitive th && th.isBoolean() && th.getAsBoolean();
                        if (!isThought && p.get("text") instanceof JsonPrimitive tx && tx.isString()) {
                            answerBuilder.append(tx.getAsString());
                        }
                    }
                }
                if (cand.get("groundingMetadata") instanceof JsonObject gm) {
                    if (gm.get("webSearchQueries") instanceof JsonArray qArr && !qArr.isEmpty()) {
                        searchCount = qArr.size();
                    }
                    if (gm.get("groundingChunks") instanceof JsonArray chunks) {
                        for (JsonElement ce : chunks) {
                            if (ce instanceof JsonObject ch && ch.get("web") instanceof JsonObject web) {
                                String url = web.get("uri") instanceof JsonPrimitive u && u.isString() ? u.getAsString() : "";
                                String title = web.get("title") instanceof JsonPrimitive t && t.isString() ? t.getAsString() : "";
                                if (!url.isEmpty() && sources.size() < 12) {
                                    var row = new LinkedHashMap<String, String>();
                                    if (!title.isEmpty()) row.put("title", title);
                                    row.put("url", url);
                                    sources.add(row);
                                }
                            }
                        }
                    }
                }
            }

            if (telemetry != null) {
                var normReply = new JsonObject();
                if (raw.get("usageMetadata") instanceof JsonObject u) {
                    normReply.add("usage", normalizeUsage(u, searchCount));
                }
                String respModel = raw.get("modelVersion") instanceof JsonPrimitive mv && mv.isString()
                    ? cleanModelId(mv.getAsString()) : null;
                telemetry.recordModel("subagent", config.provider(), model, respModel,
                    KikoTelemetry.parseUsage(normReply), elapsedMs, "completed");
            }

            String summary = answerBuilder.toString().strip();
            var out = new LinkedHashMap<String, Object>();
            out.put("query", query);
            out.put("answer", summary.isEmpty() ? "未检索到匹配的公开结果。" : summary);
            if (!sources.isEmpty()) {
                out.put("sources", sources);
            }
            return out;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (IOException failure) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (telemetry != null) {
                telemetry.recordModel("subagent", config.provider(), model, null,
                    KikoTelemetry.Usage.EMPTY, elapsedMs, "failed");
            }
            return Map.of("error", "当前模型网关未能完成 Google 联网搜索（" + failure.getMessage() + "），请改用内置 Wiki 工具或基于已知信息回答。");
        } finally {
            if (job != null) job.searchActivity(false);
        }
    }
}
