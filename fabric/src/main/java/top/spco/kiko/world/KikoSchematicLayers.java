package top.spco.kiko.world;

import com.google.common.collect.Iterables;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import top.spco.kiko.world.KikoSchematics.Region;
import top.spco.kiko.world.KikoSchematics.RegionPlacement;
import top.spco.kiko.world.KikoSchematics.Unavailable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;

/** 层号相对于放置后所有子区域共同的 world_bounds.min，先选世界平面，再逆变换到图纸数组。 */
record KikoSchematicLayers(String axis, int min, long span, NavigableSet<Integer> layers) {
    static KikoSchematicLayers parse(JsonObject args, List<Region> regions) {
        String axis = KikoWorldJson.stringArg(args, "axis", "y");
        if (!List.of("x", "y", "z").contains(axis)) throw new Unavailable("axis 只能是 x、y、z。");
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (var region : regions) {
            var box = region.placed().bounds();
            min = Math.min(min, low(axis, box));
            max = Math.max(max, high(axis, box));
        }
        long span = (long) max - min + 1;
        var layers = new TreeSet<Integer>();
        if (args.has("layers")) {
            if (!args.get("layers").isJsonArray()) throw new Unavailable("layers 必须是层号数组。");
            for (var value : args.getAsJsonArray("layers")) {
                Integer index = KikoWorldJson.intArg(value);
                if (index == null || index < 0 || index >= span) {
                    throw new Unavailable(axis + " 轴层号必须是 0 至 " + (span - 1) + " 的整数。");
                }
                layers.add(index);
            }
        }
        return new KikoSchematicLayers(axis, min, span, layers);
    }

    private static int low(String axis, BoundingBox b) {
        return switch (axis) { case "x" -> b.minX(); case "z" -> b.minZ(); default -> b.minY(); };
    }

    private static int high(String axis, BoundingBox b) {
        return switch (axis) { case "x" -> b.maxX(); case "z" -> b.maxZ(); default -> b.maxY(); };
    }

    long index(BlockPos p) {
        int coordinate = switch (axis) { case "x" -> p.getX(); case "z" -> p.getZ(); default -> p.getY(); };
        return (long) coordinate - min;
    }

    boolean contains(BlockPos p) {
        long i = index(p);
        return layers.isEmpty() || (i >= 0 && i <= Integer.MAX_VALUE && layers.contains((int) i));
    }

    List<BoundingBox> slices(BoundingBox box) {
        if (layers.isEmpty()) return List.of(box);
        long start = (long) low(axis, box) - min;
        long end = (long) high(axis, box) - min;
        if (start > layers.last() || end < layers.first()) return List.of();
        return layers.subSet((int) start, true, (int) Math.min(end, Integer.MAX_VALUE), true).stream().map(i -> {
            int c = min + i;
            return switch (axis) {
                case "x" -> new BoundingBox(c, box.minY(), box.minZ(), c, box.maxY(), box.maxZ());
                case "z" -> new BoundingBox(box.minX(), box.minY(), c, box.maxX(), box.maxY(), c);
                default -> new BoundingBox(box.minX(), c, box.minZ(), box.maxX(), c, box.maxZ());
            };
        }).toList();
    }

    Iterable<BlockPos> positions(RegionPlacement placed) {
        if (layers.isEmpty()) return BlockPos.betweenClosed(placed.first(), placed.last());
        return Iterables.concat(slices(placed.bounds()).stream().map(b -> BlockPos.betweenClosed(
            placed.local(new BlockPos(b.minX(), b.minY(), b.minZ())),
            placed.local(new BlockPos(b.maxX(), b.maxY(), b.maxZ())))).toList());
    }

    Map<String, Object> summary() {
        var result = new LinkedHashMap<String, Object>();
        result.put("axis", axis);
        result.put("layers", layers);
        result.put("layer_zero", min);
        result.put("layer_count", span);
        return result;
    }
}
