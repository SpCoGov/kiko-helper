package top.spco.kiko.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.KikoIntent;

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
}
