package top.spco.kiko.world;

import ch.endte.syncmatica.Syncmatica;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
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
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Syncmatica 共享投影解析与缺料统计工具：支持读取压缩的 Litematica 图纸文件、
 * 应用版本升级（DataFixer）及多子区域镜像/旋转变换，并按批次与世界已加载区块对比计算缺失材料清单。
 */
public final class KikoSchematics {
    private static final Logger LOG = LogUtils.getLogger();
    private static final int MAX_VOLUME = 16_000_000;
    private static final int MAX_BLOCKS = 1_000_000;
    private static final int BATCH_SIZE = 4096;
    private static final long MAX_NBT_BYTES = 64L * 1024 * 1024;
    private static final String INVALID_SCHEMATIC = "图纸的方块数据无效或格式不受支持。";
    private static final List<IntegerProperty> STACK_COUNTS = List.of(
        BlockStateProperties.LAYERS, BlockStateProperties.CANDLES, BlockStateProperties.PICKLES,
        BlockStateProperties.EGGS, BlockStateProperties.FLOWER_AMOUNT);

    public record Transform(BlockPos origin, Mirror mirror, Rotation rotation) {}
    public record Multipart(BlockPos pos, Item item) {}
    private record Placement(Path file, ServerLevel level, Transform root, Map<String, Transform> regions) {}
    private static final class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
    }

    /**
     * 查询指定 Syncmatica 共享投影相对于当前世界方块状态的缺失材料数量映射。
     */
    public static Map<String, ?> missing(MinecraftServer server, String id, BooleanSupplier active) throws InterruptedException {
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
                return snapshot(server, uuid);
            }).get(5, TimeUnit.SECONDS);
            CompoundTag root = NbtIo.readCompressed(placement.file(), NbtAccounter.create(MAX_NBT_BYTES));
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
            LOG.warn("检查 Syncmatica 投影 {} 的缺失材料失败", uuid, failure.getCause());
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
    private static Placement snapshot(MinecraftServer server, UUID id) {
        var context = Syncmatica.getContext(Syncmatica.SERVER_CONTEXT);
        if (context == null || !context.isStarted()) throw new Unavailable("Syncmatica 服务端尚未就绪。");
        var placement = context.getSyncmaticManager().getPlacement(id);
        if (placement == null) throw new Unavailable("找不到这个共享投影。");
        var dimension = Identifier.tryParse(placement.getDimension());
        var level = dimension == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
        if (level == null) throw new Unavailable("投影所在维度未加载。");
        Path file = context.getFileStorage().getLocalLitematic(placement);
        if (file == null) throw new Unavailable("服务端还没有收到并校验这张图纸。");
        Map<String, Transform> regions = new HashMap<>();
        var changes = placement.getSubRegionData().getModificationData();
        if (changes != null) {
            changes.forEach((name, change) -> regions.put(name, new Transform(change.position, change.mirror, change.rotation)));
        }
        return new Placement(file, level, new Transform(placement.getPosition(), placement.getMirror(), placement.getRotation()), regions);
    }

    /**
     * 解码 Litematica 压缩位图调色板与方块状态数组，还原放置变换后的世界坐标到目标方块状态映射。
     */
    public static Map<BlockPos, BlockState> decode(CompoundTag root, Transform placement, Map<String, Transform> overrides)
        throws InterruptedException {
        int version = root.getIntOr("Version", 0);
        int dataVersion = root.getIntOr("MinecraftDataVersion", 0);
        int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        if (version < 1 || version > 7 || dataVersion > currentVersion) throw new Unavailable(INVALID_SCHEMATIC);
        CompoundTag regions = root.getCompound("Regions").orElseThrow(() -> new Unavailable(INVALID_SCHEMATIC));
        Map<BlockPos, BlockState> result = new LinkedHashMap<>();
        int remaining = MAX_VOLUME;
        for (String name : regions.keySet()) {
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
            BlockPos anchor = offset(placement.origin(), transform(transform.origin(), placement));
            int minX = Math.min(0, size.getX() + 1);
            int minY = Math.min(0, size.getY() + 1);
            int minZ = Math.min(0, size.getZ() + 1);
            long mask = (1L << bits) - 1;
            for (int index = 0; index < volume; index++) {
                if ((index & 4095) == 0 && Thread.interrupted()) throw new InterruptedException();
                long bit = (long) index * bits;
                int word = (int) (bit >>> 6);
                int shift = (int) (bit & 63);
                long value = packed[word] >>> shift;
                if (shift + bits > 64) value |= packed[word + 1] << (64 - shift);
                int paletteIndex = (int) (value & mask);
                if (paletteIndex >= palette.length) throw new Unavailable(INVALID_SCHEMATIC);
                var state = palette[paletteIndex];
                if (state.isAir() || state.is(Blocks.STRUCTURE_VOID)) continue;
                var local = new BlockPos(minX + index % (int) width, minY + index / plane, minZ + index / (int) width % (int) depth);
                var pos = offset(anchor, transform(transform(local, placement), transform));
                var previous = result.putIfAbsent(pos, state);
                if (previous != null && previous != state) throw new Unavailable("投影的重叠区域在同一位置要求不同的方块状态。");
                if (result.size() > MAX_BLOCKS) throw new Unavailable("投影待比对的方块数超过单次查询上限。");
            }
        }
        return result;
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
