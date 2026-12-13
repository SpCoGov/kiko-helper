package top.spco.kiko.world;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 周边实体距离排序、批量实体详情预算截断与物品栈摘要格式化测试。
 */
public final class KikoEntitiesChecks {
    private static final DataComponentMap STACK_64 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 64).build();
    private static final DataComponentMap STACK_1 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 1).build();

    private KikoEntitiesChecks() {}

    public static void check(Path memory, KikoAiConfig ai) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        checkParseUuids();
        checkFormatNearby();
        checkPackBatch();
        checkSummarizeItemStack();
        checkToolSchemas(memory, ai);
    }

    private static void checkParseUuids() {
        String u1 = "11111111-1111-1111-1111-111111111111";
        String u2 = "22222222-2222-2222-2222-222222222222";
        var parsed = KikoEntities.Logic.parseUuids(List.of(
            " " + u1.toUpperCase() + " ",
            u2,
            u1, // 重复项自动去重
            "not-a-uuid",
            ""
        ));
        assert parsed.valid().equals(List.of(UUID.fromString(u1), UUID.fromString(u2)));
        assert parsed.invalid().equals(List.of("not-a-uuid", ""));
    }

    private static void checkFormatNearby() {
        var entries = List.of(
            new KikoEntities.Logic.NearbyEntry("u-far", "minecraft:zombie", 15.126, 64.0, -3.456, 15.5, null),
            new KikoEntities.Logic.NearbyEntry("u-mid-b", "minecraft:villager", 5.0, 64.0, 0.0, 5.0, "老铁匠"),
            new KikoEntities.Logic.NearbyEntry("u-near", "minecraft:item", 1.25, 64.5, 0.5, 1.35, null),
            new KikoEntities.Logic.NearbyEntry("u-mid-a", "minecraft:cow", 5.0, 64.0, 0.0, 5.0, null),
            new KikoEntities.Logic.NearbyEntry("u-v2", "minecraft:villager", 8.0, 64.0, 0.0, 8.0, null)
        );

        // 1. 按距离升序与类型名打破平局，且受 limit=3 截断时 type_counts 仍反映全量匹配分布
        var capped = result(KikoEntities.Logic.formatNearby(
            "minecraft:overworld", "kiko", "Kiko", 0.5, 64.0, 0.5, 32.0, 3, 18_000, entries));
        assert capped.get("dimension").getAsString().equals("minecraft:overworld");
        assert capped.get("center").getAsString().equals("kiko");
        assert capped.get("anchor").getAsString().equals("Kiko");
        assert capped.get("total_matched").getAsInt() == 5;
        assert capped.get("returned").getAsInt() == 3;
        assert capped.get("truncated").getAsBoolean();

        var counts = capped.getAsJsonObject("type_counts");
        assert counts.get("minecraft:villager").getAsInt() == 2;
        assert counts.get("minecraft:zombie").getAsInt() == 1;
        assert counts.get("minecraft:item").getAsInt() == 1;
        assert counts.get("minecraft:cow").getAsInt() == 1;

        var list = capped.getAsJsonArray("entities");
        assert list.size() == 3;
        assert list.get(0).getAsJsonObject().get("uuid").getAsString().equals("u-near");
        assert list.get(0).getAsJsonObject().get("id").getAsString().equals("minecraft:item");
        assert list.get(0).getAsJsonObject().getAsJsonArray("position").size() == 3;
        assert list.get(1).getAsJsonObject().get("uuid").getAsString().equals("u-mid-a"); // 同距离 5.0 下 cow 排在 villager 之前
        assert list.get(2).getAsJsonObject().get("uuid").getAsString().equals("u-mid-b");
        assert list.get(2).getAsJsonObject().get("name").getAsString().equals("老铁匠");

        // 2. 无截断全量输出不携带 truncated 与 anchor 字段
        var full = result(KikoEntities.Logic.formatNearby(
            "minecraft:the_nether", "coords", null, 10.5, 70.5, -5.5, 16.0, 50, 18_000, entries));
        assert full.get("returned").getAsInt() == 5 && !full.has("truncated") && !full.has("anchor");

        // 3. 字符预算紧缩时至少保留 1 条记录并标记 truncated=true
        var budgetTight = result(KikoEntities.Logic.formatNearby(
            "minecraft:overworld", "kiko", "Kiko", 0.0, 64.0, 0.0, 32.0, 50, 350, entries));
        assert budgetTight.get("returned").getAsInt() >= 1 && budgetTight.get("returned").getAsInt() < 5;
        assert budgetTight.get("truncated").getAsBoolean();
    }

    private static void checkPackBatch() {
        var found = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 5; i++) {
            var e = new LinkedHashMap<String, Object>();
            e.put("uuid", "00000000-0000-0000-0000-00000000000" + i);
            e.put("id", "minecraft:villager");
            e.put("padding", "x".repeat(120));
            found.add(e);
        }

        // 完整批量打包并记录未找到与格式错误的 UUID
        var full = result(KikoEntities.Logic.packBatch(
            7, found, List.of("missing-uuid"), List.of("bad-uuid"), 18_000));
        assert full.get("requested").getAsInt() == 7;
        assert full.get("found").getAsInt() == 5;
        assert full.get("returned").getAsInt() == 5;
        assert !full.has("truncated");
        assert full.getAsJsonArray("not_found").get(0).getAsString().equals("missing-uuid");
        assert full.getAsJsonArray("invalid_uuids").get(0).getAsString().equals("bad-uuid");

        // 超出字符预算时至少保留 1 项并列出 omitted_uuids
        var tight = result(KikoEntities.Logic.packBatch(5, found, List.of(), List.of(), 450));
        assert tight.get("truncated").getAsBoolean();
        int returned = tight.get("returned").getAsInt();
        int omitted = tight.getAsJsonArray("omitted_uuids").size();
        assert returned >= 1 && omitted >= 1 && returned + omitted == 5;
    }

    private static void checkSummarizeItemStack() {
        var iron = new ItemStack(Holder.direct(Items.IRON_INGOT, STACK_64), 16);
        iron.set(DataComponents.CUSTOM_NAME, Component.literal("精铁"));
        var ironInfo = result(KikoEntities.Logic.summarizeItemStack(iron));
        assert ironInfo.get("id").getAsString().equals("minecraft:iron_ingot");
        assert ironInfo.get("count").getAsInt() == 16;
        assert ironInfo.get("custom_name").getAsString().equals("精铁");
        assert !ironInfo.has("nested_items");

        var shulker = new ItemStack(Holder.direct(Items.SHULKER_BOX, STACK_1), 1);
        shulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
            new ItemStack(Holder.direct(Items.DIAMOND, STACK_64), 12),
            new ItemStack(Holder.direct(Items.IRON_INGOT, STACK_64), 32)
        )));
        var shulkerInfo = result(KikoEntities.Logic.summarizeItemStack(shulker));
        assert shulkerInfo.get("id").getAsString().equals("minecraft:shulker_box");
        assert shulkerInfo.getAsJsonObject("nested_items").get("minecraft:diamond").getAsInt() == 12;
        assert shulkerInfo.getAsJsonObject("nested_items").get("minecraft:iron_ingot").getAsInt() == 32;
    }

    private static void checkToolSchemas(Path memory, KikoAiConfig ai) throws Exception {
        var recorded = new ArrayList<Map.Entry<String, JsonObject>>();
        // 主代理与只读子代理均开放 list_nearby_entities 和 get_entities_info 两项只读工具
        for (boolean primary : List.of(true, false)) {
            recorded.clear();
            try (var tools = new KikoTools(memory, ai, (name, input) -> {
                recorded.add(Map.entry(name, input.deepCopy()));
                return Map.of("ok", true, "tool", name);
            }, primary)) {
                var defs = tools.definitions(null);
                for (String name : List.of("list_nearby_entities", "get_entities_info")) {
                    var def = defs.stream()
                        .filter(d -> d.get("name").getAsString().equals(name))
                        .findFirst().orElse(null);
                    assert def != null : "missing tool " + name + " when primary=" + primary;
                    assert def.get("strict").getAsBoolean();
                }

                String validNearby = """
                    {"center": "kiko", "player": "", "dimension": "", "x": 0, "y": 0, "z": 0, "radius": 32.5, "filter_ids": ["minecraft:villager"], "limit": 50}
                    """;
                assert result(tools.call("list_nearby_entities", validNearby)).get("ok").getAsBoolean();
                assert recorded.size() == 1 && recorded.getLast().getKey().equals("list_nearby_entities");

                String validCoords = """
                    {"center": "coords", "player": "", "dimension": "minecraft:overworld", "x": 10, "y": 64, "z": -5, "radius": 16, "filter_ids": [], "limit": 100}
                    """;
                assert result(tools.call("list_nearby_entities", validCoords)).get("ok").getAsBoolean();

                String validInfo = """
                    {"dimension": "", "uuids": ["11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222"]}
                    """;
                assert result(tools.call("get_entities_info", validInfo)).get("ok").getAsBoolean();
                assert recorded.size() == 3 && recorded.getLast().getKey().equals("get_entities_info");

                int beforeInvalid = recorded.size();
                // 非法枚举、半径越界、条数越界、小数坐标及缺失/多余字段均在进入回调前拦截
                assert result(tools.call("list_nearby_entities", validNearby.replace("\"kiko\"", "\"world\""))).has("error");
                assert result(tools.call("list_nearby_entities", validNearby.replace("32.5", "0"))).has("error");
                assert result(tools.call("list_nearby_entities", validNearby.replace("32.5", "129"))).has("error");
                assert result(tools.call("list_nearby_entities", validNearby.replace("\"limit\": 50", "\"limit\": 0"))).has("error");
                assert result(tools.call("list_nearby_entities", validNearby.replace("\"limit\": 50", "\"limit\": 151"))).has("error");
                assert result(tools.call("list_nearby_entities", validCoords.replace("\"x\": 10", "\"x\": 10.5"))).has("error");
                assert result(tools.call("list_nearby_entities", validNearby.replace("\"limit\": 50", "\"limit\": 50, \"extra\": 1"))).has("error");
                assert result(tools.call("get_entities_info", "{\"uuids\": []}")).has("error");
                assert result(tools.call("get_entities_info", "{\"dimension\": \"\", \"uuids\": \"abc\"}")).has("error");

                assert recorded.size() == beforeInvalid;
            }
        }
    }

    private static JsonObject result(Object value) {
        return OpenAi.JSON.toJsonTree(value).getAsJsonObject();
    }
}
