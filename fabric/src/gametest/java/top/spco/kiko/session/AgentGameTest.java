package top.spco.kiko.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.KikoService;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.config.KikoSettings;
import top.spco.kiko.web.KikoWebServer;
import top.spco.kiko.world.KikoWorld;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static top.spco.kiko.session.AgentStore.num;
import static top.spco.kiko.session.AgentStore.str;

/** 同一个服只有一个麦泽。串行测试真实后台工具、前台提取和主对话切换。 */
public final class AgentGameTest {
    private static final BlockPos BARREL = new BlockPos(2, 20, 33);
    private static final String PLACE = "x:2,y:20,z:33,";
    private static final String DIAMOND = "item:'diamond',count:30";
    private static final String GLASS = "item:'glass',count:64";
    private final CompletableFuture<Void> result = new CompletableFuture<>();
    private MinecraftServer server;
    private KikoConversations chats;
    private KikoPlayer bot;
    private Container barrel;

    @GameTest(maxTicks = 30000)
    public void regression(GameTestHelper helper) throws ReflectiveOperationException {
        if (System.getProperty("kiko.test.dir") == null) throw new IllegalStateException("Run via agentGameTest");
        server = helper.getLevel().getServer();
        var mod = FabricLoader.getInstance().getEntrypoints("server", DedicatedServerModInitializer.class)
            .stream().filter(KikoFabric.class::isInstance).findFirst().orElseThrow();
        var field = KikoFabric.class.getDeclaredField("chats");
        field.setAccessible(true);
        chats = (KikoConversations) field.get(mod);
        bot = KikoPlayer.online(server);
        check(bot != null, "Kiko did not join");
        bot.setGameMode(GameType.SURVIVAL);
        for (int z = 1; z <= 2; z++) {
            for (int x = -1; x <= 0; x++) bot.level().setChunkForced(x, z, true);
        }
        for (int z = 30; z <= 36; z++) {
            for (int x = -3; x <= 4; x++) {
                bot.level().setBlockAndUpdate(new BlockPos(x, 19, z), Blocks.STONE.defaultBlockState());
                bot.level().setBlockAndUpdate(new BlockPos(x, 25, z), Blocks.STONE.defaultBlockState());
            }
        }
        bot.setDeltaMovement(Vec3.ZERO);
        bot.teleportTo(.5, 20, 33.5);
        bot.getInventory().clearContent();
        bot.level().setBlockAndUpdate(BARREL, Blocks.BARREL.defaultBlockState());
        barrel = (Container) bot.level().getBlockEntity(BARREL);
        barrel.setItem(0, new ItemStack(Items.GLASS, 64));
        barrel.setItem(1, new ItemStack(Items.DIAMOND, 30));
        helper.runAfterDelay(15, () -> {
            Thread.ofVirtual().start(() -> {
                try (var model = new LoopbackModel(chats.configFile())) {
                    stock(model);
                    handoff(model);
                    lifecycle(helper, model);
                } catch (Throwable ex) {
                    ex.printStackTrace();
                    result.completeExceptionally(ex);
                    return;
                }
                result.complete(null);
            });
            poll(helper);
        });
    }

    private void poll(GameTestHelper helper) {
        if (result.isDone()) {
            result.join();
            helper.succeed();
        } else {
            // GameTest 使用加速时钟。给本机 HTTP 和任务工作线程运行机会。
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
            helper.runAfterDelay(1, () -> poll(helper));
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private <T> T onServer(Callable<T> action) throws Exception {
        var response = new CompletableFuture<T>();
        server.execute(() -> {
            try {
                response.complete(action.call());
            } catch (Throwable ex) {
                response.completeExceptionally(ex);
            }
        });
        return response.get(10, TimeUnit.SECONDS);
    }

    private void until(String label, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!onServer(condition)) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out: " + label);
            Thread.sleep(5);
        }
    }

    private static JsonObject args(String fields) {
        return JsonParser.parseString("{" + fields + "}").getAsJsonObject();
    }

    private void stock(LoopbackModel model) throws Exception {
        var db = chats.agent().store();
        var alice = new AgentStore.Actor("alice", "Alice", 1, 1, false);
        var task = db.call(alice, "create", args("title:'取货',goal:'两种材料',acceptance:'清点',offline:true"));
        long id = num(task, "id");
        model.tool("reserve_material", PLACE + GLASS);
        model.tool("reserve_material", PLACE + DIAMOND);
        model.tool("take_from_container", PLACE + "dimension:'',item:'glass',count:1,slots:[4]");
        confirmStock(model, "empty slot", 64, 30, "take_from_container",
            PLACE + "dimension:'',item:'glass',count:1,slots:[111]");
        confirmStock(model, "out of bounds", 64, 30, "take_from_container",
            PLACE + "dimension:'',item:'glass',count:1,slots:[]");
        confirmStock(model, "partial", 63, 30, "batch_take_from_container",
            PLACE + "dimension:'',items:[{item:'glass',count:5,slots:[]},{item:'diamond',count:2,slots:[]}]");
        confirmStock(model, "mixed batch", 58, 28, "task_checkpoint",
            "state:'paused',progress:'清点完毕',done:0,seconds:0,lesson:''");
        until("saved checkpoint", () -> str(db.call(alice, "task", args("id:" + id)), "state").equals("paused"));
    }

    private void confirmStock(LoopbackModel model, String label, int glass, int diamonds, String tool, String next)
        throws Exception {
        // 下一次模型请求意味着上一个真实世界工具已返回。把该请求留在队列中，先从另一个执行者的角度检查容器。
        var request = model.chat(label);
        onServer(() -> {
            var db = chats.agent().store();
            String resource = bot.level().dimension().identifier() + "/" + BARREL.toShortString();
            check(barrel.getItem(0).getCount() == glass, label + ": expected " + glass + " glass");
            check(barrel.getItem(1).getCount() == diamonds, label + ": expected " + diamonds + " diamonds");
            check(db.free(0, resource, "minecraft:glass", 64) == 64 - glass, label + ": incorrect reserved glass");
            check(db.free(0, resource, "minecraft:diamond", 30) == 30 - diamonds, label + ": incorrect reserved diamonds");
            Object response = AgentRuntime.world(bot.createCommandSourceStack(), bot, "take_from_container",
                args(PLACE + "dimension:'',item:'diamond',count:1,slots:[]"));
            check(response instanceof Map<?,?> map && map.containsKey("error") && barrel.getItem(1).getCount() == diamonds,
                label + ": another task took reserved stock " + response);
            System.out.printf("PASS stock %s · glass=%d diamond=%d · protected%n", label, glass, diamonds);
            return null;
        });
        request.call("stock_" + glass + "_" + label.replace(' ', '_'), tool, args(next).toString());
    }

    private void handoff(LoopbackModel model) throws Exception {
        String a = "把东站补到十组", b = "把西站补到十组", c = "独立的问题";
        onServer(() -> {
            var src = server.createCommandSourceStack();
            check(chats.message(src, a) == 1, "start A");
            check(chats.accept(src, KikoIntent.Action.ASK, b, 0) == 1, "enqueue B");
            for (String msg : List.of("进度如何", "现在改成五组", "取消刚才的任务", c)) {
                check(chats.message(src, msg) == 1 && chats.runningJob("console").prompt.equals(a), "queue during A");
            }
            return null;
        });
        var pending = model.intent(a, "进度如何");
        model.chat("A").reply("东站已完成");
        var active = model.chat("B");
        model.classify(pending, "PROGRESS");
        model.classify(model.intent(a, "现在改成五组"), "STEER");
        model.classify(model.intent(a, "取消刚才的任务"), "CANCEL");
        model.classify(model.intent(a, c), "ASK");
        until("all intents classified", () -> chats.liveJobs(server).stream()
            .noneMatch(j -> j.owner().equals("console") && j.inboxWaiting() != 0));
        onServer(() -> {
            var current = chats.runningJob("console");
            check(current != null && current.prompt.equals(b), "late cancel stopped B");
            check(current.drain().isEmpty(), "late guidance was delivered to B");
            check(current.queued().equals(List.of(c)), "independent question was lost: " + current.queued());
            return null;
        });
        active.reply("西站已完成");
        model.chat("C").reply("已回答独立请求");
        until("C completed", () -> chats.runningJob("console") == null);
        System.out.println("PASS inbox · PROGRESS/STEER/CANCEL stayed with A · B unchanged · ASK completed");
    }

    /** 用真实命令树和玩家列表核对权限、实体类型和真人在服时的停机保护。 */
    private void players(GameTestHelper helper, LoopbackModel model) throws Exception {
        var tester = onServer(() -> {
            var console = server.createCommandSourceStack();
            var dispatcher = server.getCommands().getDispatcher();
            var node = dispatcher.getRoot().getChild("kiko").getChild("autostop");
            check(node != null && node.canUse(console) && !node.canUse(console.withPermission(PermissionSet.NO_PERMISSIONS)),
                "autostop must use the server stop permission");
            check(!KikoWorld.isRealPlayer(bot), "Kiko counted as human");
            check(!KikoWorld.isRealPlayer(FakePlayer.get(bot.level())), "Fabric fake counted as human");
            var worker = KikoPlayer.spawnWorker(server, "Kiko_test", bot.level(), bot.position(), 0, 0);
            try { check(!KikoWorld.isRealPlayer(worker), "worker counted as human"); }
            finally { worker.leave(); }
            var player = helper.makeMockServerPlayerInLevel();
            check(KikoWorld.isRealPlayer(player) && server.getPlayerList().getPlayer(player.getUUID()) == player,
                "ordinary server player must prevent shutdown");
            dispatcher.execute("kiko autostop", console);
            return player;
        });
        int start = onServer(server::getTickCount);
        until("human holds autostop", () -> server.getTickCount() > start + 5);
        String owner = tester.getUUID().toString();
        var job = onServer(() -> {
            var source = tester.createCommandSourceStack();
            check(chats.message(source, "离线前发起的对话") == 1, "start last turn");
            check(chats.accept(source, KikoIntent.Action.ASK, "不要继续的待办", 0) == 1, "queue last turn");
            return chats.runningJob(owner);
        });
        var answer = model.chat("last player");
        int departed = onServer(() -> {
            tester.connection.onDisconnect(new DisconnectionDetails(Component.literal("test logout")));
            check(server.getPlayerList().getPlayer(tester.getUUID()) == null, "last player did not leave");
            check(job.finishingOffline() && job.queued().isEmpty() && chats.hasActiveWork(), "lost current turn on disconnect");
            var blocked = AgentRuntime.world(job, job.source, bot, "execute_command", args("command:'list'"));
            check(blocked instanceof Map<?,?> m && m.containsKey("error"), "retained offline command rights");
            return server.getTickCount();
        });
        until("finish current turn before shutdown", () -> server.getTickCount() > departed + 5);
        var rejoined = onServer(helper::makeMockServerPlayerInLevel);
        answer.reply("已经保存最后一轮");
        until("save last turn", () -> chats.runningJob(owner) == null);
        onServer(() -> {
            var dispatcher = server.getCommands().getDispatcher();
            dispatcher.execute("kiko autostop status", server.createCommandSourceStack());
            dispatcher.execute("kiko autostop off", server.createCommandSourceStack());
            check(chats.ensureHistory(server).transcript(job.chatId, 1).contains("已经保存最后一轮"), "missing last answer");
            rejoined.connection.onDisconnect(new DisconnectionDetails(Component.literal("test complete")));
            check(server.isRunning(), "server stopped with a human online");
            return null;
        });
        System.out.println("PASS autostop permission, human remains online, Kiko, worker and Fabric fake excluded");
        System.out.println("PASS last disconnect · persisted current turn, blocked commands, discarded backlog, rejoin and cancel");
    }

    /** 使用 Web 的真实保存路径切换配置，空闲、按需上线和常驻模式均在同一个服务实例内验证。 */
    private void lifecycle(GameTestHelper helper, LoopbackModel model) throws Exception {
        players(helper, model);
        var backendFactory = KikoService.class.getDeclaredMethod("createWebBackend", MinecraftServer.class, KikoConversations.class);
        backendFactory.setAccessible(true);
        var backend = (KikoWebServer.Backend) backendFactory.invoke(chats.service(), server, chats);
        var initial = backend.serviceSettings();
        var spawn = onServer(() -> new KikoSettings.Spawn(bot.level().dimension().identifier().toString(), .5, 20, 33.5, 0, 0));
        var lazy = new KikoSettings(true, spawn, initial.web(), initial.events(), true);
        check(backend.saveServiceSettings(initial, lazy) == null, "enable task-only mode");
        until("idle after hot reload", () -> KikoPlayer.online(server) == null);
        check(backend.liveSnapshot().serviceStatus().contains("待命"), "idle status");
        onServer(() -> {
            var src = server.createCommandSourceStack();
            check(chats.isServiceEnabled() && chats.service().setEnabled(src, true) == 1, "service should remain enabled");
            check(KikoPlayer.online(server) == null, "start in idle mode must not spawn");
            check(chats.message(src, "测前台任务") == 1, "start a foreground task");
            check(KikoPlayer.online(server) != null, "foreground did not request the player");
            return null;
        });
        var front = model.chat("foreground");
        var first = onServer(() -> KikoPlayer.online(server));
        var actor = AgentStore.Actor.web();
        var db = chats.agent().store();
        var task = db.call(actor, "create", args("title:'并行检查',goal:'后台检查',acceptance:'清点',offline:true"));
        var query = args("id:" + num(task, "id"));
        var back = model.chat("parallel background");
        front.reply("前台已完成");
        until("foreground finished", () -> chats.runningJob("console") == null);
        check(onServer(() -> first == KikoPlayer.online(server) && chats.hasActiveWork()),
            "first completed job released another job's player");
        String checkpoint = args("state:'paused',progress:'已核对',done:0,seconds:0,lesson:''").toString();
        back.call("pause_parallel", "task_checkpoint", checkpoint);
        until("idle after both jobs", () -> !chats.hasActiveWork() && KikoPlayer.online(server) == null);
        check(str(db.call(actor,"task",query), "state").equals("paused"), "paused job must stay paused");
        var later = onServer(() -> db.call(actor, "create",
            args("title:'唤醒检查',goal:'后台唤醒',acceptance:'清点',offline:true,seconds:10")));
        check(str(later, "state").equals("waiting"), "timer was not waiting");
        long due = num(later, "wake_tick");
        check(due - num(later, "game_tick") == 200, "10 game seconds must span 200 ticks");
        until("no idle respawn", () -> server.overworld().getGameTime() >= due - 90);
        check(onServer(() -> KikoPlayer.online(server) == null), "maintenance woke a future task");
        var wake = model.chat("background wake from idle");
        check(onServer(() -> server.overworld().getGameTime() >= due && KikoPlayer.online(server) != null),
            "timer logged in before its game tick or failed to wake");
        onServer(() -> {
            var player = KikoPlayer.online(server);
            player.teleportTo(2.5, 20, 31.5);
            player.getInventory().setItem(14, new ItemStack(Items.EMERALD, 7));
            return null;
        });
        wake.call("pause_wake", "task_checkpoint", checkpoint);
        until("idle after timed task", () -> !chats.hasActiveWork() && KikoPlayer.online(server) == null);
        idleChecks();
        check(backend.saveServiceSettings(lazy, initial) == null, "restore permanent mode");
        until("permanent mode online", () -> KikoPlayer.online(server) != null);
        System.out.println("PASS task-only lifecycle · hot reload, parallel work, idle, timer and persistent mode");
    }

    /** 复查等待条件时不应反复登录。检查两轮，核对待命位置、背包以及在线条件互不影响。 */
    private void idleChecks() throws Exception {
        var db = chats.agent().store();
        var actor = AgentStore.Actor.web();
        var idle = onServer(() -> chats.service().idlePlayer());
        check(idle != null && idle.items().get("minecraft:emerald") == 7, "missing idle inventory");
        var query = onServer(() -> {
            var task = db.call(actor, "create", args("title:'待命复查',goal:'等待',acceptance:'核对',offline:true"));
            var id = num(task, "id");
            var rule = args("conditions:[{type:'inventory',target:'Kiko',item:'emerald',value:7},"
                + "{type:'position',x:2,y:20,z:31,value:1},{type:'equipment',target:'head',item:'air'},"
                + "{type:'player_online',target:'Kiko'}]");
            rule.addProperty("id", id);
            rule.addProperty("version", num(task, "version"));
            db.call(actor, "condition", rule);
            return args("id:" + id);
        });
        long previous = 0;
        for (int round = 0; round < 2; round++) {
            long last = previous;
            until("idle measurement", () -> {
                var result = db.call(actor, "task", query).get("wait_result");
                return result != null && result.isJsonObject() && num(result.getAsJsonObject(), "at") > last;
            });
            var report = db.call(actor, "task", query).getAsJsonObject("wait_result");
            previous = num(report, "at");
            var readings = report.getAsJsonArray("observations");
            for (int i=0; i<4; i++) {
                String expected = i == 3 ? "FAIL" : "PASS";
                check(str(readings.get(i).getAsJsonObject(), "status").equals(expected), "idle observation " + readings.get(i));
            }
            check(onServer(() -> chats.service().idlePlayer() == idle && KikoPlayer.online(server) == null),
                "a waiting task logged in the player");
        }
        query.addProperty("version", num(db.call(actor, "task", query), "version"));
        db.call(actor, "cancel", query);
        System.out.println("PASS sleeping player checks · inventory, position, equipment, online without reconnecting");
    }
}
