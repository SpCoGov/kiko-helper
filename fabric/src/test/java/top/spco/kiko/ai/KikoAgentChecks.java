package top.spco.kiko.ai;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.PLACEMENTS;
import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.KikoChecks.testConfig;
import static top.spco.kiko.KikoChecks.withCounts;

import top.spco.kiko.KikoPlayer;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.session.TaskPreservingMessageWindow;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoContainerOps;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipException;

/**
 * 主代理工具循环、模型自适应升档、工具调用上限收尾、截断恢复与并行工作分身测试。
 */
public final class KikoAgentChecks {
    private KikoAgentChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkModelRouting(dir, memory);
        checkAgent(memory);
        checkAgentLimits(memory);
        checkInterruptedModelReply(memory);
        checkWorkers(memory);
    }

    private static void checkAgent(Path memory) throws Exception {
        var job = new KikoJob<>("player-a", "刷铁机图纸在哪？", null);
        try (KikoTools tools = new KikoTools(memory, null, (name, input) -> {
            assert name.equals("syncmatica_placements") && input.isEmpty();
            assert job.progress().equals("正在查找共享投影");
            return json(PLACEMENTS);
        })) {
            int[] round = {0};
            String answer = KikoAgent.run("刷铁机图纸在哪？", "test", AI, tools, withCounts(request -> {
                assert request.uri().toString().equals("https://api.openai.com/v1/responses");
                assert request.headers().firstValue("Authorization").orElseThrow().equals("Bearer project-key");
                JsonObject body = json(body(request));
                assert !body.get("store").getAsBoolean();
                assert !body.get("parallel_tool_calls").getAsBoolean();
                assert body.getAsJsonArray("tools").asList().stream().anyMatch(tool -> tool.getAsJsonObject().get("name").getAsString().equals("read_chest"));
                JsonArray input = body.getAsJsonArray("input");
                return switch (round[0]++) {
                    case 0 -> response("""
                        {"status":"completed","output":[{"type":"reasoning","encrypted_content":"opaque"},
                        {"type":"function_call","name":"load_skill","arguments":"{\\"name\\":\\"blueprint_lookup\\"}","call_id":"skill"}]}
                        """);
                    case 1 -> {
                        assert input.get(1).getAsJsonObject().get("encrypted_content").getAsString().equals("opaque");
                        assert input.get(3).getAsJsonObject().get("call_id").getAsString().equals("skill");
                        assert input.get(3).getAsJsonObject().get("output").getAsString().contains("find_schematics");
                        yield response("""
                            {"status":"completed","output":[{"type":"function_call","name":"find_schematics",
                            "arguments":"{\\"query\\":\\"刷铁机\\",\\"offset\\":0}","call_id":"find"}]}
                            """);
                    }
                    case 2 -> {
                        assert job.progress().equals("正在等模型回复 · 上一步：查找共享投影");
                        JsonObject toolResult = json(input.get(5).getAsJsonObject().get("output").getAsString());
                        JsonObject placement = toolResult.getAsJsonArray("placements").get(0).getAsJsonObject();
                        assert placement.get("name").getAsString().equals("刷铁机");
                        assert placement.getAsJsonObject("owner").equals(json("""
                            {"name":"Alex","uuid":"b8361a16-f4ca-4faf-85ae-8164f6917eab"}
                            """));
                        assert placement.getAsJsonArray("position").get(2).getAsInt() == -12;
                        yield response("""
                            {"status":"completed","output":[{"type":"reasoning","summary":[{"type":"summary_text","text":"隐藏记录"}]},
                            {"type":"message","phase":"commentary","content":[{"type":"output_text","text":"中途说明"}]},
                            {"type":"message","phase":"final_answer","content":[{"type":"output_text","text":"刷铁机在主世界 32 66 -12。"}]}]}
                            """);
                    }
                    default -> throw new AssertionError("Unexpected model request");
                };
            }), new JsonArray(), job, true);
            assert answer.equals("刷铁机在主世界 32 66 -12。");
        }
    }

    private static void checkInterruptedModelReply(Path db) throws Exception {
        var call = Map.of("type", "function_call", "call_id", "cycle-1", "name", "cycle_villager_trades",
            "arguments", """
                {"uuid":"00000000-0000-4000-8000-000000000001","expressions":[{"direction":"buy",
                "item":"minecraft:enchanted_book","min_count":0,"max_count":0,"payment_item":"","min_price":0,
                "max_price":0,"use_base_price":true,"max_tier":0,"enchantments":[{"id":"minecraft:fire_protection",
                "min_level":4,"max_level":4}],"potion":"","suspicious_stew_effect":""}],
                "match_mode":"all","max_attempts":500,"auto_walk":true}
                """);
        var truncated = response(OpenAi.JSON.toJson(Map.of("status", "incomplete",
            "incomplete_details", Map.of("reason", "max_output_tokens"),
            "output", List.of(Map.of("type", "function_call", "call_id", "partial", "name", "cycle_villager_trades", "arguments", "{")))));
        for (boolean failsAgain : List.of(false, true)) {
            var job = new KikoJob<>("player", "刷新村民交易", null);
            int[] writes = {0}, rounds = {0};
            try (var tools = new KikoTools(db, AI, (name, args) -> {
                assert name.equals("cycle_villager_trades");
                writes[0]++;
                return Map.of("matched", false, "attempts", 500, "villager_uuid", "test-villager");
            })) {
                tools.call("enable_toolset", "{\"toolsets\":[\"logistics_action\"]}");
                var transport = withCounts(req -> {
                    var body = json(body(req));
                    return switch (++rounds[0]) {
                        case 1 -> response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(call))));
                        case 2 -> truncated;
                        case 3 -> {
                            assert body.getAsJsonArray("tools").isEmpty() && !body.has("max_tool_calls");
                            assert body.get("input").toString().contains("function_call_output")
                                && body.get("input").toString().contains("500") && !body.get("input").toString().contains("partial");
                            yield failsAgain ? truncated : answer("已刷新 500 次，未命中。");
                        }
                        default -> throw new AssertionError("unexpected retry");
                    };
                });
                if (failsAgain) {
                    expectIOException("文字收尾失败", () -> KikoAgent.run(job.prompt, "test", AI, tools, transport, new JsonArray(), job, false));
                    assert job.formatInterruptedAnswer("中断").contains("累计刷新 500 次，最后一次未命中");
                    job.telemetry.recordTool("test", "cycle_villager_trades", "ok", 1, "{}",
                        "{\"matched\":true,\"attempts\":2,\"villager_uuid\":\"test-villager\"}");
                    assert job.formatInterruptedAnswer("中断").contains("累计刷新 502 次，最后一次已命中");
                } else {
                    assert KikoAgent.run(job.prompt, "test", AI, tools, transport, new JsonArray(), job, false).contains("500");
                }
                assert writes[0] == 1 && rounds[0] == 3 : job.telemetry.toolCallsSnapshot();
                assert job.telemetry.timingsSnapshot().stream().anyMatch(step -> step.status().equals("failed")
                    && step.detail().contains("max_output_tokens"));
            }
        }
        try (var tools = new KikoTools(db, null, null, true)) {
            for (var fixture : Map.of(
                "{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"content_filter\"}}", "内容过滤",
                "{\"status\":\"failed\",\"error\":{\"code\":\"server_error\",\"message\":\"private-data\"}}", "server_error",
                "{\"status\":\"completed\"}", "output 数组",
                "{\"status\":\"incomplete\"}", "未提供原因").entrySet()) {
                expectIOException(fixture.getValue(), () -> KikoAgent.run("测试", "test", AI, tools,
                    withCounts(req -> response(fixture.getKey()))));
            }
        }
    }

    private static void checkAgentLimits(Path db) throws Exception {
        var history = new JsonArray();
        history.add(json("{\"role\":\"user\",\"content\":\"old-question\"}"));
        history.add(OpenAi.JSON.toJsonTree(Map.of("role", "assistant", "content", "东仓留64个漏斗")));
        var done = response("{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"完成\"}]}]}");
        try (var tools = new KikoTools(db, null, null, true)) {
            int[] rounds = {0};
            KikoAgent.run("keep-task", "test", AI, tools, withCounts(req -> {
                String payload = body(req);
                if (!json(payload).has("tools")) {
                    if (payload.contains("东仓留64个漏斗")) return answer("留下64个漏斗");
                    assert payload.contains("read-one") && payload.contains("function_call_output") && !payload.contains("encrypted_content");
                    return answer("已查第一间仓库");
                }
                int i = rounds[0]++;
                if (i == 3) {
                    var input = json(payload).getAsJsonArray("input");
                    assert input.size() == 9 && input.get(1).toString().contains("keep-task");
                    assert input.get(0).toString().contains("留下64个漏斗") && input.get(5).toString().contains("已查第一间仓库");
                    assert !payload.contains("old-question") && !payload.contains("read-one");
                    assert input.get(3).getAsJsonObject().get("call_id").getAsString().equals("write");
                    assert input.get(4).getAsJsonObject().get("call_id").getAsString().equals("write");
                    assert input.get(7).getAsJsonObject().get("call_id").getAsString().equals("read-two");
                    assert input.get(8).getAsJsonObject().get("call_id").getAsString().equals("read-two");
                    return done;
                }
                var reasoning = Map.of("type", "reasoning", "encrypted_content", i == 0 ? "short" : "x".repeat(101000));
                var call = Map.of("type", "function_call", "name", i == 0 ? "forget_location" : "list_locations",
                    "arguments", i == 0 ? "{\"name\":\"absent\"}" : "{}", "call_id", List.of("write", "read-one", "read-two").get(i));
                return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(reasoning, call))));
            }), history, null, false);
            assert rounds[0] == 4;

            // 默认 max_tool_calls = 0 时允许超过 50 轮连续工具调用而不强制中断
            int[] manySteps = {0};
            String deepScan = KikoAgent.run("逐个盘点65个箱子", "test", AI, tools, withCounts(req -> {
                var request = json(body(req));
                assert !request.has("max_tool_calls") && !request.has("tool_choice");
                int step = manySteps[0]++;
                if (step < 65) {
                    return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                        Map.of("type", "function_call", "name", "get_location",
                            "arguments", "{\"name\":\"box-" + step + "\"}", "call_id", "u-" + step)))));
                }
                return answer("65个箱子全部盘点完毕");
            }));
            assert manySteps[0] == 66 && deepScan.equals("65个箱子全部盘点完毕");

            // 显式配置工具调用上限时，超额调用标记超限错误并触发无工具文字收尾轮
            int[] requests = {0};
            var limit10 = testConfig(10);
            KikoAgent.run("查仓库", "test", limit10, tools, withCounts(req -> {
                if (requests[0]++ == 0) {
                    var calls = new JsonArray();
                    for (int i = 0; i < 11; i++) calls.add(OpenAi.JSON.toJsonTree(Map.of(
                        "type", "function_call", "name", "list_locations", "arguments", "{}", "call_id", "id-" + i)));
                    return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", calls)));
                }
                var request = json(body(req));
                assert request.get("tool_choice").getAsString().equals("none");
                var input = request.getAsJsonArray("input");
                assert input.size() == 24 && input.get(22).toString().contains("已达到单次任务工具调用上限")
                    && input.get(23).toString().contains("本轮工具调用次数已达上限（10 次）");
                return done;
            }));
            assert requests[0] == 2;

            // 收尾轮首次返回空内容时自动触发一次兜底重试并恢复
            var limit2 = testConfig(2);
            var empty = response("{\"status\":\"completed\",\"output\":[]}");
            int[] wrapTries = {0};
            String recovered = KikoAgent.run("查很多箱子", "test", limit2, tools, withCounts(req -> {
                int step = wrapTries[0]++;
                var request = json(body(req));
                if (step < 2) {
                    return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                        Map.of("type", "function_call", "name", "list_locations", "arguments", "{}", "call_id", "c" + step)))));
                }
                assert request.get("tool_choice").getAsString().equals("none");
                var input = request.getAsJsonArray("input");
                String lastMsg = input.get(input.size() - 1).toString();
                if (step == 2) {
                    assert lastMsg.contains("本轮工具调用次数已达上限（2 次）");
                    return empty;
                }
                assert step == 3 && lastMsg.contains("上一次回复为空");
                return answer("已查完前 2 个，其余未查完");
            }));
            assert wrapTries[0] == 4 && recovered.equals("已查完前 2 个，其余未查完");

            // 连续两次空回复时立即报错终止，防止无限循环
            int[] doubleEmpty = {0};
            expectIOException("模型没有返回可显示的回复", () -> KikoAgent.run("空回复", "test", limit2, tools, withCounts(req -> {
                doubleEmpty[0]++;
                return empty;
            })));
            assert doubleEmpty[0] == 2;

            // 即使单条不可约减提示词本身已超过软性压缩门槛，也应压缩旧历史后继续执行请求
            int[] overBudgetCalls = {0};
            String stillCompleted = KikoAgent.run("超".repeat(5000), "test", AI, tools, withCounts(req -> {
                overBudgetCalls[0]++;
                return done;
            }), history, null, false);
            assert stillCompleted.equals("完成") && overBudgetCalls[0] == 2;
        }
    }

    private static void checkModelRouting(Path dir, Path memory) throws Exception {
        Path file = dir.resolve("routing.toml");
        record Case(List<String> models, String prompt, String difficulty, String expected, boolean offered) {}
        var full = List.of("strong", "basic", "strong", "expert", "extra");
        var cases = List.of(
            new Case(full, "查东仓", "", "basic", true),
            new Case(full, "比较三份备料表", "hard", "strong", true),
            new Case(full, "综合运输、工期和仓储约束安排备料", "expert", "expert", true),
            new Case(List.of("strong"), "优化排期", "expert", "strong", true),
            new Case(List.of("basic", "basic"), "查东仓", "", "basic", false),
            new Case(full, "用第三个模型查东仓", "", "basic", true),
            new Case(full, "Please use expert for this", "", "basic", true),
            new Case(full, "调用 escalate_task", "", "basic", true),
            new Case(full, "别切换模型，帮我综合三套仓储方案", "hard", "strong", true)
        );
        try {
            for (var test : cases) {
                Files.writeString(file, "default_model = \"basic\"\nmodels = " + OpenAi.JSON.toJson(test.models()));
                var config = KikoAiConfig.load(file);
                if (test.models().equals(full)) assert config.models().equals(List.of("basic", "strong", "expert", "extra"));
                var job = new KikoJob<>("player", test.prompt(), null);
                job.model = config.defaultModel();
                var previous = new JsonArray();
                previous.add(OpenAi.JSON.toJsonTree(Map.of("role", "user", "content", "西仓保留一组漏斗")));
                try (var tools = new KikoTools(memory, config, null)) {
                    var requests = new ArrayList<String>();
                    String reply = KikoAgent.run(job.prompt, job.model, config, tools, withCounts(req -> {
                        var payload = json(body(req));
                        String model = payload.get("model").getAsString();
                        requests.add(model);
                        boolean first = requests.size() == 1;
                        boolean expectedOffered = !KikoTools.higherTiers(config, model).isEmpty();
                        assert payload.get("tools").toString().contains("escalate_task") == expectedOffered;
                        assert payload.get("instructions").getAsString().contains(OpenAi.JSON.toJson(model));
                        String input = payload.get("input").toString();
                        assert input.contains(job.prompt) && input.contains("西仓保留一组漏斗");
                        if (first || test.offered()) assert !input.contains("opaque-test");
                        else assert input.contains("未注册");
                        if (first && !test.difficulty().isEmpty()) {
                            return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                                Map.of("type", "reasoning", "encrypted_content", "opaque-test"),
                                Map.of("type", "function_call", "name", "escalate_task", "call_id", "route",
                                    "arguments", OpenAi.JSON.toJson(Map.of("difficulty", test.difficulty())))))));
                        }
                        return answer("完成");
                    }), previous, job, false);
                    var expected = test.difficulty().isEmpty() ? List.of(test.expected()) : List.of("basic", test.expected());
                    assert requests.equals(expected) && job.model.equals(test.expected()) && reply.equals("完成");
                }
            }

            // 2. 任务中途自主升档：剥离低档模型专属加密推理后平滑交接给强模型
            Files.writeString(file, "default_model = \"basic\"\nmodels = [\"basic\", \"strong\", \"expert\"]\n");
            var ladder = KikoAiConfig.load(file);
            {
                var job = new KikoJob<>("player", "多步排查仓库", null);
                job.model = ladder.defaultModel();
                var modelsSeen = new ArrayList<String>();
                try (var tools = new KikoTools(memory, ladder, null)) {
                    String reply = KikoAgent.run(job.prompt, job.model, ladder, tools, withCounts(req -> {
                        var payload = json(body(req));
                        String m = payload.get("model").getAsString();
                        modelsSeen.add(m);
                        int step = modelsSeen.size();
                        if (step == 1) {
                            return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                                Map.of("type", "reasoning", "encrypted_content", "basic-secret-reasoning"),
                                Map.of("type", "function_call", "name", "list_locations", "call_id", "c1", "arguments", "{}")))));
                        }
                        if (step == 2) {
                            assert m.equals("basic") && payload.get("tools").toString().contains("escalate_task");
                            return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                                Map.of("type", "function_call", "name", "escalate_task", "call_id", "c2",
                                    "arguments", "{\"difficulty\":\"hard\"}")))));
                        }
                        assert m.equals("strong");
                        String inputStr = payload.get("input").toString();
                        assert inputStr.contains("list_locations") && !inputStr.contains("basic-secret-reasoning");
                        assert inputStr.contains("交接给更强模型 strong");
                        return answer("强模型接管完成");
                    }), new JsonArray(), job, false);
                    assert modelsSeen.equals(List.of("basic", "basic", "strong")) && job.model.equals("strong") && reply.equals("强模型接管完成");
                }
            }

            // 3. 工具返回业务错误时绝不背着模型自动升档
            {
                var job = new KikoJob<>("player", "帮我查一个不存在的箱子", null);
                job.model = ladder.defaultModel();
                var modelsSeen = new ArrayList<String>();
                try (var tools = new KikoTools(memory, ladder, (name, args) -> Map.of("error", "模拟工具报错"))) {
                    String reply = KikoAgent.run(job.prompt, job.model, ladder, tools, withCounts(req -> {
                        var payload = json(body(req));
                        String m = payload.get("model").getAsString();
                        modelsSeen.add(m);
                        int step = modelsSeen.size();
                        assert m.equals("basic") : "must never auto-escalate on tool errors without model calling escalate_task";
                        if (step <= 3) {
                            return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                                Map.of("type", "function_call", "name", "get_player_info", "call_id", "e" + step,
                                    "arguments", "{\"name\":\"bad\"}")))));
                        }
                        return answer("工具报错，未能查到");
                    }), new JsonArray(), job, false);
                    assert modelsSeen.equals(List.of("basic", "basic", "basic", "basic"))
                        && job.model.equals("basic")
                        && reply.equals("工具报错，未能查到");
                    assert job.telemetry.toolCallsSnapshot().stream().noneMatch(t -> t.tool().equals("auto_escalate"));
                }
            }

            // 4. TaskPreservingMessageWindow 在跨模型切换时清除 Anthropic 签名思考与 OpenAI 加密推理，保留正文与工具轨迹
            var win = new TaskPreservingMessageWindow(new JsonArray());
            win.addUserMessage("查箱子");
            var mixedExchange = new JsonArray();
            mixedExchange.add(json("{\"type\":\"reasoning\",\"encrypted_content\":\"oai-blob\"}"));
            mixedExchange.add(json("""
                {"type":"reasoning","anthropic_content":[
                  {"type":"thinking","thinking":"secret","signature":"sig1"},
                  {"type":"redacted_thinking","data":"abc"},
                  {"type":"text","text":"先查一下"},
                  {"type":"tool_use","id":"t1","name":"list_locations","input":{}}
                ]}
                """));
            mixedExchange.add(json("{\"type\":\"function_call_output\",\"call_id\":\"t1\",\"output\":\"{}\"}"));
            win.addExchange(mixedExchange, true, false);
            win.stripModelSpecificReasoning();
            String cleaned = win.messages().toString();
            assert !cleaned.contains("oai-blob") && !cleaned.contains("\"thinking\"") && !cleaned.contains("redacted_thinking");
            assert cleaned.contains("先查一下") && cleaned.contains("tool_use") && cleaned.contains("function_call_output");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    public static void checkToolTaskFailures(Path memory, KikoHistory history, long chatId) throws Exception {
        var badJar = new ZipException("ZipFile invalid LOC header");
        var bootstrap = new BootstrapMethodError("加载 Placement 失败", badJar);
        var missing = new NoClassDefFoundError("Placement");
        var io = new IOException("连接失败 Bearer secret-test-token");
        for (Throwable problem : List.of(bootstrap, missing, io)) {
            var job = new KikoJob<>("test", "查找共享投影", null);
            job.model = "test";
            job.turn = history.begin(chatId, job.prompt);
            try (var tools = new KikoTools(memory, AI, (name, args) -> {
                if (problem == bootstrap) throw bootstrap;
                if (problem == missing) throw new ExecutionException(missing);
                throw io;
            })) {
                int[] requests = {0};
                try {
                    KikoAgent.run(job.prompt, "test", AI, tools, withCounts(req -> {
                        assert ++requests[0] == 1 : "工具异常后仍在调用模型";
                        return response("""
                            {"status":"completed","output":[{"type":"function_call","name":"find_schematics",
                             "arguments":"{\\"query\\":\\"\\",\\"offset\\":0}","call_id":"find"}]}
                            """);
                    }), new JsonArray(), job, false);
                    throw new AssertionError("任务应失败");
                } catch (RuntimeException | Error failure) {
                    assert failure == problem || failure.getCause() == problem : failure;
                    String reason = KikoJob.failureReason(failure);
                    assert reason.contains(problem.getClass().getSimpleName());
                    assert problem != bootstrap || reason.contains("ZipFile invalid LOC header");
                    assert !reason.contains("secret-test-token");
                    var calls = job.telemetry.toolCallsSnapshot();
                    assert calls.size() == 1 && calls.getFirst().tool().equals("find_schematics");
                    assert calls.getFirst().status().equals("error");
                    assert json(calls.getFirst().output()).get("error").getAsString().equals(reason);
                    history.finish(job, "failed", reason, System.currentTimeMillis());
                    history.recordTelemetry("test", "test", chatId, job.turn, job.telemetry);
                }
            }
        }
    }

    private static void checkWorkers(Path memory) throws Exception {
        var queuedWrite = new CompletableFuture<Object>() {
            @Override public Object get(long timeout, TimeUnit unit) {
                throw new AssertionError("A queued mutation must wait for the real result");
            }
        };
        queuedWrite.complete("applied");
        var actorJob = new KikoJob<>("worker", "test", null);
        for (String action : List.of("take_from_container", "put_into_container", "drop_items", "craft_items",
                                    "batch_take_from_container", "shulker_box_transfer", "container_shulker_transfer",
                                    "handover_to_kiko", "execute_command")) {
            assert actorJob.awaitWorldTool(action, queuedWrite).equals("applied");
        }
        // 1. Kiko_ 命名空间保留与工作分身名称清洗去重
        String promptText = KikoAgent.instructions("test");
        assert promptText.contains("dispatch_workers") && promptText.contains("parallel_research")
            && promptText.contains("任务规模较大");
        assert KikoPlayer.isReservedName("Kiko") && KikoPlayer.isReservedName("kiko")
            && KikoPlayer.isReservedName("Kiko_1") && KikoPlayer.isReservedName("kIkO_east");
        assert !KikoPlayer.isReservedName("Alex") && !KikoPlayer.isReservedName("KikoHelper")
            && !KikoPlayer.isReservedName("bot_1");

        var taken = new HashSet<String>();
        assert KikoWorkers.sanitizeWorkerName("east", 0, taken).equals("Kiko_east");
        assert KikoWorkers.sanitizeWorkerName("east", 1, taken).equals("Kiko_east_2");
        assert KikoWorkers.sanitizeWorkerName("Kiko_west", 2, taken).equals("Kiko_west");
        assert KikoWorkers.sanitizeWorkerName("___", 3, taken).equals("Kiko_w4");
        String truncated = KikoWorkers.sanitizeWorkerName("super_long_worker_tag_99", 4, taken);
        assert truncated.startsWith("Kiko_") && truncated.length() <= 16;

        // 2. 工作分身工具沙盒权限隔离与主代理 dispatch_workers 分发验证
        var queriedPlayerNames = new ArrayList<String>();
        try (var workerTools = KikoTools.forWorker(memory, AI, (name, args) -> {
            if ("get_player_inventory".equals(name)) {
                String target = args.get("name").getAsString();
                queriedPlayerNames.add(target);
                return Map.of("player", target);
            }
            if ("handover_to_kiko".equals(name)) {
                return Map.of("from", "Kiko_east", "to", "Kiko", "total_moved", 64);
            }
            return Map.of("ok", true);
        }, SkillCatalog.load(null), "Kiko_east")) {
            assert workerTools.unlockedToolsets().contains(KikoTools.Toolset.LOGISTICS_ACTION);
            var activeNames = workerTools.activeDefinitions(new KikoJob<>("Kiko_east", "搬铁锭", null))
                .stream().map(d -> d.get("name").getAsString()).toList();
            assert activeNames.containsAll(List.of(
                "kiko_walk_to", "take_from_container", "batch_take_from_container", "put_into_container",
                "shulker_box_transfer", "container_shulker_transfer", "craft_items", "drop_items",
                "handover_to_kiko", "get_kiko_inventory", "read_warehouse"
            ));
            for (String forbidden : List.of("dispatch_workers", "parallel_research", "execute_command",
                    "fake_player_spawn", "warehouse_create", "forget_location",
                    "create_skill", "update_skill", "delete_skill", "inspect_skill")) {
                assert !activeNames.contains(forbidden) : "Worker exposed forbidden tool: " + forbidden;
                assert result(workerTools.call(forbidden, "{}")).has("error");
            }
            assert result(workerTools.call("get_kiko_inventory", "{}")).get("player").getAsString().equals("Kiko_east");
            assert queriedPlayerNames.equals(List.of("Kiko_east"));
            assert result(workerTools.call("handover_to_kiko", "{\"items\":[]}")).get("total_moved").getAsInt() == 64;
        }

        try (var primaryTools = new KikoTools(memory, AI, (name, args) -> Map.of("ok", true), true, SkillCatalog.load(null))) {
            primaryTools.enableWorkers(4, (name, args) -> Map.of("workers_dispatched", args.getAsJsonArray("workers").size()));
            var allDefs = primaryTools.definitions(new KikoJob<>("p", "备料", null))
                .stream().map(d -> d.get("name").getAsString()).toList();
            assert allDefs.contains("dispatch_workers") && !allDefs.contains("handover_to_kiko");
            var dispatchRes = result(primaryTools.call("dispatch_workers",
                "{\"workers\":[{\"tag\":\"east\",\"task\":\"取红石\"},{\"tag\":\"west\",\"task\":\"取石头\"}]}"));
            assert dispatchRes.get("workers_dispatched").getAsInt() == 2;
        }

        // 3. 分身物资交接与紧急撤离防吞物品保障（保护护甲槽位，失败时保留重试）
        var workerInv = new SimpleContainer(41);
        var mainInv = new SimpleContainer(41);
        workerInv.setItem(0, new ItemStack(Items.IRON_INGOT, 64));
        workerInv.setItem(40, new ItemStack(Items.REDSTONE, 32));
        var transferAll = KikoContainerOps.Ops.transferToPlayerStorage(
            workerInv, 36, 40, mainInv, 36, List.of());
        assert transferAll.error() == null && transferAll.totalMoved() == 96 && transferAll.totalRemaining() == 0;
        assert workerInv.getItem(0).isEmpty() && workerInv.getItem(40).isEmpty();
        assert mainInv.getItem(0).getCount() == 64 && mainInv.getItem(1).getCount() == 32;
        for (int armor = 36; armor < 40; armor++) assert mainInv.getItem(armor).isEmpty();

        for (int s = 0; s < 36; s++) {
            mainInv.setItem(s, new ItemStack(Items.COBBLESTONE, 64));
        }
        mainInv.setItem(0, new ItemStack(Items.IRON_INGOT, 54));
        workerInv.setItem(2, new ItemStack(Items.IRON_INGOT, 25));
        workerInv.setItem(40, new ItemStack(Items.DIAMOND, 5));
        var carried = new ItemStack(Items.GOLD_INGOT, 3);
        var droppedStacks = new ArrayList<ItemStack>();
        var evac = KikoWorkers.evacuateInventory(
            workerInv, carried, mainInv, 36, List.of(100, 64, -20), "minecraft:overworld", droppedStacks::add);
        assert evac.returnedToKiko().equals(Map.of("minecraft:iron_ingot", 10));
        assert evac.droppedOnGround().equals(Map.of(
            "minecraft:iron_ingot", 15, "minecraft:diamond", 5, "minecraft:gold_ingot", 3));
        assert evac.dropPosition().equals(List.of(100, 64, -20));
        assert mainInv.getItem(0).getCount() == 64;
        for (int armor = 36; armor <= 40; armor++) assert mainInv.getItem(armor).isEmpty();
        for (int s = 0; s < workerInv.getContainerSize(); s++) assert workerInv.getItem(s).isEmpty();
        assert carried.isEmpty() && droppedStacks.size() == 3;
        workerInv.setItem(0, new ItemStack(Items.IRON_INGOT, 4));
        var failed = KikoWorkers.evacuateInventory(workerInv, null, null, 0, List.of(), "", stack -> false);
        assert failed.droppedOnGround().isEmpty() && failed.retained().equals(Map.of("minecraft:iron_ingot", 4));
        assert workerInv.getItem(0).getCount() == 4;
        var retried = KikoWorkers.evacuateInventory(workerInv, null, null, 0, List.of(), "", droppedStacks::add);
        assert retried.droppedOnGround().equals(failed.retained()) && workerInv.getItem(0).isEmpty();
    }
}
