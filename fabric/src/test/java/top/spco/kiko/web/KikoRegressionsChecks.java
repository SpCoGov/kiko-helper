package top.spco.kiko.web;

import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;
import static top.spco.kiko.KikoChecks.testConfig;

import top.spco.kiko.ai.Anthropic;
import top.spco.kiko.ai.AnthropicEvents;
import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoStorage;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoSchematics;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实体租约队列、流式截断解析、收尾抗干扰、数据库时区聚合与 Web 异常容错回归测试。
 */
public final class KikoRegressionsChecks {
    private KikoRegressionsChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // 1. KikoEntityLease：可重入、多玩家 FIFO 排队、前位取消实时顺延与管理员 goto 排队替换/取消
        var lease = new KikoEntityLease();
        assert KikoEntityLease.requiresBodyLease("kiko_walk_to");
        assert KikoEntityLease.requiresBodyLease("drop_items");
        assert KikoEntityLease.requiresBodyLease("craft_items");
        assert !KikoEntityLease.requiresBodyLease("read_warehouse");
        assert !KikoEntityLease.requiresBodyLease("read_container");

        Object jobA = new Object();
        Object jobB = new Object();
        Object jobC = new Object();
        lease.acquire(jobA, 1000L, null);
        lease.acquire(jobA, 1000L, null);
        assert lease.isHolding(jobA);

        var posB = new AtomicInteger(-1);
        var posC = new AtomicInteger(-1);
        var order = new ConcurrentLinkedQueue<String>();
        var enteredB = new CompletableFuture<Void>();
        var enteredC = new CompletableFuture<Void>();
        var finishedC = new CompletableFuture<Void>();

        Thread tB = Thread.ofVirtual().start(() -> {
            try {
                lease.acquire(jobB, 5000L, pos -> {
                    posB.set(pos);
                    enteredB.complete(null);
                });
                order.add("B");
                lease.release(jobB);
            } catch (InterruptedException ignored) {
                order.add("B-cancelled");
            } catch (IOException unexpected) {
                throw new AssertionError(unexpected);
            }
        });
        enteredB.get(2, TimeUnit.SECONDS);
        assert posB.get() == 1;

        Thread tC = Thread.ofVirtual().start(() -> {
            try {
                lease.acquire(jobC, pos -> {
                    posC.set(pos);
                    enteredC.complete(null);
                });
                order.add("C");
                lease.release(jobC);
                finishedC.complete(null);
            } catch (Exception unexpected) {
                finishedC.completeExceptionally(unexpected);
            }
        });
        enteredC.get(2, TimeUnit.SECONDS);
        assert posC.get() == 2;

        tB.interrupt();
        tB.join(2000L);
        assert posC.get() == 1;

        var adminTok1 = new KikoEntityLease.AdminGotoToken();
        var adminTok2 = new KikoEntityLease.AdminGotoToken();
        var adminRan = new AtomicBoolean(false);
        assert lease.acquireOrEnqueueAdmin(adminTok1, () -> adminRan.set(true)) == 2;
        assert lease.acquireOrEnqueueAdmin(adminTok2, () -> adminRan.set(true)) == 2;
        assert lease.cancelQueuedAdminGoto();
        assert !lease.cancelQueuedAdminGoto();

        lease.release(jobA);
        finishedC.get(2, TimeUnit.SECONDS);
        tC.join(2000L);
        assert List.copyOf(order).equals(List.of("B-cancelled", "C"));
        assert !adminRan.get() && lease.queuedCount() == 0;

        // 2. Anthropic 任务中途插入摘要后，带签名的 thinking 块依然保持在 assistant 消息首位
        var anthropicIn = new JsonArray();
        anthropicIn.add(OpenAi.JSON.toJsonTree(Map.of("role", "user", "content", "去仓库盘点")));
        anthropicIn.add(ContextCompression.noteMessage("早期只读轮次摘要"));
        var signedAssistant = new JsonObject();
        signedAssistant.addProperty("role", "assistant");
        var blocks = new JsonArray();
        blocks.add(OpenAi.JSON.toJsonTree(Map.of("type", "thinking", "thinking", "先查仓库", "signature", "sig-123")));
        blocks.add(OpenAi.JSON.toJsonTree(Map.of("type", "tool_use", "id", "tu_1", "name", "find_warehouses", "input", Map.of("query", "", "offset", 0))));
        signedAssistant.add("anthropic_content", blocks);
        anthropicIn.add(signedAssistant);
        var reqBody = new JsonObject();
        reqBody.addProperty("model", "claude-sonnet-5-5-20261015");
        reqBody.addProperty("instructions", "system");
        reqBody.addProperty("max_output_tokens", 1024);
        reqBody.add("input", anthropicIn);
        var anthropicMsgs = Anthropic.request(reqBody, false, "").getAsJsonArray("messages");
        assert anthropicMsgs.size() == 2;
        assert anthropicMsgs.get(0).getAsJsonObject().get("role").getAsString().equals("user");
        var secondMsg = anthropicMsgs.get(1).getAsJsonObject();
        assert secondMsg.get("role").getAsString().equals("assistant");
        assert secondMsg.getAsJsonArray("content").get(0).getAsJsonObject().get("type").getAsString().equals("thinking");

        // 3. AnthropicEvents 在 max_tokens 截断产生残缺 JSON 时保留 stop_reason 与 usage 而不抛解析异常
        var sseParser = new AnthropicEvents(s -> {});
        List<String> ssePayloads = List.of(
            "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_trunc\",\"model\":\"claude-sonnet-4-6\",\"content\":[],\"usage\":{\"input_tokens\":120,\"output_tokens\":1}}}",
            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_trunc\",\"name\":\"create_skill\",\"input\":{}}}",
            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"name\\\":\\\"unfinished\"}}",
            "{\"type\":\"content_block_stop\",\"index\":0}",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":512}}",
            "{\"type\":\"message_stop\"}"
        );
        String finalSseJson = null;
        for (String payload : ssePayloads) {
            finalSseJson = sseParser.accept(json(payload));
        }
        assert finalSseJson != null;
        var parsedStream = json(finalSseJson);
        assert "max_tokens".equals(parsedStream.get("stop_reason").getAsString());
        assert parsedStream.getAsJsonObject("usage").get("output_tokens").getAsInt() == 512;
        assert parsedStream.getAsJsonArray("content").get(0).getAsJsonObject().get("invalid_input_json").getAsBoolean();
        expectIOException("max_output_tokens", () -> Anthropic.response(parsedStream));

        // 4. KikoAgent 收尾轮兼容收尾前玩家插话与第三方网关首次无视 tool_choice="none"
        var limitOneAi = testConfig(1);
        var wrapJob = new KikoJob<>("owner-wrap", "测试达到工具上限后的收尾", "src");
        try (var tools = new KikoTools(memory, limitOneAi, (n, a) -> Map.of("locations", List.of()), true)) {
            int[] callNo = {0};
            String wrapAns = KikoAgent.run("查完地点后收尾", "test", limitOneAi, tools, req -> {
                if (req.uri().getPath().endsWith("/input_tokens")) {
                    return response("{\"input_tokens\":100}");
                }
                int step = ++callNo[0];
                if (step == 1) {
                    wrapJob.steer("顺便提醒我用中文总结");
                    return response("""
                        {"status":"completed","output":[{"type":"function_call","call_id":"c1","name":"list_locations","arguments":"{}"}]}
                        """);
                }
                if (step == 2) {
                    return response("""
                        {"status":"completed","output":[{"type":"function_call","call_id":"c2","name":"list_locations","arguments":"{}"}]}
                        """);
                }
                return response("""
                    {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"已完成收尾总结。"}]}]}
                    """);
            }, new JsonArray(), wrapJob, true);
            assert wrapAns.equals("已完成收尾总结。") && callNo[0] == 3;
        }

        // 5. SkillCatalog 兼容 UTF-8 BOM 头并隔离损坏的同级技能文件
        Path skillTestDir = Files.createTempDirectory(dir, "skills-bom-");
        try {
            Path goodDir = Files.createDirectories(skillTestDir.resolve("bom_skill"));
            Files.writeString(goodDir.resolve("SKILL.md"),
                "\uFEFF---\nname: bom_skill\ndescription: 带 UTF-8 BOM 的技能\n---\n步骤内容", StandardCharsets.UTF_8);
            Path badDir = Files.createDirectories(skillTestDir.resolve("broken_skill"));
            Files.writeString(badDir.resolve("SKILL.md"),
                "---\nname: broken_skill\n---\n缺少 description 字段", StandardCharsets.UTF_8);
            var catalog = SkillCatalog.load(skillTestDir);
            assert catalog.entries.containsKey("bom_skill");
            assert !catalog.entries.containsKey("broken_skill");
        } finally {
            try (var paths = Files.walk(skillTestDir)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }

        // 6. KikoHistory：turns 自增主键不复用、跨会话模型筛选隔离与本地时区对齐分桶
        Path histDb = dir.resolve("audit-hist.sqlite3");
        try (var h = new KikoHistory(histDb)) {
            var c1 = h.active("u1", "Alice");
            long t1 = h.begin(c1.id(), "第一段提问", 1_700_000_000_000L);
            h.finish(t1, "第一段提问", "回答1", "model-alpha", "completed", 1_700_000_001_000L);
            var tel1 = new KikoTelemetry("main");
            tel1.recordModel("main", "openai", "gateway-alias", "gpt-5",
                new KikoTelemetry.Usage(1000, 500, 0, 200, 0, 0, true), 120L, "completed");
            h.recordTelemetry("u1", "Alice", c1.id(), t1, tel1);
            assert h.delete("u1", c1.id());

            var c2 = h.active("u2", "Bob");
            long t2 = h.begin(c2.id(), "第二段提问", 1_700_000_010_000L);
            assert t2 > t1 : "turns id must AUTOINCREMENT and never reuse deleted turn id";
            h.finish(t2, "第二段提问", "回答2", "model-beta", "completed", 1_700_000_011_000L);
            var orphanTel = new KikoTelemetry("main");
            orphanTel.recordModel("main", "openai", "orphan-model", "",
                new KikoTelemetry.Usage(100, 0, 0, 50, 0, 0, true), 50L, "completed");
            h.recordTelemetry("u1", "Alice", 9999L, t2, orphanTel);
            assert h.countAllChats(0, 0, "orphan-model", "", "") == 0;
            assert h.countAllChats(0, 0, "model-beta", "", "") == 1;

            var byModel = h.usageByModel(0, 0);
            assert byModel.stream().anyMatch(r -> "gateway-alias".equals(r.model()) && "gpt-5".equals(r.responseModel()));

            var tzTel = new KikoTelemetry("main");
            tzTel.recordModel("main", "openai", "tz-model", "", KikoTelemetry.Usage.EMPTY, 10L, "completed");
            h.recordTelemetry("u2", "Bob", c2.id(), t2, tzTel);
            var b1 = h.usageTimeline(0, 0, "tz-model", 86_400_000L, -480);
            assert b1.size() == 1 && b1.getFirst().requests() == 1;
            assert Math.floorMod(b1.getFirst().bucketStart() - (-480L * 60_000L), 86_400_000L) == 0L;

            long t3 = h.begin(c2.id(), "第三段提问", 1_700_000_020_000L);
            h.finish(t3, "第三段提问", "回答3", "model-beta", "completed", 1_700_000_021_000L);
            long t4 = h.begin(c2.id(), "第四段提问", 1_700_000_030_000L);
            h.finish(t4, "第四段提问", "回答4", "model-beta", "completed", 1_700_000_031_000L);
            var winLatest = h.listChatTurnsWindow(c2.id(), 0L, 2);
            assert winLatest.size() == 2 && winLatest.getFirst().id() == t3 && winLatest.getLast().id() == t4;
            assert h.countChatTurnsBefore(c2.id(), t3) == 1;
            var winOlder = h.listChatTurnsWindow(c2.id(), t3, 2);
            assert winOlder.size() == 1 && winOlder.getFirst().id() == t2;
            assert h.countChatTurnsBefore(c2.id(), t2) == 0;
        } finally {
            Files.deleteIfExists(histDb);
        }

        // 7. 投影缺料差量统计：已放下半砖缺含水补算水桶，已放单层半砖缺双层补算 1 块半砖
        var dryBottomSlab = Blocks.OAK_SLAB.defaultBlockState()
            .setValue(BlockStateProperties.SLAB_TYPE, SlabType.BOTTOM)
            .setValue(BlockStateProperties.WATERLOGGED, false);
        var wetBottomSlab = dryBottomSlab.setValue(BlockStateProperties.WATERLOGGED, true);
        var doubleSlab = dryBottomSlab.setValue(BlockStateProperties.SLAB_TYPE, SlabType.DOUBLE);
        var wetMats = new TreeMap<String, Integer>();
        KikoSchematics.countMissing(BlockPos.ZERO, wetBottomSlab, dryBottomSlab, new HashSet<>(), wetMats);
        assert wetMats.equals(Map.of("minecraft:water_bucket", 1));
        var dblMats = new TreeMap<String, Integer>();
        KikoSchematics.countMissing(BlockPos.ZERO, doubleSlab, dryBottomSlab, new HashSet<>(), dblMats);
        assert dblMats.equals(Map.of("minecraft:oak_slab", 1));

        // 8. KikoWebAuth：LRU 会话淘汰保活、多 Cookie 同名优先解析与 IPv6 /64 前缀聚合
        var auth = new KikoWebAuth();
        String secret = "admin-secret-12345678";
        var s0 = auth.login("127.0.0.1", secret, secret, 1000L);
        assert s0.ok();
        for (int i = 0; i < 31; i++) {
            assert auth.login("127.0.0.1", secret, secret, 1001L + i).ok();
        }
        assert auth.validSession(s0.sessionId(), 2000L);
        assert auth.login("127.0.0.1", secret, secret, 2001L).ok();
        assert auth.validSession(s0.sessionId(), 2002L);
        assert s0.sessionId().equals(auth.resolveValidSession(
            List.of("kiko_admin_session=stale_cookie; kiko_admin_session=" + s0.sessionId()), 2003L));
        assert KikoWebAuth.normalizeClientKey("2001:db8:abcd:1234:1111:2222:3333:4444")
            .equals(KikoWebAuth.normalizeClientKey("2001:db8:abcd:1234:aaaa:bbbb:cccc:dddd"));

        // 9. KikoWebServer：内部异常完整输出 HTTP 500 JSON 响应且畸形百分号查询不崩溃
        var crashBackend = new KikoWebServer.Backend() {
            @Override public String adminToken() { return secret; }
            @Override public Path configFile() { return null; }
            @Override public KikoStorage.Paths storagePaths() {
                return new KikoStorage.Paths(dir, null, null, null, null, null, null);
            }
            @Override public KikoWebServer.LiveSnapshot liveSnapshot() {
                throw new IllegalStateException("simulated crash");
            }
            @Override public boolean cancelJob(String owner) { return false; }
            @Override public Map<String, String> knownPlayerNames() { return Map.of(); }
        };
        try (var web = new KikoWebServer("127.0.0.1", 0, crashBackend);
             var http = HttpClient.newHttpClient()) {
            String root = "http://127.0.0.1:" + web.address().getPort();
            String code = web.issueOneTimeCode();
            var loginResp = http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/login"))
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + code + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            String rawSetCookie = loginResp.headers().firstValue("Set-Cookie").orElseThrow();
            String cookie = rawSetCookie.substring(0, rawSetCookie.indexOf(';'));

            var err500 = http.send(HttpRequest.newBuilder(URI.create(root + "/api/dashboard"))
                .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
            assert err500.statusCode() == 500 && json(err500.body()).get("error").getAsString().contains("内部错误");

            var favicon = http.send(HttpRequest.newBuilder(URI.create(root + "/favicon.ico"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assert favicon.statusCode() == 204;

            try (var sock = new Socket("127.0.0.1", web.address().getPort())) {
                sock.setSoTimeout(3000);
                String rawReq = "GET /api/chats?q=100% HTTP/1.1\r\nHost: 127.0.0.1\r\nCookie: " + cookie + "\r\nConnection: close\r\n\r\n";
                sock.getOutputStream().write(rawReq.getBytes(StandardCharsets.US_ASCII));
                String rawResp = new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assert rawResp.startsWith("HTTP/1.1 200") || rawResp.startsWith("HTTP/1.1 400");
            }
            var aliveAfter = http.send(HttpRequest.newBuilder(URI.create(root + "/api/chats?q=ok"))
                .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
            assert aliveAfter.statusCode() == 200 && json(aliveAfter.body()).get("total").getAsInt() == 0;
        }
    }
}
