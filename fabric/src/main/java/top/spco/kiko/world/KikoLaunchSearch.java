package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static top.spco.kiko.world.KikoNavigator.Cell.*;

/** 在已加载的相邻可通行格中逐层找起飞点。实际行走仍由完整的寻路器验证和执行。 */
final class KikoLaunchSearch {
    private static final int RADIUS = 32;
    private static final int MAX_NODES = 3072;
    private static final int[] STEPS = {0, 1, -1, -2, -3};
    private final KikoPathfinder.WorldView view;
    private final KikoFlightPlanner planner;
    private final BlockPos origin;
    private final BlockPos goal;
    private final boolean powered;
    private final KikoCaveFlight cave;
    private final Attempts attempts;
    private final Set<BlockPos> testedAreas = new HashSet<>();
    private final Direction forward;
    private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
    private final Set<BlockPos> seen = new HashSet<>();

    /** 同一片起飞区的尝试记录。短跳落回原地时，即使重新创建搜索也不能忘掉失败点。 */
    static final class Attempts {
        private final List<Vec3> failed = new ArrayList<>();
        private Vec3 departure;
        private int started = -1, walks;

        void searching(int tick) {
            if (started < 0) started = tick;
        }

        boolean timedOut(int tick) { return started >= 0 && tick - started > 600; }
        boolean exhausted() { return walks >= 8; }
        void walking() { walks++; }
        void launched(Vec3 pos) { departure = pos; }

        boolean allows(Vec3 pos) {
            for (var site : failed) if (site.distanceToSqr(pos) <= 9) return false;
            return true;
        }

        boolean landed(Vec3 pos) {
            if (departure == null) return false;
            var from = departure;
            departure = null;
            if (pos.distanceToSqr(from) > 9) return false;
            failed.add(from);
            return true;
        }

        void flying(Vec3 pos) {
            // 在井内上升十几格后仍可能落回同一个起点，飞出这片区域再清空记录。
            if (departure == null || pos.subtract(departure).horizontalDistanceSqr() < 12 * 12) return;
            departure = null;
            failed.clear();
            started = -1;
            walks = 0;
        }
    }

    KikoLaunchSearch(KikoPathfinder.WorldView view, KikoFlightPlanner planner, Vec3 from, BlockPos goal, boolean powered) {
        this(view, planner, from, goal, powered, false, new Attempts());
    }

    KikoLaunchSearch(KikoPathfinder.WorldView view, KikoFlightPlanner planner, Vec3 from, BlockPos goal,
                     boolean powered, boolean enclosed, Attempts attempts) {
        this.view = view;
        this.planner = planner;
        this.origin = KikoPathfinder.resolveStart(view, from.x, from.y, from.z);
        this.goal = goal;
        this.powered = powered;
        this.attempts = attempts;
        cave = enclosed ? new KikoCaveFlight(view, planner.probes, null) : null;
        int dx = goal.getX() - origin.getX(), dz = goal.getZ() - origin.getZ();
        forward = Math.abs(dx) >= Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST)
            : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
        queue.add(origin);
        seen.add(origin);
    }

    boolean exhausted() {
        return queue.isEmpty();
    }

    BlockPos next() {
        // 每刻限制扩展格数和昂贵的航线探测次数，避免一次搜索占满服务器刻。
        if (planner.probes != null) planner.probes.clear();
        int probes = 0;
        for (int count = 0; count < 32 && probes < 3 && !queue.isEmpty(); count++) {
            var pos = queue.removeFirst();
            if (planner.probes != null && count % 2 == 0) planner.probes.visit(Vec3.atBottomCenterOf(pos), false);
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            var feet = view.cell(x, y, z);
            if (feet == WATER || feet == CLIMBABLE) add(pos, pos.above());
            var direction = forward;
            for (int i = 0; i < 4; i++, direction = direction.getClockWise()) {
                var neighbor = pos.relative(direction);
                for (int dy : STEPS) {
                    if (add(pos, neighbor.above(dy))) break;
                }
            }
            if (pos.equals(origin)) continue;
            boolean water = feet == WATER;
            if (water ? !powered : feet != PASSABLE || view.cell(x, y - 1, z) != SOLID) continue;
            var from = Vec3.atBottomCenterOf(water ? pos.above() : pos);
            if (!attempts.allows(from)) continue;
            // 给步行停靠的半格偏差留余量，避免在屋檐最下沿反复试跳。
            if (!planner.canLaunch(from) || cave == null && !water && view.cell(x, y + 4, z) != PASSABLE) continue;
            double distance = Math.hypot(goal.getX() + .5 - from.x, goal.getZ() + .5 - from.z);
            if (!powered && (from.y - goal.getY() < 4 + distance / 7 || !planner.hasLedgeAhead(from, goal))) continue;
            var target = powered && from.y > goal.getY() ? goal.atY((int) from.y) : goal;
            if (cave != null) {
                // 同一小片地面不必逐格重复三维搜索，每刻最多探测一个区域。
                if (!testedAreas.add(new BlockPos(x >> 2, y >> 2, z >> 2))) continue;
                cave.reset();
                if (cave.route(from, Vec3.ZERO, goal, true, powered, 0) != null) return pos;
                return null;
            }
            probes++;
            var leg = planner.plan(from, Vec3.ZERO, target, null, powered);
            if (planner.clearTakeoff(from, target, leg, water)) return pos;
        }
        return null;
    }

    private boolean add(BlockPos from, BlockPos next) {
        if (seen.size() >= MAX_NODES || next.distSqr(origin) > RADIUS * RADIUS) return false;
        if (seen.contains(next)) return true;
        int x = next.getX(), y = next.getY(), z = next.getZ();
        if (!KikoPathfinder.isValidNode(view, x, y, z)
            || !view.canTraverseDoor(from.getX(), from.getY(), from.getZ(), x, y, z)) return false;
        if (y > from.getY() && !KikoPathfinder.isEnterable(view.cell(from.getX(), from.getY() + 2, from.getZ()))) return false;
        for (int h = y + 2; h <= from.getY() + 1; h++) if (!KikoPathfinder.isEnterable(view.cell(x, h, z))) return false;
        seen.add(next);
        queue.addLast(next);
        return true;
    }
}
