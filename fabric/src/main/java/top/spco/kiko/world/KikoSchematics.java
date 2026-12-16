package top.spco.kiko.world;

import ch.endte.syncmatica.Syncmatica;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Syncmatica 共享投影详情与缺料统计工具：支持读取压缩的 Litematica 图纸文件、
 * 应用版本升级（DataFixer）及多子区域镜像/旋转变换，并按批次与世界已加载区块对比计算缺失材料清单。
 */
public final class KikoSchematics {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int MAX_VOLUME = 16_000_000;
    static final int MAX_BLOCKS = 1_000_000;
    private static final int BATCH_SIZE = 4096;
    private static final long MAX_NBT_BYTES = 64L * 1024 * 1024;
    private static final String INVALID_SCHEMATIC = "图纸的方块数据无效或格式不受支持。";
    private static final List<IntegerProperty> STACK_COUNTS = List.of(
        BlockStateProperties.LAYERS, BlockStateProperties.CANDLES, BlockStateProperties.PICKLES,
        BlockStateProperties.EGGS, BlockStateProperties.FLOWER_AMOUNT);

    public record Transform(BlockPos origin, Mirror mirror, Rotation rotation) {}
    public record Multipart(BlockPos pos, Item item) {}
    record Placement(Path file, String dimension, ServerLevel level, Transform root, Map<String, Transform> regions,
                             HolderLookup.Provider registries) {}
    static final class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
    }

    public static boolean isFileQuery(String tool) {
        return "get_schematic_info".equals(tool) || "get_missing_materials".equals(tool)
            || "read_schematic_blocks".equals(tool) || "read_schematic_block_data".equals(tool)
            || "read_schematic_entities".equals(tool) || "compare_schematic".equals(tool);
    }

    /** 主线程只快照放置数据，图纸解压和遍历均在任务线程完成。 */
    public static Map<String, ?> query(MinecraftServer server, String tool, JsonObject args, BooleanSupplier active) throws InterruptedException {
        boolean compareWorld = "get_missing_materials".equals(tool) || "compare_schematic".equals(tool);
        String id = KikoWorldJson.stringArg(args, "placement_id", "");
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
            if (!uuid.toString().equalsIgnoreCase(id)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException ignored) {
            return Map.of("error", "请使用 find_schematics 返回的投影放置 UUID。");
        }
        try {
            var placement = server.submit(() -> {
                if (!active.getAsBoolean()) throw new Unavailable("任务已取消。");
                return snapshot(server, uuid, compareWorld);
            }).get(5, TimeUnit.SECONDS);
            CompoundTag root = NbtIo.readCompressed(placement.file(), NbtAccounter.create(MAX_NBT_BYTES));
            if (!active.getAsBoolean()) throw new Unavailable("任务已取消。");
            if (!"get_missing_materials".equals(tool)) {
                var info = switch (tool) {
                    case "get_schematic_info" -> describe(root, placement.root(), placement.regions());
                    case "read_schematic_entities" -> KikoSchematicEntities.read(args, root, placement);
                    case "compare_schematic" -> KikoSchematicComparison.compare(server, args, root, placement, active);
                    default -> KikoSchematicBlocks.read(tool, args, root, placement.root(), placement.regions(),
                        placement.dimension(), placement.registries());
                };
                info.put("placement_id", uuid.toString());
                info.put("dimension", placement.dimension());
                return info;
            }
            var blocks = new ArrayList<>(decode(root, placement.root(), placement.regions()).entrySet());
            Map<String, Integer> materials = new TreeMap<>();
            Set<Multipart> multipart = new HashSet<>();
            for (int from = 0; from < blocks.size(); from += BATCH_SIZE) {
                var batch = blocks.subList(from, Math.min(from + BATCH_SIZE, blocks.size()));
                server.submit(() -> {
                    if (!active.getAsBoolean()) throw new Unavailable("任务已取消。");
                    compare(placement.level(), batch, multipart, materials);
                }).get(5, TimeUnit.SECONDS);
            }
            return materials;
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Unavailable unavailable) return Map.of("error", unavailable.getMessage());
            LOG.warn("查询 Syncmatica 投影 {} 失败", uuid, failure.getCause());
            return Map.of("error", "无法读取投影或对应的世界方块。");
        } catch (Unavailable unavailable) {
            return Map.of("error", unavailable.getMessage());
        } catch (IOException failure) {
            return Map.of("error", "无法读取服务端保存的图纸文件。");
        } catch (TimeoutException failure) {
            return Map.of("error", "读取投影或世界方块超时，请稍后重试。");
        }
    }

    /**
     * 在主线程快照目标共享投影的本地图纸路径、目标维度及主/子区域空间变换参数。
     */
    private static Placement snapshot(MinecraftServer server, UUID id, boolean compareWorld) {
        var context = Syncmatica.getContext(Syncmatica.SERVER_CONTEXT);
        if (context == null || !context.isStarted()) throw new Unavailable("Syncmatica 服务端尚未就绪。");
        var placement = context.getSyncmaticManager().getPlacement(id);
        if (placement == null) throw new Unavailable("找不到这个共享投影。");
        ServerLevel level = null;
        if (compareWorld) {
            var dimension = Identifier.tryParse(placement.getDimension());
            level = dimension == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
            if (level == null) throw new Unavailable("投影所在维度未加载。");
        }
        Path file = context.getFileStorage().getLocalLitematic(placement);
        if (file == null) throw new Unavailable("服务端还没有收到并校验这张图纸。");
        Map<String, Transform> regions = new HashMap<>();
        var changes = placement.getSubRegionData().getModificationData();
        if (changes != null) {
            changes.forEach((name, change) -> regions.put(name, new Transform(change.position, change.mirror, change.rotation)));
        }
        return new Placement(file, placement.getDimension(), level,
            new Transform(placement.getPosition(), placement.getMirror(), placement.getRotation()), regions, server.registryAccess());
    }

    record RegionPlacement(Transform root, Transform sub, BlockPos anchor, BlockPos first, BlockPos last) {
        BlockPos world(BlockPos local) {
            return offset(anchor, transform(transform(local, root), sub));
        }

        BoundingBox bounds() {
            return BoundingBox.fromCorners(world(first), world(last));
        }

        // 只对选区与子区域交集内的点做逆变换，先撤销子区域，再撤销整体变换。
        BlockPos local(BlockPos world) {
            return undo(undo(world.subtract(anchor), sub), root);
        }

        private static BlockPos undo(BlockPos pos, Transform t) {
            Rotation inverse = switch (t.rotation()) {
                case CLOCKWISE_90 -> Rotation.COUNTERCLOCKWISE_90;
                case COUNTERCLOCKWISE_90 -> Rotation.CLOCKWISE_90;
                default -> t.rotation();
            };
            var unrotated = StructureTemplate.transform(pos, Mirror.NONE, inverse, BlockPos.ZERO);
            return StructureTemplate.transform(unrotated, t.mirror(), Rotation.NONE, BlockPos.ZERO);
        }
    }

    interface Visitor {
        default Iterable<BlockPos> positions(RegionPlacement placed) {
            return BlockPos.betweenClosed(placed.first(), placed.last());
        }
        default boolean accepts(BlockState state) { return !state.isAir(); }
        default void region(String name, CompoundTag data, BlockPos origin, BlockPos size, RegionPlacement placed)
            throws InterruptedException {}
        void block(BlockPos pos, BlockState state);
    }

    /** 闭区间包围盒，尺寸用 long 计算以免相距很远的子区域导致跨度溢出。 */
    private static final class Bounds {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        void include(BlockPos pos) {
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
        }

        List<Long> size() {
            return List.of((long) maxX - minX + 1, (long) maxY - minY + 1, (long) maxZ - minZ + 1);
        }

        Map<String, ?> toMap() {
            return Map.of("min", List.of(minX, minY, minZ), "max", List.of(maxX, maxY, maxZ), "size", size());
        }
    }

    /** 只累计图纸记录数和边界，不分配缺料比对所用的逐方块坐标表。 */
    private static final class Summary implements Visitor {
        final Bounds original = new Bounds();
        final Bounds world = new Bounds();
        final Bounds occupied = new Bounds();
        final Map<String, Map<String, ?>> subregions = new TreeMap<>();
        int blocks;
        int entities;

        @Override
        public void region(String name, CompoundTag data, BlockPos origin, BlockPos size, RegionPlacement placed) {
            // Size 是带方向且包含起点的长度。镜像及 90° 的倍数旋转只会反转或交换轴，两对角点足以定界。
            var end = new BlockPos(size.getX() - Integer.signum(size.getX()), size.getY() - Integer.signum(size.getY()),
                size.getZ() - Integer.signum(size.getZ()));
            original.include(origin);
            original.include(offset(origin, end));
            var far = placed.world(end);
            world.include(placed.anchor());
            world.include(far);
            var bounds = new Bounds();
            bounds.include(placed.anchor());
            bounds.include(far);
            subregions.put(name, Map.of("name", name, "rotation", placed.sub().rotation().getSerializedName(),
                "mirror", placed.sub().mirror().getSerializedName(), "world_bounds", bounds.toMap()));
            if (data.contains("Entities")) {
                var list = data.getList("Entities").orElseThrow(() -> new Unavailable("图纸的实体列表无效。"));
                entities += list.size();
            }
        }

        @Override
        public void block(BlockPos pos, BlockState state) {
            blocks++;
            occupied.include(pos);
        }
    }

    static Map<String, Object> describe(CompoundTag root, Transform placement, Map<String, Transform> overrides)
        throws InterruptedException {
        var summary = new Summary();
        visit(root, placement, overrides, summary);
        var info = new LinkedHashMap<String, Object>();
        var origin = placement.origin();
        info.put("position", List.of(origin.getX(), origin.getY(), origin.getZ()));
        info.put("rotation", placement.rotation().getSerializedName());
        info.put("mirror", placement.mirror().getSerializedName());
        info.put("total_blocks", summary.blocks);
        info.put("total_entities", summary.entities);
        info.put("size", summary.original.size());
        info.put("world_bounds", summary.world.toMap());
        info.put("occupied_bounds", summary.blocks == 0 ? null : summary.occupied.toMap());
        info.put("subregion_count", summary.subregions.size());
        info.put("subregions", List.copyOf(summary.subregions.values()));
        return info;
    }

    /** 还原放置变换后的世界坐标到目标方块状态映射。 */
    public static Map<BlockPos, BlockState> decode(CompoundTag root, Transform placement, Map<String, Transform> overrides)
        throws InterruptedException {
        Map<BlockPos, BlockState> result = new LinkedHashMap<>();
        visit(root, placement, overrides, (pos, state) -> {
            var previous = result.putIfAbsent(pos, state);
            if (previous != null && previous != state) throw new Unavailable("投影的重叠区域在同一位置要求不同的方块状态。");
            if (result.size() > MAX_BLOCKS) throw new Unavailable("投影待比对的方块数超过单次查询上限。");
        });
        return result;
    }

    static void visit(CompoundTag root, Transform placement, Map<String, Transform> overrides, Visitor visitor)
        throws InterruptedException {
        visit(root, regions(root, placement, overrides), visitor);
    }

    record Region(String name, CompoundTag data, BlockPos origin, BlockPos size, RegionPlacement placed, int volume) {}

    static List<Region> regions(CompoundTag root, Transform placement, Map<String, Transform> overrides)
        throws InterruptedException {
        int version = root.getIntOr("Version", 0);
        int dataVersion = root.getIntOr("MinecraftDataVersion", 0);
        int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        if (version < 1 || version > 7 || dataVersion > currentVersion) throw new Unavailable(INVALID_SCHEMATIC);
        CompoundTag regions = root.getCompound("Regions").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
        if (regions.isEmpty()) throw new Unavailable("图纸没有子区域。");
        int remaining = MAX_VOLUME;
        var result = new ArrayList<Region>();
        for (String name : new TreeSet<>(regions.keySet())) {
            if (Thread.interrupted()) throw new InterruptedException();
            var region = regions.getCompound(name).orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
            var size = vector(region, "Size");
            var origin = vector(region, "Position");
            var transform = overrides.getOrDefault(name, new Transform(origin, Mirror.NONE, Rotation.NONE));
            long width = Math.abs((long) size.getX());
            long height = Math.abs((long) size.getY());
            long depth = Math.abs((long) size.getZ());
            if (width == 0 || height == 0 || depth == 0 || width * height > remaining / depth) {
                throw new Unavailable("图纸区域为空或方块总量超过单次查询上限。");
            }
            int plane = (int) (width * depth);
            int volume = (int) (plane * height);
            remaining -= volume;
            var first = new BlockPos(Math.min(0, size.getX() + 1), Math.min(0, size.getY() + 1), Math.min(0, size.getZ() + 1));
            var last = new BlockPos(Math.max(0, size.getX() - 1), Math.max(0, size.getY() - 1), Math.max(0, size.getZ() - 1));
            var placed = new RegionPlacement(placement, transform, offset(placement.origin(), transform(transform.origin(), placement)),
                first, last);
            result.add(new Region(name, region, origin, size, placed, volume));
        }
        return result;
    }

    static void visit(CompoundTag root, List<Region> regions, Visitor visitor) throws InterruptedException {
        int dataVersion = root.getIntOr("MinecraftDataVersion", 0);
        int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        for (var entry : regions) {
            var region = entry.data();
            var placed = entry.placed();
            var placement = placed.root();
            var transform = placed.sub();
            var first = placed.first();
            int volume = entry.volume();
            int width = Math.abs(entry.size().getX());
            int plane = width * Math.abs(entry.size().getZ());
            var positions = visitor.positions(placed).iterator();
            if (!positions.hasNext()) continue;
            var tags = region.getList("BlockStatePalette").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
            if (tags.isEmpty()) throw new Unavailable(INVALID_SCHEMATIC);
            int bits = Math.max(2, Integer.SIZE - Integer.numberOfLeadingZeros(tags.size() - 1));
            long[] packed = region.getLongArray("BlockStates").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
            if (packed.length != ((long) volume * bits + 63) / 64) throw new Unavailable(INVALID_SCHEMATIC);
            BlockState[] palette = new BlockState[tags.size()];
            Mirror subMirror = transform.mirror();
            if (placement.rotation() == Rotation.CLOCKWISE_90 || placement.rotation() == Rotation.COUNTERCLOCKWISE_90) {
                subMirror = switch (subMirror) {
                    case FRONT_BACK -> Mirror.LEFT_RIGHT;
                    case LEFT_RIGHT -> Mirror.FRONT_BACK;
                    case NONE -> Mirror.NONE;
                };
            }
            Rotation rotation = placement.rotation().getRotated(transform.rotation());
            for (int index = 0; index < palette.length; index++) {
                if (Thread.interrupted()) throw new InterruptedException();
                var tag = tags.getCompound(index).orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
                var encoded = new Dynamic<>(NbtOps.INSTANCE, tag);
                if (dataVersion > 0 && dataVersion < currentVersion) {
                    encoded = DataFixers.getDataFixer().update(References.BLOCK_STATE, encoded, dataVersion, currentVersion);
                }
                // 部分 Litematica 版本即使携带新数据版本号仍使用旧版 Name/Properties 调色板键名，此处做兼容归一化。
                if (encoded.getValue() instanceof CompoundTag fields && !fields.contains("id") && fields.contains("Name")) {
                    var normalized = new CompoundTag();
                    normalized.put("id", fields.get("Name"));
                    if (fields.contains("Properties")) normalized.put("properties", fields.get("Properties"));
                    encoded = new Dynamic<>(NbtOps.INSTANCE, normalized);
                }
                var state = BlockState.FULL_CODEC.parse(encoded)
                    .result().orElseThrow(() -> new Unavailable("图纸包含当前服务端无法识别的方块或方块状态。"));
                palette[index] = state.mirror(placement.mirror()).mirror(subMirror).rotate(rotation);
            }
            visitor.region(entry.name(), region, entry.origin(), entry.size(), placed);
            long mask = (1L << bits) - 1;
            int scanned = 0;
            while (positions.hasNext()) {
                if ((scanned++ & 4095) == 0 && Thread.interrupted()) throw new InterruptedException();
                var local = positions.next();
                int index = (local.getY() - first.getY()) * plane + (local.getZ() - first.getZ()) * width
                    + local.getX() - first.getX();
                long bit = (long) index * bits;
                int word = (int) (bit >>> 6);
                int shift = (int) (bit & 63);
                long value = packed[word] >>> shift;
                if (shift + bits > 64) value |= packed[word + 1] << (64 - shift);
                int paletteIndex = (int) (value & mask);
                if (paletteIndex >= palette.length) throw new Unavailable(INVALID_SCHEMATIC);
                var state = palette[paletteIndex];
                if (state.is(Blocks.STRUCTURE_VOID) || !visitor.accepts(state)) continue;
                visitor.block(placed.world(local), state);
            }
        }
    }

    private static BlockPos vector(CompoundTag tag, String name) {
        var vector = tag.getCompound(name).orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
        return new BlockPos(
            vector.getInt("x").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC)),
            vector.getInt("y").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC)),
            vector.getInt("z").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC)));
    }

    private static BlockPos transform(BlockPos pos, Transform transform) {
        if (Math.abs((long) pos.getX()) >= Integer.MAX_VALUE || Math.abs((long) pos.getZ()) >= Integer.MAX_VALUE) {
            throw new Unavailable("图纸的放置坐标超出世界范围。");
        }
        return StructureTemplate.transform(pos, transform.mirror(), transform.rotation(), BlockPos.ZERO);
    }

    private static BlockPos offset(BlockPos origin, BlockPos local) {
        try {
            return new BlockPos(Math.addExact(origin.getX(), local.getX()), Math.addExact(origin.getY(), local.getY()),
                Math.addExact(origin.getZ(), local.getZ()));
        } catch (ArithmeticException failure) {
            throw new Unavailable("图纸的放置坐标超出世界范围。");
        }
    }

    private static void compare(ServerLevel level, List<Map.Entry<BlockPos, BlockState>> blocks,
                                Set<Multipart> multipart, Map<String, Integer> materials) {
        Map<Long, LevelChunk> chunks = new HashMap<>();
        for (var block : blocks) {
            BlockPos pos = block.getKey();
            if (!level.isInWorldBounds(pos)) {
                throw new Unavailable("投影有方块超出世界边界或建造高度。");
            }
            int x = pos.getX() >> 4;
            int z = pos.getZ() >> 4;
            long key = ((long) x << 32) | Integer.toUnsignedLong(z);
            var chunk = chunks.computeIfAbsent(key, ignored -> level.getChunkSource().getChunkNow(x, z));
            if (chunk == null) throw new Unavailable("投影区块尚未加载，请靠近投影并加载整个施工范围后再查。");
            countMissing(pos, block.getValue(), chunk.getBlockState(pos), multipart, materials);
        }
    }

    /**
     * 对比单个坐标的期望方块状态与实际方块状态，处理含水方块、双格方块（门/床/高草）、花盆、双层台阶及可堆叠层数方块的缺料折算。
     */
    public static void countMissing(BlockPos pos, BlockState state, BlockState actual, Set<Multipart> multipart, Map<String, Integer> materials) {
        if (state == actual) return;
        boolean targetWaterlogged = state.getOptionalValue(BlockStateProperties.WATERLOGGED).orElse(false);
        boolean actualHasWaterSource = actual.getFluidState().isSource()
            && actual.getFluidState().is(FluidTags.WATER);
        if (targetWaterlogged
            && actual.is(state.getBlock())
            && actual.getOptionalValue(BlockStateProperties.WATERLOGGED).isPresent()
            && actual.setValue(BlockStateProperties.WATERLOGGED, true) == state) {
            if (!actualHasWaterSource) add(materials, Items.WATER_BUCKET, 1);
            return;
        }
        Item item = state.getBlock().asItem();
        var half = state.getOptionalValue(BlockStateProperties.DOUBLE_BLOCK_HALF);
        var bed = state.getOptionalValue(BlockStateProperties.BED_PART);
        if (half.isPresent() || bed.isPresent()) {
            if (targetWaterlogged && !actualHasWaterSource) add(materials, Items.WATER_BUCKET, 1);
            BlockPos base = pos;
            if (half.orElse(null) == DoubleBlockHalf.UPPER) base = pos.below();
            if (bed.orElse(null) == BedPart.HEAD) base = pos.relative(state.getValue(BlockStateProperties.HORIZONTAL_FACING).getOpposite());
            if (!multipart.add(new Multipart(base, item))) return;
            add(materials, item, 1);
            return;
        }
        if (state.getBlock() instanceof FlowerPotBlock pot && !state.is(Blocks.FLOWER_POT)) {
            if (!actual.is(Blocks.FLOWER_POT)) add(materials, Items.FLOWER_POT, 1);
            add(materials, pot.getPotted().asItem(), 1);
            return;
        }
        if (state.is(Blocks.WATER) || state.is(Blocks.LAVA)) {
            if (state.getFluidState().isSource()) {
                add(materials, state.is(Blocks.WATER) ? Items.WATER_BUCKET : Items.LAVA_BUCKET, 1);
            }
            return;
        }
        if (targetWaterlogged && !actualHasWaterSource) {
            add(materials, Items.WATER_BUCKET, 1);
        }
        int count = state.getOptionalValue(BlockStateProperties.SLAB_TYPE).orElse(null) == SlabType.DOUBLE ? 2 : 1;
        if (count == 2 && actual.is(state.getBlock())
            && actual.getOptionalValue(BlockStateProperties.SLAB_TYPE).orElse(null) != SlabType.DOUBLE) {
            count = 1;
        }
        for (var property : STACK_COUNTS) {
            var targetStack = state.getOptionalValue(property);
            if (targetStack.isPresent()) {
                int existing = actual.is(state.getBlock()) ? actual.getOptionalValue(property).orElse(0) : 0;
                count = Math.max(0, targetStack.get() - existing);
            }
        }
        // 常规方块直接折算为对应原版方块物品（耕地按泥土计入）。
        if (count > 0) {
            add(materials, state.is(Blocks.FARMLAND) ? Items.DIRT : item, count);
        }
    }

    private static void add(Map<String, Integer> materials, Item item, int count) {
        if (item != Items.AIR) materials.merge(BuiltInRegistries.ITEM.getKey(item).toString(), count, Integer::sum);
    }
}
