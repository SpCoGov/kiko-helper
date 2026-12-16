package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.result;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.world.KikoContainerOps.Ops.ItemRequest;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.Vec3;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 投影缺料统计、区域方块扫描、容器汇总与潜影盒物品直接读写测试。
 */
public final class KikoWorldScanChecks {
    private KikoWorldScanChecks() {}

    public static void check(Path memory) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        checkMissingMaterials(memory);
        checkSchematicInfo(memory);
        checkSchematicBlocks(memory);
        KikoSchematicChecks.check(memory);
        checkReadBlocks(memory);
    }

    private static void checkMissingMaterials(Path memory) throws Exception {
        var air = Blocks.AIR.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        var slab = Blocks.STONE_SLAB.defaultBlockState().setValue(BlockStateProperties.SLAB_TYPE, SlabType.DOUBLE);
        var torch = Blocks.WALL_TORCH.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        var dirt = Blocks.DIRT.defaultBlockState();
        var palette = new ListTag();
        for (var state : List.of(air, stone, slab, torch, dirt)) {
            var current = NbtUtils.writeBlockState(state);
            var legacy = new CompoundTag();
            legacy.put("Name", current.get("id"));
            if (current.contains("properties")) legacy.put("Properties", current.get("properties"));
            palette.add(legacy);
        }
        var region = new CompoundTag();
        region.put("Position", schematicVector(0, 0, 0));
        region.put("Size", schematicVector(-22, 1, 1));
        region.put("BlockStatePalette", palette);
        // 最后一个 3 位调色板索引跨越 64 位长整型边界
        region.putLongArray("BlockStates", new long[]{1 | (2L << 3) | (3L << 6), 2});
        var regions = new CompoundTag();
        regions.put("Main", region);
        var schematic = new CompoundTag();
        schematic.putInt("Version", 7);
        schematic.putInt("MinecraftDataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        schematic.put("Regions", regions);

        var placement = new KikoSchematics.Transform(new BlockPos(100, 64, 200), Mirror.NONE, Rotation.CLOCKWISE_90);
        var moved = new KikoSchematics.Transform(new BlockPos(3, 0, 4), Mirror.FRONT_BACK, Rotation.NONE);
        var blocks = KikoSchematics.decode(schematic, placement, Map.of("Main", moved));
        var torchPos = new BlockPos(96, 64, 184);
        assert blocks.equals(Map.of(new BlockPos(96, 64, 182), stone, new BlockPos(96, 64, 183), slab, torchPos,
            torch.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST), new BlockPos(96, 64, 203), dirt));
        var actual = Map.of(new BlockPos(96, 64, 182), stone, torchPos, torch);
        var materials = new TreeMap<String, Integer>();
        var multipart = new HashSet<KikoSchematics.Multipart>();
        blocks.forEach((pos, state) -> KikoSchematics.countMissing(pos, state, actual.getOrDefault(pos, air), multipart, materials));
        var door = Blocks.OAK_DOOR.defaultBlockState();
        KikoSchematics.countMissing(BlockPos.ZERO, door, air, multipart, materials);
        KikoSchematics.countMissing(BlockPos.ZERO.above(), door.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER),
            air, multipart, materials);
        assert materials.equals(Map.of("minecraft:dirt", 1, "minecraft:stone_slab", 2, "minecraft:torch", 1, "minecraft:oak_door", 1));

        String args = "{\"placement_id\":\"123e4567-e89b-12d3-a456-426614174000\"}";
        try (var tools = new KikoTools(memory, AI, (name, input) -> {
            assert name.equals("get_missing_materials") && input.equals(json(args));
            return materials;
        }, false)) {
            assert result(tools.call("get_missing_materials", args)).equals(OpenAi.JSON.toJsonTree(materials));
        }
    }

    private static void checkSchematicInfo(Path memory) throws Exception {
        var palette = new ListTag();
        for (var block : List.of(Blocks.AIR, Blocks.STONE, Blocks.STRUCTURE_VOID)) {
            palette.add(NbtUtils.writeBlockState(block.defaultBlockState()));
        }
        var main = new CompoundTag();
        main.put("Position", schematicVector(1, 2, -3));
        main.put("Size", schematicVector(-3, -2, 2));
        main.put("BlockStatePalette", palette);
        main.putLongArray("BlockStates", new long[]{1});
        var entities = new ListTag();
        entities.add(new CompoundTag());
        entities.add(new CompoundTag());
        main.put("Entities", entities);
        var annex = new CompoundTag();
        annex.put("Position", schematicVector(4, 0, 2));
        annex.put("Size", schematicVector(2, 1, 1));
        annex.put("BlockStatePalette", palette);
        annex.putLongArray("BlockStates", new long[]{1 | (2L << 2)});
        var extra = new ListTag();
        extra.add(new CompoundTag());
        annex.put("Entities", extra);
        annex.put("TileEntities", extra);
        var regions = new CompoundTag();
        regions.put("Main", main);
        regions.put("Annex", annex);
        var root = new CompoundTag();
        root.putInt("Version", 7);
        root.put("Regions", regions);
        var placement = new KikoSchematics.Transform(new BlockPos(100, 64, 200), Mirror.FRONT_BACK, Rotation.CLOCKWISE_90);
        var sub = new KikoSchematics.Transform(new BlockPos(4, 5, -6), Mirror.LEFT_RIGHT, Rotation.COUNTERCLOCKWISE_90);
        var changes = Map.of("Main", sub);
        // 两次局部变换都把 (x,z) 映到 (-z,-x)，组合后抵消。Main 锚点为 (106,69,196)，沿负 X 和负 Y 延伸。
        assert KikoSchematics.decode(root, placement, changes).keySet().equals(
            java.util.Set.of(new BlockPos(104, 68, 196), new BlockPos(98, 64, 196)));
        var clipped = result(KikoSchematicBlocks.read("read_schematic_blocks", json("""
            {"x1":104,"y1":68,"z1":196,"x2":103,"y2":64,"z2":196,
             "filter_mode":"exclude","blocks":["air"],"format":"map"}
            """), root, placement, changes, "minecraft:overworld", null));
        assert clipped.get("blocks").equals(json("{\"104,68,196\":1}")) && clipped.get("uncovered").getAsInt() == 9 : clipped;
        var args = "{\"placement_id\":\"123e4567-e89b-12d3-a456-426614174000\"}";
        assert KikoSchematics.isFileQuery("get_schematic_info") && KikoSchematics.isFileQuery("get_missing_materials");
        assert KikoSchematics.query(null, "get_schematic_info", json("{\"placement_id\":\"bad-id\"}"), () -> true).containsKey("error");
        try (var tools = new KikoTools(memory, AI, (name, input) -> {
            assert name.equals("get_schematic_info") && input.equals(json(args));
            return KikoSchematics.describe(root, placement, changes);
        }, false)) {
            assert result(tools.call("get_schematic_info", "{}")).has("error");
            var info = result(tools.call("get_schematic_info", args));
            assert info.get("rotation").getAsString().equals("clockwise_90");
            assert info.get("mirror").getAsString().equals("front_back");
            assert info.get("total_blocks").getAsInt() == 2 && info.get("total_entities").getAsInt() == 3;
            assert info.get("size").toString().equals("[7,3,6]");
            assert info.get("world_bounds").equals(json("""
                {"min":[98,64,195],"max":[106,69,197],"size":[9,6,3]}
                """)) : info;
            assert info.get("occupied_bounds").equals(json("""
                {"min":[98,64,196],"max":[104,68,196],"size":[7,5,1]}
                """)) : info;
            var parts = info.getAsJsonArray("subregions");
            assert info.get("subregion_count").getAsInt() == 2 && parts.size() == 2;
            assert parts.get(0).getAsJsonObject().get("name").getAsString().equals("Annex");
            assert parts.get(1).equals(json("""
                {"name":"Main","rotation":"counterclockwise_90","mirror":"left_right",
                 "world_bounds":{"min":[104,68,196],"max":[106,69,197],"size":[3,2,2]}}
                """)) : parts;
        }
        // 全空气投影仍有选区，未保存的实体不计入总数。
        regions.remove("Annex");
        main.remove("Entities");
        main.putLongArray("BlockStates", new long[]{0});
        var empty = result(KikoSchematics.describe(root, placement, Map.of()));
        assert empty.get("total_blocks").getAsInt() == 0 && empty.get("total_entities").getAsInt() == 0;
        assert empty.get("occupied_bounds").isJsonNull();
        assert empty.getAsJsonObject("world_bounds").get("size").toString().equals("[2,2,3]");
    }

    private static void checkSchematicBlocks(Path memory) throws Exception {
        var registries = VanillaRegistries.createWorldLookup();
        // 自检没有启动服务器加载物品组件，原版库存编解码器要求注册表持有者已绑定组件。
        for (var item : List.of(Items.STICK, Items.DIAMOND)) {
            var holder = item.builtInRegistryHolder();
            if (!holder.areComponentsBound()) {
                holder.bindComponents(DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
            }
        }
        var hopper = new HopperBlockEntity(BlockPos.ZERO, Blocks.HOPPER.defaultBlockState());
        var filter = new ItemStack(Items.STICK, 4);
        filter.set(DataComponents.CUSTOM_NAME, Component.literal("过滤物"));
        hopper.setItem(3, filter);
        var chest = new ChestBlockEntity(new BlockPos(1, 0, 0), Blocks.CHEST.defaultBlockState());
        chest.setItem(26, new ItemStack(Items.DIAMOND, 12));
        var sign = new SignBlockEntity(new BlockPos(2, 0, 0), Blocks.OAK_SIGN.defaultBlockState());
        List<Component> lines = List.of(Component.literal("启动"), Component.empty(), Component.empty(), Component.empty());
        var repeater = Blocks.REPEATER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST)
            .setValue(BlockStateProperties.DELAY, 3);
        var crafter = new CrafterBlockEntity(new BlockPos(5, 0, 0), Blocks.CRAFTER.defaultBlockState());
        crafter.setSlotState(4, false);
        var palette = new ListTag();
        for (var state : List.of(Blocks.AIR.defaultBlockState(), hopper.getBlockState(), chest.getBlockState(),
            sign.getBlockState(), repeater, Blocks.STRUCTURE_VOID.defaultBlockState(), crafter.getBlockState())) {
            palette.add(NbtUtils.writeBlockState(state));
        }
        var tiles = new ListTag();
        for (var be : List.of(hopper, chest, sign, crafter)) {
            var tag = be.saveWithFullMetadata(registries);
            if (be == sign) {
                tag.put("front_text", SignText.CODEC.encodeStart(NbtOps.INSTANCE, new SignText(lines, lines, DyeColor.BLUE, true)).getOrThrow());
            }
            tiles.add(tag);
        }
        var region = new CompoundTag();
        region.put("Size", schematicVector(-8, 1, 1));
        region.put("Position", schematicVector(0, 0, 0));
        region.put("BlockStatePalette", palette);
        region.putLongArray("BlockStates", new long[]{1 | 2L << 3 | 3L << 6 | 4L << 9 | 5L << 12 | 6L << 15 | 1L << 18});
        region.put("TileEntities", tiles);
        var regions = new CompoundTag();
        regions.put("Main", region);
        var root = new CompoundTag();
        root.putInt("Version", 7);
        root.putInt("MinecraftDataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        root.put("Regions", regions);
        var placement = new KikoSchematics.Transform(new BlockPos(100, 64, 200), Mirror.NONE, Rotation.CLOCKWISE_90);
        var changes = Map.of("Main", new KikoSchematics.Transform(new BlockPos(3, 0, 4), Mirror.FRONT_BACK, Rotation.NONE));
        String layout = """
            {"placement_id":"123e4567-e89b-12d3-a456-426614174000","x1":96,"y1":64,"z1":204,"x2":96,"y2":64,"z2":196,
             "filter_mode":"none","blocks":[],"format":"grid"}
            """;
        String details = """
            {"placement_id":"123e4567-e89b-12d3-a456-426614174000","x1":96,"y1":64,"z1":204,"x2":96,"y2":64,"z2":196,
             "mode":"region","positions":[],"only_block_entities":true,"filter_blocks":[],"limit":12}
            """;
        try (var tools = new KikoTools(memory, AI, (name, args) -> {
            assert KikoSchematics.isFileQuery(name);
            try {
                return KikoSchematicBlocks.read(name, args, root, placement, changes, "minecraft:overworld", registries);
            } catch (KikoSchematics.Unavailable invalid) {
                return Map.of("error", invalid.getMessage());
            }
        }, false)) {
            var grid = result(tools.call("read_schematic_blocks", layout));
            assert grid.get("matched").getAsInt() == 7 && grid.get("uncovered").getAsInt() == 2 : grid;
            assert grid.getAsJsonArray("layers").get(0).getAsJsonObject().get("rows").toString()
                .equals("[\"A\",\"B\",\"C\",\"D\",\"?\",\"E\",\"A\",\".\",\"?\"]") : grid;
            var map = result(tools.call("read_schematic_blocks", layout.replace("grid", "map")
                .replace("none", "include").replace("[]", "[\"hopper\"]")));
            assert map.get("blocks").equals(json("{\"96,64,196\":1,\"96,64,202\":1}")) : map;
            var data = result(tools.call("read_schematic_block_data", details));
            var blocks = data.getAsJsonArray("blocks");
            assert data.get("total_matched").getAsInt() == 5 : data;
            var stored = blocks.get(0).getAsJsonObject().getAsJsonObject("block_entity");
            assert stored.get("inventory_status").getAsString().equals("present") : stored;
            assert stored.getAsJsonObject("slots").getAsJsonObject("slot_3").get("custom_name").getAsString().equals("过滤物");
            var box = blocks.get(1).getAsJsonObject().getAsJsonObject("block_entity");
            assert box.getAsJsonObject("items").get("minecraft:diamond").getAsInt() == 12 : box;
            assert box.getAsJsonObject("slots").has("slot_26") && !box.has("use_dedicated_tool");
            var text = blocks.get(2).getAsJsonObject().getAsJsonObject("block_entity").getAsJsonObject("front_text");
            assert text.getAsJsonArray("lines").get(0).getAsString().equals("启动") && text.get("glowing").getAsBoolean();
            assert blocks.get(3).getAsJsonObject().getAsJsonObject("block_entity").get("disabled_slots").toString().equals("[4]");
            assert blocks.get(4).getAsJsonObject().getAsJsonObject("block_entity").get("inventory_status").getAsString().equals("missing");
            var limited = result(tools.call("read_schematic_block_data", details.replace("\"limit\":12", "\"limit\":1")));
            assert limited.get("truncated").getAsBoolean() && limited.get("returned").getAsInt() == 1
                && limited.get("block_counts").equals(data.get("block_counts"));
            var points = json(details);
            points.addProperty("mode", "positions");
            points.addProperty("only_block_entities", false);
            for (int z : List.of(203, 199, 199, 204)) {
                points.getAsJsonArray("positions").add(json("{\"x\":96,\"y\":64,\"z\":" + z + "}"));
            }
            var selected = result(tools.call("read_schematic_block_data", points.toString()));
            assert selected.get("requested").getAsInt() == 3 && selected.get("uncovered_positions").toString().equals("[[96,64,204]]");
            assert selected.getAsJsonArray("blocks").get(0).getAsJsonObject().get("block").getAsString().equals("minecraft:air");
            var state = selected.getAsJsonArray("blocks").get(1).getAsJsonObject().getAsJsonObject("state");
            assert state.get("delay").getAsInt() == 3 && state.get("facing").getAsString().equals("south") : state;
            var subset = result(tools.call("read_schematic_block_data", details.replace("204", "199")
                .replace("196", "198").replace("true", "false").replace("\"filter_blocks\":[]", "\"filter_blocks\":[\"repeater\"]")));
            assert subset.get("total_matched").getAsInt() == 1 && subset.getAsJsonArray("blocks").get(0)
                .equals(selected.getAsJsonArray("blocks").get(1)) : subset;
            points.getAsJsonArray("positions").add(json("{\"x\":-2147483648,\"y\":20,\"z\":999999}"));
            points.getAsJsonArray("positions").add(json("{\"x\":2147483647,\"y\":-64,\"z\":-999999}"));
            var sparse = result(tools.call("read_schematic_block_data", points.toString()));
            assert sparse.getAsJsonArray("uncovered_positions").size() == 3 && sparse.get("blocks").equals(selected.get("blocks"));
            assert result(tools.call("read_schematic_block_data", details.replace("204", "400"))).has("error");
            assert result(tools.call("read_schematic_blocks", layout.replace("204", "40000"))).has("error");
            assert result(tools.call("read_schematic_blocks", layout.replace("placement_id", "dimension"))).has("error");
        }
        var saved = hopper.saveWithFullMetadata(registries);
        KikoSchematicChecks.checkInventory(registries, saved, tiles.getCompound(2).orElseThrow());
        for (String status : List.of("empty", "missing", "invalid", "protected")) {
            var tag = saved.copy();
            switch (status) {
                case "empty" -> tag.put("Items", new ListTag());
                case "missing" -> tag.remove("Items");
                case "invalid" -> tag.putString("Items", "bad");
                case "protected" -> tag.putString("Lock", "secret");
            }
            var be = result(KikoBlockData.describeSchematic(BlockPos.ZERO, hopper.getBlockState(), tag, registries, 0))
                .getAsJsonObject("block_entity");
            assert be.get("inventory_status").getAsString().equals(status) : be;
            assert !be.has("slots") && !be.toString().contains("secret") && !be.toString().contains("过滤物");
            assert be.has("items") == status.equals("empty") : be;
        }
        saved.putString("LootTable", "minecraft:chests/simple_dungeon");
        var loot = result(KikoBlockData.describeSchematic(BlockPos.ZERO, hopper.getBlockState(), saved, registries, 0))
            .getAsJsonObject("block_entity");
        assert loot.get("loot_ungenerated").getAsBoolean() && !loot.has("slots") && !loot.has("items");
    }

    private static void checkReadBlocks(Path memory) throws Exception {
        KikoWorld.BlockScan.BlockAt world = (x, y, z) -> {
            if (x == 10 && y == 64 && z == -5) return Blocks.STONE;
            if (x == 12 && y == 64 && z == -5) return Blocks.CHEST;
            if (x == 11 && y == 65 && z == -4) return Blocks.HOPPER;
            return Blocks.AIR;
        };
        // 反向对角坐标自动归一化 + 无过滤字典输出（省略默认 minecraft: 命名空间前缀）
        var all = result(KikoWorld.BlockScan.scan("minecraft:overworld", 12, 65, -4, 10, 64, -5,
            "none", List.of(), "map", world));
        assert all.getAsJsonArray("from").toString().equals("[10,64,-5]");
        assert all.getAsJsonArray("to").toString().equals("[12,65,-4]");
        assert all.get("total_scanned").getAsInt() == 12 && all.get("matched").getAsInt() == 12 && !all.get("truncated").getAsBoolean();
        var palette = all.getAsJsonObject("palette");
        var mapBlocks = all.getAsJsonObject("blocks");
        assert palette.get("stone").getAsInt() == 1 && palette.get("air").getAsInt() == 2
            && palette.get("chest").getAsInt() == 3 && palette.get("hopper").getAsInt() == 4;
        assert mapBlocks.get("10,64,-5").getAsInt() == 1;
        assert mapBlocks.get("11,64,-5").getAsInt() == 2;
        assert mapBlocks.get("12,64,-5").getAsInt() == 3;
        assert mapBlocks.get("11,65,-4").getAsInt() == 4;

        // 白名单过滤（兼容省略与完整命名空间）
        var onlyContainers = result(KikoWorld.BlockScan.scan("minecraft:overworld", 10, 64, -5, 12, 65, -4,
            "include", List.of("chest", "minecraft:hopper"), "map", world));
        assert onlyContainers.get("matched").getAsInt() == 2 && onlyContainers.getAsJsonObject("blocks").size() == 2;
        assert onlyContainers.getAsJsonObject("palette").get("chest").getAsInt() == 1;
        assert onlyContainers.getAsJsonObject("palette").get("hopper").getAsInt() == 2;
        assert onlyContainers.getAsJsonObject("blocks").get("12,64,-5").getAsInt() == 1;
        assert onlyContainers.getAsJsonObject("blocks").get("11,65,-4").getAsInt() == 2;

        // 黑名单过滤排除空气
        var nonAir = result(KikoWorld.BlockScan.scan("minecraft:overworld", 10, 64, -5, 12, 65, -4,
            "exclude", List.of("minecraft:air"), "map", world));
        assert nonAir.get("matched").getAsInt() == 3 && !nonAir.getAsJsonObject("blocks").has("11,64,-5")
            && !nonAir.getAsJsonObject("palette").has("air");

        // 无过滤三维分层字符网格
        var grid = result(KikoWorld.BlockScan.scan("minecraft:overworld", 10, 64, -5, 12, 65, -4,
            "none", List.of(), "grid", world));
        assert grid.get("matched").getAsInt() == 12;
        var legend = grid.getAsJsonObject("legend");
        assert legend.get(".").getAsString().equals("air");
        assert legend.get("A").getAsString().equals("stone");
        assert legend.get("B").getAsString().equals("chest");
        assert legend.get("C").getAsString().equals("hopper");
        assert !legend.has(" ");
        var layers = grid.getAsJsonArray("layers");
        assert layers.size() == 2 && layers.get(0).getAsJsonObject().get("y").getAsInt() == 64;
        assert layers.get(0).getAsJsonObject().getAsJsonArray("rows").get(0).getAsString().equals("A.B");
        assert layers.get(0).getAsJsonObject().getAsJsonArray("rows").get(1).getAsString().equals("...");
        assert layers.get(1).getAsJsonObject().getAsJsonArray("rows").get(0).getAsString().equals("...");
        assert layers.get(1).getAsJsonObject().getAsJsonArray("rows").get(1).getAsString().equals(".C.");

        // 带白名单过滤的三维网格
        var filteredGrid = result(KikoWorld.BlockScan.scan("minecraft:overworld", 10, 64, -5, 12, 65, -4,
            "include", List.of("minecraft:chest"), "grid", world));
        assert filteredGrid.get("matched").getAsInt() == 1;
        assert filteredGrid.getAsJsonObject("legend").get("A").getAsString().equals("chest");
        assert filteredGrid.getAsJsonObject("legend").get(" ").getAsString().equals("(filtered)");
        assert filteredGrid.getAsJsonArray("layers").get(0).getAsJsonObject().getAsJsonArray("rows").get(0).getAsString().equals("  A");
        assert filteredGrid.getAsJsonArray("layers").get(1).getAsJsonObject().getAsJsonArray("rows").get(1).getAsString().equals("   ");

        // 字典条目截断与体积安全边界
        var bigMap = result(KikoWorld.BlockScan.scan("minecraft:overworld", 0, 0, 0, 15, 9, 15,
            "none", List.of(), "map", (x, y, z) -> Blocks.STONE));
        assert bigMap.get("matched").getAsInt() == 2560 && bigMap.get("truncated").getAsBoolean()
            && bigMap.getAsJsonObject("blocks").size() == KikoWorld.BlockScan.MAX_MAP_ENTRIES
            && bigMap.getAsJsonObject("palette").size() == 1;
        assert result(KikoWorld.BlockScan.scan("minecraft:overworld", Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0,
            "none", List.of(), "map", world)).has("error");
        assert result(KikoWorld.BlockScan.scan("minecraft:overworld", 0, 0, 0, 32, 32, 32,
            "none", List.of(), "map", world)).has("error");
        assert result(KikoWorld.BlockScan.scan("minecraft:overworld", 0, 0, 0, 31, 31, 31,
            "none", List.of(), "grid", (x, y, z) -> Blocks.AIR)).has("error");
        assert result(KikoWorld.BlockScan.scan("minecraft:overworld", 0, 0, 0, 0, 0, 0,
            "include", List.of(), "map", world)).has("error");
        assert result(KikoWorld.BlockScan.scan("minecraft:overworld", 0, 0, 0, 0, 0, 0,
            "include", List.of("minecraft:no_such_block"), "map", world)).has("error");

        // KikoTools 只读子代理与主代理的工具定义及参数数组校验
        try (var tools = new KikoTools(memory, AI, (name, input) -> {
            if (name.equals("get_player_inventory")) return Map.of("player", input.get("name").getAsString());
            assert name.equals("read_blocks") || name.equals("read_container") || name.equals("read_containers")
                || name.equals("read_shulker_boxes");
            return Map.of("ok", true);
        }, false)) {
            assert tools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("read_blocks"));
            assert tools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("read_container"));
            assert tools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("read_containers"));
            assert tools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("read_shulker_boxes"));
            assert tools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("get_kiko_inventory"));
            assert result(tools.call("get_kiko_inventory", "{}")).get("player").getAsString().equals("Kiko");
            assert result(tools.call("get_kiko_inventory", "{\"name\":\"other\"}")).has("error");
            String validArgs = """
                {"dimension":"","x1":0,"y1":64,"z1":0,"x2":2,"y2":65,"z2":2,"filter_mode":"include","blocks":["minecraft:chest"],"format":"map"}
                """;
            assert result(tools.call("read_blocks", validArgs)).get("ok").getAsBoolean();
            assert result(tools.call("read_blocks", validArgs.replace("[\"minecraft:chest\"]", "\"minecraft:chest\""))).has("error");
            assert result(tools.call("read_blocks", validArgs.replace("\"minecraft:chest\"", "123"))).has("error");
            assert result(tools.call("read_blocks", validArgs.replace("\"map\"", "\"nbt\""))).has("error");
            assert result(tools.call("read_container", "{\"dimension\":\"\",\"x\":12,\"y\":64,\"z\":-5}")).get("ok").getAsBoolean();
            assert result(tools.call("read_container", "{\"dimension\":\"\",\"x\":12.5,\"y\":64,\"z\":-5}")).has("error");
            assert result(tools.call("read_containers",
                "{\"dimension\":\"\",\"x1\":0,\"y1\":64,\"z1\":0,\"x2\":10,\"y2\":68,\"z2\":10,\"mode\":\"summary\"}")).get("ok").getAsBoolean();
            assert result(tools.call("read_containers",
                "{\"dimension\":\"\",\"x1\":0,\"y1\":64,\"z1\":0,\"x2\":10,\"y2\":68,\"z2\":10,\"mode\":\"details\"}")).get("ok").getAsBoolean();
            assert result(tools.call("read_containers",
                "{\"dimension\":\"\",\"x1\":0,\"y1\":64,\"z1\":0,\"x2\":10,\"y2\":68,\"z2\":10,\"mode\":\"raw\"}")).has("error");
            assert result(tools.call("read_shulker_boxes",
                "{\"source\":\"kiko\",\"player\":\"\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"slot\":-1}")).get("ok").getAsBoolean();
            assert result(tools.call("read_shulker_boxes",
                "{\"source\":\"kiko\",\"player\":\"\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"slot\":-2}")).has("error");
            assert tools.definitions(null).stream().noneMatch(d -> d.get("name").getAsString().equals("take_from_container"));
            assert tools.definitions(null).stream().noneMatch(d -> d.get("name").getAsString().equals("shulker_box_transfer"));
        }
        try (var primaryTools = new KikoTools(memory, AI, (name, input) -> {
            assert name.equals("take_from_container") || name.equals("shulker_box_transfer");
            return Map.of("moved", input.get("count").getAsInt());
        }, true)) {
            assert primaryTools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("take_from_container"));
            assert primaryTools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("shulker_box_transfer"));
            assert result(primaryTools.call("take_from_container",
                "{\"dimension\":\"\",\"x\":12,\"y\":64,\"z\":-5,\"item\":\"minecraft:iron_ingot\",\"count\":16,\"slots\":[]}")).get("moved").getAsInt() == 16;
            assert result(primaryTools.call("take_from_container",
                "{\"dimension\":\"\",\"x\":12,\"y\":64,\"z\":-5,\"item\":\"\",\"count\":2,\"slots\":[18,19]}")).get("moved").getAsInt() == 2;
            assert result(primaryTools.call("take_from_container",
                "{\"dimension\":\"\",\"x\":12,\"y\":64,\"z\":-5,\"item\":\"minecraft:iron_ingot\",\"count\":0,\"slots\":[]}")).has("error");
            assert result(primaryTools.call("take_from_container",
                "{\"dimension\":\"\",\"x\":12,\"y\":64,\"z\":-5,\"item\":\"minecraft:iron_ingot\",\"count\":1,\"slots\":[-1]}")).has("error");
            assert result(primaryTools.call("shulker_box_transfer",
                "{\"location\":\"kiko_inventory\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"slot\":0,\"action\":\"put\",\"item\":\"minecraft:iron_ingot\",\"count\":32,\"source_slots\":[]}")).get("moved").getAsInt() == 32;
            assert result(primaryTools.call("shulker_box_transfer",
                "{\"location\":\"kiko_inventory\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"slot\":0,\"action\":\"take\",\"item\":\"\",\"count\":4,\"source_slots\":[2,3]}")).get("moved").getAsInt() == 4;
            assert result(primaryTools.call("shulker_box_transfer",
                "{\"location\":\"container\",\"dimension\":\"\",\"x\":12,\"y\":64,\"z\":-5,\"slot\":-1,\"action\":\"take\",\"item\":\"minecraft:iron_ingot\",\"count\":1,\"source_slots\":[]}")).has("error");
            assert result(primaryTools.call("shulker_box_transfer",
                "{\"location\":\"kiko_inventory\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"slot\":0,\"action\":\"take\",\"item\":\"minecraft:iron_ingot\",\"count\":1,\"source_slots\":[-1]}")).has("error");
            assert result(primaryTools.call("shulker_box_transfer",
                "{\"location\":\"kiko_inventory\",\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"slot\":0,\"action\":\"drop\",\"item\":\"minecraft:iron_ingot\",\"count\":1,\"source_slots\":[]}")).has("error");
        }

        // 容器交互 4.0 格视线触达半径判定
        var eye = new Vec3(0.5, 65.62, 0.5);
        assert KikoWorld.Containers.withinReach(eye, new BlockPos(4, 64, 0));
        assert KikoWorld.Containers.withinReach(eye, new BlockPos(4, 65, 0));
        assert !KikoWorld.Containers.withinReach(eye, new BlockPos(5, 64, 0));
        assert KikoWorld.Containers.withinReach(eye, new BlockPos(0, 69, 0));
        assert !KikoWorld.Containers.withinReach(eye, new BlockPos(0, 70, 0));

        // 容器内容汇总（含嵌套潜影盒统计）与按容量安全取物
        var stack64 = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        var box = new SimpleContainer(27);
        box.setItem(0, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 32));
        box.setItem(1, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 16));
        var plain = result(KikoWorld.Containers.summarize(box));
        assert plain.getAsJsonObject("items").get("minecraft:oak_log").getAsInt() == 48 && !plain.has("nested_items");
        var shulkerItem = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        shulkerItem.set(DataComponents.CONTAINER,
            ItemContainerContents.fromItems(List.of(
                new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 64),
                new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 12))));
        box.setItem(2, shulkerItem);
        var withNested = result(KikoWorld.Containers.summarize(box));
        assert withNested.getAsJsonObject("items").get("minecraft:shulker_box").getAsInt() == 1;
        assert withNested.getAsJsonObject("nested_items").get("minecraft:iron_ingot").getAsInt() == 76;

        // 背包空间受限时仅扣除实际搬入数量并完整保留数据组件
        var kikoBag = new SimpleContainer(2);
        kikoBag.setItem(0, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 60));
        int movedLogs = KikoWorld.Containers.take(box, kikoBag, 1, Identifier.parse("minecraft:oak_log"), 40);
        assert movedLogs == 4 && kikoBag.getItem(0).getCount() == 64 && box.getItem(0).getCount() == 28 && box.getItem(1).getCount() == 16;
        int movedShulker = KikoWorld.Containers.take(box, kikoBag, 2, Identifier.parse("minecraft:shulker_box"), 2);
        assert movedShulker == 1 && box.getItem(2).isEmpty();
        assert kikoBag.getItem(1).get(DataComponents.CONTAINER) != null;

        // 指定槽位精确拿取：提取特定同名潜影盒而不触碰前置槽位
        var mixedBox = new SimpleContainer(27);
        var redBox = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        redBox.set(DataComponents.CUSTOM_NAME, Component.literal("红"));
        var blackBox1 = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        blackBox1.set(DataComponents.CUSTOM_NAME, Component.literal("黑1"));
        var blackBox2 = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        blackBox2.set(DataComponents.CUSTOM_NAME, Component.literal("黑2"));
        mixedBox.setItem(0, redBox.copy());
        mixedBox.setItem(1, redBox.copy());
        mixedBox.setItem(5, blackBox1);
        mixedBox.setItem(6, blackBox2);
        mixedBox.setItem(8, new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 10));
        var selectiveBag = new SimpleContainer(4);
        int pickedBlack = KikoWorld.Containers.take(mixedBox, selectiveBag, 4,
            Identifier.parse("minecraft:shulker_box"), 2, List.of(5, 6, 5));
        assert pickedBlack == 2 && !mixedBox.getItem(0).isEmpty() && !mixedBox.getItem(1).isEmpty()
            && mixedBox.getItem(5).isEmpty() && mixedBox.getItem(6).isEmpty();
        assert selectiveBag.getItem(0).get(DataComponents.CUSTOM_NAME).getString().equals("黑1")
            && selectiveBag.getItem(1).get(DataComponents.CUSTOM_NAME).getString().equals("黑2");
        int pickedAny = KikoWorld.Containers.take(mixedBox, selectiveBag, 4, null, 7, List.of(8));
        assert pickedAny == 7 && mixedBox.getItem(8).getCount() == 3 && selectiveBag.getItem(2).getCount() == 7;
        assert KikoWorld.Containers.validateSlots(List.of(0, 26), 27) == null;
        assert KikoWorld.Containers.validateSlots(List.of(27), 27) != null;
        assert KikoWorld.Containers.validateSlots(List.of(-1), 27) != null;
        assert KikoWorld.Containers.validatePlayerSlots(List.of(0, 35, 40), 36, 40, 41) == null;
        assert KikoWorld.Containers.validatePlayerSlots(List.of(36), 36, 40, 41) != null;

        // 逐槽容器元数据、玩家背包编号槽位、潜影盒内部槽位查看与定向转运
        var filledShulker = kikoBag.getItem(1).copy();
        var metaChest = new SimpleContainer(27);
        var namedIron = new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 5);
        namedIron.set(DataComponents.CUSTOM_NAME, Component.literal("特制铁锭"));
        metaChest.setItem(3, namedIron.copy());
        metaChest.setItem(9, filledShulker.copy());
        var chestSlots = KikoWorld.Containers.summarizeSlots(metaChest);
        assert chestSlots.size() == 2 && ((Number) chestSlots.get(0).get("slot")).intValue() == 3
            && "特制铁锭".equals(chestSlots.get(0).get("custom_name"))
            && ((Number) chestSlots.get(1).get("slot")).intValue() == 9
            && chestSlots.get(1).containsKey("nested_items");

        var playerInv = new SimpleContainer(41);
        playerInv.setItem(0, filledShulker.copy());
        playerInv.setItem(10, namedIron.copy());
        playerInv.setItem(40, new ItemStack(Holder.direct(Items.STONE, stack64), 12));
        var invSummary = result(KikoWorld.summarizePlayerInventory("Kiko", playerInv, 0));
        var invSlots = invSummary.getAsJsonObject("slots");
        assert invSlots.getAsJsonObject("hotbar_1").get("slot").getAsInt() == 0
            && invSlots.getAsJsonObject("hotbar_1").has("nested_items");
        assert invSlots.getAsJsonObject("inventory_2").get("slot").getAsInt() == 10
            && invSlots.getAsJsonObject("inventory_2").get("custom_name").getAsString().equals("特制铁锭");
        assert invSlots.getAsJsonObject("offhand").get("slot").getAsInt() == 40;

        var shulkerInspect = result(KikoWorld.ShulkerItems.inspectSlot(playerInv, 0, true));
        assert shulkerInspect.getAsJsonArray("slots").size() == 2
            && shulkerInspect.getAsJsonArray("slots").get(1).getAsJsonObject().get("slot").getAsInt() == 1;
        // 仅取出潜影盒内部槽位 1（12 个铁锭），保留槽位 0（64 个铁锭）
        var shulkerTakeSlot = KikoWorld.ShulkerItems.take(playerInv, 0, playerInv, 36,
            Identifier.parse("minecraft:iron_ingot"), 64, null, List.of(1));
        assert shulkerTakeSlot.error() == null && shulkerTakeSlot.moved() == 12 && shulkerTakeSlot.usedSlots() == 1;
        // 仅将槽位 10 的命名铁锭装入槽位 0 潜影盒，拒绝将潜影盒装入自身
        assert KikoWorld.ShulkerItems.put(playerInv, 0, 36, playerInv, 36, 40, null, 1, null, true, List.of(0)).error() != null;
        var shulkerPutSlot = KikoWorld.ShulkerItems.put(playerInv, 0, 36, playerInv, 36, 40, null, 5, null, true, List.of(10));
        assert shulkerPutSlot.error() == null && shulkerPutSlot.moved() == 5 && playerInv.getItem(10).isEmpty();

        // Carpet 假人物品交接：批量与定向槽位转运及护甲栏保护
        var kikoTransferBag = new SimpleContainer(41);
        var botTransferBag = new SimpleContainer(41);
        var redTransferBox = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        redTransferBox.set(DataComponents.CUSTOM_NAME, Component.literal("红"));
        var blackTransferBox = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        blackTransferBox.set(DataComponents.CUSTOM_NAME, Component.literal("黑"));
        kikoTransferBag.setItem(0, redTransferBox);
        kikoTransferBag.setItem(5, blackTransferBox);
        kikoTransferBag.setItem(40, new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 10));
        var botXfer = KikoCarpet.Transfers.transferItems(kikoTransferBag, 36, 40, botTransferBag, 36, List.of(
            new ItemRequest(Identifier.parse("minecraft:shulker_box"), 1, List.of(5)),
            new ItemRequest(null, 6, List.of(40))
        ));
        assert botXfer.error() == null && botXfer.totalMoved() == 7 && !kikoTransferBag.getItem(0).isEmpty()
            && kikoTransferBag.getItem(5).isEmpty() && kikoTransferBag.getItem(40).getCount() == 4;
        assert botTransferBag.getItem(0).get(DataComponents.CUSTOM_NAME).getString().equals("黑");
        assert botTransferBag.getItem(1).getCount() == 6;
        assert KikoCarpet.Transfers.transferItems(kikoTransferBag, 36, 40, botTransferBag, 36, List.of(
            new ItemRequest(null, 1, List.of(36))
        )).error() != null;

        // 区域容器批量聚合（摘要模式、明细模式、大箱子配对、嵌套物品、跳过记录及明细截断）
        assert KikoWorld.Containers.validateRegionBox(0, 0, 0, 127, 127, 127) == null;
        assert KikoWorld.Containers.validateRegionBox(0, 0, 0, 128, 0, 0) != null;
        assert KikoWorld.Containers.validateRegionBox(Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0) != null;

        var c1 = new SimpleContainer(54);
        c1.setItem(0, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 64));
        var shulkerCopy = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 1);
        shulkerCopy.set(DataComponents.CONTAINER,
            ItemContainerContents.fromItems(List.of(new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 32))));
        c1.setItem(1, shulkerCopy);
        var c2 = new SimpleContainer(27);
        c2.setItem(0, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 16));
        var emptyChest = new SimpleContainer(27);
        var regionEntries = List.of(
            new KikoWorld.Containers.Entry(new BlockPos(10, 64, -5), new BlockPos(11, 64, -5), "chest", c1, null),
            new KikoWorld.Containers.Entry(new BlockPos(12, 64, -5), null, "barrel", c2, null),
            new KikoWorld.Containers.Entry(new BlockPos(13, 64, -5), null, "chest", emptyChest, null),
            new KikoWorld.Containers.Entry(new BlockPos(14, 64, -5), null, "chest", null, "箱子上方受阻，无法打开。"));

        var regionSummary = result(KikoWorld.Containers.aggregate("minecraft:overworld", 10, 64, -5, 14, 64, -5, "summary", regionEntries));
        assert regionSummary.get("containers_total").getAsInt() == 4
            && regionSummary.get("readable_containers").getAsInt() == 3
            && regionSummary.get("non_empty_containers").getAsInt() == 2
            && regionSummary.get("empty_containers").getAsInt() == 1
            && regionSummary.get("skipped_containers").getAsInt() == 1;
        assert regionSummary.getAsJsonObject("totals").get("minecraft:oak_log").getAsInt() == 80
            && regionSummary.getAsJsonObject("totals").get("minecraft:shulker_box").getAsInt() == 1;
        assert regionSummary.getAsJsonObject("nested_totals").get("minecraft:iron_ingot").getAsInt() == 32;
        assert !regionSummary.has("containers") && !regionSummary.has("skipped");

        var regionDetails = result(KikoWorld.Containers.aggregate("minecraft:overworld", 10, 64, -5, 14, 64, -5, "details", regionEntries));
        var detailRows = regionDetails.getAsJsonArray("containers");
        assert detailRows.size() == 2;
        assert detailRows.get(0).getAsJsonObject().has("mate")
            && detailRows.get(0).getAsJsonObject().getAsJsonObject("nested_items").get("minecraft:iron_ingot").getAsInt() == 32;
        assert !detailRows.get(1).getAsJsonObject().has("mate")
            && detailRows.get(1).getAsJsonObject().get("block").getAsString().equals("barrel");
        assert regionDetails.getAsJsonArray("skipped").size() == 1;

        var manyEntries = new ArrayList<KikoWorld.Containers.Entry>();
        for (int i = 0; i < 80; i++) {
            manyEntries.add(new KikoWorld.Containers.Entry(new BlockPos(i, 64, 0), null, "barrel", c2, null));
        }
        var manyDetails = result(KikoWorld.Containers.aggregate("minecraft:overworld", 0, 64, 0, 79, 64, 0, "details", manyEntries));
        assert manyDetails.getAsJsonObject("totals").get("minecraft:oak_log").getAsInt() == 80 * 16;
        assert manyDetails.get("details_truncated").getAsBoolean()
            && manyDetails.getAsJsonArray("containers").size() <= KikoWorld.Containers.MAX_DETAIL_CONTAINERS;

        // 潜影盒物品免放置直接读写与原版防套娃、16 堆叠上限、Carpet 空潜影盒堆叠自动拆分校验
        var stack16 = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 16).build();
        var stack1 = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 1).build();
        var hostBag = new SimpleContainer(36);
        var namedShulker = new ItemStack(Holder.direct(Items.SHULKER_BOX, stack1), 1);
        namedShulker.set(DataComponents.CUSTOM_NAME, Component.literal("工程盒"));
        namedShulker.set(DataComponents.CONTAINER,
            ItemContainerContents.fromItems(List.of(new ItemStack(Holder.direct(Items.IRON_INGOT, stack64), 20))));
        hostBag.setItem(0, namedShulker);
        var customPearl = new ItemStack(Holder.direct(Items.ENDER_PEARL, stack16), 12);
        customPearl.set(DataComponents.CUSTOM_NAME, Component.literal("回城珍珠"));
        hostBag.setItem(1, customPearl);
        hostBag.setItem(2, new ItemStack(Holder.direct(Items.ENDER_PEARL, stack16), 10));
        hostBag.setItem(3, new ItemStack(Holder.direct(Items.SHULKER_BOX, stack1), 1));

        var shulkerList = result(KikoWorld.ShulkerItems.list(hostBag, true, -1));
        assert shulkerList.get("count").getAsInt() == 2;
        var firstBox = shulkerList.getAsJsonArray("shulker_boxes").get(0).getAsJsonObject();
        assert firstBox.get("slot").getAsInt() == 0 && firstBox.get("slot_name").getAsString().equals("hotbar_1");
        assert firstBox.get("custom_name").getAsString().equals("工程盒");
        assert firstBox.get("used_slots").getAsInt() == 1 && firstBox.get("total_slots").getAsInt() == 27;
        assert firstBox.getAsJsonObject("items").get("minecraft:iron_ingot").getAsInt() == 20;
        assert result(KikoWorld.ShulkerItems.list(hostBag, true, 1)).has("error");

        var nestedReject = KikoWorld.ShulkerItems.put(hostBag, 0, 36, hostBag, 36, -1,
            Identifier.parse("minecraft:shulker_box"), 1, null, true);
        assert nestedReject.error() != null;
        assert !KikoWorld.ShulkerItems.canPutItem(Items.SHULKER_BOX);
        assert !KikoWorld.ShulkerItems.canPutItem(BuiltInRegistries.ITEM.getValue(Identifier.parse("minecraft:red_shulker_box")));

        var putPearls = KikoWorld.ShulkerItems.put(hostBag, 0, 36, hostBag, 36, -1,
            Identifier.parse("minecraft:ender_pearl"), 20, null, true);
        assert putPearls.error() == null && putPearls.moved() == 20 && putPearls.remaining() == 0
            && putPearls.usedSlots() == 3 && hostBag.getItem(1).isEmpty() && hostBag.getItem(2).getCount() == 2;

        var destBag = new SimpleContainer(36);
        var takePearls = KikoWorld.ShulkerItems.take(hostBag, 0, destBag, 36,
            Identifier.parse("minecraft:ender_pearl"), 15, null);
        assert takePearls.error() == null && takePearls.moved() == 15 && takePearls.usedSlots() == 2;
        assert destBag.getItem(0).getCount() == 12
            && destBag.getItem(0).get(DataComponents.CUSTOM_NAME).getString().equals("回城珍珠");
        assert destBag.getItem(1).getCount() == 3;

        var fullBoxHost = new SimpleContainer(5);
        fullBoxHost.setItem(0, new ItemStack(Holder.direct(Items.SHULKER_BOX, stack1), 1));
        var swordSource = new SimpleContainer(30);
        for (int i = 0; i < 30; i++) {
            swordSource.setItem(i, new ItemStack(Holder.direct(Items.DIAMOND_SWORD, stack1), 1));
        }
        var putSwords = KikoWorld.ShulkerItems.put(fullBoxHost, 0, 5, swordSource, 30, -1,
            Identifier.parse("minecraft:diamond_sword"), 30, null, false);
        assert putSwords.error() == null && putSwords.moved() == 27 && putSwords.remaining() == 3 && putSwords.usedSlots() == 27;

        var stackedHost = new SimpleContainer(4);
        stackedHost.setItem(0, new ItemStack(Holder.direct(Items.SHULKER_BOX, stack64), 3));
        var logSource = new SimpleContainer(2);
        logSource.setItem(0, new ItemStack(Holder.direct(Items.OAK_LOG, stack64), 10));
        var splitPut = KikoWorld.ShulkerItems.put(stackedHost, 0, 4, logSource, 2, -1,
            Identifier.parse("minecraft:oak_log"), 10, null, false);
        assert splitPut.error() == null && splitPut.moved() == 10 && splitPut.slot() == 1
            && stackedHost.getItem(0).getCount() == 2 && stackedHost.getItem(1).getCount() == 1;
        assert KikoWorld.ShulkerItems.load(stackedHost.getItem(0)).isEmpty();
        assert KikoWorld.ShulkerItems.load(stackedHost.getItem(1)).getItem(0).getCount() == 10;
    }

    static CompoundTag schematicVector(int x, int y, int z) {
        var vector = new CompoundTag();
        vector.putInt("x", x);
        vector.putInt("y", y);
        vector.putInt("z", z);
        return vector;
    }
}
