package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.LockCode;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 潜影盒物品检视、组件读写、堆叠空盒防复制安全拆分及免放置存取核心实现。
 */
public sealed class KikoShulkerOps permits KikoWorld.ShulkerItems {
    public static final int SLOTS = ShulkerBoxBlockEntity.CONTAINER_SIZE;

    protected KikoShulkerOps() {}

    /** 潜影盒单次存取结果。 */
    public record TransferResult(int slot, String shulkerItem, int moved, int remaining, int usedSlots, String error) {
        public static TransferResult fail(String message) {
            return new TransferResult(-1, null, 0, 0, 0, message);
        }
    }

    /** 堆叠空潜影盒安全拆分准备结果（供单盒存入与容器批量装箱共用）。 */
    record TargetShulker(int activeSlot, ItemStack targetStack, boolean splitFromStack, String error) {}

    public static boolean isShulkerBox(ItemStack stack) {
        return !stack.isEmpty()
            && stack.getItem() instanceof BlockItem blockItem
            && blockItem.getBlock() instanceof ShulkerBoxBlock;
    }

    public static boolean canPutItem(Item item) {
        return item.canFitInsideContainerItems() && !(Block.byItem(item) instanceof ShulkerBoxBlock);
    }

    public static boolean canPutStack(ItemStack stack) {
        return !stack.isEmpty() && canPutItem(stack.getItem());
    }

    public static String playerSlotName(int slot) {
        var equipment = Inventory.EQUIPMENT_SLOT_MAPPING.get(slot);
        if (equipment != null) return equipment.getName();
        if (Inventory.isHotbarSlot(slot)) return "hotbar_" + (slot + 1);
        return "inventory_" + (slot - Inventory.SELECTION_SIZE + 1);
    }

    public static SimpleContainer load(ItemStack shulkerStack) {
        var items = NonNullList.withSize(SLOTS, ItemStack.EMPTY);
        var contents = shulkerStack.get(DataComponents.CONTAINER);
        if (contents != null) contents.copyInto(items);
        var box = new SimpleContainer(SLOTS);
        for (int i = 0; i < SLOTS; i++) {
            if (!items.get(i).isEmpty()) box.setItem(i, items.get(i));
        }
        return box;
    }

    public static void save(ItemStack shulkerStack, SimpleContainer box) {
        var list = new ArrayList<ItemStack>(SLOTS);
        for (int i = 0; i < SLOTS; i++) {
            list.add(box.getItem(i));
        }
        shulkerStack.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(list));
    }

    public static int countUsedSlots(SimpleContainer box) {
        int used = 0;
        for (int i = 0; i < SLOTS; i++) {
            if (!box.getItem(i).isEmpty()) used++;
        }
        return used;
    }

    /**
     * 累加单个物品堆内部的容器组件（潜影盒等）及收纳袋组件（Bundle）物品数量（乘以外层堆叠数）。
     */
    static void accumulateNestedItems(ItemStack stack, Map<String, Integer> nested) {
        var contents = stack.get(DataComponents.CONTAINER);
        if (contents != null) {
            int multiplier = stack.getCount();
            for (var inside : contents.nonEmptyItems()) {
                nested.merge(BuiltInRegistries.ITEM.getKey(inside.item().value()).toString(),
                    inside.count() * multiplier, Integer::sum);
            }
        }
        var bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
        if (bundle != null && !bundle.isEmpty()) {
            int multiplier = stack.getCount();
            for (var inside : bundle.items()) {
                nested.merge(BuiltInRegistries.ITEM.getKey(inside.item().value()).toString(),
                    inside.count() * multiplier, Integer::sum);
            }
        }
    }

    /**
     * 当目标槽位存在堆叠空潜影盒（如 Carpet 空潜影盒堆叠规则）时，预先定位可用空槽并准备单盒副本；
     * 若堆叠了多个非空潜影盒则直接拒绝操作以防复制物品。
     */
    static TargetShulker prepareTargetShulker(Container host, int hostSlot, int hostStorageSlots) {
        ItemStack shulkerStack = host.getItem(hostSlot);
        if (shulkerStack.getCount() <= 1) {
            return new TargetShulker(hostSlot, shulkerStack, false, null);
        }
        var contents = shulkerStack.get(DataComponents.CONTAINER);
        if (contents != null && contents.nonEmptyItems().iterator().hasNext()) {
            return new TargetShulker(-1, null, false, "该槽位堆叠了多个非空潜影盒，为避免复制物品已拒绝操作。");
        }
        int freeSlot = -1;
        int limit = Math.min(Math.max(0, hostStorageSlots), host.getContainerSize());
        for (int i = 0; i < limit; i++) {
            if (host.getItem(i).isEmpty()) {
                freeSlot = i;
                break;
            }
        }
        if (freeSlot < 0) {
            return new TargetShulker(-1, null, false, "该槽位堆叠了多个潜影盒且没有空槽可拆分，请先腾出一个空槽。");
        }
        return new TargetShulker(freeSlot, shulkerStack.copyWithCount(1), true, null);
    }

    /**
     * 在实际存入物品后保存潜影盒内容，并在发生过堆叠拆分时扣减原堆叠并将新单盒写入空槽。
     */
    static void commitTargetShulker(Container host, int originalSlot, TargetShulker prepared, SimpleContainer box) {
        save(prepared.targetStack(), box);
        if (prepared.splitFromStack()) {
            host.getItem(originalSlot).shrink(1);
            host.setItem(prepared.activeSlot(), prepared.targetStack());
        }
    }

    public static Map<String, Object> inspectSlot(Container host, int slot, boolean isPlayerInventory) {
        var stack = host.getItem(slot);
        var row = new LinkedHashMap<String, Object>();
        row.put("slot", slot);
        if (isPlayerInventory) row.put("slot_name", playerSlotName(slot));
        row.put("shulker_item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        row.put("count", stack.getCount());
        var customName = stack.get(DataComponents.CUSTOM_NAME);
        if (customName != null) row.put("custom_name", customName.getString());
        var lock = stack.get(DataComponents.LOCK);
        if (lock != null && !lock.equals(LockCode.NO_LOCK)) row.put("locked", true);
        if (stack.has(DataComponents.CONTAINER_LOOT)) {
            row.put("loot_ungenerated", true);
            row.put("total_slots", SLOTS);
            return row;
        }
        var box = load(stack);
        row.put("used_slots", countUsedSlots(box));
        row.put("total_slots", SLOTS);
        row.putAll(KikoContainers.summarize(box));
        var slotRows = KikoContainers.summarizeSlots(box);
        if (!slotRows.isEmpty()) row.put("slots", slotRows);
        return row;
    }

    public static Map<String, Object> list(Container host, boolean isPlayerInventory, int targetSlot) {
        if (targetSlot >= 0) {
            if (targetSlot >= host.getContainerSize()) return Map.of("error", "槽位编号超出容器范围。");
            if (!isShulkerBox(host.getItem(targetSlot))) return Map.of("error", "指定槽位不是潜影盒。");
            return Map.of("shulker_boxes", List.of(inspectSlot(host, targetSlot, isPlayerInventory)), "count", 1);
        }
        var boxes = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < host.getContainerSize(); i++) {
            if (isShulkerBox(host.getItem(i))) {
                boxes.add(inspectSlot(host, i, isPlayerInventory));
            }
        }
        return Map.of("shulker_boxes", boxes, "count", boxes.size());
    }

    public static String checkEditable(ItemStack shulkerStack, ServerPlayer opener) {
        if (!isShulkerBox(shulkerStack)) return "指定槽位不是潜影盒。";
        if (shulkerStack.has(DataComponents.CONTAINER_LOOT)) return "该潜影盒的战利品尚未生成，无法存取。";
        var lock = shulkerStack.get(DataComponents.LOCK);
        if (lock != null && !lock.equals(LockCode.NO_LOCK) && (opener == null || !lock.canUnlock(opener))) {
            return "该潜影盒已上锁，无法存取。";
        }
        return null;
    }

    public static TransferResult take(Container host, int hostSlot, Container destination, int destStorageSlots,
                                      Identifier itemId, int requested, ServerPlayer opener) {
        return take(host, hostSlot, destination, destStorageSlots, itemId, requested, opener, List.of());
    }

    public static TransferResult take(Container host, int hostSlot, Container destination, int destStorageSlots,
                                      Identifier itemId, int requested, ServerPlayer opener, List<Integer> sourceSlots) {
        if (hostSlot < 0 || hostSlot >= host.getContainerSize()) return TransferResult.fail("槽位编号超出容器范围。");
        var shulkerStack = host.getItem(hostSlot);
        String err = checkEditable(shulkerStack, opener);
        if (err != null) return TransferResult.fail(err);
        if (shulkerStack.getCount() != 1) {
            return TransferResult.fail("该槽位堆叠了多个潜影盒，无法直接取出，避免复制物品。");
        }
        List<Integer> slots = sourceSlots == null || sourceSlots.isEmpty() ? List.of() : List.copyOf(new LinkedHashSet<>(sourceSlots));
        if (itemId == null && slots.isEmpty()) {
            return TransferResult.fail("未指定来源槽位时必须提供有效的物品 ID。");
        }
        String slotErr = KikoContainers.validateSlots(slots, SLOTS);
        if (slotErr != null) return TransferResult.fail(slotErr);
        var box = load(shulkerStack);
        int moved = KikoContainers.take(box, destination, destStorageSlots, itemId, requested, slots);
        if (moved > 0) {
            save(shulkerStack, box);
            host.setChanged();
            destination.setChanged();
        }
        return new TransferResult(hostSlot, BuiltInRegistries.ITEM.getKey(shulkerStack.getItem()).toString(),
            moved, requested - moved, countUsedSlots(box), null);
    }

    public static TransferResult put(Container host, int hostSlot, int hostStorageSlots,
                                     Container source, int sourceStorageSlots, int sourceOffhandSlot,
                                     Identifier itemId, int requested, ServerPlayer opener, boolean sameInventory) {
        return put(host, hostSlot, hostStorageSlots, source, sourceStorageSlots, sourceOffhandSlot,
            itemId, requested, opener, sameInventory, List.of());
    }

    public static TransferResult put(Container host, int hostSlot, int hostStorageSlots,
                                     Container source, int sourceStorageSlots, int sourceOffhandSlot,
                                     Identifier itemId, int requested, ServerPlayer opener, boolean sameInventory,
                                     List<Integer> sourceSlots) {
        List<Integer> slots = sourceSlots == null || sourceSlots.isEmpty() ? List.of() : List.copyOf(new LinkedHashSet<>(sourceSlots));
        if (itemId == null && slots.isEmpty()) {
            return TransferResult.fail("未指定来源槽位时必须提供有效的物品 ID。");
        }
        if (itemId != null && !canPutItem(BuiltInRegistries.ITEM.getValue(itemId))) {
            return TransferResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中。");
        }
        String slotErr = KikoContainers.validatePlayerSlots(slots, sourceStorageSlots, sourceOffhandSlot, source.getContainerSize());
        if (slotErr != null) return TransferResult.fail(slotErr);
        if (hostSlot < 0 || hostSlot >= host.getContainerSize()) return TransferResult.fail("槽位编号超出容器范围。");
        var shulkerStack = host.getItem(hostSlot);
        String err = checkEditable(shulkerStack, opener);
        if (err != null) return TransferResult.fail(err);
        for (int srcSlot : slots) {
            if (sameInventory && srcSlot == hostSlot) {
                return TransferResult.fail("不能将目标潜影盒自身放入潜影盒中。");
            }
            var candidate = source.getItem(srcSlot);
            if (!candidate.isEmpty() && !canPutStack(candidate)) {
                return TransferResult.fail("原版规则不允许将该物品（如潜影盒）放入潜影盒中："
                    + BuiltInRegistries.ITEM.getKey(candidate.getItem()));
            }
        }

        TargetShulker prepared = prepareTargetShulker(host, hostSlot, hostStorageSlots);
        if (prepared.error() != null) return TransferResult.fail(prepared.error());

        int activeSlot = prepared.activeSlot();
        ItemStack targetStack = prepared.targetStack();
        var box = load(targetStack);
        int moved = 0;
        if (!slots.isEmpty()) {
            for (int srcSlot : slots) {
                if (moved >= requested) break;
                if (sameInventory && (srcSlot == hostSlot || srcSlot == activeSlot)) continue;
                moved += moveSlotIntoBox(source, srcSlot, box, itemId, requested - moved);
            }
        } else {
            int srcLimit = Math.min(sourceStorageSlots, source.getContainerSize());
            for (int i = 0; i < srcLimit && moved < requested; i++) {
                if (sameInventory && (i == hostSlot || i == activeSlot)) continue;
                moved += moveSlotIntoBox(source, i, box, itemId, requested - moved);
            }
            if (moved < requested && sourceOffhandSlot >= 0 && sourceOffhandSlot < source.getContainerSize()
                && (!sameInventory || (sourceOffhandSlot != hostSlot && sourceOffhandSlot != activeSlot))) {
                moved += moveSlotIntoBox(source, sourceOffhandSlot, box, itemId, requested - moved);
            }
        }

        if (moved > 0) {
            commitTargetShulker(host, hostSlot, prepared, box);
            host.setChanged();
            source.setChanged();
        }
        return new TransferResult(moved > 0 ? activeSlot : hostSlot,
            BuiltInRegistries.ITEM.getKey(targetStack.getItem()).toString(),
            moved, requested - moved, countUsedSlots(box), null);
    }

    private static int moveSlotIntoBox(Container source, int slot, SimpleContainer box, Identifier itemId, int limit) {
        var stack = source.getItem(slot);
        if (stack.isEmpty()) return 0;
        if (itemId != null && !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(itemId)) return 0;
        if (!canPutStack(stack)) return 0;
        int inserted = KikoContainers.insert(box, SLOTS, stack, Math.min(limit, stack.getCount()));
        if (inserted > 0) source.removeItem(slot, inserted);
        return inserted;
    }

    /**
     * 读取麦泽背包、在线玩家背包或已加载世界容器内的潜影盒物品清单。
     */
    static Map<String, Object> readShulkerBoxes(CommandSourceStack source, KikoPlayer kikoActor, JsonObject args) {
        var server = source.getServer();
        String where = args.get("source").getAsString();
        int targetSlot = args.get("slot").getAsInt();
        var result = new LinkedHashMap<String, Object>();
        result.put("source", where);
        switch (where) {
            case "kiko" -> {
                if (kikoActor == null || kikoActor.isRemoved() || kikoActor.isDeadOrDying()) {
                    return Map.of("error", "麦泽尚未就位。");
                }
                var data = list(kikoActor.getInventory(), true, targetSlot);
                if (data.containsKey("error")) return data;
                result.put("player", kikoActor.getGameProfile().name());
                result.putAll(data);
                return result;
            }
            case "player" -> {
                String name = args.get("player").getAsString().strip();
                var players = server.getPlayerList();
                boolean self = name.isEmpty() || name.equals("@s");
                if (self && source.getPlayer() == null) return Map.of("error", "请指定要查询的在线玩家名。");
                var player = self ? players.getPlayer(source.getPlayer().getUUID()) : players.getPlayerByName(name);
                if (player == null) return Map.of("error", "找不到这名在线玩家。");
                var data = list(player.getInventory(), true, targetSlot);
                if (data.containsKey("error")) return data;
                result.put("player", player.getGameProfile().name());
                result.putAll(data);
                return result;
            }
            case "container" -> {
                var level = source.getLevel();
                String dimension = args.get("dimension").getAsString();
                if (!dimension.isBlank()) {
                    var id = Identifier.tryParse(dimension.strip());
                    level = id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
                    if (level == null) return Map.of("error", "找不到这个已加载的维度。");
                }
                int x = args.get("x").getAsInt(), y = args.get("y").getAsInt(), z = args.get("z").getAsInt();
                var opened = KikoContainers.openContainer(level, new BlockPos(x, y, z), null, false);
                if (opened.error() != null) return Map.of("error", opened.error());
                var data = list(opened.inventory(), false, targetSlot);
                if (data.containsKey("error")) return data;
                result.put("dimension", level.dimension().identifier().toString());
                result.put("position", List.of(x, y, z));
                result.put("block", BuiltInRegistries.BLOCK.getKey(opened.block()).toString());
                result.putAll(data);
                return result;
            }
            default -> {
                return Map.of("error", "不支持的潜影盒来源类型。");
            }
        }
    }

    /**
     * 免放置对麦泽背包或半径 4 格内世界容器里的潜影盒物品执行单类存取。
     */
    static Map<String, Object> shulkerBoxTransfer(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (kiko == null || kiko.isRemoved() || kiko.isDeadOrDying()) return Map.of("error", "麦泽尚未就位。");

        String rawItem = KikoWorldJson.stringArg(args, "item", "");
        var parsedSlots = KikoContainers.parseSlotList(args, "source_slots");
        if (parsedSlots.error() != null) return Map.of("error", parsedSlots.error());
        List<Integer> sourceSlots = parsedSlots.slots();
        Identifier itemId = null;
        if (!rawItem.isEmpty()) {
            itemId = Identifier.tryParse(rawItem);
            if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) return Map.of("error", "未知物品 ID。");
        } else if (sourceSlots.isEmpty()) {
            return Map.of("error", "未指定来源槽位时必须提供有效的物品 ID。");
        }
        int requested = args.get("count").getAsInt();
        if (requested <= 0) return Map.of("error", "数量必须为正整数。");
        int slot = args.get("slot").getAsInt();
        String location = args.get("location").getAsString();
        String action = args.get("action").getAsString();
        if (!action.equals("take") && !action.equals("put")) return Map.of("error", "不支持的操作类型。");

        Container host;
        int hostStorageSlots;
        boolean sameInventory;
        var result = new LinkedHashMap<String, Object>();
        result.put("location", location);
        result.put("action", action);

        var kikoInv = kiko.getInventory();
        int kikoStorageSlots = kikoInv.getNonEquipmentItems().size();

        if (location.equals("kiko_inventory")) {
            host = kikoInv;
            hostStorageSlots = kikoStorageSlots;
            sameInventory = true;
            result.put("player", kiko.getGameProfile().name());
        } else if (location.equals("container")) {
            ServerLevel level = kiko.level();
            String dimension = args.get("dimension").getAsString();
            if (!dimension.isBlank()) {
                var dimId = Identifier.tryParse(dimension.strip());
                level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                if (level == null) return Map.of("error", "找不到这个已加载的维度。");
            }
            if (level != kiko.level()) return Map.of("error", "容器不在麦泽当前所在维度。");
            int x = args.get("x").getAsInt(), y = args.get("y").getAsInt(), z = args.get("z").getAsInt();
            var opened = KikoContainers.openContainer(level, new BlockPos(x, y, z), kiko, true);
            if (opened.error() != null) return Map.of("error", opened.error());
            host = opened.inventory();
            hostStorageSlots = host.getContainerSize();
            sameInventory = false;
            result.put("dimension", level.dimension().identifier().toString());
            result.put("position", List.of(x, y, z));
            result.put("block", BuiltInRegistries.BLOCK.getKey(opened.block()).toString());
        } else {
            return Map.of("error", "不支持的潜影盒位置类型。");
        }

        TransferResult transfer = action.equals("take")
            ? take(host, slot, kikoInv, kikoStorageSlots, itemId, requested, kiko, sourceSlots)
            : put(host, slot, hostStorageSlots, kikoInv, kikoStorageSlots, Inventory.SLOT_OFFHAND,
                itemId, requested, kiko, sameInventory, sourceSlots);
        if (transfer.error() != null) return Map.of("error", transfer.error());
        if (transfer.moved() > 0) kiko.containerMenu.broadcastChanges();

        result.put("slot", transfer.slot());
        if (sameInventory) result.put("slot_name", playerSlotName(transfer.slot()));
        result.put("shulker_item", transfer.shulkerItem());
        result.put("item", itemId == null ? "" : itemId.toString());
        if (!sourceSlots.isEmpty()) result.put("source_slots", sourceSlots);
        result.put("requested", requested);
        result.put("moved", transfer.moved());
        result.put("remaining", transfer.remaining());
        result.put("shulker_used_slots", transfer.usedSlots());
        result.put("shulker_total_slots", SLOTS);
        return result;
    }
}
