package top.spco.kiko.world;

import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.component.DataComponentExactPredicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.stats.Stats;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * 村民与流浪商人多刻原版交易会话：负责自动寻路靠近、锁定交易对象、贵重物品保护扣料、产物入包与触发原版升级/经验奖励。
 */
final class KikoVillagerTradeSession implements KikoVillagers.ActiveSession {
    private static final int TRADE_INTERVAL_TICKS = 2;

    private final KikoPlayer actor;
    private final AbstractVillager merchant;
    private int resolvedOfferIndex;
    private final Identifier resultItem;
    private final Identifier costItem;
    private final int requestedTimes;
    private final boolean autoWalk;
    private final CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();

    private CompletableFuture<?> walkFuture;
    private boolean lockedMerchant;
    private int cooldownTicks;
    private int completedTrades;
    private final int initialLevel;
    private final int initialXp;
    private final Map<String, Integer> spentItems = new TreeMap<>();
    private final Map<String, Integer> gainedItems = new TreeMap<>();

    KikoVillagerTradeSession(KikoPlayer actor, AbstractVillager merchant,
                             int offerIndex, Identifier resultItem, Identifier costItem,
                             int requestedTimes, boolean autoWalk) {
        this.actor = actor;
        this.merchant = merchant;
        this.resolvedOfferIndex = offerIndex;
        this.resultItem = resultItem;
        this.costItem = costItem;
        this.requestedTimes = requestedTimes;
        this.autoWalk = autoWalk;
        this.initialLevel = merchant instanceof Villager v ? v.getVillagerData().level() : 1;
        this.initialXp = merchant.getVillagerXp();
    }

    @Override
    public KikoPlayer actor() {
        return actor;
    }

    @Override
    public CompletableFuture<Map<String, Object>> future() {
        return future;
    }

    @Override
    public boolean tick(long deadline) {
        if (actor.isRemoved() || actor.isDeadOrDying()) {
            return failOrPartial("麦泽已离开或死亡。");
        }
        if (merchant.isRemoved() || !merchant.isAlive() || merchant.level() != actor.level()) {
            return failOrPartial("目标村民已离开、死亡或不在同一维度。");
        }
        if (merchant.isSleeping()) {
            return failOrPartial("目标村民已入睡，交易中断。");
        }

        // 第一阶段：在占用村民交易锁之前寻路靠近至 4 格以内
        if (!lockedMerchant) {
            if (!KikoVillagers.withinReach(actor, merchant, KikoVillagers.INTERACT_RADIUS)) {
                if (!autoWalk) {
                    return failOrPartial("麦泽距离目标村民超过 4 格。");
                }
                if (walkFuture == null) {
                    walkFuture = KikoVillagers.startWalkToEntity(actor, merchant);
                    if (walkFuture == null) {
                        return failOrPartial("无法寻路前往该村民位置。");
                    }
                }
                if (!walkFuture.isDone()) {
                    return false;
                }
                walkFuture = null;
                if (!KikoVillagers.withinReach(actor, merchant, KikoVillagers.INTERACT_RADIUS)) {
                    return failOrPartial("自动寻路后仍未能靠近该村民 4 格以内。");
                }
            }

            // 绑定交易玩家前再次校验村民是否正在与他人交易
            if (merchant.isTrading()) {
                return failOrPartial("该村民当前正处于交易状态（isTrading=true），麦泽无法与其交易。");
            }
            if (merchant instanceof KikoVillagerAccess access) {
                access.kiko$applySpecialPrices(actor);
            }
            merchant.setTradingPlayer(actor);
            lockedMerchant = true;
            actor.lookAt(EntityAnchorArgument.Anchor.EYES, merchant.getEyePosition());

            if (resolvedOfferIndex == -1) {
                resolvedOfferIndex = selectMatchingUnlockedOffer(merchant.getOffers(), resultItem, costItem);
                if (resolvedOfferIndex < 0) {
                    return failOrPartial("该村民已解锁的交易项中未找到符合条件且未断货的槽位（若目标交易在未解锁后续等级中，请先交易已解锁槽位为其升级）。");
                }
            }
        }

        // 第二阶段：保持交易锁定状态按固定刻间隔逐笔完成原版交易
        if (merchant.getTradingPlayer() != actor) {
            lockedMerchant = false;
            return failOrPartial("村民交易状态被外部中断。");
        }
        if (!KikoVillagers.withinReach(actor, merchant, KikoVillagers.ACTIVE_HOLD_RADIUS)) {
            return finish("villager_moved_out_of_reach", "村民移动超出了交互范围。");
        }

        actor.lookAt(EntityAnchorArgument.Anchor.EYES, merchant.getEyePosition());
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return false;
        }

        MerchantOffers offers = merchant.getOffers();
        if (resolvedOfferIndex < 0 || resolvedOfferIndex >= offers.size()) {
            return failOrPartial("offer_index 超出该村民当前已解锁交易槽范围（0.." + (offers.size() - 1) + "）。");
        }
        MerchantOffer offer = offers.get(resolvedOfferIndex);
        if (resultItem != null && !resultItem.equals(BuiltInRegistries.ITEM.getKey(offer.getResult().getItem()))) {
            return failOrPartial("槽位 " + resolvedOfferIndex + " 的产物为 "
                + KikoVillagerPreview.itemId(offer.getResult()) + "，与指定的 " + resultItem + " 不一致。");
        }
        if (costItem != null
            && !costItem.equals(BuiltInRegistries.ITEM.getKey(offer.getCostA().getItem()))
            && (offer.getCostB().isEmpty() || !costItem.equals(BuiltInRegistries.ITEM.getKey(offer.getCostB().getItem())))) {
            return failOrPartial("槽位 " + resolvedOfferIndex + " 的收购物品与指定的 " + costItem + " 不一致。");
        }
        if (offer.isOutOfStock()) {
            if (completedTrades == 0) {
                return failOrPartial("该交易项已断货（uses=" + offer.getUses() + "/" + offer.getMaxUses() + "），需等待村民前往工作站点补货。");
            }
            return finish("out_of_stock", "该交易项已达单轮最大次数上限，需等待村民补货。");
        }

        String stepError = executeSingleVanillaTrade(actor, merchant, offer, spentItems, gainedItems);
        if (stepError != null) {
            if (completedTrades == 0) {
                return failOrPartial(stepError);
            }
            String code = stepError.contains("背包空间") ? "inventory_full" : "insufficient_materials";
            return finish(code, stepError);
        }

        completedTrades++;
        actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
        actor.containerMenu.broadcastChanges();

        if (merchant instanceof KikoVillagerAccess access && merchant.getTradingPlayer() == actor) {
            access.kiko$applySpecialPrices(actor);
        }

        if (completedTrades >= requestedTimes) {
            return finish("completed", null);
        }
        if (offer.isOutOfStock()) {
            return finish("out_of_stock", "已买光当前轮次库存，需等待村民补货。");
        }
        cooldownTicks = TRADE_INTERVAL_TICKS - 1;
        return false;
    }

    private boolean failOrPartial(String reason) {
        if (completedTrades > 0) {
            return finish("partial", reason);
        }
        future.complete(Map.of("error", reason));
        return true;
    }

    private boolean finish(String status, String note) {
        MerchantOffers offers = merchant.getOffers();
        MerchantOffer currentOffer = (resolvedOfferIndex >= 0 && resolvedOfferIndex < offers.size())
            ? offers.get(resolvedOfferIndex) : null;

        var out = new LinkedHashMap<String, Object>();
        out.put("status", status);
        out.put("villager_uuid", merchant.getStringUUID());
        out.put("offer_index", resolvedOfferIndex);
        out.put("times_requested", requestedTimes);
        out.put("times_traded", completedTrades);
        out.put("spent_items", spentItems);
        out.put("gained_items", gainedItems);
        if (merchant instanceof Villager v) {
            out.put("profession", v.getVillagerData().profession().getRegisteredName());
            out.put("villager_level_before", initialLevel);
            out.put("villager_level_after", v.getVillagerData().level());
            out.put("villager_xp_before", initialXp);
            out.put("villager_xp_after", v.getVillagerXp());
        }
        if (currentOffer != null) {
            out.put("offer_uses", currentOffer.getUses());
            out.put("offer_max_uses", currentOffer.getMaxUses());
            out.put("offer_out_of_stock", currentOffer.isOutOfStock());
        }
        if (note != null && !note.isEmpty()) {
            out.put("note", note);
        }
        future.complete(out);
        return true;
    }

    @Override
    public void cleanup(String cancelReason) {
        if (walkFuture != null && !walkFuture.isDone()) {
            walkFuture.cancel(false);
            KikoNavigator.cancel(actor);
        }
        if (lockedMerchant || merchant.getTradingPlayer() == actor) {
            if (merchant instanceof KikoVillagerAccess access) {
                access.kiko$clearSpecialPrices();
            }
            merchant.setTradingPlayer(null);
            lockedMerchant = false;
        }
    }

    private static int selectMatchingUnlockedOffer(MerchantOffers offers, Identifier resultItem, Identifier costItem) {
        int fallbackOutOfStock = -1;
        for (int i = 0; i < offers.size(); i++) {
            MerchantOffer o = offers.get(i);
            if (resultItem != null && !resultItem.equals(BuiltInRegistries.ITEM.getKey(o.getResult().getItem()))) {
                continue;
            }
            if (costItem != null
                && !costItem.equals(BuiltInRegistries.ITEM.getKey(o.getCostA().getItem()))
                && (o.getCostB().isEmpty() || !costItem.equals(BuiltInRegistries.ITEM.getKey(o.getCostB().getItem())))) {
                continue;
            }
            if (!o.isOutOfStock()) return i;
            if (fallbackOutOfStock < 0) fallbackOutOfStock = i;
        }
        return fallbackOutOfStock;
    }

    /**
     * 执行单笔原版交易：复用 {@link MerchantOffer#satisfiedBy}、{@link MerchantOffer#take}、
     * {@link MerchantOffer#assemble} 与 {@link AbstractVillager#notifyTrade}，并通过 {@link KikoItemGuards} 保护贵重物品。
     */
    private static String executeSingleVanillaTrade(KikoPlayer actor, AbstractVillager merchant,
                                                    MerchantOffer offer,
                                                    Map<String, Integer> spentItems,
                                                    Map<String, Integer> gainedItems) {
        Inventory inv = actor.getInventory();
        int storageSize = inv.getNonEquipmentItems().size();
        List<Integer> candidateSlots = buildAccessibleSlots(inv, storageSize);

        ItemCost itemCostA = offer.getItemCostA();
        int neededA = offer.getCostA().getCount();
        Optional<ItemCost> itemCostBOpt = offer.getItemCostB();
        int neededB = offer.getCostB().isEmpty() ? 0 : offer.getCostB().getCount();

        boolean protectValuableA = isPlainCostPredicate(itemCostA.components());
        List<SlotTake> planA = planPayment(inv, candidateSlots, itemCostA, neededA, protectValuableA, Map.of());
        if (planA == null) {
            return "麦泽背包中缺少交易所需材料：" + neededA + "x " + KikoVillagerPreview.itemId(offer.getCostA()) + "。";
        }

        Map<Integer, Integer> reserved = new HashMap<>();
        for (SlotTake take : planA) {
            reserved.merge(take.slot(), take.count(), Integer::sum);
        }

        List<SlotTake> planB = List.of();
        if (itemCostBOpt.isPresent() && neededB > 0) {
            ItemCost itemCostB = itemCostBOpt.get();
            boolean protectValuableB = isPlainCostPredicate(itemCostB.components());
            planB = planPayment(inv, candidateSlots, itemCostB, neededB, protectValuableB, reserved);
            if (planB == null) {
                return "麦泽背包中缺少交易所需第二材料：" + neededB + "x " + KikoVillagerPreview.itemId(offer.getCostB()) + "。";
            }
        }

        ItemStack paymentA = gatherVirtualPayment(inv, planA);
        ItemStack paymentB = planB.isEmpty() ? ItemStack.EMPTY : gatherVirtualPayment(inv, planB);
        if (!offer.satisfiedBy(paymentA, paymentB)) {
            return "背包中的物品不满足该村民交易项的组件要求。";
        }

        ItemStack output = offer.assemble();
        if (output.isEmpty()) {
            return "交易产物为空。";
        }

        if (!canFitOutputAfterPayment(inv, storageSize, planA, planB, output)) {
            return "麦泽背包空间不足，无法装下交易产物 " + output.getCount() + "x " + KikoVillagerPreview.itemId(output) + "。";
        }

        // 先在虚拟支付堆上验证原版扣料逻辑通过，再真正扣除玩家背包物品
        if (!offer.take(paymentA, paymentB)) {
            return "原版交易扣料校验未通过。";
        }

        applyPlanDeduction(inv, planA, spentItems);
        applyPlanDeduction(inv, planB, spentItems);

        int inserted = KikoWorld.Containers.insert(inv, storageSize, output, output.getCount());
        if (inserted < output.getCount()) {
            // 若副手恰好持有相同组件的可堆叠物品，允许将剩余产物合并至副手
            ItemStack off = inv.getItem(Inventory.SLOT_OFFHAND);
            if (!off.isEmpty() && ItemStack.isSameItemSameComponents(off, output)) {
                int room = off.getMaxStackSize() - off.getCount();
                int add = Math.min(room, output.getCount() - inserted);
                if (add > 0) {
                    off.grow(add);
                    inserted += add;
                }
            }
        }
        inv.setChanged();
        gainedItems.merge(KikoVillagerPreview.itemId(output), inserted, Integer::sum);

        // 触发 100% 原版交易完成回调（增加 uses、村民经验、职业升级、生成经验球及统计）
        merchant.notifyTrade(offer);
        actor.awardStat(Stats.TRADED_WITH_VILLAGER);
        return null;
    }

    private record SlotTake(int slot, int count) {}

    private static List<Integer> buildAccessibleSlots(Inventory inv, int storageSize) {
        var slots = new ArrayList<Integer>(storageSize + 1);
        for (int i = 0; i < storageSize; i++) slots.add(i);
        if (Inventory.SLOT_OFFHAND < inv.getContainerSize()) {
            slots.add(Inventory.SLOT_OFFHAND);
        }
        return slots;
    }

    private static boolean isPlainCostPredicate(DataComponentExactPredicate predicate) {
        return predicate == null || predicate.isEmpty();
    }

    private static List<SlotTake> planPayment(Inventory inv, List<Integer> slots, ItemCost cost,
                                              int needed, boolean protectValuable,
                                              Map<Integer, Integer> reserved) {
        if (needed <= 0) return List.of();
        var triedTemplates = new ArrayList<ItemStack>(4);
        for (int startIdx = 0; startIdx < slots.size(); startIdx++) {
            ItemStack candidate = inv.getItem(slots.get(startIdx));
            if (candidate.isEmpty()) continue;
            int firstAvail = candidate.getCount() - reserved.getOrDefault(slots.get(startIdx), 0);
            if (firstAvail <= 0) continue;
            if (protectValuable && KikoItemGuards.isValuable(candidate)) continue;
            if (!cost.test(candidate)) continue;

            boolean alreadyTried = false;
            for (ItemStack prev : triedTemplates) {
                if (ItemStack.isSameItemSameComponents(prev, candidate)) {
                    alreadyTried = true;
                    break;
                }
            }
            if (alreadyTried) continue;
            triedTemplates.add(candidate);

            var takes = new ArrayList<SlotTake>();
            int remaining = needed;
            for (int j = startIdx; j < slots.size() && remaining > 0; j++) {
                int slot = slots.get(j);
                ItemStack stack = inv.getItem(slot);
                if (stack.isEmpty()) continue;
                int avail = stack.getCount() - reserved.getOrDefault(slot, 0);
                if (avail <= 0) continue;
                if (protectValuable && KikoItemGuards.isValuable(stack)) continue;
                if (!ItemStack.isSameItemSameComponents(candidate, stack)) continue;
                int take = Math.min(avail, remaining);
                takes.add(new SlotTake(slot, take));
                remaining -= take;
            }
            if (remaining == 0) {
                return takes;
            }
        }
        return null;
    }

    private static ItemStack gatherVirtualPayment(Inventory inv, List<SlotTake> plan) {
        if (plan.isEmpty()) return ItemStack.EMPTY;
        ItemStack copy = inv.getItem(plan.getFirst().slot()).copy();
        int total = 0;
        for (SlotTake t : plan) total += t.count();
        copy.setCount(total);
        return copy;
    }

    private static boolean canFitOutputAfterPayment(Inventory inv, int storageSize,
                                                    List<SlotTake> planA, List<SlotTake> planB,
                                                    ItemStack output) {
        var sim = new SimpleContainer(storageSize);
        for (int i = 0; i < storageSize; i++) {
            sim.setItem(i, inv.getItem(i).copy());
        }
        for (SlotTake t : planA) {
            if (t.slot() < storageSize) sim.getItem(t.slot()).shrink(t.count());
        }
        for (SlotTake t : planB) {
            if (t.slot() < storageSize) sim.getItem(t.slot()).shrink(t.count());
        }
        for (int i = 0; i < storageSize; i++) {
            if (sim.getItem(i).isEmpty()) sim.setItem(i, ItemStack.EMPTY);
        }
        int inserted = KikoWorld.Containers.insert(sim, storageSize, output.copy(), output.getCount());
        return inserted >= output.getCount();
    }

    private static void applyPlanDeduction(Inventory inv, List<SlotTake> plan, Map<String, Integer> spentItems) {
        for (SlotTake take : plan) {
            ItemStack stack = inv.getItem(take.slot());
            String id = KikoVillagerPreview.itemId(stack);
            stack.shrink(take.count());
            if (stack.isEmpty()) {
                inv.setItem(take.slot(), ItemStack.EMPTY);
            }
            spentItems.merge(id, take.count(), Integer::sum);
        }
    }
}
