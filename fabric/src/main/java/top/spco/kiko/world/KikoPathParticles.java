package top.spco.kiko.world;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.List;

/** 路线和搜索过程共用一个发包预算。没有独立的播放任务，导航结束后不再发包。 */
final class KikoPathParticles {
    static final int INTERVAL = 4;
    static final int MAX_POINTS = 128;
    private static final int VIEW_DISTANCE = 128;
    private static final DustParticleOptions WALK = new DustParticleOptions(0x2DF4CF, 1.05F);
    private static final DustParticleOptions FLY = new DustParticleOptions(0xFFCF45, 1.25F);
    private static final DustParticleOptions PROBE = new DustParticleOptions(0x50AAFF, .85F);
    private static final DustParticleOptions BLOCKED = new DustParticleOptions(0xFF514D, .95F);
    private static final DustParticleOptions RETURN = new DustParticleOptions(0xD980FF, 1.25F);
    private final Vec3 origin;
    private final boolean flying;
    private final List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(MAX_POINTS);
    private Vec3 last;
    private int routePoints;

    /** 只为开启显示的行程创建。按实际扩展顺序分批画点，搜索量大时均匀抽稀。 */
    static final class Search {
        private static final int PER_FRAME = 24;
        private static final int CAPACITY = PER_FRAME * 4;
        private record Sample(Vec3 point, boolean blocked) {}
        private final List<Sample> samples = new ArrayList<>(CAPACITY);
        private int stride = 1, seen, cursor;

        void clear() {
            samples.clear();
            stride = 1;
            cursor = seen = 0;
        }

        void visit(Vec3 point, boolean blocked) {
            if (seen++ % stride != 0) return;
            if (samples.size() == CAPACITY) {
                for (int i = 0; i < CAPACITY / 2; i++) samples.set(i, samples.get(i * 2));
                samples.subList(CAPACITY / 2, CAPACITY).clear();
                stride *= 2;
                cursor = (cursor + 1) / 2;
            }
            samples.add(new Sample(point, blocked));
        }

        boolean pending() { return cursor < samples.size(); }

        void plot(KikoPathParticles line) {
            int end = Math.min(samples.size(), cursor + PER_FRAME);
            while (cursor < end && !line.full()) {
                var sample = samples.get(cursor++);
                line.dot(sample.point, sample.blocked ? BLOCKED : PROBE);
            }
        }
    }

    KikoPathParticles(Vec3 origin, boolean flying) {
        this.origin = origin;
        last = origin;
        this.flying = flying;
    }

    boolean full() {
        return packets.size() >= MAX_POINTS;
    }

    private void dot(Vec3 p, DustParticleOptions color) {
        packets.add(new ClientboundLevelParticlesPacket(color, true, false,
            p.x, p.y + .18, p.z, 0, 0, 0, 0, 1));
    }

    void to(Vec3 end) {
        segment(end, flying ? FLY : WALK);
    }

    void backtrack(Vec3 end) {
        segment(end, RETURN);
    }

    private void segment(Vec3 end, DustParticleOptions color) {
        Vec3 start = last;
        double distance = start.distanceTo(end);
        if (distance < .05 || full()) return;
        // 近处保持密集，远处保留折点，让较长的航线也能放进同一个粒子包。
        double spacing = !flying ? .275 : routePoints < 24 ? .575 : routePoints < 48 ? 1.2 : 2.5;
        int count = (int) Math.ceil(distance / spacing);
        for (int i = 1; i <= count && !full(); i++) {
            last = start.lerp(end, (double) i / count);
            dot(last, color);
            routePoints++;
        }
    }

    void step(Vec3 end, boolean jump) {
        var start = last;
        if (jump) {
            var mid = start.lerp(end, .5);
            to(new Vec3(mid.x, Math.max(start.y, end.y) + 1, mid.z));
        } else if (end.y > start.y + .5) {
            to(new Vec3(start.x, end.y, start.z));
        } else if (start.y > end.y + .5) {
            to(new Vec3(end.x, start.y, end.z));
        }
        to(end);
    }

    ClientboundBundlePacket bundle() {
        return new ClientboundBundlePacket(packets);
    }

    void send(ServerLevel level) {
        if (packets.isEmpty()) return;
        ClientboundBundlePacket packet = null;
        for (var viewer : level.players()) {
            if (viewer instanceof KikoPlayer || viewer.distanceToSqr(origin) > VIEW_DISTANCE * VIEW_DISTANCE) continue;
            if (packet == null) packet = bundle();
            viewer.connection.send(packet);
        }
    }
}
