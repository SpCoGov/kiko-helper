package top.spco.kiko.web;

import static top.spco.kiko.KikoChecks.json;

import top.spco.kiko.ai.KikoAgentChecks;
import top.spco.kiko.config.KikoStorage;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoSettings;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.tool.KikoTools;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Web 管理面板鉴权防爆破、多供应商状态展示、对话审计、工具延迟加载与技能管理测试。
 */
public final class KikoWebAdminChecks {
    private KikoWebAdminChecks() {}

    public static void check(Path dir) throws Exception {
        Path webDir = Files.createTempDirectory(dir, "web-panel-");
        Path chatsDb = webDir.resolve("kiko-chats.sqlite3");
        Path memDb = webDir.resolve("kiko-memory.sqlite3");
        Path cfgDir = Files.createDirectories(webDir.resolve("config/kiko"));
        Path skillsDir = Files.createDirectories(cfgDir.resolve("skills/custom_test"));
        Path aiFile = cfgDir.resolve("ai.toml");
        Path quotaFile = webDir.resolve("quota-snap.json");
        Path syncDir = Files.createDirectories(webDir.resolve("syncmatica"));
        Path logsDir = Files.createDirectories(webDir.resolve("logs"));
        Path userCacheFile = webDir.resolve("usercache.json");

        Files.writeString(skillsDir.resolve("SKILL.md"), "---\nname: custom_test\ndescription: 测试技能\n---\n步骤正文");
        Files.writeString(syncDir.resolve("farm.litematic"), "schematic-bytes");
        Files.writeString(logsDir.resolve("latest.log"), "server-log-line\n");
        Files.writeString(userCacheFile, "[{\"name\":\"LegacySteve\",\"uuid\":\"uuid-legacy\"}]");
        Files.writeString(quotaFile, """
            {"startTime":"2026-11-01T00:00:00Z","endTime":"2026-11-23T00:00:00Z",
             "completions":{"requests":12,"inputTokens":8000,"outputTokens":2000},
             "costs":{"usd":"0.450000"},
             "projectSpendLimit":{"status":"enforcing","monthlyLimitUsd":"20.00","remainingByReportedCostsUsd":"19.550000"}}
            """);
        String quotaPathText = quotaFile.toAbsolutePath().toString().replace("\\", "/");
        Files.writeString(aiFile, """
            provider = "openai"
            api_key = "super-secret-api-key"
            default_model = "gpt-6-luna"
            models = ["gpt-6-luna", "gpt-6.2-sol"]
            quota_snapshot = "%s"
            """.formatted(quotaPathText));

        try (var tools = new KikoTools(memDb, null, null, true)) {
            tools.call("remember_location", "{\"name\":\"东仓\",\"kind\":\"chest\",\"dimension\":\"minecraft:overworld\",\"x\":10,\"y\":64,\"z\":20}");
        }

        long tEarly = 1_700_000_000_000L;
        long tLate = 1_700_500_000_000L;
        long aliceChatId;
        try (var history = new KikoHistory(chatsDb)) {
            // 缺少 owner_name 的早期对话由 usercache.json 自动补全玩家名
            history.select("uuid-legacy", "", 0);
            long legacyChat = history.findActive("uuid-legacy").id();
            long legacyTurn = history.begin(legacyChat, "早期问题", tEarly);
            history.finish(legacyTurn, "早期问题", "早期回答", "gpt-6-luna", "completed", tEarly + 500);
            var t1 = new KikoTelemetry("main");
            t1.recordModel("main", "openai", "gpt-6-luna", null,
                new KikoTelemetry.Usage(1000, 500, 0, 200, 0, 0, true), 320, "completed");
            t1.recordTool("gpt-6-luna", "read_chest", "ok", 18);
            history.recordTelemetry("uuid-legacy", "", legacyChat, legacyTurn, t1);

            // Alice 近期对话（含上下文摘要、技能读取与工具入参/出参记录）
            aliceChatId = history.playerChat("uuid-alice", "Alice", true, 10, 100).id();
            long aliceTurn = history.begin(aliceChatId, "查漏斗配方", tLate);
            history.finish(aliceTurn, "查漏斗配方", "5个铁锭加1个箱子", "claude-haiku-5-5", "completed", tLate + 900);
            history.saveNote(aliceChatId, new KikoHistory.Note(aliceTurn, "Alice 询问了漏斗合成配方。"), tLate + 950);
            var t2 = new KikoTelemetry("main");
            try (var step = t2.beginStep("输入 Token 计数", "API fixture")) { }
            t2.recordModel("main", "anthropic", "claude-haiku-5-5", null,
                new KikoTelemetry.Usage(2000, 1000, 100, 400, 0, 1, true), 450, "completed");
            t2.recordTool("claude-haiku-5-5", "load_skill", "ok", 6,
                "{\"name\":\"custom_test\"}", "{\"instructions\":\"步骤正文\"}");
            t2.recordTool("claude-haiku-5-5", "mcw_wiki_read", "ok", 45,
                "{\"title\":\"漏斗\"}", "{\"title\":\"漏斗\",\"extract\":\"5个铁锭与1个箱子\"}");
            t2.recordTool("claude-haiku-5-5", "read_chest", "error", 12,
                "{\"name\":\"西仓\"}", "{\"error\":\"没找到这个已登记的箱子。\"}");
            history.recordTelemetry("uuid-alice", "Alice", aliceChatId, aliceTurn, t2);
        }

        var cancelledOwners = new ArrayList<String>();
        var userCacheReader = new KikoWebServer.UserCacheReader();
        String staticSecret = "admin-panel-secret-key-9999";
        var liveTimings = new KikoTelemetry("main");
        long[] liveTimingTurn = {0};
        var agent = new top.spco.kiko.session.AgentStore(dir.resolve("agent-web.sqlite3"), () -> 100);
        var backend = new KikoWebServer.Backend() {
            @Override public top.spco.kiko.session.AgentStore agentStore() { return agent; }
            private volatile KikoSettings settings = new KikoSettings(true, null,
                new KikoSettings.Web(true, "127.0.0.1", 9910, staticSecret));
            @Override public KikoSettings serviceSettings() { return settings; }
            @Override public String saveServiceSettings(KikoSettings expected, KikoSettings next) {
                if (!settings.equals(expected)) return "配置冲突";
                settings = next;
                return null;
            }
            @Override public String adminToken() { return staticSecret; }
            @Override public Path configFile() { return aiFile; }
            @Override public KikoStorage.Paths storagePaths() {
                return new KikoStorage.Paths(webDir, chatsDb, memDb, cfgDir, quotaFile, syncDir, logsDir);
            }
            @Override public KikoWebServer.LiveSnapshot liveSnapshot() {
                if (liveTimingTurn[0] > 0) return new KikoWebServer.LiveSnapshot("在线", true, 3, 1,
                    List.of(new KikoWebServer.LiveJob("uuid-alice", "Alice", true, "QUESTION", aliceChatId, liveTimingTurn[0],
                        "fixture", "test", "等待模型", "等待模型", 1, 2L, List.of(), 0)), Set.of("uuid-alice"));
                var activeJobs = cancelledOwners.contains("uuid-running") ? List.<KikoWebServer.LiveJob>of()
                    : List.of(new KikoWebServer.LiveJob("uuid-running", "Runner", true, "QUESTION",
                        99L, 199L, "盘点全服铁锭", "gpt-6.2-sol", "正在核对库存", "正在核对库存 · 待办 1 项",
                        2, 14L, List.of("再查木头"), 0));
                return new KikoWebServer.LiveSnapshot("在线", true, 3, 1, activeJobs, Set.of("uuid-alice", "uuid-running"));
            }
            @Override public boolean cancelJob(String owner) {
                if ("uuid-running".equals(owner) && !cancelledOwners.contains(owner)) {
                    cancelledOwners.add(owner);
                    return true;
                }
                return false;
            }
            @Override public Map<String, String> knownPlayerNames() {
                return userCacheReader.read(userCacheFile);
            }
            @Override public KikoTelemetry liveChatTelemetry(long chatId) {
                return chatId == aliceChatId ? liveTimings : null;
            }
        };

        try (agent; var http = HttpClient.newHttpClient();
             var web = new KikoWebServer("127.0.0.1", 0, backend)) {
            String root = "http://127.0.0.1:" + web.address().getPort();

            // 1. 静态前端资源与安全响应头校验
            var htmlRes = http.send(HttpRequest.newBuilder(URI.create(root + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assert htmlRes.statusCode() == 200 && htmlRes.body().contains("麦泽 Kiko 管理面板");
            assert "DENY".equals(htmlRes.headers().firstValue("X-Frame-Options").orElse(""));
            assert htmlRes.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'");
            assert htmlRes.body().contains("系统配置") && htmlRes.body().contains("世界事件");
            for (String asset : List.of("/base.css", "/app.css", "/config.css", "/core.js", "/tools.js", "/chats.js",
                    "/panels.js", "/config.js", "/events.css", "/events.js", "/flow.js", "/agent.js", "/agent.css", "/app.js")) {
                assert http.send(HttpRequest.newBuilder(URI.create(root + asset)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode() == 200 : asset;
            }
            var avatarResp = http.send(HttpRequest.newBuilder(URI.create(root + "/kiko-avatar.png")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
            assert avatarResp.statusCode() == 200
                && "image/png".equals(avatarResp.headers().firstValue("Content-Type").orElse(""))
                && avatarResp.body().length > 100
                && (avatarResp.body()[0] & 0xFF) == 0x89 && avatarResp.body()[1] == 'P';

            // 2. 未登录拦截、CSRF 头检查与一次性登录码单次消费校验
            var unauth = http.send(HttpRequest.newBuilder(URI.create(root + "/api/dashboard")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assert unauth.statusCode() == 401;

            var noCsrf = http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + staticSecret + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert noCsrf.statusCode() == 403;

            String oneTime = web.issueOneTimeCode();
            var codeLogin = http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/login"))
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + oneTime + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert codeLogin.statusCode() == 200;
            String setCookie = codeLogin.headers().firstValue("Set-Cookie").orElseThrow();
            assert setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict");
            String cookiePair = setCookie.split(";", 2)[0];
            var agentUri=URI.create(root+"/api/agent");
            var body=HttpRequest.BodyPublishers.ofString("""
                {"action":"create","title":"测试","goal":"任务","acceptance":"现场核对"}
                """);
            var agentUnauth=http.send(HttpRequest.newBuilder(agentUri).header("X-Kiko-Admin","1")
                .header("Content-Type","application/json").POST(body).build(),HttpResponse.BodyHandlers.ofString());
            assert agentUnauth.statusCode()==401;
            var board=HttpRequest.newBuilder(agentUri).header("X-Kiko-Admin","1").header("Cookie",cookiePair)
                .header("Content-Type","application/json");
            var created=http.send(board.POST(body).build(),HttpResponse.BodyHandlers.ofString());
            assert created.statusCode()==200 && json(created.body()).get("version").getAsInt()==1;
            var pause=board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"pause","id":1,"version":1}
                """)).build();
            assert http.send(pause,HttpResponse.BodyHandlers.ofString()).statusCode()==200;
            assert http.send(pause,HttpResponse.BodyHandlers.ofString()).statusCode()==409;
            var timer=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"create","title":"定时检查","goal":"复查库存","acceptance":"盘点","schedule":"daily","start_at":"20:00"}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert timer.statusCode()==200 && json(timer.body()).get("wake").getAsLong()>System.currentTimeMillis()-1000;
            var timers=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"tasks","owner":"*","view":"timers"}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert timers.statusCode()==200 && json(timers.body()).get("total").getAsInt()==1 && json(timers.body()).has("zone");
            var changed=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"reschedule","id":2,"version":1,"seconds":300}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert changed.statusCode()==200 && json(changed.body()).get("schedule").getAsString().equals("daily");
            assert json(changed.body()).get("wake_tick").getAsLong()==6100 && json(changed.body()).get("wake").getAsLong()==0;
            assert json(timers.body()).get("game_tick").getAsLong()==100;
            var policy=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"criteria","id":1,"version":2,"retry_limit":3,"retry_seconds":5,
                 "checks":[{"type":"container","x":1,"y":64,"z":2,"item":"glass","value":640}]}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert policy.statusCode()==200 && json(policy.body()).get("retry_limit").getAsInt()==3;
            var condition=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"condition","id":1,"version":3,"conditions":[{"type":"player_online","target":"Steve"}],
                 "timeout_seconds":60,"wait_mode":"any"}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert condition.statusCode()==200 && json(condition.body()).get("deadline_tick").getAsLong()==1300;
            var plan=board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"plan","id":1,"version":4,"nodes":[
                  {"key":"stock","title":"查库存","goal":"查玻璃","acceptance":"给出读数"},
                  {"key":"move","title":"补齐","goal":"补玻璃","acceptance":"实测满箱","depends_on":["stock"]}]}
                """)).build();
            var planned=http.send(plan,HttpResponse.BodyHandlers.ofString());
            assert planned.statusCode()==200 && json(planned.body()).get("suspended_state").getAsString().equals("waiting_condition");
            assert json(planned.body()).getAsJsonArray("children").get(1).getAsJsonObject().get("state").getAsString().equals("blocked");
            assert http.send(plan,HttpResponse.BodyHandlers.ofString()).statusCode()==409;
            var resumed=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"resume","id":1,"version":5}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert resumed.statusCode()==200 && json(resumed.body()).get("state").getAsString().equals("waiting_condition");
            var savedMemory=http.send(board.POST(HttpRequest.BodyPublishers.ofString("""
                {"action":"remember","scope":"self","topic":"测试","content":"先核对"}
                """)).build(),HttpResponse.BodyHandlers.ofString());
            assert savedMemory.statusCode()==200 && json(savedMemory.body()).get("content").getAsString().equals("先核对");

            var reuseCode = http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/login"))
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + oneTime + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert reuseCode.statusCode() == 401;

            // 3. 仪表盘全量数据、密钥脱敏与模型筛选校验
            var dashRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/dashboard"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString());
            assert dashRes.statusCode() == 200;
            assert !dashRes.body().contains("super-secret-api-key") && !dashRes.body().contains(staticSecret);
            var dash = json(dashRes.body());
            var serviceObj = dash.getAsJsonObject("service");
            assert serviceObj.get("status").getAsString().equals("在线");
            assert serviceObj.get("activeProfile").getAsString().isEmpty();
            assert serviceObj.getAsJsonArray("profiles").isEmpty();
            assert dash.getAsJsonArray("liveJobs").size() == 1;
            assert dash.getAsJsonObject("usage").get("requests").getAsInt() == 2;
            assert Double.parseDouble(dash.getAsJsonObject("usage").get("cacheSavedUsd").getAsString()) > 0;
            assert dash.getAsJsonArray("tools").size() == 3;
            assert dash.getAsJsonArray("recentToolCalls").size() == 4;
            assert dash.getAsJsonArray("byOwner").toString().contains("LegacySteve");

            var claudeDash = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/dashboard?model=claude-haiku-5-5"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert claudeDash.getAsJsonObject("usage").get("requests").getAsInt() == 1;
            assert claudeDash.getAsJsonObject("usage").get("inputTokens").getAsInt() == 2000;

            // 4. 对话列表检索、详情窗口、版本号短路刷新与工具 I/O 按需拉取
            var legacyChats = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats?owner=LegacySteve"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert legacyChats.get("total").getAsInt() == 1;

            var skillFilteredChats = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats?q=custom_test"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert skillFilteredChats.get("total").getAsInt() == 1;

            var detail = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats/detail?id=" + aliceChatId))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert detail.getAsJsonObject("note").get("text").getAsString().contains("漏斗合成配方");
            var sysPrompt = detail.getAsJsonObject("systemPrompt");
            assert sysPrompt.get("text").getAsString().contains("你叫麦泽");
            assert sysPrompt.get("enabledSkills").getAsString().contains("custom_test");
            assert sysPrompt.get("builtinSkillsCount").getAsInt() == 2;
            assert sysPrompt.get("customSkillsCount").getAsInt() == 1;
            var ctxWin = detail.getAsJsonObject("contextWindow");
            assert ctxWin.get("lastInputTokens").getAsLong() == 2000;
            assert ctxWin.get("lastCachedTokens").getAsLong() == 1000;
            assert ctxWin.get("lastOutputTokens").getAsLong() == 400;
            assert ctxWin.get("totalTurns").getAsInt() == 1 && ctxWin.get("summarizedTurns").getAsInt() == 1;
            assert ctxWin.get("maxOutputTokens").getAsInt() == 0;
            var firstTurn = detail.getAsJsonArray("turns").get(0).getAsJsonObject();
            assert firstTurn.getAsJsonArray("modelCalls").size() == 1;
            assert firstTurn.getAsJsonArray("timings").size() == 1;
            assert firstTurn.getAsJsonArray("timings").get(0).getAsJsonObject().get("name").getAsString().equals("输入 Token 计数");
            var turnToolCalls = firstTurn.getAsJsonArray("toolCalls");
            assert turnToolCalls.size() == 3;
            var firstToolCall = turnToolCalls.get(0).getAsJsonObject();
            assert firstToolCall.get("tool").getAsString().equals("load_skill");
            assert firstToolCall.get("arguments").getAsString().contains("custom_test");
            assert firstToolCall.get("output").getAsString().contains("步骤正文");

            String detailRev = detail.get("revision").getAsString();
            assert !detailRev.isEmpty();
            var unchangedDetail = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats/detail?id=" + aliceChatId + "&turnLimit=30&omitToolIo=1&rev="
                    + URLEncoder.encode(detailRev, StandardCharsets.UTF_8)))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert unchangedDetail.get("unchanged").getAsBoolean();
            liveTimingTurn[0] = firstTurn.get("id").getAsLong();
            try (var step = liveTimings.beginStep("模型请求", "等待响应")) {
                var liveDetail = json(http.send(HttpRequest.newBuilder(
                    URI.create(root + "/api/chats/detail?id=" + aliceChatId))
                    .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
                assert liveDetail.getAsJsonArray("turns").get(0).getAsJsonObject().getAsJsonArray("timings").asList().stream()
                    .anyMatch(s -> s.getAsJsonObject().get("status").getAsString().equals("running"));
            }
            try (var history = new KikoHistory(chatsDb)) {
                history.recordTelemetry("uuid-alice", "Alice", aliceChatId, liveTimingTurn[0], liveTimings);
            }
            liveTimingTurn[0] = 0;
            var timingChanged = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats/detail?id=" + aliceChatId + "&rev="
                    + URLEncoder.encode(detailRev, StandardCharsets.UTF_8)))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert !timingChanged.has("unchanged") && timingChanged.getAsJsonArray("turns").get(0).getAsJsonObject().getAsJsonArray("timings").size() == 2;

            var slimDetail = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats/detail?id=" + aliceChatId + "&turnLimit=30&omitToolIo=1"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            var slimToolCall = slimDetail.getAsJsonArray("turns").get(0).getAsJsonObject()
                .getAsJsonArray("toolCalls").get(0).getAsJsonObject();
            assert slimToolCall.get("ioDeferred").getAsBoolean();
            assert slimToolCall.get("output").getAsString().isEmpty();
            assert slimToolCall.get("outputLength").getAsInt() > 0;

            long firstToolId = slimToolCall.get("id").getAsLong();
            var singleIo = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/tools/io?id=" + firstToolId))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert singleIo.get("output").getAsString().contains("步骤正文");

            long firstTurnId = firstTurn.get("id").getAsLong();
            var batchIo = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/tools/io?chatId=" + aliceChatId + "&turnId=" + firstTurnId))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert batchIo.getAsJsonArray("items").size() == 3;

            var loadSkillCalls = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/tools/calls?tool=load_skill"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert loadSkillCalls.getAsJsonArray("calls").size() == 1;

            // 5. 技能目录管理接口（启停、新建、用户范围限定、编辑与删除）
            var skillsRes = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            var skillsSummary = skillsRes.getAsJsonObject("summary");
            assert skillsSummary.get("totalSkills").getAsInt() == 3;
            assert skillsSummary.get("enabledSkills").getAsInt() == 3;
            assert skillsSummary.get("totalLoadCalls").getAsInt() == 1;
            assert skillsRes.getAsJsonArray("catalog").toString().contains("blueprint_lookup");
            assert skillsRes.getAsJsonArray("catalog").toString().contains("elytra_flight");
            assert skillsRes.getAsJsonArray("catalog").toString().contains("步骤正文");
            assert skillsRes.getAsJsonArray("recentEvents").size() == 1;
            long lastSkill = skillsRes.getAsJsonArray("recentEvents").get(0).getAsJsonObject().get("createdAt").getAsLong();
            for (long from : new long[]{lastSkill, lastSkill + 1, lastSkill}) {
                var window = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills?from=" + from))
                    .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
                assert window.getAsJsonObject("summary").get("totalLoadCalls").getAsLong() == (from == lastSkill ? 1 : 0);
            }

            var disableRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"disable\",\"name\":\"custom_test\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert disableRes.statusCode() == 200;
            var skillsAfterDisable = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert skillsAfterDisable.getAsJsonObject("summary").get("enabledSkills").getAsInt() == 2;
            assert skillsAfterDisable.getAsJsonObject("summary").get("disabledSkills").getAsInt() == 1;

            var enableRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"enable\",\"name\":\"custom_test\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert enableRes.statusCode() == 200;

            var rejectBuiltinDelete = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"delete\",\"name\":\"blueprint_lookup\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert rejectBuiltinDelete.statusCode() == 400;

            Path tempSkillDir = cfgDir.resolve("skills").resolve("temp_wand");
            var createSkillWebRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"action\":\"create\",\"name\":\"temp_wand\",\"description\":\"临时待改技能\",\"instructions\":\"旧步骤\",\"allowedUsers\":[\"Alice\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert createSkillWebRes.statusCode() == 200 && Files.isDirectory(tempSkillDir)
                && Files.readString(tempSkillDir.resolve("SKILL.md")).contains("users: Alice");

            var scopedSkillsRes = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert scopedSkillsRes.getAsJsonObject("summary").get("scopedSkills").getAsInt() == 1;
            assert scopedSkillsRes.getAsJsonArray("knownUsers").toString().contains("Alice");
            var aliceWithScoped = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats/detail?id=" + aliceChatId + "&turnLimit=30&omitToolIo=1"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert aliceWithScoped.getAsJsonObject("systemPrompt").get("enabledSkills").getAsString().contains("temp_wand");
            assert aliceWithScoped.getAsJsonObject("systemPrompt").get("scopedSkillsCount").getAsInt() == 1;

            var scopeToBobRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"action\":\"scope\",\"name\":\"temp_wand\",\"allowedUsers\":[\"Bob\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert scopeToBobRes.statusCode() == 200;
            var aliceWithoutBobSkill = json(http.send(HttpRequest.newBuilder(
                URI.create(root + "/api/chats/detail?id=" + aliceChatId + "&turnLimit=30&omitToolIo=1"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert !aliceWithoutBobSkill.getAsJsonObject("systemPrompt").get("enabledSkills").getAsString().contains("temp_wand");
            assert aliceWithoutBobSkill.getAsJsonObject("systemPrompt").get("scopedSkillsCount").getAsInt() == 0;

            var updateSkillWebRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"action\":\"update\",\"name\":\"temp_wand\",\"description\":\"已修改描述\",\"instructions\":\"更新后的步骤\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert updateSkillWebRes.statusCode() == 200
                && Files.readString(tempSkillDir.resolve("SKILL.md")).contains("更新后的步骤")
                && Files.readString(tempSkillDir.resolve("SKILL.md")).contains("users: Bob");

            var deleteSkillRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/skills/manage"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"delete\",\"name\":\"temp_wand\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert deleteSkillRes.statusCode() == 200 && !Files.exists(tempSkillDir);

            // 6. 账单额度、存储水位、任务取消、工具崩溃归档与多供应商配置组字段展示校验
            var quotaRes = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/quota"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert quotaRes.getAsJsonObject("official").get("configured").getAsBoolean();
            assert quotaRes.getAsJsonObject("official").getAsJsonObject("report")
                .getAsJsonObject("costs").get("usd").getAsString().equals("0.450000");

            var storageRes = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/storage?refresh=true"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            assert storageRes.getAsJsonObject("partition").get("totalBytes").getAsLong() > 0;
            var kikoStorage = storageRes.getAsJsonObject("kiko");
            assert kikoStorage.getAsJsonObject("chatsDb").getAsJsonObject("rows").get("turns").getAsInt() == 2;
            assert kikoStorage.getAsJsonObject("memoryDb").get("locationCount").getAsInt() == 1;
            assert kikoStorage.getAsJsonObject("config").get("skillFiles").getAsInt() == 1;
            assert storageRes.getAsJsonObject("related").getAsJsonObject("syncmatica").get("files").getAsInt() == 1;

            var refreshSkills = HttpRequest.newBuilder(URI.create(root + "/api/skills?model=skill-cache-test"))
                .header("Cookie", cookiePair).GET().build();
            assert json(http.send(refreshSkills, HttpResponse.BodyHandlers.ofString()).body())
                .getAsJsonObject("summary").get("totalLoadCalls").getAsLong() == 0;
            try (var history = new KikoHistory(chatsDb)) {
                var activity = new KikoTelemetry("main");
                activity.recordTool("skill-cache-test", "load_skill", "ok", 1, "{\"name\":\"custom_test\"}", "{}");
                history.recordTelemetry("uuid-alice", "Alice", aliceChatId, 0, activity);
            }
            assert json(http.send(refreshSkills, HttpResponse.BodyHandlers.ofString()).body())
                .getAsJsonObject("summary").get("totalLoadCalls").getAsLong() == 1;

            var cancelRes = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/jobs/cancel"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"owner\":\"uuid-running\"}"))
                .build(), HttpResponse.BodyHandlers.ofString()).body());
            assert cancelRes.get("cancelled").getAsBoolean() && cancelledOwners.contains("uuid-running");

            long failureChat;
            try (var history = new KikoHistory(chatsDb)) {
                failureChat = history.active("test", "test").id();
                KikoAgentChecks.checkToolTaskFailures(memDb, history, failureChat);
            }
            var failureDetail = json(http.send(HttpRequest.newBuilder(URI.create(root + "/api/chats/detail?id=" + failureChat))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
            var failedTurns = failureDetail.getAsJsonArray("turns");
            assert failedTurns.size() == 3;
            for (var item : failedTurns) {
                var turn = item.getAsJsonObject();
                assert turn.get("status").getAsString().equals("failed") && turn.get("finishedAt").getAsLong() > 0;
                var tool = turn.getAsJsonArray("toolCalls").get(0).getAsJsonObject();
                String reason = json(tool.get("output").getAsString()).get("error").getAsString();
                assert turn.get("answer").getAsString().contains(reason);
            }

            // 写入多供应商配置组后验证 /api/dashboard 返回 service.activeProfile 与 service.profiles，且不泄露组内密钥
            Files.writeString(aiFile, """
                active_profile = "claude_grp"

                [openai_grp]
                provider = "openai"
                api_key = "oai-secret-key"
                default_model = "gpt-6-luna"

                [claude_grp]
                provider = "anthropic"
                api_key = "ant-secret-key"
                default_model = "claude-sonnet-4-5"
                """);
            var profileDashRes = http.send(HttpRequest.newBuilder(URI.create(root + "/api/dashboard"))
                .header("Cookie", cookiePair).GET().build(), HttpResponse.BodyHandlers.ofString());
            assert profileDashRes.statusCode() == 200
                && !profileDashRes.body().contains("ant-secret-key")
                && !profileDashRes.body().contains("oai-secret-key");
            var profileSvc = json(profileDashRes.body()).getAsJsonObject("service");
            assert "claude_grp".equals(profileSvc.get("activeProfile").getAsString());
            var dashProfiles = new ArrayList<String>();
            for (var el : profileSvc.getAsJsonArray("profiles")) dashProfiles.add(el.getAsString());
            assert dashProfiles.size() == 2 && Set.copyOf(dashProfiles).equals(Set.of("openai_grp", "claude_grp"));
            assert "anthropic".equals(profileSvc.get("provider").getAsString());
            assert "claude-sonnet-4-5".equals(profileSvc.get("defaultModel").getAsString());
            checkConfig(http, root, cookiePair, aiFile, backend);
            checkEvents(http, root, cookiePair, chatsDb);

            // 7. 退出登录注销会话与连续错输密码触发 429 速率限制
            assert http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/logout"))
                .header("Cookie", cookiePair)
                .header("X-Kiko-Admin", "1")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
            assert http.send(HttpRequest.newBuilder(URI.create(root + "/api/dashboard"))
                .header("Cookie", cookiePair).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode() == 401;

            for (int i = 0; i < 4; i++) {
                var bad = http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/login"))
                    .header("X-Kiko-Admin", "1")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"wrong-token-attempt\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
                assert bad.statusCode() == 401;
            }
            var throttled = http.send(HttpRequest.newBuilder(URI.create(root + "/api/auth/login"))
                .header("X-Kiko-Admin", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + staticSecret + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assert throttled.statusCode() == 429 && throttled.headers().firstValue("Retry-After").isPresent();
        } finally {
            try (var paths = Files.walk(webDir)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }
    private static void checkEvents(HttpClient client, String root, String cookie, Path file) throws Exception {
        String api = root + "/api/events";
        assert configRequest(client, api, null, null).statusCode() == 401;
        assert configRequest(client, api, cookie, "{}").statusCode() == 405;
        assert json(configRequest(client, api, cookie, null).body()).get("matched").getAsInt() == 0;
        String owner = "kiko:events";
        String batch = """
            {"events":[{"event":"attacked","attacker_name":"Alice","damage":3,"occurred_at":990},
                       {"event":"attacked","damage":1},{"event":"hunger","previousFoodLevel":15,"foodLevel":14}],
             "omitted":2}
            """;
        long chat, turn;
        try (var db = new KikoHistory(file)) {
            // 普通玩家即使原样复述通知也不参与统计。
            long other = db.active("uuid-other", "Alice").id();
            db.finish(db.begin(other, batch, 900), batch, "普通对话", "gpt-6-luna", "completed", 950);
            chat = db.active(owner, "Kiko").id();
            turn = db.begin(chat, batch, 1000);
            db.finish(turn, batch, "已处理", "gpt-6-luna", "completed", 1200);
            var t = new KikoTelemetry("main");
            var usage = new KikoTelemetry.Usage(1000, 500, 0, 200, 0, 0, true);
            t.recordModel("main", "openai", "gpt-6-luna", null, usage, 110, "completed");
            t.recordModel("worker:a", "openai", "no-pricing", null, usage, 70, "completed");
            t.recordTool("gpt-6-luna", "send_public_chat", "ok", 1, "{\"message\":\"你好\"}", "{\"status\":\"queued\"}");
            t.recordTool("gpt-6-luna", "consume_item", "ok", 10);
            t.recordTool("gpt-6-luna", "send_public_chat", "error", 10);
            db.recordTelemetry(owner, "Kiko", chat, turn, t);
            String hunger = "{\"events\":[{\"event\":\"hunger\",\"foodLevel\":13}],\"public_chat_disabled\":true}";
            long second = db.begin(chat, hunger, 2000);
            db.finish(second, hunger, "安静观察", "gpt-6-luna", "completed", 2200);
            var read = new KikoTelemetry("main");
            read.recordTool("gpt-6-luna", "get_kiko_status", "ok", 1);
            read.recordTool("gpt-6-luna", "manage_event_subscriptions", "ok", 1, "{\"action\":\"status\"}", "{}");
            db.recordTelemetry(owner, "Kiko", chat, second, read);
            db.finish(db.begin(chat, hunger, 3000), hunger, "配置错误", "", "skipped", 3001);
            db.finish(db.begin(chat, "invalid", 4000), "invalid", "", "", "failed", 4001);
            db.finish(db.begin(chat, hunger, 5000), hunger, "任务中断", "", "cancelled", 5001);
        }
        var list = json(configRequest(client, root + "/api/chats?owner=kiko:events", cookie, null).body());
        assert list.get("total").getAsInt() == 1;
        assert list.getAsJsonArray("chats").get(0).getAsJsonObject().get("preview").getAsString().contains("饥饿度下降");
        var page = json(configRequest(client, api + "?limit=1&offset=2&to=4001", cookie, null).body());
        var total = page.getAsJsonObject("summary");
        assert total.get("notifications").getAsInt() == 2 && total.get("skipped").getAsInt() == 1;
        assert total.get("attacks").getAsInt() == 2 && total.get("hunger").getAsInt() == 3;
        assert total.get("omitted").getAsInt() == 2 && total.get("responses").getAsInt() == 1;
        assert total.get("messages").getAsInt() == 1 && total.get("requests").getAsInt() == 2;
        assert total.get("input").getAsInt() == 2000 && total.get("output").getAsInt() == 400;
        assert total.get("cached").getAsInt() == 1000 && total.get("unpriced").getAsInt() == 1;
        assert total.get("costNanos").getAsLong() > 0;
        assert page.getAsJsonObject("byType").getAsJsonObject("mixed").get("requests").getAsInt() == 2;
        assert page.getAsJsonObject("timeline").getAsJsonObject("0").getAsJsonObject("mixed").get("input").getAsInt() == 2000;
        var row = page.getAsJsonArray("history").get(0).getAsJsonObject();
        assert row.get("turn").getAsLong() == turn && row.get("chat").getAsLong() == chat;
        assert row.getAsJsonArray("events").size() == 3 && row.getAsJsonObject("actions").size() == 2;
        assert json(configRequest(client, api + "?kind=attacked", cookie, null).body()).get("matched").getAsInt() == 1;
        var filtered = json(configRequest(client, api + "?from=1000&to=1500&model=no-pricing", cookie, null).body());
        assert filtered.get("matched").getAsInt() == 1 && filtered.getAsJsonObject("summary").get("input").getAsInt() == 1000;
        String detail = root + "/api/chats/detail?id=" + chat + "&turnLimit=1&omitToolIo=1&beforeTurn=";
        var result = json(configRequest(client, detail + (turn + 1), cookie, null).body());
        assert result.getAsJsonObject("chat").get("ownerName").getAsString().equals("世界事件");
        var window = result.getAsJsonObject("contextWindow");
        assert window.get("carriedRawTurns").getAsInt() == 0 && !window.get("willFoldBeforeNextTurn").getAsBoolean();
        assert window.get("sessionRequests").getAsInt() == 2;
        String rev = "&rev=" + result.get("revision").getAsString();
        assert json(configRequest(client, detail + (turn + 1) + rev, cookie, null).body()).get("unchanged").getAsBoolean();
        var full = result.getAsJsonArray("turns").get(0).getAsJsonObject();
        assert full.get("prompt").getAsString().equals(batch) && full.get("answer").getAsString().equals("已处理");
        assert full.getAsJsonArray("modelCalls").size() == 2 && full.getAsJsonArray("toolCalls").size() == 3;
        assert full.getAsJsonArray("toolCalls").get(0).getAsJsonObject().get("arguments").getAsString().contains("你好");
        var muted = json(configRequest(client, detail + (turn + 2) + rev, cookie, null).body());
        assert muted.getAsJsonObject("systemPrompt").get("text").getAsString().contains("已禁用公屏发言");
    }

    private static HttpResponse<String> configRequest(HttpClient client, String uri, String cookie, String body)
        throws Exception {
        var request = HttpRequest.newBuilder(URI.create(uri));
        if (cookie != null) request.header("Cookie", cookie);
        if (body != null) request.header("X-Kiko-Admin", "1").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void checkConfig(HttpClient client, String root, String cookie, Path file, KikoWebServer.Backend backend)
        throws Exception {
        String ai = root + "/api/config/ai";
        String service = root + "/api/config/service";
        for (String path : List.of(ai, service)) {
            assert configRequest(client, path, null, null).statusCode() == 401;
            assert client.send(HttpRequest.newBuilder(URI.create(path)).header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode() == 403;
        }
        String original = "# keep comment\nhistoryTurns = 5\nopenai_admin_key = \"hidden-root-secret\"\n"
            + "future_key = \"keep\"\n" + Files.readString(file);
        Files.writeString(file, original);
        var doc = configRequest(client, ai, cookie, null);
        assert doc.statusCode() == 200 && !doc.body().contains("secret") : doc.statusCode();
        var data = json(doc.body());
        String rev = data.get("revision").getAsString();
        assert data.getAsJsonObject("values").get("history_turns").getAsInt() == 5;
        for (String invalid : List.of("{\"history_turns\":51}", "{\"max_output_tokens\":3}",
            "{\"context_window_tokens\":{\"test\":0}}", "{\"provider\":\"invalid\"}", "{\"unknown_key\":1}")) {
            var bad = configRequest(client, ai, cookie, "{\"revision\":\""+rev+"\",\"values\":"+invalid+"}");
            assert bad.statusCode() == 400 && !bad.body().contains("secret");
            assert Files.readString(file).equals(original);
        }
        var edit = """
            {"revision":"%s","activeProfile":"test.group","values":{"history_turns":8,"max_workers":2,"mcw_wiki":false},
              "profiles":[{"name":"test.group","values":{"provider":"gemini","api_key":"hidden-new-secret",
                "default_model":"a.b","models":["a.b","b"],"context_window_tokens":{"a.b":32000}}},
                {"name":"claude_grp","values":{"max_tool_calls":18}}]}
            """.formatted(rev);
        var saved = configRequest(client, ai, cookie, edit);
        assert saved.statusCode() == 200 && !saved.body().contains("secret") : saved.statusCode();
        var loaded = KikoAiConfig.load(file);
        assert loaded.activeProfile().equals("test.group") && loaded.apiKey().equals("hidden-new-secret");
        assert loaded.historyTurns() == 8 && loaded.maxWorkers() == 2 && !loaded.mcwWiki();
        assert loaded.contextWindows().get("a.b") == 32000;
        String written = Files.readString(file);
        assert written.contains("keep comment") && written.contains("future_key") && written.contains("oai-secret-key");
        assert !written.contains("historyTurns");
        assert configRequest(client, ai, cookie, edit).statusCode() == 409;
        var remove = """
            {"revision":"%s","activeProfile":"claude_grp","values":{"openai_admin_key":""},
             "profiles":[{"name":"test.group","remove":true}]}
            """.formatted(json(saved.body()).get("revision").getAsString());
        assert configRequest(client, ai, cookie, remove).statusCode() == 200;
        assert KikoAiConfig.load(file).maxToolCalls() == 18 && KikoAiConfig.load(file).apiKey().equals("ant-secret-key");
        assert !Files.readString(file).contains("hidden-");

        var current = configRequest(client, service, cookie, null);
        assert current.statusCode() == 200 && !current.body().contains(backend.adminToken());
        assert !current.body().contains("aura");
        assert !json(current.body()).getAsJsonObject("values").get("task_only_online").getAsBoolean();
        assert !current.body().contains("auto_stop") && !current.body().contains("autostop");
        String revision = json(current.body()).get("revision").getAsString();
        for (var invalid : List.of("{\"event_hunger_threshold\":0}", "{\"dimension\":\"minecraft:overworld\"}",
                "{\"task_only_online\":\"true\"}", "{\"auto_stop\":true}", "{\"autostop\":true}",
                "{\"aura_enabled\":true}", "{\"aura_categories\":[\"monster\"]}", "{\"aura_types\":[\"zombie\"]}",
                "{\"web_admin_token\":\"short\"}", "{\"event_hunger_disabled_tools\":[1]}", "{\"web_port\":0}")) {
            var bad = configRequest(client, service, cookie, "{\"revision\":\""+revision+"\",\"values\":"+invalid+"}");
            assert bad.statusCode() == 400 && !bad.body().contains(backend.adminToken());
        }
        String serviceEdit = """
            {"revision":"%s","values":{"task_only_online":true,"event_attack":false,"event_hunger":"any","event_hunger_threshold":8,
            "event_hunger_disabled_tools":["send_public_chat"],"dimension":"minecraft:overworld",
            "x":1.5,"y":80,"z":-23,"yaw":90,"pitch":0}}
            """.formatted(revision);
        var changed = configRequest(client, service, cookie, serviceEdit);
        assert changed.statusCode() == 200 && !changed.body().contains(backend.adminToken());
        var updated = backend.serviceSettings();
        assert updated.taskOnlyOnline() && json(changed.body()).getAsJsonObject("values").get("task_only_online").getAsBoolean();
        assert updated.web().adminToken().equals(backend.adminToken()) && updated.spawn().yaw() == 90;
        assert !updated.events().attack() && updated.events().hungerDisabledTools().equals(List.of("send_public_chat"));
        assert configRequest(client, service, cookie, serviceEdit).statusCode() == 409;
    }
}
