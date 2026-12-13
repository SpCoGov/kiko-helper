package top.spco.kiko.world;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.ai.OpenAi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 世界容器打开校验、双箱配对去重、多容器内容聚合与槽位级存取操作核心实现。
 */
public sealed class KikoContainers permits KikoWorld.Containers {
    public static final double INTERACT_RADIUS = 4.0;
    public static final int MAX_REGION_SPAN = 128;
    public static final int MAX_DETAIL_CONTAINERS = 64;
    public static final int MAX_TAKE_SLOTS = 54;

    private static final int MAX_DETAIL_CHARS = 18_000;
    private static final int MAX_SKIPPED_DETAILS = 20;

    protected KikoContainers() {}

    /** 单个已扫描世界容器（或被跳过容器）记录。 */
    public record Entry(BlockPos pos, BlockPos mate, String block, Container inventory, String skippedReason) {}

    /** 槽位编号列表解析结果。 */
    public record ParsedSlotList(List<Integer> slots, String error) {}

    /**
     * 按原版规则打开指定方块坐标处的箱子、双箱、木桶或潜影盒（校验区块加载、交互距离、战利品表、容器锁与上方阻挡）。
     */
    static KikoWorld.OpenedContainer openContainer(ServerLevel level, BlockPos pos, ServerPlayer opener, boolean checkReach) {
        if (level == null || !level.isLoaded(pos)) {
            return new KikoWorld.OpenedContainer(null, null, "容器所在维度或区块未加载。");
        }
        var state = level.getBlockState(pos);
        var block = state.getBlock();
        BlockPos mate = block instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
            ? pos.relative(ChestBlock.getConnectedDirection(state)) : null;
        if (checkReach && opener != null) {
            Vec3 eye = opener.getEyePosition();
            if (!withinReach(eye, pos) && (mate == null || !withinReach(eye, mate))) {
                double dist = Math.sqrt(distanceSqr(eye, pos));
                if (mate != null) dist = Math.min(dist, Math.sqrt(distanceSqr(eye, mate)));
                return new KikoWorld.OpenedContainer(null, null,
                    String.format(Locale.ROOT, "目标容器超出 %s %.0f 格交互范围（当前距离约 %.1f 格）。",
                        opener.getGameProfile().name(), INTERACT_RADIUS, dist));
            }
        }
        Container inventory;
        if (block instanceof ChestBlock chest) {
            if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity primary)) {
                return new KikoWorld.OpenedContainer(null, null, "目标坐标处没有有效的箱子。");
            }
            // 读取或拿取物品会触发尚未打开的战利品箱生成，因此必须先检查双箱两侧
            if (primary.getLootTable() != null) return new KikoWorld.OpenedContainer(null, null, "容器的战利品尚未生成。");
            if (opener != null && !primary.canOpen(opener)) return new KikoWorld.OpenedContainer(null, null, "箱子已上锁，无法打开。");
            int expectedSlots = primary.getContainerSize();
            if (mate != null) {
                if (!level.isLoaded(mate) || !(level.getBlockEntity(mate) instanceof ChestBlockEntity secondary)) {
                    return new KikoWorld.OpenedContainer(null, null, "双箱另一侧未加载或已丢失。");
                }
                if (secondary.getLootTable() != null) return new KikoWorld.OpenedContainer(null, null, "容器的战利品尚未生成。");
                if (opener != null && !secondary.canOpen(opener)) return new KikoWorld.OpenedContainer(null, null, "箱子已上锁，无法打开。");
                expectedSlots += secondary.getContainerSize();
            }
            // 原版 ChestBlock.getContainer(..., false) 会检查双箱两侧上方红石导体方块与坐着的猫
            inventory = ChestBlock.getContainer(chest, state, level, pos, false);
            if (inventory == null || inventory.getContainerSize() != expectedSlots) {
                return new KikoWorld.OpenedContainer(null, null, "箱子上方受阻（存在红石导体方块或坐着的猫），无法打开。");
            }
        } else if (block instanceof BarrelBlock) {
            if (!(level.getBlockEntity(pos) instanceof BarrelBlockEntity barrel)) {
                return new KikoWorld.OpenedContainer(null, null, "目标坐标处没有有效的木桶。");
            }
            if (barrel.getLootTable() != null) return new KikoWorld.OpenedContainer(null, null, "容器的战利品尚未生成。");
            if (opener != null && !barrel.canOpen(opener)) return new KikoWorld.OpenedContainer(null, null, "木桶已上锁，无法打开。");
            inventory = barrel;
        } else if (block instanceof ShulkerBoxBlock) {
            if (!(level.getBlockEntity(pos) instanceof ShulkerBoxBlockEntity shulker)) {
                return new KikoWorld.OpenedContainer(null, null, "目标坐标处没有有效的潜影盒。");
            }
            if (shulker.getLootTable() != null) return new KikoWorld.OpenedContainer(null, null, "容器的战利品尚未生成。");
            if (opener != null && !shulker.canOpen(opener)) return new KikoWorld.OpenedContainer(null, null, "潜影盒已上锁，无法打开。");
            // 与原版 ShulkerBoxBlock.canOpen 一致：关闭状态下检查顶面外 0.5 格内是否有方块或固体碰撞实体阻挡
            if (shulker.getAnimationStatus() == ShulkerBoxBlockEntity.AnimationStatus.CLOSED
                && !level.noCollision(Shulker.getProgressDeltaAabb(1.0F, state.getValue(ShulkerBoxBlock.FACING),
                    0.0F, 0.5F, Vec3.atBottomCenterOf(pos)).deflate(1.0E-6))) {
                return new KikoWorld.OpenedContainer(null, null, "潜影盒顶面受阻，无法打开。");
            }
            inventory = shulker;
        } else {
            return new KikoWorld.OpenedContainer(null, null, "目标坐标处不是箱子、木桶或潜影盒。");
        }
        return new KikoWorld.OpenedContainer(block, inventory, null);
    }

    /**
     * 对候选容器坐标按 Y/Z/X 稳定排序，去重相连双箱的另一半并依次只读打开（供区域扫描与仓库清点共用）。
     */
    static List<Entry> collectContainerEntries(ServerLevel level, List<BlockPos> candidates) {
        candidates.sort(Comparator.comparingInt((BlockPos pos) -> pos.getY())
            .thenComparingInt(pos -> pos.getZ())
            .thenComparingInt(pos -> pos.getX()));

        var visited = new HashSet<BlockPos>();
        var entries = new ArrayList<Entry>(candidates.size());
        for (BlockPos pos : candidates) {
            if (!visited.add(pos)) continue;
            var state = level.getBlockState(pos);
            var block = state.getBlock();
            BlockPos mate = block instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                ? pos.relative(ChestBlock.getConnectedDirection(state)) : null;
            if (mate != null) visited.add(mate);
            var opened = openContainer(level, pos, null, false);
            var blockId = BuiltInRegistries.BLOCK.getKey(block);
            String blockName = blockId.getNamespace().equals(Identifier.DEFAULT_NAMESPACE)
                ? blockId.getPath() : blockId.toString();
            entries.add(new Entry(pos, mate, blockName, opened.inventory(), opened.error()));
        }
        return entries;
    }

    /**
     * 判断同一维度内两个坐标是否指向同一个世界容器（含同一组双箱的左右两格）。
     */
    static boolean sameWorldContainer(ServerLevel level, BlockPos posA, BlockPos posB) {
        if (posA.equals(posB)) return true;
        if (!level.isLoaded(posA)) return false;
        var state = level.getBlockState(posA);
        if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            return posA.relative(ChestBlock.getConnectedDirection(state)).equals(posB);
        }
        return false;
    }

    public static String validateRegionBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        long sizeX = (long) maxX - minX + 1;
        long sizeY = (long) maxY - minY + 1;
        long sizeZ = (long) maxZ - minZ + 1;
        if (sizeX > MAX_REGION_SPAN || sizeY > MAX_REGION_SPAN || sizeZ > MAX_REGION_SPAN) {
            return "查询范围过大，单轴跨度最多 " + MAX_REGION_SPAN + " 格。";
        }
        return null;
    }

    public static Map<String, Object> aggregate(String dimension, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                                String mode, List<Entry> entries) {
        return aggregate(dimension, minX, minY, minZ, maxX, maxY, maxZ, mode, entries, null);
    }

    /**
     * 汇总一组世界容器的直存物品、潜影盒/收纳袋内嵌物品总量及可选逐箱明细。
     */
    public static Map<String, Object> aggregate(String dimension, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                                String mode, List<Entry> entries, String filterItemId) {
        var totals = new TreeMap<String, Integer>();
        var nestedTotals = new TreeMap<String, Integer>();
        var details = new ArrayList<Map<String, Object>>();
        var skipped = new ArrayList<Map<String, Object>>();
        boolean includeDetails = mode.equals("details");
        int readable = 0;
        int nonEmpty = 0;
        int empty = 0;
        int skippedCount = 0;
        int detailChars = 0;
        boolean detailsTruncated = false;

        for (Entry entry : entries) {
            if (entry.skippedReason() != null) {
                skippedCount++;
                if (includeDetails && skipped.size() < MAX_SKIPPED_DETAILS) {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("position", List.of(entry.pos().getX(), entry.pos().getY(), entry.pos().getZ()));
                    if (entry.mate() != null) {
                        row.put("mate", List.of(entry.mate().getX(), entry.mate().getY(), entry.mate().getZ()));
                    }
                    row.put("block", entry.block());
                    row.put("reason", entry.skippedReason());
                    skipped.add(row);
                }
                continue;
            }
            readable++;
            var summary = summarize(entry.inventory());
            @SuppressWarnings("unchecked")
            var rawItems = (Map<String, Integer>) summary.get("items");
            @SuppressWarnings("unchecked")
            var rawNested = (Map<String, Integer>) summary.get("nested_items");
            Map<String, Integer> items;
            Map<String, Integer> nested;
            if (filterItemId == null) {
                items = rawItems;
                nested = rawNested;
            } else {
                items = new TreeMap<>();
                Integer directCount = rawItems.get(filterItemId);
                if (directCount != null) items.put(filterItemId, directCount);
                nested = null;
                if (rawNested != null) {
                    Integer nestedCount = rawNested.get(filterItemId);
                    if (nestedCount != null) {
                        nested = new TreeMap<>();
                        nested.put(filterItemId, nestedCount);
                    }
                }
            }
            items.forEach((id, count) -> totals.merge(id, count, Integer::sum));
            if (nested != null) nested.forEach((id, count) -> nestedTotals.merge(id, count, Integer::sum));
            boolean hasMatch = !items.isEmpty() || (nested != null && !nested.isEmpty());
            if (rawItems.isEmpty()) empty++;
            else nonEmpty++;
            if (!hasMatch) continue;
            if (includeDetails && !detailsTruncated) {
                var row = new LinkedHashMap<String, Object>();
                row.put("position", List.of(entry.pos().getX(), entry.pos().getY(), entry.pos().getZ()));
                if (entry.mate() != null) {
                    row.put("mate", List.of(entry.mate().getX(), entry.mate().getY(), entry.mate().getZ()));
                }
                row.put("block", entry.block());
                row.put("items", items);
                if (nested != null && !nested.isEmpty()) row.put("nested_items", nested);
                int rowSize = OpenAi.JSON.toJson(row).length() + 2;
                if (details.size() >= MAX_DETAIL_CONTAINERS || detailChars + rowSize > MAX_DETAIL_CHARS) {
                    detailsTruncated = true;
                } else {
                    details.add(row);
                    detailChars += rowSize;
                }
            }
        }

        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", dimension);
        result.put("from", List.of(minX, minY, minZ));
        result.put("to", List.of(maxX, maxY, maxZ));
        result.put("mode", mode);
        result.put("containers_total", entries.size());
        result.put("readable_containers", readable);
        result.put("non_empty_containers", nonEmpty);
        result.put("empty_containers", empty);
        result.put("skipped_containers", skippedCount);
        result.put("totals", totals);
        if (!nestedTotals.isEmpty()) result.put("nested_totals", nestedTotals);
        if (includeDetails) {
            result.put("containers", details);
            if (detailsTruncated) result.put("details_truncated", true);
            if (!skipped.isEmpty()) result.put("skipped", skipped);
        }
        return result;
    }

    public static double distanceSqr(Vec3 eye, BlockPos pos) {
        return new AABB(pos).distanceToSqr(eye);
    }

    public static boolean withinReach(Vec3 eye, BlockPos pos) {
        return distanceSqr(eye, pos) <= INTERACT_RADIUS * INTERACT_RADIUS;
    }

    /**
     * 先合并已有同类物品堆、再填充空槽位地将指定数量物品插入目标容器（避免创造模式 {@code Inventory.add} 吞溢出物品）。
     */
    public static int insert(Container to, int storageSlots, ItemStack stack, int count) {
        return insertSkipping(to, storageSlots, -1, stack, count);
    }

    public static int insert(Inventory to, ItemStack stack, int count) {
        return insert(to, to.getNonEquipmentItems().size(), stack, count);
    }

    /**
     * 向目标容器插入物品并跳过指定槽位（用于从同一箱子内的潜影盒向该箱子自身卸货时避开宿主槽位）。
     */
    static int insertSkipping(Container to, int storageSlots, int skipSlot, ItemStack stack, int count) {
        int left = count;
        int limit = Math.min(Math.max(0, storageSlots), to.getContainerSize());
        for (int pass = 0; pass < 2 && left > 0; pass++) {
            for (int slot = 0; slot < limit && left > 0; slot++) {
                if (slot == skipSlot) continue;
                var existing = to.getItem(slot);
                if (existing.isEmpty() != (pass == 1)) continue;
                if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, stack)) continue;
                int amount = Math.min(left, to.getMaxStackSize(stack) - existing.getCount());
                if (amount <= 0) continue;
                if (existing.isEmpty()) to.setItem(slot, stack.copyWithCount(amount));
                else existing.grow(amount);
                left -= amount;
            }
        }
        return count - left;
    }

    /**
     * 解析并去重 JSON 对象中的非负整数槽位数组。
     */
    public static ParsedSlotList parseSlotList(JsonObject obj, String field) {
        if (obj == null || !obj.has(field) || obj.get(field).isJsonNull()) {
            return new ParsedSlotList(List.of(), null);
        }
        if (!obj.get(field).isJsonArray()) {
            return new ParsedSlotList(List.of(), field + " 必须为槽位编号数组。");
        }
        var arr = obj.getAsJsonArray(field);
        if (arr.size() > MAX_TAKE_SLOTS) {
            return new ParsedSlotList(List.of(), "单次最多指定 " + MAX_TAKE_SLOTS + " 个槽位。");
        }
        var unique = new LinkedHashSet<Integer>(arr.size());
        for (JsonElement elem : arr) {
            Integer slot = KikoWorldJson.intArg(elem);
            if (slot == null || slot < 0) {
                return new ParsedSlotList(List.of(), "槽位编号必须为非负整数。");
            }
            unique.add(slot);
        }
        return new ParsedSlotList(List.copyOf(unique), null);
    }

    public static String validateSlots(List<Integer> slots, int containerSize) {
        if (slots == null || slots.isEmpty()) return null;
        if (slots.size() > MAX_TAKE_SLOTS) return "单次最多指定 " + MAX_TAKE_SLOTS + " 个槽位。";
        for (Integer slot : slots) {
            if (slot == null || slot < 0 || slot >= containerSize) {
                return "槽位编号超出容器范围（0–" + Math.max(0, containerSize - 1) + "）。";
            }
        }
        return null;
    }

    public static String validatePlayerSlots(List<Integer> slots, int storageSlots, int offhandSlot, int containerSize) {
        if (slots == null || slots.isEmpty()) return null;
        if (slots.size() > MAX_TAKE_SLOTS) return "单次最多指定 " + MAX_TAKE_SLOTS + " 个槽位。";
        int limit = Math.min(Math.max(0, storageSlots), containerSize);
        boolean hasOffhand = offhandSlot >= limit && offhandSlot < containerSize;
        for (Integer slot : slots) {
            if (slot == null || slot < 0) {
                return "槽位编号必须为非负整数。";
            }
            boolean valid = slot < limit || (hasOffhand && slot == offhandSlot);
            if (!valid) {
                String range = hasOffhand
                    ? "0–" + Math.max(0, limit - 1) + " 或副手 " + offhandSlot
                    : "0–" + Math.max(0, limit - 1);
                return "槽位编号 " + slot + " 超出可用背包范围（仅支持 " + range + "，不操作装备栏）。";
            }
        }
        return null;
    }

    public static List<Map<String, Object>> summarizeSlots(Container inventory) {
        var rows = new ArrayList<Map<String, Object>>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            rows.add(KikoWorld.describeSlotItem(slot, stack));
        }
        return rows;
    }

    public static int take(Container from, Container to, int toStorageSlots, Identifier itemId, int requested) {
        return take(from, to, toStorageSlots, itemId, requested, List.of());
    }

    public static int take(Container from, Container to, int toStorageSlots, Identifier itemId, int requested, List<Integer> slots) {
        int moved = 0;
        if (slots == null || slots.isEmpty()) {
            for (int i = 0; i < from.getContainerSize() && moved < requested; i++) {
                moved += takeFromSlot(from, i, to, toStorageSlots, itemId, requested - moved);
            }
        } else {
            var visited = new LinkedHashSet<Integer>(slots);
            for (int slot : visited) {
                if (moved >= requested) break;
                if (slot < 0 || slot >= from.getContainerSize()) continue;
                moved += takeFromSlot(from, slot, to, toStorageSlots, itemId, requested - moved);
            }
        }
        if (moved > 0) {
            from.setChanged();
            to.setChanged();
        }
        return moved;
    }

    private static int takeFromSlot(Container from, int slot, Container to, int toStorageSlots, Identifier itemId, int limit) {
        if (limit <= 0) return 0;
        var stack = from.getItem(slot);
        if (stack.isEmpty()) return 0;
        if (itemId != null && !BuiltInRegistries.ITEM.getKey(stack.getItem()).equals(itemId)) return 0;
        int count = insert(to, toStorageSlots, stack, Math.min(limit, stack.getCount()));
        if (count > 0) from.removeItem(slot, count);
        return count;
    }

    public static Map<String, Object> summarize(Container inventory) {
        Map<String, Integer> counts = new TreeMap<>();
        Map<String, Integer> nested = new TreeMap<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            counts.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount(), Integer::sum);
            KikoShulkerOps.accumulateNestedItems(stack, nested);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("items", counts);
        if (!nested.isEmpty()) result.put("nested_items", nested);
        return result;
    }
}
