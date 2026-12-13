package top.spco.kiko.world;

import carpet.CarpetServer;
import carpet.CarpetSettings;
import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import carpet.patches.EntityPlayerMPFake;
import carpet.utils.CommandHelper;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.OldUsersConverter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoPlayer;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * Carpet 假人召唤、上线状态追踪、移动与动作控制、A* 自动寻路接入及假人背包当面交接控制器。
 */
public final class KikoCarpet {
    private record Login(int started, CompletableFuture<Object> result) {}

    private static final Map<String, Login> LOGINS = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    private KikoCarpet() {}

    /**
     * 判断指定服务端玩家是否为 Carpet 模组生成的假人实体。
     */
    public static boolean isCarpetFakePlayer(ServerPlayer player) {
        return player instanceof EntityPlayerMPFake;
    }

    /**
     * 统一分发 Carpet 假人相关工具调用（召唤、下线、移动、寻路、动作与物品交接）。
     */
    public static Object control(CommandSourceStack source, String tool, JsonObject args) {
        var server = source.getServer();
        var player = source.getPlayer();
        ServerPlayer livePlayer = player == null ? null : server.getPlayerList().getPlayer(player.getUUID());
        if (player != null && livePlayer == null) {
            return error("提问者已离线。");
        }
        if (!CommandHelper.canUseCommand(source, CarpetSettings.commandPlayer)
            || (livePlayer != null && !CommandHelper.canUseCommand(livePlayer.createCommandSourceStack(), CarpetSettings.commandPlayer))) {
            return error("服务器的 Carpet 玩家控制规则未向提问者开放。");
        }
        String name = args.get("name").getAsString();
        if (tool.equals("fake_player_spawn")) return spawn(source, name, args);
        if (!(server.getPlayerList().getPlayerByName(name) instanceof EntityPlayerMPFake bot) || bot.isRemoved() || bot.isDeadOrDying()) {
            return error("目标必须是在线且存活的 Carpet 假人。");
        }
        if (bot.isAShadow && !tool.equals("fake_player_despawn")) {
            return error("这是使用真人连接的 Carpet 影子，不能交换物品或控制移动与动作。");
        }
        var pack = pack(bot);
        return switch (tool) {
            case "fake_player_transfer" -> transfer(server, bot, args);
            case "fake_player_move" -> {
                String direction = args.get("direction").getAsString();
                cancelWalk(bot);
                pack.stopMovement();
                switch (direction) {
                    case "forward" -> pack.setForward(1);
                    case "backward" -> pack.setForward(-1);
                    case "left" -> pack.setStrafing(1);
                    case "right" -> pack.setStrafing(-1);
                    case "stop" -> { }
                    default -> throw new IllegalArgumentException("direction");
                }
                yield Map.of("name", name, "movement", direction);
            }
            case "fake_player_walk_to" -> {
                String dimension = KikoWorldJson.stringArg(args, "dimension", "");
                if (!dimension.isEmpty()) {
                    var dimId = Identifier.tryParse(dimension);
                    ServerLevel level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                    if (level == null) yield error("找不到这个已加载的维度。");
                    if (level != bot.level()) yield error("目标不在该假人当前所在维度。");
                }
                var parsed = KikoNavigator.parseStops(args);
                if (parsed.error() != null) yield error(parsed.error());
                cancelWalk(bot);
                pack.stopMovement();
                yield KikoNavigator.startForPlayer(bot, carpetDriver(bot), parsed.stops());
            }
            case "fake_player_action" -> {
                String action = args.get("action").getAsString();
                boolean start = args.get("mode").getAsString().equals("start");
                if (action.equals("stop_all")) {
                    cancelWalk(bot);
                    pack.stopAll();
                    start = false;
                } else {
                    var type = EntityPlayerActionPack.ActionType.valueOf(action.toUpperCase(Locale.ROOT));
                    pack.start(type, start ? EntityPlayerActionPack.Action.continuous() : null);
                }
                yield Map.of("name", name, "action", action, "status", start ? "started" : "stopped");
            }
            case "fake_player_despawn" -> {
                cancelWalk(bot);
                pack.stopAll();
                bot.kill(Component.literal("麦泽请求假人下线"));
                yield Map.of("name", name, "status", "disconnect_requested");
            }
            default -> throw new IllegalArgumentException(tool);
        };
    }

    private static EntityPlayerActionPack pack(EntityPlayerMPFake bot) {
        return ((ServerPlayerInterface) bot).getActionPack();
    }

    private static String spawnName(String raw) {
        var rules = new HashMap<String, String>();
        CarpetServer.forEachManager(manager -> {
            for (String key : Naming.RULES) {
                var rule = manager.getCarpetRule(key);
                if (rule != null) rules.put(key, rule.value().toString());
            }
        });
        return Naming.apply(raw, rules);
    }

    /**
     * 兼容 TIS Addition / GCA 等附属模组的假人前后缀命名规则转换器。
     */
    public static final class Naming {
        private Naming() {}

        public static final List<String> RULES = List.of("fakePlayerNamePrefix", "fakePlayerNameSuffix",
            "fakePlayerPrefixName", "fakePlayerSuffixName", "fancyFakePlayerName");

        public static String apply(String raw, Map<String, String> rules) {
            String name = raw;
            String fancy = rules.getOrDefault("fancyFakePlayerName", "false");
            if (!fancy.equals("false") && !name.endsWith("_" + fancy)) name = name + "_" + fancy;
            String tisPrefix = rules.getOrDefault("fakePlayerNamePrefix", "#none");
            String tisSuffix = rules.getOrDefault("fakePlayerNameSuffix", "#none");
            if (!tisPrefix.equals("#none") && !name.startsWith(tisPrefix)) name = tisPrefix + name;
            if (!tisSuffix.equals("#none") && !name.endsWith(tisSuffix)) name = name + tisSuffix;
            String gcaPrefix = rules.getOrDefault("fakePlayerPrefixName", "#none");
            String gcaSuffix = rules.getOrDefault("fakePlayerSuffixName", "#none");
            if (!gcaPrefix.equals("#none") && !name.toLowerCase(Locale.ROOT).startsWith(gcaPrefix.toLowerCase(Locale.ROOT))) {
                name = gcaPrefix + name;
            }
            if (!gcaSuffix.equals("#none") && !name.toLowerCase(Locale.ROOT).endsWith(gcaSuffix.toLowerCase(Locale.ROOT))) {
                name = name + gcaSuffix;
            }
            return name;
        }
    }

    /**
     * 假人召唤位置解析器（支持麦泽身旁安全落点或指定远程维度坐标）。
     */
    public static final class SpawnTarget {
        private SpawnTarget() {}

        public record Spec(boolean remote, String dimension, double x, double y, double z, String error) {
            static Spec fail(String error) { return new Spec(false, "", 0, 0, 0, error); }
        }

        public static double centerHorizontal(double coord) {
            return Math.floor(coord) == coord ? coord + 0.5 : coord;
        }

        public static Spec parse(JsonObject args) {
            String location = KikoWorldJson.stringArg(args, "location", "kiko");
            if (location.isEmpty() || "kiko".equals(location)) {
                return new Spec(false, "", 0, 0, 0, null);
            }
            if (!"coordinates".equals(location)) {
                return Spec.fail("无效的召唤位置模式：" + location);
            }
            String dimension = KikoWorldJson.stringArg(args, "dimension", "");
            if (!args.has("x") || !args.has("y") || !args.has("z")
                || !args.get("x").isJsonPrimitive() || !args.get("y").isJsonPrimitive() || !args.get("z").isJsonPrimitive()
                || !args.get("x").getAsJsonPrimitive().isNumber()
                || !args.get("y").getAsJsonPrimitive().isNumber()
                || !args.get("z").getAsJsonPrimitive().isNumber()) {
                return Spec.fail("远程召唤假人必须提供有效的数字坐标 x、y、z。");
            }
            Double rawX = KikoWorldJson.doubleArg(args, "x");
            Double rawY = KikoWorldJson.doubleArg(args, "y");
            Double rawZ = KikoWorldJson.doubleArg(args, "z");
            if (rawX == null || rawY == null || rawZ == null) {
                return Spec.fail("召唤坐标必须为有限数值。");
            }
            return new Spec(true, dimension, centerHorizontal(rawX), rawY, centerHorizontal(rawZ), null);
        }
    }

    private static Object spawn(CommandSourceStack source, String raw, JsonObject args) {
        var server = source.getServer();
        var spec = SpawnTarget.parse(args);
        if (spec.error() != null) return error(spec.error());
        var kiko = KikoPlayer.online(server);
        if (!spec.remote() && (kiko == null || kiko.isDeadOrDying())) return error("麦泽尚未就位。");
        var players = server.getPlayerList();
        if (!raw.matches("[A-Za-z0-9_]{1,16}") || KikoPlayer.isReservedName(raw)) {
            return error("无效或保留的假人名（Kiko 与 Kiko_ 前缀仅供麦泽及工作分身使用）。");
        }
        String name = spawnName(raw);
        if (name.length() > 16 || KikoPlayer.isReservedName(name)) {
            return error("应用服内命名规则后的名字无效或占用了麦泽保留前缀。");
        }
        if (players.getPlayerByName(name) != null || LOGINS.containsKey(name) || EntityPlayerMPFake.isSpawningPlayer(name)) {
            return error("同名玩家已在线或正在登录。");
        }
        if (FabricLoader.getInstance().isModLoaded("spco_fakeplayer_limit")) {
            try {
                // 可选服内假人上限模组预检查（其自身 Mixin 在解析档案后还会二次校验）
                var limit = Class.forName("top.spco.fakeplayerlimit.FakePlayerLimit");
                if ((boolean) limit.getMethod("isFull", MinecraftServer.class).invoke(null, server)) {
                    return error("服务器的 Carpet 假人名额已满。");
                }
            } catch (ReflectiveOperationException failure) {
                return error("未能读取服内假人限额，本次未提交上线。");
            }
        }
        var id = OldUsersConverter.convertMobOwnerIfNecessary(server, name);
        if (id == null) id = UUIDUtil.createOfflinePlayerUUID(name);
        var profile = new NameAndId(id, name);
        if (players.getPlayer(id) != null || id.equals(KikoPlayer.ID) || players.getBans().isBanned(profile)) {
            return error("该身份已在线、被保留或被封禁。");
        }
        if (players.isUsingWhitelist() && players.isWhiteListed(profile)
            && (!Commands.LEVEL_GAMEMASTERS.check(source.permissions()) || (source.getPlayer() != null
                && !Commands.LEVEL_GAMEMASTERS.check(source.getPlayer().createCommandSourceStack().permissions())))) {
            return error("该白名单身份需要管理员权限。");
        }

        ServerLevel targetLevel;
        Vec3 pos;
        float yaw;
        float pitch;
        if (spec.remote()) {
            if (!spec.dimension().isEmpty()) {
                Identifier dimId = Identifier.tryParse(spec.dimension());
                targetLevel = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                if (targetLevel == null) return error("找不到目标维度或该维度未加载：" + spec.dimension());
            } else if (kiko != null && !kiko.isDeadOrDying()) {
                targetLevel = kiko.level();
            } else {
                var requester = source.getPlayer();
                ServerPlayer liveRequester = requester == null ? null : players.getPlayer(requester.getUUID());
                targetLevel = liveRequester != null ? liveRequester.level() : source.getLevel();
            }
            pos = new Vec3(spec.x(), spec.y(), spec.z());
            BlockPos targetBlock = BlockPos.containing(pos);
            if (!targetLevel.isInWorldBounds(targetBlock)) {
                return error("目标坐标超出该维度的世界边界或可建造高度范围（Y 须在 "
                    + targetLevel.getMinY() + " 到 " + targetLevel.getMaxY() + " 之间）。");
            }
            if (!targetLevel.getWorldBorder().isWithinBounds(pos.x, pos.z)) {
                return error("目标坐标超出该维度的世界边界。");
            }
            yaw = 0f;
            pitch = 0f;
        } else {
            targetLevel = kiko.level();
            pos = kiko.position();
            for (var direction : Direction.Plane.HORIZONTAL) {
                int dx = direction.getStepX(), dz = direction.getStepZ();
                var beside = pos.add(dx, 0, dz);
                var besideBlock = BlockPos.containing(beside);
                var floor = besideBlock.below();
                var standingBox = kiko.getDefaultDimensions(Pose.STANDING).makeBoundingBox(beside);
                if (targetLevel.isLoaded(floor)
                    && targetLevel.getWorldBorder().isWithinBounds(besideBlock)
                    && targetLevel.getBlockState(floor).isFaceSturdy(targetLevel, floor, Direction.UP)
                    && KikoNavigator.classifyBlock(targetLevel, floor, targetLevel.getBlockState(floor)) != KikoNavigator.Cell.HAZARD
                    && KikoNavigator.classifyBlock(targetLevel, besideBlock, targetLevel.getBlockState(besideBlock)) == KikoNavigator.Cell.PASSABLE
                    && KikoNavigator.classifyBlock(targetLevel, besideBlock.above(), targetLevel.getBlockState(besideBlock.above())) == KikoNavigator.Cell.PASSABLE
                    && targetLevel.noCollision(kiko, standingBox)) {
                    pos = beside;
                    break;
                }
            }
            yaw = kiko.getYRot();
            pitch = kiko.getXRot();
        }
        if (!EntityPlayerMPFake.createFake(name, server, pos, yaw, pitch,
            targetLevel.dimension(), GameType.SURVIVAL, false)) {
            return error("Carpet 拒绝了上线请求，请检查名字和离线假人规则。");
        }
        var login = new Login(server.getTickCount(), new CompletableFuture<>());
        LOGINS.put(name, login);
        return login.result;
    }

    private static KikoNavigator.Driver carpetDriver(EntityPlayerMPFake bot) {
        var pack = pack(bot);
        return new KikoNavigator.Driver() {
            @Override
            public void apply(float forward, float strafe, float yaw, float pitch, boolean jump, boolean sprint, boolean sneak) {
                pack.look(yaw, pitch);
                bot.setYHeadRot(yaw);
                pack.setForward(forward);
                pack.setStrafing(strafe);
                pack.setSprinting(sprint);
                pack.setSneaking(sneak);
                pack.start(EntityPlayerActionPack.ActionType.JUMP, null);
                bot.setJumping(jump);
            }

            @Override
            public void stop() {
                pack.stopMovement();
                pack.setSprinting(false);
                pack.setSneaking(false);
                pack.start(EntityPlayerActionPack.ActionType.JUMP, null);
                bot.setJumping(false);
            }
        };
    }

    private static Object transfer(MinecraftServer server, EntityPlayerMPFake bot, JsonObject args) {
        var kiko = KikoPlayer.online(server);
        if (kiko == null || kiko.isRemoved() || kiko.isDeadOrDying()) return error("麦泽尚未就位。");
        if (bot.isAShadow) return error("这是使用真人背包的 Carpet 影子，不能交换物品。");
        if (bot.level() != kiko.level()) {
            return error("假人与麦泽不在同一维度，无法当面交接物品。");
        }
        double dist = bot.position().distanceTo(kiko.position());
        if (dist > 4.5) {
            return error(String.format(Locale.ROOT,
                "假人与麦泽相距 %.1f 格，超出 4 格当面交接范围，请先走到彼此身边。", dist));
        }
        String direction = args.get("direction").getAsString();
        if (!"take".equals(direction) && !"give".equals(direction)) {
            return error("不支持的交接方向：" + direction);
        }
        boolean take = direction.equals("take");
        var from = (take ? bot : kiko).getInventory();
        var to = (take ? kiko : bot).getInventory();
        int fromStorage = from.getNonEquipmentItems().size();
        int toStorage = to.getNonEquipmentItems().size();

        List<KikoContainerOps.Ops.ItemRequest> requests;
        if (args.has("items") && !args.get("items").isJsonNull()) {
            var parsed = KikoContainerOps.parseItems(args, KikoContainerOps.MAX_BATCH_ITEMS, true);
            if (parsed.error() != null) return error(parsed.error());
            requests = parsed.requests();
        } else {
            // 兼容旧版单项直接传参格式
            var id = Identifier.tryParse(args.get("item").getAsString().strip());
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return error("未知物品 ID。");
            int requested = args.get("count").getAsInt();
            if (requested <= 0) return error("数量必须为正整数。");
            requests = List.of(new KikoContainerOps.Ops.ItemRequest(id, requested));
        }

        var res = Transfers.transferItems(from, fromStorage, Inventory.SLOT_OFFHAND, to, toStorage, requests);
        if (res.error() != null) return error(res.error());
        if (res.totalMoved() > 0) {
            bot.containerMenu.broadcastChanges();
            kiko.containerMenu.broadcastChanges();
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("direction", direction);
        out.put("from", (take ? bot : kiko).getGameProfile().name());
        out.put("to", (take ? kiko : bot).getGameProfile().name());
        out.put("total_requested", res.totalRequested());
        out.put("total_moved", res.totalMoved());
        out.put("total_remaining", res.totalRemaining());
        out.put("results", res.results().stream().map(KikoContainerOps.Ops.ItemOutcome::toMap).toList());
        return out;
    }

    /**
     * 玩家/假人存储槽位间批量转移门面（统一委托至 {@link KikoContainerOps.Ops#transferToPlayerStorage}）。
     */
    public static final class Transfers {
        private Transfers() {}

        public static KikoContainerOps.Ops.BatchResult transferItems(Container from, int fromStorageSlots, int fromOffhandSlot,
                                                                     Container to, int toStorageSlots,
                                                                     List<KikoContainerOps.Ops.ItemRequest> requests) {
            if (requests == null || requests.isEmpty()) {
                return KikoContainerOps.Ops.BatchResult.fail("物品列表不能为空。");
            }
            return KikoContainerOps.Ops.transferToPlayerStorage(
                from, fromStorageSlots, fromOffhandSlot, to, toStorageSlots, requests);
        }
    }

    private static void cancelWalk(EntityPlayerMPFake bot) {
        KikoNavigator.cancelExternal(bot, "已停止假人寻路。");
        pack(bot).stopMovement();
    }

    public static void tick(MinecraftServer server) {
        LOGINS.entrySet().removeIf(entry -> {
            var login = entry.getValue();
            if (login.result.isDone()) return true;
            String name = entry.getKey();
            var player = server.getPlayerList().getPlayerByName(name);
            if (player instanceof EntityPlayerMPFake bot) {
                login.result.complete(Map.of("status", "online", "player", KikoFabric.playerPosition(bot)));
            } else {
                // 附属模组可能在 Carpet 清理挂起名之后再通过延后服务端任务完成登录
                if (server.getTickCount() - login.started < 400) return false;
                login.result.complete(Map.of("status", EntityPlayerMPFake.isSpawningPlayer(name) ? "pending" : "unconfirmed",
                    "name", name, "detail", "尚未确认入服，请查询假人名单和全服名额，避免重复提交。"));
            }
            return true;
        });
        KikoNavigator.tickExternalWalks(server);
    }

    public static void close() {
        for (var login : LOGINS.values()) login.result.complete(error("服务器正在关闭。"));
        LOGINS.clear();
        KikoNavigator.cancelAllExternal("服务器正在关闭。");
    }

    private static Map<String, String> error(String message) {
        return Map.of("error", message);
    }
}
