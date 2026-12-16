package top.spco.kiko;

import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoAgentChecks;
import top.spco.kiko.ai.KikoAnthropicChecks;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.KikoProvidersChecks;
import top.spco.kiko.ai.KikoStreamAndSummaryChecks;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.ai.WorkerDropsChecks;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoConfigChecks;
import top.spco.kiko.session.HistoryWriteChecks;
import top.spco.kiko.session.KikoAuraControlChecks;
import top.spco.kiko.session.KikoSessionChecks;
import top.spco.kiko.session.TimingChecks;
import top.spco.kiko.tool.McwWikiChecks;
import top.spco.kiko.web.KikoRegressionsChecks;
import top.spco.kiko.web.KikoWebAdminChecks;
import top.spco.kiko.world.KikoAuraChecks;
import top.spco.kiko.world.KikoBlockDataChecks;
import top.spco.kiko.world.KikoConsumeChecks;
import top.spco.kiko.world.KikoElytraChecks;
import top.spco.kiko.session.KikoWorldEventChecks;
import top.spco.kiko.world.KikoDropAndInteractChecks;
import top.spco.kiko.world.KikoEntitiesChecks;
import top.spco.kiko.world.KikoLogisticsChecks;
import top.spco.kiko.world.KikoNavigatorChecks;
import top.spco.kiko.world.KikoRecipesChecks;
import top.spco.kiko.world.KikoSeedSearchChecks;
import top.spco.kiko.world.KikoSpecialSlotsChecks;
import top.spco.kiko.world.KikoVillagersChecks;
import top.spco.kiko.world.KikoWarehousesChecks;
import top.spco.kiko.world.KikoWorldScanChecks;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/**
 * 麦泽自动化校验总控入口与跨测试包共享夹具辅助工具。
 */
public final class KikoChecks {
    public static final String PLACEMENTS = """
        {"placements":[{"id":"placement-1","display_name":"刷铁机","file_name":"iron.litematic",
        "owner":{"name":"Alex","uuid":"b8361a16-f4ca-4faf-85ae-8164f6917eab","extra":"private"},
        "origin":{"dimension":"minecraft:overworld","position":[32,66,-12]}},null,
        {"id":"old-placement","display_name":null,"file_name":"old.litematic",
        "origin":{"dimension":"minecraft:the_end","position":[0,80,0]}}]}
        """;
    public static final Instant NOW = Instant.parse("2026-11-20T08:30:00Z");
    public static final KikoAiConfig AI = testConfig();

    private KikoChecks() {}

    public static KikoAiConfig testConfig(String... subagentModels) {
        return testConfig(KikoAgent.MAX_TOOL_CALLS, subagentModels);
    }

    public static KikoAiConfig testConfig(int maxToolCalls, String... subagentModels) {
        return new KikoAiConfig("openai", OpenAi.DEFAULT_BASE_URL, "project-key", "test", "", 4096, maxToolCalls,
            List.of("test"), List.of(subagentModels), 1000, 5, 10, Map.of(), null, "", "", false, false);
    }

    public record Suite(String name, Check check) {}

    static List<Suite> suites(Path dir) {
        Path memory = dir.resolve("memory.sqlite3");
        Path quota = dir.resolve("quota.json");
        var suites = new ArrayList<Suite>();
        suites.add(new Suite("McwWikiChecks", () -> McwWikiChecks.check(dir, memory)));
        suites.add(new Suite("KikoConfigChecks", () -> KikoConfigChecks.check(dir, memory, quota)));
        suites.add(new Suite("KikoProvidersChecks", () -> KikoProvidersChecks.check(dir, memory)));
        suites.add(new Suite("KikoAnthropicChecks", () -> KikoAnthropicChecks.check(dir, memory)));
        suites.add(new Suite("KikoMessagingChecks", () -> KikoMessagingChecks.check(dir, memory)));
        suites.add(new Suite("KikoBridgeChecks", () -> KikoBridgeChecks.check(dir, memory)));
        suites.add(new Suite("KikoSessionChecks", () -> KikoSessionChecks.check(dir, memory)));
        suites.add(new Suite("TimingChecks", () -> TimingChecks.check(dir, AI)));
        suites.add(new Suite("HistoryWriteChecks", () -> HistoryWriteChecks.check(dir)));
        suites.add(new Suite("KikoStreamAndSummaryChecks", () -> KikoStreamAndSummaryChecks.check(memory)));
        suites.add(new Suite("KikoWorldScanChecks", () -> KikoWorldScanChecks.check(memory)));
        suites.add(new Suite("KikoNavigatorChecks", () -> KikoNavigatorChecks.check(memory)));
        suites.add(new Suite("KikoWarehousesChecks", () -> KikoWarehousesChecks.check(dir)));
        suites.add(new Suite("KikoLogisticsChecks", () -> KikoLogisticsChecks.check()));
        suites.add(new Suite("KikoSpecialSlotsChecks", () -> KikoSpecialSlotsChecks.check(memory)));
        suites.add(new Suite("KikoAuraChecks", () -> KikoAuraChecks.check()));
        suites.add(new Suite("KikoAuraControlChecks", () -> KikoAuraControlChecks.check(memory)));
        suites.add(new Suite("AgentStoreChecks", () -> top.spco.kiko.session.AgentStoreChecks.check(dir)));
        suites.addAll(top.spco.kiko.session.AgentRegressionChecks.suites(dir));
        suites.addAll(top.spco.kiko.session.AgentStateChecks.suites(dir));
        suites.add(new Suite("KikoConsumeChecks", () -> KikoConsumeChecks.check(memory)));
        suites.add(new Suite("KikoElytraChecks", () -> KikoElytraChecks.check(memory)));
        suites.add(new Suite("KikoWorldEventChecks", () -> KikoWorldEventChecks.check(memory)));
        suites.add(new Suite("KikoDropAndInteractChecks", () -> KikoDropAndInteractChecks.check(memory, AI)));
        suites.add(new Suite("KikoEntitiesChecks", () -> KikoEntitiesChecks.check(memory, AI)));
        suites.add(new Suite("KikoBlockDataChecks", () -> KikoBlockDataChecks.check(memory, AI)));
        suites.add(new Suite("KikoRecipesChecks", () -> KikoRecipesChecks.check(memory, AI)));
        suites.add(new Suite("WorkerDropsChecks", () -> WorkerDropsChecks.check(dir)));
        suites.add(new Suite("KikoAgentChecks", () -> KikoAgentChecks.check(dir, memory)));
        suites.add(new Suite("KikoVillagersChecks", () -> KikoVillagersChecks.check(memory, AI)));
        suites.add(new Suite("KikoSeedSearchChecks", () -> KikoSeedSearchChecks.check(memory, AI)));
        suites.add(new Suite("KikoWebAdminChecks", () -> KikoWebAdminChecks.check(dir)));
        suites.add(new Suite("KikoRegressionsChecks", () -> KikoRegressionsChecks.check(dir, memory)));
        return suites;
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        try (var workspace = new TestWorkspace("java-checks")) {
            for (var suite : suites(workspace.root())) {
                suite.check().run();
                System.out.println("PASS · " + suite.name());
            }
        } finally {
            // Minecraft 的非守护 IO 线程默认还会存活一分钟。这里只结束测试 JVM 自己的线程池。
            net.minecraft.util.Util.shutdownExecutors();
        }
        System.out.println("Kiko Java checks passed: TOML migration, profiles, conversations, sidebar, steering, Skills, research, world queries, usage and admin web panel.");
    }

    /**
     * 可抛出受检异常的断言执行闭包。
     */
    @FunctionalInterface
    public interface Check {
        void run() throws Exception;
    }

    /**
     * 断言代码块抛出包含指定提示词且未泄露敏感占位数据的 {@link IOException}。
     */
    public static void expectIOException(String text, Check check) throws Exception {
        try {
            check.run();
            throw new AssertionError("Expected IOException: " + text);
        } catch (IOException expected) {
            assert expected.getMessage().contains(text) && !expected.getMessage().contains("private-data")
                : "Unexpected IOException message: " + expected.getMessage();
        }
    }

    /**
     * 构造模拟计数接口与模型对话接口联动的测试传输器。
     */
    public static OpenAi.Transport withCounts(OpenAi.Transport model) {
        return req -> {
            if (!req.uri().getPath().endsWith("/input_tokens")) return model.send(req);
            var count = json(body(req));
            assert count.has("model") && count.has("instructions") && !count.has("store");
            String input = count.get("input").toString();
            boolean full = input.contains("超".repeat(100)) || input.contains("read-two") && input.contains("read-one");
            int threshold = AI.compactThresholdTokens();
            return response("{\"input_tokens\":" + (full ? threshold : 100) + "}");
        };
    }

    public static OpenAi.Response page(String rows, String cursor) {
        return response("{\"data\":[{\"results\":[" + rows + "]}],\"has_more\":" + (cursor != null)
            + ",\"next_page\":" + OpenAi.JSON.toJson(cursor) + "}");
    }

    public static OpenAi.Response response(String body) {
        return new OpenAi.Response(200, body);
    }

    public static OpenAi.Response answer(String text) {
        return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
            Map.of("type", "message", "content", List.of(Map.of("type", "output_text", "text", text)))))));
    }

    public static OpenAi.Response control(String action, String argument, long number) {
        return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(Map.of(
            "type", "function_call", "call_id", "session", "name", KikoIntent.TOOL,
            "arguments", OpenAi.JSON.toJson(Map.of("action", action, "argument", argument, "number", number)))))));
    }

    public static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    public static JsonObject result(Object toolResult) {
        return OpenAi.JSON.toJsonTree(toolResult).getAsJsonObject();
    }

    /**
     * 读取 {@link HttpRequest} 请求体字符串用于断言校验。
     */
    public static String body(HttpRequest request) {
        var bytes = new ByteArrayOutputStream();
        var body = new CompletableFuture<String>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer buffer) {
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }

            @Override
            public void onError(Throwable error) {
                body.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                body.complete(bytes.toString(StandardCharsets.UTF_8));
            }
        });
        return body.join();
    }
}
