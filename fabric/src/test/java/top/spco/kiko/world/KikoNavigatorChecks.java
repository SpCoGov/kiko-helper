package top.spco.kiko.world;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.result;

import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.world.KikoNavigator.Cell;
import top.spco.kiko.world.KikoNavigator.MobThreat;
import top.spco.kiko.world.KikoNavigator.Pathfinder;
import top.spco.kiko.world.KikoNavigator.SnapshotWindow;
import top.spco.kiko.world.KikoNavigator.WorldView;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.phys.Vec3;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * 麦泽寻路规划、快照窗口扩容、跑酷跨坑、威胁绕行与多航点行走工具测试。
 */
public final class KikoNavigatorChecks {
    private KikoNavigatorChecks() {}

    public static void check(Path memory) throws Exception {
        checkSegments();
        checkWiderDetour();
        checkThreatCache();
        checkCaptureBudget();
        checkLiveArrival();
        checkPathParticles();
        checkPathfindingAndWalkTool(memory);
    }

    private static List<ClientboundLevelParticlesPacket> packets(KikoPathParticles line) {
        var out = new ArrayList<ClientboundLevelParticlesPacket>();
        for (var packet : line.bundle().subPackets()) out.add((ClientboundLevelParticlesPacket) packet);
        assert out.size() <= KikoPathParticles.MAX_POINTS;
        return out;
    }

    private static void checkPathParticles() {
        var start = new Vec3(.5, 64, .5);
        var walk = new KikoPathParticles(start, false);
        walk.step(start.add(0, 0, 2), false);
        assert packets(walk).size() == 8;
        walk.step(start.add(3, 0, 2), true);
        var steps = packets(walk);
        assert steps.stream().allMatch(p -> p.x() == .5 || p.z() == 2.5);
        assert steps.stream().anyMatch(p -> p.y() > 65);
        assert steps.getLast().x() == 3.5;
        walk.to(start.add(2_000_000, 0, 0));
        assert walk.full() && packets(walk).getLast().x() < 64;

        var goal = new BlockPos(2000, 64, 0);
        var open = new KikoFlightPlanner((x, y, z) -> x >= 30 ? Cell.UNLOADED : Cell.PASSABLE);
        var flight = new KikoPathParticles(start, true);
        var leg = open.plan(start, Vec3.ZERO, goal, null, true);
        leg.plotOpen(flight, start, goal);
        var air = packets(flight);
        assert air.getLast().x() > 20 && air.getLast().x() < 30 && air.getLast().y() > 66;
        assert !air.getFirst().particle().equals(steps.getFirst().particle());
        var waiting = new KikoPathParticles(start, true);
        var edge = start.add(24, 0, 0);
        open.plan(edge, Vec3.ZERO, goal, null, true).plotOpen(waiting, edge, goal);
        assert packets(waiting).isEmpty();

        var cave = new KikoCaveFlight((x,y,z) -> y < 64 || y >= 81 || Math.abs(z) > 4
            || y < 76 && (x != 0 || z != 0) ? Cell.SOLID : Cell.PASSABLE);
        var exit = new BlockPos(110, 76, 0);
        var climb = cave.route(start, Vec3.ZERO, exit, true, true, 0);
        var shaft = new KikoPathParticles(start, true);
        cave.plot(shaft, climb, exit);
        var points = packets(shaft);
        assert points.stream().anyMatch(p -> p.y() >= 77 && p.x() > 5);
        // 长航线现已包含 110 格外的落地段。只允许在起飞井和落点上方低于出口高度。
        assert points.stream().allMatch(p -> p.y() >= 77 || p.x() == start.x && p.z() == start.z
            || p.x() == exit.getX() + .5 && p.z() == exit.getZ() + .5);
        assert points.getLast().x() == exit.getX() + .5 && points.getLast().y() < 77;
        assert cave.ascending() && cave.plans() == 1;

        // 试探点与选中的航线不能串成一条折线。失败和折返各有自己的颜色。
        var probes = new KikoPathParticles.Search();
        var wall = new KikoFlightPlanner((x,y,z) -> x == 88 && Math.abs(z) < 8 ? Cell.SOLID : Cell.PASSABLE,
            probes, null);
        var detour = wall.plan(start, Vec3.ZERO, goal, null, true);
        var frame = new KikoPathParticles(start, true);
        probes.plot(frame);
        detour.plotOpen(frame, start, goal);
        var preview = packets(frame);
        assert preview.stream().map(ClientboundLevelParticlesPacket::particle).distinct().count() == 3;
        assert preview.stream().anyMatch(p -> p.x() > 90 && Math.abs(p.z()) > 10);
        var returning = new KikoPathParticles(start, true);
        returning.backtrack(start.add(-12, 0, 0));
        var back = packets(returning);
        assert back.size() >= 20;
        assert preview.stream().noneMatch(p -> p.particle().equals(back.getFirst().particle()));
        // 搜索点较多时，加密后的航线也应一直画到 128 格的探测边界。
        var clear = new KikoFlightPlanner((x,y,z) -> Cell.PASSABLE, probes, null);
        var straight = clear.plan(start, Vec3.ZERO, goal, null, true);
        var dense = new KikoPathParticles(start, true);
        probes.plot(dense);
        int samples = packets(dense).size();
        assert samples >= 16;
        straight.plotOpen(dense, start, goal);
        var dots = packets(dense);
        assert dots.size() - samples >= 90 && dots.getLast().x() == start.x + 128;
        for (int i = samples + 1; i < dots.size(); i++) {
            var p = dots.get(i);
            assert p.x() - dots.get(i - 1).x() <= (p.x() <= start.x + 12 ? .5 : 2);
        }
        probes.clear();
        for (int i = 0; i < 2000; i++) probes.visit(start.add(i, 0, 0), false);
        double lastX = 0;
        int frames = 0;
        while (probes.pending()) {
            var batch = new KikoPathParticles(start, true);
            probes.plot(batch);
            for (var point : packets(batch)) {
                assert point.x() > lastX;
                lastX = point.x();
            }
            assert ++frames <= 4;
        }
        assert frames >= 2 && lastX > 1900;
        probes.visit(start, true);
        probes.clear();
        assert !probes.pending();
    }

    private static void checkCaptureBudget() {
        var queue = new ArrayDeque<BooleanSupplier>();
        var order = new StringBuilder();
        BooleanSupplier first = () -> { order.append('A'); return false; };
        queue.add(first);
        queue.add(() -> { order.append('B'); return true; });
        queue.add(() -> { order.append('C'); return false; });
        KikoNavigator.drainCaptures(queue, 2, Long.MAX_VALUE);
        assert order.toString().equals("AB") && queue.size() == 2;
        KikoNavigator.drainCaptures(queue, 32, 0);
        assert order.toString().equals("ABC") && queue.getFirst() == first;
        queue.remove(first);
        KikoNavigator.drainCaptures(queue, 2, Long.MAX_VALUE);
        assert order.toString().equals("ABCCC");
    }

    private static void checkLiveArrival() {
        BlockPos start = new BlockPos(0, 64, 0);
        var stop = new KikoNavigator.Stop(start.offset(2, 0, 0), 16);
        int[] reads = {0};
        WorldView sealed = (x, y, z) -> {
            reads[0]++;
            return x == 0 && z == 0 && (y == 64 || y == 65) ? Cell.PASSABLE : Cell.SOLID;
        };
        assert !KikoNavigator.atStop(sealed, start, stop, null) && reads[0] < 20;
        var checked = Pathfinder.findPath(sealed, start, stop.pos(), stop.range());
        assert checked.status() == Pathfinder.Status.COMPLETE && checked.confirmsOccludedStart(start);
        assert reads[0] > 1000;
        reads[0] = 0;
        assert KikoNavigator.atStop(sealed, start, stop, checked) && reads[0] < 20;
        assert !checked.confirmsOccludedStart(start.offset(0, 0, 1));

        WorldView flat = (x, y, z) -> y < 64 ? Cell.SOLID : Cell.PASSABLE;
        var visible = Pathfinder.findPath(flat, start, stop.pos(), stop.range());
        assert KikoNavigator.atStop(flat, start, stop, visible);
        assert !KikoNavigator.atStop(sealed, start, stop, visible);
        reads[0] = 0;
        assert !KikoNavigator.atStop(sealed, start.offset(32, 0, 0), stop, null) && reads[0] == 0;
    }

    private static void checkSegments() {
        BlockPos start = new BlockPos(0, 64, 0);
        BlockPos goal = start.offset(400, 0, 0);
        WorldView flat = (x, y, z) -> y < 64 ? Cell.SOLID : Cell.PASSABLE;
        var first = Pathfinder.findPath(flat, start, goal, 0);
        assert first.status() == Pathfinder.Status.PARTIAL;
        assert first.path().getLast().equals(start.offset(Pathfinder.MAX_SEARCH_RADIUS, 0, 0));
        assert first.expandedNodes() <= Pathfinder.MAX_SEARCH_RADIUS + 1;

        // 投影检查点正后方的局部墙体不应触发全图穷举搜索
        WorldView wall = (x, y, z) -> x == 160 && Math.abs(z) <= 4 ? Cell.SOLID : flat.cell(x, y, z);
        var detour = Pathfinder.findPath(wall, start, goal, 0);
        assert detour.status() == Pathfinder.Status.PARTIAL && detour.expandedNodes() < 1000;
        assert detour.path().getLast().getX() == 160 && Math.abs(detour.path().getLast().getZ()) > 4;

        WorldView loaded = (x, y, z) -> x >= -64 ? flat.cell(x, y, z) : Cell.UNLOADED;
        var frontier = Pathfinder.findPath(loaded, start, start.offset(-400, 0, 0), 0);
        assert frontier.status() == Pathfinder.Status.PARTIAL && frontier.expandedNodes() <= 65;
        assert frontier.path().getLast().getX() == -64;

        var route = Pathfinder.findRoute(flat, start, List.of(
            new KikoNavigator.Stop(start.offset(4, 0, 0), 0),
            new KikoNavigator.Stop(goal, 0)));
        assert route.status() == Pathfinder.Status.PARTIAL && route.completedStops() == 1;
        assert route.path().get(route.stopPathIndices().getFirst()).equals(start.offset(4, 0, 0));
    }

    private static void checkWiderDetour() {
        BlockPos start = new BlockPos(4, 64, 8), goal = new BlockPos(11, 64, 8);
        var small = SnapshotWindow.around(start, goal, false);
        var full = SnapshotWindow.around(start, goal, true);
        assert small.radius() == 1 && full.radius() == 8;
        assert SnapshotWindow.around(start, new BlockPos(-3, 64, 8), false).radius() == 2;
        WorldView wall = (x, y, z) -> (y < 64 || (x == 8 && Math.abs(z - 8) <= 28)) ? Cell.SOLID : Cell.PASSABLE;
        boolean[] touchedEdge = {false};
        WorldView clipped = (x, y, z) -> {
            if (small.containsChunk(x >> 4, z >> 4)) return wall.cell(x, y, z);
            touchedEdge[0] = true;
            return Cell.UNLOADED;
        };
        var local = Pathfinder.findPath(clipped, start, goal, 0);
        assert small.shouldWiden(touchedEdge[0], local.status());
        WorldView wider = (x, y, z) -> full.containsChunk(x >> 4, z >> 4) ? wall.cell(x, y, z) : Cell.UNLOADED;
        var detour = Pathfinder.findPath(wider, start, goal, 0);
        assert detour.status() == Pathfinder.Status.COMPLETE;
        assert detour.path().stream().anyMatch(p -> !small.containsChunk(p.getX() >> 4, p.getZ() >> 4));
        assert !small.shouldWiden(false, Pathfinder.Status.UNREACHABLE);
        assert !small.shouldWiden(true, Pathfinder.Status.COMPLETE);
        assert !small.shouldWiden(true, Pathfinder.Status.CANCELLED);
        assert !full.shouldWiden(true, Pathfinder.Status.PARTIAL);
    }

    private static void checkThreatCache() {
        var mob = new MobThreat(4.5, 64.5, 0.5, 5.5, 40.0);
        int[] reads = {0};
        var threats = new AbstractList<MobThreat>() {
            @Override public MobThreat get(int i) { reads[0]++; return mob; }
            @Override public int size() { return 1; }
        };
        var costs = new KikoNavigator.ThreatCosts(threats);
        double expected = MobThreat.penaltyAt(List.of(mob), 4, 64, 0);
        for (int i = 0; i < 5; i++) {
            assert costs.at(4, 64, 0) == expected;
            assert costs.at(24, 64, 0) == 0.0;
        }
        assert reads[0] == 2;
        assert new KikoNavigator.ThreatCosts(List.of()).at(4, 64, 0) == 0.0;
    }

    private static void checkPathfindingAndWalkTool(Path memory) throws Exception {
        // 1. 平地 U 形墙体绕行（y=63 实体地面，y>=64 空气）
        WorldView wallWorld = (x, y, z) -> {
            if (y < 64) return Cell.SOLID;
            if (y <= 65 && x == 2 && z >= -2 && z <= 2) return Cell.SOLID;
            return Cell.PASSABLE;
        };
        var wallPlan = Pathfinder.findPath(wallWorld, new BlockPos(0, 64, 0), new BlockPos(5, 64, 0), 0);
        assert wallPlan.status() == Pathfinder.Status.COMPLETE;
        assert wallPlan.path().getFirst().equals(new BlockPos(0, 64, 0));
        assert wallPlan.path().getLast().equals(new BlockPos(5, 64, 0));
        assert wallPlan.path().stream().noneMatch(p -> p.getX() == 2 && p.getZ() >= -2 && p.getZ() <= 2);

        // 2. 1 格上跳：净空充足可通行，2 格低顶阻挡起跳
        WorldView stepWorld = (x, y, z) -> {
            if (x < 0 || x > 3 || z != 0) return Cell.SOLID;
            if (x <= 1) return y < 64 ? Cell.SOLID : Cell.PASSABLE;
            return y < 65 ? Cell.SOLID : Cell.PASSABLE;
        };
        var stepPlan = Pathfinder.findPath(stepWorld, new BlockPos(0, 64, 0), new BlockPos(3, 65, 0), 0);
        assert stepPlan.status() == Pathfinder.Status.COMPLETE && stepPlan.path().getLast().equals(new BlockPos(3, 65, 0));

        WorldView lowCeilingWorld = (x, y, z) -> {
            if (x == 1 && y == 66 && z == 0) return Cell.SOLID;
            return stepWorld.cell(x, y, z);
        };
        var ceilingBlocked = Pathfinder.findPath(lowCeilingWorld, new BlockPos(0, 64, 0), new BlockPos(3, 65, 0), 0);
        assert ceilingBlocked.status() == Pathfinder.Status.UNREACHABLE;

        // 2b. 半砖地面高度：下半砖（0.5）无法跳上完整方块（+1.5 高差），但可跳上下半砖（+1.0 高差）
        WorldView slabTooHigh = new WorldView() {
            @Override public Cell cell(int x, int y, int z) { return stepWorld.cell(x, y, z); }
            @Override public double floorHeight(int x, int y, int z) { return (x == 1 && y == 63 && z == 0) ? 0.5 : 1.0; }
        };
        assert Pathfinder.findPath(slabTooHigh, new BlockPos(1, 64, 0), new BlockPos(2, 65, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;
        WorldView slabToSlab = new WorldView() {
            @Override public Cell cell(int x, int y, int z) { return stepWorld.cell(x, y, z); }
            @Override public double floorHeight(int x, int y, int z) {
                return ((x == 1 && y == 63) || (x == 2 && y == 64)) && z == 0 ? 0.5 : 1.0;
            }
        };
        assert Pathfinder.findPath(slabToSlab, new BlockPos(1, 64, 0), new BlockPos(2, 65, 0), 0).status()
            == Pathfinder.Status.COMPLETE;

        // 3. 安全落差（3 格）与致命深坑（4 格）及水底缓冲落差（6 格）
        WorldView drop3 = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 3) return Cell.SOLID;
            if (x <= 1) return y < 64 ? Cell.SOLID : Cell.PASSABLE;
            return y < 61 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(drop3, new BlockPos(0, 64, 0), new BlockPos(3, 61, 0), 0).status()
            == Pathfinder.Status.COMPLETE;

        WorldView drop4 = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 3) return Cell.SOLID;
            if (x <= 1) return y < 64 ? Cell.SOLID : Cell.PASSABLE;
            return y < 60 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(drop4, new BlockPos(0, 64, 0), new BlockPos(3, 60, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        WorldView waterDrop6 = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 3) return Cell.SOLID;
            if (x <= 1) return y < 64 ? Cell.SOLID : Cell.PASSABLE;
            if (y < 58) return Cell.SOLID;
            if (y == 58) return Cell.WATER;
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(waterDrop6, new BlockPos(0, 64, 0), new BlockPos(3, 58, 0), 0).status()
            == Pathfinder.Status.COMPLETE;

        // 4. 危险方块规避（岩浆沟仅在 z=3 架设桥梁）
        WorldView lavaWorld = (x, y, z) -> {
            if (x == 2 && z != 3 && y == 63) return Cell.HAZARD;
            if (x == 2 && z != 3 && y == 64) return Cell.HAZARD;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var lavaPlan = Pathfinder.findPath(lavaWorld, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 0);
        assert lavaPlan.status() == Pathfinder.Status.COMPLETE;
        assert lavaPlan.path().stream().anyMatch(p -> p.getX() == 2 && p.getZ() == 3);
        assert lavaPlan.path().stream().noneMatch(p -> lavaWorld.cell(p.getX(), p.getY(), p.getZ()) == Cell.HAZARD);

        // 5. 禁止斜角穿墙与栅栏跨越
        WorldView cornerWorld = (x, y, z) -> {
            if (x < 0 || x > 1 || z < 0 || z > 1) return Cell.SOLID;
            if (y < 64) return Cell.SOLID;
            if ((x == 1 && z == 0) || (x == 0 && z == 1)) return Cell.SOLID;
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(cornerWorld, new BlockPos(0, 64, 0), new BlockPos(1, 64, 1), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        WorldView fenceWorld = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 2) return Cell.SOLID;
            if (y < 64) return Cell.SOLID;
            if (x == 1 && y == 64) return Cell.OBSTACLE;
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(fenceWorld, new BlockPos(0, 64, 0), new BlockPos(2, 64, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        // 6. 可徒手推开的木门与栅栏门（仅允许正交进出），闭合铁门（OBSTACLE）不可穿过
        WorldView doorWorld = (x, y, z) -> {
            if (y < 64) return Cell.SOLID;
            if (x == 2) {
                if (z == 0 && (y == 64 || y == 65)) return Cell.DOOR;
                return Cell.SOLID;
            }
            return Cell.PASSABLE;
        };
        var doorPlan = Pathfinder.findPath(doorWorld, new BlockPos(0, 64, 1), new BlockPos(4, 64, -1), 0);
        assert doorPlan.status() == Pathfinder.Status.COMPLETE;
        int doorIdx = doorPlan.path().indexOf(new BlockPos(2, 64, 0));
        assert doorIdx > 0 && doorIdx < doorPlan.path().size() - 1;
        // 门框前后必须沿正交方向踏入和离开，不能斜穿门角
        BlockPos beforeDoor = doorPlan.path().get(doorIdx - 1);
        BlockPos afterDoor = doorPlan.path().get(doorIdx + 1);
        assert Math.abs(beforeDoor.getX() - 2) + Math.abs(beforeDoor.getZ()) == 1;
        assert Math.abs(afterDoor.getX() - 2) + Math.abs(afterDoor.getZ()) == 1;

        // 6b. range > 0 时若目标在门内房间，必须推门进入室内而非隔着关着的门停在门外；防僵尸侧装门按轴向判定阻挡
        var doorRoomPlan = Pathfinder.findPath(doorWorld, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 3);
        assert doorRoomPlan.status() == Pathfinder.Status.COMPLETE;
        assert doorRoomPlan.path().getLast().getX() >= 3 : doorRoomPlan.path();

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var normalClosedEast = Blocks.OAK_DOOR.defaultBlockState()
            .setValue(DoorBlock.FACING, Direction.EAST)
            .setValue(DoorBlock.OPEN, false)
            .setValue(DoorBlock.HINGE, DoorHingeSide.LEFT);
        assert KikoNavigator.doorBlocksStep(normalClosedEast, 2, 0, 1, 0, 2, 0);
        var normalOpenEast = normalClosedEast.setValue(DoorBlock.OPEN, true);
        assert !KikoNavigator.doorBlocksStep(normalOpenEast, 2, 0, 1, 0, 2, 0);
        var sidewaysClear = Blocks.OAK_DOOR.defaultBlockState()
            .setValue(DoorBlock.FACING, Direction.NORTH)
            .setValue(DoorBlock.OPEN, false)
            .setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT);
        assert !KikoNavigator.doorBlocksStep(sidewaysClear, 2, 0, 1, 0, 2, 0);
        var sidewaysClosed = sidewaysClear.setValue(DoorBlock.OPEN, true);
        assert KikoNavigator.doorBlocksStep(sidewaysClosed, 2, 0, 1, 0, 2, 0);
        assert KikoNavigator.classifyBlock(EmptyBlockGetter.INSTANCE, new BlockPos(2, 64, 0), sidewaysClosed)
            == Cell.DOOR;

        WorldView gateWorld = (x, y, z) -> {
            if (y < 64) return Cell.SOLID;
            if (x == 2) {
                if (z == 0 && y == 64) return Cell.GATE;
                if (z == 0 && y == 65) return Cell.PASSABLE;
                return Cell.SOLID;
            }
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(gateWorld, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 0).status()
            == Pathfinder.Status.COMPLETE;

        WorldView ironDoorWorld = (x, y, z) -> {
            if (y < 64) return Cell.SOLID;
            if (x < 0 || x > 4 || z < -2 || z > 2) return Cell.SOLID;
            if (x == 2) {
                if (z == 0 && (y == 64 || y == 65)) return Cell.OBSTACLE;
                return Cell.SOLID;
            }
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(ironDoorWorld, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        // 7. 梯子攀爬登上高台与涉水横渡河道
        WorldView ladderWorld = (x, y, z) -> {
            if (z != 0) return Cell.SOLID;
            if (x == 0 && y < 64) return Cell.SOLID;
            if (x == 1 && y >= 64 && y <= 69) return Cell.CLIMBABLE;
            if (x == 1 && y < 64) return Cell.SOLID;
            if (x == 2 && y <= 69) return Cell.SOLID;
            if (x == 3 && y <= 69) return Cell.SOLID;
            if (x < 0 || x > 3) return Cell.SOLID;
            return Cell.PASSABLE;
        };
        var ladderPlan = Pathfinder.findPath(ladderWorld, new BlockPos(0, 64, 0), new BlockPos(3, 70, 0), 0);
        assert ladderPlan.status() == Pathfinder.Status.COMPLETE;
        assert ladderPlan.path().contains(new BlockPos(1, 66, 0)) && ladderPlan.path().getLast().equals(new BlockPos(3, 70, 0));

        WorldView riverWorld = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 7) return Cell.SOLID;
            if (x >= 2 && x <= 5) {
                if (y < 60) return Cell.SOLID;
                if (y <= 63) return Cell.WATER;
                return Cell.PASSABLE;
            }
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var riverPlan = Pathfinder.findPath(riverWorld, new BlockPos(0, 64, 0), new BlockPos(7, 64, 0), 0);
        assert riverPlan.status() == Pathfinder.Status.COMPLETE;
        assert riverPlan.path().stream().anyMatch(p -> p.getX() == 3 && p.getY() == 63);

        // 8. range > 0 时停靠在实体目标（如箱子）旁侧可达格
        WorldView chestWorld = (x, y, z) -> {
            if (y < 64) return Cell.SOLID;
            if (x == 5 && y == 64 && z == 0) return Cell.SOLID;
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(chestWorld, new BlockPos(0, 64, 0), new BlockPos(5, 64, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;
        var nearChest = Pathfinder.findPath(chestWorld, new BlockPos(0, 64, 0), new BlockPos(5, 64, 0), 1);
        assert nearChest.status() == Pathfinder.Status.COMPLETE;
        BlockPos stopPos = nearChest.path().getLast();
        assert !stopPos.equals(new BlockPos(5, 64, 0)) && stopPos.distSqr(new BlockPos(5, 64, 0)) <= 1.0;

        // 9. 节点预算耗尽与未加载区块边界返回 PARTIAL，封闭房间返回 UNREACHABLE
        WorldView flat = (x, y, z) -> y < 64 ? Cell.SOLID : Cell.PASSABLE;
        var partialBudget = Pathfinder.findPath(flat, new BlockPos(0, 64, 0), new BlockPos(30, 64, 0), 0, 12);
        assert partialBudget.status() == Pathfinder.Status.PARTIAL
            && partialBudget.path().getLast().getX() > 0;

        WorldView unloadedFrontier = (x, y, z) -> {
            if (x > 6) return Cell.UNLOADED;
            if (z < -1 || z > 1 || x < 0) return Cell.SOLID;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var partialUnloaded = Pathfinder.findPath(unloadedFrontier, new BlockPos(0, 64, 0), new BlockPos(20, 64, 0), 0);
        assert partialUnloaded.status() == Pathfinder.Status.PARTIAL
            && partialUnloaded.path().getLast().getX() == 6;

        WorldView sealedRoom = (x, y, z) -> {
            if (x < 0 || x > 3 || z < 0 || z > 3) return Cell.SOLID;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(sealedRoom, new BlockPos(1, 64, 1), new BlockPos(10, 64, 1), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        // 10. resolveStart 处理下半砖/土径及站在方块悬崖边缘的起点吸附
        assert Pathfinder.resolveStart(flat, 2.5, 63.5, 2.5).equals(new BlockPos(2, 64, 2));
        WorldView ledge = (x, y, z) -> {
            if (x == 2 && z == 2 && y == 63) return Cell.SOLID;
            return Cell.PASSABLE;
        };
        assert Pathfinder.resolveStart(ledge, 3.05, 64.0, 2.5).equals(new BlockPos(2, 64, 2));

        // 11. 跑酷跨坑（1～3 格水平跨坑、1 格上升跨坑、助跑道与头顶净空限制、内凹岩浆沟跨越）
        WorldView gap1 = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 4) return Cell.SOLID;
            if (x == 2) return Cell.PASSABLE;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var gap1Walk = Pathfinder.findPath(gap1, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 0, 500, true, false, 0L, null);
        assert gap1Walk.status() == Pathfinder.Status.COMPLETE
            && gap1Walk.path().contains(new BlockPos(1, 64, 0)) && gap1Walk.path().contains(new BlockPos(3, 64, 0));
        assert Pathfinder.isParkourStep(new BlockPos(1, 64, 0), new BlockPos(3, 64, 0));

        // 1 格深坑上方低矮顶棚阻挡跑酷跳跃
        WorldView gap1LowCeiling = (x, y, z) -> (x == 2 && y == 66 && z == 0) ? Cell.SOLID : gap1.cell(x, y, z);
        assert Pathfinder.findPath(gap1LowCeiling, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        // 上升 1 格跑酷要求允许疾跑且坑位上方 y+3 净空无遮挡
        WorldView gap1Ascend = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 4) return Cell.SOLID;
            if (x <= 1) return y < 64 ? Cell.SOLID : Cell.PASSABLE;
            if (x == 2) return Cell.PASSABLE;
            return y < 65 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(gap1Ascend, new BlockPos(0, 64, 0), new BlockPos(4, 65, 0), 0, 500, true, true, 0L, null).status()
            == Pathfinder.Status.COMPLETE;
        assert Pathfinder.findPath(gap1Ascend, new BlockPos(0, 64, 0), new BlockPos(4, 65, 0), 0, 500, true, false, 0L, null).status()
            == Pathfinder.Status.UNREACHABLE;

        // 2 格跨坑必须允许疾跑
        WorldView gap2 = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 5) return Cell.SOLID;
            if (x == 2 || x == 3) return Cell.PASSABLE;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(gap2, new BlockPos(0, 64, 0), new BlockPos(5, 64, 0), 0, 500, true, true, 0L, null).status()
            == Pathfinder.Status.COMPLETE;
        assert Pathfinder.findPath(gap2, new BlockPos(0, 64, 0), new BlockPos(5, 64, 0), 0, 500, true, false, 0L, null).status()
            == Pathfinder.Status.UNREACHABLE;

        // 3 格跨坑同时要求疾跑与起跳格后方至少 1 格实体助跑道
        WorldView gap3WithRunway = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 6) return Cell.SOLID;
            if (x >= 2 && x <= 4) return Cell.PASSABLE;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var gap3Plan = Pathfinder.findPath(gap3WithRunway, new BlockPos(0, 64, 0), new BlockPos(6, 64, 0), 0, 500, true, true, 0L, null);
        assert gap3Plan.status() == Pathfinder.Status.COMPLETE
            && gap3Plan.path().contains(new BlockPos(1, 64, 0)) && gap3Plan.path().contains(new BlockPos(5, 64, 0));

        WorldView gap3NoRunway = (x, y, z) -> {
            if (z != 0 || x < 1 || x > 6) return Cell.SOLID;
            if (x >= 2 && x <= 4) return Cell.PASSABLE;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(gap3NoRunway, new BlockPos(1, 64, 0), new BlockPos(6, 64, 0), 0, 500, true, true, 0L, null).status()
            == Pathfinder.Status.UNREACHABLE;

        // 4 格缺口在不放置方块的前提下不可跳过
        WorldView gap4 = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 7) return Cell.SOLID;
            if (x >= 2 && x <= 5) return Cell.PASSABLE;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(gap4, new BlockPos(0, 64, 0), new BlockPos(7, 64, 0), 0, 500, true, true, 0L, null).status()
            == Pathfinder.Status.UNREACHABLE;

        // 下沉 1 格的岩浆沟（y=63 岩浆，y>=64 空气）在无桥时可直接跑酷跃过
        WorldView recessedLava = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 4) return Cell.SOLID;
            if (x == 2 && y == 63) return Cell.HAZARD;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        assert Pathfinder.findPath(recessedLava, new BlockPos(0, 64, 0), new BlockPos(4, 64, 0), 0).status()
            == Pathfinder.Status.COMPLETE;

        // 12. 敌对生物威胁绕行：大幅绕开苦力怕，且出生在威胁圈内时优先远离
        var creeper = List.of(new MobThreat(6.5, 64.5, 0.5, 7.0, 75.0));
        WorldView creeperField = new WorldView() {
            @Override public Cell cell(int x, int y, int z) {
                return y < 64 ? Cell.SOLID : Cell.PASSABLE;
            }
            @Override public double extraCost(int x, int y, int z) {
                return MobThreat.penaltyAt(creeper, x, y, z);
            }
        };
        var evadePlan = Pathfinder.findPath(creeperField, new BlockPos(0, 64, 0), new BlockPos(13, 64, 0), 0);
        assert evadePlan.status() == Pathfinder.Status.COMPLETE;
        double minDistToCreeper = evadePlan.path().stream()
            .mapToDouble(p -> Math.hypot(p.getX() + 0.5 - 6.5, p.getZ() + 0.5 - 0.5))
            .min().orElse(0.0);
        assert minDistToCreeper >= 5.5 : "expected wide berth around creeper, got " + minDistToCreeper;

        var escapePlan = Pathfinder.findPath(creeperField, new BlockPos(4, 64, 0), new BlockPos(13, 64, 0), 0);
        assert escapePlan.status() == Pathfinder.Status.COMPLETE;
        assert escapePlan.path().stream().noneMatch(p -> p.getX() == 6 && p.getZ() == 0);

        // 13. 异步取消信号与 400 格长距离多段接力收敛
        var cancelledFlag = new AtomicBoolean(true);
        var cancelledPlan = Pathfinder.findPath(flat, new BlockPos(0, 64, 0), new BlockPos(100, 64, 0),
            0, 1000, true, true, 0L, cancelledFlag);
        assert cancelledPlan.status() == Pathfinder.Status.CANCELLED && cancelledPlan.expandedNodes() == 0;

        BlockPos cursorPos = new BlockPos(0, 64, 0);
        BlockPos longGoal = new BlockPos(400, 64, 0);
        int segCount = 0;
        while (segCount < 10) {
            var seg = Pathfinder.findPath(flat, cursorPos, longGoal, 0, 2000, true, true, 0L, null);
            assert seg.status() == Pathfinder.Status.PARTIAL || seg.status() == Pathfinder.Status.COMPLETE;
            segCount++;
            cursorPos = seg.path().getLast();
            if (seg.status() == Pathfinder.Status.COMPLETE) break;
        }
        assert cursorPos.equals(longGoal) && segCount >= 3;

        // 14. 多航点顺序规划（findRoute、parseStops、parseCommandStops）及 kiko_walk_to 参数校验
        WorldView openFieldWithPillar = (x, y, z) -> {
            if (x == 5 && z == 5 && y >= 64 && y <= 65) return Cell.SOLID;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var detourStops = List.of(
            new KikoNavigator.Stop(new BlockPos(5, 64, 8), 0),
            new KikoNavigator.Stop(new BlockPos(5, 64, 5), 2),
            new KikoNavigator.Stop(new BlockPos(12, 64, 0), 0)
        );
        var multiRoute = Pathfinder.findRoute(openFieldWithPillar, new BlockPos(0, 64, 0), detourStops);
        assert multiRoute.status() == Pathfinder.Status.COMPLETE;
        assert multiRoute.completedStops() == 3 && multiRoute.stopPathIndices().size() == 3;
        int idx0 = multiRoute.stopPathIndices().get(0);
        int idx1 = multiRoute.stopPathIndices().get(1);
        int idx2 = multiRoute.stopPathIndices().get(2);
        assert idx0 < idx1 && idx1 < idx2 && idx2 == multiRoute.path().size() - 1;
        assert multiRoute.path().get(idx0).equals(new BlockPos(5, 64, 8));
        BlockPos stop1Node = multiRoute.path().get(idx1);
        assert Pathfinder.inGoal(stop1Node.getX(), stop1Node.getY(), stop1Node.getZ(), 5, 64, 5, 2)
            && !stop1Node.equals(new BlockPos(5, 64, 5));
        assert multiRoute.path().get(idx2).equals(new BlockPos(12, 64, 0));

        // 第 3 个航点被墙体阻隔时，前两个航点仍按顺序完成部分规划
        WorldView walledThirdStop = (x, y, z) -> {
            if (x == 20 && y >= 64 && y <= 70) return Cell.SOLID;
            return y < 64 ? Cell.SOLID : Cell.PASSABLE;
        };
        var partialMulti = Pathfinder.findRoute(walledThirdStop, new BlockPos(0, 64, 0), List.of(
            new KikoNavigator.Stop(new BlockPos(6, 64, 4), 0),
            new KikoNavigator.Stop(new BlockPos(12, 64, -2), 1),
            new KikoNavigator.Stop(new BlockPos(25, 64, 0), 0)
        ));
        assert partialMulti.status() == Pathfinder.Status.PARTIAL
            && partialMulti.completedStops() == 2
            && partialMulti.stopPathIndices().size() == 2;

        var parsedMulti = KikoNavigator.parseStops(json(
            "{\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"range\":2,\"waypoints\":[{\"x\":4,\"y\":64,\"z\":0,\"range\":0},{\"x\":8,\"y\":64,\"z\":5,\"range\":-1}]}"));
        assert parsedMulti.error() == null && parsedMulti.stops().size() == 2
            && parsedMulti.stops().get(0).range() == 0
            && parsedMulti.stops().get(1).range() == 2;
        var parsedCmd = KikoNavigator.parseCommandStops(null, "10 64 0, 20 64 5 -> ~3 ~1 ~-2 @4");
        assert parsedCmd.error() == null && parsedCmd.stops().size() == 3
            && parsedCmd.stops().get(0).pos().equals(new BlockPos(10, 64, 0))
            && parsedCmd.stops().get(2).pos().equals(new BlockPos(3, 1, -2))
            && parsedCmd.stops().get(2).range() == 4 && !parsedCmd.particles();
        var visible = KikoNavigator.parseCommandStops(null, "10 64 0, 20 64 5 -> ~3 ~1 ~-2 @4 true ");
        assert visible.particles() && visible.stops().equals(parsedCmd.stops());
        var hidden = KikoNavigator.parseCommandStops(null, "10 64 0, 20 64 5 -> ~3 ~1 ~-2 4 false");
        assert hidden.equals(parsedCmd);
        assert KikoNavigator.parseCommandStops(null, "1 64 0 true").particles();
        assert KikoNavigator.parseCommandStops(null, "1 64 0 true, 2 64 0").error() != null;
        assert KikoNavigator.parseCommandStops(null, "1 64 0 true false").error() != null;
        assert KikoNavigator.parseCommandStops(null, "1 64 0 @17 true").error() != null;
        assert KikoNavigator.parseCommandStops(null, "1 64 0 on").error() != null;
        for (var travel : List.of(KikoNavigator.Travel.AUTO, KikoNavigator.Travel.WALK,
            KikoNavigator.Travel.FLY, KikoNavigator.Travel.fly(0), KikoNavigator.Travel.fly(7))) {
            var enabled = travel.withParticles(true);
            assert !travel.particles() && enabled.particles();
            assert enabled.mode() == travel.mode() && enabled.maxRockets() == travel.maxRockets();
            assert enabled.withParticles(false).equals(travel);
        }

        try (var subTools = new KikoTools(memory, AI, (name, input) -> Map.of(), false)) {
            assert subTools.definitions(null).stream().noneMatch(d -> d.get("name").getAsString().equals("kiko_walk_to"));
        }
        try (var primaryTools = new KikoTools(memory, AI, (name, input) -> {
            assert name.equals("kiko_walk_to");
            var parsed = KikoNavigator.parseStops(input);
            if (parsed.error() != null) return Map.of("error", parsed.error());
            return Map.of("status", "arrived",
                "range", parsed.stops().getLast().range(),
                "waypoints_total", parsed.stops().size());
        }, true)) {
            assert primaryTools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals("kiko_walk_to"));
            assert result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"\",\"x\":10,\"y\":64,\"z\":-5,\"range\":0,\"waypoints\":[]}")).get("status").getAsString().equals("arrived");
            assert result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"minecraft:overworld\",\"x\":10,\"y\":64,\"z\":-5,\"range\":16,\"waypoints\":[]}")).get("range").getAsInt() == 16;
            var routeJob = new KikoJob<>("p1", "按路线走", null);
            var multiCallRes = result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"range\":2,\"waypoints\":[{\"x\":5,\"y\":64,\"z\":0,\"range\":0},{\"x\":10,\"y\":64,\"z\":8,\"range\":1},{\"x\":20,\"y\":64,\"z\":8,\"range\":-1}]}",
                routeJob));
            assert multiCallRes.get("waypoints_total").getAsInt() == 3 && multiCallRes.get("range").getAsInt() == 2;
            assert routeJob.activity.contains("按顺序寻路经过 3 个节点 → (20, 64, 8)") : routeJob.activity;
            assert result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"\",\"x\":10,\"y\":64,\"z\":-5,\"range\":-1,\"waypoints\":[]}")).has("error");
            assert result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"\",\"x\":10,\"y\":64,\"z\":-5,\"range\":17,\"waypoints\":[]}")).has("error");
            assert result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"\",\"x\":10.5,\"y\":64,\"z\":-5,\"range\":1,\"waypoints\":[]}")).has("error");
            assert result(primaryTools.call("kiko_walk_to",
                "{\"dimension\":\"\",\"x\":0,\"y\":0,\"z\":0,\"range\":1,\"waypoints\":[{\"x\":5,\"y\":64,\"z\":0,\"range\":17}]}"))
                .has("error");
        }

        // 15. 回归保护：蜂蜜块地面禁止 +1Y 起跳；全淹没水下长隧道受 MAX_SUBMERGED_STEPS 限制防溺水
        WorldView honeyStep = new WorldView() {
            @Override public Cell cell(int x, int y, int z) {
                if (z != 0 || x < 0 || x > 2) return Cell.SOLID;
                if (x <= 1) return y < 64 ? Cell.SOLID : Cell.PASSABLE;
                return y < 65 ? Cell.SOLID : Cell.PASSABLE;
            }
            @Override public boolean canJumpOneBlockFromFloor(int x, int y, int z) {
                return !(x == 1 && y == 63 && z == 0);
            }
        };
        assert Pathfinder.findPath(honeyStep, new BlockPos(0, 64, 0), new BlockPos(2, 65, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;

        WorldView longSubmergedTunnel = (x, y, z) -> {
            if (z != 0 || x < 0 || x > 20 || y < 63 || y > 65) return Cell.SOLID;
            if (y == 63) return Cell.SOLID;
            if (x >= 1 && x <= 19) return Cell.WATER;
            return Cell.PASSABLE;
        };
        assert Pathfinder.findPath(longSubmergedTunnel, new BlockPos(0, 64, 0), new BlockPos(20, 64, 0), 0).status()
            == Pathfinder.Status.UNREACHABLE;
    }
}
