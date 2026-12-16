package top.spco.kiko.world;

import top.spco.kiko.KikoMessages;
import top.spco.kiko.KikoPlayer;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 麦泽、工作分身与 Carpet 假人统一寻路导航门面：负责解析单点或多途经点参数、管理活动行程生命周期、
 * 响应管理员 `/kiko goto` 指令与每刻状态推进，并向外部调用方暴露寻路核心类型。
 */
public final class KikoNavigator {
    public static final int MAX_RANGE = 16;
    public static final int MAX_ROUTE_STOPS = 64;
    public static final int MAX_STRAIGHT_DISTANCE = 2048;
    public static final int MAX_TOTAL_ROUTE_DISTANCE = 8192;
    private static final Pattern ROUTE_PARTICLES = Pattern.compile("\\s+(true|false)$");

    /**
     * 寻路途经站点（目标方块坐标与允许驻足球形半径）。
     */
    public record Stop(BlockPos pos, int range) {}

    /** 管理员移动方式，火箭预算在整条路线中共享。 */
    public record Travel(Mode mode, int maxRockets, boolean particles) {
        public enum Mode { AUTO, WALK, FLY }
        public static final Travel AUTO = new Travel(Mode.AUTO, Integer.MAX_VALUE);
        public static final Travel WALK = new Travel(Mode.WALK, 0);
        public static final Travel FLY = fly(Integer.MAX_VALUE);

        public Travel(Mode mode, int maxRockets) {
            this(mode, maxRockets, false);
        }

        public Travel withParticles(boolean show) {
            return new Travel(mode, maxRockets, show);
        }

        public static Travel fly(int maxRockets) {
            return new Travel(Mode.FLY, maxRockets);
        }

        boolean useWings(double horizontal, boolean gliding) {
            return mode == Mode.FLY || (mode == Mode.AUTO && (gliding || horizontal >= 32));
        }
    }

    /**
     * 路线参数解析结果。
     */
    public record ParsedRoute(List<Stop> stops, String error, boolean particles) {
        public ParsedRoute(List<Stop> stops, String error) {
            this(stops, error, false);
        }
    }

    /**
     * 实体底层移动控制驱动接口。
     */
    public interface Driver {
        void apply(float forward, float strafe, float yaw, float pitch, boolean jump, boolean sprint, boolean sneak);
        void stop();
    }

    /**
     * 寻路网格方块通行性分类枚举。
     */
    public enum Cell {
        UNLOADED,
        PASSABLE,
        SOLID,
        OBSTACLE,
        DOOR,
        GATE,
        WATER,
        CLIMBABLE,
        HAZARD
    }

    /**
     * 敌对生物威胁球体模型。
     */
    public record MobThreat(double x, double y, double z, double radius, double penalty) {
        public static final double MELEE_CORE_RADIUS = 2.0;
        public static final double MELEE_CORE_PENALTY = 120.0;

        public static double penaltyAt(List<MobThreat> threats, int x, int y, int z) {
            return KikoWorldSnapshot.penaltyAt(threats, x, y, z);
        }
    }

    /**
     * 兼容调用方的寻路地形视图函数式接口。
     */
    @FunctionalInterface
    public interface WorldView extends KikoPathfinder.WorldView {}

    /**
     * 继承 {@link KikoPathfinder} 全部公开嵌套类型、常量与静态寻路方法的门面别名类。
     */
    public static final class Pathfinder extends KikoPathfinder {
        private Pathfinder() {}
    }

    /**
     * 快照区块采样窗口。
     */
    record SnapshotWindow(int centerCx, int centerCz, int radius) {
        static SnapshotWindow around(BlockPos origin, BlockPos goal, boolean fullSize) {
            return KikoWorldSnapshot.aroundWindow(origin, goal, fullSize);
        }

        boolean shouldWiden(boolean touchedEdge, KikoPathfinder.Status status) {
            return KikoWorldSnapshot.shouldWidenWindow(radius, touchedEdge, status);
        }

        boolean containsChunk(int cx, int cz) {
            return Math.abs(cx - centerCx) <= radius && Math.abs(cz - centerCz) <= radius;
        }
    }

    /**
     * 带缓存的敌对生物威胁代价查询器。
     */
    static final class ThreatCosts extends KikoWorldSnapshot.ThreatCosts {
        ThreatCosts(List<MobThreat> threats) {
            super(threats);
        }
    }

    private static KikoNavigationWalk active;
    private static final Map<KikoPlayer, KikoNavigationWalk> WORKER_WALKS = new HashMap<>();
    private static final Map<ServerPlayer, KikoNavigationWalk> EXTERNAL_WALKS = new HashMap<>();

    private KikoNavigator() {}

    private static Driver kikoDriver(KikoPlayer kiko) {
        return new Driver() {
            @Override
            public void apply(float forward, float strafe, float yaw, float pitch, boolean jump, boolean sprint, boolean sneak) {
                kiko.applyNavigationInput(forward, strafe, yaw, pitch, jump, sprint, sneak);
            }

            @Override
            public void stop() {
                kiko.stopNavigationInput();
            }
        };
    }

    public static Direction doorBlockedFace(BlockState state) {
        return KikoPathfinder.doorBlockedFace(state);
    }

    public static boolean doorBlocksStep(BlockState doorState, int doorX, int doorZ,
                                         int fromX, int fromZ, int toX, int toZ) {
        return KikoPathfinder.doorBlocksStep(doorState, doorX, doorZ, fromX, fromZ, toX, toZ);
    }

    public static Cell classifyBlock(BlockGetter level, BlockPos pos, BlockState state) {
        return KikoWorldSnapshot.classifyBlock(level, pos, state);
    }

    /**
     * 解析工具 JSON 参数中的单终点或多途经点列表（严格拒绝小数坐标）。
     */
    public static ParsedRoute parseStops(JsonObject args) {
        if (args == null) return new ParsedRoute(List.of(), "缺少寻路参数。");
        int defaultRange = 0;
        if (args.has("range") && !args.get("range").isJsonNull()) {
            Integer parsedRange = KikoWorldJson.intArg(args, "range");
            if (parsedRange == null || parsedRange < 0 || parsedRange > MAX_RANGE) {
                return new ParsedRoute(List.of(), "range 必须在 0 到 " + MAX_RANGE + " 之间。");
            }
            defaultRange = parsedRange;
        }
        if (args.has("waypoints") && args.get("waypoints") instanceof JsonArray arr && !arr.isEmpty()) {
            if (arr.size() > MAX_ROUTE_STOPS) {
                return new ParsedRoute(List.of(), "单次最多提交 " + MAX_ROUTE_STOPS + " 个寻路节点。");
            }
            var stops = new ArrayList<Stop>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                if (!(el instanceof JsonObject wp)) {
                    return new ParsedRoute(List.of(), "第 " + (i + 1) + " 个节点缺少有效的整数坐标 x、y、z。");
                }
                Integer x = KikoWorldJson.intArg(wp, "x");
                Integer y = KikoWorldJson.intArg(wp, "y");
                Integer z = KikoWorldJson.intArg(wp, "z");
                if (x == null || y == null || z == null) {
                    return new ParsedRoute(List.of(), "第 " + (i + 1) + " 个节点缺少有效的整数坐标 x、y、z。");
                }
                int r = -1;
                if (wp.has("range") && !wp.get("range").isJsonNull()) {
                    Integer wpRange = KikoWorldJson.intArg(wp, "range");
                    if (wpRange == null) {
                        return new ParsedRoute(List.of(), "第 " + (i + 1) + " 个节点的 range 必须在 -1 到 " + MAX_RANGE + " 之间。");
                    }
                    r = wpRange;
                }
                if (r == -1) r = defaultRange;
                if (r < 0 || r > MAX_RANGE) {
                    return new ParsedRoute(List.of(), "第 " + (i + 1) + " 个节点的 range 必须在 -1 到 " + MAX_RANGE + " 之间。");
                }
                stops.add(new Stop(new BlockPos(x, y, z), r));
            }
            return new ParsedRoute(List.copyOf(stops), null);
        }
        Integer gx = KikoWorldJson.intArg(args, "x");
        Integer gy = KikoWorldJson.intArg(args, "y");
        Integer gz = KikoWorldJson.intArg(args, "z");
        if (gx == null || gy == null || gz == null) {
            return new ParsedRoute(List.of(), "目标缺少有效的整数坐标 x、y、z。");
        }
        return new ParsedRoute(List.of(new Stop(new BlockPos(gx, gy, gz), defaultRange)), null);
    }

    /**
     * 解析管理员聊天指令中的多节点路线字符串（支持 `~` 相对坐标及 `@range` 驻足半径后缀）。
     */
    public static ParsedRoute parseCommandStops(CommandSourceStack source, String raw) {
        if (raw == null || raw.isBlank()) {
            return new ParsedRoute(List.of(), "请提供至少 1 个节点坐标，格式如：10 64 0, 25 64 0, 25 64 18 @2");
        }
        // route/path 的 greedyString 会一起读入末尾开关。先取出它，保留最后一个节点的 @range。
        String route = raw.strip();
        var suffix = ROUTE_PARTICLES.matcher(route);
        boolean particles = false;
        if (suffix.find()) {
            particles = Boolean.parseBoolean(suffix.group(1));
            route = route.substring(0, suffix.start());
        }
        String[] parts = route.split("(?:,|;|->|→)+");
        var stops = new ArrayList<Stop>();
        Vec3 base = source != null ? source.getPosition() : Vec3.ZERO;
        for (String part : parts) {
            String seg = part.strip();
            if (seg.isEmpty()) continue;
            if (stops.size() >= MAX_ROUTE_STOPS) {
                return new ParsedRoute(List.of(), "单次最多提交 " + MAX_ROUTE_STOPS + " 个寻路节点。");
            }
            String[] tokens = seg.split("\\s+");
            if (tokens.length < 3 || tokens.length > 4) {
                return new ParsedRoute(List.of(), "第 " + (stops.size() + 1) + " 个节点格式有误（「" + seg + "」），应为 x y z [range]。");
            }
            Integer x = parseCoordToken(tokens[0], Mth.floor(base.x));
            Integer y = parseCoordToken(tokens[1], Mth.floor(base.y));
            Integer z = parseCoordToken(tokens[2], Mth.floor(base.z));
            if (x == null || y == null || z == null) {
                return new ParsedRoute(List.of(), "第 " + (stops.size() + 1) + " 个节点坐标不是有效整数（「" + seg + "」）。");
            }
            int range = 0;
            if (tokens.length == 4) {
                String rTok = tokens[3].startsWith("@") ? tokens[3].substring(1) : tokens[3];
                try {
                    range = Integer.parseInt(rTok);
                } catch (NumberFormatException badRange) {
                    return new ParsedRoute(List.of(), "第 " + (stops.size() + 1) + " 个节点的 range 不是有效整数（「" + tokens[3] + "」）。");
                }
                if (range < 0 || range > MAX_RANGE) {
                    return new ParsedRoute(List.of(), "第 " + (stops.size() + 1) + " 个节点的 range 必须在 0 到 " + MAX_RANGE + " 之间。");
                }
            }
            stops.add(new Stop(new BlockPos(x, y, z), range));
        }
        if (stops.isEmpty()) {
            return new ParsedRoute(List.of(), "请提供至少 1 个节点坐标。");
        }
        return new ParsedRoute(List.copyOf(stops), null, particles);
    }

    private static Integer parseCoordToken(String token, int baseCoord) {
        if (token.startsWith("~")) {
            if (token.length() == 1) return baseCoord;
            try {
                return baseCoord + Integer.parseInt(token.substring(1));
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    public static Object walkTo(CommandSourceStack source, JsonObject args) {
        return walkTo(source, KikoPlayer.online(source.getServer()), args);
    }

    /**
     * AI 工具 {@code kiko_walk_to} 入口：校验维度与路线参数后启动麦泽或工作分身寻路。
     */
    public static Object walkTo(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (kiko == null || kiko.isDeadOrDying()) {
            return Map.of("error", "麦泽尚未就位。");
        }
        String dimension = KikoWorldJson.stringArg(args, "dimension", "");
        ServerLevel level = kiko.level();
        if (!dimension.isBlank()) {
            var dimId = Identifier.tryParse(dimension);
            level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }
        if (level != kiko.level()) {
            return Map.of("error", "目标不在麦泽当前所在维度。");
        }
        ParsedRoute parsed = parseStops(args);
        if (parsed.error() != null) return Map.of("error", parsed.error());
        KikoBlockInteract.cancel(kiko);
        KikoVillagers.cancel(kiko);
        return startWalk(kiko, parsed.stops(), false);
    }

    public static int walkToCommand(CommandSourceStack source, BlockPos goal, int range) {
        return walkToCommand(source, goal, range, () -> {});
    }

    public static int walkToCommand(CommandSourceStack source, BlockPos goal, int range, Runnable onComplete) {
        return walkRouteCommand(source, List.of(new Stop(goal, range)), onComplete);
    }

    /**
     * 管理员 `/kiko goto` 路线命令入口，附带聊天面板状态提示与结束回调。
     */
    public static int walkRouteCommand(CommandSourceStack source, List<Stop> stops, Runnable onComplete) {
        return gotoRouteCommand(source, stops, Travel.WALK, onComplete);
    }

    public static int gotoRouteCommand(CommandSourceStack source, List<Stop> stops, Travel travel, Runnable onComplete) {
        Runnable done = onComplete == null ? () -> {} : onComplete;
        var server = source.getServer();
        var kiko = KikoPlayer.online(server);
        if (kiko == null || kiko.isDeadOrDying()) {
            KikoMessages.send(source, KikoMessages.error("麦泽尚未就位。"));
            done.run();
            return 0;
        }
        if (source.getEntity() != null && source.getLevel() != kiko.level()) {
            KikoMessages.send(source, KikoMessages.error("麦泽当前在 " + kiko.level().dimension().identifier() + "，与你所在维度不同。"));
            done.run();
            return 0;
        }
        if (stops == null || stops.isEmpty()) {
            KikoMessages.send(source, KikoMessages.error("请提供至少 1 个寻路节点。"));
            done.run();
            return 0;
        }
        Stop finalStop = stops.getLast();
        BlockPos goal = finalStop.pos();
        int range = finalStop.range();
        boolean multi = stops.size() > 1;
        String coordText = String.format(Locale.ROOT, "(%d, %d, %d)", goal.getX(), goal.getY(), goal.getZ());
        String routeDesc = multi ? "共 " + stops.size() + " 个节点，终点 " + coordText : coordText;
        KikoBlockInteract.cancel(kiko);
        KikoVillagers.cancel(kiko);
        KikoGoto.cancel("新的寻路任务取代了当前行程。");
        cancelActive("interrupted", "新的寻路任务取代了当前行程。");
        Object started = KikoGoto.start(source, kiko, stops, travel);
        if (started instanceof Map<?, ?> immediate) {
            Object err = immediate.get("error");
            if (err != null) {
                KikoMessages.send(source, KikoMessages.error(err.toString()));
                done.run();
                return 0;
            }
            KikoMessages.send(source, KikoMessages.info("麦泽已在目标位置 ")
                .append(KikoMessages.styled(routeDesc, KikoMessages.SKY))
                .append(KikoMessages.styled("。", KikoMessages.TEXT)));
            done.run();
            return 1;
        }
        String action = KikoElytra.travelAction(kiko);
        KikoMessages.send(source, KikoMessages.info(multi ? "首段" + action + "，" : "开始" + action + "前往 ")
            .append(KikoMessages.styled(routeDesc, KikoMessages.SKY))
            .append(KikoMessages.styled(!multi && range > 0 ? "（半径 " + range + " 格内）  " : "  ", KikoMessages.MUTED))
            .append(KikoMessages.runBadge("停止寻路", "/kiko goto stop", KikoMessages.CORAL,
                "停止麦泽当前寻路 (/kiko goto stop)")));

        var requesterId = source.getPlayer() != null ? source.getPlayer().getUUID() : null;
        if (started instanceof CompletableFuture<?> pending) {
            pending.whenComplete((outcome, failure) -> {
                try {
                    if (!(outcome instanceof Map<?, ?> map)) return;
                    Runnable notify = () -> {
                        String status = String.valueOf(map.get("status"));
                        String reason = map.get("reason") != null ? map.get("reason").toString() : "";
                        if (status.equals("interrupted") && reason.startsWith("已通过命令停止")) return;
                        var targetSource = requesterId == null ? source
                            : server.getPlayerList().getPlayer(requesterId) instanceof ServerPlayer online
                                ? online.createCommandSourceStack() : null;
                        if (targetSource == null) return;
                        if (status.equals("arrived")) {
                            int ticks = map.get("ticks") instanceof Number n ? n.intValue() : 0;
                            int steps = map.get("steps") instanceof Number n ? n.intValue() : 0;
                            int evades = map.get("mob_evades") instanceof Number n ? n.intValue() : 0;
                            int boosts = map.get("boosts") instanceof Number n ? n.intValue() : 0;
                            String meta = String.format(Locale.ROOT,
                                "（%s用时 %.1f 秒，%d 步%s%s）",
                                multi ? "途经 " + stops.size() + " 个节点，" : "",
                                ticks / 20.0, steps,
                                map.containsKey("boosts") ? "，烟花助推 " + boosts + " 次" : "",
                                evades > 0 ? "，避怪 " + evades + " 次" : "");
                            KikoMessages.send(targetSource, KikoMessages.success("已抵达 ")
                                .append(KikoMessages.styled(coordText, KikoMessages.SKY))
                                .append(KikoMessages.styled(" " + meta, KikoMessages.MUTED)));
                        } else if (status.equals("interrupted")) {
                            KikoMessages.send(targetSource, KikoMessages.warn("寻路已中断" + (reason.isEmpty() ? "。" : "：" + reason)));
                        } else {
                            String dist = map.get("distance_to_goal") != null ? "（当前距终点约 " + map.get("distance_to_goal") + " 格）" : "";
                            KikoMessages.send(targetSource, KikoMessages.error(
                                "未能抵达 " + coordText + "：" + reason + dist));
                        }
                    };
                    if (server.isSameThread()) notify.run();
                    else server.execute(notify);
                } finally {
                    done.run();
                }
            });
        } else {
            done.run();
        }
        return 1;
    }

    public static boolean hasActiveWalk() {
        return active != null;
    }

    public static boolean hasActiveCommand() {
        return active != null || KikoGoto.active();
    }

    public static int stopCommand(CommandSourceStack source) {
        if (KikoGoto.cancel("已通过命令停止寻路。")) {
            KikoMessages.send(source, KikoMessages.success("已停止麦泽的移动和后续烟花助推。"));
            return 1;
        }
        if (active == null) {
            KikoMessages.send(source, KikoMessages.info("麦泽当前没有正在进行的寻路。"));
            return 0;
        }
        cancelActive("interrupted", "已通过命令停止寻路。");
        KikoMessages.send(source, KikoMessages.success("已停止麦泽的寻路。"));
        return 1;
    }

    static Object startWalk(KikoPlayer kiko, BlockPos goal, int range) {
        return startWalk(kiko, List.of(new Stop(goal, range)), false);
    }

    static Object startWalk(KikoPlayer kiko, List<Stop> stops, boolean particles) {
        if (KikoElytra.active(kiko)) return Map.of("error", "鞘翅飞行中，请先等麦泽着陆。");
        return startKikoWalk(kiko, stops, particles);
    }

    /** 飞行任务内部的起飞点转移，其他工具仍受飞行互斥保护。 */
    static Object walkToLaunch(KikoPlayer kiko, BlockPos pos, boolean particles) {
        if (!KikoElytra.active(kiko)) return Map.of("error", "起飞任务已结束。");
        return startKikoWalk(kiko, List.of(new Stop(pos, 0)), particles);
    }

    private static Object startKikoWalk(KikoPlayer kiko, List<Stop> stops, boolean particles) {
        String err = validateRouteParams(kiko, stops);
        if (err != null) return Map.of("error", err);

        if (kiko.isWorker()) {
            var prev = WORKER_WALKS.remove(kiko);
            if (prev != null) prev.finish("interrupted", "新的寻路任务取代了当前行程。");
        } else {
            cancelActive("interrupted", "新的寻路任务取代了当前行程。");
        }

        return launchActorWalk(kiko, kikoDriver(kiko), stops, particles, walk -> {
            if (kiko.isWorker()) {
                WORKER_WALKS.put(kiko, walk);
            } else {
                active = walk;
            }
        });
    }

    public static Object startForPlayer(ServerPlayer actor, Driver driver, BlockPos goal, int range) {
        return startForPlayer(actor, driver, List.of(new Stop(goal, range)));
    }

    public static Object startForPlayer(ServerPlayer actor, Driver driver, List<Stop> stops) {
        String err = validateRouteParams(actor, stops);
        if (err != null) return Map.of("error", err);

        cancelExternal(actor, "新的寻路任务取代了当前行程。");
        return launchActorWalk(actor, driver, stops, false, walk -> EXTERNAL_WALKS.put(actor, walk));
    }

    private static Object launchActorWalk(ServerPlayer actor, Driver driver, List<Stop> stops,
                                          boolean particles, Consumer<KikoNavigationWalk> registerWalk) {
        ServerLevel level = actor.level();
        var direct = KikoWorldSnapshot.directView(level);
        BlockPos start = KikoPathfinder.resolveStart(direct, actor.getX(), actor.getY(), actor.getZ());
        var preVisited = new ArrayList<Map<String, Object>>();
        int initialStopIdx = 0;
        if (KikoNavigationWalk.isSettled(actor)) {
            while (initialStopIdx < stops.size()) {
                Stop s = stops.get(initialStopIdx);
                boolean isLastStop = initialStopIdx == stops.size() - 1;
                if (!KikoNavigationWalk.atStop(direct, start, s, null)) {
                    break;
                }
                if (stops.size() > 1 && isLastStop && s.range() == 0) {
                    double horiz = Math.hypot((s.pos().getX() + 0.5) - actor.getX(), (s.pos().getZ() + 0.5) - actor.getZ());
                    if (horiz > 0.4) break;
                }
                preVisited.add(KikoNavigationWalk.visitedStopEntry(initialStopIdx, s, actor));
                initialStopIdx++;
            }
        }
        if (initialStopIdx >= stops.size()) {
            Stop finalStop = stops.getLast();
            KikoNavigationWalk.faceGoalIfApplicable(actor, finalStop.pos(), finalStop.range());
            return KikoNavigationWalk.buildRouteOutcome("arrived", actor, stops, stops.size(), preVisited, 0, 0, 0, 0, null);
        }

        var walk = new KikoNavigationWalk(actor, driver, level, stops, initialStopIdx, preVisited, particles);
        walk.startAsyncSearch(start, KikoNavigationWalk.SearchMode.INITIAL, initialStopIdx);
        registerWalk.accept(walk);
        return walk.result;
    }

    private static String validateRouteParams(ServerPlayer actor, List<Stop> stops) {
        return validateRouteParams(actor, stops, true);
    }

    static String validateRouteParams(ServerPlayer actor, List<Stop> stops, boolean walking) {
        if (stops == null || stops.isEmpty()) {
            return "寻路节点列表不能为空。";
        }
        if (stops.size() > MAX_ROUTE_STOPS) {
            return "单次最多提交 " + MAX_ROUTE_STOPS + " 个寻路节点。";
        }
        ServerLevel level = actor.level();
        boolean multi = stops.size() > 1;
        double totalDist = 0.0;
        for (int i = 0; i < stops.size(); i++) {
            Stop s = stops.get(i);
            if (s.range() < 0 || s.range() > MAX_RANGE) {
                return (multi ? "第 " + (i + 1) + " 个节点的 " : "") + "range 必须在 0 到 " + MAX_RANGE + " 之间。";
            }
            if (!level.isInWorldBounds(s.pos()) || !level.getWorldBorder().isWithinBounds(s.pos())) {
                return multi ? "第 " + (i + 1) + " 个节点坐标超出当前世界范围。" : "目标坐标超出当前世界范围。";
            }
            if (!walking) continue;
            Vec3 from = i == 0 ? actor.position() : Vec3.atBottomCenterOf(stops.get(i - 1).pos());
            double legDist = from.distanceTo(Vec3.atBottomCenterOf(s.pos()));
            if (legDist > MAX_STRAIGHT_DISTANCE) {
                return multi
                    ? String.format(Locale.ROOT,
                        "第 %d 段距离过远（约 %.1f 格，单段上限 %d 格），请在中间补充过渡节点。", i + 1, legDist, MAX_STRAIGHT_DISTANCE)
                    : String.format(Locale.ROOT,
                        "目标距离过远（约 %.1f 格，单次自动寻路上限 %d 格），请分段前往。", legDist, MAX_STRAIGHT_DISTANCE);
            }
            totalDist += legDist;
            if (totalDist > MAX_TOTAL_ROUTE_DISTANCE) {
                return String.format(Locale.ROOT,
                    "多节点路线总直线跨度过长（约 %.1f 格，上限 %d 格），请拆分为分批执行。", totalDist, MAX_TOTAL_ROUTE_DISTANCE);
            }
        }
        return null;
    }

    public static void tickPlayer(KikoPlayer kiko) {
        if (kiko.isWorker()) {
            var wWalk = WORKER_WALKS.get(kiko);
            if (wWalk == null) return;
            if (wWalk.tick()) {
                WORKER_WALKS.remove(kiko, wWalk);
            }
            return;
        }
        var walk = active;
        if (walk == null || walk.actor != kiko) return;
        if (walk.tick()) {
            if (active == walk) active = null;
        }
    }

    public static void tick(MinecraftServer server) {
        var walk = active;
        if (walk != null) {
            var actor = walk.actor;
            if (walk.result.isDone() || KikoPlayer.online(server) != actor
                || actor.isRemoved() || actor.isDeadOrDying() || actor.level() != walk.level) {
                walk.finish("interrupted", "寻路已中断。");
                if (active == walk) active = null;
            }
        }
        if (!WORKER_WALKS.isEmpty()) {
            var it = WORKER_WALKS.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                var actor = entry.getKey();
                var wWalk = entry.getValue();
                if (wWalk.result.isDone() || server.getPlayerList().getPlayer(actor.getUUID()) != actor
                    || actor.isRemoved() || actor.isDeadOrDying() || actor.level() != wWalk.level) {
                    wWalk.finish("interrupted", "寻路已中断。");
                    it.remove();
                }
            }
        }
        KikoNavigationWalk.drainPendingCaptures();
        KikoGoto.tick(server);
    }

    static void drainCaptures(ArrayDeque<BooleanSupplier> queue, int maxSteps, long budgetNs) {
        KikoNavigationWalk.drainCaptures(queue, maxSteps, budgetNs);
    }

    public static void tickExternalWalks(MinecraftServer server) {
        if (EXTERNAL_WALKS.isEmpty()) return;
        var it = EXTERNAL_WALKS.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            var actor = entry.getKey();
            var walk = entry.getValue();
            if (walk.result.isDone() || server.getPlayerList().getPlayer(actor.getUUID()) != actor
                || actor.isRemoved() || actor.isDeadOrDying() || actor.level() != walk.level) {
                walk.finish("interrupted", "寻路已中断。");
                it.remove();
            } else if (walk.tick()) {
                it.remove();
            }
        }
    }

    public static void cancelExternal(ServerPlayer actor, String reason) {
        var walk = EXTERNAL_WALKS.remove(actor);
        if (walk != null) {
            walk.finish("interrupted", reason);
        }
    }

    public static void cancelAllExternal(String reason) {
        for (var walk : List.copyOf(EXTERNAL_WALKS.values())) {
            walk.finish("interrupted", reason);
        }
        EXTERNAL_WALKS.clear();
    }

    public static void cancel(KikoPlayer kiko) {
        var wWalk = WORKER_WALKS.remove(kiko);
        if (wWalk != null) {
            wWalk.finish("interrupted", "分身已停止移动。");
        }
        var walk = active;
        if (walk != null && walk.actor == kiko) {
            walk.finish("interrupted", "麦泽已停止移动。");
            if (active == walk) active = null;
        }
    }

    public static void close() {
        KikoGoto.cancel("服务已停止。");
        cancelActive("interrupted", "服务已停止。");
        for (var wWalk : List.copyOf(WORKER_WALKS.values())) {
            wWalk.finish("interrupted", "服务已停止。");
        }
        WORKER_WALKS.clear();
        cancelAllExternal("服务已停止。");
    }

    private static void cancelActive(String status, String reason) {
        var walk = active;
        active = null;
        if (walk != null) {
            walk.finish(status, reason);
        }
    }

    static boolean atStop(KikoPathfinder.WorldView live, BlockPos current, Stop stop, KikoPathfinder.Plan plan) {
        return KikoNavigationWalk.atStop(live, current, stop, plan);
    }
}
