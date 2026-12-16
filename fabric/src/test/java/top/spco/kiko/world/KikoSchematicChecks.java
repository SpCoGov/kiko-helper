package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.world.KikoWorldScanChecks.schematicVector;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.world.KikoSchematicEntities.Entry;
import top.spco.kiko.world.KikoSchematics.Placement;
import top.spco.kiko.world.KikoSchematics.Transform;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

final class KikoSchematicChecks {
    private static final KikoSchematicLayers ALL = new KikoSchematicLayers("y", 0, 5, new TreeSet<>());

    static void check(Path memory) throws Exception {
        var region = new CompoundTag();
        region.put("Position", schematicVector(0, 0, 0));
        region.put("Size", schematicVector(-3, -5, 2));
        var palette = new ListTag();
        for (var block : List.of(Blocks.AIR, Blocks.STONE, Blocks.STRUCTURE_VOID)) {
            palette.add(NbtUtils.writeBlockState(block.defaultBlockState()));
        }
        region.put("BlockStatePalette", palette);
        region.putLongArray("BlockStates", new long[]{1 | 2L << 2});
        var entities = new ListTag();
        entities.add(entity("minecraft:armor_stand", -1.75, -3.95, 0.25));
        entities.add(entity("minecraft:villager", 0.5, 0, 1.25));
        region.put("Entities", entities);
        var regions = new CompoundTag();
        regions.put("Main", region);
        var root = new CompoundTag();
        root.putInt("Version", 7);
        root.put("Regions", regions);
        var placement = new Placement(null, "minecraft:overworld", null,
            new Transform(new BlockPos(10, 64, -5), Mirror.NONE, Rotation.CLOCKWISE_90),
            Map.of("Main", new Transform(BlockPos.ZERO, Mirror.FRONT_BACK, Rotation.NONE)), null);
        String id = "\"placement_id\":\"123e4567-e89b-12d3-a456-426614174000\"";
        try (var tools = new KikoTools(memory, AI, (name, args) -> {
            assert KikoSchematics.isFileQuery(name);
            try {
                if (name.equals("read_schematic_entities")) return KikoSchematicEntities.read(args, root, placement);
                assert name.equals("compare_schematic") && args.get("mode").getAsString().equals("strict");
                var parts = KikoSchematics.regions(root, placement.root(), placement.regions());
                var layers = KikoSchematicLayers.parse(args, parts);
                var scan = new KikoSchematicComparison(layers);
                KikoSchematics.visit(root, parts, scan);
                var diff = new KikoSchematicDiff(args, layers, null, 0);
                scan.cells.forEach((pos, state) -> {
                    assert layers.contains(pos);
                    diff.block(pos, state, null, Blocks.AIR.defaultBlockState(), null);
                });
                return diff.result();
            } catch (KikoSchematics.Unavailable failure) {
                return Map.of("error", failure.getMessage());
            }
        }, false)) {
            var read = result(tools.call("read_schematic_entities", "{" + id + ",\"layers\":[0]}"));
            assert read.get("axis").getAsString().equals("y") && read.get("layer_zero").getAsInt() == 60;
            assert read.get("total_matched").getAsInt() == 1 : read;
            var row = read.getAsJsonArray("entities").get(0).getAsJsonObject();
            assert row.get("type").getAsString().equals("minecraft:armor_stand");
            assert row.get("position").toString().equals("[10.25,60.05,-6.75]") : row;
            assert row.get("yaw").getAsDouble() == -120 && row.get("pitch").getAsDouble() == 15;
            assert row.get("subregion").getAsString().equals("Main") && !row.toString().contains("secret");
            var page = result(tools.call("read_schematic_entities", "{" + id + ",\"limit\":1}"));
            assert page.get("total_matched").getAsInt() == 2 && page.get("next_offset").getAsInt() == 1;
            var second = result(tools.call("read_schematic_entities", "{" + id + ",\"offset\":1}"));
            assert second.get("entities").toString().contains("villager") && !second.has("next_offset");
            var filtered = result(tools.call("read_schematic_entities", "{" + id + ",\"filter_types\":[\"villager\"]}"));
            assert filtered.get("total_matched").getAsInt() == 1;
            for (var axis : List.of("x", "y", "z")) {
                String args = "{" + id + ",\"axis\":\"" + axis + "\",\"layers\":[0,0]}";
                var selected = result(tools.call("read_schematic_entities", args));
                assert selected.get("total_matched").getAsInt() == 1 && selected.toString().contains("armor_stand") : selected;
                var comparison = result(tools.call("compare_schematic", args));
                int expected = switch (axis) { case "x" -> 14; case "z" -> 10; default -> 5; };
                assert comparison.get("checked_blocks").getAsInt() == expected : comparison;
                assert comparison.get("total_errors").getAsInt() == 1 : comparison;
                assert comparison.getAsJsonArray("differences").get(0).getAsJsonObject().get("position").toString().equals("[10,60,-7]");
            }
            for (var layers : List.of("[]", "[0,1,2,3,4]")) {
                var comparison = result(tools.call("compare_schematic", "{" + id + ",\"layers\":" + layers + "}"));
                assert comparison.get("checked_blocks").getAsInt() == 29 && comparison.get("axis").getAsString().equals("y");
            }
            var sparse = result(tools.call("compare_schematic", "{" + id + ",\"layers\":[4,2]}"));
            assert sparse.get("checked_blocks").getAsInt() == 12 && sparse.get("total_errors").getAsInt() == 0;
            for (String invalid : List.of("\"layers\":[-1]", "\"layers\":[5]", "\"layers\":[1.5]", "\"axis\":\"a\"", "\"limit\":0")) {
                assert result(tools.call("compare_schematic", "{" + id + "," + invalid + "}")).has("error");
            }
            region.remove("Entities");
            var missing = result(tools.call("read_schematic_entities", "{" + id + "}"));
            assert missing.get("regions_without_entity_list").getAsInt() == 1;

            // 第二个子区域比 Main 高 10 格。编号仍从 Main 的 y=60 算起，不能按各自最低层重置。
            var annex = region.copy();
            annex.put("Position", schematicVector(0, 10, 0));
            var decorations = new ListTag();
            var painting = entity("minecraft:painting", -1.5, -4, 0.5);
            painting.putByte("facing", (byte) 0); // south -> west
            decorations.add(painting);
            var frame = entity("minecraft:item_frame", -0.5, -4, 0.5);
            frame.putByte("Facing", (byte) 0); // down -> down
            decorations.add(frame);
            annex.put("Entities", decorations);
            regions.put("Annex", annex);
            var bottom = result(tools.call("compare_schematic", "{" + id + ",\"layers\":[0]}"));
            assert bottom.get("checked_blocks").getAsInt() == 5 && bottom.get("layer_count").getAsInt() == 15;
            var top = result(tools.call("read_schematic_entities", "{" + id + ",\"layers\":[10]}"));
            var rows = top.getAsJsonArray("entities");
            assert rows.size() == 2 && top.get("regions_without_entity_list").getAsInt() == 0 : top;
            assert rows.get(0).getAsJsonObject().get("facing").getAsString().equals("west") : top;
            assert rows.get(1).getAsJsonObject().get("facing").getAsString().equals("down") : top;
            assert rows.get(1).getAsJsonObject().get("layer").getAsInt() == 10;
        }
        checkDiff();
    }

    private static CompoundTag entity(String id, double x, double y, double z) {
        var tag = new CompoundTag();
        tag.putString("id", id);
        tag.putString("Command", "secret");
        var pos = new ListTag();
        for (double n : List.of(x, y, z)) pos.add(DoubleTag.valueOf(n));
        tag.put("Pos", pos);
        var rotation = new ListTag();
        rotation.add(FloatTag.valueOf(30));
        rotation.add(FloatTag.valueOf(15));
        tag.put("Rotation", rotation);
        return tag;
    }

    private static Entry entry(String id, double x, double yaw) {
        return new Entry(id, new Vec3(x, 0, 0), yaw, 0.0, null, new CompoundTag(), null);
    }

    private static void checkDiff() throws Exception {
        var diff = new KikoSchematicDiff(json("{\"offset\":1,\"limit\":2}"), ALL, null, 0);
        var air = Blocks.AIR.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        var repeater = Blocks.REPEATER.defaultBlockState();
        var powered = repeater.setValue(BlockStateProperties.POWERED, true);
        diff.block(BlockPos.ZERO, stone, null, null, null);
        diff.block(BlockPos.ZERO, air, null, stone, null);
        diff.block(BlockPos.ZERO, stone, null, air, null);
        diff.block(BlockPos.ZERO, stone, null, repeater, null);
        diff.block(BlockPos.ZERO, repeater, null, powered, null);
        diff.entities(List.of(entry("cow", 0, 0), entry("cow", 2, 179), entry("pig", 5, 0), entry("bat", 7, 0)),
            List.of(entry("cow", 2.01, -179), entry("cow", 0.5, 20), entry("sheep", 5, 0), entry("bee", 20, 0)));
        var output = result(diff.result());
        assert output.get("total_errors").getAsInt() == 9 : output;
        for (String error : List.of("missing_block", "extra_block", "wrong_block", "wrong_state", "wrong_entity_type",
            "wrong_entity_rotation", "wrong_entity_position", "missing_entity", "extra_entity")) {
            assert output.getAsJsonObject("error_counts").get(error).getAsInt() == 1 : output;
        }
        assert output.getAsJsonObject("unverified_counts").get("unloaded_block").getAsInt() == 1;
        assert output.get("next_offset").getAsInt() == 3 && output.getAsJsonArray("differences").size() == 2;
        var building = new KikoSchematicDiff(json("{\"mode\":\"construction\",\"filter_errors\":[\"wrong_state\"]}"), ALL, null, 0);
        building.block(BlockPos.ZERO, repeater, null, powered, null);
        building.block(BlockPos.ZERO, repeater, null, powered.setValue(BlockStateProperties.DELAY, 3), null);
        building.block(BlockPos.ZERO, air, null, stone, null);
        var filtered = result(building.result());
        assert filtered.get("total_errors").getAsInt() == 2 && filtered.get("total_matched").getAsInt() == 1;
    }

    static void checkInventory(HolderLookup.Provider registries, CompoundTag target, CompoundTag sign) {
        var hopper = Blocks.HOPPER.defaultBlockState();
        var diff = new KikoSchematicDiff(json("{}"), ALL, registries, 0);
        diff.block(BlockPos.ZERO, hopper, target, hopper, target.copy());
        assert diff.result().get("status").equals("match") : diff.result();
        var empty = target.copy();
        empty.put("Items", new ListTag());
        diff.block(BlockPos.ZERO, hopper, target, hopper, empty);
        var moved = target.copy();
        moved.getList("Items").orElseThrow().getCompound(0).orElseThrow().putByte("Slot", (byte) 1);
        diff.block(BlockPos.ZERO, hopper, target, hopper, moved);
        var blank = sign.copy();
        blank.remove("front_text");
        var oak = Blocks.OAK_SIGN.defaultBlockState();
        diff.block(BlockPos.ZERO, oak, sign, oak, blank);
        var output = result(diff.result());
        assert output.getAsJsonObject("error_counts").get("wrong_inventory").getAsInt() == 2 : output;
        var misplaced = output.getAsJsonArray("differences").get(1).getAsJsonObject();
        assert misplaced.getAsJsonObject("expected").getAsJsonObject("slot_3").get("count").getAsInt() == 4;
        assert misplaced.getAsJsonObject("actual").getAsJsonObject("slot_1").get("count").getAsInt() == 4;
        assert output.getAsJsonObject("error_counts").get("wrong_block_entity").getAsInt() == 1 : output;
        assert output.toString().contains("slot_3") && output.toString().contains("过滤物");
        var unknown = new KikoSchematicDiff(json("{}"), ALL, registries, 0);
        unknown.block(BlockPos.ZERO, hopper, empty, hopper, target);
        unknown.block(BlockPos.ZERO, hopper, null, hopper, target);
        var locked = target.copy();
        locked.putString("Lock", "secret");
        unknown.block(BlockPos.ZERO, hopper, target, hopper, locked);
        var result = unknown.result();
        assert result.get("status").equals("incomplete") && result.get("total_errors").equals(0) : result;
        assert !result.toString().contains("secret") && !result.toString().contains("过滤物");
    }
}
