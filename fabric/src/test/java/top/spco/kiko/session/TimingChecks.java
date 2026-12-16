package top.spco.kiko.session;

import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import com.google.gson.JsonObject;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 阶段耗时诊断计时器（{@link KikoTelemetry.Timing}）采集、落库及世界动作中断状态流转测试。
 */
public final class TimingChecks {
    private TimingChecks() {}

    private static void logLevels() {
        var logger = (Logger) LogManager.getLogger(KikoTelemetry.class);
        var oldLevel = logger.getLevel();
        boolean additive = logger.isAdditive();
        var events = new ArrayList<Level>();
        var capture = new AbstractAppender("kiko-timing-test", null, null, false, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) {
                if (event.getMessage().getFormattedMessage().startsWith("麦泽计时 ")) events.add(event.getLevel());
            }
        };
        capture.start();
        logger.addAppender(capture);
        try {
            logger.setAdditive(false);
            var calls = new KikoTelemetry("main");
            logger.setLevel(Level.INFO);
            calls.beginStep("读取对话上下文", "测试").close();
            assert events.isEmpty() : "INFO 不应记录逐步计时 " + events;
            logger.setLevel(Level.DEBUG);
            calls.beginStep("模型请求", "测试").close();
            assert events.equals(List.of(Level.DEBUG, Level.DEBUG)) : events;
            assert calls.takeBatch().timings().size() == 2 : "调整日志级别不能影响 Web 计时";
        } finally {
            logger.setLevel(oldLevel);
            logger.setAdditive(additive);
            logger.removeAppender(capture);
            capture.stop();
        }
        System.out.println("PASS · 阶段计时仅 DEBUG 输出，INFO 与 DEBUG 均保留面板数据");
    }

    public static void check(Path root, KikoAiConfig config) throws Exception {
        logLevels();
        // 1. 活动中的计时阶段不会被 takeBatch 提前冲刷，中断关闭时自动记为 cancelled
        var telemetry = new KikoTelemetry("main");
        var pending = telemetry.beginStep("等待模型", "测试");
        assert telemetry.timingsSnapshot().getFirst().status().equals("running");
        assert telemetry.takeBatch().timings().isEmpty();
        assert telemetry.timingsSnapshot().size() == 1 : "Flushing completed work must retain active timers";
        var child = telemetry.withSource("subagent").beginStep("计数", "测试");
        child.close();
        pending.failed(new InterruptedException());
        pending.close();
        assert telemetry.timingsSnapshot().size() == 2;
        assert telemetry.timingsSnapshot().getFirst().source().equals("subagent");
        assert telemetry.timingsSnapshot().getLast().status().equals("cancelled");
        var batch = telemetry.takeBatch();
        assert telemetry.timingsSnapshot().isEmpty();
        telemetry.restore(batch);
        assert OpenAi.JSON.fromJson("{\"models\":[],\"tools\":[]}", KikoTelemetry.Batch.class).timings().isEmpty();

        // 2. 耗时记录落库与按会话/轮次窗口查询校验
        Path file = root.resolve("timings.sqlite3");
        try (var history = new KikoHistory(file)) {
            long chat = history.active("owner", "Player").id();
            long turn = history.begin(chat, "fixture");
            history.recordTelemetry("owner", "Player", chat, turn, telemetry);
            var saved = history.listTimings(chat, turn, turn, false);
            assert saved.size() == 2 && saved.getLast().timing().status().equals("cancelled");
            assert saved.getFirst().timing().finishedAt() >= saved.getFirst().timing().startedAt();
            assert saved.getFirst().timing().durationMs() >= 0;
            assert history.maxChatTimingId(chat) > 0;
            assert history.listTimings(chat, turn + 1, turn + 1, false).isEmpty();
            assert history.listTimings(chat + 1, 0, Long.MAX_VALUE, true).isEmpty();
            assert history.listChatModelCalls(chat).isEmpty() && history.listChatToolCalls(chat).isEmpty();
        } finally {
            Files.deleteIfExists(file);
        }

        // 3. 输入 Token 计数只记录阶段耗时而不计入计费模型请求；HTTP 异常记录失败状态与状态码
        var calls = new KikoTelemetry("main");
        var compression = new ContextCompression("test", config, request -> {
            var live = calls.timingsSnapshot().getLast();
            assert live.status().equals("running") && live.finishedAt() == 0;
            return new OpenAi.Response(200, request.uri().getPath().endsWith("input_tokens")
                ? "{\"input_tokens\":12}" : "{\"status\":\"completed\",\"output\":[]}");
        }, calls, "main");
        var body = new JsonObject();
        body.addProperty("model", "test");
        assert compression.tokens(body).value() == 12;
        compression.post("responses", body, "fixture");
        assert calls.timingsSnapshot().size() == 2;
        assert calls.timingsSnapshot().getFirst().name().equals("输入 Token 计数");
        assert calls.modelCallsSnapshot().size() == 1 : "Token counting must not become a billable model request";
        var failed = new ContextCompression("test", config, request -> { throw new OpenAi.HttpStatusException("fixture", 503); }, calls, "main");
        try { failed.post("responses", body, "fixture"); throw new AssertionError("Expected failure"); }
        catch (OpenAi.HttpStatusException expected) {}
        assert calls.timingsSnapshot().getLast().status().equals("failed");
        assert calls.timingsSnapshot().getLast().detail().contains("HTTP 503");

        // 4. 等待世界动作异步 Future 期间实时暴露 running 阶段，取消后转为 cancelled
        var job = new KikoJob<>("test", "fixture", null);
        var action = new CompletableFuture<Object>();
        var done = new CompletableFuture<Object>();
        Thread.ofVirtual().start(() -> {
            try { done.complete(job.awaitWorldTool("interact_blocks", CompletableFuture.completedFuture(action), calls)); }
            catch (Exception failure) { done.completeExceptionally(failure); }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (calls.timingsSnapshot().stream().noneMatch(s -> s.status().equals("running")) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        try {
            assert calls.timingsSnapshot().stream().anyMatch(s -> s.name().equals("等待世界动作完成") && s.status().equals("running"));
        } finally {
            action.cancel(false);
        }
        assert done.get(3, TimeUnit.SECONDS).equals(Map.of("status", "interrupted"));
        assert calls.timingsSnapshot().getLast().status().equals("cancelled");
        assert calls.timingsSnapshot().stream().noneMatch(s -> s.status().equals("running"));
    }
}
