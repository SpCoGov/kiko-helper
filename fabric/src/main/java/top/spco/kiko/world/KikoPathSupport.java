package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;

import java.util.Arrays;

/**
 * 寻路引擎底层几何判定与优先队列辅助工具：提供门/活板门阻挡朝向计算、起点吸附、
 * 目标视线无遮挡采样、超长距离分段截断计算以及零装箱 {@code long} 小顶堆。
 */
final class KikoPathSupport {
    private static final int[] RESOLVE_DY_OFFSETS = {1, -1, -2};

    private KikoPathSupport() {}

    /**
     * 计算当前门方块状态下门板实际紧贴阻挡的方块朝向面。
     */
    static Direction doorBlockedFace(BlockState state) {
        Direction facing = state.getValue(DoorBlock.FACING);
        boolean open = state.getValue(DoorBlock.OPEN);
        Direction shapeKey = !open
            ? facing
            : (state.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT
                ? facing.getCounterClockWise()
                : facing.getClockWise());
        return shapeKey.getOpposite();
    }

    private static boolean faceBlocksStep(Direction blocked, int blockX, int blockZ,
                                          int fromX, int fromZ, int toX, int toZ) {
        int stepDx = Integer.signum(toX - fromX);
        int stepDz = Integer.signum(toZ - fromZ);
        if (stepDx == 0 && stepDz == 0) return false;
        if (blockX == toX && blockZ == toZ) {
            return (stepDx != 0 && -stepDx == blocked.getStepX())
                || (stepDz != 0 && -stepDz == blocked.getStepZ());
        }
        if (blockX == fromX && blockZ == fromZ) {
            return (stepDx != 0 && stepDx == blocked.getStepX())
                || (stepDz != 0 && stepDz == blocked.getStepZ());
        }
        return false;
    }

    /**
     * 判断位于 {@code (doorX, doorZ)} 的门在当前开合方向下是否阻挡从 {@code (fromX, fromZ)} 到 {@code (toX, toZ)} 的移动。
     */
    static boolean doorBlocksStep(BlockState doorState, int doorX, int doorZ,
                                  int fromX, int fromZ, int toX, int toZ) {
        int stepDx = Integer.signum(toX - fromX);
        int stepDz = Integer.signum(toZ - fromZ);
        if (stepDx == 0 && stepDz == 0) return false;
        Direction blocked = doorBlockedFace(doorState);
        if (doorX == toX && doorZ == toZ) {
            return (-stepDx == blocked.getStepX() && -stepDz == blocked.getStepZ())
                || (stepDx != 0 && blocked.getAxis() == Direction.Axis.X)
                || (stepDz != 0 && blocked.getAxis() == Direction.Axis.Z);
        }
        if (doorX == fromX && doorZ == fromZ) {
            return (stepDx == blocked.getStepX() && stepDz == blocked.getStepZ())
                || (stepDx != 0 && blocked.getAxis() == Direction.Axis.X)
                || (stepDz != 0 && blocked.getAxis() == Direction.Axis.Z);
        }
        return false;
    }

    /**
     * 无临时数组分配地检查脚部与头部两个方块状态（铁门与打开的活板门）是否允许该步穿越。
     */
    static boolean checkFixedDoorTraversal(BlockState s1, BlockState s2, int doorX, int doorZ,
                                           int fromX, int fromZ, int toX, int toZ) {
        return singleStateAllowsStep(s1, doorX, doorZ, fromX, fromZ, toX, toZ)
            && singleStateAllowsStep(s2, doorX, doorZ, fromX, fromZ, toX, toZ);
    }

    private static boolean singleStateAllowsStep(BlockState st, int doorX, int doorZ,
                                                 int fromX, int fromZ, int toX, int toZ) {
        if (st.getBlock() instanceof DoorBlock door && !door.type().canOpenByHand()) {
            if (!st.getValue(DoorBlock.OPEN)) return false;
            return !faceBlocksStep(doorBlockedFace(st), doorX, doorZ, fromX, fromZ, toX, toZ);
        }
        if (st.getBlock() instanceof TrapDoorBlock && st.getValue(TrapDoorBlock.OPEN)) {
            Direction blocked = st.getValue(TrapDoorBlock.FACING).getOpposite();
            return !faceBlocksStep(blocked, doorX, doorZ, fromX, fromZ, toX, toZ);
        }
        return true;
    }

    static boolean isDoorOrGate(KikoNavigator.Cell c) {
        return c == KikoNavigator.Cell.DOOR || c == KikoNavigator.Cell.GATE;
    }

    /**
     * 将实体连续坐标吸附到最近的可站立网格起点（兼容站在半砖上或紧贴悬崖边缘的情形）。
     */
    static BlockPos resolveStart(KikoPathfinder.WorldView world, double x, double y, double z) {
        int bx = Mth.floor(x);
        int by = Mth.floor(y);
        int bz = Mth.floor(z);
        if (world.cell(bx, by, bz) == KikoNavigator.Cell.SOLID && (y - by) > 0.15
            && KikoPathfinder.isValidNode(world, bx, by + 1, bz)) {
            return new BlockPos(bx, by + 1, bz);
        }
        if (KikoPathfinder.isValidNode(world, bx, by, bz)) {
            return new BlockPos(bx, by, bz);
        }
        for (int dy : RESOLVE_DY_OFFSETS) {
            if (KikoPathfinder.isValidNode(world, bx, by + dy, bz)) {
                return new BlockPos(bx, by + dy, bz);
            }
        }
        BlockPos best = null;
        double bestDist = Double.POSITIVE_INFINITY;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                for (int dy = -1; dy <= 1; dy++) {
                    int nx = bx + dx, ny = by + dy, nz = bz + dz;
                    if (!KikoPathfinder.isValidNode(world, nx, ny, nz)) continue;
                    double d = (nx + 0.5 - x) * (nx + 0.5 - x)
                        + (ny - y) * (ny - y)
                        + (nz + 0.5 - z) * (nz + 0.5 - z);
                    if (d < bestDist) {
                        bestDist = d;
                        best = new BlockPos(nx, ny, nz);
                    }
                }
            }
        }
        return best != null ? best : new BlockPos(bx, by, bz);
    }

    static boolean inGoal(int x, int y, int z, int gx, int gy, int gz, int range) {
        if (range <= 0) return x == gx && y == gy && z == gz;
        long dx = (long) x - gx;
        long dy = (long) y - gy;
        long dz = (long) z - gz;
        return dx * dx + dy * dy + dz * dz <= (long) range * range;
    }

    static boolean inGoal(KikoPathfinder.WorldView world, int x, int y, int z, int gx, int gy, int gz,
                          int range, boolean requireClearAccess) {
        if (!inGoal(x, y, z, gx, gy, gz, range)) return false;
        if (range <= 0 || (x == gx && y == gy && z == gz)) return true;
        KikoNavigator.Cell feet = world.cell(x, y, z);
        if (isDoorOrGate(feet)) return false;
        return !requireClearAccess || hasClearGoalAccess(world, x, y, z, gx, gy, gz);
    }

    /**
     * 采样检查候选驻足点视线至目标点之间是否无墙体、门、栅栏等遮挡（避免隔墙判定抵达）。
     */
    static boolean hasClearGoalAccess(KikoPathfinder.WorldView world, int x, int y, int z, int gx, int gy, int gz) {
        KikoNavigator.Cell feet = world.cell(x, y, z);
        if (isDoorOrGate(feet)) return false;
        int span = Math.max(Math.abs(gx - x), Math.max(Math.abs(gy - y), Math.abs(gz - z)));
        if (span == 0) return true;
        int samples = span * 4;
        double sx = x + 0.5, sy = y + 1.5, sz = z + 0.5;
        double ex = gx + 0.5, ey = gy + 0.8, ez = gz + 0.5;
        for (int i = 1; i < samples; i++) {
            double t = (double) i / samples;
            int bx = Mth.floor(Mth.lerp(t, sx, ex));
            int by = Mth.floor(Mth.lerp(t, sy, ey));
            int bz = Mth.floor(Mth.lerp(t, sz, ez));
            if (bx == x && bz == z && (by == y || by == y + 1)) continue;
            if (bx == gx && bz == gz && Math.abs(by - gy) <= 2) continue;
            KikoNavigator.Cell c = world.cell(bx, by, bz);
            if (c == KikoNavigator.Cell.SOLID || c == KikoNavigator.Cell.DOOR
                || c == KikoNavigator.Cell.GATE || c == KikoNavigator.Cell.OBSTACLE
                || c == KikoNavigator.Cell.UNLOADED) {
                return false;
            }
        }
        return true;
    }

    static boolean hasAnyClearGoalCandidate(KikoPathfinder.WorldView world, int gx, int gy, int gz, int range) {
        if (range <= 0) return false;
        int r = Math.min(range, KikoNavigator.MAX_RANGE);
        int r2 = r * r;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                int rem = r2 - dx * dx - dy * dy;
                if (rem < 0) continue;
                int maxDz = (int) Math.sqrt(rem);
                for (int dz = -maxDz; dz <= maxDz; dz++) {
                    int nx = gx + dx, ny = gy + dy, nz = gz + dz;
                    if (nx == gx && ny == gy && nz == gz) {
                        if (KikoPathfinder.isValidNode(world, nx, ny, nz) && !isDoorOrGate(world.cell(nx, ny, nz))) {
                            return true;
                        }
                        continue;
                    }
                    if ((world.cell(nx, ny, nz) == KikoNavigator.Cell.UNLOADED || KikoPathfinder.isValidNode(world, nx, ny, nz))
                        && !isDoorOrGate(world.cell(nx, ny, nz))
                        && hasClearGoalAccess(world, nx, ny, nz, gx, gy, gz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static boolean goalPotentiallyReachable(KikoPathfinder.WorldView world, int gx, int gy, int gz, int range) {
        if (range <= 0) {
            return world.cell(gx, gy, gz) == KikoNavigator.Cell.UNLOADED
                || world.cell(gx, gy + 1, gz) == KikoNavigator.Cell.UNLOADED
                || world.cell(gx, gy - 1, gz) == KikoNavigator.Cell.UNLOADED
                || KikoPathfinder.isValidNode(world, gx, gy, gz);
        }
        int r = Math.min(range, KikoNavigator.MAX_RANGE);
        int r2 = r * r;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                int rem = r2 - dx * dx - dy * dy;
                if (rem < 0) continue;
                int maxDz = (int) Math.sqrt(rem);
                for (int dz = -maxDz; dz <= maxDz; dz++) {
                    int nx = gx + dx, ny = gy + dy, nz = gz + dz;
                    if (world.cell(nx, ny, nz) == KikoNavigator.Cell.UNLOADED || KikoPathfinder.isValidNode(world, nx, ny, nz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static double goalDistance(int x, int y, int z, int gx, int gy, int gz) {
        double dx = x - gx, dy = y - gy, dz = z - gz;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * 对超长距离目标计算可见边界进度阈值：只要展开到距终点足够近的安全前沿即可提前返回分段路径（PARTIAL）。
     */
    static double segmentDistanceCutoff(KikoPathfinder.WorldView world, BlockPos start, BlockPos goal, int range) {
        int dx = goal.getX() - start.getX(), dy = goal.getY() - start.getY(), dz = goal.getZ() - start.getZ();
        int horizontal = Math.max(Math.abs(dx), Math.abs(dz));
        int span = Math.max(horizontal, Math.abs(dy));
        if (span <= 16 || (horizontal <= KikoPathfinder.MAX_SEARCH_RADIUS
            && Math.abs(dy) <= KikoPathfinder.MAX_VERTICAL_SEARCH
            && world.cell(goal.getX(), goal.getY(), goal.getZ()) != KikoNavigator.Cell.UNLOADED)) {
            return -1.0;
        }

        double fraction = Math.min(1.0, Math.min((double) KikoPathfinder.MAX_SEARCH_RADIUS / Math.max(1, horizontal),
            (double) KikoPathfinder.MAX_VERTICAL_SEARCH / Math.max(1, Math.abs(dy))));
        for (int step = (int) Math.round(span * fraction); step >= 16; step -= 16) {
            double t = (double) step / span;
            int x = start.getX() + (int) Math.round(dx * t);
            int y = start.getY() + (int) Math.round(dy * t);
            int z = start.getZ() + (int) Math.round(dz * t);
            if (world.cell(x, y, z) == KikoNavigator.Cell.UNLOADED) continue;
            double remaining = goalDistance(x, y, z, goal.getX(), goal.getY(), goal.getZ());
            if (remaining > range) return remaining + 1.0;
        }
        return -1.0;
    }

    /**
     * 零装箱的打包 {@code long} 坐标小顶堆优先队列。
     */
    static final class LongMinHeap {
        private long[] keys;
        private double[] priorities;
        private int size;

        LongMinHeap(int initialCapacity) {
            keys = new long[initialCapacity];
            priorities = new double[initialCapacity];
        }

        boolean isEmpty() {
            return size == 0;
        }

        void push(long key, double priority) {
            if (size == keys.length) {
                int next = keys.length * 2;
                keys = Arrays.copyOf(keys, next);
                priorities = Arrays.copyOf(priorities, next);
            }
            int i = size++;
            while (i > 0) {
                int parent = (i - 1) >>> 1;
                if (priorities[parent] <= priority) break;
                keys[i] = keys[parent];
                priorities[i] = priorities[parent];
                i = parent;
            }
            keys[i] = key;
            priorities[i] = priority;
        }

        long pop() {
            long result = keys[0];
            int last = --size;
            if (last > 0) {
                long movedKey = keys[last];
                double movedPrio = priorities[last];
                int i = 0;
                int half = last >>> 1;
                while (i < half) {
                    int child = (i << 1) + 1;
                    int right = child + 1;
                    if (right < last && priorities[right] < priorities[child]) {
                        child = right;
                    }
                    if (movedPrio <= priorities[child]) break;
                    keys[i] = keys[child];
                    priorities[i] = priorities[child];
                    i = child;
                }
                keys[i] = movedKey;
                priorities[i] = movedPrio;
            }
            return result;
        }
    }
}
