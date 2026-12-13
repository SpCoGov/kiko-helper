package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoFabric;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * 寻路运行时支撑组件：管理分帧区块快照捕获与后台单线程 A* 调度队列、路线结果构建、
 * 前方敌对生物拦路扫描以及门/栅栏门自动开启与通行后原样恢复。
 */
final class KikoNavigationSupport {
    private static final long ASYNC_SEARCH_TIME_LIMIT_NS = TimeUnit.MILLISECONDS.toNanos(1500);
    private static final int CAPTURE_STEPS_PER_TICK = 32;
    private static final long CAPTURE_BUDGET_NS = TimeUnit.MILLISECONDS.toNanos(1);

    private static final ArrayDeque<BooleanSupplier> CAPTURES = new ArrayDeque<>();
    private static final ExecutorService PLANNER = Executors.newSingleThreadExecutor(runnable -> {
        var thread = new Thread(runnable, "kiko-navigator");
        thread.setDaemon(true);
        return thread;
    });

    private KikoNavigationSupport() {}

    /**
     * 增量捕获世界区块快照并在后台线程提交 A* 搜索的异步任务。
     */
    static final class SearchJob implements BooleanSupplier {
        final KikoWorldSnapshot snapshot;
        private final ServerLevel level;
        private final ServerPlayer actor;
        private final Map<Integer, KikoNavigator.MobThreat> threats = new LinkedHashMap<>();
        private int nextColumn;
        private final CompletableFuture<Void> captured = new CompletableFuture<>();
        final BlockPos anchor;
        final KikoNavigationWalk.SearchMode mode;
        final int targetStopIndex;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final CompletableFuture<KikoPathfinder.Plan> future;

        SearchJob(ServerLevel level, ServerPlayer actor, KikoWorldSnapshot snapshot, BlockPos start,
                  BlockPos goal, int range, boolean canSprint, KikoNavigationWalk.SearchMode mode, int targetStopIndex) {
            this.level = level;
            this.actor = actor;
            this.snapshot = snapshot;
            this.anchor = start;
            this.mode = mode;
            this.targetStopIndex = targetStopIndex;
            this.future = captured.thenApplyAsync(ignored -> {
                snapshot.threatCosts = new KikoWorldSnapshot.ThreatCosts(List.copyOf(threats.values()));
                long deadline = System.nanoTime() + ASYNC_SEARCH_TIME_LIMIT_NS;
                return KikoPathfinder.findPath(snapshot, start, goal, range,
                    KikoPathfinder.MAX_EXPANDED_NODES, true, canSprint, deadline, cancelled);
            }, PLANNER);
            CAPTURES.addLast(this);
        }

        @Override
        public boolean getAsBoolean() {
            if (cancelled.get()) return true;
            try {
                snapshot.captureColumn(level, actor, nextColumn++, threats);
                if (nextColumn < snapshot.chunks.length) return cancelled.get();
                captured.complete(null);
            } catch (RuntimeException failed) {
                captured.completeExceptionally(failed);
            }
            return true;
        }

        void cancel() {
            cancelled.set(true);
            CAPTURES.remove(this);
            future.cancel(false);
            captured.cancel(false);
        }
    }

    static void drainPendingCaptures() {
        drainCaptures(CAPTURES, CAPTURE_STEPS_PER_TICK, CAPTURE_BUDGET_NS);
    }

    static void drainCaptures(ArrayDeque<BooleanSupplier> queue, int maxSteps, long budgetNs) {
        long started = System.nanoTime();
        for (int i = 0; i < maxSteps && !queue.isEmpty(); i++) {
            var step = queue.removeFirst();
            if (!step.getAsBoolean()) queue.addLast(step);
            if (System.nanoTime() - started >= budgetNs) break;
        }
    }

    static boolean isSettled(ServerPlayer actor) {
        return actor.onGround() || actor.isInWater() || actor.onClimbable();
    }

    static boolean atStop(KikoPathfinder.WorldView live, BlockPos current,
                          KikoNavigator.Stop stop, KikoPathfinder.Plan plan) {
        BlockPos goal = stop.pos();
        boolean allowOccluded = plan != null && plan.confirmsOccludedStart(current)
            && KikoPathfinder.isValidNode(live, current.getX(), current.getY(), current.getZ());
        return KikoPathfinder.inGoal(live, current.getX(), current.getY(), current.getZ(),
            goal.getX(), goal.getY(), goal.getZ(), stop.range(), !allowOccluded);
    }

    static void faceGoalIfApplicable(ServerPlayer actor, BlockPos goal, int range) {
        if (range <= 0) return;
        double dx = (goal.getX() + 0.5) - actor.getX();
        double dz = (goal.getZ() + 0.5) - actor.getZ();
        if (Math.hypot(dx, dz) > 0.25) {
            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            actor.setYRot(yaw);
            actor.setYHeadRot(yaw);
        }
    }

    static Map<String, Object> visitedStopEntry(int index, KikoNavigator.Stop stop, ServerPlayer actor) {
        var entry = new LinkedHashMap<String, Object>();
        entry.put("index", index);
        entry.put("goal", List.of(stop.pos().getX(), stop.pos().getY(), stop.pos().getZ()));
        entry.put("range", stop.range());
        entry.put("position", List.of(
            Math.round(actor.getX() * 100.0) / 100.0,
            Math.round(actor.getY() * 100.0) / 100.0,
            Math.round(actor.getZ() * 100.0) / 100.0));
        return entry;
    }

    static Map<String, Object> buildRouteOutcome(String status, ServerPlayer actor, List<KikoNavigator.Stop> stops,
                                                 int currentStopIndex, List<Map<String, Object>> visitedStops,
                                                 int ticks, int waypointsReached, int replans,
                                                 int mobEvades, String reason) {
        KikoNavigator.Stop finalStop = stops.getLast();
        BlockPos goal = finalStop.pos();
        int range = finalStop.range();
        var out = new LinkedHashMap<String, Object>();
        out.put("status", status);
        out.put("player", KikoFabric.playerPosition(actor));
        out.put("goal", List.of(goal.getX(), goal.getY(), goal.getZ()));
        out.put("range", range);
        double dist = Math.round(actor.position().distanceTo(Vec3.atBottomCenterOf(goal)) * 100.0) / 100.0;
        out.put("distance_to_goal", dist);
        if (stops.size() > 1) {
            out.put("waypoints_total", stops.size());
            out.put("waypoints_completed", visitedStops.size());
            out.put("visited_waypoints", List.copyOf(visitedStops));
            if (!"arrived".equals(status) && currentStopIndex < stops.size()) {
                KikoNavigator.Stop failedStop = stops.get(currentStopIndex);
                out.put("failed_waypoint_index", currentStopIndex);
                out.put("failed_waypoint", List.of(
                    failedStop.pos().getX(), failedStop.pos().getY(), failedStop.pos().getZ()));
                String progressSuffix = String.format(Locale.ROOT,
                    "（已完成 %d/%d 个节点，前往第 %d 个节点 (%d, %d, %d) 时停止）",
                    visitedStops.size(), stops.size(), currentStopIndex + 1,
                    failedStop.pos().getX(), failedStop.pos().getY(), failedStop.pos().getZ());
                reason = (reason == null || reason.isEmpty()) ? progressSuffix : reason + progressSuffix;
            }
        }
        out.put("ticks", ticks);
        out.put("steps", waypointsReached);
        out.put("replans", replans);
        if (mobEvades > 0) out.put("mob_evades", mobEvades);
        if (reason != null) out.put("reason", reason);
        return out;
    }

    static Vec3 waypointTarget(ServerLevel level, BlockPos wp) {
        BlockPos below = wp.below();
        double y = wp.getY();
        if (level.isLoaded(below)) {
            var belowState = level.getBlockState(below);
            var shape = belowState.getCollisionShape(level, below);
            if (!shape.isEmpty() && !belowState.is(BlockTags.CLIMBABLE)) {
                double maxY = shape.max(Direction.Axis.Y);
                if (maxY > 0.15 && maxY <= 1.0) {
                    y = below.getY() + maxY;
                }
            }
        }
        return new Vec3(wp.getX() + 0.5, y, wp.getZ() + 0.5);
    }

    static boolean hostileMobBlockingAhead(ServerLevel level, ServerPlayer actor,
                                           KikoPathfinder.Plan plan, int waypointIndex) {
        var threats = KikoWorldSnapshot.hostileEntities(level, actor, actor.getBoundingBox().inflate(14.0));
        if (threats.isEmpty()) return false;
        int end = Math.min(plan.path().size() - 1, waypointIndex + 5);
        for (LivingEntity entity : threats) {
            KikoNavigator.MobThreat threat = KikoWorldSnapshot.threatProfile(entity, actor);
            double trigger = Math.min(threat.radius() * 0.72, 5.2);
            double trigger2 = trigger * trigger;
            double kdx = actor.getX() - threat.x();
            double kdy = (actor.getY() + 0.5) - threat.y();
            double kdz = actor.getZ() - threat.z();
            double actorDist2 = kdx * kdx + kdy * kdy + kdz * kdz;
            for (int i = waypointIndex; i <= end; i++) {
                BlockPos wp = plan.path().get(i);
                double wx = wp.getX() + 0.5 - threat.x();
                double wy = wp.getY() + 0.5 - threat.y();
                double wz = wp.getZ() + 0.5 - threat.z();
                double wpDist2 = wx * wx + wy * wy + wz * wz;
                if (wpDist2 <= trigger2 && wpDist2 < actorDist2 + 0.5) {
                    return true;
                }
            }
        }
        return false;
    }

    static void openDoorsAhead(ServerLevel level, ServerPlayer actor, KikoPathfinder.Plan plan,
                               int waypointIndex, Map<BlockPos, Boolean> toggledDoors) {
        BlockPos actorBlock = actor.blockPosition();
        if (waypointIndex < plan.path().size()) {
            var toggledThisTick = new HashSet<BlockPos>(4);
            BlockPos currWp = plan.path().get(waypointIndex);
            BlockPos prevWp = waypointIndex > 0 ? plan.path().get(waypointIndex - 1) : actorBlock;
            tryClearDoorForStep(level, actor, toggledDoors, actorBlock, actorBlock, currWp, toggledThisTick);
            tryClearDoorForStep(level, actor, toggledDoors, currWp, prevWp, currWp, toggledThisTick);
            tryClearDoorForStep(level, actor, toggledDoors, currWp.above(), prevWp, currWp, toggledThisTick);
            if (waypointIndex + 1 < plan.path().size()) {
                BlockPos nextWp = plan.path().get(waypointIndex + 1);
                if (actorBlock.equals(currWp)) {
                    tryClearDoorForStep(level, actor, toggledDoors, currWp, currWp, nextWp, toggledThisTick);
                    tryClearDoorForStep(level, actor, toggledDoors, currWp.above(), currWp, nextWp, toggledThisTick);
                }
                tryClearDoorForStep(level, actor, toggledDoors, nextWp, currWp, nextWp, toggledThisTick);
                tryClearDoorForStep(level, actor, toggledDoors, nextWp.above(), currWp, nextWp, toggledThisTick);
            }
        }
    }

    private static void tryClearDoorForStep(ServerLevel level, ServerPlayer actor, Map<BlockPos, Boolean> toggledDoors,
                                            BlockPos pos, BlockPos stepFrom, BlockPos stepTo, Set<BlockPos> toggledThisTick) {
        if (!level.isLoaded(pos)) return;
        if (actor.position().distanceToSqr(Vec3.atCenterOf(pos)) > 9.0) return;
        var state = level.getBlockState(pos);
        if (state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand()) {
            BlockPos lower = state.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER ? pos.below() : pos;
            if (!level.isLoaded(lower) || !toggledThisTick.add(lower.immutable())) return;
            var lowerState = lower.equals(pos) ? state : level.getBlockState(lower);
            if (lowerState.getBlock() instanceof DoorBlock lowerDoor
                && KikoPathfinder.doorBlocksStep(lowerState, lower.getX(), lower.getZ(),
                    stepFrom.getX(), stepFrom.getZ(), stepTo.getX(), stepTo.getZ())) {
                boolean currentOpen = lowerState.getValue(DoorBlock.OPEN);
                toggledDoors.putIfAbsent(lower.immutable(), currentOpen);
                lowerDoor.setOpen(actor, level, lowerState, lower, !currentOpen);
            } else {
                toggledThisTick.remove(lower);
            }
        } else if (state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN)) {
            if (!toggledThisTick.add(pos.immutable())) return;
            toggledDoors.putIfAbsent(pos.immutable(), false);
            state.useWithoutItem(level, actor, new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
            var after = level.getBlockState(pos);
            if (!(after.getBlock() instanceof FenceGateBlock && after.getValue(FenceGateBlock.OPEN))) {
                toggledDoors.remove(pos);
            }
        }
    }

    static void closePassedDoors(ServerLevel level, ServerPlayer actor, Map<BlockPos, Boolean> toggledDoors,
                                 KikoPathfinder.Plan plan, int waypointIndex,
                                 KikoPathfinder.Plan prefetchedNextPlan, boolean hasValidPrefetch,
                                 boolean finishing) {
        if (toggledDoors.isEmpty()) return;
        var it = toggledDoors.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            BlockPos pos = entry.getKey();
            boolean originalOpen = entry.getValue();
            if (!level.isLoaded(pos) || !areNeighborSignalChunksLoaded(level, pos)) {
                it.remove();
                continue;
            }
            double dx = actor.getX() - (pos.getX() + 0.5);
            double dz = actor.getZ() - (pos.getZ() + 0.5);
            double horizSqr = dx * dx + dz * dz;
            var doorBox = new AABB(pos.getX() - 0.05, pos.getY(), pos.getZ() - 0.05,
                pos.getX() + 1.05, pos.getY() + 2.0, pos.getZ() + 1.05);
            if (actor.getBoundingBox().intersects(doorBox) || (!finishing && horizSqr <= 1.96)) {
                continue;
            }
            if (!finishing && isStillAhead(pos, plan, waypointIndex, prefetchedNextPlan, hasValidPrefetch)) {
                continue;
            }
            if (level.hasNeighborSignal(pos) || level.hasNeighborSignal(pos.above())) {
                it.remove();
                continue;
            }
            var state = level.getBlockState(pos);
            if (state.getBlock() instanceof DoorBlock door
                && door.type().canOpenByHand()
                && state.getValue(DoorBlock.OPEN) != originalOpen) {
                door.setOpen(actor, level, state, pos, originalOpen);
            } else if (state.getBlock() instanceof FenceGateBlock
                && state.getValue(FenceGateBlock.OPEN) != originalOpen) {
                state.useWithoutItem(level, actor, new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
            }
            it.remove();
        }
    }

    private static boolean areNeighborSignalChunksLoaded(ServerLevel level, BlockPos pos) {
        int minCx = (pos.getX() - 2) >> 4;
        int maxCx = (pos.getX() + 2) >> 4;
        int minCz = (pos.getZ() - 2) >> 4;
        int maxCz = (pos.getZ() + 2) >> 4;
        var cs = level.getChunkSource();
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (cs.getChunkNow(cx, cz) == null) return false;
            }
        }
        return true;
    }

    private static boolean isStillAhead(BlockPos doorPos, KikoPathfinder.Plan plan, int waypointIndex,
                                        KikoPathfinder.Plan prefetchedNextPlan, boolean hasValidPrefetch) {
        if (plan != null) {
            for (int i = waypointIndex; i < plan.path().size(); i++) {
                BlockPos wp = plan.path().get(i);
                if (wp.equals(doorPos) || wp.below().equals(doorPos) || wp.above().equals(doorPos)) {
                    return true;
                }
            }
        }
        if (hasValidPrefetch && prefetchedNextPlan != null) {
            for (BlockPos wp : prefetchedNextPlan.path()) {
                if (wp.equals(doorPos) || wp.below().equals(doorPos) || wp.above().equals(doorPos)) {
                    return true;
                }
            }
        }
        return false;
    }
}
