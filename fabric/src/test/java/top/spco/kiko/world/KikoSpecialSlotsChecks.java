package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.world.KikoLogisticsChecks.named;
import static top.spco.kiko.world.KikoLogisticsChecks.stack1;
import static top.spco.kiko.world.KikoLogisticsChecks.stack64;

import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class KikoSpecialSlotsChecks {
    private static final String TOOL = "manage_special_slot";

    private KikoSpecialSlotsChecks() {}

    public static void check(Path memory) throws Exception {
        checkTransfers();
        assert KikoEntityLease.requiresBodyLease(TOOL);
        assert !KikoAgent.isReadOnlyTool(TOOL) && !KikoTools.isCoreTool(TOOL);
        var job = new KikoJob<>("player", "整理装备", null);
        String put = """
            {"action":"put","slot":"head","inventory_slot":35}
            """;
        String swap = """
            {"action":"swap_hands","slot":"offhand","inventory_slot":-1}
            """;
        KikoTools.LiveTool live = (name, args) -> Map.of("tool", name, "slot", args.get("slot"));
        try (var primary = new KikoTools(memory, AI, live, true);
             var worker = KikoTools.forWorker(memory, AI, live, SkillCatalog.load(null), "Kiko_build");
             var research = new KikoTools(memory, AI, live, false)) {
            assert result(primary.call("enable_toolset", "{\"toolsets\":[\"logistics_action\"]}"))
                .getAsJsonArray("available_tools").toString().contains(TOOL);
            for (var tools : List.of(primary, worker)) {
                assert tools.activeDefinitions(job).stream().anyMatch(d ->
                    TOOL.equals(d.get("name").getAsString()) && d.get("strict").getAsBoolean());
                for (var slot : List.of("head", "chest", "legs", "feet", "offhand")) {
                    assert slot.equals(result(tools.call(TOOL, put.replace("head", slot))).get("slot").getAsString());
                }
                assert result(tools.call(TOOL, swap)).get("tool").getAsString().equals(TOOL);
                for (var invalid : List.of(put.replace("head", "mainhand"), put.replace("put", "set"),
                        put.replace("35", "36"), put.replace("35", "40"), put.replace("35", "-2"),
                        put.replace("35", "1.2"), put.replace("35", "1,\"player\":\"Alex\""))) {
                    assert result(tools.call(TOOL, invalid)).has("error") : invalid;
                }
            }
            assert result(research.call(TOOL, put)).has("error");
        }
        job.telemetry.recordTool("test", TOOL, "ok", 1, put,
            "{\"action\":\"put\",\"slot\":\"head\",\"before\":{},\"after\":{\"item\":\"minecraft:iron_helmet\",\"count\":1}}");
        assert job.formatInterruptedAnswer("中断").contains("minecraft:iron_helmet ×1 放入头部栏");
    }

    private static void checkTransfers() {
        var inv = new SimpleContainer(41);
        var storage = new Slot[36];
        for (int i = 0; i < storage.length; i++) storage[i] = new Slot(inv, i, 0, 0);
        // 用槽位的判定开关模拟原版拒绝放入或取出，确保替换同样受限。
        var head = new Slot(inv, 39, 0, 0) {
            boolean place = false;
            boolean pickup = false;
            @Override public int getMaxStackSize() { return 1; }
            @Override public boolean mayPlace(ItemStack stack) { return place; }
            @Override public boolean mayPickup(Player player) { return pickup; }
        };
        var helmet = named(stack1(Items.IRON_HELMET, 1), "原头盔");
        inv.setItem(35, helmet.copy());
        assert KikoSpecialSlots.transfer(null, head, storage, true, 35) != null;
        assert head.getItem().isEmpty() && ItemStack.matches(helmet, inv.getItem(35));
        head.place = true;
        assert KikoSpecialSlots.transfer(null, head, storage, true, 35) == null;
        assert ItemStack.matches(head.getItem(), helmet) && inv.getItem(35).isEmpty();
        inv.setItem(0, stack64(Items.CARVED_PUMPKIN, 3));
        assert KikoSpecialSlots.transfer(null, head, storage, false, -1) != null;
        assert KikoSpecialSlots.transfer(null, head, storage, true, 0) != null;
        assert inv.getItem(0).getCount() == 3 && ItemStack.matches(head.getItem(), helmet);

        head.pickup = true;
        for (int i = 1; i < 36; i++) inv.setItem(i, stack64(Items.STONE, 64));
        assert KikoSpecialSlots.transfer(null, head, storage, true, 0) != null;
        assert inv.getItem(0).getCount() == 3 && ItemStack.matches(head.getItem(), helmet);
        inv.setItem(5, ItemStack.EMPTY);
        assert KikoSpecialSlots.transfer(null, head, storage, true, 0) == null;
        assert head.getItem().getCount() == 1 && inv.getItem(0).getCount() == 2 && ItemStack.matches(inv.getItem(5), helmet);
        assert KikoSpecialSlots.transfer(null, head, storage, false, 5) != null;
        assert KikoSpecialSlots.transfer(null, head, storage, false, -1) == null;
        assert head.getItem().isEmpty() && inv.getItem(0).getCount() == 3;

        var off = new Slot(inv, 40, 0, 0);
        inv.setItem(40, stack64(Items.STONE, 10));
        inv.setItem(2, stack64(Items.STONE, 60));
        assert KikoSpecialSlots.transfer(null, off, storage, false, -1) != null;
        assert inv.getItem(2).getCount() == 60 && off.getItem().getCount() == 10;
        inv.setItem(3, stack64(Items.STONE, 58));
        assert KikoSpecialSlots.transfer(null, off, storage, false, -1) == null;
        assert inv.getItem(2).getCount() == 64 && inv.getItem(3).getCount() == 64 && off.getItem().isEmpty();
        assert KikoSpecialSlots.transfer(null, off, storage, true, 3) == null;
        assert KikoSpecialSlots.transfer(null, off, storage, true, 5) == null;
        assert ItemStack.matches(helmet, off.getItem()) && inv.getItem(5).getCount() == 64;
        for (int bad : new int[]{-1, 36, 39, 40}) {
            assert KikoSpecialSlots.transfer(null, off, storage, true, bad) != null;
        }
    }
}
