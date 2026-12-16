package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import top.spco.kiko.world.KikoSchematicEntities.Entry;
import top.spco.kiko.world.KikoSchematics.Placement;
import top.spco.kiko.world.KikoSchematics.Region;
import top.spco.kiko.world.KikoSchematics.RegionPlacement;
import top.spco.kiko.world.KikoSchematics.Unavailable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** 工作线程解码图纸并汇总差异，主线程分批快照现场，绝不请求加载区块。 */
final class KikoSchematicComparison implements KikoSchematics.Visitor {
    private static final int MAX_ENTITIES = 2048;
    private final KikoSchematicLayers layers;
    final Map<BlockPos, BlockState> cells = new LinkedHashMap<>();
    final Map<BlockPos, CompoundTag> tiles = new HashMap<>();

    KikoSchematicComparison(KikoSchematicLayers layers) { this.layers = layers; }

    @Override public Iterable<BlockPos> positions(RegionPlacement placed) { return layers.positions(placed); }

    @Override public boolean accepts(BlockState state) { return true; } // 正常空气也要检查多放的方块。

    @Override public void region(String name, CompoundTag data, BlockPos origin, BlockPos size, RegionPlacement placed)
        throws InterruptedException {
        KikoSchematicBlocks.visitTiles(data, size, placed, (pos, nbt) -> {
            if (!layers.contains(pos)) return;
            var previous = tiles.putIfAbsent(pos, nbt);
            if (previous != null && !previous.equals(nbt)) throw new Unavailable("投影中同一位置的方块实体数据冲突。");
        });
    }

    @Override public void block(BlockPos pos, BlockState state) {
        var previous = cells.putIfAbsent(pos, state);
        if (previous != null && !state.isAir()) {
            if (previous.isAir()) cells.put(pos, state);
            else if (previous != state) throw new Unavailable("投影的重叠区域在同一位置要求不同的方块状态。");
        }
        if (cells.size() > KikoSchematics.MAX_BLOCKS) throw new Unavailable("选区超过 100 万格（含空气），请分层比对。");
    }

    static Map<String, Object> compare(MinecraftServer server, JsonObject args, CompoundTag root, Placement placement,
                                       BooleanSupplier active) throws InterruptedException, ExecutionException, TimeoutException {
        var regions = KikoSchematics.regions(root, placement.root(), placement.regions());
        var layers = KikoSchematicLayers.parse(args, regions);
        var scan = new KikoSchematicComparison(layers);
        KikoSchematics.visit(root, regions, scan);
        int version = root.getIntOr("MinecraftDataVersion", 0);
        var diff = new KikoSchematicDiff(args, layers, placement.registries(), version);
        var expected = new ArrayList<Entry>();
        int missing = KikoSchematicEntities.visit(regions, layers, version, entry -> addEntity(expected, entry));
        diff.skip("regions_without_entity_list", missing, null);
        var scope = scan.entityScope(regions);
        if (scan.cells.isEmpty() && scope.isEmpty()) diff.skip("empty_selection", 1, null);
        var unloaded = new HashSet<Long>();
        scan.checkBlocks(server, placement.level(), active, diff, unloaded);
        var actual = new ArrayList<Entry>();
        var seen = new HashSet<UUID>();
        var chunks = List.copyOf(scope.keySet());
        var unavailable = new HashSet<Long>();
        for (int i = 0; i < chunks.size(); i += 8) {
            var batch = chunks.subList(i, Math.min(i + 8, chunks.size()));
            server.submit(() -> {
                if (!active.getAsBoolean()) throw new Unavailable("任务已取消。");
                for (long key : batch) {
                    var chunk = ChunkPos.unpack(key);
                    var level = placement.level();
                    if (level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null || !level.areEntitiesLoaded(key)) {
                        unavailable.add(key);
                        continue;
                    }
                    int x = chunk.getMinBlockX(), z = chunk.getMinBlockZ();
                    var box = new AABB(x, level.getMinY(), z, x + 16, level.getMaxY() + 1, z + 16);
                    var entities = level.getEntities((Entity) null, box, entity -> !(entity instanceof Player)
                        && !entity.isPassenger() && ChunkPos.pack(entity.blockPosition()) == key
                        && scan.inScope(scope.get(key), entity.blockPosition()));
                    for (var entity : entities) {
                        if (seen.add(entity.getUUID())) addEntity(actual, KikoSchematicEntities.snapshot(entity));
                    }
                }
            }).get(5, TimeUnit.SECONDS);
        }
        diff.skip("unloaded_entity_chunks", unavailable.size(), null);
        expected.removeIf(entry -> {
            var pos = BlockPos.containing(entry.position());
            long key = ChunkPos.pack(pos);
            if (unavailable.contains(key)) return true;
            if (scope.containsKey(key) && scan.inScope(scope.get(key), pos)) return false;
            diff.skip("entity_outside_selection", 1, pos);
            return true;
        });
        diff.entities(expected, actual);
        var result = diff.result();
        result.put("selected_blocks", scan.cells.size());
        unloaded.addAll(unavailable);
        result.put("unloaded_chunks", unloaded.size());
        if (!unloaded.isEmpty()) result.put("unloaded_chunk_examples", unloaded.stream().sorted().limit(16)
            .map(ChunkPos::unpack).map(chunk -> List.of(chunk.x(), chunk.z())).toList());
        return result;
    }

    private record Snapshot(BlockState state, CompoundTag data) {}

    private void checkBlocks(MinecraftServer server, ServerLevel level, BooleanSupplier active, KikoSchematicDiff diff,
                             Set<Long> unloaded) throws InterruptedException, ExecutionException, TimeoutException {
        var iterator = cells.entrySet().iterator();
        while (iterator.hasNext()) {
            var batch = new ArrayList<Map.Entry<BlockPos, BlockState>>();
            int tileCount = 0;
            while (iterator.hasNext() && batch.size() < 2048 && tileCount < 64) {
                var cell = iterator.next();
                batch.add(cell);
                if (cell.getValue().hasBlockEntity()) tileCount++;
            }
            var snapshots = server.submit(() -> {
                if (!active.getAsBoolean()) throw new Unavailable("任务已取消。");
                var rows = new Snapshot[batch.size()];
                for (int i = 0; i < rows.length; i++) {
                    var pos = batch.get(i).getKey();
                    if (!level.isInWorldBounds(pos)) throw new Unavailable("选区超出世界边界或建造高度。");
                    var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
                    if (chunk == null) continue;
                    var state = chunk.getBlockState(pos);
                    var be = state.hasBlockEntity() && state.is(batch.get(i).getValue().getBlock())
                        ? chunk.getBlockEntity(pos) : null;
                    rows[i] = new Snapshot(state, be == null ? null : be.saveWithFullMetadata(level.registryAccess()));
                }
                return rows;
            }).get(5, TimeUnit.SECONDS);
            for (int i = 0; i < snapshots.length; i++) {
                var cell = batch.get(i);
                var pos = cell.getKey();
                var snapshot = snapshots[i];
                if (snapshot == null) unloaded.add(ChunkPos.pack(pos));
                diff.block(pos, cell.getValue(), tiles.get(pos), snapshot == null ? null : snapshot.state(),
                    snapshot == null ? null : snapshot.data());
            }
        }
    }

    // 同一实体只由其所在区块处理一次。缺少 Entities 的子区域不把现场生物判成多余。
    private Map<Long, List<BoundingBox>> entityScope(List<Region> regions) {
        var result = new LinkedHashMap<Long, List<BoundingBox>>();
        for (var region : regions) {
            if (!region.data().contains("Entities")) continue;
            var box = region.placed().bounds();
            var seen = new HashSet<Long>();
            for (var slice : layers.slices(box)) {
                for (int x = slice.minX() >> 4; x <= slice.maxX() >> 4; x++) {
                    for (int z = slice.minZ() >> 4; z <= slice.maxZ() >> 4; z++) {
                        long key = ChunkPos.pack(x, z);
                        if (seen.add(key)) result.computeIfAbsent(key, ignored -> new ArrayList<>()).add(box);
                        if (result.size() > 8192) throw new Unavailable("选区跨越太多区块，请分层比对。");
                    }
                }
            }
        }
        return result;
    }

    private boolean inScope(List<BoundingBox> boxes, BlockPos pos) {
        return layers.contains(pos) && boxes.stream().anyMatch(box -> box.isInside(pos));
    }

    private static void addEntity(List<Entry> entries, Entry entry) {
        if (entries.size() >= MAX_ENTITIES) throw new Unavailable("选区实体超过 2048 个，请分层比对。");
        entries.add(entry);
    }
}
