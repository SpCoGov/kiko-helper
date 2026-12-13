package top.spco.kiko.world;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LavaCauldronBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import java.util.List;
import java.util.Map;

/**
 * 寻路区块快照捕获、方块通行性分类与敌对生物威胁场代价计算模块：
 * 在主线程按列增量复制 {@link PalettedContainer} 快照与敌对生物坐标，供后台寻路线程无锁高速读取。
 */
final class KikoWorldSnapshot implements BlockGetter, KikoPathfinder.WorldView {
    static final int SNAPSHOT_CHUNK_RADIUS = 8;
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private final int minCx, maxCx, minCz, maxCz, widthZ;
    private final int minSecY, maxSecY, secCount;
    private final int worldMinY, worldHeight;
    private final int borderMinX, borderMaxX, borderMinZ, borderMaxZ;
    final PalettedContainer<BlockState>[][] chunks;
    final KikoNavigator.SnapshotWindow window;
    boolean touchedEdge;
    ThreatCosts threatCosts;
    private final Long2ByteOpenHashMap cellCache = new Long2ByteOpenHashMap(1024);
    private final Long2DoubleOpenHashMap heightCache = new Long2DoubleOpenHashMap(512);
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

    @SuppressWarnings("unchecked")
    KikoWorldSnapshot(ServerLevel level, BlockPos origin, BlockPos goal, KikoNavigator.SnapshotWindow window) {
        this.worldMinY = level.getMinY();
        this.worldHeight = level.getHeight();
        var border = level.getWorldBorder();
        this.borderMinX = Mth.floor(border.getMinX());
        this.borderMaxX = Mth.floor(border.getMaxX());
        this.borderMinZ = Mth.floor(border.getMinZ());
        this.borderMaxZ = Mth.floor(border.getMaxZ());

        this.window = window;
        this.minCx = window.centerCx() - window.radius();
        this.maxCx = window.centerCx() + window.radius();
        this.minCz = window.centerCz() - window.radius();
        this.maxCz = window.centerCz() + window.radius();
        this.widthZ = maxCz - minCz + 1;

        int rawMinSecY = (Math.min(origin.getY(), goal.getY()) - 32) >> 4;
        int rawMaxSecY = (Math.max(origin.getY(), goal.getY()) + 32) >> 4;
        int originSecY = origin.getY() >> 4;
        rawMinSecY = Math.max(rawMinSecY, originSecY - 5);
        rawMaxSecY = Math.min(rawMaxSecY, originSecY + 5);
        this.minSecY = Math.max(level.getMinSectionY(), rawMinSecY);
        this.maxSecY = Math.min(level.getMaxSectionY(), rawMaxSecY);
        this.secCount = Math.max(1, maxSecY - minSecY + 1);

        int widthX = maxCx - minCx + 1;
        this.chunks = new PalettedContainer[widthX * widthZ][];
        this.cellCache.defaultReturnValue((byte) -1);
        this.heightCache.defaultReturnValue(-1.0);
    }

    /**
     * 围绕起点与目标计算快照区块窗口（初始优先采用紧致窗口，碰触窗口边缘受阻时再扩展至完整半径）。
     */
    static KikoNavigator.SnapshotWindow aroundWindow(BlockPos origin, BlockPos goal, boolean fullSize) {
        int ox = origin.getX() >> 4, oz = origin.getZ() >> 4;
        int dx = (goal.getX() >> 4) - ox, dz = (goal.getZ() >> 4) - oz;
        int radius = fullSize ? SNAPSHOT_CHUNK_RADIUS
            : Math.min(SNAPSHOT_CHUNK_RADIUS, 1 + Math.max(Math.abs(dx), Math.abs(dz)));
        int bias = radius / 3;
        return new KikoNavigator.SnapshotWindow(
            ox + Mth.clamp(dx, -bias, bias), oz + Mth.clamp(dz, -bias, bias), radius);
    }

    static boolean shouldWidenWindow(int radius, boolean touchedEdge, KikoPathfinder.Status status) {
        return radius < SNAPSHOT_CHUNK_RADIUS && touchedEdge
            && (status == KikoPathfinder.Status.PARTIAL || status == KikoPathfinder.Status.UNREACHABLE);
    }

    /**
     * 计算指定方块格点处的全部敌对生物威胁附加代价（含近战核心圈高额惩罚）。
     */
    static double penaltyAt(List<KikoNavigator.MobThreat> threats, int x, int y, int z) {
        if (threats.isEmpty()) return 0.0;
        double px = x + 0.5;
        double py = y + 0.5;
        double pz = z + 0.5;
        double total = 0.0;
        for (int i = 0; i < threats.size(); i++) {
            KikoNavigator.MobThreat t = threats.get(i);
            double dx = px - t.x();
            if (Math.abs(dx) > t.radius()) continue;
            double dz = pz - t.z();
            if (Math.abs(dz) > t.radius()) continue;
            double dy = py - t.y();
            if (Math.abs(dy) > t.radius()) continue;
            double d2 = dx * dx + dy * dy + dz * dz;
            double r2 = t.radius() * t.radius();
            if (d2 > r2) continue;
            double dist = Math.sqrt(d2);
            total += t.penalty() * (1.0 - dist / (t.radius() + 1.0));
            if (dist <= KikoNavigator.MobThreat.MELEE_CORE_RADIUS) {
                total += KikoNavigator.MobThreat.MELEE_CORE_PENALTY;
            }
        }
        return total;
    }

    /**
     * 带按坐标懒加载缓存的敌对生物威胁代价查询表。
     */
    static sealed class ThreatCosts permits KikoNavigator.ThreatCosts {
        private final List<KikoNavigator.MobThreat> threats;
        private final Long2DoubleOpenHashMap cache;

        ThreatCosts(List<KikoNavigator.MobThreat> threats) {
            this.threats = threats;
            this.cache = threats.isEmpty() ? null : new Long2DoubleOpenHashMap();
        }

        double at(int x, int y, int z) {
            if (cache == null) return 0.0;
            long key = BlockPos.asLong(x, y, z);
            double cost = cache.getOrDefault(key, -1.0);
            if (cost < 0.0) {
                cost = penaltyAt(threats, x, y, z);
                cache.put(key, cost);
            }
            return cost;
        }
    }

    /**
     * 在主线程捕获单个区块列的非空方块段调色板副本，并按条带顺带采样周边敌对生物威胁。
     */
    @SuppressWarnings("unchecked")
    void captureColumn(ServerLevel level, ServerPlayer actor, int index, Map<Integer, KikoNavigator.MobThreat> threats) {
        int cx = minCx + index / widthZ, cz = minCz + index % widthZ;
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        if (chunk != null) {
            PalettedContainer<BlockState>[] col = new PalettedContainer[secCount];
            for (int sy = minSecY; sy <= maxSecY; sy++) {
                var section = chunk.getSection(level.getSectionIndexFromSectionY(sy));
                if (section != null && !section.hasOnlyAir()) col[sy - minSecY] = section.getStates().copy();
            }
            chunks[index] = col;
        }
        if (cz == minCz) {
            var strip = new AABB(cx * 16.0 - (cx == minCx ? 12 : 0), minSecY * 16.0 - 12, minCz * 16.0 - 12,
                (cx + 1) * 16.0 + (cx == maxCx ? 12 : 0), (maxSecY + 1) * 16.0 + 12, (maxCz + 1) * 16.0 + 12);
            for (LivingEntity entity : hostileEntities(level, actor, strip)) {
                threats.put(entity.getId(), threatProfile(entity, actor));
            }
        }
    }

    private PalettedContainer<BlockState>[] column(int cx, int cz) {
        if (!window.containsChunk(cx, cz)) {
            touchedEdge = true;
            return null;
        }
        return chunks[(cx - minCx) * widthZ + (cz - minCz)];
    }

    private BlockState rawState(int x, int y, int z) {
        if (y < worldMinY || y >= worldMinY + worldHeight) return AIR;
        int sy = y >> 4;
        if (sy < minSecY || sy > maxSecY) return AIR;
        var col = column(x >> 4, z >> 4);
        if (col == null) return AIR;
        var container = col[sy - minSecY];
        return container == null ? AIR : container.get(x & 15, y & 15, z & 15);
    }

    @Override
    public KikoNavigator.Cell cell(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        byte cached = cellCache.get(key);
        if (cached >= 0) return KikoNavigator.Cell.values()[cached];
        KikoNavigator.Cell classified = computeCell(x, y, z);
        cellCache.put(key, (byte) classified.ordinal());
        return classified;
    }

    private KikoNavigator.Cell computeCell(int x, int y, int z) {
        if (y < worldMinY) return KikoNavigator.Cell.UNLOADED;
        if (x < borderMinX || x > borderMaxX || z < borderMinZ || z > borderMaxZ) return KikoNavigator.Cell.UNLOADED;
        var col = column(x >> 4, z >> 4);
        if (col == null) return KikoNavigator.Cell.UNLOADED;
        if (y >= worldMinY + worldHeight) {
            return y <= worldMinY + worldHeight + 4 ? KikoNavigator.Cell.PASSABLE : KikoNavigator.Cell.UNLOADED;
        }
        int sy = y >> 4;
        if (sy < minSecY || sy > maxSecY) return KikoNavigator.Cell.UNLOADED;
        var container = col[sy - minSecY];
        BlockState state = container == null ? AIR : container.get(x & 15, y & 15, z & 15);
        return classifyBlock(this, cursor.set(x, y, z), state);
    }

    @Override
    public double floorHeight(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        double cached = heightCache.get(key);
        if (cached >= 0.0) return cached;
        BlockState state = rawState(x, y, z);
        double h;
        if (state.is(BlockTags.CLIMBABLE)) {
            h = 1.0;
        } else {
            var shape = state.getCollisionShape(this, cursor.set(x, y, z));
            h = shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
        }
        heightCache.put(key, h);
        return h;
    }

    @Override
    public boolean canJumpOneBlockFromFloor(int x, int y, int z) {
        return !(rawState(x, y, z).getBlock() instanceof HoneyBlock);
    }

    @Override
    public double extraCost(int x, int y, int z) {
        return threatCosts.at(x, y, z);
    }

    @Override
    public boolean canTraverseDoor(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
        return KikoPathfinder.checkFixedDoorTraversal(rawState(fromX, fromY, fromZ), rawState(fromX, fromY + 1, fromZ),
                fromX, fromZ, fromX, fromZ, toX, toZ)
            && KikoPathfinder.checkFixedDoorTraversal(rawState(toX, toY, toZ), rawState(toX, toY + 1, toZ),
                toX, toZ, fromX, fromZ, toX, toZ);
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return rawState(pos.getX(), pos.getY(), pos.getZ());
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return rawState(pos.getX(), pos.getY(), pos.getZ()).getFluidState();
    }

    @Override
    public int getHeight() {
        return worldHeight;
    }

    @Override
    public int getMinY() {
        return worldMinY;
    }

    static List<LivingEntity> hostileEntities(ServerLevel level, ServerPlayer actor, AABB box) {
        return level.getEntitiesOfClass(LivingEntity.class, box,
            entity -> entity != actor && isHostileThreat(entity, actor, level));
    }

    private static boolean isHostileThreat(LivingEntity entity, ServerPlayer actor, ServerLevel level) {
        if (!entity.isAlive() || entity.isRemoved() || entity.isSpectator()) return false;
        if (entity instanceof Mob mob && mob.getTarget() == actor) return true;
        if (entity instanceof NeutralMob neutral) {
            return neutral.isAngry() || neutral.isAngryAt(actor, level);
        }
        return entity instanceof Enemy;
    }

    static KikoNavigator.MobThreat threatProfile(LivingEntity entity, ServerPlayer actor) {
        double radius;
        double penalty;
        if (entity instanceof Warden) {
            radius = 10.0;
            penalty = 120.0;
        } else if (entity instanceof Creeper) {
            radius = 7.0;
            penalty = 75.0;
        } else if (entity instanceof RangedAttackMob || entity instanceof Blaze || entity instanceof Ghast) {
            radius = 6.5;
            penalty = 45.0;
        } else {
            radius = 5.5;
            penalty = 40.0;
        }
        if (entity instanceof Mob mob && mob.getTarget() == actor) {
            radius += 2.0;
            penalty *= 1.4;
        }
        return new KikoNavigator.MobThreat(
            entity.getX(), entity.getY() + entity.getBbHeight() * 0.5, entity.getZ(), radius, penalty);
    }

    /**
     * 构建主线程直接读取已加载区块的轻量实时视图（不触发区块加载，用于起点解析与每刻步进校验）。
     */
    static KikoPathfinder.WorldView directView(ServerLevel level) {
        var cursor = new BlockPos.MutableBlockPos();
        return new KikoPathfinder.WorldView() {
            @Override
            public KikoNavigator.Cell cell(int x, int y, int z) {
                cursor.set(x, y, z);
                if (y < level.getMinY() || !level.getWorldBorder().isWithinBounds(cursor)) {
                    return KikoNavigator.Cell.UNLOADED;
                }
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) return KikoNavigator.Cell.UNLOADED;
                if (y > level.getMaxY()) {
                    return y <= level.getMaxY() + 4 ? KikoNavigator.Cell.PASSABLE : KikoNavigator.Cell.UNLOADED;
                }
                return classifyBlock(level, cursor, chunk.getBlockState(cursor));
            }

            @Override
            public double floorHeight(int x, int y, int z) {
                cursor.set(x, y, z);
                if (!level.isInWorldBounds(cursor)) return 1.0;
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) return 1.0;
                BlockState state = chunk.getBlockState(cursor);
                if (state.is(BlockTags.CLIMBABLE)) return 1.0;
                var shape = state.getCollisionShape(level, cursor);
                return shape.isEmpty() ? 0.0 : shape.max(Direction.Axis.Y);
            }

            @Override
            public boolean canJumpOneBlockFromFloor(int x, int y, int z) {
                cursor.set(x, y, z);
                if (!level.isInWorldBounds(cursor)) return true;
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                return chunk == null || !(chunk.getBlockState(cursor).getBlock() instanceof HoneyBlock);
            }

            @Override
            public boolean canTraverseDoor(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
                var fromChunk = level.getChunkSource().getChunkNow(fromX >> 4, fromZ >> 4);
                var toChunk = level.getChunkSource().getChunkNow(toX >> 4, toZ >> 4);
                if (fromChunk != null) {
                    BlockState f0 = fromChunk.getBlockState(cursor.set(fromX, fromY, fromZ));
                    BlockState f1 = fromChunk.getBlockState(cursor.set(fromX, fromY + 1, fromZ));
                    if (!KikoPathfinder.checkFixedDoorTraversal(f0, f1, fromX, fromZ, fromX, fromZ, toX, toZ)) return false;
                }
                if (toChunk != null) {
                    BlockState t0 = toChunk.getBlockState(cursor.set(toX, toY, toZ));
                    BlockState t1 = toChunk.getBlockState(cursor.set(toX, toY + 1, toZ));
                    if (!KikoPathfinder.checkFixedDoorTraversal(t0, t1, toX, toZ, fromX, fromZ, toX, toZ)) return false;
                }
                return true;
            }
        };
    }

    /**
     * 将方块状态与碰撞箱分类为寻路网格单元类型（危险源、门、栅栏门、攀爬物、水、障碍物、实心地面或可通行空间）。
     */
    static KikoNavigator.Cell classifyBlock(BlockGetter level, BlockPos pos, BlockState state) {
        var fluid = state.getFluidState();
        if (fluid.is(FluidTags.LAVA)) return KikoNavigator.Cell.HAZARD;

        var block = state.getBlock();
        if (state.is(BlockTags.FIRE)
            || block instanceof LavaCauldronBlock
            || block == Blocks.MAGMA_BLOCK
            || block == Blocks.CACTUS
            || block == Blocks.SWEET_BERRY_BUSH
            || block == Blocks.WITHER_ROSE
            || block == Blocks.POWDER_SNOW
            || block == Blocks.COBWEB
            || block == Blocks.POINTED_DRIPSTONE) {
            return KikoNavigator.Cell.HAZARD;
        }
        if (block instanceof CampfireBlock && state.getValue(CampfireBlock.LIT)) {
            return KikoNavigator.Cell.HAZARD;
        }
        if (block instanceof BubbleColumnBlock && state.getValue(BubbleColumnBlock.DRAG_DOWN)) {
            return KikoNavigator.Cell.HAZARD;
        }

        if (block instanceof DoorBlock door) {
            if (door.type().canOpenByHand()) return KikoNavigator.Cell.DOOR;
            return state.getValue(DoorBlock.OPEN) ? KikoNavigator.Cell.DOOR : KikoNavigator.Cell.OBSTACLE;
        }
        if (block instanceof FenceGateBlock) {
            if (state.getValue(FenceGateBlock.OPEN)) {
                return fluid.is(FluidTags.WATER) ? KikoNavigator.Cell.WATER : KikoNavigator.Cell.PASSABLE;
            }
            return KikoNavigator.Cell.GATE;
        }
        if (state.is(BlockTags.CLIMBABLE)) {
            return KikoNavigator.Cell.CLIMBABLE;
        }
        if (block instanceof TrapDoorBlock) {
            if (state.getValue(TrapDoorBlock.OPEN)) {
                return fluid.is(FluidTags.WATER) ? KikoNavigator.Cell.WATER : KikoNavigator.Cell.DOOR;
            }
            return KikoNavigator.Cell.SOLID;
        }

        var shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return fluid.is(FluidTags.WATER) ? KikoNavigator.Cell.WATER : KikoNavigator.Cell.PASSABLE;
        }
        var bounds = shape.bounds();
        if (bounds.maxY <= 0.15) {
            return fluid.is(FluidTags.WATER) ? KikoNavigator.Cell.WATER : KikoNavigator.Cell.PASSABLE;
        }
        if (bounds.maxY > 1.0
            || state.is(BlockTags.FENCES)
            || state.is(BlockTags.WALLS)
            || block instanceof IronBarsBlock
            || (bounds.maxX - bounds.minX) < 0.35
            || (bounds.maxZ - bounds.minZ) < 0.35) {
            return KikoNavigator.Cell.OBSTACLE;
        }
        return KikoNavigator.Cell.SOLID;
    }
}
