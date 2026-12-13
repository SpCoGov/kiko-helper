package top.spco.kiko.ai;

import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;

import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HTTP 代理选择器、OpenAI 网关透传、托管联网搜索与 Gemini 官方/反代协议测试。
 */
public final class KikoProvidersChecks {
    private KikoProvidersChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        Path file = dir.resolve("providers-check.toml");
        try {
            checkProvider(file, memory);
            checkProxySupport(file);
            checkGemini(file, memory);
            checkWebSearch(file, memory);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkProxySupport(Path file) throws Exception {
        assert KikoProxy.normalizeConfigProxy("").equals("");
        assert KikoProxy.normalizeConfigProxy("auto").equals("");
        assert KikoProxy.normalizeConfigProxy("DIRECT").equals("direct");
        assert KikoProxy.normalizeConfigProxy("127.0.0.1:7890").equals("http://127.0.0.1:7890");
        assert KikoProxy.normalizeConfigProxy("http://[::1]:7890/").equals("http://[::1]:7890");

        // 自动代理遵循 HTTPS_PROXY、NO_PROXY、Windows 注册表代理配置，并始终绕过本地回环地址
        var envMap = Map.of("HTTPS_PROXY", "http://127.0.0.1:7890", "NO_PROXY", ".internal.example,direct.org");
        var winDisabled = new KikoProxy.WinProxySettings(false, "", "");
        assert KikoProxy.selectAuto(URI.create("https://127.0.0.1:8080/v1"), envMap, winDisabled)
            .getFirst().type() == Proxy.Type.DIRECT;
        assert KikoProxy.selectAuto(URI.create("https://api.internal.example/v1"), envMap, winDisabled)
            .getFirst().type() == Proxy.Type.DIRECT;
        var selectedEnv = KikoProxy.selectAuto(URI.create("https://api.anthropic.com/v1/messages"), envMap, winDisabled);
        assert selectedEnv.getFirst().type() == Proxy.Type.HTTP
            && ((InetSocketAddress) selectedEnv.getFirst().address()).getPort() == 7890;

        var winEnabled = new KikoProxy.WinProxySettings(true,
            "http=127.0.0.1:7891;https=127.0.0.1:7892", "localhost;127.*;*.bypass.local;<local>");
        var selectedWin = KikoProxy.selectAuto(URI.create("https://api.anthropic.com/v1/messages"), Map.of(), winEnabled);
        assert selectedWin.getFirst().type() == Proxy.Type.HTTP
            && ((InetSocketAddress) selectedWin.getFirst().address()).getPort() == 7892;
        assert KikoProxy.selectAuto(URI.create("https://sub.bypass.local/v1"), Map.of(), winEnabled)
            .getFirst().type() == Proxy.Type.DIRECT;

        // 端到端 HTTP 代理连通验证：OpenAi.transport(config) 将请求经由 ai.toml 配置的代理转发
        var proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seenProxyUri = new AtomicReference<String>();
        proxyServer.createContext("/", exchange -> {
            try (exchange) {
                seenProxyUri.set(exchange.getRequestURI().toString());
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        proxyServer.start();
        try {
            int proxyPort = proxyServer.getAddress().getPort();
            Files.writeString(file, """
                api_key = "proxy-fixture"
                default_model = "gpt-test"
                proxy = "127.0.0.1:%d"
                """.formatted(proxyPort));
            var proxiedCfg = KikoAiConfig.load(file);
            assert proxiedCfg.proxy().equals("http://127.0.0.1:" + proxyPort);
            var resp = OpenAi.transport(proxiedCfg).send(HttpRequest.newBuilder(
                URI.create("http://proxied.example/v1/ping")).GET().build());
            assert resp.status() == 200 && resp.body().contains("\"ok\":true");
            assert seenProxyUri.get() != null && seenProxyUri.get().contains("/v1/ping") : seenProxyUri.get();
        } finally {
            proxyServer.stop(0);
        }
    }

    private static void checkGemini(Path file, Path memory) throws Exception {
        // 1. 默认官方地址、根路径自动补全 /v1beta 及跨供应商地址冲突拦截
        Files.writeString(file, "provider=\"gemini\"\napi_key=\"AIzaSyTestSecretKey1234567890\"\ndefault_model=\"gemini-2.5-pro\"");
        var officialCfg = KikoAiConfig.load(file);
        assert officialCfg.baseUrl().equals(Gemini.DEFAULT_BASE_URL);
        assert !OpenAi.sanitizeDiagnostic("key=AIzaSyTestSecretKey1234567890 failed").contains("AIzaSyTestSecretKey1234567890");
        assert Gemini.resolveEndpoint(URI.create("http://127.0.0.1:8045"), "gemini-2.5-pro", "generateContent", null)
            .toString().equals("http://127.0.0.1:8045/v1beta/models/gemini-2.5-pro:generateContent");
        assert Gemini.resolveEndpoint(URI.create("http://127.0.0.1:8317/v1beta/"), "models/gemini-3-flash-preview", "streamGenerateContent", "alt=sse")
            .toString().equals("http://127.0.0.1:8317/v1beta/models/gemini-3-flash-preview:streamGenerateContent?alt=sse");

        Files.writeString(file, "provider=\"gemini\"\nbase_url=\"https://api.openai.com/v1/\"");
        expectIOException("base_url", () -> KikoAiConfig.load(file));
        Files.writeString(file, "provider=\"openai\"\nbase_url=\"https://generativelanguage.googleapis.com/v1beta/\"");
        expectIOException("base_url", () -> KikoAiConfig.load(file));

        // 官方 googleapis.com 仅发送 x-goog-api-key，并在 :countTokens 使用 generateContentRequest 包装
        int[] officialCalls = {0};
        OpenAi.Transport officialMock = req -> {
            assert req.headers().firstValue("x-goog-api-key").orElseThrow().equals("AIzaSyTestSecretKey1234567890");
            assert req.headers().firstValue("authorization").isEmpty();
            var b = json(body(req));
            if (req.uri().getPath().endsWith(":countTokens")) {
                assert b.has("generateContentRequest") && !b.has("contents");
                return response("{\"totalTokens\":77}");
            }
            officialCalls[0]++;
            String toolsStr = b.getAsJsonArray("tools").toString();
            assert !toolsStr.contains("additionalProperties") && !toolsStr.contains("maxLength");
            for (var declEl : b.getAsJsonArray("tools").get(0).getAsJsonObject().getAsJsonArray("functionDeclarations")) {
                var decl = declEl.getAsJsonObject();
                if ("list_locations".equals(decl.get("name").getAsString())) {
                    assert !decl.has("parameters");
                }
            }
            return response("""
                {"modelVersion":"models/gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"官方通道正常"}]},"finishReason":"STOP"}],
                 "usageMetadata":{"promptTokenCount":77,"candidatesTokenCount":6}}
                """);
        };
        try (var tools = new KikoTools(memory, null, null, false)) {
            var job = new KikoJob<>("player", "测试官方 Gemini", null);
            String ans = KikoAgent.run(job.prompt, officialCfg.defaultModel(), officialCfg, tools, officialMock, new JsonArray(), job, false);
            assert ans.equals("官方通道正常") && officialCalls[0] == 1 && job.inputTokens.value() == 77 && !job.inputTokens.estimated();
        }

        // thinkingConfig：gemini-3 使用 thinkingLevel，gemini-2.5 使用 thinkingBudget，绝不混发
        var g3Req = Gemini.request(json("{\"model\":\"gemini-3.1-pro-preview\",\"instructions\":\"sys\",\"input\":\"hi\"}"), false, "high");
        var g3Think = g3Req.getAsJsonObject("generationConfig").getAsJsonObject("thinkingConfig");
        assert "high".equals(g3Think.get("thinkingLevel").getAsString()) && !g3Think.has("thinkingBudget");
        var g25Req = Gemini.request(json("{\"model\":\"gemini-2.5-pro\",\"instructions\":\"sys\",\"input\":\"hi\"}"), false, "medium");
        var g25Think = g25Req.getAsJsonObject("generationConfig").getAsJsonObject("thinkingConfig");
        assert g25Think.get("thinkingBudget").getAsInt() == 4096 && !g25Think.has("thinkingLevel");

        // 2. 第三方反代 SSE 全链路：双鉴权头、404 计数回退、thoughtSignature 多轮透传与独立 googleSearch 子请求
        int[] mainStep = {0};
        int[] searchSubRequests = {0};
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            try (exchange) {
                assert "ag-proxy-key".equals(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
                assert "Bearer ag-proxy-key".equals(exchange.getRequestHeaders().getFirst("Authorization"));
                String path = exchange.getRequestURI().getPath();
                String rawReq = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (path.endsWith(":countTokens")) {
                    byte[] notFound = "{\"error\":\"not implemented\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(404, notFound.length);
                    exchange.getResponseBody().write(notFound);
                    return;
                }
                assert path.equals("/v1beta/models/gemini-2.5-pro-thinking:streamGenerateContent");
                assert "alt=sse".equals(exchange.getRequestURI().getQuery());
                var reqJson = json(rawReq);
                var toolsArr = reqJson.getAsJsonArray("tools");
                if (toolsArr.size() == 1 && toolsArr.get(0).getAsJsonObject().has("googleSearch")) {
                    assert !toolsArr.get(0).getAsJsonObject().has("functionDeclarations");
                    searchSubRequests[0]++;
                    String searchSse = """
                        data: {"modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"内部检索推理","thought":true},{"text":"Carpet 假人可通过 /player 召唤。"}]},"finishReason":"STOP","groundingMetadata":{"webSearchQueries":["carpet mod fake player","minecraft carpet player command"],"groundingChunks":[{"web":{"uri":"https://github.com/gnembon/fabric-carpet","title":"fabric-carpet"}}]}}],"usageMetadata":{"promptTokenCount":60,"candidatesTokenCount":20,"thoughtsTokenCount":30}}

                        """;
                    byte[] bytes = searchSse.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }

                assert !toolsArr.toString().contains("\"googleSearch\"");
                assert toolsArr.toString().contains("\"web_search\"");
                int step = mainStep[0]++;
                String sse;
                if (step == 0) {
                    sse = """
                        data: {"modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"先查一下单价目录","thought":true}]}}]}

                        data: {"candidates":[{"content":{"role":"model","parts":[{"text":"并核实价格。","thought":true,"thoughtSignature":"sig-thought-0"},{"functionCall":{"id":"call-price-1","name":"get_model_pricing","args":{"query":"gemini-2.5-pro","offset":0}},"thoughtSignature":"sig-fn-0"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":400,"cachedContentTokenCount":150,"candidatesTokenCount":25,"thoughtsTokenCount":75}}

                        """;
                } else if (step == 1) {
                    var contents = reqJson.getAsJsonArray("contents");
                    var modelTurn = contents.get(1).getAsJsonObject();
                    assert "model".equals(modelTurn.get("role").getAsString());
                    var modelParts = modelTurn.getAsJsonArray("parts");
                    assert modelParts.get(0).getAsJsonObject().get("thought").getAsBoolean();
                    assert "sig-thought-0".equals(modelParts.get(0).getAsJsonObject().get("thoughtSignature").getAsString());
                    assert "sig-fn-0".equals(modelParts.get(1).getAsJsonObject().get("thoughtSignature").getAsString());
                    var fnResp = contents.get(2).getAsJsonObject().getAsJsonArray("parts").get(0).getAsJsonObject()
                        .getAsJsonObject("functionResponse");
                    assert "get_model_pricing".equals(fnResp.get("name").getAsString())
                        && "call-price-1".equals(fnResp.get("id").getAsString())
                        && fnResp.getAsJsonObject("response").has("models");
                    sse = """
                        data: {"modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"web_search","args":{"query":"carpet fake player"}},"thoughtSignature":"sig-fn-1"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":600,"cachedContentTokenCount":400,"candidatesTokenCount":20,"thoughtsTokenCount":40}}

                        """;
                } else {
                    var contents = reqJson.getAsJsonArray("contents");
                    String historyText = contents.toString();
                    assert historyText.contains("sig-fn-1") && historyText.contains("fabric-carpet");
                    sse = """
                        data: {"modelVersion":"gemini-2.5-pro","candidates":[{"content":{"role":"model","parts":[{"text":"隐藏思考内容绝不能发到公屏","thought":true},{"text":"查询完成：Gemini "}]} }]}

                        data: {"candidates":[{"content":{"role":"model","parts":[{"text":"与联网搜索均正常！"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":800,"cachedContentTokenCount":600,"candidatesTokenCount":18,"thoughtsTokenCount":50}}

                        """;
                }
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        proxy.start();
        try {
            var rootBase = URI.create("http://127.0.0.1:" + proxy.getAddress().getPort());
            var agConfig = new KikoAiConfig("gemini", rootBase, "ag-proxy-key", "gemini-2.5-pro-thinking", "",
                0, 0, List.of("gemini-2.5-pro-thinking"), List.of(), 90000, 5, 10, Map.of(), null, "", "", true, false);
            var job = new KikoJob<>("uuid-ag", "测试 Gemini 反代全链路", null);
            try (var tools = new KikoTools(memory, null, null, false)) {
                String reply = KikoAgent.run(job.prompt, agConfig.defaultModel(), agConfig, tools, OpenAi::send,
                    new JsonArray(), job, true, job.telemetry);
                assert reply.equals("查询完成：Gemini 与联网搜索均正常！") : reply;
                assert !reply.contains("隐藏思考内容");
                assert mainStep[0] == 3 && searchSubRequests[0] == 1;
                assert job.inputTokens.estimated();
            }
            var mCalls = job.telemetry.modelCallsSnapshot();
            assert mCalls.size() == 4;
            var firstMain = mCalls.getFirst();
            assert firstMain.inputTokens() == 400 && firstMain.cachedInputTokens() == 150
                && firstMain.outputTokens() == 100 && firstMain.reasoningTokens() == 75
                && firstMain.costNanos() != null && firstMain.costNanos() > 0;
            assert mCalls.stream().mapToInt(KikoTelemetry.ModelCall::webSearches).sum() == 2;
        } finally {
            proxy.stop(0);
        }

        // 3. 忙时意图遇到 *-thinking 模型拒绝 mode="ANY" 时降级为 AUTO，以及跨模型升档擦除旧签名
        var agLadder = new KikoAiConfig("gemini", URI.create("http://127.0.0.1:8045/v1beta/"), "ag-key",
            "gemini-2.5-flash", "high", 0, 0, List.of("gemini-2.5-flash", "gemini-3.1-pro-preview"), List.of(),
            90000, 5, 10, Map.of(), null, "", "", false, false);
        int[] intentTries = {0};
        var busyDecision = KikoIntent.whileBusy("还要多久", "盘点仓库", "执行中", agLadder, req -> {
            var payload = json(body(req));
            assert !payload.has("generationConfig");
            if (++intentTries[0] == 1) {
                assert "ANY".equals(payload.getAsJsonObject("toolConfig").getAsJsonObject("functionCallingConfig").get("mode").getAsString());
                return new OpenAi.Response(400, "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"Function calling mode ANY is not supported with thinking.\"}}");
            }
            assert "AUTO".equals(payload.getAsJsonObject("toolConfig").getAsJsonObject("functionCallingConfig").get("mode").getAsString());
            return response("""
                {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"manage_kiko","args":{"action":"PROGRESS","argument":"","number":0}},"thoughtSignature":"sig-intent"}]},"finishReason":"STOP"}]}
                """);
        });
        assert intentTries[0] == 2 && busyDecision.action() == KikoIntent.Action.PROGRESS;

        int[] escStep = {0};
        var escJob = new KikoJob<>("player", "跨模型升档测试", null);
        escJob.model = agLadder.defaultModel();
        try (var tools = new KikoTools(memory, agLadder, null)) {
            String escAns = KikoAgent.run(escJob.prompt, escJob.model, agLadder, tools, req -> {
                if (req.uri().getPath().endsWith(":countTokens")) return response("{\"totalTokens\":80}");
                var payload = json(body(req));
                int s = ++escStep[0];
                if (s == 1) {
                    assert req.uri().getPath().contains("gemini-2.5-flash");
                    return response("""
                        {"candidates":[{"content":{"role":"model","parts":[{"text":"初步排查","thought":true},{"functionCall":{"name":"list_locations","args":{}},"thoughtSignature":"flash-only-sig"}]},"finishReason":"STOP"}]}
                        """);
                }
                if (s == 2) {
                    return response("""
                        {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"escalate_task","args":{"difficulty":"hard"}},"thoughtSignature":"flash-esc-sig"}]},"finishReason":"STOP"}]}
                        """);
                }
                assert req.uri().getPath().contains("gemini-3.1-pro-preview");
                String contentsStr = payload.getAsJsonArray("contents").toString();
                assert !contentsStr.contains("flash-only-sig") && !contentsStr.contains("\"functionCall\"");
                assert contentsStr.contains("list_locations");
                return response("""
                    {"candidates":[{"content":{"role":"model","parts":[{"text":"Pro 模型已无缝接手完成"}]} ,"finishReason":"STOP"}]}
                    """);
            }, new JsonArray(), escJob, false);
            assert escAns.equals("Pro 模型已无缝接手完成") && escStep[0] == 3 && "gemini-3.1-pro-preview".equals(escJob.model);
        }
    }

    private static void checkWebSearch(Path file, Path memory) throws Exception {
        Files.writeString(file, "web_search=\"maybe\"");
        expectIOException("web_search", () -> KikoAiConfig.load(file));
        for (boolean enabled : List.of(false, true)) {
            Files.writeString(file, enabled ? "" : "web_search=false");
            var config = KikoAiConfig.load(file);
            try (var tools = new KikoTools(memory, null, null, false)) {
                String reply = KikoAgent.run("联网查资料", "test", config, tools, req -> {
                    var payload = json(body(req));
                    assert payload.getAsJsonArray("tools").asList().stream().anyMatch(t ->
                        t.getAsJsonObject().get("type").getAsString().equals("web_search")) == enabled;
                    if (req.uri().getPath().endsWith("/input_tokens")) return response("{\"input_tokens\":40}");
                    assert payload.getAsJsonArray("include").toString().contains("web_search_call.action.sources") == enabled;
                    if (!enabled) return answer("离线回答");
                    return response("""
                        {"status":"completed","output":[
                          {"type":"web_search_call","action":{"type":"search","sources":[{"url":"https://example.org/a"},{"url":"https://example.org/b"}]}},
                          {"type":"message","content":[{"type":"output_text","text":"📦甲和乙","annotations":[
                            {"type":"url_citation","url":"https://example.org/a","title":"甲","end_index":2},
                            {"type":"url_citation","url":"https://example.org/a","title":"甲","end_index":2},
                            {"type":"url_citation","url":"file:///invalid","end_index":4}]}]}]}
                        """);
                });
                if (enabled) assert reply.equals("📦甲和乙") : reply;
                else assert reply.equals("离线回答");
            }
        }
    }

    private static void checkProvider(Path file, Path memory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        record Call(String path, String authorization, JsonObject body) {}
        var calls = new ConcurrentLinkedQueue<Call>();
        server.createContext("/gateway/v1/responses", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                var payload = json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                calls.add(new Call(path, exchange.getRequestHeaders().getFirst("Authorization"), payload));
                String reply = path.endsWith("/input_tokens") ? "{\"input_tokens\":20}" : answer("完成").body();
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var tools = new KikoTools(memory, null, null, false)) {
            String root = "http://127.0.0.1:" + server.getAddress().getPort() + "/gateway/v1";
            String settings = """
                base_url = "%s"
                api_key = "fixture-only"
                default_model = "main"
                subagent_models = ["child-a", "child-b"]
                reasoning_effort = "high"
                max_output_tokens = 128
                """;
            Files.writeString(file, settings.formatted(root));
            var config = KikoAiConfig.load(file);
            Files.writeString(file, settings.formatted(root + "/"));
            assert KikoAiConfig.load(file).baseUrl().equals(config.baseUrl());
            assert KikoAgent.run("查仓库", config.defaultModel(), config, tools, OpenAi::send).equals("完成");
            var notes = new JsonArray();
            notes.add(json("{\"role\":\"user\",\"content\":\"仓库位置\"}"));
            assert new ContextCompression("main", config, OpenAi::send).summarize("", notes).equals("完成");
            var queries = json("{\"first\":\"东仓\",\"second\":\"西仓\"}");
            assert KikoResearch.run(queries, "main", config, null, SkillCatalog.load(null), memory, OpenAi::send)
                .equals(List.of("完成", "完成"));
            assert calls.size() == 8;
            for (var call : calls) {
                assert call.authorization().equals("Bearer fixture-only");
                assert call.body().getAsJsonObject("reasoning").get("effort").getAsString().equals("high");
            }
            for (String path : List.of("/gateway/v1/responses", "/gateway/v1/responses/input_tokens")) {
                var matching = calls.stream().filter(c -> c.path().equals(path)).toList();
                assert matching.stream().map(c -> c.body().get("model").getAsString()).sorted().toList()
                    .equals(List.of("child-a", "child-b", "main", "main"));
                for (var call : matching) {
                    if (path.endsWith("/input_tokens")) assert !call.body().has("max_output_tokens");
                    else assert call.body().get("max_output_tokens").getAsInt() == 128;
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
