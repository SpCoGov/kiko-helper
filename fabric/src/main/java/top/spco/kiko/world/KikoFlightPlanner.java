package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import static top.spco.kiko.world.KikoNavigator.Cell.*;

/** 滚动规划下一段航线。只探测附近已加载的方块，计算量与最终目的地距离无关。 */
final class KikoFlightPlanner {
    static final int LOOKAHEAD = 128;
    static final int APPROACH_DISTANCE = 64;
    private static final double RIDGE_CLEARANCE = 4.5;
    private static final double MAX_GRADE = 1.45;
    private static final int[] TURNS = {15, -15, 30, -30, 50, -50, 75, -75, 105, -105, 140, -140, 180};
    private static final int[] HEIGHT_OFFSETS = {0, 1, -1, 2, -2};
    private final KikoPathfinder.WorldView view;
    final KikoPathParticles.Search probes;
    private final KikoFlightTrail trail;

    KikoFlightPlanner(KikoPathfinder.WorldView view) {
        this(view, null, null);
    }

    KikoFlightPlanner(KikoPathfinder.WorldView view, KikoPathParticles.Search probes, KikoFlightTrail trail) {
        this.view = view;
        this.probes = probes;
        this.trail = trail;
    }

    /** 跨越山脊的纵向剖面。用到终点的剩余距离标记越过山脊的位置，重算时不会反复向前挪。 */
    record Ridge(double top, double grade, double exitRange) {
        double height(double start, int goal, double distance, int ahead) {
            double cruise = goal + Math.clamp((distance - ahead - 4) * .1, 0, 10);
            double crossed = Math.max(0, ahead - (distance - exitRange));
            double over = Math.max(start, top);
            double descent = Math.max(Math.min(cruise, over), over - crossed * .45);
            return Math.min(start + grade * ahead, descent);
        }

        double cost(double startY) {
            // 斜线比平飞多出的路程，加上陡升时的推力和转向余量。
            double rise = Math.max(0, top - startY);
            double extra = rise * grade / (1 + Math.hypot(1, grade));
            return 3 + extra * .7 + rise * .05 + Math.max(0, grade - .75) * 18;
        }
    }

    record Leg(double x, double z, int turn, double waypointY, boolean waiting, boolean confined, int checkedDistance, Ridge ridge) {
        Leg(double x, double z, int turn, double climbTo, boolean waiting, boolean confined) {
            this(x, z, turn, climbTo, waiting, confined, 0, null);
        }

        Leg(double x, double z, int turn, double climbTo, boolean waiting) {
            this(x, z, turn, climbTo, waiting, false);
        }

        Leg(double x, double z, int turn, double climbTo, int checkedDistance) {
            this(x, z, turn, climbTo, false, false, checkedDistance, null);
        }

        Leg(double x, double z, Ridge ridge, int checkedDistance) {
            this(x, z, 0, Double.NaN, false, false, checkedDistance, ridge);
        }

        boolean climbing() { return ridge != null; }
        double climbTo() { return climbing() ? ridge.top : waypointY; }
        boolean direct() { return turn == 0 && !climbing() && !waiting; }

        /** 复用地形探测时的高度曲线，只画本段已经检查过的距离。 */
        void plotOpen(KikoPathParticles line, Vec3 from, BlockPos target) {
            if (waiting || confined) return;
            double dx = x - from.x, dz = z - from.z;
            double length = Math.hypot(dx, dz);
            double distance = Math.hypot(target.getX() + .5 - from.x, target.getZ() + .5 - from.z);
            double route = turn == 0 ? distance : Math.max(distance, length + 25);
            int limit = Math.min(checkedDistance, Mth.floor(length));
            for (int i = 0; i < limit && !line.full();) {
                i = Math.min(limit, i + (i < 12 ? 1 : i < 36 ? 2 : 4));
                double y = traceHeight(from.y, target.getY(), route, i, ridge);
                line.to(new Vec3(from.x + dx * i / length, y, from.z + dz * i / length));
            }
            if (direct() && length <= checkedDistance) line.to(Vec3.atBottomCenterOf(target));
        }
    }

    boolean safeLanding(BlockPos pos) {
        int y = pos.getY();
        for (int x = pos.getX() - 1; x <= pos.getX() + 1; x++) {
            for (int z = pos.getZ() - 1; z <= pos.getZ() + 1; z++) {
                if (view.cell(x, y - 1, z) != SOLID || Math.abs(view.floorHeight(x, y - 1, z) - 1) > .01) return false;
                for (int dy = 0; dy < 4; dy++) if (view.cell(x, y + dy, z) != PASSABLE) return false;
            }
        }
        return true;
    }

    /** 优先选择同高度的近邻，遇到树冠、岩浆或悬空的目标不硬降。 */
    BlockPos landingNear(BlockPos goal) {
        BlockPos best = null;
        int cost = Integer.MAX_VALUE;
        for (int radius = 0; radius <= 12 && radius * radius < cost; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    for (int dy : HEIGHT_OFFSETS) {
                        int score = dx * dx + dz * dz + 4 * dy * dy;
                        if (score >= cost) continue;
                        var candidate = goal.offset(dx, dy, dz);
                        if (view.cell(candidate.getX(), candidate.getY() - 1, candidate.getZ()) == SOLID
                            && view.cell(candidate.getX(), candidate.getY(), candidate.getZ()) == PASSABLE
                            && safeLanding(candidate)) {
                            best = candidate;
                            cost = score;
                        }
                    }
                }
            }
        }
        return best;
    }

    /** 落点被挡时，最近的平地可能正对障碍物。先试两侧能留出减速距离的同高落点。 */
    BlockPos landingOnApproach(Vec3 from, BlockPos goal) {
        var closest = landingNear(goal);
        if (closest == null || closest.equals(goal) || hasRunway(from, closest)) return closest;
        double dx = goal.getX() + .5 - from.x, dz = goal.getZ() + .5 - from.z;
        double length = Math.hypot(dx, dz);
        if (length < 1) return closest;
        for (int side : new int[]{3, -3, 4, -4}) {
            var alternative = closest.offset((int) Math.round(-dz * side / length), 0, (int) Math.round(dx * side / length));
            if (alternative.distSqr(goal) <= 25 && safeLanding(alternative)
                && hasRunway(from, alternative) && clearApproach(from, alternative)) {
                return alternative;
            }
        }
        return closest;
    }

    boolean known(BlockPos goal) {
        return view.cell(goal.getX(), goal.getY(), goal.getZ()) != UNLOADED;
    }

    /** 急降时按实际速度前推，直达航线的缓降坡度可能低估越过山脊前的下降量。 */
    boolean descendingIntoTerrain(Vec3 from, Vec3 velocity, int landingY) {
        if (velocity.y >= -.32) return false;
        for (int i = 0; i <= 8; i++) {
            int low = Mth.floor(from.y + i * velocity.y - 1.5);
            if (low < landingY) break;
            double x = from.x + i * velocity.x, z = from.z + i * velocity.z;
            for (int px = Mth.floor(x - .85); px <= Mth.floor(x + .85); px++) {
                for (int pz = Mth.floor(z - .85); pz <= Mth.floor(z + .85); pz++) {
                    for (int py = low; py <= low + 2; py++) {
                        if (view.cell(px, py, pz) != PASSABLE) return true;
                    }
                }
            }
        }
        return false;
    }

    /** 高地上离崖边还有几步时，不能把整个平台的高度差当作起跳后立即可用的空间。 */
    boolean hasLedgeAhead(Vec3 from, BlockPos goal) {
        double dx = goal.getX() + .5 - from.x, dz = goal.getZ() + .5 - from.z;
        double distance = Math.hypot(dx, dz);
        if (distance < 1) return false;
        for (int i = 2; i <= Math.min(6, distance); i++) {
            if (view.cell(Mth.floor(from.x + dx * i / distance), Mth.floor(from.y) - 1,
                Mth.floor(from.z + dz * i / distance)) != PASSABLE) return false;
        }
        return true;
    }

    boolean clearApproach(Vec3 from, BlockPos target) {
        double dx = target.getX() + .5 - from.x, dz = target.getZ() + .5 - from.z;
        double distance = Math.hypot(dx, dz);
        int length = Mth.ceil(distance);
        return distance < 1 || (length <= LOOKAHEAD
            && trace(from, dx / distance, dz / distance, distance, target.getY(), length, null, false) > length);
    }

    /** 平地可提前触地滑行。窄平台和尽头有墙的落点须先在空中减速。 */
    boolean hasRunway(Vec3 from, BlockPos landing) {
        double dx = landing.getX() + .5 - from.x, dz = landing.getZ() + .5 - from.z;
        double length = Math.hypot(dx, dz);
        if (length < 1) return false;
        for (int i = -6; i <= 4; i += 2) {
            var pos = landing.offset((int) Math.round(i * dx / length), 0, (int) Math.round(i * dz / length));
            if (!safeLanding(pos)) return false;
        }
        return true;
    }

    /** 给起跳和展开留出空间。空中使用滑翔姿态，不需要站立净空。 */
    boolean canLaunch(Vec3 from) {
        for (int x = Mth.floor(from.x - .31); x <= Mth.floor(from.x + .31); x++) {
            for (int z = Mth.floor(from.z - .31); z <= Mth.floor(from.z + .31); z++) {
                for (int y = Mth.ceil(from.y); y <= Mth.floor(from.y + 3); y++) {
                    if (view.cell(x, y, z) != PASSABLE) return false;
                }
            }
        }
        return true;
    }

    /** 脚下视线通畅时，起跳顶点的出发方向仍可能被同一片屋顶挡住。 */
    boolean clearTakeoff(Vec3 from, BlockPos goal, Leg leg, boolean surface) {
        if (leg == null || leg.waiting()) return false;
        if (leg.confined()) return canLaunch(from);
        double dx = leg.x() - from.x, dz = leg.z() - from.z;
        double distance = Math.hypot(dx, dz);
        if (distance < 1) return true;
        int length = Math.min(12, Mth.ceil(distance));
        var apex = from.add(0, surface ? .35 : 1.25, 0);
        double route = leg.turn() == 0 ? distance
            : Math.max(Math.hypot(goal.getX() + .5 - from.x, goal.getZ() + .5 - from.z), distance + 25);
        return trace(apex, dx / distance, dz / distance, route, goal.getY(), length, leg.ridge, false) > length;
    }

    /**
     * 先试直达，再比较左右绕行和爬升。检测过障碍物后一段距离，避免朝仅有几格的缺口转弯。
     * 前一次转向参与评分，避免同一堵墙前左右摆动。绕过后自动切回目的地。
     */
    Leg plan(Vec3 from, Vec3 velocity, BlockPos target, Leg previous, boolean powered) {
        if (probes != null) probes.clear();
        double gx = target.getX() + .5, gz = target.getZ() + .5;
        double dx = gx - from.x, dz = gz - from.z, distance = Math.hypot(dx, dz);
        if (distance < 1) return new Leg(gx, gz, 0, Double.NaN, 1);
        dx /= distance;
        dz /= distance;
        int limit = Math.min(LOOKAHEAD, Mth.ceil(distance));
        int hit = trace(from, dx, dz, distance, target.getY(), limit, null, true);
        boolean crossing = previous != null && previous.climbing() && previous.x == gx && previous.z == gz
            && distance > previous.ridge.exitRange;
        if (hit > limit || hit <= -18) {
            int checked = Math.abs(hit) - 1;
            // 直达缓降曲线刚能擦过山顶时，实际俯冲可能更陡。越过后坡再退出爬升控制。
            if (crossing && from.y >= previous.climbTo() - 3
                && trace(from, dx, dz, distance, target.getY(), checked, previous.ridge, true) > checked) {
                return new Leg(gx, gz, previous.ridge, checked);
            }
            return new Leg(gx, gz, 0, Double.NaN, checked);
        }
        if (hit < 0) {
            // 视距边缘不是实体障碍，不沿区块边界绕行或向未知地形点火。
            return new Leg(from.x - dx * 10, from.z - dz * 10, 0, Double.NaN, true);
        }

        int look = Math.min(LOOKAHEAD, Math.max(18, hit + 14));
        Leg best = (powered || crossing) ? overRidge(from, velocity, target, distance, dx, dz, hit, limit, powered) : null;
        boolean compareRidge = best != null;
        double bestCost = Double.POSITIVE_INFINITY;
        if (compareRidge) {
            // 左右绕行也要试到后坡，避免只看到山脚的缺口就转向。
            look = Math.min(best.checkedDistance, Math.max(look, Mth.ceil(distance - best.ridge.exitRange + 8)));
            bestCost = best.ridge.cost(from.y) * (crossing ? .65 : 1);
        }
        double speed = velocity.horizontalDistance();
        for (int angle : TURNS) {
            if (Math.abs(angle) >= bestCost) continue;
            double rad = Math.toRadians(angle);
            double ux = dx * Math.cos(rad) - dz * Math.sin(rad);
            double uz = dz * Math.cos(rad) + dx * Math.sin(rad);
            double cost = Math.abs(angle);
            if (compareRidge) {
                double rejoin = Math.hypot(distance - look * Math.cos(rad), look * Math.sin(rad));
                cost += .2 * (look + rejoin - distance);
            }
            if (previous != null && previous.turn * angle < 0) cost += 45;
            if (speed > .2) cost += 30 * (1 - (ux * velocity.x + uz * velocity.z) / speed);
            if (cost >= bestCost) continue;
            if (trace(from, ux, uz, Math.max(distance, look + 25), target.getY(), look, null, true) > look) {
                best = new Leg(from.x + ux * look, from.z + uz * look, angle, Double.NaN, look);
                bestCost = cost;
            }
        }
        return best;
    }

    /**
     * 沿航向逐列寻找有净空的高度。用沿途最陡的坡决定何时抬头，用最高点决定拉平高度。
     * 最终仍按真实宽度复查整条曲线，不能从树冠、悬崖外沿或悬空岩层中穿过去。
     */
    private Leg overRidge(Vec3 from, Vec3 velocity, BlockPos goal, double distance, double dx, double dz,
                          int hit, int limit, boolean powered) {
        double peak = Double.NEGATIVE_INFINITY, grade = 0;
        double lead = 3 + Math.max(0, velocity.x * dx + velocity.z * dz) * 1.5;
        int last = 0;
        for (int i = hit; i <= limit; i++) {
            double x = from.x + dx * i, z = from.z + dz * i;
            double y = traceHeight(from.y, goal.getY(), distance, i, null);
            int high = Mth.floor(y + 2.5);
            double run = Math.max(1, i - lead);
            double required = Double.NEGATIVE_INFINITY;
            for (int by = bottom(from.y, goal.getY(), distance, i, y); by <= high; by++) {
                var layer = layer(x, by, z);
                if (layer == UNLOADED) {
                    if (by > y + 2.5 || i <= hit + 4) return null;
                    limit = i - 1;
                    break;
                }
                if (layer == PASSABLE) continue;
                required = by + 1 + RIDGE_CLEARANCE;
                if (required > from.y + MAX_GRADE * run) return null;
                high = Mth.floor(required + 2.5);
            }
            if (i > limit) break;
            if (!Double.isFinite(required)) continue;
            last = i;
            peak = Math.max(peak, required);
            grade = Math.max(grade, (required - from.y) / run);
        }
        if (last == 0 || !powered && peak > from.y + .5) return null;
        // 终点就在山脚时要预留降高和拉平的距离。飞不过去时继续比较侧向绕行。
        if (peak - goal.getY() > Math.max(9, (distance - last) * .75)) return null;
        var ridge = new Ridge(peak, grade, Math.max(4, distance - last - 4));
        if (trace(from, dx, dz, distance, goal.getY(), limit, ridge, true) <= limit) return null;
        return new Leg(goal.getX() + .5, goal.getZ() + .5, ridge, limit);
    }

    private KikoNavigator.Cell layer(double x, int y, double z) {
        for (int px = Mth.floor(x - .95); px <= Mth.floor(x + .95); px++) {
            for (int pz = Mth.floor(z - .95); pz <= Mth.floor(z + .95); pz++) {
                var cell = view.cell(px, y, pz);
                if (cell != PASSABLE) return cell;
            }
        }
        return PASSABLE;
    }

    private static double traceHeight(double startY, int goalY, double distance, int i, Ridge ridge) {
        if (ridge != null) return ridge.height(startY, goalY, distance, i);
        double cruise = goalY + Math.clamp((distance - i - 4) * .1, 0, 10);
        return startY + Math.clamp(cruise - startY, -i * .3, i * .32);
    }

    private static int bottom(double startY, int goalY, double distance, int i, double y) {
        int low = Mth.floor(Math.max(Math.min(startY, goalY), y - 2.5));
        if (i <= 2) low = Math.max(low, Mth.floor(startY));
        if (y >= goalY && distance - i < 25) low = Math.max(low, goalY);
        return low;
    }

    /** 返回障碍距离，负数表示未加载，超过 limit 表示畅通。保留身体两侧、下方与头顶净空。 */
    private int trace(Vec3 from, double dx, double dz, double distance, int goalY, int limit, Ridge ridge, boolean planning) {
        int deadEnd = 0;
        for (int i = 1; i <= limit; i++) {
            double x = from.x + dx * i, z = from.z + dz * i;
            double y = traceHeight(from.y, goalY, distance, i, ridge);
            int low = bottom(from.y, goalY, distance, i, y);
            int high = Mth.floor(y + 2.5);
            double width = i < 3 ? .48 : .95;
            for (int px = Mth.floor(x - width); px <= Mth.floor(x + width); px++) {
                for (int pz = Mth.floor(z - width); pz <= Mth.floor(z + width); pz++) {
                    for (int py = low; py <= high; py++) {
                        var cell = view.cell(px, py, pz);
                        if (cell != PASSABLE) {
                            if (planning && probes != null) probes.visit(new Vec3(x - dx, y, z - dz), true);
                            if (deadEnd > 0) return deadEnd;
                            return cell == UNLOADED ? -i : i;
                        }
                    }
                }
            }
            if (planning && probes != null && (i % 8 == 2 || i == limit)) {
                probes.visit(new Vec3(x, high, z), false);
            }
            if (planning && trail != null && deadEnd == 0 && trail.reenters(from, x, y, z)) deadEnd = i;
        }
        // 若整条直达路线已重新畅通，立即放行，不必等失败记录过期。
        return deadEnd > 0 && limit < distance ? deadEnd : limit + 1;
    }
}
