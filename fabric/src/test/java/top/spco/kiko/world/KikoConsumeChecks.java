package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.world.KikoLogisticsChecks.stack1;
import static top.spco.kiko.world.KikoLogisticsChecks.stack64;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Consumables;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class KikoConsumeChecks {
    private static final String TOOL = "consume_item";

    private KikoConsumeChecks() {}

    public static void check(Path memory) throws Exception {
        for (int slot = -1; slot <= 42; slot++) {
            assert KikoConsume.validSlot(slot) == ((slot >= 0 && slot <= 35) || slot == 40);
        }
        assert KikoConsume.consumable(ItemStack.EMPTY) == null;
        assert KikoConsume.consumable(stack64(Items.STONE, 1)) == null;
        var bread = stack64(Items.BREAD, 3);
        bread.set(DataComponents.CONSUMABLE, Consumables.DEFAULT_FOOD);
        assert KikoConsume.consumable(bread) == Consumables.DEFAULT_FOOD;
        for (var item : List.of(Items.POTION, Items.SPLASH_POTION, Items.LINGERING_POTION)) {
            var potion = stack1(item, 1);
            potion.set(DataComponents.CONSUMABLE, Consumables.DEFAULT_DRINK);
            assert (KikoConsume.consumable(potion) != null) == (item == Items.POTION);
        }

        assert KikoEntityLease.requiresBodyLease(TOOL);
        assert !KikoAgent.isReadOnlyTool(TOOL) && !KikoTools.isCoreTool(TOOL);
        var job = new KikoJob<>("player", "喝夜视药水", null);
        String args = "{\"item\":\"minecraft:potion\",\"slot\":40}";
        KikoTools.LiveTool live = (name, input) -> Map.of("tool", name, "slot", input.get("slot"));
        try (var primary = new KikoTools(memory, AI, live, true);
             var worker = KikoTools.forWorker(memory, AI, live, SkillCatalog.load(null), "Kiko_eat");
             var research = new KikoTools(memory, AI, live, false)) {
            assert result(primary.call("enable_toolset", "{\"toolsets\":[\"logistics_action\"]}"))
                .getAsJsonArray("available_tools").toString().contains(TOOL);
            for (var tools : List.of(primary, worker)) {
                assert tools.activeDefinitions(job).stream().anyMatch(d ->
                    TOOL.equals(d.get("name").getAsString()) && d.get("strict").getAsBoolean());
                assert result(tools.call(TOOL, args)).get("slot").getAsInt() == 40;
                for (String invalid : List.of("-1", "41", "1.5", "null", "1,\"player\":\"Alex\"")) {
                    assert result(tools.call(TOOL, args.replace("40", invalid))).has("error");
                }
                assert result(tools.call(TOOL, "{\"slot\":1}")).has("error");
            }
            assert result(research.call(TOOL, args)).has("error");
        }
        job.telemetry.recordTool("test", TOOL, "ok", 1, args, "{\"status\":\"interrupted\"}");
        assert !job.formatInterruptedAnswer("中断").contains("喝下");
        job.telemetry.recordTool("test", TOOL, "ok", 1, args, """
            {"status":"consumed","action":"drink","before":{"item":"minecraft:potion","potion":"minecraft:night_vision"}}
            """);
        assert job.formatInterruptedAnswer("中断").contains("喝下 minecraft:potion（minecraft:night_vision）");
    }
}
