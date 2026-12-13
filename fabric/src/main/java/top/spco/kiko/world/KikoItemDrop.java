package top.spco.kiko.world;

import top.spco.kiko.KikoPlayer;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 麦泽物品精准抛投控制器：支持按当前朝向、指定偏航/俯仰角、朝向在线玩家或指定整数方块落点批量丢出物品，
 * 内置与原版 {@code LivingEntity.createItemStackToDrop} 和 {@code ItemEntity.tick} 完全一致的抛物线弹道仿真与随机散布估算。
 */
public final class KikoItemDrop {
    public static final int MAX_BATCH_ITEMS = 36;
    public static final int MAX_DROP_STACKS = 36;

    private KikoItemDrop() {}

    public static Map<String, Object> dropItems(CommandSourceStack source, JsonObject args) {
        return dropItems(source, KikoPlayer.online(source.getServer()), args);
    }

    public static Map<String, Object> dropItems(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (kiko == null || kiko.isRemoved() || kiko.isDeadOrDying()) {
            return Map.of("error", "麦泽尚未就位。");
        }

        if (args == null || !args.has("items") || !args.get("items").isJsonArray()) {
            return Map.of("error", "请至少指定一种要丢出的物品。");
        }
        JsonArray itemsJson = args.getAsJsonArray("items");
        if (itemsJson.isEmpty()) {
            return Map.of("error", "请至少指定一种要丢出的物品。");
        }
        if (itemsJson.size() > MAX_BATCH_ITEMS) {
            return Map.of("error", "单次最多指定 " + MAX_BATCH_ITEMS + " 项物品。");
        }

        var requests = new ArrayList<Logic.DropRequest>(itemsJson.size());
        for (JsonElement elem : itemsJson) {
            if (!elem.isJsonObject()) {
                return Map.of("error", "物品列表条目格式无效。");
            }
            JsonObject entry = elem.getAsJsonObject();
            var parsedSlots = KikoWorld.Containers.parseSlotList(entry, "slots");
            if (parsedSlots.error() != null) {
                return Map.of("error", parsedSlots.error());
            }
            List<Integer> slots = parsedSlots.slots();
            JsonElement itemElem = entry.get("item");
            if (itemElem == null || !itemElem.isJsonPrimitive() || !itemElem.getAsJsonPrimitive().isString()) {
                return Map.of("error", "物品列表条目缺少有效的物品 ID。");
            }
            String rawItem = itemElem.getAsString().strip();
            Identifier itemId = null;
            if (!rawItem.isEmpty()) {
                itemId = Identifier.tryParse(rawItem);
                if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) {
                    return Map.of("error", "未知物品 ID：" + rawItem);
                }
            } else if (slots.isEmpty()) {
                return Map.of("error", "未指定槽位时必须提供有效的物品 ID。");
            }
            Integer rawCount = KikoWorldJson.intArg(entry.get("count"));
            int count = rawCount != null && rawCount > 0 ? rawCount : -1;
            if (count <= 0) {
                return Map.of("error", "数量必须为正整数。");
            }
            requests.add(new Logic.DropRequest(itemId, count, slots));
        }

        var kikoInvCheck = kiko.getInventory();
        int storageSlotsCheck = kikoInvCheck.getNonEquipmentItems().size();
        for (Logic.DropRequest req : requests) {
            String slotErr = KikoWorld.Containers.validatePlayerSlots(
                req.slots(), storageSlotsCheck, Inventory.SLOT_OFFHAND, kikoInvCheck.getContainerSize());
            if (slotErr != null) {
                return Map.of("error", slotErr);
            }
        }

        String aimMode = KikoWorldJson.stringArg(args, "aim_mode");
        if (aimMode == null || aimMode.isEmpty()) {
            return Map.of("error", "aim_mode 参数无效，应为 current、angles、player 或 position。");
        }

        Vec3 spawnPos = new Vec3(kiko.getX(), kiko.getEyeY() - Logic.SPAWN_BELOW_EYE, kiko.getZ());
        double evalDeltaY = kiko.getY() - spawnPos.y;
        float currentYaw = Logic.normalizeZero(Mth.wrapDegrees(kiko.getYRot()));
        float currentPitch = Logic.normalizeZero(Mth.clamp(kiko.getXRot(), -90.0F, 90.0F));

        float finalYaw = currentYaw;
        float finalPitch = currentPitch;
        boolean applyRotation = false;
        String aimedPlayerName = null;
        List<Integer> targetBlockPos = null;
        Double targetDistance = null;
        double reachableMaxAtEvalY;

        switch (aimMode) {
            case "current" -> {
                reachableMaxAtEvalY = Math.max(0.0, Logic.maxReachableDistance(evalDeltaY));
            }
            case "angles" -> {
                Double yawVal = KikoWorldJson.doubleArg(args, "yaw");
                Double pitchVal = KikoWorldJson.doubleArg(args, "pitch");
                if (yawVal == null || yawVal < -180.0 || yawVal > 180.0) {
                    return Map.of("error", "yaw 必须在 -180 到 180 之间。");
                }
                if (pitchVal == null || pitchVal < -90.0 || pitchVal > 90.0) {
                    return Map.of("error", "pitch 必须在 -90 到 90 之间。");
                }
                finalYaw = Logic.normalizeZero(Mth.wrapDegrees(yawVal.floatValue()));
                finalPitch = Logic.normalizeZero(Mth.clamp(pitchVal.floatValue(), -90.0F, 90.0F));
                reachableMaxAtEvalY = Math.max(0.0, Logic.maxReachableDistance(evalDeltaY));
                applyRotation = true;
            }
            case "player" -> {
                String toward = KikoWorldJson.stringArg(args, "toward_player");
                if (toward == null || toward.isEmpty()) {
                    return Map.of("error", "aim_mode 为 player 时必须指定 toward_player（传 @s 或在线玩家名）。");
                }
                ServerPlayer aimTarget;
                if (toward.equals("@s")) {
                    if (requester == null) {
                        return Map.of("error", "当前没有可朝向的提问玩家，请指定在线玩家名或改用其他瞄准模式。");
                    }
                    aimTarget = server.getPlayerList().getPlayer(requester.getUUID());
                } else {
                    aimTarget = server.getPlayerList().getPlayerByName(toward);
                }
                if (aimTarget == null) {
                    return Map.of("error", "找不到这名在线玩家。");
                }
                if (aimTarget != kiko && aimTarget.level() != kiko.level()) {
                    return Map.of("error", "目标玩家不在麦泽当前所在维度，无法朝其丢出物品。");
                }
                aimedPlayerName = aimTarget.getGameProfile().name();
                if (aimTarget == kiko) {
                    finalYaw = currentYaw;
                    finalPitch = 90.0F;
                    targetDistance = 0.0;
                    reachableMaxAtEvalY = Math.max(0.0, Logic.maxReachableDistance(evalDeltaY));
                } else {
                    Vec3 targetPos = new Vec3(aimTarget.getX(), aimTarget.getY() + 0.25, aimTarget.getZ());
                    double horiz = Math.hypot(targetPos.x - spawnPos.x, targetPos.z - spawnPos.z);
                    double deltaY = targetPos.y - spawnPos.y;
                    double maxReach = Logic.maxReachableDistance(deltaY);
                    Logic.ThrowSolution sol = Logic.solveThrow(spawnPos, targetPos);
                    if (maxReach < 0.0 || !sol.withinRange()) {
                        return Map.of("error", outOfRangeMessage("目标玩家", horiz, deltaY, maxReach));
                    }
                    finalYaw = horiz < 1.0E-6 ? currentYaw : sol.yRot();
                    finalPitch = sol.xRot();
                    evalDeltaY = deltaY;
                    reachableMaxAtEvalY = maxReach;
                    targetDistance = round2(horiz);
                }
                applyRotation = true;
            }
            case "position" -> {
                Integer tx = KikoWorldJson.intArg(args, "target_x");
                Integer ty = KikoWorldJson.intArg(args, "target_y");
                Integer tz = KikoWorldJson.intArg(args, "target_z");
                if (tx == null || ty == null || tz == null) {
                    return Map.of("error", "aim_mode 为 position 时需要有效的整数坐标 target_x/target_y/target_z。");
                }
                Vec3 targetPos = new Vec3(tx + 0.5, ty + 0.6, tz + 0.5);
                double horiz = Math.hypot(targetPos.x - spawnPos.x, targetPos.z - spawnPos.z);
                double deltaY = targetPos.y - spawnPos.y;
                double maxReach = Logic.maxReachableDistance(deltaY);
                Logic.ThrowSolution sol = Logic.solveThrow(spawnPos, targetPos);
                if (maxReach < 0.0 || !sol.withinRange()) {
                    return Map.of("error", outOfRangeMessage("目标落点", horiz, deltaY, maxReach));
                }
                finalYaw = horiz < 1.0E-6 ? currentYaw : sol.yRot();
                finalPitch = sol.xRot();
                evalDeltaY = deltaY;
                reachableMaxAtEvalY = maxReach;
                targetBlockPos = List.of(tx, ty, tz);
                targetDistance = round2(horiz);
                applyRotation = true;
            }
            default -> {
                return Map.of("error", "不支持的 aim_mode：" + aimMode);
            }
        }

        if (applyRotation) {
            kiko.setYRot(finalYaw);
            kiko.setYHeadRot(finalYaw);
            kiko.setYBodyRot(finalYaw);
            kiko.setXRot(finalPitch);
        }

        var kikoInv = kiko.getInventory();
        int storageSlots = kikoInv.getNonEquipmentItems().size();
        Logic.ExtractResult extracted = Logic.extractStacks(
            kikoInv, storageSlots, Inventory.SLOT_OFFHAND, requests, MAX_DROP_STACKS);

        int stacksSpawned = 0;
        int totalSpawned = 0;
        boolean anyRestored = false;
        var outcomes = new ArrayList<>(extracted.outcomes());

        for (ItemStack stack : extracted.stacks()) {
            int stackCount = stack.getCount();
            ItemStack backup = stack.copy();
            kiko.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            ItemEntity droppedEntity = kiko.createItemStackToDrop(stack, false, true);
            boolean spawned = droppedEntity != null && kiko.level().addFreshEntity(droppedEntity);
            if (spawned) {
                stacksSpawned++;
                totalSpawned += stackCount;
            } else {
                ItemStack unmerged = droppedEntity != null ? droppedEntity.getItem().copy() : backup;
                if (droppedEntity != null) {
                    droppedEntity.setItem(ItemStack.EMPTY);
                    droppedEntity.discard();
                }
                int mergedCount = Math.max(0, stackCount - unmerged.getCount());
                if (mergedCount > 0) {
                    stacksSpawned++;
                    totalSpawned += mergedCount;
                }
                if (!unmerged.isEmpty()) {
                    restoreStack(kikoInv, storageSlots, Inventory.SLOT_OFFHAND, unmerged);
                    anyRestored = true;
                    String itemKey = BuiltInRegistries.ITEM.getKey(backup.getItem()).toString();
                    revertOutcome(outcomes, itemKey, unmerged.getCount());
                }
            }
        }

        if (totalSpawned > 0 || anyRestored) {
            kiko.containerMenu.broadcastChanges();
        }

        Logic.LandingRange scatter = Logic.landingRange(finalPitch, evalDeltaY);
        var landingMap = new LinkedHashMap<String, Object>();
        landingMap.put("min_distance", round2(scatter.minDistance()));
        landingMap.put("nominal_distance", round2(scatter.nominalDistance()));
        landingMap.put("max_distance", round2(scatter.maxDistance()));
        landingMap.put("reachable_horizontal_range", List.of(0.0, round2(reachableMaxAtEvalY)));

        var result = new LinkedHashMap<String, Object>();
        result.put("player", kiko.getGameProfile().name());
        result.put("dimension", kiko.level().dimension().identifier().toString());
        result.put("position", List.of(kiko.getBlockX(), kiko.getBlockY(), kiko.getBlockZ()));
        result.put("aim_mode", aimMode);
        result.put("yaw", round1(finalYaw));
        result.put("pitch", round1(finalPitch));
        result.put("facing", Logic.cardinalFacing(finalYaw));
        result.put("landing_range", landingMap);
        if (aimedPlayerName != null) {
            result.put("aimed_at", aimedPlayerName);
        }
        if (targetBlockPos != null) {
            result.put("target_position", targetBlockPos);
        }
        if (targetDistance != null) {
            result.put("target_horizontal_distance", targetDistance);
        }
        result.put("total_requested", extracted.totalRequested());
        result.put("total_dropped", totalSpawned);
        result.put("total_remaining", extracted.totalRequested() - totalSpawned);
        result.put("stacks_dropped", stacksSpawned);
        if (extracted.stackLimitReached()) {
            result.put("stack_limit_reached", true);
        }
        var resultsList = new ArrayList<Map<String, Object>>(outcomes.size());
        for (Logic.DropOutcome outcome : outcomes) {
            resultsList.add(outcome.toMap());
        }
        result.put("results", resultsList);
        return result;
    }

    private static String outOfRangeMessage(String subject, double horiz, double deltaY, double maxReach) {
        if (maxReach < 0.0) {
            return String.format(Locale.ROOT,
                "%s过高，超出原版抛投高度上限（高出麦泽抛点 %.2f 格，原版最高仅可抛高约 %.2f 格）。请先移动到更高位置再丢出。",
                subject, deltaY, Logic.maxApexHeightAboveSpawn());
        }
        return String.format(Locale.ROOT,
            "%s超出原版抛投落点范围：当前水平距离 %.2f 格（相对抛点高度差 %+.2f 格），该高度下原版可抛达的水平落点范围为 0.0 ~ %.2f 格。请先用 kiko_walk_to 走到目标附近再丢出。",
            subject, horiz, deltaY, maxReach);
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static void restoreStack(Inventory inv, int storageSlots, int offhandSlot, ItemStack stack) {
        if (stack.isEmpty()) return;
        int restored = KikoWorld.Containers.insert(inv, storageSlots, stack, stack.getCount());
        int left = stack.getCount() - restored;
        if (left > 0 && offhandSlot >= 0 && offhandSlot < inv.getContainerSize()) {
            ItemStack offhand = inv.getItem(offhandSlot);
            if (offhand.isEmpty()) {
                inv.setItem(offhandSlot, stack.copyWithCount(left));
                restored += left;
            } else if (ItemStack.isSameItemSameComponents(offhand, stack)) {
                int add = Math.min(left, inv.getMaxStackSize(stack) - offhand.getCount());
                if (add > 0) {
                    offhand.grow(add);
                    restored += add;
                }
            }
        }
        if (restored > 0) {
            inv.setChanged();
        }
    }

    private static void revertOutcome(List<Logic.DropOutcome> outcomes, String itemKey, int failedCount) {
        int left = failedCount;
        for (int i = outcomes.size() - 1; i >= 0 && left > 0; i--) {
            Logic.DropOutcome current = outcomes.get(i);
            if ((!current.item().equals(itemKey) && !current.item().isEmpty()) || current.dropped() <= 0) continue;
            int reduce = Math.min(left, current.dropped());
            outcomes.set(i, new Logic.DropOutcome(
                current.item(),
                current.requested(),
                current.dropped() - reduce,
                current.remaining() + reduce));
            left -= reduce;
        }
    }

    public static final class Logic {
        // 与原版 LivingEntity.createItemStackToDrop 及 ItemEntity.tick 完全一致的抛投物理常数。
        public static final double SPAWN_BELOW_EYE = 0.30000001192092896;
        public static final double THROW_SPEED = 0.3;
        public static final double THROW_UPWARD_BOOST = 0.1;
        public static final double HORIZ_RANDOM_MAX = 0.02;
        public static final double VERT_RANDOM_MAX = 0.1;
        public static final double ITEM_GRAVITY = 0.04;
        public static final double AIR_DRAG = 0.98;
        public static final int MAX_SIM_TICKS = 160;
        public static final double IN_RANGE_TOLERANCE = 0.6;

        private Logic() {}

        public record DropRequest(Identifier itemId, int count, List<Integer> slots) {
            public DropRequest {
                slots = slots == null || slots.isEmpty() ? List.of() : List.copyOf(new LinkedHashSet<>(slots));
            }

            public DropRequest(Identifier itemId, int count) {
                this(itemId, count, List.of());
            }
        }

        public record DropOutcome(String item, int requested, int dropped, int remaining) {
            public Map<String, Object> toMap() {
                var map = new LinkedHashMap<String, Object>();
                map.put("item", item);
                map.put("requested", requested);
                map.put("dropped", dropped);
                map.put("remaining", remaining);
                return map;
            }
        }

        public record ExtractResult(List<ItemStack> stacks, int totalRequested, int totalDropped,
                             int totalRemaining, boolean stackLimitReached,
                             List<DropOutcome> outcomes) {}

        public record AimAngles(float yRot, float xRot) {}

        public record ThrowSolution(float yRot, float xRot, double estimatedLandDistance, boolean withinRange) {}

        public record LandingRange(double minDistance, double nominalDistance, double maxDistance) {}

        private record TrajectoryEval(boolean reached, double landR, double miss, double score) {}

        public static float normalizeZero(float value) {
            return value == 0.0F ? 0.0F : value;
        }

        public static ExtractResult extractStacks(Container inv, int storageSlots, int offhandSlot,
                                           List<DropRequest> requests, int maxStacks) {
            var stacks = new ArrayList<ItemStack>();
            var outcomes = new ArrayList<DropOutcome>(requests.size());
            int storageLimit = Math.min(Math.max(0, storageSlots), inv.getContainerSize());
            boolean hasSeparateOffhand = offhandSlot >= 0 && offhandSlot >= storageLimit
                && offhandSlot < inv.getContainerSize();
            int totalRequested = 0;
            int totalDropped = 0;
            boolean stackLimitReached = false;

            for (DropRequest request : requests) {
                int requested = request.count();
                totalRequested = Math.clamp((long) totalRequested + requested, 0, Integer.MAX_VALUE);
                int dropped = 0;
                if (requested > 0 && !stackLimitReached) {
                    int[] droppedBox = {0};
                    if (!request.slots().isEmpty()) {
                        for (int slot : request.slots()) {
                            if (droppedBox[0] >= requested) break;
                            boolean allowedSlot = (slot >= 0 && slot < storageLimit) || (hasSeparateOffhand && slot == offhandSlot);
                            if (!allowedSlot) continue;
                            if (extractFromSlot(inv, slot, request.itemId(), requested, maxStacks, stacks, droppedBox)) {
                                stackLimitReached = true;
                                break;
                            }
                        }
                    } else {
                        for (int slot = 0; slot < storageLimit && droppedBox[0] < requested; slot++) {
                            if (extractFromSlot(inv, slot, request.itemId(), requested, maxStacks, stacks, droppedBox)) {
                                stackLimitReached = true;
                                break;
                            }
                        }
                        if (!stackLimitReached && droppedBox[0] < requested && hasSeparateOffhand) {
                            if (extractFromSlot(inv, offhandSlot, request.itemId(), requested, maxStacks, stacks, droppedBox)) {
                                stackLimitReached = true;
                            }
                        }
                    }
                    dropped = droppedBox[0];
                }
                totalDropped += dropped;
                String itemLabel = request.itemId() == null ? "" : request.itemId().toString();
                outcomes.add(new DropOutcome(itemLabel, requested, dropped, requested - dropped));
            }

            if (totalDropped > 0) {
                inv.setChanged();
            }
            return new ExtractResult(
                List.copyOf(stacks),
                totalRequested,
                totalDropped,
                Math.max(0, totalRequested - totalDropped),
                stackLimitReached,
                List.copyOf(outcomes));
        }

        private static boolean extractFromSlot(Container inv, int slot, Identifier itemId, int requested,
                                               int maxStacks, List<ItemStack> stacks, int[] droppedBox) {
            while (droppedBox[0] < requested) {
                ItemStack current = inv.getItem(slot);
                if (current.isEmpty() || (itemId != null && !BuiltInRegistries.ITEM.getKey(current.getItem()).equals(itemId))) {
                    return false;
                }
                if (stacks.size() >= maxStacks) {
                    return true;
                }
                int maxPiece = Math.max(1, current.getMaxStackSize());
                int take = Math.min(Math.min(requested - droppedBox[0], current.getCount()), maxPiece);
                ItemStack removed = inv.removeItem(slot, take);
                if (removed.isEmpty()) {
                    return false;
                }
                stacks.add(removed);
                droppedBox[0] += removed.getCount();
            }
            return false;
        }

        public static AimAngles aimAngles(Vec3 fromEye, Vec3 targetEye) {
            double dx = targetEye.x - fromEye.x;
            double dy = targetEye.y - fromEye.y;
            double dz = targetEye.z - fromEye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            if (horiz < 1.0E-6 && Math.abs(dy) < 1.0E-6) {
                return new AimAngles(0.0F, 0.0F);
            }
            float yRot = horiz < 1.0E-6 ? 0.0F
                : Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F);
            float xRot = Mth.clamp(Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)))), -90.0F, 90.0F);
            return new AimAngles(normalizeZero(yRot), normalizeZero(xRot));
        }

        /**
         * 模拟不计随机散布的原版物品实体确定性抛投轨迹，返回物品从上方穿过相对高度 {@code deltaY} 时的水平距离；
         * 若轨迹始终无法从上方落达该高度则返回 {@code -1.0}。
         */
        public static double simulateLandingDistance(float pitchDeg, double deltaY) {
            return simulateLandingDistance(pitchDeg, deltaY, 0.0, 0.0);
        }

        private static double simulateLandingDistance(float pitchDeg, double deltaY, double dVr, double dVy) {
            float clamped = Mth.clamp(pitchDeg, -90.0F, 90.0F);
            double pitchRad = Math.toRadians(clamped);
            double vr = Math.max(0.0, Math.cos(pitchRad) * THROW_SPEED + dVr);
            double vy = -Math.sin(pitchRad) * THROW_SPEED + THROW_UPWARD_BOOST + dVy;
            double r = 0.0;
            double y = 0.0;
            for (int tick = 1; tick <= MAX_SIM_TICKS; tick++) {
                double prevR = r;
                double prevY = y;
                vy -= ITEM_GRAVITY;
                r += vr;
                y += vy;
                vr *= AIR_DRAG;
                vy *= AIR_DRAG;
                if (vy < 0.0 && prevY >= deltaY && y <= deltaY) {
                    double denom = prevY - y;
                    double frac = denom > 1.0E-9 ? Math.clamp((prevY - deltaY) / denom, 0.0, 1.0) : 1.0;
                    return prevR + frac * (r - prevR);
                }
            }
            return -1.0;
        }

        /**
         * 计算给定俯仰角在相对高度 {@code deltaY} 处的原版随机散布落点距离范围 [min, nominal, max]，
         * 计入原版水平 ±0.02 与垂直 ±0.1 的初速度随机抖动。
         */
        public static LandingRange landingRange(float pitchDeg, double deltaY) {
            double nominal = Math.max(0.0, simulateLandingDistance(pitchDeg, deltaY, 0.0, 0.0));
            double minRaw = simulateLandingDistance(pitchDeg, deltaY, -HORIZ_RANDOM_MAX, -VERT_RANDOM_MAX);
            double maxRaw = simulateLandingDistance(pitchDeg, deltaY, HORIZ_RANDOM_MAX, VERT_RANDOM_MAX);
            double minDist = minRaw >= 0.0 ? Math.min(minRaw, nominal) : 0.0;
            double maxDist = maxRaw >= 0.0 ? Math.max(maxRaw, nominal) : nominal;
            return new LandingRange(minDist, nominal, maxDist);
        }

        /**
         * 遍历原版全部俯仰角 [-90°, +90°] 求解相对高度 {@code deltaY} 下可抛达的最大水平距离；
         * 若目标高度超过原版竖直上抛最高顶点则返回 {@code -1.0}。
         */
        public static double maxReachableDistance(double deltaY) {
            double best = -1.0;
            for (int p = -90; p <= 90; p++) {
                double dist = simulateLandingDistance(p, deltaY);
                if (dist > best) {
                    best = dist;
                }
            }
            return best;
        }

        /**
         * 计算竖直向上抛投（俯仰角 -90°）时相对生成点的最大顶点高度。
         */
        public static double maxApexHeightAboveSpawn() {
            double vy = THROW_SPEED + THROW_UPWARD_BOOST;
            double y = 0.0;
            double maxY = 0.0;
            for (int tick = 1; tick <= MAX_SIM_TICKS; tick++) {
                vy -= ITEM_GRAVITY;
                y += vy;
                vy *= AIR_DRAG;
                if (y > maxY) maxY = y;
                if (vy <= 0.0) break;
            }
            return maxY;
        }

        /**
         * 求解原版偏航角与弹道俯仰角，使从 {@code spawnPos} 抛出的物品尽可能精准落向 {@code targetPos}；
         * 当高抛与平抛均可命中同一落点时，优先选择飞行时间更短的低弧度平抛以避免撞到天花板。
         */
        public static ThrowSolution solveThrow(Vec3 spawnPos, Vec3 targetPos) {
            double dx = targetPos.x - spawnPos.x;
            double dz = targetPos.z - spawnPos.z;
            double distH = Math.hypot(dx, dz);
            double deltaY = targetPos.y - spawnPos.y;
            float yRot = distH < 1.0E-6 ? 0.0F
                : normalizeZero(Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F));

            float bestPitch = 0.0F;
            TrajectoryEval best = null;
            for (int p = -90; p <= 90; p++) {
                TrajectoryEval eval = evaluateCandidate(p, distH, deltaY);
                if (best == null || eval.score() < best.score()) {
                    best = eval;
                    bestPitch = (float) p;
                }
            }
            float coarse = bestPitch;
            for (int step = -4; step <= 4; step++) {
                float candidate = Mth.clamp(coarse + step * 0.25F, -90.0F, 90.0F);
                TrajectoryEval eval = evaluateCandidate(candidate, distH, deltaY);
                if (eval.score() < best.score()) {
                    best = eval;
                    bestPitch = candidate;
                }
            }
            return new ThrowSolution(yRot, normalizeZero(bestPitch), best.landR(), best.miss() <= IN_RANGE_TOLERANCE);
        }

        private static TrajectoryEval evaluateCandidate(float pitchDeg, double distH, double deltaY) {
            double pitchRad = Math.toRadians(pitchDeg);
            double vr = Math.cos(pitchRad) * THROW_SPEED;
            double vy = -Math.sin(pitchRad) * THROW_SPEED + THROW_UPWARD_BOOST;
            double r = 0.0;
            double y = 0.0;
            double closestDist = Math.hypot(distH, deltaY);
            double closestR = 0.0;
            int closestTick = 0;

            for (int tick = 1; tick <= MAX_SIM_TICKS; tick++) {
                double prevR = r;
                double prevY = y;
                vy -= ITEM_GRAVITY;
                r += vr;
                y += vy;
                vr *= AIR_DRAG;
                vy *= AIR_DRAG;

                if (vy < 0.0 && prevY >= deltaY && y <= deltaY) {
                    double denom = prevY - y;
                    double frac = denom > 1.0E-9 ? Math.clamp((prevY - deltaY) / denom, 0.0, 1.0) : 1.0;
                    double landR = prevR + frac * (r - prevR);
                    double miss = Math.abs(landR - distH);
                    double flightTicks = (tick - 1) + frac;
                    // 通过微小的飞行刻数权重打破平局，使相同落点下优先选取低平弧度而非常撞顶的高抛弧线。
                    double score = miss + 0.002 * flightTicks;
                    return new TrajectoryEval(true, landR, miss, score);
                }

                double dist = Math.hypot(r - distH, y - deltaY);
                if (dist < closestDist) {
                    closestDist = dist;
                    closestR = r;
                    closestTick = tick;
                }
            }
            double score = closestDist + 0.05 + 0.002 * closestTick;
            return new TrajectoryEval(false, closestR, closestDist, score);
        }

        public static String cardinalFacing(float yawDeg) {
            float wrapped = Mth.wrapDegrees(yawDeg);
            double positive = wrapped < 0.0F ? wrapped + 360.0 : wrapped;
            int octant = (int) Math.floor((positive + 22.5) / 45.0) & 7;
            return switch (octant) {
                case 0 -> "south (+Z)";
                case 1 -> "southwest (-X,+Z)";
                case 2 -> "west (-X)";
                case 3 -> "northwest (-X,-Z)";
                case 4 -> "north (-Z)";
                case 5 -> "northeast (+X,-Z)";
                case 6 -> "east (+X)";
                default -> "southeast (+X,+Z)";
            };
        }
    }
}
