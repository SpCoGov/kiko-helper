package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import top.spco.kiko.world.KikoSchematics.RegionPlacement;
import top.spco.kiko.world.KikoSchematics.Transform;
import top.spco.kiko.world.KikoSchematics.Unavailable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** 只保留本次查询的格子，按放置后的世界坐标读取，不接触现场区块。 */
final class KikoSchematicBlocks implements KikoSchematics.Visitor {
    private final BoundingBox window;
    private final KikoBlockData.Query details;
    private final Map<BlockPos, Integer> requested = new HashMap<>();
    private final BlockState[] states;
    private final Map<Integer, CompoundTag> entities = new HashMap<>();

    static Map<String, Object> read(String tool, JsonObject args, CompoundTag root, Transform placement,
                                    Map<String, Transform> overrides, String dimension, HolderLookup.Provider registries)
        throws InterruptedException {
        KikoSchematicBlocks scan;
        try {
            scan = switch (tool) {
                case "read_schematic_blocks" -> new KikoSchematicBlocks(args, null);
                case "read_schematic_block_data" -> new KikoSchematicBlocks(args, KikoBlockData.parseQuery(args));
                default -> throw new Unavailable("未知的投影查询。");
            };
        } catch (IllegalArgumentException invalid) {
            throw new Unavailable(invalid.getMessage());
        }
        KikoSchematics.visit(root, placement, overrides, scan);
        if (scan.details != null) {
            return scan.describe(dimension, registries, root.getIntOr("MinecraftDataVersion", 0));
        }
        var ids = new ArrayList<String>();
        for (var id : args.getAsJsonArray("blocks")) ids.add(id.getAsString());
        var box = scan.window;
        var result = KikoBlockScanner.scan(dimension, box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ(),
            args.get("filter_mode").getAsString(), ids, args.get("format").getAsString(), (x, y, z) -> {
                var state = scan.states[scan.index(x, y, z)];
                return state == null ? null : state.getBlock();
            });
        if (result.containsKey("error")) throw new Unavailable((String) result.get("error"));
        return result;
    }

    private KikoSchematicBlocks(JsonObject args, KikoBlockData.Query details) {
        this.details = details;
        if (details == null) {
            window = BoundingBox.fromCorners(corner(args, "1"), corner(args, "2"));
            String error = KikoBlockScanner.validateBox(window.minX(), window.minY(), window.minZ(),
                window.maxX(), window.maxY(), window.maxZ());
            if (error != null) throw new Unavailable(error);
        } else if (details.positions().isEmpty()) {
            window = BoundingBox.fromCorners(details.min(), details.max());
        } else {
            for (var pos : details.positions()) requested.put(pos, requested.size());
            window = BoundingBox.encapsulatingPositions(details.positions()).orElseThrow();
        }
        // 离散坐标可能相距数百万格，不能按其包围盒分配内存。
        states = new BlockState[requested.isEmpty() ? window.getXSpan() * window.getYSpan() * window.getZSpan() : requested.size()];
    }

    private static BlockPos corner(JsonObject args, String suffix) {
        return new BlockPos(args.get("x" + suffix).getAsInt(), args.get("y" + suffix).getAsInt(), args.get("z" + suffix).getAsInt());
    }

    @Override public Iterable<BlockPos> positions(RegionPlacement placed) {
        var box = placed.bounds();
        if (!box.intersects(window)) return List.of();
        if (!requested.isEmpty()) {
            return details.positions().stream().filter(box::isInside).map(placed::local).toList();
        }
        var a = placed.local(new BlockPos(Math.max(box.minX(), window.minX()), Math.max(box.minY(), window.minY()),
            Math.max(box.minZ(), window.minZ())));
        var b = placed.local(new BlockPos(Math.min(box.maxX(), window.maxX()), Math.min(box.maxY(), window.maxY()),
            Math.min(box.maxZ(), window.maxZ())));
        return BlockPos.betweenClosed(a, b);
    }

    @Override public boolean accepts(BlockState state) {
        return details == null || !details.entitiesOnly() || state.hasBlockEntity();
    }

    private int index(int x, int y, int z) {
        return ((y - window.minY()) * window.getZSpan() + (z - window.minZ())) * window.getXSpan() + (x - window.minX());
    }

    private int index(BlockPos pos) {
        return requested.isEmpty() ? index(pos.getX(), pos.getY(), pos.getZ()) : requested.getOrDefault(pos, -1);
    }

    @Override public void block(BlockPos pos, BlockState state) {
        int i = index(pos);
        if (i < 0) return;
        var previous = states[i];
        if (previous == null || previous.isAir()) states[i] = state;
        else if (previous != state && !state.isAir()) {
            throw new Unavailable("投影的重叠区域在同一位置要求不同的方块状态。");
        }
    }

    @Override public void region(String name, CompoundTag data, BlockPos origin, BlockPos size, RegionPlacement placed)
        throws InterruptedException {
        if (details == null) return;
        visitTiles(data, size, placed, (pos, nbt) -> {
            if (!window.isInside(pos)) return;
            int slot = index(pos);
            if (slot < 0) return;
            var previous = entities.putIfAbsent(slot, nbt);
            if (previous != null && !previous.equals(nbt)) throw new Unavailable("投影中同一位置的方块实体数据冲突。");
        });
    }

    static void visitTiles(CompoundTag data, BlockPos size, RegionPlacement placed, BiConsumer<BlockPos, CompoundTag> visitor)
        throws InterruptedException {
        String key = data.contains("TileEntities") ? "TileEntities" : "BlockEntities";
        if (!data.contains(key)) return;
        var list = data.getList(key).orElseThrow(() -> new Unavailable("图纸的方块实体列表无效。"));
        for (int i = 0; i < list.size(); i++) {
            if ((i & 1023) == 0 && Thread.interrupted()) throw new InterruptedException();
            var tag = list.getCompound(i).orElseThrow(() -> new Unavailable("图纸的方块实体记录无效。"));
            // 图纸内方块实体的 x/y/z 与压缩方块数组一样，从子区域最小角开始计数。
            int x = tag.getIntOr("x", -1), y = tag.getIntOr("y", -1), z = tag.getIntOr("z", -1);
            if (x < 0 || x >= Math.abs(size.getX()) || y < 0 || y >= Math.abs(size.getY())
                || z < 0 || z >= Math.abs(size.getZ())) {
                throw new Unavailable("图纸的方块实体坐标无效或超出子区域。");
            }
            var pos = placed.world(placed.first().offset(x, y, z));
            visitor.accept(pos, tag.getCompound("TileNBT").orElse(tag));
        }
    }

    private Map<String, Object> describe(String dimension, HolderLookup.Provider registries, int dataVersion)
        throws InterruptedException {
        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", dimension);
        var rows = new KikoBlockData.BlockRows(details.limit());
        var outside = new ArrayList<List<Integer>>();
        boolean discrete = !requested.isEmpty();
        if (discrete) {
            result.put("mode", "positions");
            result.put("requested", requested.size());
        } else {
            result.put("mode", "region");
            result.put("from", List.of(window.minX(), window.minY(), window.minZ()));
            result.put("to", List.of(window.maxX(), window.maxY(), window.maxZ()));
            result.put("only_block_entities", details.entitiesOnly());
        }
        for (int i = 0; i < states.length; i++) {
            if ((i & 4095) == 0 && Thread.interrupted()) throw new InterruptedException();
            var state = states[i];
            if (state == null) {
                if (discrete) {
                    var pos = details.positions().get(i);
                    outside.add(List.of(pos.getX(), pos.getY(), pos.getZ()));
                }
                continue;
            }
            if (details.filter().isEmpty() ? !discrete && state.isAir() : !details.filter().contains(state.getBlock())) continue;
            rows.count(state.getBlock());
            if (rows.details.size() >= rows.limit) continue;
            int line = discrete ? 0 : i / window.getXSpan();
            var pos = discrete ? details.positions().get(i)
                : new BlockPos(window.minX() + i % window.getXSpan(), window.minY() + line / window.getZSpan(),
                    window.minZ() + line % window.getZSpan());
            rows.details.add(KikoBlockData.describeSchematic(pos, state, entities.get(i), registries, dataVersion));
        }
        if (!outside.isEmpty()) result.put("uncovered_positions", outside);
        return rows.finish(result);
    }
}
