package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.item.component.FireworkExplosion;
import net.minecraft.world.item.component.Fireworks;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.result;
import static top.spco.kiko.world.KikoLogisticsChecks.stack64;
import static top.spco.kiko.world.KikoNavigator.Cell.*;

public final class KikoElytraChecks {
    private static final String TOOL = "kiko_fly_to";
    private KikoElytraChecks() {}

    public static void check(Path memory) throws Exception {
        var rocket = stack64(Items.FIREWORK_ROCKET, 2);
        for (int duration : List.of(1, 2, 3)) {
            rocket.set(DataComponents.FIREWORKS, new Fireworks(duration, List.of()));
            assert KikoElytra.safeRocket(rocket);
        }
        rocket.set(DataComponents.FIREWORKS, new Fireworks(1, List.of(FireworkExplosion.DEFAULT)));
        assert !KikoElytra.safeRocket(rocket);
        assert !KikoElytra.safeRocket(stack64(Items.STONE, 1));

        routes();
        launchSites();
        failedLaunches();
        verticalLaunches();
        tunnels();
        longRoutes();
        ridges();
        backtracking();
        assert KikoEntityLease.requiresBodyLease(TOOL) && !KikoAgent.isReadOnlyTool(TOOL);

        var skills = SkillCatalog.load(null);
        var job = new KikoJob<>("player", "用鞘翅飞过去", null);
        String args = "{\"dimension\":\"\",\"x\":60,\"y\":64,\"z\":0,\"max_rockets\":1}";
        KikoTools.LiveTool live = (name, input) -> Map.of("tool", name);
        try (var main = new KikoTools(memory, AI, live, true, skills);
             var worker = KikoTools.forWorker(memory, AI, live, skills, "Kiko_fly");
             var read = new KikoTools(memory, AI, live, false, skills);
             var external = KikoTools.forExternalCaller(memory, AI, live, skills);
             var event = KikoTools.forWorldEvents(memory, AI, live, skills, Set.of());
             var blocked = KikoTools.forWorldEvents(memory, AI, live, skills, Set.of(TOOL))) {
            assert result(main.call("load_skill", "{\"name\":\"elytra_flight\"}", job))
                .getAsJsonArray("unlocked_toolsets").toString().contains("logistics_action");
            event.call("load_skill", "{\"name\":\"elytra_flight\"}", job);
            blocked.call("load_skill", "{\"name\":\"elytra_flight\"}", job);
            for (var tools : List.of(main, worker, event)) {
                assert tools.activeDefinitions(job).stream().anyMatch(d -> TOOL.equals(d.get("name").getAsString()));
                assert result(tools.call(TOOL, args)).get("tool").getAsString().equals(TOOL);
                assert result(tools.call(TOOL, args.replace(":60,", ":2000000,").replace(":1}", ":64}")))
                    .get("tool").getAsString().equals(TOOL);
                for (String bad : List.of("-1","2147483648","0.25","null","1,\"player\":\"Alex\"")) {
                    assert result(tools.call(TOOL, args.replace(":1}", ":" + bad + "}"))).has("error");
                }
            }
            for (var tools : List.of(read, external, blocked)) {
                assert result(tools.call(TOOL, args)).has("error");
            }
        }
    }
    private static BlockPos findLaunch(KikoPathfinder.WorldView world, Vec3 start, boolean powered) {
        var search = new KikoLaunchSearch(world, new KikoFlightPlanner(world), start, new BlockPos(100, 64, 0), powered);
        for (int tick = 0; tick < 600 && !search.exhausted(); tick++) {
            var candidate = search.next();
            if (candidate != null) return candidate;
        }
        return null;
    }

    private static void launchSites() {
        var origin = new Vec3(.5, 64, .5);
        for (int height : List.of(66, 69)) {
            KikoPathfinder.WorldView roof = (x,y,z) -> y < 64
                || (y == height && Math.max(Math.abs(x), Math.abs(z)) <= 12) ? SOLID : PASSABLE;
            var planner = new KikoFlightPlanner(roof);
            if (height == 66) assert !planner.canLaunch(origin);
            else {
                assert planner.canLaunch(origin);
                assert planner.plan(origin, Vec3.ZERO, new BlockPos(100, 64, 0), null, true) == null;
            }
            var site = findLaunch(roof, origin, true);
            assert site != null && site.getX() > 0 && site.getY() == 64;
            assert planner.canLaunch(Vec3.atBottomCenterOf(site));
        }
        KikoPathfinder.WorldView pool = (x,y,z) -> y < 60 || y == 66 && x < 4 ? SOLID : y < 64 ? WATER : PASSABLE;
        var submerged = origin.add(0, -3, 0);
        var surface = findLaunch(pool, submerged, true);
        assert surface != null && surface.getX() >= 4 && surface.getY() == 63;
        assert findLaunch(pool, submerged, false) == null;
        KikoPathfinder.WorldView cliff = (x,y,z) -> y < 84 && x < 8 || y < 64 ? SOLID : PASSABLE;
        var ledge = findLaunch(cliff, origin.add(0, 20, 0), false);
        assert ledge != null && ledge.getX() >= 6 && ledge.getY() == 84;
        for (var cell : List.of(HAZARD, UNLOADED, SOLID)) {
            KikoPathfinder.WorldView sealed = (x,y,z) -> y < 64 || y == 66 && x == 0 && z == 0 ? SOLID
                : Math.abs(x) + Math.abs(z) == 1 ? cell : PASSABLE;
            assert findLaunch(sealed, origin, true) == null;
        }
    }

    private static void failedLaunches() {
        var attempts = new KikoLaunchSearch.Attempts();
        var shelf = new Vec3(-104.78, 54, -124.5);
        var site = new Vec3(-103.66, 54, -124.5);
        var goal = new BlockPos(-200, 70, -300);
        attempts.searching(1);
        attempts.walking();
        attempts.launched(site);
        attempts.flying(shelf.add(0, 1.25, 0));
        attempts.flying(shelf.add(0, 15, 0));
        assert attempts.landed(shelf) && !attempts.landed(shelf);
        assert !attempts.allows(shelf) && !attempts.allows(site);
        // 空中失败后重新构建搜索，不能回去选刚才起跳的相邻方块。
        attempts.searching(30);
        KikoPathfinder.WorldView flat = (x,y,z) -> y < 54 ? SOLID : PASSABLE;
        var search = new KikoLaunchSearch(flat, new KikoFlightPlanner(flat), shelf, goal, true, true, attempts);
        BlockPos next = null;
        for (int i = 0; i < 20 && next == null; i++) next = search.next();
        assert next != null && Vec3.atBottomCenterOf(next).distanceToSqr(site) > 9;
        assert attempts.timedOut(602);
        for (int i = 0; i < 7; i++) attempts.walking();
        assert attempts.exhausted();
        attempts.launched(Vec3.atBottomCenterOf(next));
        attempts.flying(Vec3.atBottomCenterOf(next).add(15, 0, 0));
        assert !attempts.exhausted() && !attempts.timedOut(2000) && attempts.allows(site);
        assert !attempts.landed(shelf);
    }

    private static void verticalLaunches() {
        var start = new Vec3(.5, 54, .5);
        var goal = new BlockPos(110, 66, 0);
        // 一格宽竖井，只有高处向东的通道能继续前进。
        boolean[] blocked = {false};
        KikoPathfinder.WorldView shaft = (x,y,z) -> y < 54 || y >= 71 || Math.abs(z) > 4
            || (y < 66 && (x != 0 || z != 0)) || (blocked[0] && x == 4) ? SOLID : PASSABLE;
        var cave = new KikoCaveFlight(shaft);
        assert cave.route(start, Vec3.ZERO, goal, true, false, 0) == null;
        var first = cave.route(start, Vec3.ZERO, goal, true, true, 1);
        assert first != null && cave.ascending() && first.x() > 5;
        assert first.climbTo() >= 67 && first.climbTo() <= 69;
        var apex = start.add(0, 1.25, 0);
        assert cave.route(apex, Vec3.ZERO, goal, false, true, 8) != null && cave.ascending();
        var turn = new Vec3(.5, first.climbTo() - 1.5, .5);
        var exit = cave.route(turn, new Vec3(0, 1.5, 0), goal, false, true, 16);
        assert exit != null && !cave.ascending() && exit.x() > 5;
        // 起跳后、点火前封住出口，旧路线不能继续触发直升。
        cave.reset();
        assert cave.route(start, Vec3.ZERO, goal, true, true, 20) != null && cave.ascending();
        blocked[0] = true;
        assert cave.route(apex, Vec3.ZERO, goal, false, true, 27) == null && !cave.ascending();
        blocked[0] = false;
        for (var barrier : List.of(SOLID, HAZARD, UNLOADED)) {
            var capped = new KikoCaveFlight((x,y,z) -> y == 63 ? barrier : shaft.cell(x,y,z));
            assert capped.route(start, Vec3.ZERO, goal, true, true, 0) == null && !capped.ascending();
        }
        var open = new KikoCaveFlight((x,y,z) -> y < 54 ? SOLID : PASSABLE);
        assert open.route(start, Vec3.ZERO, goal, true, true, 0) != null && !open.ascending();
        var floors = new KikoCaveFlight((x,y,z) -> y < 54 || y >= 60 && y < 68 ? SOLID : PASSABLE);
        assert floors.route(start, Vec3.ZERO, new BlockPos(26, 68, 0), true, true, 0) == null;
    }

    private static void tunnels() {
        var start = new Vec3(.5, 64, .5);
        var goal = new BlockPos(40, 64, 0);
        var motion = new Vec3(1.35, .1, 0);
        boolean[] blocked = {false};
        KikoPathfinder.WorldView low = (x,y,z) -> y < 64 || y >= 68 || Math.abs(z) > 4
            || (blocked[0] && x == 8) ? SOLID : PASSABLE;
        var tunnel = new KikoCaveFlight(low);
        var first = tunnel.route(start, Vec3.ZERO, goal, true, true, 0);
        assert first != null && first.confined() && first.x() > 8 && first.climbTo() <= 66;
        assert new KikoFlightPlanner(low).clearTakeoff(start, goal, first, false);
        var high = start.add(0, 3.4, 0);
        assert tunnel.ceiling(high, motion, 3, 6) == 68;
        var regain = tunnel.route(high, motion, goal, false, true, 2);
        assert regain != null && regain.climbTo() < high.y;
        var avoid = tunnel.avoid(start.add(0, 2.7, 0), motion, -90, -24, true);
        assert !avoid.clear() || avoid.pitch() > -24;
        blocked[0] = true;
        assert tunnel.route(start, motion, goal, true, true, 4) == null;
        blocked[0] = false;
        assert tunnel.route(start, motion, goal, true, true, 10) != null;
        for (var barrier : List.of(HAZARD, UNLOADED, SOLID)) {
            var sealed = new KikoCaveFlight((x,y,z) -> x == 7 ? barrier : low.cell(x,y,z));
            assert sealed.route(start, Vec3.ZERO, goal, true, true, 0) == null;
        }
        var corner = new KikoCaveFlight((x,y,z) -> y < 64 || y >= 70 || Math.abs(z) > 9
            || x == 11 && z <= 2 || x == 27 && z >= -2 ? SOLID : PASSABLE);
        var bend = corner.route(start, Vec3.ZERO, goal, true, true, 0);
        assert bend != null && bend.z() > 3;
        var ridge = new KikoCaveFlight((x,y,z) -> y < 64 || y >= 74 || x == 11 && y < 67 ? SOLID : PASSABLE);
        var up = ridge.route(start, Vec3.ZERO, goal, true, true, 0);
        assert up != null && up.climbTo() >= 68;

        // 斜线与终点都能通过，但按原版先移动 X 时会擦到岩角。
        var edge = new KikoCaveFlight((x,y,z) -> x == -104 && z == -222 && y == 66 ? SOLID : PASSABLE);
        var turn = edge.avoid(new Vec3(-101.48, 66.98, -222.27), new Vec3(-1.33, .01, -.99), 124, -1, true, 1);
        assert !turn.clear() || turn.yaw() != 124 || turn.pitch() != -1;
        // 贴墙时即使立刻朝反方向点火，本刻也无法抵消已有的水平惯性。
        var wall = new KikoCaveFlight((x,y,z) -> x >= 3 ? SOLID : PASSABLE);
        assert !wall.avoid(new Vec3(2, 65, 0), new Vec3(1.3, 0, 0), 90, 0, true, 1).clear();
    }

    private static void longRoutes() {
        var start = new Vec3(.5, 66, .5);
        var goal = new BlockPos(2000, 64, 0);
        var farWall = new KikoFlightPlanner((x,y,z) -> x == 90 && Math.abs(z) < 10 ? SOLID : PASSABLE);
        var turn = farWall.plan(start, Vec3.ZERO, goal, null, true);
        assert turn != null && !turn.direct() && turn.checkedDistance() >= 90;
        var flat = new KikoFlightPlanner((x,y,z) -> PASSABLE);
        assert flat.plan(start, Vec3.ZERO, goal, null, true).checkedDistance() == 128;
        var unloaded = new KikoFlightPlanner((x,y,z) -> x >= 96 ? UNLOADED : PASSABLE);
        var edge = unloaded.plan(start, Vec3.ZERO, goal, null, true);
        assert edge.direct() && edge.checkedDistance() > 90 && edge.checkedDistance() < 96;
        // 岔口在旧探测范围外。起飞时应已选好 80 格外墙上的出口。
        var cave = new KikoCaveFlight((x,y,z) -> y < 64 || y >= 70 || Math.abs(z) >= 11
            || x == 80 && z <= 2 ? SOLID : PASSABLE);
        var first = cave.route(start, Vec3.ZERO, goal, false, true, 0);
        assert first != null;
        var line = new KikoPathParticles(start, true);
        cave.plot(line, first, goal);
        boolean through = false, beyond = false;
        for (var packet : line.bundle().subPackets()) {
            var p = (ClientboundLevelParticlesPacket) packet;
            if (Math.abs(p.x() - 80) < 3 && p.z() > 3) through = true;
            if (p.x() > 100) beyond = true;
        }
        assert through && beyond;
    }

    private static void ridges() {
        var start = new Vec3(.5, 64, .5);
        var goal = new BlockPos(220, 64, 0);
        // 山脚能向侧面绕开，山顶高于旧的 28 格爬升限制。两座山之间不能提前俯冲。
        KikoPathfinder.WorldView terrain = (x,y,z) -> y < 64 || Math.abs(z) <= 10
            && (x >= 40 && x <= 52 && y < 82 || x >= 86 && x <= 96 && y < 104) ? SOLID : PASSABLE;
        var planner = new KikoFlightPlanner(terrain);
        var up = planner.plan(start, Vec3.ZERO, goal, null, true);
        assert up != null && up.climbing() && up.turn() == 0 && up.climbTo() > 107;
        assert planner.clearTakeoff(start, goal, up, false);
        var line = new KikoPathParticles(start, true);
        up.plotOpen(line, start, goal);
        boolean slope = false, peak = false, down = false;
        for (var packet : line.bundle().subPackets()) {
            var p = (ClientboundLevelParticlesPacket) packet;
            assert p.z() == start.z && p.x() <= start.x + KikoFlightPlanner.LOOKAHEAD;
            if (p.x() >= 40 && p.x() <= 52) {
                assert p.y() > 84;
                slope = true;
            }
            if (p.x() >= 86 && p.x() <= 96) {
                assert p.y() > 107;
                peak = true;
            }
            if (p.x() > 120 && p.y() < up.climbTo() - 5) down = true;
        }
        assert slope && peak && down;
        var motion = new Vec3(1.5, 0, 0);
        var level = planner.plan(new Vec3(92.5, up.climbTo(), .5), motion, goal, up, true);
        assert level != null && level.climbing();
        assert planner.plan(new Vec3(106.5, up.climbTo(), .5), motion, goal, level, true).direct();
        var noPower = planner.plan(start, Vec3.ZERO, goal, null, false);
        assert noPower != null && !noPower.climbing() && noPower.turn() != 0;
        var tooClose = planner.plan(start, Vec3.ZERO, new BlockPos(115, 64, 0), null, true);
        assert tooClose != null && !tooClose.climbing();
        for (var barrier : List.of(SOLID, UNLOADED, HAZARD)) {
            // 上升途中出现顶板、危险方块或未知区块，不能沿旧的纵向航线继续点火。
            var covered = new KikoFlightPlanner((x,y,z) -> x >= 12 && x <= 70 && y == 91
                ? barrier : terrain.cell(x, y, z));
            var detour = covered.plan(start, Vec3.ZERO, goal, up, true);
            assert detour != null && !detour.climbing() && detour.turn() != 0;
        }
        // 陡峭的细柱适合横向绕行，不能在狭小距离内强行爬升。
        var tower = new KikoFlightPlanner((x,y,z) -> x == 32 && Math.abs(z) <= 3 && y < 154 ? SOLID : PASSABLE);
        var side = tower.plan(start, Vec3.ZERO, goal, null, true);
        assert side != null && !side.climbing() && side.turn() != 0;
    }

    private static void backtracking() {
        var trail = new KikoFlightTrail();
        var start = new Vec3(.5, 66, .5);
        var branch = start.add(12, 0, 0);
        var blocked = start.add(25, 0, 0);
        boolean[] wall = {false};
        var cave = new KikoCaveFlight((x,y,z) -> wall[0] && x == 18 ? SOLID : PASSABLE);
        trail.remember(start);
        trail.remember(branch);
        trail.remember(blocked.add(-1, 0, 0));
        assert trail.begin(blocked, cave, true, 20) != null && trail.target().equals(branch);
        assert trail.backtracks() == 1 && trail.reenters(branch, blocked.x, blocked.y, blocked.z);
        assert trail.reenters(branch, blocked.x, blocked.y, blocked.z + 8);
        assert !trail.reenters(branch, blocked.x, blocked.y + 6, blocked.z);
        assert !trail.reenters(blocked.add(-7, 0, 0), blocked.x - 9, blocked.y, blocked.z);
        var leg = trail.follow(blocked, cave, true);
        assert leg.confined() && !leg.direct() && leg.x() == branch.x;
        wall[0] = true;
        assert trail.follow(blocked, cave, true) == null && trail.target() == null;
        assert trail.begin(blocked, cave, true, 25) == null;
        for (var barrier : List.of(SOLID, HAZARD, UNLOADED)) {
            var closed = new KikoCaveFlight((x,y,z) -> x == 18 ? barrier : PASSABLE);
            assert !closed.canReturn(blocked, branch, true);
        }
        assert !cave.canReturn(branch, start.add(0, 4, 0), false);
        assert cave.canReturn(branch, start.add(0, 4, 0), true);
        // 不把刚刚失败的通道当作另一条临时航线，但重新打通时允许直达。
        var tunnel = new KikoCaveFlight((x,y,z) -> y < 64 || y >= 69 || Math.abs(z) >= 4
            || x == 54 ? SOLID : PASSABLE, null, trail);
        var far = new BlockPos(400, 64, 0);
        assert tunnel.route(start, Vec3.ZERO, far, false, true, 26) == null;
        assert tunnel.route(start, Vec3.ZERO, new BlockPos(44, 64, 0), false, true, 27) != null;
        var open = new KikoFlightPlanner((x,y,z) -> PASSABLE, null, trail);
        assert !open.plan(start, Vec3.ZERO, far.atY(56), null, true).direct();
        assert open.plan(start, Vec3.ZERO, new BlockPos(44, 64, 0), null, true).direct();
        trail.expire(181);
        assert !trail.recovering();
        assert tunnel.route(start, Vec3.ZERO, far, false, true, 182) != null;
        assert open.plan(start, Vec3.ZERO, far.atY(56), null, true).direct();
        trail.remember(start);
        assert trail.begin(branch, cave, true, 183) != null;
        assert trail.follow(start.add(1, 0, 0), cave, true) == null && trail.target() == null;
        trail.reset();
        assert trail.begin(branch, cave, true, 184) == null && !trail.recovering();

        // 直路在飞行途中被堵，侧路入口在身后。接近转角时还没有越过岩壁，不能切回原路。
        boolean[] closed = {false};
        var fork = new KikoCaveFlight((x,y,z) -> y < 64 || y >= 72 || z <= 21 || z >= 66 || x <= -8 || x >= 132
            || z >= 43 && z <= 45 && (x < 7 || x > 25 && x <= 87)
            || closed[0] && x >= 64 && x <= 66 && z <= 43 ? SOLID : PASSABLE);
        var end = new BlockPos(111, 64, 33);
        var east = new Vec3(1.65, 0, 0);
        for (int i = 0; i <= 15; i++) {
            var p = new Vec3(.5 + i * 3, 66, 33.5);
            var before = fork.route(p, east, end, false, true, i * 2);
            assert before != null && before.x() > p.x;
        }
        closed[0] = true;
        var reroute = fork.route(new Vec3(48.3, 66, 33.5), east, end, false, true, 36);
        assert reroute != null && reroute.x() < 48 && reroute.z() > 33.5 && fork.plans() == 2;
        var west = new Vec3(-1.64, 0, .36);
        int tick = 50;
        for (var p : List.of(new Vec3(36.14, 66, 38.87), new Vec3(28.03, 66, 40.71), new Vec3(25.7, 66, 41.4))) {
            var next = fork.route(p, west, end, false, true, tick++);
            assert next != null && next.x() <= 26 && fork.plans() == 2;
        }
    }

    private static void routes() {
        var auto = KikoNavigator.Travel.AUTO;
        assert !auto.useWings(31.9, false) && auto.useWings(32, false);
        assert auto.useWings(10, true) && auto.useWings(2300, false);
        assert !KikoNavigator.Travel.WALK.useWings(100, false);
        assert KikoNavigator.Travel.FLY.useWings(12, false);
        assert KikoNavigator.Travel.fly(0).maxRockets() == 0;
        assert KikoNavigator.Travel.fly(23).maxRockets() == 23;
        var origin = new Vec3(.5, 64, .5);
        var goal = new BlockPos(60, 64, 0);
        KikoPathfinder.WorldView flat = (x,y,z) -> y < 64 ? SOLID : PASSABLE;
        var open = new KikoFlightPlanner(flat);
        assert open.canLaunch(origin) && open.safeLanding(goal) && open.hasRunway(origin, goal);
        assert !open.hasLedgeAhead(origin, goal.below(20));
        assert open.hasLedgeAhead(origin.add(0, 10, 0), goal);
        assert open.clearApproach(origin, goal);
        var pad = new KikoFlightPlanner((x,y,z) ->
            Math.abs(x - 60) <= 1 && Math.abs(z) <= 1 && y == 63 ? SOLID : PASSABLE);
        assert pad.safeLanding(goal) && !pad.hasRunway(origin, goal);
        var endWall = new KikoFlightPlanner((x,y,z) -> x == 62 ? SOLID : flat.cell(x,y,z));
        assert endWall.safeLanding(goal) && !endWall.hasRunway(origin, goal);
        assert !open.safeLanding(goal.above());
        assert open.plan(origin, Vec3.ZERO, goal, null, true).direct();
        int[] reads = {0};
        var distant = new KikoFlightPlanner((x,y,z) -> {
            reads[0]++;
            assert Math.abs(x) <= KikoFlightPlanner.LOOKAHEAD + 1;
            return x > 48 ? UNLOADED : flat.cell(x,y,z);
        });
        assert distant.plan(origin, Vec3.ZERO, new BlockPos(2_000_000, 64, 0), null, true).direct();
        assert reads[0] < 5000;
        var closed = new KikoFlightPlanner((x,y,z) -> SOLID);
        assert !closed.canLaunch(origin);
        assert closed.plan(origin, Vec3.ZERO, goal, null, true) == null;
        for (var obstacle : List.of(SOLID, HAZARD, WATER, UNLOADED)) {
            var wall = new KikoFlightPlanner((x,y,z) -> x == 15 && Math.abs(z) <= 4 ? obstacle : flat.cell(x,y,z));
            var leg = wall.plan(origin, Vec3.ZERO, goal, null, true);
            assert leg != null && (obstacle == UNLOADED ? leg.waiting() : leg.turn() != 0);
            assert wall.plan(new Vec3(22, 70, 12), Vec3.ZERO, goal, leg, true).direct();
            var blocked = new KikoFlightPlanner((x,y,z) -> x == 60 && z == 0 ? obstacle : flat.cell(x,y,z));
            var alternate = blocked.landingNear(goal);
            assert !blocked.safeLanding(goal) && alternate != null && blocked.safeLanding(alternate);
            assert alternate.distSqr(goal) == 4;
            var approach = blocked.landingOnApproach(origin, goal);
            assert approach != null && approach.distSqr(goal) <= 25 && blocked.hasRunway(origin, approach);
        }
        var ridge = new KikoFlightPlanner((x,y,z) -> x == 32 && y < 77 ? SOLID : flat.cell(x,y,z));
        var dive = new Vec3(23.5, 83, .5);
        var velocity = new Vec3(1.5, -.9, 0);
        assert ridge.descendingIntoTerrain(dive, velocity, 64);
        assert !ridge.descendingIntoTerrain(dive.add(13, 0, 0), velocity, 64);
        assert !open.descendingIntoTerrain(dive, velocity, 64);
        assert ridge.plan(origin, Vec3.ZERO, goal, null, true).climbing();
        assert !ridge.plan(origin, Vec3.ZERO, goal, null, false).climbing();
        var corner = new KikoFlightPlanner((x,y,z) -> x == 10 && z == 9 ? SOLID : flat.cell(x,y,z));
        assert !corner.plan(origin, Vec3.ZERO, new BlockPos(40, 64, 40), null, true).direct();
    }
}
