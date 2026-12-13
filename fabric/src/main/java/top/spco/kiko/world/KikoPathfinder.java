package top.spco.kiko.world;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 三维网格 A* 寻路与跑酷搜索核心引擎：支持平地与对角线防卡角移动、台阶跳跃、安全落水/落差下降、
 * 梯子/脚手架攀爬、水下屏息步数限制、1–3 格沟壑跑酷跳跃、门禁几何判定、动态怪物威胁代价及超长距离分段截断。
 * <p>底层门板几何、起点吸附与零装箱优先队列拆分至 {@link KikoPathSupport}。
 */
public sealed class KikoPathfinder permits KikoNavigator.Pathfinder {
    /**
     * 寻路器只读地形与威胁代价抽象视图。
     */
    @FunctionalInterface
    public interface WorldView {
        KikoNavigator.Cell cell(int x, int y, int z);

        default double floorHeight(int x, int y, int z) {
            return 1.0;
        }

        default boolean canJumpOneBlockFromFloor(int x, int y, int z) {
            return true;
        }

        default double extraCost(int x, int y, int z) {
            return 0.0;
        }

        default boolean canTraverseDoor(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
            return true;
        }
    }

    /**
     * 寻路规划结果状态。
     */
    public enum Status { COMPLETE, PARTIAL, UNREACHABLE, CANCELLED }

    /**
     * 单段寻路结果：包含规划状态、方块节点序列、已展开节点数及被遮挡起点确认标记。
     */
    public record Plan(Status status, List<BlockPos> path, int expandedNodes, boolean occludedStart) {
        public Plan(Status status, List<BlockPos> path, int expandedNodes) {
            this(status, path, expandedNodes, false);
        }

        boolean confirmsOccludedStart(BlockPos current) {
            return occludedStart && path.size() == 1 && path.getFirst().equals(current);
        }
    }

    /**
     * 多途经点串联路线规划结果。
     */
    public record RoutePlan(Status status, List<BlockPos> path, List<Integer> stopPathIndices,
                            int completedStops, int expandedNodes) {}

    public static final int MAX_SAFE_FALL = 3;
    public static final int MAX_WATER_DROP = 10;
    public static final int MAX_SUBMERGED_STEPS = 12;
    public static final int MAX_EXPANDED_NODES = 40_000;
    public static final int MAX_SEARCH_RADIUS = 160;
    public static final int MAX_VERTICAL_SEARCH = 80;

    private static final double SQRT_2 = Math.sqrt(2.0);
    private static final double HEURISTIC_WEIGHT = 1.08;
    private static final double COST_WALK = 1.0;
    private static final double COST_DIAGONAL = SQRT_2;
    private static final double COST_STEP_UP = 1.85;
    private static final double COST_FALL_BASE = 1.15;
    private static final double COST_FALL_PER_BLOCK = 0.35;
    private static final double COST_DOOR_EXTRA = 0.6;
    private static final double COST_WATER_MULT = 2.4;
    private static final double COST_CLIMB_UP = 2.2;
    private static final double COST_CLIMB_DOWN = 1.8;
    private static final double COST_SWIM_UP = 2.5;
    private static final double COST_SWIM_DOWN = 3.0;
    private static final double COST_HAZARD_NEAR = 0.4;
    private static final double COST_PARKOUR_BASE = 2.6;
    private static final double COST_PARKOUR_PER_BLOCK = 0.9;
    private static final double COST_PARKOUR_ASCEND_EXTRA = 1.2;
    private static final double COST_PARKOUR_LONG_EXTRA = 1.4;
    private static final double COST_PARKOUR_OVER_HAZARD = 2.0;
    private static final double MAX_JUMP_DELTA_Y = 1.15;

    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    KikoPathfinder() {}

    public static Direction doorBlockedFace(BlockState state) {
        return KikoPathSupport.doorBlockedFace(state);
    }

    public static boolean doorBlocksStep(BlockState doorState, int doorX, int doorZ,
                                         int fromX, int fromZ, int toX, int toZ) {
        return KikoPathSupport.doorBlocksStep(doorState, doorX, doorZ, fromX, fromZ, toX, toZ);
    }

    static boolean checkFixedDoorTraversal(BlockState s1, BlockState s2, int doorX, int doorZ,
                                           int fromX, int fromZ, int toX, int toZ) {
        return KikoPathSupport.checkFixedDoorTraversal(s1, s2, doorX, doorZ, fromX, fromZ, toX, toZ);
    }

    public static boolean isEnterable(KikoNavigator.Cell c) {
        return c == KikoNavigator.Cell.PASSABLE || c == KikoNavigator.Cell.DOOR
            || c == KikoNavigator.Cell.GATE || c == KikoNavigator.Cell.WATER || c == KikoNavigator.Cell.CLIMBABLE;
    }

    public static boolean isStandableFloor(KikoNavigator.Cell c) {
        return c == KikoNavigator.Cell.SOLID || c == KikoNavigator.Cell.CLIMBABLE;
    }

    private static boolean isDiagonalCornerClear(KikoNavigator.Cell c) {
        return c == KikoNavigator.Cell.PASSABLE || c == KikoNavigator.Cell.WATER;
    }

    private static boolean isDoorOrGate(KikoNavigator.Cell c) {
        return KikoPathSupport.isDoorOrGate(c);
    }

    /**
     * 判断相邻两个路径点之间是否属于跨越至少 1 格沟壑的轴向跑酷跳跃步。
     */
    public static boolean isParkourStep(BlockPos from, BlockPos to) {
        int dx = Math.abs(to.getX() - from.getX());
        int dz = Math.abs(to.getZ() - from.getZ());
        return ((dx == 0) != (dz == 0)) && Math.max(dx, dz) >= 2;
    }

    /**
     * 判断玩家是否可在 {@code (x, y, z)} 合法驻留（两格躯干可通行，且脚下有支撑方块或处于水/攀爬物中）。
     */
    public static boolean isValidNode(WorldView world, int x, int y, int z) {
        KikoNavigator.Cell feet = world.cell(x, y, z);
        if (!isEnterable(feet)) return false;
        KikoNavigator.Cell head = world.cell(x, y + 1, z);
        if (!isEnterable(head)) return false;
        KikoNavigator.Cell below = world.cell(x, y - 1, z);
        if (isStandableFloor(below)) return true;
        if (feet == KikoNavigator.Cell.WATER || feet == KikoNavigator.Cell.CLIMBABLE) {
            return below != KikoNavigator.Cell.HAZARD && below != KikoNavigator.Cell.UNLOADED;
        }
        return false;
    }

    public static BlockPos resolveStart(WorldView world, double x, double y, double z) {
        return KikoPathSupport.resolveStart(world, x, y, z);
    }

    public static boolean inGoal(int x, int y, int z, int gx, int gy, int gz, int range) {
        return KikoPathSupport.inGoal(x, y, z, gx, gy, gz, range);
    }

    public static boolean inGoal(WorldView world, int x, int y, int z, int gx, int gy, int gz,
                                 int range, boolean requireClearAccess) {
        return KikoPathSupport.inGoal(world, x, y, z, gx, gy, gz, range, requireClearAccess);
    }

    public static boolean hasClearGoalAccess(WorldView world, int x, int y, int z, int gx, int gy, int gz) {
        return KikoPathSupport.hasClearGoalAccess(world, x, y, z, gx, gy, gz);
    }

    public static boolean hasAnyClearGoalCandidate(WorldView world, int gx, int gy, int gz, int range) {
        return KikoPathSupport.hasAnyClearGoalCandidate(world, gx, gy, gz, range);
    }

    private static double heuristic(int x, int y, int z, int gx, int gy, int gz, int range) {
        int dx = Math.abs(x - gx);
        int dz = Math.abs(z - gz);
        double h2d = Math.max(dx, dz) + (SQRT_2 - 1.0) * Math.min(dx, dz);
        double hv = y < gy ? (gy - y) * 0.85 : (y - gy) * 0.35;
        double raw = h2d + hv;
        if (range <= 0) return raw;
        return Math.max(0.0, raw - range * SQRT_2);
    }

    public static Plan findPath(WorldView world, BlockPos start, BlockPos goal, int range) {
        return findPath(world, start, goal, range, MAX_EXPANDED_NODES, true, true, 0L, null);
    }

    public static Plan findPath(WorldView world, BlockPos start, BlockPos goal, int range, int maxNodes) {
        return findPath(world, start, goal, range, maxNodes, true, true, 0L, null);
    }

    public static RoutePlan findRoute(WorldView world, BlockPos start, List<KikoNavigator.Stop> stops) {
        return findRoute(world, start, stops, MAX_EXPANDED_NODES, true, true, 0L, null);
    }

    public static RoutePlan findRoute(WorldView world, BlockPos start, List<KikoNavigator.Stop> stops,
                                      int maxNodesPerLeg, boolean allowParkour, boolean canSprint,
                                      long deadlineNanos, AtomicBoolean cancelled) {
        if (stops == null || stops.isEmpty()) {
            return new RoutePlan(Status.UNREACHABLE, List.of(), List.of(), 0, 0);
        }
        var merged = new ArrayList<BlockPos>();
        var stopIndices = new ArrayList<Integer>(stops.size());
        BlockPos cursor = start;
        int totalExpanded = 0;
        for (int i = 0; i < stops.size(); i++) {
            KikoNavigator.Stop stop = stops.get(i);
            Plan leg = findPath(world, cursor, stop.pos(), stop.range(), maxNodesPerLeg,
                allowParkour, canSprint, deadlineNanos, cancelled);
            totalExpanded += leg.expandedNodes();
            if (leg.status() == Status.CANCELLED) {
                return new RoutePlan(Status.CANCELLED, List.copyOf(merged), List.copyOf(stopIndices), i, totalExpanded);
            }
            if (leg.status() == Status.UNREACHABLE || leg.path().isEmpty()) {
                return new RoutePlan(i == 0 ? Status.UNREACHABLE : Status.PARTIAL,
                    List.copyOf(merged), List.copyOf(stopIndices), i, totalExpanded);
            }
            int startIdx = (!merged.isEmpty() && merged.getLast().equals(leg.path().getFirst())) ? 1 : 0;
            for (int k = startIdx; k < leg.path().size(); k++) {
                merged.add(leg.path().get(k));
            }
            if (leg.status() == Status.PARTIAL) {
                return new RoutePlan(Status.PARTIAL, List.copyOf(merged), List.copyOf(stopIndices), i, totalExpanded);
            }
            stopIndices.add(merged.size() - 1);
            cursor = leg.path().getLast();
        }
        return new RoutePlan(Status.COMPLETE, List.copyOf(merged), List.copyOf(stopIndices), stops.size(), totalExpanded);
    }

    /**
     * 执行带权重三维 A* 搜索，综合处理平走、上跳、下落、跑酷、对角移动与攀爬/游泳。
     */
    public static Plan findPath(WorldView world, BlockPos start, BlockPos goal, int range, int maxNodes,
                                boolean allowParkour, boolean canSprint, long deadlineNanos, AtomicBoolean cancelled) {
        int sx = start.getX(), sy = start.getY(), sz = start.getZ();
        int gx = goal.getX(), gy = goal.getY(), gz = goal.getZ();
        int clampedRange = Math.max(0, Math.min(range, KikoNavigator.MAX_RANGE));

        if (cancelled != null && cancelled.get()) {
            return new Plan(Status.CANCELLED, List.of(), 0);
        }
        boolean requireClearGoal = clampedRange > 0 && hasAnyClearGoalCandidate(world, gx, gy, gz, clampedRange);
        if (inGoal(world, sx, sy, sz, gx, gy, gz, clampedRange, requireClearGoal) && isValidNode(world, sx, sy, sz)) {
            return new Plan(Status.COMPLETE, List.of(start), 0, clampedRange > 0 && !requireClearGoal);
        }
        if (!isValidNode(world, sx, sy, sz)) {
            return new Plan(Status.UNREACHABLE, List.of(), 0);
        }
        if (!KikoPathSupport.goalPotentiallyReachable(world, gx, gy, gz, clampedRange)) {
            return new Plan(Status.UNREACHABLE, List.of(), 0);
        }

        long startKey = BlockPos.asLong(sx, sy, sz);
        var open = new KikoPathSupport.LongMinHeap(512);
        var gScore = new Long2DoubleOpenHashMap(1024);
        gScore.defaultReturnValue(Double.POSITIVE_INFINITY);
        var cameFrom = new Long2LongOpenHashMap(1024);
        var submerged = new Long2ByteOpenHashMap(1024);
        var closed = new LongOpenHashSet(1024);

        double startDist = KikoPathSupport.goalDistance(sx, sy, sz, gx, gy, gz);
        double segmentCutoff = KikoPathSupport.segmentDistanceCutoff(world, start, goal, clampedRange);
        double startThreat = world.extraCost(sx, sy, sz);
        double startScore = startDist + startThreat * 0.2;
        gScore.put(startKey, 0.0);
        submerged.put(startKey, world.cell(sx, sy + 1, sz) == KikoNavigator.Cell.WATER ? (byte) 1 : (byte) 0);
        open.push(startKey, HEURISTIC_WEIGHT * heuristic(sx, sy, sz, gx, gy, gz, clampedRange));

        long bestKey = Long.MIN_VALUE;
        double bestScore = startScore;
        double bestDist = startDist;
        double bestG = Double.POSITIVE_INFINITY;
        int expanded = 0;
        boolean sawUnloaded = false;
        boolean hitBudget = false;

        while (!open.isEmpty() && expanded < maxNodes) {
            if ((expanded & 255) == 0) {
                if (cancelled != null && cancelled.get()) {
                    return new Plan(Status.CANCELLED, List.of(), expanded);
                }
                if (deadlineNanos != 0L && System.nanoTime() >= deadlineNanos) {
                    hitBudget = true;
                    break;
                }
            }
            long current = open.pop();
            if (!closed.add(current)) continue;
            expanded++;

            int cx = BlockPos.getX(current);
            int cy = BlockPos.getY(current);
            int cz = BlockPos.getZ(current);
            double currentG = gScore.get(current);
            int currentSubmerged = submerged.get(current) & 0xFF;

            if (inGoal(world, cx, cy, cz, gx, gy, gz, clampedRange, requireClearGoal)) {
                return new Plan(Status.COMPLETE, reconstruct(cameFrom, startKey, current), expanded);
            }

            if (current != startKey) {
                double d = KikoPathSupport.goalDistance(cx, cy, cz, gx, gy, gz);
                double threat = world.extraCost(cx, cy, cz);
                if (d < segmentCutoff && threat == 0.0 && world.cell(cx, cy + 1, cz) != KikoNavigator.Cell.WATER) {
                    return new Plan(Status.PARTIAL, reconstruct(cameFrom, startKey, current), expanded);
                }
                double score = d + threat * 0.2;
                if (score < bestScore - 1e-6 || (Math.abs(score - bestScore) <= 1e-6 && currentG < bestG)) {
                    bestScore = score;
                    bestDist = d;
                    bestG = currentG;
                    bestKey = current;
                }
            }

            KikoNavigator.Cell feet = world.cell(cx, cy, cz);
            KikoNavigator.Cell below = world.cell(cx, cy - 1, cz);
            KikoNavigator.Cell aboveHead = world.cell(cx, cy + 2, cz);
            boolean floorAllowsJump = world.canJumpOneBlockFromFloor(cx, cy - 1, cz);
            boolean canJumpUp = isEnterable(aboveHead)
                && ((isStandableFloor(below) && floorAllowsJump)
                    || feet == KikoNavigator.Cell.WATER || feet == KikoNavigator.Cell.CLIMBABLE);
            double startFloorHeight = (feet == KikoNavigator.Cell.WATER || feet == KikoNavigator.Cell.CLIMBABLE)
                ? 1.0 : world.floorHeight(cx, cy - 1, cz);
            double startFloorY = (feet == KikoNavigator.Cell.WATER || feet == KikoNavigator.Cell.CLIMBABLE)
                ? cy : (cy - 1) + startFloorHeight;
            boolean canParkourStart = allowParkour
                && feet == KikoNavigator.Cell.PASSABLE
                && below == KikoNavigator.Cell.SOLID
                && floorAllowsJump
                && startFloorHeight >= 0.85
                && aboveHead == KikoNavigator.Cell.PASSABLE;

            // 1. 四正交方向：平走、上跳（+1Y）、安全下落（-1..-MAX_WATER_DROP）及跑酷跨越沟壑
            for (int[] dir : CARDINALS) {
                int dx = dir[0], dz = dir[1];
                int nx = cx + dx, nz = cz + dz;
                if (Math.abs(nx - sx) > MAX_SEARCH_RADIUS || Math.abs(nz - sz) > MAX_SEARCH_RADIUS) continue;

                KikoNavigator.Cell nFeet = world.cell(nx, cy, nz);
                KikoNavigator.Cell nHead = world.cell(nx, cy + 1, nz);
                if (nFeet == KikoNavigator.Cell.UNLOADED || nHead == KikoNavigator.Cell.UNLOADED) {
                    sawUnloaded = true;
                    continue;
                }

                boolean flatSolidDry = false;
                if (isValidNode(world, nx, cy, nz) && world.canTraverseDoor(cx, cy, cz, nx, cy, nz)) {
                    flatSolidDry = nFeet != KikoNavigator.Cell.WATER && world.cell(nx, cy - 1, nz) == KikoNavigator.Cell.SOLID;
                    boolean wet = feet == KikoNavigator.Cell.WATER || nFeet == KikoNavigator.Cell.WATER;
                    double cost = COST_WALK * (wet ? COST_WATER_MULT : 1.0)
                        + (isDoorOrGate(nFeet) ? COST_DOOR_EXTRA : 0.0)
                        + hazardProximityPenalty(world, nx, cy, nz)
                        + world.extraCost(nx, cy, nz);
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, nx, cy, nz, cost, gx, gy, gz, clampedRange);
                }

                if (canJumpUp && Math.abs((cy + 1) - sy) <= MAX_VERTICAL_SEARCH) {
                    KikoNavigator.Cell upFeet = world.cell(nx, cy + 1, nz);
                    KikoNavigator.Cell upHead = world.cell(nx, cy + 2, nz);
                    if (upFeet == KikoNavigator.Cell.UNLOADED || upHead == KikoNavigator.Cell.UNLOADED) {
                        sawUnloaded = true;
                    } else if (isValidNode(world, nx, cy + 1, nz) && world.canTraverseDoor(cx, cy, cz, nx, cy + 1, nz)) {
                        double destFloorY = (upFeet == KikoNavigator.Cell.WATER || upFeet == KikoNavigator.Cell.CLIMBABLE)
                            ? (cy + 1) : cy + world.floorHeight(nx, cy, nz);
                        if (destFloorY - startFloorY <= MAX_JUMP_DELTA_Y) {
                            boolean wet = feet == KikoNavigator.Cell.WATER || upFeet == KikoNavigator.Cell.WATER;
                            double cost = COST_STEP_UP * (wet ? 1.5 : 1.0)
                                + (isDoorOrGate(upFeet) ? COST_DOOR_EXTRA : 0.0)
                                + hazardProximityPenalty(world, nx, cy + 1, nz)
                                + world.extraCost(nx, cy + 1, nz);
                            relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                                cy, nx, cy + 1, nz, cost, gx, gy, gz, clampedRange);
                        }
                    }
                }

                if (isEnterable(nFeet) && isEnterable(nHead) && world.canTraverseDoor(cx, cy, cz, nx, cy, nz)) {
                    for (int drop = 1; drop <= MAX_WATER_DROP; drop++) {
                        int ty = cy - drop;
                        if (Math.abs(ty - sy) > MAX_VERTICAL_SEARCH) break;
                        KikoNavigator.Cell landFeet = world.cell(nx, ty, nz);
                        if (landFeet == KikoNavigator.Cell.UNLOADED) {
                            sawUnloaded = true;
                            break;
                        }
                        if (!isEnterable(landFeet)) break;

                        KikoNavigator.Cell landBelow = world.cell(nx, ty - 1, nz);
                        if (landBelow == KikoNavigator.Cell.UNLOADED) {
                            sawUnloaded = true;
                            break;
                        }
                        if (landFeet == KikoNavigator.Cell.WATER) {
                            if (landBelow != KikoNavigator.Cell.HAZARD) {
                                double cost = COST_FALL_BASE + COST_FALL_PER_BLOCK * drop + 1.0
                                    + hazardProximityPenalty(world, nx, ty, nz)
                                    + world.extraCost(nx, ty, nz);
                                relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                                    cy, nx, ty, nz, cost, gx, gy, gz, clampedRange);
                            }
                            break;
                        }
                        if (landFeet == KikoNavigator.Cell.CLIMBABLE) {
                            if (drop <= MAX_SAFE_FALL && landBelow != KikoNavigator.Cell.HAZARD) {
                                double cost = COST_FALL_BASE + COST_FALL_PER_BLOCK * drop
                                    + hazardProximityPenalty(world, nx, ty, nz)
                                    + world.extraCost(nx, ty, nz);
                                relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                                    cy, nx, ty, nz, cost, gx, gy, gz, clampedRange);
                            }
                            break;
                        }
                        if (isStandableFloor(landBelow)) {
                            if (drop <= MAX_SAFE_FALL && world.canTraverseDoor(cx, cy, cz, nx, ty, nz)) {
                                double cost = COST_FALL_BASE + COST_FALL_PER_BLOCK * drop
                                    + (isDoorOrGate(nFeet) || isDoorOrGate(landFeet) ? COST_DOOR_EXTRA : 0.0)
                                    + hazardProximityPenalty(world, nx, ty, nz)
                                    + world.extraCost(nx, ty, nz);
                                relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                                    cy, nx, ty, nz, cost, gx, gy, gz, clampedRange);
                            }
                            break;
                        }
                        if (landBelow == KikoNavigator.Cell.HAZARD || landBelow == KikoNavigator.Cell.OBSTACLE) {
                            break;
                        }
                    }
                }

                if (canParkourStart && !flatSolidDry) {
                    if (expandParkour(world, open, gScore, cameFrom, submerged, closed,
                        current, currentG, currentSubmerged, sx, sy, sz, cx, cy, cz, dx, dz, gx, gy, gz, clampedRange, canSprint)) {
                        sawUnloaded = true;
                    }
                }
            }

            // 2. 平面对角移动（严格检查两侧夹角无障碍与安全地面，且门洞处仅走正交方向）
            if (!isDoorOrGate(feet)) {
                for (int[] dir : DIAGONALS) {
                    int nx = cx + dir[0], nz = cz + dir[1];
                    if (Math.abs(nx - sx) > MAX_SEARCH_RADIUS || Math.abs(nz - sz) > MAX_SEARCH_RADIUS) continue;

                    KikoNavigator.Cell dFeet = world.cell(nx, cy, nz);
                    if (dFeet == KikoNavigator.Cell.UNLOADED) {
                        sawUnloaded = true;
                        continue;
                    }
                    if (isDoorOrGate(dFeet) || !isValidNode(world, nx, cy, nz)) continue;

                    KikoNavigator.Cell c1f = world.cell(cx + dir[0], cy, cz);
                    KikoNavigator.Cell c1h = world.cell(cx + dir[0], cy + 1, cz);
                    KikoNavigator.Cell c2f = world.cell(cx, cy, cz + dir[1]);
                    KikoNavigator.Cell c2h = world.cell(cx, cy + 1, cz + dir[1]);
                    if (c1f == KikoNavigator.Cell.UNLOADED || c1h == KikoNavigator.Cell.UNLOADED
                        || c2f == KikoNavigator.Cell.UNLOADED || c2h == KikoNavigator.Cell.UNLOADED) {
                        sawUnloaded = true;
                        continue;
                    }
                    if (!isDiagonalCornerClear(c1f) || !isDiagonalCornerClear(c1h)
                        || !isDiagonalCornerClear(c2f) || !isDiagonalCornerClear(c2h)) {
                        continue;
                    }
                    KikoNavigator.Cell c1b = world.cell(cx + dir[0], cy - 1, cz);
                    KikoNavigator.Cell c2b = world.cell(cx, cy - 1, cz + dir[1]);
                    boolean c1SafeFloor = isStandableFloor(c1b) || c1b == KikoNavigator.Cell.WATER || c1f == KikoNavigator.Cell.WATER;
                    boolean c2SafeFloor = isStandableFloor(c2b) || c2b == KikoNavigator.Cell.WATER || c2f == KikoNavigator.Cell.WATER;
                    if (!c1SafeFloor || !c2SafeFloor || c1b == KikoNavigator.Cell.HAZARD || c2b == KikoNavigator.Cell.HAZARD) {
                        continue;
                    }
                    if (!world.canTraverseDoor(cx, cy, cz, nx, cy, nz)) continue;

                    boolean wet = feet == KikoNavigator.Cell.WATER || dFeet == KikoNavigator.Cell.WATER;
                    double cost = COST_DIAGONAL * (wet ? COST_WATER_MULT : 1.0)
                        + hazardProximityPenalty(world, nx, cy, nz)
                        + world.extraCost(nx, cy, nz);
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, nx, cy, nz, cost, gx, gy, gz, clampedRange);
                }
            }

            // 3. 竖直梯子/脚手架攀爬与水中上下游动
            if (Math.abs((cy + 1) - sy) <= MAX_VERTICAL_SEARCH) {
                KikoNavigator.Cell upFeet = world.cell(cx, cy + 1, cz);
                if (upFeet == KikoNavigator.Cell.UNLOADED) {
                    sawUnloaded = true;
                } else if ((feet == KikoNavigator.Cell.CLIMBABLE || upFeet == KikoNavigator.Cell.CLIMBABLE)
                    && isValidNode(world, cx, cy + 1, cz)) {
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, cx, cy + 1, cz, COST_CLIMB_UP + world.extraCost(cx, cy + 1, cz), gx, gy, gz, clampedRange);
                } else if (feet == KikoNavigator.Cell.WATER && upFeet == KikoNavigator.Cell.WATER
                    && isValidNode(world, cx, cy + 1, cz)) {
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, cx, cy + 1, cz, COST_SWIM_UP + world.extraCost(cx, cy + 1, cz), gx, gy, gz, clampedRange);
                }
            }
            if (Math.abs((cy - 1) - sy) <= MAX_VERTICAL_SEARCH) {
                KikoNavigator.Cell downFeet = world.cell(cx, cy - 1, cz);
                if (downFeet == KikoNavigator.Cell.UNLOADED) {
                    sawUnloaded = true;
                } else if ((feet == KikoNavigator.Cell.CLIMBABLE || downFeet == KikoNavigator.Cell.CLIMBABLE)
                    && isValidNode(world, cx, cy - 1, cz)) {
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, cx, cy - 1, cz, COST_CLIMB_DOWN + world.extraCost(cx, cy - 1, cz), gx, gy, gz, clampedRange);
                } else if (feet == KikoNavigator.Cell.WATER && downFeet == KikoNavigator.Cell.WATER
                    && isValidNode(world, cx, cy - 1, cz)) {
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, cx, cy - 1, cz, COST_SWIM_DOWN + world.extraCost(cx, cy - 1, cz), gx, gy, gz, clampedRange);
                }
            }
        }

        if (expanded >= maxNodes) hitBudget = true;
        if (bestKey != Long.MIN_VALUE && (bestScore < startScore - 0.5 || bestDist < startDist - 0.5)
            && (hitBudget || sawUnloaded)) {
            return new Plan(Status.PARTIAL, reconstruct(cameFrom, startKey, bestKey), expanded);
        }
        return new Plan(Status.UNREACHABLE, List.of(), expanded);
    }

    private static boolean expandParkour(WorldView world, KikoPathSupport.LongMinHeap open, Long2DoubleOpenHashMap gScore,
                                         Long2LongOpenHashMap cameFrom, Long2ByteOpenHashMap submerged,
                                         LongOpenHashSet closed, long current, double currentG, int currentSubmerged,
                                         int sx, int sy, int sz, int cx, int cy, int cz,
                                         int dx, int dz, int gx, int gy, int gz, int range, boolean canSprint) {
        int maxDist = canSprint ? 4 : 2;
        boolean sawUnloaded = false;
        boolean hazardUnderGap = false;

        for (int dist = 2; dist <= maxDist; dist++) {
            int gapX = cx + (dist - 1) * dx;
            int gapZ = cz + (dist - 1) * dz;
            if (Math.abs(gapX - sx) > MAX_SEARCH_RADIUS || Math.abs(gapZ - sz) > MAX_SEARCH_RADIUS) break;

            KikoNavigator.Cell gf = world.cell(gapX, cy, gapZ);
            KikoNavigator.Cell gh = world.cell(gapX, cy + 1, gapZ);
            KikoNavigator.Cell ga = world.cell(gapX, cy + 2, gapZ);
            if (gf == KikoNavigator.Cell.UNLOADED || gh == KikoNavigator.Cell.UNLOADED || ga == KikoNavigator.Cell.UNLOADED) {
                sawUnloaded = true;
                break;
            }
            if (gf != KikoNavigator.Cell.PASSABLE || gh != KikoNavigator.Cell.PASSABLE || ga != KikoNavigator.Cell.PASSABLE) break;

            KikoNavigator.Cell gb = world.cell(gapX, cy - 1, gapZ);
            if (gb == KikoNavigator.Cell.UNLOADED) {
                sawUnloaded = true;
                break;
            }
            if (dist > 2 && gb == KikoNavigator.Cell.SOLID) break;
            if (gb == KikoNavigator.Cell.HAZARD) hazardUnderGap = true;

            // 跨越 3 格沟壑（dist == 4）要求起跳点后方具备至少 1 格实心助跑道以获取疾跑初速
            if (dist == 4 && !hasParkourRunway(world, cx - dx, cy, cz - dz)) break;

            int landX = cx + dist * dx;
            int landZ = cz + dist * dz;
            if (Math.abs(landX - sx) > MAX_SEARCH_RADIUS || Math.abs(landZ - sz) > MAX_SEARCH_RADIUS) break;

            KikoNavigator.Cell lf = world.cell(landX, cy, landZ);
            KikoNavigator.Cell lh = world.cell(landX, cy + 1, landZ);
            KikoNavigator.Cell la = world.cell(landX, cy + 2, landZ);
            if (lf == KikoNavigator.Cell.UNLOADED || lh == KikoNavigator.Cell.UNLOADED || la == KikoNavigator.Cell.UNLOADED) {
                sawUnloaded = true;
            } else if ((lf == KikoNavigator.Cell.PASSABLE || lf == KikoNavigator.Cell.WATER)
                && lh == KikoNavigator.Cell.PASSABLE && la == KikoNavigator.Cell.PASSABLE
                && isValidNode(world, landX, cy, landZ)) {
                double cost = COST_PARKOUR_BASE + COST_PARKOUR_PER_BLOCK * dist
                    + (dist == 4 ? COST_PARKOUR_LONG_EXTRA : 0.0)
                    + (hazardUnderGap ? COST_PARKOUR_OVER_HAZARD : 0.0)
                    + (lf == KikoNavigator.Cell.WATER ? 1.0 : 0.0)
                    + hazardProximityPenalty(world, landX, cy, landZ)
                    + world.extraCost(landX, cy, landZ);
                relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                    cy, landX, cy, landZ, cost, gx, gy, gz, range);
            }

            // 上升跑酷（1 格沟壑 + 1 格抬升，需疾跑）
            if (dist == 2 && canSprint && Math.abs((cy + 1) - sy) <= MAX_VERTICAL_SEARCH) {
                KikoNavigator.Cell gapTop = world.cell(gapX, cy + 3, gapZ);
                KikoNavigator.Cell ulf = world.cell(landX, cy + 1, landZ);
                KikoNavigator.Cell ulh = world.cell(landX, cy + 2, landZ);
                KikoNavigator.Cell ulb = world.cell(landX, cy, landZ);
                if (gapTop == KikoNavigator.Cell.UNLOADED || ulf == KikoNavigator.Cell.UNLOADED
                    || ulh == KikoNavigator.Cell.UNLOADED || ulb == KikoNavigator.Cell.UNLOADED) {
                    sawUnloaded = true;
                } else if (gapTop == KikoNavigator.Cell.PASSABLE && ulf == KikoNavigator.Cell.PASSABLE
                    && ulh == KikoNavigator.Cell.PASSABLE && ulb == KikoNavigator.Cell.SOLID
                    && world.floorHeight(landX, cy, landZ) <= 1.0) {
                    double cost = COST_PARKOUR_BASE + COST_PARKOUR_PER_BLOCK * dist + COST_PARKOUR_ASCEND_EXTRA
                        + (hazardUnderGap ? COST_PARKOUR_OVER_HAZARD : 0.0)
                        + hazardProximityPenalty(world, landX, cy + 1, landZ)
                        + world.extraCost(landX, cy + 1, landZ);
                    relax(world, open, gScore, cameFrom, submerged, closed, current, currentG, currentSubmerged,
                        cy, landX, cy + 1, landZ, cost, gx, gy, gz, range);
                }
            }
        }
        return sawUnloaded;
    }

    private static boolean hasParkourRunway(WorldView world, int rx, int ry, int rz) {
        return world.cell(rx, ry, rz) == KikoNavigator.Cell.PASSABLE
            && world.cell(rx, ry + 1, rz) == KikoNavigator.Cell.PASSABLE
            && world.cell(rx, ry - 1, rz) == KikoNavigator.Cell.SOLID
            && world.canJumpOneBlockFromFloor(rx, ry - 1, rz)
            && world.floorHeight(rx, ry - 1, rz) >= 0.85;
    }

    private static double hazardProximityPenalty(WorldView world, int x, int y, int z) {
        for (int[] dir : CARDINALS) {
            if (world.cell(x + dir[0], y, z + dir[1]) == KikoNavigator.Cell.HAZARD
                || world.cell(x + dir[0], y - 1, z + dir[1]) == KikoNavigator.Cell.HAZARD) {
                return COST_HAZARD_NEAR;
            }
        }
        return 0.0;
    }

    private static void relax(WorldView world, KikoPathSupport.LongMinHeap open, Long2DoubleOpenHashMap gScore,
                              Long2LongOpenHashMap cameFrom, Long2ByteOpenHashMap submerged,
                              LongOpenHashSet closed, long current, double currentG,
                              int currentSubmerged, int cy, int nx, int ny, int nz, double stepCost,
                              int gx, int gy, int gz, int range) {
        boolean nextHeadSubmerged = world.cell(nx, ny + 1, nz) == KikoNavigator.Cell.WATER;
        if (nextHeadSubmerged && ny <= cy && currentSubmerged + 1 > MAX_SUBMERGED_STEPS) {
            return;
        }
        long nextKey = BlockPos.asLong(nx, ny, nz);
        if (closed.contains(nextKey)) return;
        double tentativeG = currentG + stepCost;
        if (tentativeG < gScore.get(nextKey)) {
            gScore.put(nextKey, tentativeG);
            cameFrom.put(nextKey, current);
            submerged.put(nextKey, nextHeadSubmerged ? (byte) Math.min(126, currentSubmerged + 1) : (byte) 0);
            double f = tentativeG + HEURISTIC_WEIGHT * heuristic(nx, ny, nz, gx, gy, gz, range);
            open.push(nextKey, f);
        }
    }

    private static List<BlockPos> reconstruct(Long2LongOpenHashMap cameFrom, long startKey, long endKey) {
        var reversed = new ArrayList<BlockPos>();
        long cursor = endKey;
        while (true) {
            reversed.add(BlockPos.of(cursor));
            if (cursor == startKey || !cameFrom.containsKey(cursor)) break;
            cursor = cameFrom.get(cursor);
        }
        Collections.reverse(reversed);
        return reversed;
    }
}
