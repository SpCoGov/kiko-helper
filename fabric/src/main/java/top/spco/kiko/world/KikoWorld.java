package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 世界状态查询、玩家信息与背包摘要、方块扫描、容器/仓库清点、潜影盒存取及安全命令执行统一门面。
 * <p>容器、潜影盒与方块扫描的具体逻辑分别拆分至 {@link KikoContainers}、{@link KikoShulkerOps} 与 {@link KikoBlockScanner}。
 */
public final class KikoWorld {
    private KikoWorld() {}

    /** 已打开的世界容器及其可能存在的阻挡/锁错误。 */
    public record OpenedContainer(Block block, Container inventory, String error) {}

    /** 世界容器操作门面（继承自 {@link KikoContainers}）。 */
    public static final class Containers extends KikoContainers {
        private Containers() {}
    }

    /** 潜影盒物品操作门面（继承自 {@link KikoShulkerOps}）。 */
    public static final class ShulkerItems extends KikoShulkerOps {
        private ShulkerItems() {}
    }

    /** 三维方块扫描器门面（继承自 {@link KikoBlockScanner}）。 */
    public static final class BlockScan extends KikoBlockScanner {
        private BlockScan() {}
    }

    /**
     * 判断指定服务端玩家是否为 Carpet 模组生成的假人（委托至 {@link KikoCarpet#isCarpetFakePlayer} 解耦补丁类依赖）。
     */
    public static boolean isCarpetFakePlayer(ServerPlayer player) {
        return KikoCarpet.isCarpetFakePlayer(player);
    }

    /** 按服务端玩家类型识别真人。未知类型按真人处理，避免因玩家名称或显示样式误停服。 */
    public static boolean isRealPlayer(ServerPlayer player) {
        return !(player instanceof KikoPlayer) && !isCarpetFakePlayer(player)
            && !(player instanceof net.fabricmc.fabric.api.entity.FakePlayer);
    }

    /**
     * 查询在线玩家的状态详情或完整背包清单。
     */
    public static Object queryPlayer(CommandSourceStack source, String name, boolean inventory) {
        name = name.strip();
        var players = source.getServer().getPlayerList();
        boolean self = name.isEmpty() || name.equals("@s");
        if (self && source.getPlayer() == null) return Map.of("error", "请指定要查询的在线玩家名。");
        var player = self ? players.getPlayer(source.getPlayer().getUUID()) : players.getPlayerByName(name);
        if (player == null) return Map.of("error", "找不到这名在线玩家。");
        if (inventory) {
            var inv = player.getInventory();
            return summarizePlayerInventory(player.getGameProfile().name(), inv, inv.getSelectedSlot());
        }

        var info = new LinkedHashMap<>(KikoFabric.playerPosition(player));
        float yaw = Mth.wrapDegrees(player.getYRot());
        float pitch = Mth.clamp(player.getXRot(), -90.0F, 90.0F);
        info.put("yaw", Math.round(yaw * 10.0) / 10.0);
        info.put("pitch", Math.round(pitch * 10.0) / 10.0);
        info.put("facing", KikoItemDrop.Logic.cardinalFacing(yaw));
        info.put("uuid", player.getUUID().toString());
        info.put("game_mode", player.gameMode().getName());
        info.put("health", player.getHealth());
        info.put("max_health", player.getMaxHealth());
        info.put("food_level", player.getFoodData().getFoodLevel());
        info.put("on_ground", player.onGround());
        info.put("fall_flying", player.isFallFlying());
        info.put("experience_level", player.experienceLevel);
        info.put("main_hand", BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()).toString());
        info.put("fake_player", isCarpetFakePlayer(player));
        info.put("kiko_assistant", player instanceof KikoPlayer);
        return info;
    }

    /**
     * 汇总玩家或麦泽背包各槽位详情、物品总计与当前选中的快捷栏编号。
     */
    public static Map<String, Object> summarizePlayerInventory(String playerName, Container inventory, int selectedSlot) {
        var slots = new LinkedHashMap<String, Object>();
        var totals = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            var stack = inventory.getItem(i);
            if (stack.isEmpty()) continue;
            String slotKey = ShulkerItems.playerSlotName(i);
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            var entry = describeSlotItem(i, stack);
            slots.put(slotKey, entry);
            totals.merge(id, stack.getCount(), Integer::sum);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("player", playerName);
        out.put("slots", slots);
        out.put("totals", totals);
        out.put("selected_hotbar_slot", selectedSlot + 1);
        return out;
    }

    static Map<String, Object> describeSlotItem(int slot, ItemStack stack) {
        var meta = KikoEntities.Logic.summarizeItemStack(stack);
        var entry = new LinkedHashMap<String, Object>();
        entry.put("slot", slot);
        entry.put("item", meta.get("id"));
        entry.put("count", meta.get("count"));
        for (var kv : meta.entrySet()) {
            if (!kv.getKey().equals("id") && !kv.getKey().equals("count")) {
                entry.put(kv.getKey(), kv.getValue());
            }
        }
        return entry;
    }

    /**
     * 查询世界与目标维度的基本环境信息（时间、天气、难度、出生点与在线玩家列表）。
     */
    public static Object worldInfo(CommandSourceStack source, String dimension) {
        var server = source.getServer();
        var level = source.getLevel();
        if (!dimension.isBlank()) {
            var id = Identifier.tryParse(dimension.strip());
            level = id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }

        var spawn = server.getRespawnData();
        var pos = spawn.pos();
        var info = new LinkedHashMap<String, Object>();
        info.put("world", server.getWorldData().getLevelName());
        info.put("dimension", level.dimension().identifier().toString());
        info.put("dimensions", server.levelKeys().stream().map(key -> key.identifier().toString()).sorted().toList());
        info.put("difficulty", level.getDifficulty().getSerializedName());
        info.put("game_time_ticks", level.getLevelData().getGameTime());
        if (level.dimensionType().defaultClock().isPresent()) info.put("clock_ticks", level.getDefaultClockTime());
        info.put("raining", level.isRaining());
        info.put("thundering", level.isThundering());
        info.put("world_spawn", Map.of("dimension", spawn.dimension().identifier().toString(),
            "position", List.of(pos.getX(), pos.getY(), pos.getZ())));
        info.put("online_players", server.getPlayerList().getPlayers().stream().map(p -> p.getGameProfile().name()).sorted().toList());
        return info;
    }

    /**
     * 只读扫描已加载区块内的三维方块区域。
     */
    public static Object readBlocks(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        var level = source.getLevel();
        String dimension = args.get("dimension").getAsString();
        if (!dimension.isBlank()) {
            var id = Identifier.tryParse(dimension.strip());
            level = id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }
        int x1 = args.get("x1").getAsInt(), y1 = args.get("y1").getAsInt(), z1 = args.get("z1").getAsInt();
        int x2 = args.get("x2").getAsInt(), y2 = args.get("y2").getAsInt(), z2 = args.get("z2").getAsInt();
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        String boxError = BlockScan.validateBox(minX, minY, minZ, maxX, maxY, maxZ);
        if (boxError != null) return Map.of("error", boxError);
        if (!level.isInWorldBounds(new BlockPos(minX, minY, minZ)) || !level.isInWorldBounds(new BlockPos(maxX, maxY, maxZ))) {
            return Map.of("error", "查询范围超出当前维度的世界边界或建造高度。");
        }
        String filterMode = args.get("filter_mode").getAsString();
        var filterIds = new ArrayList<String>();
        for (var item : args.getAsJsonArray("blocks")) filterIds.add(item.getAsString());
        String format = args.get("format").getAsString();
        int minCx = minX >> 4, maxCx = maxX >> 4, minCz = minZ >> 4, maxCz = maxZ >> 4;
        var chunks = new LevelChunk[maxCx - minCx + 1][maxCz - minCz + 1];
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) return Map.of("error", "查询范围内存在未加载的区块，请缩小范围或靠近该区域后再查。");
                chunks[cx - minCx][cz - minCz] = chunk;
            }
        }
        var cursor = new BlockPos.MutableBlockPos();
        return BlockScan.scan(level.dimension().identifier().toString(), x1, y1, z1, x2, y2, z2, filterMode, filterIds, format,
            (x, y, z) -> chunks[(x >> 4) - minCx][(z >> 4) - minCz].getBlockState(cursor.set(x, y, z)).getBlock());
    }

    public static Map<String, Object> readContainer(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        var level = source.getLevel();
        String dimension = args.get("dimension").getAsString();
        if (!dimension.isBlank()) {
            var id = Identifier.tryParse(dimension.strip());
            level = id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }
        int x = args.get("x").getAsInt(), y = args.get("y").getAsInt(), z = args.get("z").getAsInt();
        var data = readContainerAt(level, new BlockPos(x, y, z));
        if (data.containsKey("error")) return data;
        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", level.dimension().identifier().toString());
        result.put("position", List.of(x, y, z));
        result.putAll(data);
        return result;
    }

    public static Map<String, Object> readContainers(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        var level = source.getLevel();
        String dimension = args.get("dimension").getAsString();
        if (!dimension.isBlank()) {
            var id = Identifier.tryParse(dimension.strip());
            level = id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }
        int x1 = args.get("x1").getAsInt(), y1 = args.get("y1").getAsInt(), z1 = args.get("z1").getAsInt();
        int x2 = args.get("x2").getAsInt(), y2 = args.get("y2").getAsInt(), z2 = args.get("z2").getAsInt();
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        String boxError = Containers.validateRegionBox(minX, minY, minZ, maxX, maxY, maxZ);
        if (boxError != null) return Map.of("error", boxError);
        if (!level.isInWorldBounds(new BlockPos(minX, minY, minZ)) || !level.isInWorldBounds(new BlockPos(maxX, maxY, maxZ))) {
            return Map.of("error", "查询范围超出当前维度的世界边界或建造高度。");
        }
        String mode = args.get("mode").getAsString();
        if (!mode.equals("summary") && !mode.equals("details")) {
            return Map.of("error", "不支持的返回模式。");
        }

        int minCx = minX >> 4, maxCx = maxX >> 4, minCz = minZ >> 4, maxCz = maxZ >> 4;
        var candidates = new ArrayList<BlockPos>();
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                var chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    return Map.of("error", "查询范围内存在未加载的区块，请缩小范围或靠近该区域后再查。");
                }
                for (var entry : chunk.getBlockEntities().entrySet()) {
                    var be = entry.getValue();
                    if (!(be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity || be instanceof ShulkerBoxBlockEntity)) {
                        continue;
                    }
                    var pos = entry.getKey();
                    if (pos.getX() >= minX && pos.getX() <= maxX
                        && pos.getY() >= minY && pos.getY() <= maxY
                        && pos.getZ() >= minZ && pos.getZ() <= maxZ) {
                        candidates.add(pos.immutable());
                    }
                }
            }
        }
        var entries = KikoContainers.collectContainerEntries(level, candidates);
        return Containers.aggregate(level.dimension().identifier().toString(),
            minX, minY, minZ, maxX, maxY, maxZ, mode, entries);
    }

    public static Map<String, Object> readWarehouse(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        String warehouseName = args.get("name").getAsString();
        String dimension = args.get("dimension").getAsString();
        var dimId = Identifier.tryParse(dimension.strip());
        var level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) return Map.of("error", "仓库所在维度未加载：" + dimension);
        var regions = KikoWarehouses.parseRegions(args.getAsJsonArray("regions"));
        String regionErr = KikoWarehouses.validateRegions(regions);
        if (regionErr != null) return Map.of("error", regionErr);
        String mode = args.get("mode").getAsString();
        if (!mode.equals("summary") && !mode.equals("details")) return Map.of("error", "不支持的返回模式。");

        String filterItemId = null;
        String rawItem = args.get("item").getAsString().strip();
        if (!rawItem.isEmpty()) {
            var itemId = Identifier.tryParse(rawItem);
            if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) {
                return Map.of("error", "未知物品 ID：" + rawItem);
            }
            filterItemId = itemId.toString();
        }

        for (var box : regions) {
            if (!box.op().equals("add")) continue;
            if (!level.isInWorldBounds(new BlockPos(box.x1(), box.y1(), box.z1()))
                || !level.isInWorldBounds(new BlockPos(box.x2(), box.y2(), box.z2()))) {
                return Map.of("error", "仓库区域超出当前维度的世界边界或建造高度。");
            }
        }

        var chunkKeys = KikoWarehouses.coveredChunks(regions);
        var candidates = new ArrayList<BlockPos>();
        for (long packed : chunkKeys) {
            int cx = KikoWarehouses.chunkX(packed);
            int cz = KikoWarehouses.chunkZ(packed);
            var chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                return Map.of("error", "仓库「" + warehouseName + "」范围内存在未加载的区块，请靠近仓库后再查。");
            }
            for (var entry : chunk.getBlockEntities().entrySet()) {
                var be = entry.getValue();
                if (!(be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity || be instanceof ShulkerBoxBlockEntity)) {
                    continue;
                }
                var pos = entry.getKey();
                if (KikoWarehouses.contains(regions, pos.getX(), pos.getY(), pos.getZ())) {
                    candidates.add(pos.immutable());
                }
            }
        }

        var entries = KikoContainers.collectContainerEntries(level, candidates);
        var bounds = KikoWarehouses.boundsOf(regions);
        var aggregated = Containers.aggregate(level.dimension().identifier().toString(),
            bounds.minX(), bounds.minY(), bounds.minZ(), bounds.maxX(), bounds.maxY(), bounds.maxZ(),
            mode, entries, filterItemId);
        var result = new LinkedHashMap<String, Object>();
        result.put("warehouse", warehouseName);
        var aliases = new ArrayList<String>();
        for (var elem : args.getAsJsonArray("aliases")) aliases.add(elem.getAsString());
        result.put("aliases", aliases);
        String desc = args.get("description").getAsString();
        if (!desc.isEmpty()) result.put("description", desc);
        if (filterItemId != null) result.put("filter_item", filterItemId);
        result.put("effective_blocks", KikoWarehouses.effectiveBlocks(regions));
        result.putAll(aggregated);
        return result;
    }

    public static Map<String, Object> readContainerAt(ServerLevel level, BlockPos pos) {
        var opened = openContainer(level, pos, null, false);
        if (opened.error() != null) return Map.of("error", opened.error());
        var result = new LinkedHashMap<String, Object>();
        result.put("block", BuiltInRegistries.BLOCK.getKey(opened.block()).toString());
        result.put("total_slots", opened.inventory().getContainerSize());
        result.putAll(Containers.summarize(opened.inventory()));
        result.put("slots", Containers.summarizeSlots(opened.inventory()));
        return result;
    }

    public static Map<String, Object> takeFromContainer(CommandSourceStack source, JsonObject args) {
        return takeFromContainer(source, KikoPlayer.online(source.getServer()), args);
    }

    public static Map<String, Object> takeFromContainer(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (kiko == null || kiko.isRemoved() || kiko.isDeadOrDying()) return Map.of("error", "麦泽尚未就位。");
        String dimension = args.get("dimension").getAsString();
        ServerLevel level = kiko.level();
        if (!dimension.isBlank()) {
            var dimId = Identifier.tryParse(dimension.strip());
            level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }
        if (level != kiko.level()) return Map.of("error", "容器不在麦泽当前所在维度。");

        String rawItem = KikoWorldJson.stringArg(args, "item", "");
        var parsedSlots = Containers.parseSlotList(args, "slots");
        if (parsedSlots.error() != null) return Map.of("error", parsedSlots.error());
        List<Integer> slots = parsedSlots.slots();

        Identifier itemId = null;
        if (!rawItem.isEmpty()) {
            itemId = Identifier.tryParse(rawItem);
            if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) return Map.of("error", "未知物品 ID。");
        } else if (slots.isEmpty()) {
            return Map.of("error", "未指定槽位时必须提供有效的物品 ID。");
        }
        int requested = args.get("count").getAsInt();
        if (requested <= 0) return Map.of("error", "数量必须为正整数。");
        int x = args.get("x").getAsInt(), y = args.get("y").getAsInt(), z = args.get("z").getAsInt();
        var pos = new BlockPos(x, y, z);
        var opened = openContainer(level, pos, kiko, true);
        if (opened.error() != null) return Map.of("error", opened.error());
        String slotErr = Containers.validateSlots(slots, opened.inventory().getContainerSize());
        if (slotErr != null) return Map.of("error", slotErr);
        int moved = Containers.take(opened.inventory(), kiko.getInventory(), kiko.getInventory().getNonEquipmentItems().size(), itemId, requested, slots);
        if (moved > 0) kiko.containerMenu.broadcastChanges();
        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", level.dimension().identifier().toString());
        result.put("position", List.of(x, y, z));
        result.put("block", BuiltInRegistries.BLOCK.getKey(opened.block()).toString());
        result.put("to", kiko.getGameProfile().name());
        result.put("item", itemId == null ? "" : itemId.toString());
        if (!slots.isEmpty()) result.put("slots", List.copyOf(slots));
        result.put("requested", requested);
        result.put("moved", moved);
        result.put("remaining", requested - moved);
        return result;
    }

    public static Map<String, Object> readShulkerBoxes(CommandSourceStack source, JsonObject args) {
        return readShulkerBoxes(source, KikoPlayer.online(source.getServer()), args);
    }

    public static Map<String, Object> readShulkerBoxes(CommandSourceStack source, KikoPlayer kikoActor, JsonObject args) {
        return KikoShulkerOps.readShulkerBoxes(source, kikoActor, args);
    }

    public static Map<String, Object> shulkerBoxTransfer(CommandSourceStack source, JsonObject args) {
        return shulkerBoxTransfer(source, KikoPlayer.online(source.getServer()), args);
    }

    public static Map<String, Object> shulkerBoxTransfer(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        return KikoShulkerOps.shulkerBoxTransfer(source, kiko, args);
    }

    public static OpenedContainer openContainer(ServerLevel level, BlockPos pos, ServerPlayer opener, boolean checkReach) {
        return KikoContainers.openContainer(level, pos, opener, checkReach);
    }

    /**
     * 以提问者当前实时权限交集执行单条原版游戏命令，拦截控制字符及对助手管理命令的直接调用。
     */
    public static Object execute(CommandSourceStack source, String command) {
        var player = source.getPlayer();
        if (player != null) {
            var livePlayer = source.getServer().getPlayerList().getPlayer(player.getUUID());
            if (livePlayer == null) {
                return Map.of("error", "提问者已离线，请重新发起请求。");
            }
            var original = source.permissions();
            var liveStack = livePlayer.createCommandSourceStack();
            var current = liveStack.permissions();
            source = liveStack.withPermission(permission -> original.hasPermission(permission) && current.hasPermission(permission));
        }
        if (command.chars().anyMatch(Character::isISOControl)) return Map.of("error", "每次只能执行一行游戏命令。");
        command = command.strip();
        if (command.isEmpty() || command.equals("/")) return Map.of("error", "请输入游戏命令。");
        String bare = command.startsWith("/") ? command.substring(1).stripLeading() : command;
        var root = bare.split(" ", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (root.equals("kiko") || root.equals("kiko_helper:kiko")) {
            return Map.of("error", "不能通过 execute_command 递归调用 /kiko 命令。");
        }

        boolean informAdmins = Boolean.TRUE.equals(source.getLevel().getGameRules().get(GameRules.SEND_COMMAND_FEEDBACK));
        var receipt = new Feedback(informAdmins);
        source.getServer().getCommands().performPrefixedCommand(source.withSource(receipt).withCallback(receipt), command);
        return Map.of("feedback", List.copyOf(receipt.messages), "results", List.copyOf(receipt.results),
            "truncated", receipt.truncated);
    }

    private static final class Feedback implements CommandSource, CommandResultCallback {
        private final boolean informAdmins;
        private final List<String> messages = new ArrayList<>();
        private final List<Map<String, Object>> results = new ArrayList<>();
        private int remainingChars = 3000;
        private boolean truncated;

        private Feedback(boolean informAdmins) {
            this.informAdmins = informAdmins;
        }

        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return informAdmins; }

        @Override
        public void sendSystemMessage(Component message) {
            if (remainingChars == 0 || messages.size() == 32) {
                truncated = true;
                return;
            }
            String text = message.getString(remainingChars + 1);
            if (text.length() > remainingChars) {
                text = text.substring(0, remainingChars);
                truncated = true;
            }
            messages.add(text);
            remainingChars -= text.length();
        }

        @Override
        public void onResult(boolean success, int value) {
            if (results.size() < 32) results.add(Map.of("success", success, "value", value));
            else truncated = true;
        }
    }
}
