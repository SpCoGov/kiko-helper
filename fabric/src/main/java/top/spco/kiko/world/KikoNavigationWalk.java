package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * 实时寻路行走状态机：驱动玩家/分身/假人沿 A* 规划路径执行逐刻转向、跳跃、跑酷、
 * 攀爬、游泳、自动开关门、动态避怪重算及长距离后台拼接与下一站点预取。
 * <p>异步快照队列、结果构建与自动开关门支撑拆分至 {@link KikoNavigationSupport}。
 */
final class KikoNavigationWalk {
    private static final int MAX_WALK_TICKS = 2400;
    private static final int MAX_ROUTE_WALK_TICKS = 12000;
    private static final int STUCK_REPLAN_TICKS = 40;
    private static final int MAX_STUCK_REPLANS = 8;
    private static final int MAX_SEGMENTS = 48;
    private static final int SPLICE_LOOKAHEAD_WAYPOINTS = 14;
    private static final int MOB_SCAN_INTERVAL_TICKS = 5;
    private static final int MOB_REPLAN_COOLDOWN_TICKS = 15;
    private static final double OFF_PATH_REPLAN_DIST = 4.0;

    enum SearchMode {
        INITIAL,
        SPLICE_SAME_STOP,
        PREFETCH_NEXT_STOP
    }

    static void drainPendingCaptures() {
        KikoNavigationSupport.drainPendingCaptures();
    }

    static void drainCaptures(ArrayDeque<BooleanSupplier> queue, int maxSteps, long budgetNs) {
        KikoNavigationSupport.drainCaptures(queue, maxSteps, budgetNs);
    }

    static boolean isSettled(ServerPlayer actor) {
        return KikoNavigationSupport.isSettled(actor);
    }

    static boolean atStop(KikoPathfinder.WorldView live, BlockPos current,
                          KikoNavigator.Stop stop, KikoPathfinder.Plan plan) {
        return KikoNavigationSupport.atStop(live, current, stop, plan);
    }

    static void faceGoalIfApplicable(ServerPlayer actor, BlockPos goal, int range) {
        KikoNavigationSupport.faceGoalIfApplicable(actor, goal, range);
    }

    static Map<String, Object> visitedStopEntry(int index, KikoNavigator.Stop stop, ServerPlayer actor) {
        return KikoNavigationSupport.visitedStopEntry(index, stop, actor);
    }

    static Map<String, Object> buildRouteOutcome(String status, ServerPlayer actor, List<KikoNavigator.Stop> stops,
                                                 int currentStopIndex, List<Map<String, Object>> visitedStops,
                                                 int ticks, int waypointsReached, int replans,
                                                 int mobEvades, String reason) {
        return KikoNavigationSupport.buildRouteOutcome(status, actor, stops, currentStopIndex, visitedStops,
            ticks, waypointsReached, replans, mobEvades, reason);
    }

    final ServerPlayer actor;
    final KikoNavigator.Driver driver;
    final ServerLevel level;
    private final KikoPathfinder.WorldView liveTerrain;
    final List<KikoNavigator.Stop> stops;
    final int maxWalkTicks;
    final List<Map<String, Object>> visitedStops;
    final CompletableFuture<Object> result = new CompletableFuture<>();
    private final Map<BlockPos, Boolean> toggledDoors = new LinkedHashMap<>();

    private int currentStopIndex;
    private KikoPathfinder.Plan plan;
    private KikoPathfinder.Plan prefetchedNextPlan;
    private BlockPos failedSpliceAnchor;
    private int prefetchedForStopIndex = -1;
    private KikoNavigationSupport.SearchJob pendingSearch;
    private int waypointIndex;
    private int totalTicks;
    private int waypointsReached;
    private int stuckReplans;
    private int totalReplans;
    private int mobEvades;
    private int segments;
    private int lastMobReplanTick = -MOB_REPLAN_COOLDOWN_TICKS;
    private double bestWaypointDist = Double.POSITIVE_INFINITY;
    private int ticksWithoutProgress;
    private boolean pausedForMob;
    private final boolean particles;
    private int nextParticleTick;

    KikoNavigationWalk(ServerPlayer actor, KikoNavigator.Driver driver, ServerLevel level,
                       List<KikoNavigator.Stop> stops, int initialStopIndex, List<Map<String, Object>> preVisited, boolean particles) {
        this.actor = actor;
        this.driver = driver;
        this.level = level;
        this.liveTerrain = KikoWorldSnapshot.directView(level);
        this.stops = List.copyOf(stops);
        this.maxWalkTicks = stops.size() <= 1
            ? MAX_WALK_TICKS
            : Math.min(MAX_ROUTE_WALK_TICKS, MAX_WALK_TICKS * stops.size());
        this.visitedStops = new ArrayList<>(preVisited);
        this.currentStopIndex = initialStopIndex;
        this.particles = particles;
    }

    private KikoNavigator.Stop currentStop() {
        return stops.get(Math.min(currentStopIndex, stops.size() - 1));
    }

    void startAsyncSearch(BlockPos origin, SearchMode mode, int stopIdx) {
        startAsyncSearch(origin, mode, stopIdx, false);
    }

    private void startAsyncSearch(BlockPos origin, SearchMode mode, int stopIdx, boolean fullSize) {
        cancelPendingSearch();
        KikoNavigator.Stop targetStop = stops.get(stopIdx);
        var window = KikoNavigator.SnapshotWindow.around(origin, targetStop.pos(), fullSize);
        var snapshot = new KikoWorldSnapshot(level, origin, targetStop.pos(), window);
        boolean canSprint = actor.getFoodData().getFoodLevel() > 6;
        pendingSearch = new KikoNavigationSupport.SearchJob(level, actor, snapshot, origin, targetStop.pos(),
            targetStop.range(), canSprint, mode, stopIdx);
    }

    private void cancelPendingSearch() {
        if (pendingSearch != null) {
            pendingSearch.cancel();
            pendingSearch = null;
        }
    }

    private void setPlan(KikoPathfinder.Plan next) {
        this.plan = next;
        this.failedSpliceAnchor = null;
        this.waypointIndex = next.path().size() > 1 ? 1 : 0;
        this.bestWaypointDist = Double.POSITIVE_INFINITY;
        this.ticksWithoutProgress = 0;
        this.pausedForMob = false;
    }

    private void splicePlan(KikoPathfinder.Plan continuation) {
        var merged = new ArrayList<BlockPos>();
        int keepFrom = Math.max(0, Math.min(waypointIndex - 1, plan.path().size() - 1));
        for (int i = keepFrom; i < plan.path().size(); i++) {
            merged.add(plan.path().get(i));
        }
        for (int i = 1; i < continuation.path().size(); i++) {
            merged.add(continuation.path().get(i));
        }
        int shiftedIndex = Math.max(0, waypointIndex - keepFrom);
        this.plan = new KikoPathfinder.Plan(continuation.status(), merged, continuation.expandedNodes());
        this.waypointIndex = Math.min(shiftedIndex, Math.max(0, merged.size() - 1));
        this.segments++;
    }

    /**
     * 每刻推进异步搜索验收、路径点推进、避怪检查、自动开关门与运动控制输入下发。
     *
     * @return 若本次行程已结束（抵达、受阻、超时或中断）返回 {@code true}
     */
    boolean tick() {
        if (result.isDone() || actor.isRemoved() || actor.isDeadOrDying() || actor.level() != level) {
            finish("interrupted", "寻路已中断。");
            return true;
        }
        if (++totalTicks > maxWalkTicks) {
            finish("timed_out", "已达到单次寻路时间上限（" + (maxWalkTicks / 20) + " 秒），可从当前位置继续前往目标。");
            return true;
        }

        // 轮询已完成的异步寻路任务
        if (pendingSearch != null && pendingSearch.future.isDone()) {
            var finished = pendingSearch;
            pendingSearch = null;
            KikoPathfinder.Plan next;
            try {
                next = finished.future.getNow(null);
            } catch (RuntimeException failed) {
                next = new KikoPathfinder.Plan(KikoPathfinder.Status.UNREACHABLE, List.of(), 0);
            }
            if (next != null && finished.snapshot.window.shouldWiden(finished.snapshot.touchedEdge, next.status())) {
                startAsyncSearch(finished.anchor, finished.mode, finished.targetStopIndex, true);
            } else if (finished.mode == SearchMode.PREFETCH_NEXT_STOP && finished.targetStopIndex == currentStopIndex + 1) {
                prefetchedForStopIndex = finished.targetStopIndex;
                if (next != null
                    && next.status() != KikoPathfinder.Status.CANCELLED
                    && next.status() != KikoPathfinder.Status.UNREACHABLE
                    && !next.path().isEmpty()) {
                    prefetchedNextPlan = next;
                }
            } else if (finished.targetStopIndex == currentStopIndex) {
                if (next == null || next.status() == KikoPathfinder.Status.CANCELLED) {
                    // 忽略已取消的搜索结果
                } else if (next.status() == KikoPathfinder.Status.UNREACHABLE || next.path().isEmpty()) {
                    if (finished.mode == SearchMode.SPLICE_SAME_STOP && plan != null && waypointIndex < plan.path().size()) {
                        failedSpliceAnchor = finished.anchor;
                    } else {
                        KikoNavigator.Stop curr = currentStop();
                        String reason = plan == null
                            ? (curr.range() == 0 && !KikoPathfinder.isValidNode(liveTerrain, curr.pos().getX(), curr.pos().getY(), curr.pos().getZ())
                                ? "目标坐标不可站立（可能是实心方块、危险方块或悬空）；如果要走到方块旁边，请将 range 设为 1–3。"
                                : "找不到安全可达的路径（可能被墙体、铁门、岩浆、深坑或未加载区块阻隔）。")
                            : "路径因地形变化、敌对生物封路或未加载区块中断，已停在当前位置。";
                        finish(plan == null ? "unreachable" : "blocked", reason);
                        return true;
                    }
                } else if (finished.mode == SearchMode.SPLICE_SAME_STOP && plan != null && !plan.path().isEmpty()
                    && plan.path().getLast().equals(finished.anchor)) {
                    splicePlan(next);
                } else {
                    segments++;
                    setPlan(next);
                }
            }
        }

        if (plan == null || pausedForMob) {
            driver.stop();
            return false;
        }

        KikoNavigationSupport.closePassedDoors(level, actor, toggledDoors, plan, waypointIndex,
            prefetchedNextPlan, prefetchedForStopIndex == currentStopIndex + 1, false);

        int stopOutcome = advanceReachedStops();
        if (stopOutcome > 0) return true;
        if (stopOutcome < 0) {
            driver.stop();
            return false;
        }

        // 提前在后台拼接长距离分段路径或预取下一个途经点路线
        if (pendingSearch == null && plan.path().size() - waypointIndex <= SPLICE_LOOKAHEAD_WAYPOINTS) {
            if (plan.status() == KikoPathfinder.Status.PARTIAL && segments < MAX_SEGMENTS
                && !plan.path().getLast().equals(failedSpliceAnchor)) {
                startAsyncSearch(plan.path().getLast(), SearchMode.SPLICE_SAME_STOP, currentStopIndex);
            } else if (plan.status() == KikoPathfinder.Status.COMPLETE
                && currentStopIndex + 1 < stops.size()
                && prefetchedForStopIndex != currentStopIndex + 1) {
                startAsyncSearch(plan.path().getLast(), SearchMode.PREFETCH_NEXT_STOP, currentStopIndex + 1);
            }
        }

        boolean isFinalStop = currentStopIndex == stops.size() - 1;
        while (waypointIndex < plan.path().size()) {
            BlockPos wp = plan.path().get(waypointIndex);
            BlockPos prev = waypointIndex > 0 ? plan.path().get(waypointIndex - 1) : null;
            boolean parkourLanding = prev != null && KikoPathfinder.isParkourStep(prev, wp);
            boolean wpClimbable = level.isLoaded(wp)
                && (level.getBlockState(wp).is(BlockTags.CLIMBABLE)
                    || level.getBlockState(wp.below()).is(BlockTags.CLIMBABLE));
            boolean isDrop = prev != null && wp.getY() < prev.getY() && !parkourLanding && !wpClimbable;
            Vec3 wpTarget = waypointTarget(wp);
            double dx = wpTarget.x - actor.getX();
            double dz = wpTarget.z - actor.getZ();
            double dy = wpTarget.y - actor.getY();
            double horiz = Math.hypot(dx, dz);
            boolean isLast = waypointIndex == plan.path().size() - 1;
            boolean tight = (isLast && isFinalStop) || needsPrecision(waypointIndex);
            double hTol = (parkourLanding || (isDrop && !isLast)) ? 0.48 : (tight ? 0.34 : 0.48);
            double yTol = tight ? 0.55 : 0.70;
            boolean settledOk = (!parkourLanding && !isDrop) || isSettled(actor);
            boolean landedForwardOnNextSegment = false;
            if (isDrop && settledOk && Math.abs(dy) <= yTol && !isLast && horiz > hTol
                && !isDoorGateOrClimbableAt(wp)) {
                Vec3 nextTarget = waypointTarget(plan.path().get(waypointIndex + 1));
                double segX = nextTarget.x - wpTarget.x;
                double segZ = nextTarget.z - wpTarget.z;
                double segLen = Math.hypot(segX, segZ);
                if (segLen > 1e-4) {
                    double relX = actor.getX() - wpTarget.x;
                    double relZ = actor.getZ() - wpTarget.z;
                    double along = (relX * segX + relZ * segZ) / segLen;
                    double lateral = Math.abs(relX * (-segZ) + relZ * segX) / segLen;
                    landedForwardOnNextSegment = along >= 0.0 && along <= segLen && lateral <= 0.42;
                }
            }
            if (settledOk && Math.abs(dy) <= yTol && (horiz <= hTol || landedForwardOnNextSegment)) {
                waypointIndex++;
                waypointsReached++;
                bestWaypointDist = Double.POSITIVE_INFINITY;
                ticksWithoutProgress = 0;
            } else {
                break;
            }
        }

        if (waypointIndex >= plan.path().size()) {
            if (plan.status() == KikoPathfinder.Status.COMPLETE) {
                int endStopOutcome = advanceReachedStops();
                if (endStopOutcome > 0) return true;
                if (endStopOutcome < 0) {
                    driver.stop();
                    return false;
                }
                if (plan == null) {
                    driver.stop();
                    return false;
                }
                if (waypointIndex >= plan.path().size()) {
                    return requestReplan(true, false);
                }
            } else {
                if (pendingSearch != null && pendingSearch.mode == SearchMode.SPLICE_SAME_STOP) {
                    driver.stop();
                    return false;
                }
                if (segments >= MAX_SEGMENTS) {
                    finish("blocked", "已分段前进多段仍未抵达目标，可从当前位置继续。");
                    return true;
                }
                return requestReplan(false, false);
            }
        }

        // 周期性扫描前方路径点是否出现新增敌对生物拦路
        if (totalTicks % MOB_SCAN_INTERVAL_TICKS == 0
            && totalTicks - lastMobReplanTick >= MOB_REPLAN_COOLDOWN_TICKS
            && isSettled(actor)
            && KikoNavigationSupport.hostileMobBlockingAhead(level, actor, plan, waypointIndex)) {
            lastMobReplanTick = totalTicks;
            mobEvades++;
            return requestReplan(false, true);
        }

        BlockPos wp = plan.path().get(waypointIndex);
        if (!KikoPathfinder.isValidNode(liveTerrain, wp.getX(), wp.getY(), wp.getZ())) {
            return requestReplan(true, false);
        }
        BlockPos prev = waypointIndex > 0 ? plan.path().get(waypointIndex - 1) : null;
        boolean isParkour = prev != null && KikoPathfinder.isParkourStep(prev, wp);
        Vec3 target = waypointTarget(wp);
        double dx = target.x - actor.getX();
        double dz = target.z - actor.getZ();
        double dy = target.y - actor.getY();
        double horiz = Math.hypot(dx, dz);
        double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);

        int parkourGapDist = isParkour
            ? Math.max(Math.abs(wp.getX() - prev.getX()), Math.abs(wp.getZ() - prev.getZ()))
            : 0;
        boolean midAirParkour = isParkour && !actor.onGround()
            && actor.getY() >= Math.min(prev.getY(), wp.getY()) - 0.6;

        // 卡死、偏离路径或跑酷坠落重规划检测
        if (isParkour && actor.getY() < Math.min(prev.getY(), wp.getY()) - 1.25 && isSettled(actor)) {
            return requestReplan(true, false);
        }
        if (!midAirParkour) {
            if (dist3d < bestWaypointDist - 0.05) {
                bestWaypointDist = dist3d;
                ticksWithoutProgress = 0;
            } else {
                ticksWithoutProgress++;
            }
            double offPathLimit = isParkour ? (parkourGapDist + 2.5) : OFF_PATH_REPLAN_DIST;
            if (dist3d > offPathLimit || ticksWithoutProgress >= STUCK_REPLAN_TICKS) {
                return requestReplan(true, false);
            }
        }

        KikoNavigationSupport.openDoorsAhead(level, actor, plan, waypointIndex, toggledDoors);
        if (particles && totalTicks >= nextParticleTick) {
            showPath();
            nextParticleTick = totalTicks + KikoPathParticles.INTERVAL;
        }

        if (isParkour) {
            driveParkourStep(prev, wp, parkourGapDist);
            return false;
        }

        float yaw = horiz > 0.06 ? (float) Math.toDegrees(Math.atan2(-dx, dz)) : actor.getYRot();
        float pitch = 0.0f;
        float forward = 0.0f;
        boolean jump = false;
        boolean sprint = false;
        boolean sneak = false;

        boolean wpClimbable = level.isLoaded(wp)
            && (level.getBlockState(wp).is(BlockTags.CLIMBABLE)
                || level.getBlockState(wp.below()).is(BlockTags.CLIMBABLE));
        boolean isDrop = prev != null && wp.getY() < prev.getY() && !wpClimbable;

        if (actor.onClimbable() || (wpClimbable && horiz < 0.5 && Math.abs(dy) > 0.35)) {
            if (dy > 0.2) {
                pitch = -25.0f;
                jump = true;
                forward = horiz > 0.12 ? (horiz > 0.45 ? 1.0f : 0.6f) : 0.0f;
            } else if (dy < -0.2) {
                pitch = 25.0f;
                jump = false;
                BlockPos actorPos = actor.blockPosition();
                boolean onScaffolding = level.isLoaded(actorPos)
                    && (level.getBlockState(actorPos).is(Blocks.SCAFFOLDING)
                        || level.getBlockState(actorPos.below()).is(Blocks.SCAFFOLDING));
                sneak = onScaffolding;
                forward = horiz > 0.15 ? 0.45f : 0.0f;
            } else {
                forward = horiz > 0.12 ? 0.8f : 0.0f;
            }
        } else if (actor.isInWater()) {
            jump = dy > -0.15;
            forward = horiz > 0.12 ? 1.0f : 0.0f;
        } else if (dy > 0.55) {
            forward = 1.0f;
            jump = actor.onGround() && (horiz < 1.15 || actor.horizontalCollision);
        } else if (isDrop || dy < -0.5) {
            pitch = 15.0f;
            double stepX = prev != null ? (wp.getX() - prev.getX()) : dx;
            double stepZ = prev != null ? (wp.getZ() - prev.getZ()) : dz;
            double stepLen = Math.hypot(stepX, stepZ);
            double ux = stepLen > 1e-4 ? stepX / stepLen : 0.0;
            double uz = stepLen > 1e-4 ? stepZ / stepLen : 0.0;
            double progressFromPrev = prev != null
                ? ((actor.getX() - (prev.getX() + 0.5)) * ux + (actor.getZ() - (prev.getZ() + 0.5)) * uz)
                : 0.0;
            double remainingAlong = dx * ux + dz * uz;
            if (!actor.onGround()) {
                // 空中越过落点中心时禁止反向急转 180°，保持面向下一路径段并在越过边缘后收油平稳落地
                if (waypointIndex + 1 < plan.path().size()) {
                    Vec3 afterTarget = waypointTarget(plan.path().get(waypointIndex + 1));
                    double ndx = afterTarget.x - actor.getX();
                    double ndz = afterTarget.z - actor.getZ();
                    if (Math.hypot(ndx, ndz) > 0.15) {
                        yaw = (float) Math.toDegrees(Math.atan2(-ndx, ndz));
                    } else if (stepLen > 1e-4) {
                        yaw = (float) Math.toDegrees(Math.atan2(-ux, uz));
                    } else {
                        yaw = actor.getYRot();
                    }
                } else if (stepLen > 1e-4) {
                    yaw = (float) Math.toDegrees(Math.atan2(-ux, uz));
                } else {
                    yaw = actor.getYRot();
                }
                forward = (prev != null && progressFromPrev < 0.80 && remainingAlong > 0.20) ? 0.45f : 0.0f;
            } else {
                forward = horiz > 0.35 ? 0.55f : 0.40f;
            }
        } else {
            if (horiz < 0.25) forward = 0.35f;
            else if (horiz < 0.5) forward = 0.72f;
            else forward = 1.0f;
            sprint = canSprintHere(horiz, dy);
            if (actor.onGround() && actor.horizontalCollision && dy > 0.05) {
                jump = true;
            }
        }

        driver.apply(forward, 0.0f, yaw, pitch, jump, sprint, sneak);
        return false;
    }

    private void driveParkourStep(BlockPos prev, BlockPos wp, int gapDist) {
        double ux = Integer.signum(wp.getX() - prev.getX());
        double uz = Integer.signum(wp.getZ() - prev.getZ());
        double prevCx = prev.getX() + 0.5;
        double prevCz = prev.getZ() + 0.5;
        double progress = (actor.getX() - prevCx) * ux + (actor.getZ() - prevCz) * uz;
        double lateralErr = Math.abs((actor.getX() - prevCx) * (-uz) + (actor.getZ() - prevCz) * ux);
        boolean ascend = wp.getY() > prev.getY();
        boolean canSprintNow = actor.getFoodData().getFoodLevel() > 6;

        double aimX = wp.getX() + 0.5;
        double aimZ = wp.getZ() + 0.5;
        if (actor.onGround() && progress < 0.1 && lateralErr > 0.25) {
            aimX = prevCx + ux * 0.55;
            aimZ = prevCz + uz * 0.55;
        }
        double adx = aimX - actor.getX();
        double adz = aimZ - actor.getZ();
        float yaw = (Math.abs(adx) + Math.abs(adz)) > 1e-4
            ? (float) Math.toDegrees(Math.atan2(-adx, adz))
            : actor.getYRot();

        double takeoff = gapDist >= 4 ? 0.50 : (gapDist == 3 ? 0.40 : (ascend ? 0.34 : 0.25));
        boolean jump = actor.onGround() && progress >= takeoff && progress <= 0.85;
        boolean sprint = canSprintNow && (gapDist >= 3 || ascend || progress >= 0.0);
        driver.apply(1.0f, 0.0f, yaw, ascend ? -10.0f : 0.0f, jump, sprint, false);
    }

    private boolean requestReplan(boolean countedAsStuck, boolean pauseImmediately) {
        if (countedAsStuck) {
            totalReplans++;
            if (++stuckReplans > MAX_STUCK_REPLANS) {
                finish("blocked", "多次重算后仍受阻，已停在当前位置。");
                return true;
            }
        }
        prefetchedNextPlan = null;
        prefetchedForStopIndex = -1;
        BlockPos start = KikoPathfinder.resolveStart(liveTerrain, actor.getX(), actor.getY(), actor.getZ());
        startAsyncSearch(start, SearchMode.INITIAL, currentStopIndex);
        if (pauseImmediately) {
            pausedForMob = true;
            driver.stop();
        } else {
            plan = null;
            driver.stop();
        }
        return false;
    }

    /**
     * 检查并推进已到达的途经站点：返回 1 表示整条路线全部抵达，0 表示继续驱动当前路段，-1 表示等待异步寻路。
     */
    private int advanceReachedStops() {
        boolean advanced = false;
        while (currentStopIndex < stops.size()) {
            KikoNavigator.Stop stop = stops.get(currentStopIndex);
            boolean isLastStop = currentStopIndex == stops.size() - 1;
            if (!hasReachedStop(stop, isLastStop, advanced ? null : plan)) break;
            visitedStops.add(visitedStopEntry(currentStopIndex, stop, actor));
            currentStopIndex++;
            stuckReplans = 0;
            segments = 0;
            advanced = true;
        }
        if (currentStopIndex >= stops.size()) {
            finish("arrived", null);
            return 1;
        }
        if (!advanced) return 0;

        if (prefetchedNextPlan != null && prefetchedForStopIndex == currentStopIndex && !prefetchedNextPlan.path().isEmpty()) {
            Vec3 firstWp = waypointTarget(prefetchedNextPlan.path().getFirst());
            double horiz = Math.hypot(firstWp.x - actor.getX(), firstWp.z - actor.getZ());
            double dy = Math.abs(firstWp.y - actor.getY());
            if (horiz <= 2.2 && dy <= 1.6) {
                var adopted = prefetchedNextPlan;
                prefetchedNextPlan = null;
                prefetchedForStopIndex = -1;
                cancelPendingSearch();
                segments = 1;
                setPlan(adopted);
                return 0;
            }
        }
        prefetchedNextPlan = null;
        prefetchedForStopIndex = -1;
        plan = null;
        BlockPos start = KikoPathfinder.resolveStart(liveTerrain, actor.getX(), actor.getY(), actor.getZ());
        if (pendingSearch != null
            && pendingSearch.mode == SearchMode.PREFETCH_NEXT_STOP
            && pendingSearch.targetStopIndex == currentStopIndex && pendingSearch.anchor.equals(start)) {
            return -1;
        }
        startAsyncSearch(start, SearchMode.INITIAL, currentStopIndex);
        return -1;
    }

    private boolean hasReachedStop(KikoNavigator.Stop stop, boolean isLastStop, KikoPathfinder.Plan stopPlan) {
        if (!isSettled(actor)) return false;
        BlockPos goal = stop.pos();
        int range = stop.range();
        double maxCheck = range + 1.5;
        if (Math.abs(actor.getX() - (goal.getX() + 0.5)) > maxCheck
            || Math.abs(actor.getY() - goal.getY()) > maxCheck
            || Math.abs(actor.getZ() - (goal.getZ() + 0.5)) > maxCheck) {
            return false;
        }
        BlockPos current = KikoPathfinder.resolveStart(liveTerrain, actor.getX(), actor.getY(), actor.getZ());
        if (!atStop(liveTerrain, current, stop, stopPlan)) return false;
        if (range > 0) return true;
        Vec3 center = waypointTarget(goal);
        double horiz = Math.hypot(center.x - actor.getX(), center.z - actor.getZ());
        double dy = Math.abs(center.y - actor.getY());
        double hLimit = isLastStop ? 0.40 : 0.48;
        double yLimit = isLastStop ? 0.55 : 0.65;
        return horiz <= hLimit && dy <= yLimit;
    }

    private boolean isDoorGateOrClimbableAt(BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        var s = level.getBlockState(pos);
        return s.is(BlockTags.CLIMBABLE) || s.getBlock() instanceof DoorBlock || s.getBlock() instanceof FenceGateBlock;
    }

    private boolean isAlignedParkourRunway(int idx) {
        if (idx <= 0 || idx + 1 >= plan.path().size()) return false;
        BlockPos before = plan.path().get(idx - 1);
        BlockPos curr = plan.path().get(idx);
        BlockPos after = plan.path().get(idx + 1);
        if (!KikoPathfinder.isParkourStep(curr, after)) return false;
        return Integer.signum(curr.getX() - before.getX()) == Integer.signum(after.getX() - curr.getX())
            && Integer.signum(curr.getZ() - before.getZ()) == Integer.signum(after.getZ() - curr.getZ())
            && curr.getY() == before.getY();
    }

    private boolean needsPrecision(int idx) {
        BlockPos wp = plan.path().get(idx);
        if (!level.isLoaded(wp)) return false;
        var state = level.getBlockState(wp);
        if (state.is(BlockTags.CLIMBABLE) || state.getBlock() instanceof DoorBlock || state.getBlock() instanceof FenceGateBlock) {
            return true;
        }
        if (idx + 1 < plan.path().size()) {
            BlockPos next = plan.path().get(idx + 1);
            if (KikoPathfinder.isParkourStep(wp, next)) {
                return !isAlignedParkourRunway(idx);
            }
            if (next.getY() != wp.getY()) return true;
            if (!level.isLoaded(next)) return false;
            var nextState = level.getBlockState(next);
            if (nextState.is(BlockTags.CLIMBABLE)
                || nextState.getBlock() instanceof DoorBlock
                || nextState.getBlock() instanceof FenceGateBlock) {
                return true;
            }
        }
        return false;
    }

    private boolean canSprintHere(double horiz, double dy) {
        if (!actor.onGround() || actor.isInWater() || actor.onClimbable()) return false;
        if (actor.getFoodData().getFoodLevel() <= 6) return false;
        if (horiz < 0.45 || Math.abs(dy) > 0.25) return false;
        if (isAlignedParkourRunway(waypointIndex)) return true;
        if (waypointIndex + 2 < plan.path().size()) {
            BlockPos a = plan.path().get(waypointIndex);
            BlockPos b = plan.path().get(waypointIndex + 1);
            BlockPos c = plan.path().get(waypointIndex + 2);
            if (a.getY() != b.getY() || b.getY() != c.getY()) return false;
            return !needsPrecision(waypointIndex) && !needsPrecision(waypointIndex + 1);
        }
        if (currentStopIndex + 1 < stops.size()
            && prefetchedNextPlan != null
            && prefetchedForStopIndex == currentStopIndex + 1
            && prefetchedNextPlan.path().size() >= 2) {
            BlockPos a = plan.path().get(waypointIndex);
            BlockPos nextFirst = prefetchedNextPlan.path().get(1);
            return a.getY() == nextFirst.getY() && !needsPrecision(waypointIndex);
        }
        return false;
    }

    private void showPath() {
        var line = new KikoPathParticles(actor.position(), false);
        if (appendPath(line, plan, waypointIndex) && prefetchedNextPlan != null && prefetchedForStopIndex == currentStopIndex + 1
            && plan.path().getLast().equals(prefetchedNextPlan.path().getFirst())) {
            appendPath(line, prefetchedNextPlan, 1);
        }
        line.send(level);
    }

    private boolean appendPath(KikoPathParticles line, KikoPathfinder.Plan route, int start) {
        var path = route.path();
        for (int i = start; i < path.size() && !line.full(); i++) {
            var pos = path.get(i);
            if (!level.isLoaded(pos)) return false;
            line.step(waypointTarget(pos), i > 0 && KikoPathfinder.isParkourStep(path.get(i - 1), pos));
        }
        return !line.full();
    }

    private Vec3 waypointTarget(BlockPos wp) {
        return KikoNavigationSupport.waypointTarget(level, wp);
    }

    void finish(String status, String reason) {
        cancelPendingSearch();
        driver.stop();
        if ("arrived".equals(status)) {
            KikoNavigator.Stop finalStop = stops.getLast();
            faceGoalIfApplicable(actor, finalStop.pos(), finalStop.range());
        }
        KikoNavigationSupport.closePassedDoors(level, actor, toggledDoors, plan, waypointIndex,
            prefetchedNextPlan, prefetchedForStopIndex == currentStopIndex + 1, true);
        result.complete(buildRouteOutcome(status, actor, stops, currentStopIndex, visitedStops,
            totalTicks, waypointsReached, totalReplans, mobEvades, reason));
    }
}
