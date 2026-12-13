package top.spco.kiko.world;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 方块状态属性提取、方块实体通用 NBT 脱敏截断与 {@code read_block_data} 严格 Schema 测试。
 */
public final class KikoBlockDataChecks {
    private KikoBlockDataChecks() {}

    public static void check(Path memory, KikoAiConfig ai) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        checkValidateRegion();
        checkBlockStateProperties();
        checkPackBlocks();
        checkSanitizeGenericNbt();
        checkToolSchema(memory, ai);
    }

    private static void checkValidateRegion() {
        // 仅扫描方块实体模式允许单轴最大跨度 128 格（含 128×128×128）
        assert KikoBlockData.Logic.validateRegion(0, 0, 0, 127, 127, 127, true) == null;
        assert KikoBlockData.Logic.validateRegion(0, 0, 0, 128, 0, 0, true) != null;

        // 全量方块状态扫描限制总体积不超过 32,768 格
        assert KikoBlockData.Logic.validateRegion(0, 0, 0, 31, 31, 31, false) == null;
        assert KikoBlockData.Logic.validateRegion(0, 0, 0, 32, 31, 31, false) != null;
    }

    private static void checkBlockStateProperties() {
        var repeater = Blocks.REPEATER.defaultBlockState()
            .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST)
            .setValue(BlockStateProperties.DELAY, 3)
            .setValue(BlockStateProperties.LOCKED, true)
            .setValue(BlockStateProperties.POWERED, false);
        var props = KikoBlockData.Logic.extractBlockStateProperties(repeater);
        assert props.get("facing").equals("east");
        assert props.get("delay").equals(3);
        assert props.get("locked").equals(Boolean.TRUE);
        assert props.get("powered").equals(Boolean.FALSE);

        var wallSign = Blocks.OAK_WALL_SIGN.defaultBlockState()
            .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH)
            .setValue(BlockStateProperties.WATERLOGGED, true);
        var signProps = KikoBlockData.Logic.extractBlockStateProperties(wallSign);
        assert signProps.get("facing").equals("north");
        assert signProps.get("waterlogged").equals(Boolean.TRUE);

        assert KikoBlockData.Logic.extractBlockStateProperties(Blocks.STONE.defaultBlockState()).isEmpty();
    }

    private static void checkPackBlocks() {
        var records = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 6; i++) {
            var row = new LinkedHashMap<String, Object>();
            row.put("position", List.of(i, 64, 0));
            row.put("block", i < 4 ? "minecraft:oak_wall_sign" : "minecraft:repeater");
            row.put("padding", "a".repeat(100));
            records.add(row);
        }

        var capped = result(KikoBlockData.Logic.packBlocks(records, 3, 18_000));
        assert capped.get("total_matched").getAsInt() == 6;
        assert capped.get("returned").getAsInt() == 3;
        assert capped.get("truncated").getAsBoolean();
        var counts = capped.getAsJsonObject("block_counts");
        assert counts.get("minecraft:oak_wall_sign").getAsInt() == 4;
        assert counts.get("minecraft:repeater").getAsInt() == 2;

        var prefix = result(KikoBlockData.Logic.packBlocks(records.subList(0, 3),
            Map.of("minecraft:oak_wall_sign", 4, "minecraft:repeater", 2), 6, 3, 18_000));
        assert capped.equals(prefix);

        var tight = result(KikoBlockData.Logic.packBlocks(records, 50, 420));
        assert tight.get("returned").getAsInt() >= 1 && tight.get("returned").getAsInt() < 6;
        assert tight.get("truncated").getAsBoolean();
    }

    private static void checkSanitizeGenericNbt() {
        // 1. 剥离坐标/ID、战利品表与密码锁，并在上锁或未开战利品表时隐藏容器内物品
        var lootTag = new CompoundTag();
        lootTag.putString("id", "minecraft:dispenser");
        lootTag.putInt("x", 10);
        lootTag.putInt("y", 64);
        lootTag.putInt("z", -5);
        lootTag.putString("LootTable", "minecraft:chests/simple_dungeon");
        lootTag.putLong("LootTableSeed", 12345L);
        var items = new ListTag();
        items.add(StringTag.valueOf("secret_diamond"));
        lootTag.put("Items", items);
        lootTag.putInt("CustomCounter", 7);

        var cleanedLoot = result(KikoBlockData.Logic.sanitizeGenericNbt(lootTag, 1000));
        assert cleanedLoot.get("loot_ungenerated").getAsBoolean();
        assert !cleanedLoot.has("LootTable") && !cleanedLoot.has("LootTableSeed");
        assert !cleanedLoot.has("Items") && !cleanedLoot.has("id") && !cleanedLoot.has("x");
        assert cleanedLoot.get("CustomCounter").getAsInt() == 7;

        // 2. 刷怪笼等嵌套结构原样保留，超大 NBT 在字符预算处安全截断
        var spawnerTag = new CompoundTag();
        spawnerTag.putShort("Delay", (short) 20);
        spawnerTag.putShort("SpawnRange", (short) 4);
        var spawnData = new CompoundTag();
        var entity = new CompoundTag();
        entity.putString("id", "minecraft:skeleton");
        spawnData.put("entity", entity);
        spawnerTag.put("SpawnData", spawnData);
        spawnerTag.put("UuidInts", new IntArrayTag(new int[]{1, 2, 3, 4}));

        var cleanedSpawner = result(KikoBlockData.Logic.sanitizeGenericNbt(spawnerTag, 1000));
        assert cleanedSpawner.get("Delay").getAsInt() == 20;
        assert cleanedSpawner.get("SpawnRange").getAsInt() == 4;
        assert cleanedSpawner.getAsJsonObject("SpawnData").getAsJsonObject("entity")
            .get("id").getAsString().equals("minecraft:skeleton");
        assert cleanedSpawner.get("UuidInts").getAsString().equals("<int[4]>");

        var hugeTag = new CompoundTag();
        for (int i = 0; i < 20; i++) {
            hugeTag.putString("field_" + String.format("%02d", i), "v".repeat(60));
        }
        var truncatedNbt = result(KikoBlockData.Logic.sanitizeGenericNbt(hugeTag, 250));
        assert truncatedNbt.get("_nbt_truncated").getAsBoolean();
    }

    private static void checkToolSchema(Path memory, KikoAiConfig ai) throws Exception {
        var recorded = new ArrayList<Map.Entry<String, JsonObject>>();
        for (boolean primary : List.of(true, false)) {
            recorded.clear();
            try (var tools = new KikoTools(memory, ai, (name, input) -> {
                recorded.add(Map.entry(name, input.deepCopy()));
                return Map.of("ok", true, "tool", name);
            }, primary)) {
                var def = tools.definitions(null).stream()
                    .filter(d -> d.get("name").getAsString().equals("read_block_data"))
                    .findFirst().orElse(null);
                assert def != null : "missing read_block_data when primary=" + primary;
                assert def.get("strict").getAsBoolean();
                assert def.get("description").getAsString().contains("优先使用专用工具");

                String validPositions = """
                    {"dimension": "", "mode": "positions", "positions": [{"x": 10, "y": 64, "z": -5}], "x1": 0, "y1": 0, "z1": 0, "x2": 0, "y2": 0, "z2": 0, "only_block_entities": false, "filter_blocks": [], "limit": 50}
                    """;
                assert result(tools.call("read_block_data", validPositions)).get("ok").getAsBoolean();
                assert recorded.size() == 1 && recorded.getLast().getKey().equals("read_block_data");

                String validRegionBe = """
                    {"dimension": "minecraft:overworld", "mode": "region", "positions": [], "x1": 0, "y1": 60, "z1": 0, "x2": 32, "y2": 80, "z2": 32, "only_block_entities": true, "filter_blocks": ["minecraft:oak_wall_sign"], "limit": 100}
                    """;
                assert result(tools.call("read_block_data", validRegionBe)).get("ok").getAsBoolean();
                assert recorded.size() == 2;

                int beforeInvalid = recorded.size();
                assert result(tools.call("read_block_data", validPositions.replace("\"positions\"", "\"single\""))).has("error");
                assert result(tools.call("read_block_data", validPositions.replace("\"limit\": 50", "\"limit\": 0"))).has("error");
                assert result(tools.call("read_block_data", validPositions.replace("\"limit\": 50", "\"limit\": 151"))).has("error");
                assert result(tools.call("read_block_data", validPositions.replace("\"x\": 10", "\"x\": 10.5"))).has("error");
                assert result(tools.call("read_block_data", validRegionBe.replace("true", "\"true\""))).has("error");
                assert result(tools.call("read_block_data", validPositions.replace("\"limit\": 50", "\"limit\": 50, \"extra\": 1"))).has("error");
                assert recorded.size() == beforeInvalid;
            }
        }
    }

    private static JsonObject result(Object value) {
        return OpenAi.JSON.toJsonTree(value).getAsJsonObject();
    }
}
