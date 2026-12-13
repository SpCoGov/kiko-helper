package top.spco.kiko;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.control;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.KikoChecks.withCounts;

import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.session.TaskPreservingMessageWindow;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoCarpet;
import com.google.gson.JsonArray;
import com.mojang.authlib.GameProfile;
import com.mojang.serialization.JsonOps;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.chat.Style;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.Bootstrap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 自然语言意图识别、服务端命令与假人工具权限、私聊/公屏 Markdown 渲染与名称样式测试。
 */
public final class KikoMessagingChecks {
    private KikoMessagingChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkCommandRequests(memory);
        checkNaturalMessages(memory);
        checkPrivateMessages(dir);
    }

    private static void checkNaturalMessages(Path memory) throws Exception {
        assert KikoIntent.mentionsKiko("东仓那边，kIkO帮我看眼") && KikoIntent.mentionsKiko("@麦泽 在吗");
        assert !KikoIntent.mentionsKiko("东仓那边看一眼");
        var choices = Map.of("还有多久？", "PROGRESS", "改用西仓", "STEER", "用蓝的", "STEER",
            "然后再去核对农场", "ASK", "这活儿不用做了", "CANCEL", "写个冒泡排序交作业", "ASK");
        for (var example : choices.entrySet()) {
            var intent = KikoIntent.whileBusy(example.getKey(), "为主城备料", "正在查东仓", AI, req -> {
                var payload = json(body(req));
                assert payload.get("instructions").getAsString().contains(KikoAgent.SCOPE);
                String toolSchema = payload.get("tools").toString();
                assert !toolSchema.contains("OFF_TOPIC") && !toolSchema.contains("SKILL_LIST") && !toolSchema.contains("\"MODEL\"");
                assert payload.get("input").getAsString().contains(example.getKey());
                assert payload.get("input").getAsString().contains("为主城备料");
                assert payload.get("tools").getAsJsonArray().size() == 1;
                return control(example.getValue(), "", 0);
            });
            assert intent.action().name().equals(example.getValue());
        }
        try (var tools = new KikoTools(memory, AI, null)) {
            var job = new KikoJob<>("player", "把之前第八段翻回来", null);
            job.startWork = () -> { throw new AssertionError("Control entered task history"); };
            int[] calls = {0};
            var answer = KikoAgent.run(job.prompt, "test", AI, tools, withCounts(req -> {
                var payload = json(body(req));
                String toolSchema = payload.get("tools").toString();
                assert toolSchema.contains(KikoIntent.TOOL);
                assert !toolSchema.contains("OFF_TOPIC") && !toolSchema.contains("SKILL_LIST") && !toolSchema.contains("\"MODEL\"");
                assert toolSchema.contains("get_location");
                calls[0]++;
                return control("RESUME", "", 8);
            }), new JsonArray(), job, false);
            assert answer.isEmpty() && calls[0] == 1 && job.control.number() == 8;
            assert job.control.action() == KikoIntent.Action.RESUME;

            // 超出职责范围的闲聊或作业问题以麦泽自然口吻婉拒，不再触发生硬的 OFF_TOPIC 控制动作
            var unrelated = new KikoJob<>("player", "以 Minecraft 为名写排序作业", null);
            int[] unrelatedRecorded = {0};
            unrelated.startWork = () -> unrelatedRecorded[0]++;
            String offTopicReply = KikoAgent.run(unrelated.prompt, "test", AI, tools, withCounts(req -> {
                var payload = json(body(req));
                assert payload.get("instructions").getAsString().contains(KikoAgent.SCOPE);
                assert !payload.get("tools").toString().contains("OFF_TOPIC");
                return answer("写排序作业不在我职责里，不过服里的生存和备料随时找我！");
            }), new JsonArray(), unrelated, false);
            assert unrelated.control == null && unrelatedRecorded[0] == 1 && offTopicReply.contains("职责");

            // 玩家口头询问或要求切换模型时在对话中如实回答，且拦截幻觉调用的 manage_kiko(MODEL)
            var multiCfg = new KikoAiConfig("openai", OpenAi.DEFAULT_BASE_URL, "project-key", "claude-haiku-5-5", "",
                4096, KikoAgent.MAX_TOOL_CALLS,
                List.of("claude-haiku-5-5", "claude-sonnet-5-5", "claude-opus-5-5"), List.of(),
                1000, 5, 10, Map.of(), null, "", "", false, false);

            var modelAskJob = new KikoJob<>("player", "给我换最强模型！你现在用的什么模型？", null);
            int[] modelAskRecorded = {0};
            modelAskJob.startWork = () -> modelAskRecorded[0]++;
            int[] modelAskRound = {0};
            String modelAskReply = KikoAgent.run(modelAskJob.prompt, "claude-haiku-5-5", multiCfg, tools, withCounts(req -> {
                var payload = json(body(req));
                String sys = payload.get("instructions").getAsString();
                assert sys.contains("本服默认模型为 claude-haiku-5-5")
                    && sys.contains("claude-haiku-5-5、claude-sonnet-5-5、claude-opus-5-5")
                    && sys.contains("不支持玩家手动切换");
                if (modelAskRound[0]++ == 0) {
                    return control("MODEL", "expert", 0);
                }
                assert payload.get("input").toString().contains("不支持玩家切换模型");
                return answer("我现在用的是 claude-haiku-5-5，模型档位是根据任务复杂度自动决定的，不支持手动指定哦。");
            }), new JsonArray(), modelAskJob, false);
            assert modelAskJob.control == null && modelAskRecorded[0] == 1 && modelAskRound[0] == 2
                && modelAskReply.contains("claude-haiku-5-5");

            var simple = new KikoJob<>("player", "给本服的开服公告写一句欢迎词", null);
            int[] recorded = {0};
            simple.startWork = () -> recorded[0]++;
            var welcome = KikoAgent.run(simple.prompt, "test", AI, tools, withCounts(req -> {
                calls[0]++;
                return answer("欢迎来主城集合！");
            }), new JsonArray(), simple, false);
            assert welcome.contains("主城") && calls[0] == 2 && recorded[0] == 1;

            // 工具调用轮伴随输出的阶段进展说明自动推送至 progressSink 并对连续重复内容去重
            var progressUpdates = new ArrayList<String>();
            var progressJob = new KikoJob<>("player", "盘点两座仓库", null);
            progressJob.progressSink = progressUpdates::add;
            int[] progressRound = {0};
            String finalReply = KikoAgent.run(progressJob.prompt, "test", AI, tools, withCounts(req -> switch (progressRound[0]++) {
                case 0 -> response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                    Map.of("type", "message", "content", List.of(Map.of("type", "output_text", "text", "东仓已查完，铁锭只剩 12 个，我去西仓再核对。"))),
                    Map.of("type", "function_call", "call_id", "p1", "name", "list_locations", "arguments", "{}")))));
                case 1 -> response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                    Map.of("type", "message", "content", List.of(Map.of("type", "output_text", "text", "东仓已查完，铁锭只剩 12 个，我去西仓再核对。"))),
                    Map.of("type", "function_call", "call_id", "p2", "name", "list_locations", "arguments", "{}")))));
                default -> answer("两座仓库均已核对完毕。");
            }), new JsonArray(), progressJob, false);
            assert finalReply.contains("核对完毕")
                && progressUpdates.equals(List.of("东仓已查完，铁锭只剩 12 个，我去西仓再核对。"));
            assert progressJob.formatInterruptedAnswer("请求失败：模拟中断").contains("东仓已查完，铁锭只剩 12 个");

            // 异常中断回执：聚合实际写操作（过滤只读查询、报错调用与 0 变动调用）
            var idleJob = new KikoJob<>("player", "空任务", null);
            idleJob.telemetry.recordTool("test", "read_warehouse", "ok", 2, "{}", "{\"items\":{\"minecraft:stone\":10}}");
            idleJob.telemetry.recordTool("test", "take_from_container", "error", 1, "{}", "{\"error\":\"太远\"}");
            idleJob.telemetry.recordTool("test", "put_into_container", "ok", 1, "{}", "{\"position\":[43,81,66],\"total_moved\":0,\"results\":[{\"item\":\"minecraft:white_dye\",\"moved\":0}]}");
            assert idleJob.formatInterruptedAnswer("请求失败：报错").equals("请求失败：报错");

            var writeJob = new KikoJob<>("player", "装满粉色潜影盒", null);
            writeJob.telemetry.recordTool("test", "kiko_walk_to", "ok", 10, "{}", "{\"status\":\"arrived\",\"player\":{\"position\":[41.2,78.0,67.8]}}");
            writeJob.telemetry.recordTool("test", "kiko_walk_to", "ok", 10, "{}", "{\"status\":\"arrived\",\"player\":{\"position\":[44.8,78.0,65.4]}}");
            writeJob.telemetry.recordTool("test", "take_from_container", "ok", 2, "{}", "{\"position\":[45,81,66],\"item\":\"minecraft:rose_bush\",\"moved\":500}");
            writeJob.telemetry.recordTool("test", "take_from_container", "ok", 2, "{}", "{\"position\":[45,81,66],\"item\":\"minecraft:rose_bush\",\"moved\":351}");
            writeJob.telemetry.recordTool("test", "craft_items", "ok", 5, "{}", "{\"result_item\":\"minecraft:pink_dye\",\"total_produced\":512,\"consumed\":{\"minecraft:red_dye\":256,\"minecraft:white_dye\":256}}");
            writeJob.telemetry.recordTool("test", "craft_items", "ok", 5, "{}", "{\"result_item\":\"minecraft:pink_dye\",\"total_produced\":256,\"consumed\":{\"minecraft:red_dye\":128,\"minecraft:white_dye\":128}}");
            writeJob.telemetry.recordTool("test", "shulker_box_transfer", "ok", 2, "{}", "{\"location\":\"container\",\"action\":\"put\",\"position\":[45,79,66],\"slot\":6,\"item\":\"minecraft:pink_dye\",\"moved\":512}");
            writeJob.telemetry.recordTool("test", "shulker_box_transfer", "ok", 2, "{}", "{\"location\":\"container\",\"action\":\"put\",\"position\":[45,79,66],\"slot\":6,\"item\":\"minecraft:pink_dye\",\"moved\":256}");
            writeJob.telemetry.withSource("worker:east").recordTool("test", "craft_items", "ok", 3, "{}", "{\"result_item\":\"minecraft:stick\",\"total_produced\":64,\"consumed\":{\"minecraft:oak_planks\":32}}");
            String writeSummary = writeJob.formatInterruptedAnswer("请求失败：模拟中断");
            assert writeSummary.contains("中断前的操作回执：")
                && writeSummary.contains("麦泽步行至 (44, 78, 65)") && !writeSummary.contains("(41, 78, 67)")
                && writeSummary.contains("从容器 (45, 81, 66) 取出 minecraft:rose_bush ×851")
                && writeSummary.contains("合成 minecraft:pink_dye ×768（消耗 minecraft:red_dye ×384、minecraft:white_dye ×384）")
                && writeSummary.contains("向容器 (45, 79, 66) 槽 6 潜影盒装入 minecraft:pink_dye ×768")
                && writeSummary.contains("[分身 east] 合成 minecraft:stick ×64（消耗 minecraft:oak_planks ×32）")
                && writeSummary.contains("继续操作前请先核实现场状态");

            // 空闲态接力续做时不向模型暴露 PROGRESS/QUEUE/CANCEL，幻觉触发时自动驳回重试
            var continueJob = new KikoJob<>("player", "你不是在运行合成红石粉的任务吗？继续创建刚刚的任务", null);
            int[] continueRecorded = {0}, continueRound = {0};
            continueJob.startWork = () -> continueRecorded[0]++;
            String continueReply = KikoAgent.run(continueJob.prompt, "test", AI, tools, withCounts(req -> {
                var payload = json(body(req));
                if (continueRound[0]++ == 0) {
                    String toolStr = payload.get("tools").toString();
                    assert !toolStr.contains("\"PROGRESS\"") && !toolStr.contains("\"QUEUE\"") && !toolStr.contains("\"CANCEL\"");
                    return control("PROGRESS", "", 0);
                }
                assert payload.get("input").toString().contains("空闲状态");
                return answer("上一轮合成红石粉中途停下了，我先核实背包里的红石块，马上接着装第二个潜影盒！");
            }), new JsonArray(), continueJob, false);
            assert continueJob.control == null && continueRecorded[0] == 1 && continueRound[0] == 2
                && continueReply.contains("接着装第二个潜影盒");

            String sysPrompt = KikoAgent.instructions("test");
            assert sysPrompt.contains("分清中途补话、问进度和取消")
                && sysPrompt.contains("新目标与旧目标冲突")
                && sysPrompt.contains("是怎么验证的")
                && sysPrompt.contains("不同意见")
                && sysPrompt.contains("不支持玩家手动切换或口头要求升档")
                && sysPrompt.contains("持续实时变化的多人世界")
                && sysPrompt.contains("省略了旧轮次的原始工具调用过程");

            // 携带非空历史消息的续聊轮次自动为当前用户消息补齐固定格式时间戳前缀
            var hist = new JsonArray();
            hist.add(OpenAi.JSON.toJsonTree(Map.of("role", "user", "content", "[11-24 16:42:31] 查仓库")));
            hist.add(OpenAi.JSON.toJsonTree(Map.of("role", "assistant", "content", "[11-24 16:42:55] 玫瑰丛 3456")));
            String[] seenUser = {""};
            KikoAgent.run("继续", "test", AI, tools, withCounts(req -> {
                var arr = json(body(req)).getAsJsonArray("input");
                seenUser[0] = arr.get(arr.size() - 1).getAsJsonObject().get("content").getAsString();
                return answer("已按最新状态继续");
            }), hist, null, false);
            assert seenUser[0].matches("\\[\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}] 继续") : seenUser[0];
        }
        for (var rejected : List.of(
            control("DELETE", "", 0),
            control("MODEL", "", 0),
            control("MODEL", "expert", 0),
            control("OFF_TOPIC", "", 0),
            control("SKILL_LIST", "", 0)
        )) {
            try {
                KikoIntent.whileBusy("测试无效控制动作", "查看历史", "", AI, req -> rejected);
                throw new AssertionError("Accepted invalid control intent");
            } catch (IOException invalid) {
                assert invalid.getMessage().contains("有效");
            }
        }
    }

    private static void checkCommandRequests(Path memory) throws Exception {
        var job = new KikoJob<>("player", "帮我跑一下 /list", null);
        var botTools = List.of("fake_player_spawn", "fake_player_despawn", "fake_player_move", "fake_player_walk_to",
            "fake_player_action", "fake_player_transfer");
        try (var tools = new KikoTools(memory, null, (name, args) -> Map.of(), false)) {
            var names = tools.definitions(job).stream().map(tool -> tool.get("name").getAsString()).toList();
            assert names.containsAll(List.of("read_chest", "get_player_info", "get_player_inventory", "get_world_info"));
            assert Collections.disjoint(names, botTools);
            for (String restricted : List.of("remember_location", "forget_location", "read_api_usage", "execute_command")) {
                assert !names.contains(restricted);
                assert tools.call(restricted, "{}").toString().contains("未注册");
            }
        }

        var dispatched = new ArrayList<String>();
        try (var tools = new KikoTools(memory, null, (name, args) -> {
            assert name.equals("execute_command");
            String command = args.get("command").getAsString();
            assert job.beginCommand(command);
            dispatched.add(command);
            return Map.of("feedback", List.of("在线玩家：Alex"), "results", List.of(Map.of("success", true, "value", 1)));
        })) {
            assert tools.definitions(null).stream().noneMatch(d -> d.get("name").getAsString().equals("execute_command"));
            var defs = tools.definitions(job);
            assert defs.stream().map(d -> d.get("name").getAsString()).toList().containsAll(botTools);
            var spawnProps = defs.stream().filter(d -> d.get("name").getAsString().equals("fake_player_spawn")).findFirst().orElseThrow()
                .getAsJsonObject("parameters").getAsJsonObject("properties");
            assert spawnProps.getAsJsonObject("name").get("description").getAsString().contains("不要自行添加");
            assert spawnProps.has("location") && spawnProps.has("dimension")
                && spawnProps.has("x") && spawnProps.has("y") && spawnProps.has("z");
            assert defs.stream().filter(d -> d.get("name").getAsString().equals("fake_player_despawn")).findFirst().orElseThrow()
                .getAsJsonObject("parameters").getAsJsonObject("properties").getAsJsonObject("name")
                .get("description").getAsString().contains("完整名称");
            assert KikoCarpet.Naming.apply("Iron", Map.of()).equals("Iron");
            assert KikoCarpet.Naming.apply("Iron", Map.of("fakePlayerPrefixName", "bot_", "fakePlayerSuffixName", "_fake")).equals("bot_Iron_fake");
            assert KikoCarpet.Naming.apply("BOT_Iron_FAKE", Map.of("fakePlayerPrefixName", "bot_", "fakePlayerSuffixName", "_fake")).equals("BOT_Iron_FAKE");
            assert KikoCarpet.Naming.apply("Iron", Map.of("fakePlayerPrefixName", "#none", "fakePlayerSuffixName", "#none")).equals("Iron");
            assert KikoCarpet.Naming.apply("Iron", Map.of("fakePlayerNamePrefix", "TIS_", "fakePlayerNameSuffix", "_bot")).equals("TIS_Iron_bot");
            assert KikoCarpet.Naming.apply("Iron", Map.of("fancyFakePlayerName", "bot")).equals("Iron_bot");
            assert KikoCarpet.Naming.apply("Iron", Map.of("fakePlayerNamePrefix", "BOT_", "fakePlayerPrefixName", "bot_")).equals("BOT_Iron");

            // 假人召唤位置解析：默认跟在麦泽身边、整数坐标自动居中 +0.5、保留精确小数坐标及非法输入拦截
            var defaultSpawn = KikoCarpet.SpawnTarget.parse(json("{\"name\":\"Afk\"}"));
            assert defaultSpawn.error() == null && !defaultSpawn.remote();
            var kikoSpawn = KikoCarpet.SpawnTarget.parse(json("{\"name\":\"Afk\",\"location\":\"kiko\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0}"));
            assert kikoSpawn.error() == null && !kikoSpawn.remote();
            var intSpawn = KikoCarpet.SpawnTarget.parse(json("{\"name\":\"Afk\",\"location\":\"coordinates\",\"dimension\":\"minecraft:the_nether\",\"x\":100,\"y\":128,\"z\":-10}"));
            assert intSpawn.error() == null && intSpawn.remote() && "minecraft:the_nether".equals(intSpawn.dimension())
                && intSpawn.x() == 100.5 && intSpawn.y() == 128.0 && intSpawn.z() == -9.5;
            var exactSpawn = KikoCarpet.SpawnTarget.parse(json("{\"name\":\"Afk\",\"location\":\"coordinates\",\"dimension\":\"\",\"x\":100.25,\"y\":64.5,\"z\":-10.75}"));
            assert exactSpawn.error() == null && exactSpawn.remote() && exactSpawn.dimension().isEmpty()
                && exactSpawn.x() == 100.25 && exactSpawn.y() == 64.5 && exactSpawn.z() == -10.75;
            assert KikoCarpet.SpawnTarget.parse(json("{\"location\":\"invalid\"}")).error() != null;
            assert KikoCarpet.SpawnTarget.parse(json("{\"location\":\"coordinates\",\"dimension\":\"minecraft:overworld\"}")).error() != null;

            assert result(tools.call("fake_player_spawn",
                "{\"name\":\"Afk\",\"location\":\"player\",\"dimension\":\"\",\"x\":0,\"y\":64,\"z\":0}", job)).has("error");
            assert result(tools.call("fake_player_spawn",
                "{\"name\":\"Afk\",\"location\":\"coordinates\",\"dimension\":\"minecraft:overworld\",\"x\":0,\"y\":9999,\"z\":0}", job)).has("error");
            assert result(tools.call("fake_player_transfer",
                "{\"name\":\"Bot\",\"direction\":\"take\",\"items\":[{\"item\":\"stone\",\"count\":0,\"slots\":[]}]}", job)).has("error");
            assert result(tools.call("fake_player_transfer",
                "{\"name\":\"Bot\",\"direction\":\"give\",\"items\":[{\"item\":\"\",\"count\":2,\"slots\":[-1]}]}", job)).has("error");
            assert result(tools.call("fake_player_walk_to",
                "{\"name\":\"Bot\",\"dimension\":\"\",\"x\":10,\"y\":64,\"z\":-5,\"range\":17,\"waypoints\":[]}", job)).has("error");
            var walkDef = defs.stream().filter(d -> d.get("name").getAsString().equals("fake_player_walk_to")).findFirst().orElseThrow()
                .getAsJsonObject("parameters").getAsJsonObject("properties");
            assert walkDef.has("dimension") && walkDef.has("range") && walkDef.has("waypoints");
            assert result(tools.call("execute_command", "{\"command\":\"/list\"}")).has("error");
            assert result(tools.call("execute_command", "{\"command\":42}", job)).has("error");
            int[] requests = {0};
            var transport = withCounts(req -> {
                var payload = json(body(req));
                assert payload.has("tools") && !payload.has("tool_choice");
                assert payload.get("model").getAsString().equals("selected-model");
                assert payload.get("tools").toString().contains("execute_command");
                if (++requests[0] == 1) {
                    return response(OpenAi.JSON.toJson(Map.of("status", "completed", "output", List.of(
                        Map.of("type", "function_call", "name", "execute_command", "call_id", "c1", "arguments", "{\"command\":\"/list\"}")))));
                }
                var input = payload.getAsJsonArray("input");
                var receipt = json(input.get(input.size() - 1).getAsJsonObject().get("output").getAsString());
                assert receipt.get("feedback").toString().contains("Alex");
                assert receipt.getAsJsonArray("results").get(0).getAsJsonObject().get("value").getAsInt() == 1;
                return answer("在线玩家有 Alex。");
            });
            assert KikoAgent.run(job.prompt, "selected-model", AI, tools, transport, new JsonArray(), job, false).contains("Alex");
            assert requests[0] == 2 && dispatched.equals(List.of("/list"));
            assert !job.beginCommand("list");
            var walking = new CompletableFuture<>();
            job.watchWalk(walking);
            assert job.steer("再查一次") && !job.beginCommand("/list");
            assert walking.isCancelled();
            job.watchWalk(null);
            assert job.drain().equals(List.of("再查一次")) && job.beginCommand("list");

            var explain = new KikoJob<>("player", "/list 是干什么的？", null);
            var reply = KikoAgent.run(explain.prompt, "selected-model", AI, tools, withCounts(req -> {
                assert json(body(req)).has("tools");
                return answer("这条命令显示在线玩家名单。");
            }), new JsonArray(), explain, false);
            assert reply.contains("在线玩家名单") && dispatched.size() == 1;
        }
    }

    private static void checkPrivateMessages(Path dir) throws Exception {
        String md = """
            ## 备料核对结果
            > 东仓已盘点完成
            - **铁锭**还差 `32` 个〔1〕
            - *红石粉*充足，~~旧清单~~已作废
            1. 查看 [麦泽词条](https://zh.minecraft.wiki/w/Kiko)
            2. 参考链接 https://zh.minecraft.wiki/w/Item_(entity)。
            ```
            /kiko queue
            ```
            """;
        var reply = KikoMessages.replyPanel(12L, "gpt-6-luna", 15L, md);
        String text = reply.getString();
        assert text.contains("✦ 麦泽  #12 · gpt-6-luna · 00:15") : text;
        assert text.contains("▍ 备料核对结果") && text.contains("▎ 东仓已盘点完成") : text;
        assert text.contains("• 铁锭还差 32 个") && !text.contains("〔1〕") && text.contains("• 红石粉充足，旧清单已作废") : text;
        assert text.contains("1. 查看 麦泽词条") && text.contains("https://zh.minecraft.wiki/w/Item_(entity)。") : text;
        assert text.contains("│ /kiko queue") && !text.contains("↳") : text;

        var urls = new ArrayList<String>();
        var boldTexts = new ArrayList<String>();
        var codeTexts = new ArrayList<String>();
        reply.visit((style, part) -> {
            if (style.getClickEvent() instanceof ClickEvent.OpenUrl openUrl) {
                urls.add(openUrl.uri().toString());
            }
            if (style.isBold() && !part.isBlank()) boldTexts.add(part);
            if (style.getColor() != null && style.getColor().getValue() == KikoMessages.CODE && !part.isBlank()) {
                codeTexts.add(part);
            }
            return Optional.empty();
        }, Style.EMPTY);
        assert urls.contains("https://zh.minecraft.wiki/w/Kiko") : urls;
        assert urls.contains("https://zh.minecraft.wiki/w/Item_(entity)") : urls;
        assert boldTexts.equals(List.of("备料核对结果", "铁锭")) : boldTexts;
        assert codeTexts.contains("32") && codeTexts.contains("/kiko queue") : codeTexts;

        // 公屏回复将多行 Markdown 合并为单条 Disguised 聊天消息（突破 256 字符上限不截断）
        var pubStructured = KikoMessages.publicReply(md);
        String pubStructuredText = pubStructured.getString();
        assert pubStructuredText.startsWith("\n▍ 备料核对结果") : pubStructuredText;
        assert pubStructuredText.contains("• 铁锭还差 32 个") && !pubStructuredText.contains("〔1〕") && !pubStructuredText.contains("↳") : pubStructuredText;
        var pubInline = KikoMessages.publicReply("养蜂分两步：\n1. 繁殖\n- 喂花即可");
        assert pubInline.getString().startsWith("养蜂分两步：\n  1. 繁殖\n  • 喂花即可") : pubInline.getString();
        var pubSingle = KikoMessages.publicReply("东仓还有 34 组铁锭。");
        assert pubSingle.getString().equals("东仓还有 34 组铁锭。") : pubSingle.getString();
        String longRaw = ("蜂巢收获前要在正下方放营火。\n".repeat(40)) + pubStructuredText;
        var longChatMsg = PlayerChatMessage.system(longRaw).withUnsignedContent(pubStructured);
        assert longRaw.length() > SharedConstants.MAX_CHAT_LENGTH;
        assert OutgoingChatMessage.create(longChatMsg) instanceof OutgoingChatMessage.Disguised;

        // 系统提示词禁止发送 Markdown 表格，且渲染器自动将残余表格展平为紧凑列表项
        assert KikoAgent.instructions("test").contains("严禁发送 Markdown 表格");
        String tableMd = """
            库存核对：
            | 物品 | 库存 | 缺口 |
            | :--- | :---: | ---: |
            | 铁锭 | `128` | 64 |
            | 红石粉 | 576 | 0 |
            """;
        String flattenedTable = KikoMessages.publicReply(tableMd).getString();
        assert !flattenedTable.contains("|") && !flattenedTable.contains("---") : flattenedTable;
        assert flattenedTable.contains("• 铁锭 — 库存：128 · 缺口：64")
            && flattenedTable.contains("• 红石粉 — 库存：576 · 缺口：0") : flattenedTable;

        // 进度、普通提示、错误与接单回执绝不向正文泄露加粗样式
        for (var plainMsg : List.of(
            KikoMessages.progressLine("第一个潜影盒已装入 **576** 个红石粉（占 9 格）"),
            KikoMessages.info("测试普通提示 128"),
            KikoMessages.error("测试错误提示 404"),
            KikoMessages.taskAccepted("合成 1728 个红石粉")
        )) {
            plainMsg.visit((st, part) -> {
                assert !st.isBold() : "Unexpected bold on '" + part + "' in " + plainMsg.getString();
                return Optional.empty();
            }, Style.EMPTY);
        }

        // KikoPlayer 虚拟连接初始化 Fabric PacketContext 键值以兼容 Polymer 区块数据包
        var dummyConn = new Connection(PacketFlow.SERVERBOUND);
        var dummyProfile = new GameProfile(KikoPlayer.ID, KikoPlayer.NAME);
        KikoPlayer.initPacketContext(dummyConn, null, dummyProfile);
        if (dummyConn instanceof PacketContextProvider ctxProvider) {
            try {
                var pktCtx = ctxProvider.getPacketContext();
                assert pktCtx.get(PacketContext.CONNECTION) == dummyConn;
                assert pktCtx.get(PacketContext.GAME_PROFILE) == dummyProfile;
            } catch (UnsupportedOperationException ignoredWithoutMixin) {
            }
        }

        var runBadge = KikoMessages.runBadge("取消", "/kiko cancel", KikoMessages.CORAL, "取消任务");
        var suggestBadge = KikoMessages.suggestBadge("删除", "/kiko delete 5", KikoMessages.CORAL, "删除对话");
        for (var badge : List.of(runBadge, suggestBadge)) {
            assert ClickEvent.CODEC
                .encodeStart(JsonOps.INSTANCE, badge.getStyle().getClickEvent())
                .isSuccess() : badge.getString();
        }

        // StyledChat / LuckPerms 渐变名称模板解析与虚拟乘客数据包编码
        var grName = KikoNameStyle.parseSimpleDisplayTemplate("<gr #80c270 #74c5d5>${name}</gr>", "Kiko", Style.EMPTY);
        assert grName != null && grName.getString().equals("Kiko") : grName;
        assert KikoNameStyle.hasCustomVisualStyle(grName, "Kiko");
        assert !KikoNameStyle.hasCustomVisualStyle(Component.literal("Kiko"), "Kiko");
        var charColors = new ArrayList<Integer>();
        grName.visit((st, part) -> {
            if (!part.isEmpty() && st.getColor() != null) charColors.add(st.getColor().getValue());
            return Optional.empty();
        }, Style.EMPTY);
        assert charColors.size() == 4 && charColors.getFirst() == 0x80C270 && charColors.getLast() == 0x74C5D5 : charColors;
        var interactiveGrName = grName.copy().withStyle(s -> s
            .withClickEvent(new ClickEvent.SuggestCommand("/msg Kiko "))
            .withInsertion("Kiko"));
        var strippedGrName = KikoNameStyle.stripInteractiveEvents(interactiveGrName);
        assert strippedGrName.getString().equals("Kiko");
        var strippedColors = new ArrayList<Integer>();
        strippedGrName.visit((st, part) -> {
            assert st.getClickEvent() == null && st.getHoverEvent() == null && st.getInsertion() == null;
            if (!part.isEmpty() && st.getColor() != null) strippedColors.add(st.getColor().getValue());
            return Optional.empty();
        }, Style.EMPTY);
        assert strippedColors.equals(charColors) : strippedColors;
        var shadowedName = Component.literal("Kiko").withStyle(Style.EMPTY.withShadowColor(0xAA112233));
        assert KikoNameStyle.hasCustomVisualStyle(shadowedName, "Kiko");
        var strippedShadow = KikoNameStyle.stripInteractiveEvents(shadowedName);
        var foundShadow = new ArrayList<Integer>();
        strippedShadow.visit((st, part) -> {
            if (!part.isEmpty() && st.getShadowColor() != null) foundShadow.add(st.getShadowColor());
            return Optional.empty();
        }, Style.EMPTY);
        assert foundShadow.equals(List.of(0xAA112233));
        var paxPacket = KikoNameStyle.createPassengersPacket(42, List.of(), 99);
        assert paxPacket.getVehicle() == 42 && Arrays.equals(paxPacket.getPassengers(), new int[]{99});

        // 历史会话与分页记录面板
        Path historyDb = dir.resolve("private-msg-chats.sqlite3");
        try (var h = new KikoHistory(historyDb)) {
            long c1 = h.active("u1", "Alex").id();
            for (int i = 1; i <= 7; i++) {
                long t = h.begin(c1, "问题" + i);
                h.finish(t, "问题" + i, "**回答" + i + "**");
            }
            assert h.select("u1", "Alex", 0);
            long c2 = h.active("u1", "Alex").id();
            var items = h.listItems("u1", "");
            assert items.size() == 2 && items.get(0).id() == c2 && items.get(0).active() && items.get(0).turnCount() == 0;
            assert items.get(1).id() == c1 && !items.get(1).active() && items.get(1).turnCount() == 7;

            var histPanel = KikoMessages.historyPanel(items, "", true).getString();
            assert histPanel.contains("恢复历史对话") && histPanel.contains("[当前]")
                && histPanel.contains("[恢复]") && histPanel.contains("(7 轮)") : histPanel;

            var page1 = h.transcriptPage(c1, 1);
            assert page1.totalPages() == 2 && page1.totalTurns() == 7 && page1.turns().size() == 5;
            assert page1.turns().getFirst().prompt().equals("问题3") && page1.turns().getLast().prompt().equals("问题7");
            var trans1 = KikoMessages.transcriptPanel(c1, page1).getString();
            assert trans1.contains("第 1 / 2 页 · 共 7 轮") && trans1.contains("[下一页 »]") && !trans1.contains("[« 上一页]") : trans1;

            var page2 = h.transcriptPage(c1, 2);
            assert page2.turns().size() == 2 && page2.turns().getFirst().prompt().equals("问题1");
            var trans2 = KikoMessages.transcriptPanel(c1, page2).getString();
            assert trans2.contains("[« 上一页]") && !trans2.contains("[下一页 »]") : trans2;

            var pageOut = KikoMessages.transcriptPanel(c1, h.transcriptPage(c1, 3)).getString();
            assert pageOut.contains("第 3 页没有记录") && pageOut.contains("[第 1 页]") : pageOut;
        } finally {
            Files.deleteIfExists(historyDb);
        }

        // 模型、上下文、待办队列与技能列表面板
        var modelPanel = KikoMessages.modelPanel(AI, "gpt-6-luna").getString();
        assert modelPanel.contains("模型配置") && modelPanel.contains("默认模型：test") && modelPanel.contains("当前任务：gpt-6-luna") : modelPanel;

        var ctxPanel = KikoMessages.contextPanel(5L, "test", AI, new KikoHistory.Counts(6, 2),
            "当前上下文占用", new ContextCompression.TokenCount(750, false), "").getString();
        assert ctxPanel.contains("75.0%") && ctxPanel.contains("[立即压缩]") && ctxPanel.contains("■") : ctxPanel;

        var skillPanel = KikoMessages.skillListPanel(SkillCatalog.inspectAll(null)).getString();
        assert skillPanel.contains("blueprint_lookup") && skillPanel.contains("[启用]") && skillPanel.contains("[↻ 重载]")
            && !skillPanel.contains("[删除]") : skillPanel;
        var customSkillPanel = KikoMessages.skillListPanel(List.of(
            new SkillCatalog.SkillDetail("custom_wand", "测试技能", "正文", false, false, true, 32L, 1000L, ""))).getString();
        assert customSkillPanel.contains("custom_wand") && customSkillPanel.contains("[删除]") : customSkillPanel;

        // 公屏提问与命令私聊通道在排队和插话接力中的独立保持
        var pubJob = new KikoJob<>("u1", "公屏提问", "src", KikoJob.Kind.QUESTION, true);
        assert pubJob.publicReply;
        assert pubJob.enqueue("命令排队", "src", KikoJob.Kind.QUESTION, false) == 1;
        assert pubJob.enqueue("公屏排队", "src", KikoJob.Kind.QUESTION, true) == 2;
        assert pubJob.steer("补充条件");
        var followUp = pubJob.next();
        assert followUp != null && followUp.publicReply && followUp.prompt.equals("补充条件");
        var queuedCmd = followUp.next();
        assert queuedCmd != null && !queuedCmd.publicReply && queuedCmd.prompt.equals("命令排队");
        var queuedPub = queuedCmd.next();
        assert queuedPub != null && queuedPub.publicReply && queuedPub.prompt.equals("公屏排队");
        assert queuedPub.next() == null;

        var queueAll = KikoMessages.queuePanel(List.of("查东仓", "查西仓"), 0).getString();
        assert queueAll.contains("#1 查东仓") && queueAll.contains("#2 查西仓") : queueAll;
        var queueOne = KikoMessages.queuePanel(List.of("查东仓", "查西仓"), 2).getString();
        assert queueOne.contains("第 2 / 2 项") && queueOne.contains("查西仓") : queueOne;

        // 长链路写任务多级上下文压缩：合并相邻只读摘要、剥离旧轮思考签名、折叠历史写批次
        var win = new TaskPreservingMessageWindow(new JsonArray());
        win.addUserMessage("装满三个潜影盒红石粉");
        for (int step = 1; step <= 3; step++) {
            int s = step;
            var readEx = new JsonArray();
            readEx.add(json("{\"type\":\"function_call\",\"name\":\"read_warehouse\",\"arguments\":\"{}\",\"call_id\":\"r" + s + "\"}"));
            readEx.add(json("{\"type\":\"function_call_output\",\"call_id\":\"r" + s + "\",\"output\":\"ok\"}"));
            win.addExchange(readEx, true, true);
            if (s >= 2) {
                assert win.summarizeOldestFinished(items -> ContextCompression.noteMessage("已汇总读步骤" + (s - 1)));
            }
        }
        long noteCountBeforeWrites = win.messages().asList().stream()
            .filter(e -> e.toString().contains("先前记录的摘要"))
            .count();
        assert noteCountBeforeWrites == 1 : "Expected merged single summary note, got " + noteCountBeforeWrites;

        for (int w = 1; w <= 3; w++) {
            var writeEx = new JsonArray();
            writeEx.add(json("{\"type\":\"reasoning\",\"anthropic_content\":[{\"type\":\"thinking\",\"thinking\":\""
                + "T".repeat(600) + w + "\",\"signature\":\"sig" + w + "\"},{\"type\":\"tool_use\",\"id\":\"w" + w
                + "\",\"name\":\"craft_items\",\"input\":{}}]}"));
            writeEx.add(json("{\"type\":\"function_call_output\",\"call_id\":\"w" + w + "\",\"output\":\"crafted-" + w + "\"}"));
            win.addExchange(writeEx, true, false);
        }
        assert win.summarizeOldestFinished(items -> ContextCompression.noteMessage("读步骤全部汇总"));
        assert !win.summarizeOldestFinished(items -> ContextCompression.noteMessage("不应命中"));

        assert win.stripOlderReasoning();
        assert !win.stripOlderReasoning();
        String afterStrip = win.messages().toString();
        assert !afterStrip.contains("sig1") && !afterStrip.contains("sig2") && afterStrip.contains("sig3");
        assert afterStrip.contains("crafted-1") && afterStrip.contains("crafted-2") && afterStrip.contains("crafted-3");

        assert win.summarizeOldestWriteBatch(items -> {
            String raw = items.toString();
            assert raw.contains("读步骤全部汇总") && raw.contains("crafted-1") && !raw.contains("crafted-3");
            return ContextCompression.noteMessage("已完成前两批红石粉合成装盒");
        });
        String afterWriteFold = win.messages().toString();
        assert afterWriteFold.contains("装满三个潜影盒红石粉")
            && afterWriteFold.contains("已完成前两批红石粉合成装盒")
            && !afterWriteFold.contains("crafted-1")
            && afterWriteFold.contains("crafted-3");
    }
}
