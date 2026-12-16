package top.spco.kiko.world;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;

import static top.spco.kiko.world.KikoNavigator.Cell.PASSABLE;
import static top.spco.kiko.world.KikoNavigator.Cell.UNLOADED;

/** 洞内航线。局部三维 A* 只探测已加载的地形，按实测位置逐段缩短路径。 */
final class KikoCaveFlight {
    private static final int STEP = 4;
    private static final int HORIZON = 112;
    private static final int MAX_NODES = 480;
    private static final int[] HEIGHTS = {0, -2, 2, -1, 1};
    private static final int[] TURNS = {0, 18, -18, 40, -40, 72, -72, 110, -110, 160, -160};
    private static final int[] PITCHES = {0, 14, -14, 32, -32};
    private static final int[][] DIRECTIONS = {{1,0},{0,1},{-1,0},{0,-1},{1,1},{-1,1},{-1,-1},{1,-1}};
    private final KikoPathfinder.WorldView view;
    private final KikoPathParticles.Search probes;
    private final KikoFlightTrail trail;
    private final Long2ByteOpenHashMap passable = new Long2ByteOpenHashMap();
    private final List<Vec3> path = new ArrayList<>();
    private Vec3 ascent;
    private Vec3 descentTop;
    private BlockPos destination;
    private int builtAt = -100;
    private boolean complete, plannedNearby;
    private int plans;

    KikoCaveFlight(KikoPathfinder.WorldView view) {
        this(view, null, null);
    }

    KikoCaveFlight(KikoPathfinder.WorldView view, KikoPathParticles.Search probes, KikoFlightTrail trail) {
        this.view = view;
        this.probes = probes;
        this.trail = trail;
    }

    int plans() { return plans; }
    boolean ascending() { return ascent != null; }

    void reset() {
        path.clear();
        ascent = null;
        descentTop = null;
        builtAt = -100;
    }

    /** 从竖井内原地起跳。只接受能从上方出口接上后续航线的高度。 */
    KikoFlightPlanner.Leg verticalLaunch(Vec3 from, BlockPos goal, int tick) {
        var start = from.add(0, 2, 0);
        var end = Vec3.atBottomCenterOf(goal);
        double range = horizontal(start, end);
        if (range < 8 || !bodyClear(from.add(0, 1, 0), start.add(0, 5, 0))) return null;
        // 前方开阔时保留普通起飞。只有低处被挡才搜索上方的侧向出口。
        double lead = Math.min(12, range) / range;
        var ahead = start.add((end.x - start.x) * lead, 0, (end.z - start.z) * lead);
        if (clear(start, ahead, false) || clear(start, ahead.add(0, 3, 0), false)) return null;
        reset();
        destination = goal;
        plans++;
        if (probes != null) probes.clear();
        search(start, Vec3.ZERO, goal, true, STEP, true);
        passable.clear();
        plannedNearby = range <= HORIZON;
        if (ascent == null || (!complete && range <= 32)) {
            reset();
            return null;
        }
        builtAt = tick;
        return ascentLeg();
    }

    private KikoFlightPlanner.Leg ascentLeg() {
        var exit = path.getFirst();
        return new KikoFlightPlanner.Leg(exit.x, exit.z, 1, ascent.y, false, true);
    }

    /** 竖井转弯点和剩余的三维航点都来自当前计划，不能直接从井底连向出口。 */
    void plot(KikoPathParticles line, KikoFlightPlanner.Leg leg, BlockPos landing) {
        if (ascent != null) line.to(ascent);
        var aim = new Vec3(leg.x(), leg.climbTo(), leg.z());
        if (leg.direct()) {
            // 下降通道可能偏离落点，先在当前位置的高度飞到通道上方。
            if (descentTop != null) line.to(descentTop);
            line.to(aim);
            if (descentTop != null) line.to(Vec3.atBottomCenterOf(landing.above(2)));
            line.to(Vec3.atBottomCenterOf(landing));
            return;
        }
        line.to(aim);
        int index = path.indexOf(aim);
        if (index < 0) return;
        for (int i = index + 1; i < path.size() && !line.full(); i++) line.to(path.get(i));
        if (complete) line.to(Vec3.atBottomCenterOf(landing));
    }

    /** 贴顶时从下方最近的自由高度规划，实体靠俯视自行脱离顶部。 */
    KikoFlightPlanner.Leg route(Vec3 from, Vec3 velocity, BlockPos goal, boolean launching, boolean powered, int tick) {
        descentTop = null;
        if (!goal.equals(destination)) reset();
        destination = goal;
        if (launching && powered) {
            var climb = verticalLaunch(from, goal, tick);
            if (climb != null) return climb;
        }
        if (ascending()) {
            // 推力转向后仍会继续上升。提前拉平，等飞出井口再缩短路径。
            if (!launching && powered && from.y <= ascent.y + 1 && horizontal(from, ascent) < 1.5
                && bodyClear(from, ascent.add(0, 1, 0)) && bodyClear(ascent, path.getFirst())) {
                var leg = ascentLeg();
                if (ascent.y - from.y <= Math.max(.4, velocity.y * 1.3)) ascent = null;
                return leg;
            }
            reset();
        }
        if (!launching && from.y > goal.getY() + 3 && from.y < goal.getY() + 24
            && horizontal(from, Vec3.atBottomCenterOf(goal)) < 10) {
            var descent = descentColumn(from, goal);
            if (descent != null) return descent;
        }
        var anchor = anchor(from, launching);
        if (anchor == null) return null;
        double goalRange = horizontal(anchor, Vec3.atBottomCenterOf(goal));
        if (!path.isEmpty()) {
            // 靠近拐角不代表已经过弯。越过岩角之前保留折点，避免重算时又选回死胡同。
            while (path.size() > 1 && horizontal(from, path.getFirst()) < 3.3
                && clear(anchor, path.get(1), false)) path.removeFirst();
            // 第一次进入目标可探测范围就改算完整路线，避免沿上一段的临时航线飞进错误洞层。
            if (!complete && (!plannedNearby && goalRange <= HORIZON || from.distanceTo(path.getLast()) < 18)
                || tick - builtAt > 42) path.clear();
        }
        if (path.isEmpty() && tick - builtAt < 5) return null;
        if (path.isEmpty() || !stillClear(anchor)) {
            path.clear();
            builtAt = tick;
            plans++;
            if (probes != null) probes.clear();
            // 间距过大会跨过岩壁上的缺口。接近目标时，优先找能到达目标洞层的完整路线，
            // 避免选中水平距离更近、却被岩层隔开的下方通道。各轮共用同一份方块缓存。
            plannedNearby = goalRange <= HORIZON;
            search(anchor, velocity, goal, powered, STEP, false);
            if (path.isEmpty() || !complete && plannedNearby) {
                search(anchor, velocity, goal, powered, STEP - 1, false);
            }
            if (!complete && plannedNearby && (path.isEmpty() || goalRange < 32)) {
                search(anchor, velocity, goal, powered, 2, false);
            }
            // 折返后若目标在探测范围内，避免把同一死路中离墙更近的节点当作新出口。
            boolean retryNearby = plannedNearby && trail != null && trail.recovering()
                && view.cell(goal.getX(), goal.getY(), goal.getZ()) != UNLOADED;
            if (!complete && (launching && goalRange <= 32 || retryNearby)) path.clear();
            passable.clear();
        }
        if (path.isEmpty()) return null;
        // 选最远可见节点作为视线目标。每次都读实时方块，不能沿缓存抄近路穿过拐角。
        int next = -1;
        for (int i = 0; i < path.size(); i++) {
            var point = path.get(i);
            double range = horizontal(from, point);
            if (range > 21 && i > 0) break;
            if (i > 0 && Math.abs(from.y - point.y) > range * .58 + 1.2) continue;
            if (clear(anchor, point, false)) next = i;
        }
        if (next < 0) return null;
        // 起跳前只选朝向，不能丢掉尚未经过的近端节点。起跳顶点通常比规划高度低。
        Vec3 point = path.get(next);
        boolean finalLeg = complete && next == path.size() - 1;
        if (launching) {
            double length = horizontal(from, point);
            if (length > 1) {
                double lead = Math.min(1.25, length) / length;
                var apex = from.add((point.x - from.x) * lead, 1.25, (point.z - from.z) * lead);
                if (!bodyClear(from.add(0, 1, 0), apex) || !bodyClear(apex, path.getFirst())) return null;
            }
        } else if (next > 0) path.subList(0, next).clear();
        return new KikoFlightPlanner.Leg(point.x, point.z, finalLeg ? 0 : 1, point.y, false, true);
    }

    /** 远段只作规划，接近时重新读方块，提前发现临时封路。 */
    private boolean stillClear(Vec3 anchor) {
        double length = 0;
        for (var point : path) {
            if (!clear(anchor, point, false)) return false;
            length += anchor.distanceTo(point);
            if (length >= 32) break;
            anchor = point;
        }
        return true;
    }

    private Vec3 anchor(Vec3 from, boolean launching) {
        int y = (int) Math.round(from.y) + (launching ? 2 : 0);
        for (int dy : HEIGHTS) {
            if (launching && (dy < -1 || dy > 0)) continue;
            var pos = new Vec3(from.x, y + dy, from.z);
            if (fits(pos.x, pos.y, pos.z, false)) return pos;
        }
        // 擦墙后身体仍可滑翔，但现有位置未必有正常巡航要求的侧向余量。
        if (!launching && view.cell(Mth.floor(from.x), Mth.floor(from.y), Mth.floor(from.z)) == PASSABLE) return from;
        return null;
    }

    private record Node(BlockPos pos, Node parent, double cost, double estimate, boolean throughDeadEnd) {}

    private void search(Vec3 start, Vec3 velocity, BlockPos goal, boolean powered, int spacing, boolean vertical) {
        var origin = BlockPos.containing(start);
        var end = Vec3.atBottomCenterOf(goal.above(2));
        var open = new PriorityQueue<>(Comparator.comparingDouble(Node::estimate));
        var visited = new HashMap<BlockPos, Node>();
        var first = new Node(origin, null, 0, 0, false);
        if (vertical) {
            // 把同一根竖井不同高度的出口一起加入搜索。不能把竖直高度本身当成航线进展。
            for (int rise = 3; rise <= 24; rise++) {
                var turn = new Vec3(start.x, origin.getY() + rise, start.z);
                if (!bodyFits(turn.x, turn.y + 2, turn.z)) break;
                if (!fits(turn.x, turn.y, turn.z, true)) continue;
                var corner = new Node(origin.above(rise), null, rise, 0, false);
                if (probes != null) probes.visit(turn, false);
                for (var dir : DIRECTIONS) {
                    var exit = corner.pos.offset(8 * dir[0], 0, 8 * dir[1]);
                    var point = Vec3.atBottomCenterOf(exit);
                    if (!clear(turn, point, true)) continue;
                    double cost = rise + horizontal(turn, point);
                    var node = new Node(exit, corner, cost, cost + 1.45 * point.distanceTo(end), false);
                    visited.put(exit, node);
                    open.add(node);
                }
            }
        } else {
            open.add(first);
            visited.put(origin, first);
        }
        complete = false;
        Node best = first;
        double initialGap = start.distanceTo(end), bestGap = initialGap;
        boolean distant = horizontal(start, end) > HORIZON + 8;
        int expanded = 0;
        while (!open.isEmpty() && expanded < MAX_NODES) {
            Node current = open.poll();
            if (visited.get(current.pos) != current) continue;
            expanded++;
            Vec3 p = current == first ? start : Vec3.atBottomCenterOf(current.pos);
            if (probes != null) probes.visit(p, false);
            double gap = p.distanceTo(end);
            // 只比较真正能离开当前区域的候选。近处的死胡同不应挤掉侧面能继续飞的路线。
            double range = horizontal(start, p);
            double rank = gap - (distant ? .28 * range : 0);
            boolean progress = gap + 23 <= initialGap || range >= 32
                || (velocity.horizontalDistance() > .3 && range >= 18 && gap + 8 < initialGap);
            if (!current.throughDeadEnd && gap < initialGap && rank < bestGap && progress) {
                bestGap = rank;
                best = current;
            }
            if (gap <= 14 && end.y - p.y <= Math.max(2, horizontal(p, end) * .55) && clear(p, end, true)) {
                complete = true;
                best = current;
                break;
            }
            if (range >= HORIZON && distant) {
                if (!current.throughDeadEnd && gap + 12 < initialGap) {
                    best = current;
                    break;
                }
                continue;
            }
            if (range >= KikoFlightPlanner.LOOKAHEAD - 5) continue;
            int step = gap < 13 ? 2 : spacing;
            boolean markedBlock = false;
            for (var dir : DIRECTIONS) {
                int dx = dir[0] * step, dz = dir[1] * step;
                double length = Math.hypot(dx, dz);
                double turn = 0;
                if (current.parent != null) {
                    int px = current.pos.getX() - current.parent.pos.getX();
                    int pz = current.pos.getZ() - current.parent.pos.getZ();
                    turn = 2.5 * (1 - (px * dx + pz * dz) / (length * Math.hypot(px, pz)));
                } else if (velocity.horizontalDistance() > .3) {
                    turn = 5 * (1 - (velocity.x * dx + velocity.z * dz) / (length * velocity.horizontalDistance()));
                }
                for (int dy : HEIGHTS) {
                    var pos = current.pos.offset(dx, dy, dz);
                    if (Math.abs(pos.getY() - origin.getY()) > 24 || (!powered && pos.getY() > origin.getY() + 1)) continue;
                    double cost = current.cost + length + Math.abs(dy) * .95 + turn;
                    // 上次折返的死路不能再作临时终点。若出口已经打开，仍可验证出完整航线。
                    boolean throughDeadEnd = current.throughDeadEnd
                        || trail != null && trail.reenters(start, pos.getX() + .5, pos.getY(), pos.getZ() + .5);
                    if (throughDeadEnd && !current.throughDeadEnd) cost += 32;
                    Node old = visited.get(pos);
                    if (old != null && old.cost <= cost) continue;
                    var center = Vec3.atBottomCenterOf(pos);
                    if (!clear(p, center, true)) {
                        if (probes != null && !markedBlock && dy == 0) {
                            probes.visit(p.lerp(center, 1 / length), true);
                            markedBlock = true;
                        }
                        continue;
                    }
                    // 远处目标被整面岩壁遮住时，优先把搜索延伸到两侧的出口。
                    double score = cost + 1.45 * center.distanceTo(end) - (distant ? .7 * horizontal(start, center) : 0);
                    var node = new Node(pos, current, cost, score, throughDeadEnd);
                    visited.put(pos, node);
                    open.add(node);
                }
            }
        }
        // 细网格只在确实找到完整路线时替换已有的局部路线。
        if (!complete && (best == first || !path.isEmpty())) return;
        path.clear();
        var n = best;
        while (n.parent != null) {
            path.add(Vec3.atBottomCenterOf(n.pos));
            n = n.parent;
        }
        if (vertical) ascent = new Vec3(start.x, n.pos.getY(), start.z);
        Collections.reverse(path);
        if (complete) path.add(end);
    }

    private static double horizontal(Vec3 a, Vec3 b) {
        return Math.hypot(a.x - b.x, a.z - b.z);
    }

    boolean canReachLanding(Vec3 from, BlockPos ground) {
        return clear(from, Vec3.atBottomCenterOf(ground.above(2)), false);
    }

    boolean canReturn(Vec3 from, Vec3 point, boolean powered) {
        double distance = horizontal(from, point);
        return point.y - from.y <= (powered ? 1 + distance * .55 : 1)
            && bodyClear(from, point);
    }

    /** 在目标正上方或两侧找连续的下降空间，防止飞过入口后在较高一层来回点火。 */
    private KikoFlightPlanner.Leg descentColumn(Vec3 from, BlockPos goal) {
        for (int radius = 0; radius <= 3; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    var bottom = Vec3.atBottomCenterOf(goal.offset(dx, 2, dz));
                    var top = new Vec3(bottom.x, from.y, bottom.z);
                    if (bodyClear(from, top) && bodyClear(top, bottom)
                        && bodyClear(bottom, Vec3.atBottomCenterOf(goal.above(2)))) {
                        descentTop = top;
                        return new KikoFlightPlanner.Leg(top.x, top.z, 0, bottom.y, false, true);
                    }
                }
            }
        }
        return null;
    }

    private boolean bodyClear(Vec3 a, Vec3 b) {
        var d = b.subtract(a);
        int steps = Math.max(1, Mth.ceil(d.length() * 2));
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            if (!bodyFits(a.x + t * d.x, a.y + t * d.y, a.z + t * d.z)) return false;
        }
        return true;
    }

    private boolean bodyFits(double x, double y, double z) {
        for (int bx = Mth.floor(x - .4); bx <= Mth.floor(x + .4); bx++) {
            for (int bz = Mth.floor(z - .4); bz <= Mth.floor(z + .4); bz++) {
                for (int by = Mth.floor(y - .1); by <= Mth.floor(y + .72); by++) {
                    if (view.cell(bx, by, bz) != PASSABLE) return false;
                }
            }
        }
        return true;
    }

    private boolean clear(Vec3 from, Vec3 to, boolean cache) {
        var d = to.subtract(from);
        int count = Math.max(1, Mth.ceil(Math.max(Math.abs(d.y), Math.max(Math.abs(d.x), Math.abs(d.z)))));
        for (int i = count; i >= 1; i--) {
            double t = (double) i / count;
            if (!fits(from.x + t * d.x, from.y + t * d.y, from.z + t * d.z, cache)) return false;
        }
        return true;
    }

    private boolean fits(double x, double y, double z, boolean cache) {
        for (int bx = Mth.floor(x - .83); bx <= Mth.floor(x + .83); bx++) {
            for (int bz = Mth.floor(z - .83); bz <= Mth.floor(z + .83); bz++) {
                for (int by = Mth.floor(y - .64); by <= Mth.floor(y + 1.32); by++) {
                    if (!cache) {
                        if (view.cell(bx, by, bz) != PASSABLE) return false;
                    } else {
                        long key = BlockPos.asLong(bx, by, bz);
                        byte value = passable.get(key);
                        if (value == 0) {
                            value = (byte) (view.cell(bx, by, bz) == PASSABLE ? 1 : -1);
                            passable.put(key, value);
                        }
                        if (value < 0) return false;
                    }
                }
            }
        }
        return true;
    }

    /** 沿当前惯性检查头顶，用于在进入低顶前压低视角，未知区块不视为空气。 */
    int ceiling(Vec3 from, Vec3 velocity, int ahead, int height) {
        int y = Mth.floor(from.y + .45), min = y + height;
        for (int i = 0; i <= ahead; i++) {
            int x = Mth.floor(from.x + i * velocity.x), z = Mth.floor(from.z + i * velocity.z);
            for (int h = y; h < min; h++) {
                if (view.cell(x, h, z) != PASSABLE) {
                    min = h;
                    break;
                }
            }
        }
        return min;
    }

    boolean covered(Vec3 from) {
        int x = Mth.floor(from.x), z = Mth.floor(from.z), y = Mth.floor(from.y);
        for (int i = 1; i <= 12; i++) {
            var c = view.cell(x, y + i, z);
            if (c != PASSABLE) return c != UNLOADED;
        }
        return false;
    }

    boolean longCeiling(Vec3 from) {
        // 短屋檐优先走出去。两侧仍有顶板的长通道可在原地起飞。
        return covered(from) && (covered(from.add(16, 0, 0)) && covered(from.add(-16, 0, 0))
            || covered(from.add(0, 0, 16)) && covered(from.add(0, 0, -16)));
    }

    record Aim(float yaw, float pitch, boolean clear) {}

    /** 按当前惯性和烟花推力预演短期轨迹，优先保持原航向，只在预计碰撞时试其他视角。 */
    Aim avoid(Vec3 from, Vec3 motion, float yaw, float pitch, boolean thrust) {
        return avoid(from, motion, yaw, pitch, thrust, thrust ? 5 : 8);
    }

    Aim avoid(Vec3 from, Vec3 motion, float yaw, float pitch, boolean thrust, int duration) {
        Aim best = new Aim(yaw, pitch, false);
        double bestScore = -Double.MAX_VALUE;
        for (int turn : TURNS) {
            for (int offset : PITCHES) {
                float angle = Math.clamp(pitch + offset, -45f, 55f);
                double cost = Math.abs(turn) * .55 + Math.abs(offset) * .7;
                // 有推力时能迅速修正朝向。前方还有数刻余量时不为多一刻净空原地掉头。
                if (thrust && Math.abs(turn) > 90) cost += 160;
                if (duration * 100 - cost <= bestScore) continue;
                int clear = safeTicks(from, motion, yaw + turn, angle, thrust, duration);
                if (clear == duration && cost == 0) return new Aim(yaw, pitch, true);
                double score = clear * 100 - cost;
                if (score > bestScore) {
                    bestScore = score;
                    best = new Aim(yaw + turn, angle, clear == duration && Math.abs(turn) <= 72);
                }
            }
        }
        return best;
    }

    private int safeTicks(Vec3 from, Vec3 motion, float yaw, float pitch, boolean thrust, int duration) {
        double x = from.x, y = from.y, z = from.z;
        double vx = motion.x, vy = motion.y, vz = motion.z;
        double ux = -Math.sin(Math.toRadians(yaw)), uz = Math.cos(Math.toRadians(yaw));
        double rise = -Math.sin(Math.toRadians(pitch)), forward = Math.cos(Math.toRadians(pitch));
        for (int i = 0; i < duration; i++) {
            // 在服务器刻末读取的速度已经包含本刻烟花的推力。下一次助推发生在移动之后。
            if (thrust && i > 0) {
                vx = .5 * vx + .85 * ux * forward;
                vz = .5 * vz + .85 * uz * forward;
                vy = .5 * vy + .85 * rise;
            }
            double speed = Math.sqrt(vx * vx + vz * vz);
            vy -= .08 * (1 - .75 * forward * forward);
            double dive = Math.max(0, -vy) * .1 * forward * forward;
            double lift = speed * Math.max(0, rise) * .04;
            vy = (vy + dive + 3.2 * lift) * .98;
            vx = (.9 * (vx + ux * (dive - lift)) + .1 * speed * ux) * .99;
            vz = (.9 * (vz + uz * (dive - lift)) + .1 * speed * uz) * .99;
            // 原版先结算高度，再沿较快的水平轴移动。只采样斜线会漏掉转角的方块。
            if (!bodyFits(x, y + vy, z)) return i;
            if (Math.abs(vx) < Math.abs(vz) ? !bodyFits(x, y + vy, z + vz) : !bodyFits(x + vx, y + vy, z)) return i;
            for (int s = 1; s <= 3; s++) {
                double px = x + vx * s / 3, py = y + vy * s / 3, pz = z + vz * s / 3;
                if (!bodyFits(px, py, pz)) return i;
            }
            x += vx;
            y += vy;
            z += vz;
        }
        return duration;
    }
}
