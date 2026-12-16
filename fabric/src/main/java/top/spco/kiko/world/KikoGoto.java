package top.spco.kiko.world;

import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.world.KikoNavigator.Stop;
import top.spco.kiko.world.KikoNavigator.Travel;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 管理员的混合路线。全程共用一次实体控制权，落地后按原有步行规则确认每个节点。 */
final class KikoGoto {
    private static KikoGoto current;
    private final CommandSourceStack source;
    private final KikoPlayer actor;
    private final ServerLevel level;
    private final List<Stop> stops;
    private final Travel travel;
    private final int startedAt;
    private final CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
    private CompletableFuture<?> pending;
    private boolean flying, finishingOnFoot;
    private int index, boosts, steps, evades;

    private KikoGoto(CommandSourceStack source, KikoPlayer actor, List<Stop> stops, Travel travel) {
        this.source = source;
        this.actor = actor;
        this.level = actor.level();
        this.stops = stops;
        this.travel = travel;
        startedAt = source.getServer().getTickCount();
    }

    static Object start(CommandSourceStack source, KikoPlayer actor, List<Stop> stops, Travel travel) {
        // 纯步行沿用原有的多节点预寻路与距离校验。
        if (travel.mode() == Travel.Mode.WALK || (travel.mode() == Travel.Mode.AUTO
            && (!KikoElytra.equipped(actor) || !hasFlightLeg(actor, stops, travel)))) {
            return KikoNavigator.startWalk(actor, stops, travel.particles());
        }
        String error = KikoNavigator.validateRouteParams(actor, stops, false);
        if (error != null) return Map.of("error", error);
        var route = new KikoGoto(source, actor, stops, travel);
        route.advance();
        if (route.result.isDone()) return route.result.join();
        current = route;
        return route.result;
    }

    private static boolean hasFlightLeg(KikoPlayer actor, List<Stop> stops, Travel travel) {
        Vec3 from = actor.position();
        for (Stop stop : stops) {
            var target = Vec3.atBottomCenterOf(stop.pos());
            if (travel.useWings(target.subtract(from).horizontalDistance(), actor.isFallFlying())) return true;
            from = target;
        }
        return false;
    }

    static boolean active() {
        return current != null;
    }

    static boolean cancel(String reason) {
        var route = current;
        if (route == null) return false;
        if (route.flying) KikoElytra.cancel(route.actor);
        else KikoNavigator.cancel(route.actor);
        route.finish("interrupted", reason);
        return true;
    }

    /** 等上个动作在主线程彻底退出，再开始下一步，避免在完成回调中重入导航器。 */
    static void tick(MinecraftServer server) {
        var route = current;
        if (route == null) return;
        if (KikoPlayer.online(server) != route.actor || !route.actor.isAlive() || route.actor.level() != route.level) {
            cancel("麦泽离线、死亡或已切换维度。");
            return;
        }
        if (!route.pending.isDone()) return;
        try {
            route.advance();
        } catch (RuntimeException failure) {
            LogUtils.getLogger().warn("麦泽移动中断", failure);
            cancel("移动异常，请核对实际位置。");
        }
    }

    private Object begin(Stop stop) {
        var delta = Vec3.atBottomCenterOf(stop.pos()).subtract(actor.position());
        flying = !finishingOnFoot && travel.useWings(delta.horizontalDistance(), actor.isFallFlying())
            && (!actor.onGround() || delta.length() > stop.range());
        if (flying) {
            Object flight = KikoElytra.start(source, actor, stop.pos(), travel.maxRockets() - boosts, travel.particles());
            if (!(flight instanceof Map<?, ?> map && map.containsKey("error"))
                || travel.mode() == Travel.Mode.FLY || actor.isFallFlying()) return flight;
            // 自动模式只有起飞前检查失败才回退，取消、中断和远处备降都不能触发新行程。
            flying = false;
        }
        return KikoNavigator.startWalk(actor, List.of(stop), travel.particles());
    }

    private void advance() {
        while (index < stops.size()) {
            var stop = stops.get(index);
            Object action = pending == null ? begin(stop) : pending.join();
            pending = null;
            if (action instanceof CompletableFuture<?> future) {
                pending = future;
                return;
            }
            if (!(action instanceof Map<?, ?> out)) {
                finish("interrupted", "没有收到移动结果。");
                return;
            }
            String status = String.valueOf(out.get("status"));
            boolean arrived = "arrived".equals(status);
            if (flying) {
                if (out.get("boosts") instanceof Number count) boosts += count.intValue();
                // 搜索起飞点是异步的。仅自动模式、尚未起飞且仍在地面时保留步行回退。
                if (travel.mode() == Travel.Mode.AUTO && Boolean.TRUE.equals(out.get("no_launch_site"))
                    && actor.onGround() && !actor.isInLiquid()) {
                    finishingOnFoot = true;
                    continue;
                }
                // 鞘翅的着陆范围比精确 goto 宽。仅在已落地且距目标不远时步行补足。
                if (Boolean.TRUE.equals(out.get("on_ground")) && (arrived || ("landed".equals(status)
                    && actor.position().distanceTo(Vec3.atBottomCenterOf(stop.pos())) <= 24))) {
                    finishingOnFoot = true;
                    continue;
                }
            } else if (arrived) {
                if (out.get("steps") instanceof Number n) steps += n.intValue();
                if (out.get("mob_evades") instanceof Number n) evades += n.intValue();
                index++;
                finishingOnFoot = false;
                continue;
            }
            Object reason = out.containsKey("error") ? out.get("error") : out.get("reason");
            finish("interrupted".equals(status) ? status : "failed",
                (stops.size() > 1 ? "第 " + (index + 1) + " 个节点：" : "") + (reason == null ? "未能抵达。" : reason));
            return;
        }
        finish("arrived", "");
    }

    private void finish(String status, String reason) {
        if (current == this) current = null;
        if ("arrived".equals(status)) {
            result.complete(Map.of("status", status, "ticks", source.getServer().getTickCount() - startedAt,
                "steps", steps, "mob_evades", evades, "boosts", boosts));
        } else {
            result.complete(Map.of("status", status, "error", reason, "reason", reason));
        }
    }
}
