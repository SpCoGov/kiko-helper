package top.spco.kiko.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 批量容器存取、世界容器与潜影盒双向直传以及工作分身当面物品交接操作器。
 */
public final class KikoContainerOps {
    public static final int MAX_BATCH_ITEMS = 36;
    public static final int MAX_SHULKER_TRANSFER_ITEMS = 27;

    private KikoContainerOps() {}

    private record Context(KikoPlayer kiko, ServerLevel level, String error) {
        public static Context fail(String message) {
            return new Context(null, null, message);
        }
    }

    /** 批量物品请求列表解析结果。 */
    public record ParsedItems(List<Ops.ItemRequest> requests, String error) {
        public static ParsedItems fail(String message) {
            return new ParsedItems(List.of(), message);
        }
    }

    public static Map<String, Object> putIntoContainer(CommandSourceStack source, JsonObject args) {
        return putIntoContainer(source, KikoPlayer.online(source.getServer()), args);
    }

    /**
     * 将麦泽背包中的一种或多种物品批量存入 4 格内的世界容器。
     */
    public static Map<String, Object> putIntoContainer(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        var ctx = resolveContext(source, actor, args);
        if (ctx.error() != null) return Map.of("error", ctx.error());
        var parsed = parseItems(args, MAX_BATCH_ITEMS, true);
        if (parsed.error() != null) return Map.of("error", parsed.error());

        int x = args.get("x").getAsInt();
        int y = args.get("y").getAsInt();
        int z = args.get("z").getAsInt();
        var pos = new BlockPos(x, y, z);
        var opened = KikoWorld.openContainer(ctx.level(), pos, ctx.kiko(), true);
        if (opened.error() != null) return Map.of("error", opened.error());

        boolean targetIsShulkerBlock = opened.block() instanceof ShulkerBoxBlock;
        var kikoInv = ctx.kiko().getInventory();
        int kikoStorageSlots = kikoInv.getNonEquipmentItems().size();
        var res = Ops.put(kikoInv, kikoStorageSlots, Inventory.SLOT_OFFHAND,
            opened.inventory(), targetIsShulkerBlock, parsed.requests());
        if (res.error() != null) return Map.of("error", res.error());
        if (res.totalMoved() > 0) ctx.kiko().containerMenu.broadcastChanges();

        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", ctx.level().dimension().identifier().toString());
        result.put("position", List.of(x, y, z));
        result.put("block", BuiltInRegistries.BLOCK.getKey(opened.block()).toString());
        result.put("from", ctx.kiko().getGameProfile().name());
        result.put("total_requested", res.totalRequested());
        result.put("total_moved", res.totalMoved());
        result.put("total_remaining", res.totalRemaining());
        result.put("results", res.results().stream().map(Ops.ItemOutcome::toMap).toList());
        return result;
    }

    public static Map<String, Object> batchTakeFromContainer(CommandSourceStack source, JsonObject args) {
        return batchTakeFromContainer(source, KikoPlayer.online(source.getServer()), args);
    }

    /**
     * 从 4 格内的世界容器中一次性批量取出多种物品到麦泽背包。
     */
    public static Map<String, Object> batchTakeFromContainer(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        var ctx = resolveContext(source, actor, args);
        if (ctx.error() != null) return Map.of("error", ctx.error());
        var parsed = parseItems(args, MAX_BATCH_ITEMS, true);
        if (parsed.error() != null) return Map.of("error", parsed.error());

        int x = args.get("x").getAsInt();
        int y = args.get("y").getAsInt();
        int z = args.get("z").getAsInt();
        var pos = new BlockPos(x, y, z);
        var opened = KikoWorld.openContainer(ctx.level(), pos, ctx.kiko(), true);
        if (opened.error() != null) return Map.of("error", opened.error());

        var kikoInv = ctx.kiko().getInventory();
        int kikoStorageSlots = kikoInv.getNonEquipmentItems().size();
        var res = Ops.batchTake(opened.inventory(), kikoInv, kikoStorageSlots, parsed.requests());
        if (res.error() != null) return Map.of("error", res.error());
        if (res.totalMoved() > 0) ctx.kiko().containerMenu.broadcastChanges();

        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", ctx.level().dimension().identifier().toString());
        result.put("position", List.of(x, y, z));
        result.put("block", BuiltInRegistries.BLOCK.getKey(opened.block()).toString());
        result.put("to", ctx.kiko().getGameProfile().name());
        result.put("total_requested", res.totalRequested());
        result.put("total_moved", res.totalMoved());
        result.put("total_remaining", res.totalRemaining());
        result.put("results", res.results().stream().map(Ops.ItemOutcome::toMap).toList());
        return result;
    }

    public static Map<String, Object> containerShulkerTransfer(CommandSourceStack source, JsonObject args) {
        return containerShulkerTransfer(source, KikoPlayer.online(source.getServer()), args);
    }

    /**
     * 不经麦泽背包中转，直接在世界容器与潜影盒物品之间批量装箱或卸货。
     */
    public static Map<String, Object> containerShulkerTransfer(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        var ctx = resolveContext(source, actor, args);
        if (ctx.error() != null) return Map.of("error", ctx.error());

        String direction = KikoWorldJson.stringArg(args, "direction", "");
        if (!direction.equals("container_to_shulker") && !direction.equals("shulker_to_container")) {
            return Map.of("error", "不支持的转移方向。");
        }
        String shulkerLocation = KikoWorldJson.stringArg(args, "shulker_location", "");
        if (!shulkerLocation.equals("kiko_inventory") && !shulkerLocation.equals("container")) {
            return Map.of("error", "不支持的潜影盒位置类型。");
        }
        var parsed = parseItems(args, MAX_SHULKER_TRANSFER_ITEMS, true);
        if (parsed.error() != null) return Map.of("error", parsed.error());

        int shulkerSlot = args.get("shulker_slot").getAsInt();
        if (shulkerSlot < 0) return Map.of("error", "槽位编号超出容器范围。");

        int cx = args.get("container_x").getAsInt();
        int cy = args.get("container_y").getAsInt();
        int cz = args.get("container_z").getAsInt();
        var containerPos = new BlockPos(cx, cy, cz);
        var openedContainer = KikoWorld.openContainer(ctx.level(), containerPos, ctx.kiko(), true);
        if (openedContainer.error() != null) return Map.of("error", openedContainer.error());
        boolean worldContainerIsShulkerBlock = openedContainer.block() instanceof ShulkerBoxBlock;

        Container shulkerHost;
        int shulkerHostStorageSlots;
        boolean sameContainer;
        int sx = 0, sy = 0, sz = 0;
        Block shulkerContainerBlock = null;

        if (shulkerLocation.equals("kiko_inventory")) {
            var kikoInv = ctx.kiko().getInventory();
            shulkerHost = kikoInv;
            shulkerHostStorageSlots = kikoInv.getNonEquipmentItems().size();
            sameContainer = false;
        } else {
            sx = args.get("shulker_x").getAsInt();
            sy = args.get("shulker_y").getAsInt();
            sz = args.get("shulker_z").getAsInt();
            var shulkerPos = new BlockPos(sx, sy, sz);
            if (KikoContainers.sameWorldContainer(ctx.level(), containerPos, shulkerPos)) {
                shulkerHost = openedContainer.inventory();
                shulkerHostStorageSlots = shulkerHost.getContainerSize();
                sameContainer = true;
                shulkerContainerBlock = openedContainer.block();
            } else {
                var openedShulker = KikoWorld.openContainer(ctx.level(), shulkerPos, ctx.kiko(), true);
                if (openedShulker.error() != null) return Map.of("error", openedShulker.error());
                shulkerHost = openedShulker.inventory();
                shulkerHostStorageSlots = shulkerHost.getContainerSize();
                sameContainer = false;
                shulkerContainerBlock = openedShulker.block();
            }
        }

        var res = Ops.transferBetweenContainerAndShulker(
            direction,
            openedContainer.inventory(), worldContainerIsShulkerBlock,
            shulkerHost, shulkerHostStorageSlots, shulkerSlot,
            sameContainer,
            parsed.requests(),
            ctx.kiko());
        if (res.error() != null) return Map.of("error", res.error());
        if (shulkerLocation.equals("kiko_inventory") && res.totalMoved() > 0) {
            ctx.kiko().containerMenu.broadcastChanges();
        }

        var result = new LinkedHashMap<String, Object>();
        result.put("direction", direction);
        result.put("dimension", ctx.level().dimension().identifier().toString());
        result.put("container_position", List.of(cx, cy, cz));
        result.put("container_block", BuiltInRegistries.BLOCK.getKey(openedContainer.block()).toString());
        result.put("shulker_location", shulkerLocation);
        if (shulkerLocation.equals("container")) {
            result.put("shulker_container_position", List.of(sx, sy, sz));
            result.put("shulker_container_block", BuiltInRegistries.BLOCK.getKey(shulkerContainerBlock).toString());
        } else {
            result.put("player", ctx.kiko().getGameProfile().name());
            result.put("shulker_slot_name", KikoWorld.ShulkerItems.playerSlotName(res.slot()));
        }
        result.put("shulker_slot", res.slot());
        result.put("shulker_item", res.shulkerItem());
        result.put("shulker_used_slots", res.usedSlots());
        result.put("shulker_total_slots", KikoWorld.ShulkerItems.SLOTS);
        result.put("total_requested", res.totalRequested());
        result.put("total_moved", res.totalMoved());
        result.put("total_remaining", res.totalRemaining());
        result.put("results", res.results().stream().map(Ops.ItemOutcome::toMap).toList());
        return result;
    }

    /**
     * 让工作分身在靠近主麦泽 4.5 格以内时将指定物品（或整包物品）当面移交主麦泽背包。
     */
    public static Map<String, Object> handoverToKiko(CommandSourceStack source, KikoPlayer worker, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (worker == null || !worker.isWorker() || worker.isRemoved() || worker.isDeadOrDying()) {
            return Map.of("error", "只有在线的工作分身可以调用 handover_to_kiko。");
        }
        var main = KikoPlayer.online(server);
        if (main == null || main.isRemoved() || main.isDeadOrDying()) {
            return Map.of("error", "主麦泽（Kiko）当前不在线，请改为直接存入汇合容器。");
        }
        if (worker.level() != main.level()) {
            return Map.of("error", "分身与主麦泽不在同一维度，无法当面交接。");
        }
        double dist = worker.position().distanceTo(main.position());
        if (dist > 4.5) {
            return Map.of("error", String.format(Locale.ROOT,
                "距离主麦泽约 %.1f 格，超出 4 格当面交接范围。请先用 kiko_walk_to 走到主麦泽附近（%.0f, %.0f, %.0f）后再交接。",
                dist, main.getX(), main.getY(), main.getZ()));
        }
        List<Ops.ItemRequest> requests = List.of();
        if (args != null && args.has("items") && args.get("items").isJsonArray()
            && !args.getAsJsonArray("items").isEmpty()) {
            var parsed = parseItems(args, MAX_BATCH_ITEMS, true);
            if (parsed.error() != null) return Map.of("error", parsed.error());
            requests = parsed.requests();
        }
        var workerInv = worker.getInventory();
        int workerStorage = workerInv.getNonEquipmentItems().size();
        var mainInv = main.getInventory();
        int mainStorage = mainInv.getNonEquipmentItems().size();
        var res = Ops.transferToPlayerStorage(workerInv, workerStorage, Inventory.SLOT_OFFHAND,
            mainInv, mainStorage, requests);
        if (res.error() != null) return Map.of("error", res.error());
        if (res.totalMoved() > 0) {
            worker.containerMenu.broadcastChanges();
            main.containerMenu.broadcastChanges();
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("from", worker.getGameProfile().name());
        out.put("to", main.getGameProfile().name());
        out.put("total_requested", res.totalRequested());
        out.put("total_moved", res.totalMoved());
        out.put("total_remaining", res.totalRemaining());
        out.put("results", res.results().stream().map(Ops.ItemOutcome::toMap).toList());
        return out;
    }

    private static Context resolveContext(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Context.fail("提问者已离线。");
        }
        if (kiko == null || kiko.isRemoved() || kiko.isDeadOrDying()) return Context.fail("麦泽尚未就位。");

        String dimension = KikoWorldJson.stringArg(args, "dimension", "");
        ServerLevel level = kiko.level();
        if (!dimension.isBlank()) {
            var dimId = Identifier.tryParse(dimension.strip());
            level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (level == null) return Context.fail("找不到这个已加载的维度。");
        }
        if (level != kiko.level()) return Context.fail("容器不在麦泽当前所在维度。");
        return new Context(kiko, level, null);
    }

    /**
     * 解析 JSON 参数中的 {@code items} 批量请求数组（校验数量为严格正整数并支持可选槽位限定）。
     */
    public static ParsedItems parseItems(JsonObject args, int maxItems, boolean allowSlots) {
        if (args == null || !args.has("items") || !args.get("items").isJsonArray()) {
            return ParsedItems.fail("物品列表不能为空。");
        }
        JsonArray array = args.getAsJsonArray("items");
        if (array.isEmpty()) return ParsedItems.fail("物品列表不能为空。");
        if (array.size() > maxItems) {
            return ParsedItems.fail("单次最多操作 " + maxItems + " 项物品。");
        }
        var requests = new ArrayList<Ops.ItemRequest>(array.size());
        for (JsonElement elem : array) {
            if (!elem.isJsonObject()) return ParsedItems.fail("物品列表项格式无效。");
            JsonObject obj = elem.getAsJsonObject();
            List<Integer> slots = List.of();
            if (allowSlots) {
                var parsedSlots = KikoWorld.Containers.parseSlotList(obj, "slots");
                if (parsedSlots.error() != null) return ParsedItems.fail(parsedSlots.error());
                slots = parsedSlots.slots();
            }
            String raw = KikoWorldJson.stringArg(obj, "item", "");
            Identifier itemId = null;
            if (!raw.isEmpty()) {
                itemId = Identifier.tryParse(raw);
                if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) {
                    return ParsedItems.fail("未知物品 ID：" + raw);
                }
            } else if (!allowSlots || slots.isEmpty()) {
                return ParsedItems.fail("未知物品 ID：" + raw);
            }
            Integer count = KikoWorldJson.intArg(obj, "count");
            if (count == null || count <= 0) {
                return ParsedItems.fail("数量必须为正整数。");
            }
            requests.add(new Ops.ItemRequest(itemId, count, slots));
        }
        return new ParsedItems(List.copyOf(requests), null);
    }

    /**
     * 容器与玩家存储槽位间批量转移纯内存操作集（供命令层、Carpet 假人交接与单元测试共用）。
     */
    public static final class Ops {
        private Ops() {}

        public record ItemRequest(Identifier itemId, int count, List<Integer> slots) {
            public ItemRequest {
                slots = slots == null || slots.isEmpty() ? List.of() : List.copyOf(new LinkedHashSet<>(slots));
            }

            public ItemRequest(Identifier itemId, int count) {
                this(itemId, count, List.of());
            }
        }

        public record ItemOutcome(String item, int requested, int moved, int remaining) {
            public Map<String, Object> toMap() {
                var map = new LinkedHashMap<String, Object>();
                map.put("item", item);
                map.put("requested", requested);
                map.put("moved", moved);
                map.put("remaining", remaining);
                return map;
            }
        }

        public record BatchResult(int totalRequested, int totalMoved, int totalRemaining,
                                  List<ItemOutcome> results, String error) {
            public static BatchResult fail(String message) {
                return new BatchResult(0, 0, 0, List.of(), message);
            }
        }

        public record ShulkerContainerResult(int slot, String shulkerItem, int usedSlots,
                                             int totalRequested, int totalMoved, int totalRemaining,
                                             List<ItemOutcome> results, String error) {
            public static ShulkerContainerResult fail(String message) {
                return new ShulkerContainerResult(-1, null, 0, 0, 0, 0, List.of(), message);
            }
        }

        /**
         * 从玩家存储区（主背包、快捷栏与副手）向世界容器批量存入物品。
         */
        public static BatchResult put(Container source, int sourceStorageSlots, int sourceOffhandSlot,
                                      Container target, boolean targetIsShulkerBlock,
                                      List<ItemRequest> requests) {
            return transferFromPlayerSource(source, sourceStorageSlots, sourceOffhandSlot,
                target, target.getContainerSize(), targetIsShulkerBlock, requests);
        }

        /**
         * 从玩家存储区向另一名玩家的存储区批量转移物品（当 {@code requests} 为空时转移全部非装备物品）。
         */
        public static BatchResult transferToPlayerStorage(Container source, int sourceStorageSlots, int sourceOffhandSlot,
                                                          Container target, int targetStorageSlots,
                                                          List<ItemRequest> requests) {
            int srcLimit = Math.min(Math.max(0, sourceStorageSlots), source.getContainerSize());
            int dstLimit = Math.min(Math.max(0, targetStorageSlots), target.getContainerSize());
            if (requests == null || requests.isEmpty()) {
                var movedByItem = new LinkedHashMap<String, int[]>();
                int totalRequested = 0;
                int totalMoved = 0;
                int[] candidateSlots = new int[srcLimit + (sourceOffhandSlot >= srcLimit && sourceOffhandSlot < source.getContainerSize() ? 1 : 0)];
                for (int i = 0; i < srcLimit; i++) candidateSlots[i] = i;
                if (candidateSlots.length > srcLimit) candidateSlots[srcLimit] = sourceOffhandSlot;
                for (int slot : candidateSlots) {
                    var stack = source.getItem(slot);
                    if (stack.isEmpty()) continue;
                    String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                    int reqCount = stack.getCount();
                    int moved = KikoContainers.insert(target, dstLimit, stack, reqCount);
                    if (moved > 0) {
                        stack.shrink(moved);
                        if (stack.isEmpty()) source.setItem(slot, ItemStack.EMPTY);
                    }
                    totalRequested += reqCount;
                    totalMoved += moved;
                    int[] acc = movedByItem.computeIfAbsent(id, k -> new int[2]);
                    acc[0] += reqCount;
                    acc[1] += moved;
                }
                if (totalMoved > 0) {
                    source.setChanged();
                    target.setChanged();
                }
                var outcomes = new ArrayList<ItemOutcome>(movedByItem.size());
                for (var entry : movedByItem.entrySet()) {
                    int req = entry.getValue()[0];
                    int mv = entry.getValue()[1];
                    outcomes.add(new ItemOutcome(entry.getKey(), req, mv, Math.max(0, req - mv)));
                }
                return new BatchResult(totalRequested, totalMoved, Math.max(0, totalRequested - totalMoved),
                    List.copyOf(outcomes), null);
            }
            return transferFromPlayerSource(source, sourceStorageSlots, sourceOffhandSlot,
                target, dstLimit, false, requests);
        }

        private static BatchResult transferFromPlayerSource(Container source, int sourceStorageSlots, int sourceOffhandSlot,
                                                            Container target, int targetLimit, boolean targetIsShulkerBlock,
                                                            List<ItemRequest> requests) {
            String reqErr = validateRequests(requests, MAX_BATCH_ITEMS, true);
            if (reqErr != null) return BatchResult.fail(reqErr);
            for (ItemRequest req : requests) {
                String slotErr = KikoContainers.validatePlayerSlots(
                    req.slots(), sourceStorageSlots, sourceOffhandSlot, source.getContainerSize());
                if (slotErr != null) return BatchResult.fail(slotErr);
            }
            if (targetIsShulkerBlock) {
                for (ItemRequest req : requests) {
                    if (req.itemId() != null) {
                        if (!KikoShulkerOps.canPutItem(BuiltInRegistries.ITEM.getValue(req.itemId()))) {
                            return BatchResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中：" + req.itemId());
                        }
                    } else {
                        for (int slot : req.slots()) {
                            var stack = source.getItem(slot);
                            if (!stack.isEmpty() && !KikoShulkerOps.canPutStack(stack)) {
                                return BatchResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中："
                                    + BuiltInRegistries.ITEM.getKey(stack.getItem()));
                            }
                        }
                    }
                }
            }

            int srcLimit = Math.min(Math.max(0, sourceStorageSlots), source.getContainerSize());
            var outcomes = new ArrayList<ItemOutcome>(requests.size());
            int totalRequested = 0;
            int totalMoved = 0;

            for (ItemRequest req : requests) {
                int moved = 0;
                if (!req.slots().isEmpty()) {
                    for (int slot : req.slots()) {
                        if (moved >= req.count()) break;
                        moved += moveSlotToContainer(source, slot, target, targetLimit,
                            targetIsShulkerBlock, req.itemId(), req.count() - moved);
                    }
                } else {
                    for (int slot = 0; slot < srcLimit && moved < req.count(); slot++) {
                        moved += moveSlotToContainer(source, slot, target, targetLimit,
                            targetIsShulkerBlock, req.itemId(), req.count() - moved);
                    }
                    if (moved < req.count() && sourceOffhandSlot >= srcLimit
                        && sourceOffhandSlot < source.getContainerSize()) {
                        moved += moveSlotToContainer(source, sourceOffhandSlot, target, targetLimit,
                            targetIsShulkerBlock, req.itemId(), req.count() - moved);
                    }
                }
                totalRequested = Math.clamp((long) totalRequested + req.count(), 0, Integer.MAX_VALUE);
                totalMoved += moved;
                String itemLabel = req.itemId() == null ? "" : req.itemId().toString();
                outcomes.add(new ItemOutcome(itemLabel, req.count(), moved, req.count() - moved));
            }

            if (totalMoved > 0) {
                source.setChanged();
                target.setChanged();
            }
            return new BatchResult(totalRequested, totalMoved, Math.max(0, totalRequested - totalMoved),
                List.copyOf(outcomes), null);
        }

        public static BatchResult batchTake(Container from, Container to, int toStorageSlots,
                                            List<ItemRequest> requests) {
            String reqErr = validateRequests(requests, MAX_BATCH_ITEMS, true);
            if (reqErr != null) return BatchResult.fail(reqErr);
            int fromSize = from.getContainerSize();
            for (ItemRequest req : requests) {
                String slotErr = KikoContainers.validateSlots(req.slots(), fromSize);
                if (slotErr != null) return BatchResult.fail(slotErr);
            }

            int destLimit = Math.min(Math.max(0, toStorageSlots), to.getContainerSize());
            var outcomes = new ArrayList<ItemOutcome>(requests.size());
            int totalRequested = 0;
            int totalMoved = 0;

            for (ItemRequest req : requests) {
                int moved = KikoContainers.take(from, to, destLimit, req.itemId(), req.count(), req.slots());
                totalRequested = Math.clamp((long) totalRequested + req.count(), 0, Integer.MAX_VALUE);
                totalMoved += moved;
                String itemLabel = req.itemId() == null ? "" : req.itemId().toString();
                outcomes.add(new ItemOutcome(itemLabel, req.count(), moved, req.count() - moved));
            }
            return new BatchResult(totalRequested, totalMoved, Math.max(0, totalRequested - totalMoved),
                List.copyOf(outcomes), null);
        }

        public static ShulkerContainerResult transferBetweenContainerAndShulker(
                String direction,
                Container worldContainer, boolean worldContainerIsShulkerBlock,
                Container shulkerHost, int shulkerHostStorageSlots, int shulkerSlot,
                boolean sameContainer,
                List<ItemRequest> requests,
                ServerPlayer opener) {
            if (!"container_to_shulker".equals(direction) && !"shulker_to_container".equals(direction)) {
                return ShulkerContainerResult.fail("不支持的转移方向。");
            }
            String reqErr = validateRequests(requests, MAX_SHULKER_TRANSFER_ITEMS, true);
            if (reqErr != null) return ShulkerContainerResult.fail(reqErr);
            if (shulkerSlot < 0 || shulkerSlot >= shulkerHost.getContainerSize()) {
                return ShulkerContainerResult.fail("槽位编号超出容器范围。");
            }

            var shulkerStack = shulkerHost.getItem(shulkerSlot);
            String editErr = KikoShulkerOps.checkEditable(shulkerStack, opener);
            if (editErr != null) return ShulkerContainerResult.fail(editErr);

            if (direction.equals("container_to_shulker")) {
                int worldSlots = worldContainer.getContainerSize();
                for (ItemRequest req : requests) {
                    String slotErr = KikoContainers.validateSlots(req.slots(), worldSlots);
                    if (slotErr != null) return ShulkerContainerResult.fail(slotErr);
                    if (req.itemId() != null && !KikoShulkerOps.canPutItem(BuiltInRegistries.ITEM.getValue(req.itemId()))) {
                        return ShulkerContainerResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中：" + req.itemId());
                    }
                    for (int srcSlot : req.slots()) {
                        if (sameContainer && srcSlot == shulkerSlot) {
                            return ShulkerContainerResult.fail("不能将目标潜影盒自身放入潜影盒中。");
                        }
                        if (req.itemId() == null) {
                            var candidate = worldContainer.getItem(srcSlot);
                            if (!candidate.isEmpty() && !KikoShulkerOps.canPutStack(candidate)) {
                                return ShulkerContainerResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中："
                                    + BuiltInRegistries.ITEM.getKey(candidate.getItem()));
                            }
                        }
                    }
                }

                KikoShulkerOps.TargetShulker prepared = KikoShulkerOps.prepareTargetShulker(
                    shulkerHost, shulkerSlot, shulkerHostStorageSlots);
                if (prepared.error() != null) return ShulkerContainerResult.fail(prepared.error());

                int activeSlot = prepared.activeSlot();
                ItemStack targetStack = prepared.targetStack();
                var box = KikoShulkerOps.load(targetStack);
                var outcomes = new ArrayList<ItemOutcome>(requests.size());
                int totalRequested = 0;
                int totalMoved = 0;

                for (ItemRequest req : requests) {
                    int moved = 0;
                    if (!req.slots().isEmpty()) {
                        for (int i : req.slots()) {
                            if (moved >= req.count()) break;
                            if (sameContainer && (i == shulkerSlot || i == activeSlot)) continue;
                            moved += packSlotIntoShulker(worldContainer, i, box, req.itemId(), req.count() - moved);
                        }
                    } else {
                        for (int i = 0; i < worldSlots && moved < req.count(); i++) {
                            if (sameContainer && (i == shulkerSlot || i == activeSlot)) continue;
                            moved += packSlotIntoShulker(worldContainer, i, box, req.itemId(), req.count() - moved);
                        }
                    }
                    totalRequested = Math.clamp((long) totalRequested + req.count(), 0, Integer.MAX_VALUE);
                    totalMoved += moved;
                    String itemLabel = req.itemId() == null ? "" : req.itemId().toString();
                    outcomes.add(new ItemOutcome(itemLabel, req.count(), moved, req.count() - moved));
                }

                if (totalMoved > 0) {
                    KikoShulkerOps.commitTargetShulker(shulkerHost, shulkerSlot, prepared, box);
                    worldContainer.setChanged();
                    if (shulkerHost != worldContainer) shulkerHost.setChanged();
                }

                return new ShulkerContainerResult(
                    totalMoved > 0 ? activeSlot : shulkerSlot,
                    BuiltInRegistries.ITEM.getKey(targetStack.getItem()).toString(),
                    KikoShulkerOps.countUsedSlots(box),
                    totalRequested,
                    totalMoved,
                    Math.max(0, totalRequested - totalMoved),
                    List.copyOf(outcomes),
                    null);
            }

            // 卸货方向：shulker_to_container
            if (shulkerStack.getCount() != 1) {
                return ShulkerContainerResult.fail("该槽位堆叠了多个潜影盒，无法直接取出，避免复制物品。");
            }
            for (ItemRequest req : requests) {
                String slotErr = KikoContainers.validateSlots(req.slots(), KikoShulkerOps.SLOTS);
                if (slotErr != null) return ShulkerContainerResult.fail(slotErr);
            }
            var box = KikoShulkerOps.load(shulkerStack);
            if (worldContainerIsShulkerBlock) {
                for (ItemRequest req : requests) {
                    if (req.itemId() != null) {
                        if (!KikoShulkerOps.canPutItem(BuiltInRegistries.ITEM.getValue(req.itemId()))) {
                            return ShulkerContainerResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中：" + req.itemId());
                        }
                    } else {
                        for (int srcSlot : req.slots()) {
                            var candidate = box.getItem(srcSlot);
                            if (!candidate.isEmpty() && !KikoShulkerOps.canPutStack(candidate)) {
                                return ShulkerContainerResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中："
                                    + BuiltInRegistries.ITEM.getKey(candidate.getItem()));
                            }
                        }
                    }
                }
            }

            int worldSlots = worldContainer.getContainerSize();
            int skipSlot = sameContainer ? shulkerSlot : -1;
            var outcomes = new ArrayList<ItemOutcome>(requests.size());
            int totalRequested = 0;
            int totalMoved = 0;

            for (ItemRequest req : requests) {
                int moved = 0;
                if (!req.slots().isEmpty()) {
                    for (int i : req.slots()) {
                        if (moved >= req.count()) break;
                        moved += unpackSlotFromShulker(box, i, worldContainer, worldSlots, skipSlot,
                            worldContainerIsShulkerBlock, req.itemId(), req.count() - moved);
                    }
                } else {
                    for (int i = 0; i < KikoShulkerOps.SLOTS && moved < req.count(); i++) {
                        moved += unpackSlotFromShulker(box, i, worldContainer, worldSlots, skipSlot,
                            worldContainerIsShulkerBlock, req.itemId(), req.count() - moved);
                    }
                }
                totalRequested = Math.clamp((long) totalRequested + req.count(), 0, Integer.MAX_VALUE);
                totalMoved += moved;
                String itemLabel = req.itemId() == null ? "" : req.itemId().toString();
                outcomes.add(new ItemOutcome(itemLabel, req.count(), moved, req.count() - moved));
            }

            if (totalMoved > 0) {
                KikoShulkerOps.save(shulkerStack, box);
                worldContainer.setChanged();
                if (shulkerHost != worldContainer) shulkerHost.setChanged();
            }

            return new ShulkerContainerResult(
                shulkerSlot,
                BuiltInRegistries.ITEM.getKey(shulkerStack.getItem()).toString(),
                KikoShulkerOps.countUsedSlots(box),
                totalRequested,
                totalMoved,
                Math.max(0, totalRequested - totalMoved),
                List.copyOf(outcomes),
                null);
        }

        private static String validateRequests(List<ItemRequest> requests, int maxItems, boolean allowEmptyItemWithSlots) {
            if (requests == null || requests.isEmpty()) return "物品列表不能为空。";
            if (requests.size() > maxItems) return "单次最多操作 " + maxItems + " 项物品。";
            for (ItemRequest req : requests) {
                if (req == null) return "未知物品 ID：null";
                boolean hasSlots = req.slots() != null && !req.slots().isEmpty();
                if (req.itemId() == null) {
                    if (!allowEmptyItemWithSlots || !hasSlots) return "未指定槽位时必须提供有效的物品 ID。";
                } else if (!BuiltInRegistries.ITEM.containsKey(req.itemId())) {
                    return "未知物品 ID：" + req.itemId();
                }
                if (req.count() <= 0) return "数量必须为正整数。";
            }
            return null;
        }

        private static int packSlotIntoShulker(Container worldContainer, int slot, Container box, Identifier itemId, int limit) {
            if (limit <= 0) return 0;
            var stack = worldContainer.getItem(slot);
            if (stack.isEmpty()) return 0;
            if (itemId != null && !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(itemId)) return 0;
            if (!KikoShulkerOps.canPutStack(stack)) return 0;
            int inserted = KikoContainers.insert(box, KikoShulkerOps.SLOTS, stack, Math.min(limit, stack.getCount()));
            if (inserted > 0) worldContainer.removeItem(slot, inserted);
            return inserted;
        }

        private static int unpackSlotFromShulker(Container box, int slot, Container worldContainer, int worldSlots,
                                                 int skipSlot, boolean worldContainerIsShulkerBlock,
                                                 Identifier itemId, int limit) {
            if (limit <= 0) return 0;
            var stack = box.getItem(slot);
            if (stack.isEmpty()) return 0;
            if (itemId != null && !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(itemId)) return 0;
            if (worldContainerIsShulkerBlock && !KikoShulkerOps.canPutStack(stack)) return 0;
            int inserted = KikoContainers.insertSkipping(worldContainer, worldSlots, skipSlot, stack, Math.min(limit, stack.getCount()));
            if (inserted > 0) box.removeItem(slot, inserted);
            return inserted;
        }

        private static int moveSlotToContainer(Container source, int slot, Container target, int targetSlots,
                                               boolean targetIsShulkerBlock, Identifier itemId, int limit) {
            if (slot < 0 || slot >= source.getContainerSize() || limit <= 0) return 0;
            var stack = source.getItem(slot);
            if (stack.isEmpty()) return 0;
            if (itemId != null && !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(itemId)) return 0;
            if (targetIsShulkerBlock && !KikoShulkerOps.canPutStack(stack)) return 0;
            int inserted = KikoContainers.insert(target, targetSlots, stack, Math.min(limit, stack.getCount()));
            if (inserted > 0) source.removeItem(slot, inserted);
            return inserted;
        }
    }
}
