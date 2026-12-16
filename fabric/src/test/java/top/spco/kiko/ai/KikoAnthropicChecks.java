package top.spco.kiko.ai;

import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;
import static top.spco.kiko.KikoChecks.result;

import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Anthropic Messages 协议适配、提示词缓存前缀稳定性、思考签名绑定与流式检索续跑测试。
 */
public final class KikoAnthropicChecks {
    private KikoAnthropicChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        Path file = dir.resolve("anthropic-check.toml");
        try {
            checkAnthropic(file, memory);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkAnthropic(Path file, Path memory) throws Exception {
        checkThinkingBinding(file);
        Files.writeString(file, "provider=\"anthropic\"\napi_key=\"fixture\"\ndefault_model=\"claude-test\"\nweb_search=true\nreasoning_effort=\"high\"");
        var config = KikoAiConfig.load(file);
        assert config.baseUrl().equals(Anthropic.DEFAULT_BASE_URL);
        int[] rounds = {0};
        var original = json("""
            {"stop_reason":"tool_use","content":[{"type":"thinking","thinking":"internal","signature":"signed"},
              {"type":"tool_use","id":"tool-1","name":"get_model_pricing","input":{"query":"missing-fixture","offset":0}}]}
            """);
        OpenAi.Transport mock = req -> {
            assert req.headers().firstValue("authorization").isEmpty();
            assert req.headers().firstValue("x-api-key").orElseThrow().equals("fixture");
            assert req.headers().firstValue("anthropic-version").orElseThrow().equals("2023-06-01");
            var b = json(body(req));
            String sysText = b.get("system").isJsonArray()
                ? b.getAsJsonArray("system").get(0).getAsJsonObject().get("text").getAsString()
                : b.get("system").getAsString();
            assert sysText.contains(KikoAgent.SCOPE) && !b.has("input") && b.get("model").getAsString().equals("claude-test");
            assert b.getAsJsonObject("output_config").get("effort").getAsString().equals("high");
            if (req.uri().getPath().equals("/v1/messages/count_tokens")) {
                assert !b.has("max_tokens") && !b.has("stream") && b.get("system").isJsonPrimitive();
                return response("{\"input_tokens\":42}");
            }
            assert req.uri().getPath().equals("/v1/messages")
                && b.get("max_tokens").getAsInt() == Anthropic.DEFAULT_UNLIMITED_MAX_TOKENS
                && b.get("stream").getAsBoolean();
            assert b.getAsJsonArray("system").get(0).getAsJsonObject().getAsJsonObject("cache_control")
                .get("type").getAsString().equals("ephemeral");
            assert b.getAsJsonArray("tools").get(0).getAsJsonObject().has("input_schema");
            assert b.get("tools").toString().contains("web_search_20250305");
            var messages = b.getAsJsonArray("messages");
            if (rounds[0]++ == 0) return response(original.toString());
            assert messages.get(1).getAsJsonObject().get("content").equals(original.get("content"));
            var toolResult = messages.get(2).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject();
            assert toolResult.get("tool_use_id").getAsString().equals("tool-1") && toolResult.get("content").getAsString().contains("models");
            if (rounds[0] == 2) return response("""
                {"stop_reason":"pause_turn","content":[{"type":"server_tool_use","name":"web_search","id":"srv-1","input":{"query":"wiki"}}]}
                """);
            assert messages.size() == 4 && messages.get(3).getAsJsonObject().get("content").toString().contains("srv-1");
            return response("""
                {"stop_reason":"end_turn","content":[{"type":"text","text":"完成","citations":[{"url":"https://example.org/a","title":"资料"}]}]}
                """);
        };
        try (var tools = new KikoTools(memory, null, null, false)) {
            String answer = KikoAgent.run("查资料", config.defaultModel(), config, tools, mock);
            assert rounds[0] == 3 && answer.equals("完成") : answer;
        }
        // 兼容未开放 count_tokens 接口的第三方 Anthropic 网关（404/403 自动降级为本地估算）
        Files.writeString(file, "\nbase_url=\"https://missing-count.example/v1/\"", StandardOpenOption.APPEND);
        var gatewayConfig = KikoAiConfig.load(file);
        rounds[0] = 0;
        int[] countCalls = {0};
        OpenAi.Transport gateway = req -> {
            if (req.uri().getPath().endsWith("/count_tokens")) {
                countCalls[0]++;
                return new OpenAi.Response(404, "missing route");
            }
            return mock.send(req);
        };
        try (var tools = new KikoTools(memory, null, null, false)) {
            var job = new KikoJob<>("player", "查资料", null);
            String answer = KikoAgent.run(job.prompt, gatewayConfig.defaultModel(), gatewayConfig, tools, gateway, new JsonArray(), job, true);
            assert answer.contains("完成") && rounds[0] == 3 && countCalls[0] == 1;
            assert job.inputTokens.value() > 0 && job.inputTokens.label("上下文").contains("估算");
            rounds[0] = 0;
            String overThresholdReply = KikoAgent.run("木".repeat(1200), gatewayConfig.defaultModel(), gatewayConfig, tools, gateway);
            assert overThresholdReply.contains("完成") && rounds[0] == 3 && countCalls[0] == 1;
            rounds[0] = 0;
            OpenAi.Transport forbiddenCountGateway = req -> req.uri().getPath().endsWith("/count_tokens")
                ? new OpenAi.Response(403, "forbidden route")
                : mock.send(req);
            assert KikoAgent.run("查资料", config.defaultModel(), config, tools, forbiddenCountGateway).contains("完成") && rounds[0] == 3;
            expectIOException("模型 API 调用失败（HTTP 404）", () -> KikoAgent.run("在吗", gatewayConfig.defaultModel(), gatewayConfig, tools,
                req -> new OpenAi.Response(404, "missing route")));
            expectIOException("输入 token 计数失败（HTTP 401）", () -> KikoAgent.run("在吗", config.defaultModel(), config, tools,
                req -> new OpenAi.Response(401, "private error")));
        }
        var intent = KikoIntent.whileBusy("进度", "工作", "运行中", config, req -> {
            var payload = json(body(req));
            assert payload.getAsJsonObject("tool_choice").get("type").getAsString().equals("any");
            return response("""
                {"stop_reason":"tool_use","content":[{"type":"tool_use","id":"ctl-1","name":"manage_kiko","input":{"action":"PROGRESS","argument":"","number":0}}]}
                """);
        });
        assert intent.action() == KikoIntent.Action.PROGRESS;

        // 忙时意图请求默认不发不兼容的 output_config，且上游 400 时自动回退为 auto tool_choice
        var effortAnthropicCfg = new KikoAiConfig("anthropic", Anthropic.DEFAULT_BASE_URL, "fixture", "claude-haiku-5-5",
            "high", 0, 0, List.of("claude-haiku-5-5"), List.of(), 90000, 5, 10, Map.of(), null, "", "", false, false);
        int[] busyAttempts = {0};
        var fallbackIntent = KikoIntent.whileBusy("什么情况", "运行农场假人", "执行中", effortAnthropicCfg, req -> {
            busyAttempts[0]++;
            var payload = json(body(req));
            assert !payload.has("output_config");
            if (busyAttempts[0] == 1) {
                assert payload.getAsJsonObject("tool_choice").get("type").getAsString().equals("any");
                return new OpenAi.Response(400, "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Thinking may not be enabled when tool_choice forces tool use.\"}}");
            }
            assert payload.getAsJsonObject("tool_choice").get("type").getAsString().equals("auto");
            assert payload.getAsJsonArray("messages").size() == 1;
            return response("""
                {"stop_reason":"tool_use","content":[{"type":"tool_use","id":"ctl-2","name":"manage_kiko","input":{"action":"ASK","argument":"","number":0}}]}
                """);
        });
        assert busyAttempts[0] == 2 && fallbackIntent.action() == KikoIntent.Action.ASK;
        assert !OpenAi.sanitizeDiagnostic("Bearer sk-ant-secret1234567890 failed").contains("secret1234567890");
        var notes = new JsonArray();
        notes.add(json("{\"role\":\"user\",\"content\":\"记录位置\"}"));
        String note = new ContextCompression(config.defaultModel(), config, req -> {
            var reqJson = json(body(req));
            assert !reqJson.has("tools");
            if (req.uri().getPath().endsWith("count_tokens")) return response("{\"input_tokens\":12}");
            assert reqJson.get("max_tokens").getAsInt() == Anthropic.DEFAULT_UNLIMITED_MAX_TOKENS
                && reqJson.get("stream").getAsBoolean();
            return response("{\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":\"笔记\"}]}");
        }).summarize("", notes);
        assert note.equals("笔记");

        // max_output_tokens = 0 时按模型代际自适应默认 max_tokens，OpenAI 协议完全省略该字段
        var claude35Req = Anthropic.request(json("{\"model\":\"claude-3-5-sonnet-20241022\",\"instructions\":\"t\",\"input\":\"hi\"}"), false, "");
        assert claude35Req.get("max_tokens").getAsInt() == 8192 && !claude35Req.has("stream");
        var claude3Req = Anthropic.request(json("{\"model\":\"claude-3-haiku-20240307\",\"instructions\":\"t\",\"input\":\"hi\"}"), false, "");
        assert claude3Req.get("max_tokens").getAsInt() == 4096 && !claude3Req.has("stream");
        var claude55Req = Anthropic.request(json("{\"model\":\"claude-haiku-5-5\",\"instructions\":\"t\",\"input\":\"hi\"}"), false, "");
        assert claude55Req.get("max_tokens").getAsInt() == Anthropic.DEFAULT_UNLIMITED_MAX_TOKENS && claude55Req.get("stream").getAsBoolean();
        var unlimitedOpenAi = new KikoAiConfig("openai", OpenAi.DEFAULT_BASE_URL, "fixture", "gpt-test", "",
            0, KikoAgent.MAX_TOOL_CALLS, List.of("gpt-test"), List.of(),
            90000, 5, 10, Map.of(), null, "", "", false, false);
        try (var tools = new KikoTools(memory, null, null, false)) {
            assert !KikoAgent.request("gpt-test", unlimitedOpenAi, tools, null, new JsonArray(), false, -1).has("max_output_tokens");
        }
        String openAiNote = new ContextCompression("gpt-test", unlimitedOpenAi, req -> {
            var reqJson = json(body(req));
            assert !reqJson.has("max_output_tokens");
            return req.uri().getPath().endsWith("/input_tokens") ? response("{\"input_tokens\":12}") : answer("无上限笔记");
        }).summarize("", notes);
        assert openAiNote.equals("无上限笔记");

        Files.writeString(file, "provider=\"anthropic\"\nbase_url=\"https://proxy.example/custom/v1\"");
        assert KikoAiConfig.load(file).baseUrl().resolve("messages").getPath().equals("/custom/v1/messages");
        Files.writeString(file, "provider=\"anthropic\"\nreasoning_effort=\"minimal\"");
        expectIOException("reasoning_effort", () -> KikoAiConfig.load(file));
        Files.writeString(file, "provider=\"typo\"");
        expectIOException("provider", () -> KikoAiConfig.load(file));
        Files.writeString(file, "provider=\"anthropic\"\nbase_url=\"https://api.openai.com/v1/\"");
        expectIOException("base_url", () -> KikoAiConfig.load(file));
        checkClaudePausedSearch(memory, config);
        var cappedAnthropic = new KikoAiConfig("anthropic", Anthropic.DEFAULT_BASE_URL, "fixture", "claude-test", "high",
            4096, 6, List.of("claude-test"), List.of(),
            90000, 5, 10, Map.of(), null, "", "", true, true);
        checkClaudePausedSearch(memory, cappedAnthropic);
        checkClaudeStream();
        checkAnthropicPromptCaching(memory);
    }

    private static void checkAnthropicPromptCaching(Path memory) throws Exception {
        var cfg = new KikoAiConfig("anthropic", Anthropic.DEFAULT_BASE_URL, "fixture", "claude-haiku-5-5", "",
            4096, 50,
            List.of("claude-haiku-5-5", "claude-sonnet-5-5"), List.of(),
            32000, 5, 10, Map.of(), null, "", "", true, false);
        var job = new KikoJob<>("player", "新建地标并汇报", null);
        int[] started = {0};
        job.startWork = () -> started[0]++;
        var round1CorePrefix = new JsonArray();
        var round1WithoutManage = new JsonArray();
        int[] msgRound = {0};
        OpenAi.Transport transport = req -> {
            var b = json(body(req));
            if (req.uri().getPath().endsWith("/count_tokens")) {
                assert !b.toString().contains("cache_control");
                return response("{\"input_tokens\":500}");
            }
            var toolsArr = b.getAsJsonArray("tools");
            var sysArr = b.getAsJsonArray("system");
            var msgs = b.getAsJsonArray("messages");
            assert sysArr.size() == 1 && sysArr.get(0).getAsJsonObject().getAsJsonObject("cache_control")
                .get("type").getAsString().equals("ephemeral");

            int r = msgRound[0]++;
            if (r == 0) {
                int n = toolsArr.size();
                assert toolsArr.get(n - 1).getAsJsonObject().get("name").getAsString().equals(KikoIntent.TOOL);
                assert !toolsArr.get(n - 1).getAsJsonObject().has("cache_control");
                assert toolsArr.get(n - 2).getAsJsonObject().get("name").getAsString().equals("escalate_task");
                var webTool = toolsArr.get(n - 3).getAsJsonObject();
                assert webTool.get("type").getAsString().equals("web_search_20250305")
                    && webTool.get("max_uses").getAsInt() == 50
                    && webTool.getAsJsonObject("cache_control").get("type").getAsString().equals("ephemeral");
                assert toolsArr.asList().stream().noneMatch(t ->
                    t.getAsJsonObject().has("name") && "remember_location".equals(t.getAsJsonObject().get("name").getAsString()));
                assert toolsArr.asList().stream().anyMatch(t ->
                    t.getAsJsonObject().has("name") && KikoTools.ENABLE_TOOLSET.equals(t.getAsJsonObject().get("name").getAsString()));
                for (int i = 0; i <= n - 3; i++) round1CorePrefix.add(toolsArr.get(i));
                for (int i = 0; i < n - 1; i++) round1WithoutManage.add(toolsArr.get(i));

                assert msgs.size() == 1 && msgs.get(0).getAsJsonObject().getAsJsonArray("content")
                    .get(0).getAsJsonObject().has("cache_control");
                return response("""
                    {"stop_reason":"tool_use","content":[
                      {"type":"thinking","thinking":"step1","signature":"sig1"},
                      {"type":"tool_use","id":"call-1","name":"list_locations","input":{}}
                    ]}
                    """);
            }
            if (r == 1) {
                assert started[0] == 1;
                // 第 2 轮卸载 manage_kiko 后，tools 前缀与 max_uses 保持逐字节一致以命中缓存断点
                assert toolsArr.equals(round1WithoutManage) : "Tools prefix drifted between Round 1 and Round 2";
                assert !msgs.get(0).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject().has("cache_control");
                assert !msgs.get(1).getAsJsonObject().toString().contains("cache_control");
                var toolResBlock = msgs.get(2).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject();
                assert toolResBlock.get("type").getAsString().equals("tool_result")
                    && toolResBlock.getAsJsonObject("cache_control").get("type").getAsString().equals("ephemeral");
                return response("""
                    {"stop_reason":"tool_use","content":[
                      {"type":"tool_use","id":"call-2","name":"enable_toolset","input":{"toolsets":["warehouse_admin"]}}
                    ]}
                    """);
            }
            assert r == 2;
            // 第 3 轮动态挂载扩展工具集后，核心工具前缀依然逐字节不变
            for (int i = 0; i < round1CorePrefix.size(); i++) {
                assert toolsArr.get(i).equals(round1CorePrefix.get(i)) : "Core prefix drifted at index " + i;
            }
            assert toolsArr.asList().stream().anyMatch(t ->
                t.getAsJsonObject().has("name") && "remember_location".equals(t.getAsJsonObject().get("name").getAsString()));
            assert toolsArr.asList().stream().anyMatch(t ->
                t.getAsJsonObject().has("name") && "warehouse_create".equals(t.getAsJsonObject().get("name").getAsString()));
            return response("{\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":\"盘点完毕\"}]}");
        };
        try (var tools = new KikoTools(memory, cfg, null, true)) {
            String reply = KikoAgent.run(job.prompt, cfg.defaultModel(), cfg, tools, transport, new JsonArray(), job, true);
            assert reply.contains("盘点完毕") && msgRound[0] == 3;
        }

        // 默认按需挂载机制缩减超过 55% 的工具 Schema 体积，且读取技能时自动解锁所需工具集
        try (var fullTools = new KikoTools(memory, cfg, (name, args) -> Map.of(), true)) {
            fullTools.enableSkillCreation((n, a) -> Map.of());
            fullTools.enableResearch((n, a) -> Map.of());
            int allBytes = OpenAi.JSON.toJson(fullTools.definitions(job)).getBytes(StandardCharsets.UTF_8).length;
            int activeBytes = OpenAi.JSON.toJson(fullTools.activeDefinitions(job)).getBytes(StandardCharsets.UTF_8).length;
            assert activeBytes * 100 < allBytes * 45 : "Expected >55% tool schema reduction, got " + activeBytes + " / " + allBytes;
            assert fullTools.unlockedToolsets().isEmpty();
            var skillRes = result(fullTools.call("load_skill", "{\"name\":\"blueprint_lookup\"}", job));
            assert skillRes.getAsJsonArray("unlocked_toolsets").toString().contains("world_scan");
            assert fullTools.unlockedToolsets().contains(KikoTools.Toolset.WORLD_SCAN);
            assert fullTools.activeDefinitions(job).stream().anyMatch(d -> "find_schematics".equals(d.get("name").getAsString()));
            for (String tool : List.of("get_schematic_info", "read_schematic_blocks", "read_schematic_block_data",
                "read_schematic_entities", "compare_schematic")) {
                assert fullTools.activeDefinitions(job).stream().anyMatch(d -> tool.equals(d.get("name").getAsString()));
                assert KikoAgent.isReadOnlyTool(tool);
            }
        }
    }

    private static void checkThinkingBinding(Path file) throws Exception {
        var blocks = json("""
            {"type":"reasoning","anthropic_content":[{"type":"thinking","thinking":"","signature":"fixture"},
            {"type":"tool_use","id":"call-1","name":"mcw_wiki_read","input":{"title":"漏斗"}}]}
            """);
        var body = json("""
            {"model":"claude-haiku-5-5","instructions":"test","max_output_tokens":256,"input":[
            {"role":"user","content":"test"}]}
            """);
        for (boolean official : List.of(true, false)) {
            Files.writeString(file, "provider='anthropic'\napi_key='fixture'\n"
                + (official ? "" : "base_url='https://proxy.example/v1'"));
            var config = KikoAiConfig.load(file);
            for (boolean count : List.of(true, false)) {
                var first = body.deepCopy();
                for (boolean replay : List.of(false, true)) {
                    if (replay) {
                        first.getAsJsonArray("input").add(blocks);
                        first.getAsJsonArray("input").add(json("{\"type\":\"function_call_output\",\"call_id\":\"call-1\",\"output\":\"ok\"}"));
                    }
                    Anthropic.post(count, first, config, req -> {
                        var nativeBody = json(body(req));
                        assert req.headers().firstValue("anthropic-beta").orElse("").equals(official && replay
                            ? "thinking-binding-controls-2026-08-01" : "");
                        assert nativeBody.has("thinking") == (official && replay);
                        if (official && replay) assert nativeBody.get("thinking").equals(json("""
                            {"type":"adaptive","block_binding":{"prefix_mismatch_behavior":"drop_block"}}"""));
                        if (replay) {
                            var messages = nativeBody.getAsJsonArray("messages");
                            assert messages.get(1).getAsJsonObject().get("content").equals(blocks.get("anthropic_content"));
                            assert messages.get(2).toString().contains("call-1");
                        }
                        return response(count ? "{\"input_tokens\":123}" : "{\"stop_reason\":\"end_turn\",\"content\":[]}");
                    }, "测试", Duration.ofSeconds(1));
                }
            }
        }
    }

    private static void checkClaudePausedSearch(Path memory, KikoAiConfig config) throws Exception {
        var job = new KikoJob<>("player", "查版本", null);
        var first = new JsonArray();
        int burst = config.maxToolCalls() > 0 ? config.maxToolCalls() : KikoAgent.MAX_SEARCH_CONTINUATIONS;
        for (int i = 1; i < burst; i++) {
            first.add(result(Map.of("type", "server_tool_use", "id", "s" + i, "name", "web_search", "input", Map.of("query", "wiki"))));
            first.add(result(Map.of("type", "web_search_tool_result", "tool_use_id", "s" + i, "content", List.of())));
        }
        var lastSearch = result(Map.of("type", "server_tool_use", "id", "last", "name", "web_search", "input", Map.of("query", "java")));
        var rawLink = Map.of("type", "web_search_result", "url", "https://example.org/wiki", "title", "Wiki", "encrypted_content", "opaque-fixture");
        var rows = List.of(rawLink, rawLink, Map.of("type", "web_search_result", "url", "file:///private-data"));
        var lastResult = result(Map.of("type", "web_search_tool_result", "tool_use_id", "last", "content", rows));
        var expected = new JsonArray();
        var originalTools = new JsonArray();
        int[] round = {0};
        OpenAi.Transport transport = req -> {
            var b = json(body(req));
            if (req.uri().getPath().endsWith("count_tokens")) return response("{\"input_tokens\":64}");
            var messages = b.getAsJsonArray("messages");
            var last = messages.get(messages.size() - 1).getAsJsonObject();
            switch (++round[0]) {
                case 1 -> {
                    originalTools.addAll(b.getAsJsonArray("tools"));
                    assert job.steer("只看 Java 版");
                    expected.addAll(first);
                    return response(OpenAi.JSON.toJson(Map.of("stop_reason", "pause_turn", "content", first)));
                }
                case 2, 3 -> {
                    assert b.get("tools").equals(originalTools) && b.getAsJsonObject("tool_choice").get("type").getAsString().equals("auto");
                    assert messages.size() == 2 && last.get("role").getAsString().equals("assistant");
                    assert last.get("content").equals(expected) && job.consumed.isEmpty();
                    if (round[0] == 2) {
                        expected.add(lastSearch);
                        return response(OpenAi.JSON.toJson(Map.of("stop_reason", "pause_turn", "content", List.of(lastSearch))));
                    }
                    return response(OpenAi.JSON.toJson(Map.of("stop_reason", "end_turn", "content", List.of(lastResult, Map.of("type", "text", "text", "查询完成")))));
                }
                case 4 -> {
                    assert last.get("role").getAsString().equals("user") && last.get("content").toString().contains("只看 Java 版");
                    String expectedChoice = config.maxToolCalls() > 0 ? "none" : "auto";
                    assert b.getAsJsonObject("tool_choice").get("type").getAsString().equals(expectedChoice);
                    return response("{\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":\"Java 版结果\"}]}");
                }
                default -> throw new AssertionError("unexpected continuation");
            }
        };
        try (var tools = new KikoTools(memory, null, null, false)) {
            String answer = KikoAgent.run(job.prompt, config.defaultModel(), config, tools, transport, new JsonArray(), job, true);
            assert round[0] == 4 && job.consumed.equals(List.of("只看 Java 版"));
            assert answer.equals("Java 版结果");
        }
    }

    private static void checkClaudeStream() throws Exception {
        String events = """
            {"type":"message_start","message":{"content":[],"stop_reason":null}}
            {"type":"content_block_start","content_block":{"type":"server_tool_use","id":"s1","name":"web_search","input":{}}}
            {"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"{"}}
            {"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"}"}}
            {"type":"content_block_stop"}
            {"type":"content_block_start","content_block":{"type":"web_search_tool_result","tool_use_id":"s1","content":[]}}
            {"type":"content_block_stop"}
            {"type":"content_block_start","content_block":{"type":"text","text":""}}
            {"type":"content_block_delta","delta":{"type":"text_delta","text":"答"}}
            {"type":"content_block_delta","delta":{"type":"citations_delta","citation":{"url":"https://example.org","title":"来源"}}}
            {"type":"content_block_delta","delta":{"type":"text_delta","text":"案"}}
            {"type":"content_block_stop"}
            {"type":"message_delta","delta":{"stop_reason":"end_turn"}}
            {"type":"message_stop"}
            """;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var checked = new AtomicBoolean();
        server.createContext("/proxy/v1/messages", exchange -> {
            try (exchange) {
                var incoming = json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                var headers = exchange.getRequestHeaders();
                checked.set("POST".equals(exchange.getRequestMethod()) && incoming.get("stream").getAsBoolean()
                    && !incoming.has("input") && "test-key".equals(headers.getFirst("x-api-key"))
                    && headers.getFirst("Authorization") == null && "text/event-stream".equals(headers.getFirst("Accept")));
                StringBuilder wire = new StringBuilder();
                String stream = incoming.get("messages").toString().contains("simulate-overload")
                    ? "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"private-data\"}}" : events;
                for (String line : stream.lines().toList()) wire.append("data: ").append(line).append("\n\n");
                byte[] bytes = wire.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var states = new ArrayList<Boolean>();
        JsonObject reply;
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/proxy/v1/");
            var config = new KikoAiConfig("anthropic", base, "test-key", "fixture", "", 4096, KikoAgent.MAX_TOOL_CALLS,
                List.of("fixture"), List.of(), 1000, 5, 10, Map.of(), null, "", "", true, false);
            var request = json("{\"model\":\"fixture\",\"instructions\":\"test\",\"input\":\"hello\",\"stream\":true,\"max_output_tokens\":100}");
            var client = new ContextCompression("fixture", config, req -> OpenAi.send(req, states::add));
            reply = client.post("responses", request, "测试");
            request.addProperty("input", "simulate-overload");
            expectIOException("Claude 服务繁忙，请稍后再试。", () -> client.post("responses", request, "测试"));
        } finally {
            server.stop(0);
        }
        assert checked.get() && states.equals(List.of(true, false));
        var part = reply.getAsJsonArray("output").get(0).getAsJsonObject().getAsJsonArray("anthropic_content").get(2).getAsJsonObject();
        assert part.get("text").getAsString().equals("答案") && part.getAsJsonArray("citations").size() == 1;
    }
}
