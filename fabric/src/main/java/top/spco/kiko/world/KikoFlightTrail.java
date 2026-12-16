package top.spco.kiko.world;

import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;

/** 每趟飞行实际经过的航点。只在确认回程仍有净空后才交给普通鞘翅飞控。 */
final class KikoFlightTrail {
    private static final int SPACING = 12;
    private static final int MAX_POINTS = 16;
    private static final int RETRY_DELAY = 160;
    private record DeadEnd(Vec3 point, int until) {}

    private final ArrayDeque<Vec3> passed = new ArrayDeque<>();
    private final ArrayDeque<DeadEnd> failed = new ArrayDeque<>();
    private Vec3 returning;
    private int backtracks;

    int backtracks() { return backtracks; }
    Vec3 target() { return returning; }
    boolean recovering() { return !failed.isEmpty(); }

    void reset() {
        passed.clear();
        failed.clear();
        returning = null;
    }

    void remember(Vec3 from) {
        if (returning != null) return;
        if (!passed.isEmpty() && passed.getLast().distanceToSqr(from) < SPACING * SPACING) return;
        if (passed.size() == MAX_POINTS) passed.removeFirst();
        passed.addLast(from);
    }

    void expire(int tick) {
        while (!failed.isEmpty() && failed.getFirst().until <= tick) failed.removeFirst();
    }

    boolean reenters(Vec3 from, double x, double y, double z) {
        if (failed.isEmpty()) return false;
        for (var site : failed) {
            // 同一条宽通道中贴着另一侧飞仍会撞上原来的尽头，其他洞层不受影响。
            double dx = site.point.x - x, dz = site.point.z - z;
            double distance = dx * dx + dz * dz;
            if (Math.abs(site.point.y - y) >= 5 || distance > 10 * 10) continue;
            // 拐弯时可能仍在失败点旁边，必须允许向外脱离。
            double sx = site.point.x - from.x, sz = site.point.z - from.z;
            if (distance < sx * sx + sz * sz) return true;
        }
        return false;
    }

    KikoFlightPlanner.Leg begin(Vec3 from, KikoCaveFlight cave, boolean powered, int tick) {
        if (returning != null) return null;
        while (!passed.isEmpty()) {
            var point = passed.removeLast();
            if (point.subtract(from).horizontalDistanceSqr() < 7 * 7) continue;
            if (from.distanceToSqr(point) > 28 * 28) break;
            if (!cave.canReturn(from, point, powered)) continue;
            returning = point;
            if (failed.size() == MAX_POINTS) failed.removeFirst();
            failed.addLast(new DeadEnd(from, tick + RETRY_DELAY));
            backtracks++;
            return leg();
        }
        return null;
    }

    /** 到达上一个航点即重算。途中被封或动力不足也立即交还寻路器。 */
    KikoFlightPlanner.Leg follow(Vec3 from, KikoCaveFlight cave, boolean powered) {
        if (returning == null) return null;
        if (from.distanceToSqr(returning) <= 3.5 * 3.5 || !cave.canReturn(from, returning, powered)) {
            returning = null;
            return null;
        }
        return leg();
    }

    private KikoFlightPlanner.Leg leg() {
        return new KikoFlightPlanner.Leg(returning.x, returning.z, 1, returning.y, false, true);
    }
}
