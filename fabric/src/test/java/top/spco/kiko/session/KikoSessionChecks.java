package top.spco.kiko.session;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.KikoChecks.testConfig;
import static top.spco.kiko.KikoChecks.withCounts;

import top.spco.kiko.KikoSidebar;
import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoResearch;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import com.google.gson.JsonArray;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetDisplayObjectivePacket;
import net.minecraft.network.protocol.game.ClientboundSetObjectivePacket;
import net.minecraft.network.protocol.game.ClientboundSetScorePacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.TeamColor;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.sqlite.JDBC;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 记分板侧栏渲染、跨玩家历史会话读取、多轮对话摘要与空闲过期及遥测数据库升级测试。
 */
public final class KikoSessionChecks {
    private KikoSessionChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        checkSidebar();
        checkConversationFeatures(dir, memory);
        checkChatReading(dir, memory);
        checkConversationExpiry(dir);
        checkTelemetryAndHistoryUpgrade(dir, memory);
    }

    private static void checkSidebar() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var board = new Scoreboard();
        var previous = new Objective(board, "existing", ObjectiveCriteria.DUMMY, Component.literal("原侧栏"),
            ObjectiveCriteria.RenderType.INTEGER, false, BlankFormat.INSTANCE);
        board.setDisplayObjective(DisplaySlot.SIDEBAR, previous);
        var sidebar = new KikoSidebar();
        var packets = new ArrayList<Packet<?>>();
        var rows = List.of(KikoSidebar.row("模型", "test"), KikoSidebar.row("耗时", "00:42"));
        sidebar.update(board, "viewer", rows, packets::add);
        assert packets.size() == 4;
        var added = (ClientboundSetObjectivePacket) packets.getFirst();
        assert added.getMethod() == ClientboundSetObjectivePacket.METHOD_ADD;
        var firstRow = (ClientboundSetScorePacket) packets.get(1);
        assert firstRow.objectiveName().equals(added.getObjectiveName());
        assert firstRow.display().orElseThrow().getString().equals("模型 test");
        var displayed = (ClientboundSetDisplayObjectivePacket) packets.getLast();
        assert displayed.getSlot() == DisplaySlot.SIDEBAR && displayed.getObjectiveName().equals(added.getObjectiveName());
        assert board.getDisplayObjective(DisplaySlot.SIDEBAR) == previous && board.getObjective(added.getObjectiveName()) == null;

        packets.clear();
        sidebar.update(board, "viewer", rows, packets::add);
        assert packets.size() == 1 && packets.getFirst() instanceof ClientboundSetDisplayObjectivePacket;
        packets.clear();
        sidebar.hide(board, packets::add);
        assert packets.size() == 2;
        var restored = (ClientboundSetDisplayObjectivePacket) packets.getFirst();
        assert restored.getSlot() == DisplaySlot.SIDEBAR && restored.getObjectiveName().equals(previous.getName());
        assert ((ClientboundSetObjectivePacket) packets.getLast()).getMethod() == ClientboundSetObjectivePacket.METHOD_REMOVE;

        var team = board.addPlayerTeam("red");
        team.setColor(Optional.of(TeamColor.RED));
        board.addPlayerToTeam("viewer", team);
        board.setDisplayObjective(DisplaySlot.TEAM_RED, previous);
        packets.clear();
        sidebar.update(board, "viewer", rows, packets::add);
        assert ((ClientboundSetDisplayObjectivePacket) packets.getLast()).getSlot() == DisplaySlot.TEAM_RED;
        board.removePlayerFromTeam("viewer");
        packets.clear();
        sidebar.update(board, "viewer", rows, packets::add);
        var restoredTeam = (ClientboundSetDisplayObjectivePacket) packets.getFirst();
        assert restoredTeam.getSlot() == DisplaySlot.TEAM_RED && restoredTeam.getObjectiveName().equals(previous.getName());
        assert ((ClientboundSetDisplayObjectivePacket) packets.getLast()).getSlot() == DisplaySlot.SIDEBAR;

        assert KikoSidebar.usage(-1, AI, "test").equals("未计数");
        assert KikoSidebar.usage(250, AI, "test").contains("25.0% 压缩门槛");
        assert KikoSidebar.duration(3661).equals("1:01:01");
        assert KikoSidebar.clip("甲😀乙丙", 3).equals("甲😀…");

        // 记分板固定展示当前/下一轮模型、上下文占用及当前对话轮次
        var idleActive = KikoSidebar.computeView(
            null, AI, 18L, 1, false,
            new ContextCompression.TokenCount(280, false), false,
            18L, 16L);
        assert idleActive.modelLabel().equals("模型") && idleActive.modelValue().equals(AI.defaultModel());
        assert idleActive.usageLabel().equals("上下文") && idleActive.usageValue().contains("28.0% 压缩门槛");
        assert idleActive.chatValue().equals("#18 · 1 轮");
        assert idleActive.elapsedLabel().equals("上次耗时") && idleActive.elapsedValue().equals("00:16");

        var idleNewChat = KikoSidebar.computeView(
            null, AI, 0L, 0, false,
            new ContextCompression.TokenCount(200, true), false,
            18L, 16L);
        assert idleNewChat.modelLabel().equals("模型") && idleNewChat.modelValue().equals(AI.defaultModel());
        assert idleNewChat.usageLabel().equals("上下文（估算）") && idleNewChat.usageValue().contains("20.0% 压缩门槛");
        assert idleNewChat.chatValue().equals("新对话 · 0 轮");
        assert idleNewChat.elapsedValue().equals("—");

        var idleCounting = KikoSidebar.computeView(
            null, AI, 0L, 0, false,
            ContextCompression.TokenCount.UNKNOWN, true,
            0L, -1L);
        assert idleCounting.usageLabel().equals("上下文") && idleCounting.usageValue().equals("统计中…");

        var runningNew = new KikoJob<>("u1", "查红石配方", "src", KikoJob.Kind.QUESTION);
        runningNew.config = AI;
        runningNew.model = "claude-haiku-5-5";
        var runningNewView = KikoSidebar.computeView(
            runningNew, AI, 0L, 0, false,
            ContextCompression.TokenCount.UNKNOWN, false, 18L, 16L);
        assert runningNewView.modelLabel().equals("模型") && runningNewView.modelValue().equals("claude-haiku-5-5");
        assert runningNewView.usageLabel().equals("上下文") && runningNewView.usageValue().equals("统计中…");
        assert runningNewView.chatValue().equals("新对话 · 第 1 轮");

        // 任务中途升档及落库前后轮次号保持连续不跳变
        runningNew.chatId = 18L;
        runningNew.turn = 0L;
        runningNew.model = "claude-opus-4-6";
        runningNew.inputTokens = new ContextCompression.TokenCount(500, false);
        var beforeInsert = KikoSidebar.computeView(
            runningNew, AI, 18L, 1, false, ContextCompression.TokenCount.UNKNOWN, false, 18L, 16L);
        runningNew.turn = 42L;
        var afterInsert = KikoSidebar.computeView(
            runningNew, AI, 18L, 2, false, ContextCompression.TokenCount.UNKNOWN, false, 18L, 16L);
        assert beforeInsert.modelValue().equals("claude-opus-4-6");
        assert beforeInsert.usageValue().contains("50.0% 压缩门槛");
        assert beforeInsert.chatValue().equals("#18 · 第 2 轮") && afterInsert.chatValue().equals("#18 · 第 2 轮");

        String newChatDetails = KikoSidebar.windowDetails(
            0L, AI.defaultModel(), AI, new KikoHistory.Counts(0, 0),
            "当前上下文占用", new ContextCompression.TokenCount(200, false));
        assert newChatDetails.contains("对话 新对话（下一轮将新建） · 当前模型 " + AI.defaultModel())
            && newChatDetails.contains("当前上下文占用 · 200 token");

        // 彩色主题侧栏：RGB 渐变标题、右对齐数值格式、宽度裁剪与在线切色
        assert KikoSidebar.Theme.fromInput("粉色") == KikoSidebar.Theme.PINK
            && KikoSidebar.Theme.fromInput("BLUE") == KikoSidebar.Theme.BLUE
            && KikoSidebar.Theme.fromInput("green") == KikoSidebar.Theme.GREEN
            && KikoSidebar.Theme.fromInput("金色") == KikoSidebar.Theme.GOLD
            && KikoSidebar.Theme.fromInput("unknown") == null;
        assert KikoSidebar.Theme.GOLD.displayName.equals("金色")
            && KikoSidebar.Theme.BLUE.displayName.equals("蓝色")
            && KikoSidebar.Theme.PINK.displayName.equals("粉色")
            && KikoSidebar.Theme.GREEN.displayName.equals("绿色");
        assert KikoSidebar.clipWidth("你不是在运行合成红石粉的任务吗？继续创建刚刚的任务", 20).equals("你不是在运行合成红…");
        assert KikoSidebar.clipWidth("claude-haiku-5-5", 24).equals("claude-haiku-5-5");
        var grad = KikoSidebar.gradient("麦泽 · Kiko", true, 0xFFE066, 0xFFA94D, 0xFF922B);
        assert grad.getString().equals("麦泽 · Kiko") && grad.getSiblings().size() == grad.getString().codePoints().count();

        var styledSidebar = new KikoSidebar();
        var styledPackets = new ArrayList<Packet<?>>();
        var styledLines = idleActive.toStyledLines("在线", KikoSidebar.Theme.GOLD);
        assert styledLines.size() == 8;
        assert styledLines.get(2).right().getString().equals("280/1,000 28.0%");
        styledSidebar.updateLines(board, "viewer", KikoSidebar.Theme.GOLD.title(), styledLines, styledPackets::add);
        var scorePkt = styledPackets.stream()
            .filter(ClientboundSetScorePacket.class::isInstance)
            .map(ClientboundSetScorePacket.class::cast)
            .findFirst().orElseThrow();
        assert scorePkt.display().orElseThrow().getString().contains("服务");
        assert scorePkt.numberFormat().isPresent();
        styledPackets.clear();
        styledSidebar.updateLines(board, "viewer", KikoSidebar.Theme.BLUE.title(),
            idleActive.toStyledLines("在线", KikoSidebar.Theme.BLUE), styledPackets::add);
        assert styledPackets.stream().anyMatch(p -> p instanceof ClientboundSetObjectivePacket obj
            && obj.getMethod() == ClientboundSetObjectivePacket.METHOD_CHANGE);
    }

    private static void checkChatReading(Path dir, Path memory) throws Exception {
        Path file = dir.resolve("read-chat.sqlite3");
        try (var history = new KikoHistory(file)) {
            long chatId = history.active("alice-id", "Alice").id();
            for (int i = 0; i < 7; i++) {
                history.finish(history.begin(chatId, "问题" + i), "问题" + i,
                    i == 6 ? "长回复".repeat(9000) : "回答" + i);
            }
            long emptyId = history.active("bob-id", "Bob").id();
            assert history.select("alice-id", "Alice", 0);
            long activeId = history.findActive("alice-id").id();
            long largeId = (long) Integer.MAX_VALUE + 1;
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
                 var statement = db.createStatement()) {
                statement.executeUpdate("INSERT INTO chats(id,owner,owner_name,model,active) VALUES(" + largeId + ",'large-id','Large','',1)");
            }
            assert KikoAgent.isReadOnlyTool("read_chat");
            for (boolean external : List.of(false, true)) {
                try (var tools = external ? KikoTools.forExternalCaller(memory, AI, null, null)
                        : new KikoTools(memory, AI, null, true, null)) {
                    tools.enableChatReading((name, input) -> history.readChat(input.get("player").getAsString(),
                        input.get("chat_id").getAsLong(), input.get("page").getAsInt()));
                    assert tools.coreDefinitions(null).toString().contains("read_chat");
                    assert tools.coreDefinitions(null).stream().noneMatch(d -> d.get("name").getAsString().equals("read_chat"));
                    tools.call("enable_toolset", "{\"toolsets\":[\"assistant_ext\"]}");
                    assert tools.activeDefinitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("read_chat"));
                    var input = json("{\"player\":\" alice \",\"chat_id\":" + chatId + ",\"page\":1}");
                    var latest = result(tools.call("read_chat", input.toString()));
                    assert !latest.has("error") : latest;
                    assert latest.get("player").getAsString().equals("Alice");
                    assert latest.get("total_turns").getAsInt() == 7 && latest.get("total_pages").getAsInt() == 2;
                    assert latest.getAsJsonArray("turns").size() == 5;
                    assert latest.getAsJsonArray("turns").get(0).getAsJsonObject().get("prompt").getAsString().equals("问题2");
                    input.addProperty("page", 2);
                    var older = result(tools.call("read_chat", input.toString())).getAsJsonArray("turns");
                    assert older.size() == 2 && older.get(0).getAsJsonObject().get("prompt").getAsString().equals("问题0");
                    input.addProperty("page", 3);
                    assert result(tools.call("read_chat", input.toString())).getAsJsonArray("turns").isEmpty();
                    input.addProperty("page", 0);
                    assert result(tools.call("read_chat", input.toString())).has("error");
                    input.addProperty("page", 1);
                    for (String invalid : List.of("Bob", "Ali", "", "   ", "Alice' OR 1=1 --")) {
                        input.addProperty("player", invalid);
                        var error = result(tools.call("read_chat", input.toString()));
                        assert error.has("error") && !error.has("turns") && !error.toString().contains("问题");
                    }
                    input.addProperty("player", "Alice");
                    input.addProperty("chat_id", Long.MAX_VALUE);
                    assert result(tools.call("read_chat", input.toString())).has("error");
                    input.addProperty("chat_id", activeId + 100);
                    assert result(tools.call("read_chat", input.toString())).has("error");
                    input.addProperty("chat_id", emptyId);
                    input.addProperty("player", "Bob");
                    assert result(tools.call("read_chat", input.toString())).getAsJsonArray("turns").isEmpty();
                    input.addProperty("chat_id", largeId);
                    input.addProperty("player", "Large");
                    assert result(tools.call("read_chat", input.toString())).get("chat_id").getAsLong() == largeId;
                    assert result(tools.call("get_model_pricing", "{\"query\":\"\",\"offset\":2147483648}")).has("error");
                    input.addProperty("chat_id", chatId);
                    input.addProperty("player", "Alice");
                    int[] round = {0};
                    var job = new KikoJob<>("another-player", "读取 Alice 的会话", null);
                    var reply = KikoAgent.run(job.prompt, "test", AI, tools, withCounts(req -> {
                        if (round[0]++ == 0) return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                            Map.of("type", "function_call", "name", "read_chat", "arguments", input.toString(), "call_id", "history")))));
                        assert json(body(req)).getAsJsonArray("input").toString().contains("长回复".repeat(9000))
                            : "Long conversation pages must reach the model without the generic oversized-result error";
                        return answer("已读取指定会话");
                    }), new JsonArray(), job, false);
                    assert reply.equals("已读取指定会话") && round[0] == 2;
                }
            }
            assert history.findActive("alice-id").id() == activeId;
            assert history.findActive("bob-id").id() == emptyId;
            assert history.findChatSummary(chatId).turnCount() == 7;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkConversationFeatures(Path dir, Path memory) throws Exception {
        Path history = dir.resolve("chats.sqlite3");
        var noCalls = new ContextCompression("test", AI, req -> { throw new AssertionError("unexpected API call"); });
        var failedNote = new ContextCompression("test", AI, withCounts(req -> response("{\"status\":\"incomplete\",\"output\":[]}")));
        var compress = new ContextCompression("test", AI, withCounts(req -> {
            var input = json(body(req));
            assert !input.has("tools") && !input.get("store").getAsBoolean();
            assert input.get("input").getAsString().contains("查仓库0");
            assert input.get("input").getAsString().contains("还剩2");
            return answer("仓库0至2已盘点，最后剩2。");
        }));
        long old;
        try (var h = new KikoHistory(history)) {
            assert h.findActive("a") == null;
            old = h.active("a").id();
            assert h.findActive("a").id() == old;
            for (int i = 0; i < 8; i++) h.finish(h.begin(old, "查仓库" + i), "查仓库" + i, "还剩" + i);
            // 模拟旧版数据库在会话上固定了昂贵模型 ID 的升级兼容场景
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + history);
                 var statement = db.createStatement()) {
                assert statement.executeUpdate("UPDATE chats SET model='legacy-expensive' WHERE owner='a'") == 1;
            }
            assert KikoHistory.formatTimeTag(0L).isEmpty();
            assert KikoHistory.formatTimeTag(1_700_000_000_000L).matches("\\[\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}] ");
            assert h.counts(old, Long.MAX_VALUE).equals(new KikoHistory.Counts(8, 0));
            var preview = h.preview(old, 5);
            assert preview.size() == 10
                && preview.get(0).getAsJsonObject().get("content").getAsString().matches("\\[\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}] 查仓库3")
                && preview.get(1).getAsJsonObject().get("content").getAsString().matches("\\[\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}] 还剩3");
            try {
                h.context(old, Long.MAX_VALUE, 5, failedNote);
                throw new AssertionError("Incomplete summary accepted");
            } catch (IOException expected) {
                assert expected.getMessage().contains("笔记");
            }
            var replay = h.context(old, Long.MAX_VALUE, 5, compress);
            assert replay.size() == 11 && replay.get(0).toString().contains("最后剩2");
            assert replay.get(1).toString().contains("查仓库3");
            assert h.context(old, Long.MAX_VALUE, 0, noCalls).isEmpty();
            assert h.transcript(old, 2).contains("查仓库0") && h.list("a", "还剩5").contains("#" + old);
            assert h.select("a", 0);
            assert h.list("b", "").equals("没有匹配的对话。");
            assert !h.select("b", old) && !h.delete("b", old);
        }
        try (var h = new KikoHistory(history)) {
            assert h.active("a").id() != old && h.select("a", old);
            assert h.active("a").id() == old;
            assert h.context(old, Long.MAX_VALUE, 5, noCalls).get(0).toString().contains("最后剩2");
            assert h.counts(old, Long.MAX_VALUE).equals(new KikoHistory.Counts(8, 3));
            var manual = new ContextCompression("test", AI, withCounts(req -> {
                String input = json(body(req)).get("input").getAsString();
                assert input.contains("最后剩2") && input.contains("查仓库3") && input.contains("还剩7");
                return answer("盘点完成，最后剩7。");
            }));
            var note = h.compact(old, manual);
            assert h.counts(old, Long.MAX_VALUE).pending() == 5;
            h.saveNote(old, note);
            assert h.compact(old, noCalls).equals(note);
            assert h.counts(old, Long.MAX_VALUE).equals(new KikoHistory.Counts(8, 8));
            assert h.preview(old, 5).equals(h.context(old, Long.MAX_VALUE, 5, noCalls));
            assert h.preview(old, 5).size() == 1 && h.preview(old, 5).get(0).toString().contains("最后剩7");
            assert h.preview(old, 0).isEmpty() && h.transcript(old, 1).contains("查仓库7");
            assert h.context(h.active("b").id(), Long.MAX_VALUE, 5, noCalls).isEmpty();
            assert h.delete("a", old) && h.context(old, Long.MAX_VALUE, 5, noCalls).isEmpty();
        } finally {
            Files.delete(history);
        }

        // 技能目录索引、按需加载、禁用文件与服内覆盖内置技能校验
        Path directory = Files.createDirectory(dir.resolve("skills"));
        Path entry = Files.createDirectory(directory.resolve("inventory"));
        Path file = entry.resolve("SKILL.md");
        Files.writeString(file, "---\nname: inventory\ndescription: 查仓库\n---\n先确认仓库再统计。");
        var catalog = SkillCatalog.load(directory);
        assert catalog.index().contains("查仓库") && !catalog.index().contains("先确认");
        try (var tools = new KikoTools(memory, null, null, false, catalog)) {
            assert tools.call("load_skill", "{\"name\":\"inventory\"}").toString().contains("先确认");
        }
        Files.createFile(entry.resolve(".disabled"));
        assert !SkillCatalog.load(directory).entries.containsKey("inventory");
        assert catalog.entries.containsKey("inventory");
        assert catalog.entries.get("elytra_flight").body().contains("kiko_fly_to");
        SkillCatalog.setSkillEnabled(directory, "elytra_flight", false);
        assert !SkillCatalog.load(directory).entries.containsKey("elytra_flight");
        assert SkillCatalog.load(directory).entries.containsKey("blueprint_lookup");
        SkillCatalog.setSkillEnabled(directory, "elytra_flight", true);
        SkillCatalog.setSkillUsers(directory, "elytra_flight", List.of("Alice"));
        assert !SkillCatalog.load(directory).forOwner("uuid-bob", "Bob").entries.containsKey("elytra_flight");
        assert SkillCatalog.load(directory).forOwner("uuid-alice", "Alice").entries.containsKey("elytra_flight");
        SkillCatalog.setSkillUsers(directory, "elytra_flight", List.of());
        Path builtin = Files.createDirectory(directory.resolve("blueprint_lookup"));
        Path override = builtin.resolve("SKILL.md");
        Files.writeString(override, "---\nname: blueprint_lookup\ndescription: 服内流程\n---\n按服内仓库盘点。");
        assert SkillCatalog.load(directory).entries.get("blueprint_lookup").description().equals("服内流程");
        Files.createFile(builtin.resolve(".disabled"));
        assert !SkillCatalog.load(directory).entries.containsKey("blueprint_lookup");
        Files.delete(builtin.resolve(".disabled"));
        Files.delete(override);
        Files.delete(builtin);
        Files.delete(entry.resolve(".disabled"));
        Files.delete(file);
        Files.delete(entry);
        Files.delete(directory);

        // 任务中途插话引导（steering）、个人待办队列与并行只读子代理隔离
        var job = new KikoJob<>("a", "核料", "主世界");
        assert job.enqueue("压缩对话", "下界", KikoJob.Kind.COMPACT) == 1;
        assert job.enqueue("压缩对话", "末地", KikoJob.Kind.QUESTION) == 2;
        long afterEnqueue = System.nanoTime();
        try (var tools = new KikoTools(memory, null, null, true, catalog)) {
            int[] round = {0};
            String answer = KikoAgent.run(job.prompt, "test", AI, tools, withCounts(req -> {
                if (round[0]++ == 0) {
                    assert job.steer("别删除东仓");
                    assert job.steer("先查西仓");
                    return response("""
                        {"status":"completed","output":[{"type":"function_call","name":"forget_location","arguments":"{\\"name\\":\\"东仓\\"}","call_id":"old"}]}
                        """);
                }
                var input = json(body(req)).getAsJsonArray("input");
                assert input.get(2).getAsJsonObject().get("output").getAsString().contains("skipped");
                assert input.size() == 4;
                String steering = input.get(3).getAsJsonObject().get("content").getAsString();
                assert steering.startsWith("[玩家在你处理上一条请求期间") && steering.endsWith("别删除东仓\n\n先查西仓");
                return response("""
                    {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"已改用新要求"}]}]}
                    """);
            }), new JsonArray(), job, true);
            assert answer.equals("已改用新要求") && job.consumed.equals(List.of("别删除东仓", "先查西仓"));
            assert job.modelRound == 2;
            assert job.progress().equals("正在等模型回复 · 待办 2 项");
        }
        assert job.steer("迟到的引导");
        var next = job.next();
        assert next.source.equals("主世界") && next.prompt.equals("迟到的引导") && next.kind == KikoJob.Kind.QUESTION;
        assert !job.steer("旧任务已结束");
        var second = next.next();
        assert second.prompt.equals("压缩对话") && second.source.equals("下界") && second.kind == KikoJob.Kind.COMPACT;
        var third = second.next();
        assert third.receivedAt - afterEnqueue <= 0;
        assert third.prompt.equals("压缩对话") && third.source.equals("末地") && third.kind == KikoJob.Kind.QUESTION;
        var other = new KikoJob<>("b", "盘点", "主世界");
        for (int i = 1; i <= 16; i++) {
            assert other.enqueue("排队 " + i, "主世界", KikoJob.Kind.QUESTION) == i;
            assert other.steer("引导 " + i);
        }
        assert other.enqueue("没有空位", "主世界", KikoJob.Kind.QUESTION) == 0 && !other.steer("没有空位");
        other.discardPending();
        assert other.queued().isEmpty() && other.drain().isEmpty() && other.next() == null;

        var barrier = new CountDownLatch(2);
        var answers = KikoResearch.run(json("{\"first\":\"东仓\",\"second\":\"西仓\"}"), "main", testConfig("fast-a", "fast-b"), null, catalog, memory, withCounts(req -> {
            var payload = json(body(req));
            String schemas = payload.get("tools").toString();
            assert !schemas.contains("forget_location") && !schemas.contains("parallel_research") && !schemas.contains("read_api_usage")
                && !schemas.contains("create_skill") && !schemas.contains("execute_command");
            barrier.countDown();
            assert barrier.await(5, TimeUnit.SECONDS);
            return response("{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":"
                + payload.get("model") + "}]}]}");
        }));
        assert answers.equals(List.of("fast-a", "fast-b"));
        var partial = KikoResearch.run(json("{\"first\":\"东仓\",\"second\":\"西仓\"}"), "main", testConfig("failed", ""), null, catalog, memory, withCounts(req -> {
            if (json(body(req)).get("model").getAsString().equals("failed")) throw new IOException("internal detail");
            return response("{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"西仓有货\"}]}]}");
        }));
        assert partial.equals(List.of("子代理 #1 查询失败。", "西仓有货"));
    }

    private static void checkConversationExpiry(Path dir) throws Exception {
        Path file = dir.resolve("expiry.sqlite3");
        long minute = TimeUnit.MINUTES.toNanos(1);
        long resumed;
        try (var history = new KikoHistory(file)) {
            long original = history.playerChat("a", true, 10, 0).id();
            assert history.contextStamp(0L).equals(KikoHistory.ContextStamp.NEW_CHAT);
            var stampEmpty = history.contextStamp(original);
            assert stampEmpty.chatId() == original && stampEmpty.totalTurns() == 0;
            history.finish(history.begin(original, "上次的货物"), "上次的货物", "漏斗");
            var stampAfterTurn = history.contextStamp(original);
            assert stampAfterTurn.totalTurns() == 1 && !stampAfterTurn.equals(stampEmpty);
            history.saveNote(original, new KikoHistory.Note(stampAfterTurn.lastTurnId(), "摘要"), 999L);
            var stampAfterNote = history.contextStamp(original);
            assert stampAfterNote.noteThrough() == stampAfterTurn.lastTurnId() && !stampAfterNote.equals(stampAfterTurn);
            long other = history.playerChat("b", true, 10, 0).id();
            assert history.playerChat("a", true, 10, 10 * minute - 1).id() == original;
            assert history.playerChat("a", false, 10, 19 * minute).id() == original;
            long fresh = history.playerChat("a", true, 10, 20 * minute - 1).id();
            assert fresh != original && history.preview(fresh, 5).isEmpty();
            assert history.transcript(original, 1).contains("漏斗");

            // 长任务在第 50 分钟完成时，早先在第 21 分钟排入队列的请求不应被误判为空闲超时
            history.playerActive("a", 50 * minute);
            assert history.playerChat("a", true, 10, 21 * minute).id() == fresh;
            assert history.playerChat("a", true, 10, 59 * minute).id() == fresh;
            history.playerLeft("a");
            assert history.findActive("a").id() == fresh;
            assert history.playerChat("a", false, 10, 59 * minute).id() == fresh;
            assert history.playerChat("a", true, 10, 59 * minute + 1).id() != fresh;
            assert history.playerChat("b", true, 60, 59 * minute).id() == other;

            history.playerLeft("a");
            assert history.select("a", original);
            history.playerActive("a", 60 * minute);
            resumed = history.playerChat("a", true, 30, 75 * minute).id();
            assert resumed == original;
        }
        try (var reopened = new KikoHistory(file)) {
            assert reopened.playerChat("a", true, 30, 75 * minute + 1).id() != resumed;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkTelemetryAndHistoryUpgrade(Path dir, Path memory) throws Exception {
        // 1. OpenAI 用量采集、escalate_task 升档、联网搜索与并行子代理遥测归属
        var routingConfig = new KikoAiConfig("openai", OpenAi.DEFAULT_BASE_URL, "test-key", "gpt-6-luna", "", 4096, KikoAgent.MAX_TOOL_CALLS,
            List.of("gpt-6-luna", "gpt-6.2-sol"), List.of("gpt-5-nano", ""), 1000, 5, 10, Map.of(), null, "", "", true, false);
        var job = new KikoJob<>("uuid-alice", "全面排查仓库并联网核实", null);
        job.model = routingConfig.defaultModel();
        try (var tools = new KikoTools(memory, routingConfig, null, true)) {
            tools.enableResearch((ignored, args) -> KikoResearch.run(args, job.model, routingConfig, null,
                SkillCatalog.load(null), memory, withCounts(req -> {
                    String m = json(body(req)).get("model").getAsString();
                    return response(OpenAi.JSON.toJson(Map.of(
                        "status", "completed",
                        "model", m,
                        "usage", Map.of("input_tokens", 200, "output_tokens", 50),
                        "output", List.of(Map.of("type", "message", "content", List.of(Map.of("type", "output_text", "text", "子结果:" + m))))
                    )));
                }), job.telemetry));
            int[] mainRound = {0};
            String reply = KikoAgent.run(job.prompt, job.model, routingConfig, tools, withCounts(req -> {
                String m = json(body(req)).get("model").getAsString();
                return switch (mainRound[0]++) {
                    case 0 -> response("""
                        {"status":"completed","model":"gpt-6-luna-2026-09-22",
                         "usage":{"input_tokens":500,"input_tokens_details":{"cached_tokens":100},"output_tokens":40,"output_tokens_details":{"reasoning_tokens":15}},
                         "output":[{"type":"function_call","name":"escalate_task","call_id":"esc","arguments":"{\\"difficulty\\":\\"hard\\"}"}]}
                        """);
                    case 1 -> {
                        assert m.equals("gpt-6.2-sol");
                        yield response("""
                            {"status":"completed","model":"gpt-6.2-sol",
                             "usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":200},"output_tokens":120,"output_tokens_details":{"reasoning_tokens":60}},
                             "output":[
                               {"type":"web_search_call","action":{"type":"search","sources":[{"url":"https://example.org/wiki"}]}},
                               {"type":"function_call","name":"list_locations","call_id":"loc1","arguments":"{}"},
                               {"type":"function_call","name":"parallel_research","call_id":"res1","arguments":"{\\"first\\":\\"甲\\",\\"second\\":\\"乙\\"}"}
                             ]}
                            """);
                    }
                    case 2 -> response("""
                        {"status":"completed","model":"gpt-6.2-sol",
                         "usage":{"input_tokens":1500,"input_tokens_details":{"cached_tokens":1000},"output_tokens":80},
                         "output":[{"type":"message","content":[{"type":"output_text","text":"核查完毕"}]}]}
                        """);
                    default -> throw new AssertionError("unexpected round");
                };
            }), new JsonArray(), job, true);
            assert reply.contains("核查完毕") && job.model.equals("gpt-6.2-sol");
        }
        var modelCalls = job.telemetry.modelCallsSnapshot();
        assert modelCalls.size() == 5;
        assert modelCalls.stream().filter(c -> c.source().equals("main")).count() == 3;
        assert modelCalls.stream().filter(c -> c.source().equals("subagent")).count() == 2;
        var firstCall = modelCalls.getFirst();
        assert firstCall.model().equals("gpt-6-luna") && firstCall.inputTokens() == 500 && firstCall.cachedInputTokens() == 100
            && firstCall.outputTokens() == 40 && firstCall.reasoningTokens() == 15 && firstCall.costNanos() != null;
        var toolCalls = job.telemetry.toolCallsSnapshot();
        assert toolCalls.stream().anyMatch(t -> t.tool().equals("escalate_task") && t.model().equals("gpt-6-luna")
            && t.status().equals("ok") && t.arguments().contains("difficulty") && t.output().contains("gpt-6.2-sol"));
        assert toolCalls.stream().anyMatch(t -> t.tool().equals("web_search") && t.model().equals("gpt-6.2-sol") && t.status().equals("ok"));
        assert toolCalls.stream().anyMatch(t -> t.tool().equals("list_locations") && t.model().equals("gpt-6.2-sol")
            && t.status().equals("ok") && t.output().contains("locations"));
        assert toolCalls.stream().anyMatch(t -> t.tool().equals("parallel_research") && t.model().equals("gpt-6.2-sol")
            && t.status().equals("ok") && !t.arguments().isEmpty() && !t.output().isEmpty());

        // 2. Anthropic SSE 流式计费合并（message_start + message_delta）及超限截断失败时的用量捕获
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().getPath().endsWith("/count_tokens")) {
                    byte[] countBytes = "{\"input_tokens\":80}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, countBytes.length);
                    exchange.getResponseBody().write(countBytes);
                    return;
                }
                var reqBody = json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (reqBody.get("messages").toString().contains("trigger-max-tokens")) {
                    byte[] maxBytes = """
                        {"model":"claude-haiku-5-5","stop_reason":"max_tokens",
                         "usage":{"input_tokens":300,"cache_creation_input_tokens":50,"cache_read_input_tokens":150,"output_tokens":4096},
                         "content":[{"type":"text","text":"截断"}]}
                        """.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, maxBytes.length);
                    exchange.getResponseBody().write(maxBytes);
                    return;
                }
                String sse = """
                    data: {"type":"message_start","message":{"model":"claude-haiku-5-5-20261101","content":[],"stop_reason":null,"usage":{"input_tokens":500,"cache_creation_input_tokens":100,"cache_read_input_tokens":400,"output_tokens":1}}}

                    data: {"type":"content_block_start","content_block":{"type":"text","text":""}}

                    data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"流式完成"}}

                    data: {"type":"content_block_stop"}

                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":200,"server_tool_use":{"web_search_requests":2}}}

                    data: {"type":"message_stop"}

                    """;
                byte[] sseBytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, sseBytes.length);
                exchange.getResponseBody().write(sseBytes);
            }
        });
        server.start();
        var claudeTelemetry = new KikoTelemetry("main");
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/");
            var claudeConfig = new KikoAiConfig("anthropic", base, "claude-key", "claude-haiku-5-5", "", 4096, KikoAgent.MAX_TOOL_CALLS,
                List.of("claude-haiku-5-5"), List.of(), 1000, 5, 10, Map.of(), null, "", "", true, false);
            var claudeJob = new KikoJob<>("uuid-bob", "测试流式计费", null);
            try (var tools = new KikoTools(memory, claudeConfig, null, false)) {
                String ans = KikoAgent.run(claudeJob.prompt, "claude-haiku-5-5", claudeConfig, tools, OpenAi::send,
                    new JsonArray(), claudeJob, true, claudeTelemetry);
                assert ans.equals("流式完成");
                expectIOException("max_output_tokens", () -> KikoAgent.run("trigger-max-tokens", "claude-haiku-5-5",
                    claudeConfig, tools, OpenAi::send, new JsonArray(), null, false, claudeTelemetry));
            }
        } finally {
            server.stop(0);
        }
        var claudeCalls = claudeTelemetry.modelCallsSnapshot();
        assert claudeCalls.size() == 2;
        var okClaude = claudeCalls.get(0);
        assert okClaude.status().equals("completed") && okClaude.inputTokens() == 1000
            && okClaude.cachedInputTokens() == 400 && okClaude.cacheWriteTokens() == 100
            && okClaude.outputTokens() == 200 && okClaude.webSearches() == 2
            && okClaude.costNanos() != null && okClaude.costNanos() == 164_000L;
        var failedClaude = claudeCalls.get(1);
        assert failedClaude.status().equals("failed") && failedClaude.inputTokens() == 500
            && failedClaude.cachedInputTokens() == 150 && failedClaude.cacheWriteTokens() == 50
            && failedClaude.outputTokens() == 4096 && failedClaude.costNanos() != null;

        // 3. 旧版 SQLite 表结构平滑升级、时间与模型多维筛选及删除对话保留计费流水
        Path legacyDb = dir.resolve("legacy-chats.sqlite3");
        try {
            try (var raw = new JDBC().connect("jdbc:sqlite:" + legacyDb.toAbsolutePath(), new Properties());
                 var stmt = raw.createStatement()) {
                stmt.execute("CREATE TABLE chats(id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, model TEXT NOT NULL, active INTEGER NOT NULL)");
                stmt.execute("CREATE TABLE turns(id INTEGER PRIMARY KEY, chat INTEGER NOT NULL REFERENCES chats ON DELETE CASCADE, prompt TEXT NOT NULL, answer TEXT NOT NULL)");
                stmt.execute("CREATE TABLE chat_notes(chat INTEGER PRIMARY KEY REFERENCES chats ON DELETE CASCADE, through_turn INTEGER NOT NULL, note TEXT NOT NULL)");
                stmt.execute("INSERT INTO chats(id,owner,model,active) VALUES(1,'uuid-legacy','',1)");
                stmt.execute("INSERT INTO turns(id,chat,prompt,answer) VALUES(1,1,'旧版问题','旧版回答')");
                stmt.execute("INSERT INTO chat_notes(chat,through_turn,note) VALUES(1,1,'旧版摘要')");
            }
            long t1 = 1_700_000_000_000L;
            long t2 = 1_700_010_000_000L;
            try (var history = new KikoHistory(legacyDb)) {
                assert history.transcript(1, 1).contains("旧版回答");
                assert history.chatNote(1).text().equals("旧版摘要") && history.chatNote(1).updatedAt() == 0;

                long aliceChat = history.playerChat("uuid-alice", "Alice", true, 10, 100).id();
                long aliceTurn = history.begin(aliceChat, "排查仓库", t1);
                history.finish(aliceTurn, "排查仓库", "核查完毕", "gpt-6.2-sol", "completed", t1 + 1500);
                history.recordTelemetry("uuid-alice", "Alice", aliceChat, aliceTurn, job.telemetry);

                long bobChat = history.playerChat("uuid-bob", "Bob", true, 10, 200).id();
                long bobTurn = history.begin(bobChat, "查流式", t2);
                history.finish(bobTurn, "查流式", "流式完成", "claude-haiku-5-5", "completed", t2 + 800);
                history.recordTelemetry("uuid-bob", "Bob", bobChat, bobTurn, claudeTelemetry);

                var allChats = history.listAllChats(0, 0, "", "", "", 20, 0);
                assert allChats.size() == 3;
                assert history.listAllChats(0, 0, "", "alice", "", 20, 0).size() == 1;

                assert history.listAllChats(t1, t1 + 2000, "", "", "", 20, 0).size() == 1;
                assert history.listAllChats(0, 0, "gpt-6.2-sol", "", "", 20, 0).size() == 1;
                assert history.listAllChats(0, 0, "gpt-6-luna", "", "", 20, 0).size() == 1;
                assert history.listTurns(0, t2 - 1, t2 + 1, "claude-haiku-5-5").size() == 1;

                var totalUsage = history.summarizeUsage(0, 0, "");
                assert totalUsage.requests() == 7 && totalUsage.completedRequests() == 6 && totalUsage.failedRequests() == 1;
                assert totalUsage.pricedRequests() == 7 && totalUsage.unpricedRequests() == 0 && totalUsage.costNanos() > 0;

                var claudeUsage = history.summarizeUsage(0, 0, "claude-haiku-5-5");
                assert claudeUsage.requests() == 2 && claudeUsage.inputTokens() == 1500 && claudeUsage.cachedInputTokens() == 550;

                var byModel = history.usageByModel(0, 0);
                assert byModel.size() == 4;

                var solTools = history.summarizeTools(0, 0, "gpt-6.2-sol");
                assert solTools.size() == 3;
                var lunaTools = history.summarizeTools(0, 0, "gpt-6-luna");
                assert lunaTools.size() == 1 && lunaTools.getFirst().tool().equals("escalate_task");

                long costBeforeDelete = totalUsage.costNanos();
                assert history.delete("uuid-alice", aliceChat);
                assert history.listTurns(aliceChat, 0, 0, "").isEmpty();
                assert history.summarizeUsage(0, 0, "").costNanos() == costBeforeDelete;
                assert history.summarizeTools(0, 0, "gpt-6.2-sol").size() == 3;
            }
        } finally {
            Files.deleteIfExists(legacyDb);
        }
    }
}
