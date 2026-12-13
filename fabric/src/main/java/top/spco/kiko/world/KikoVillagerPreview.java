package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 村民交易预览（Visible Traders 后续等级预生成与锁定）、全等级重掷以及特殊声望/村庄英雄折扣计算辅助类。
 */
final class KikoVillagerPreview {
    private KikoVillagerPreview() {}

    /**
     * 判断村民是否拥有可交易职业（排除无业与傻子，且具备第 1 级交易表）。
     */
    static boolean hasTradeableProfession(Villager villager) {
        if (villager == null) return false;
        Holder<VillagerProfession> prof = villager.getVillagerData().profession();
        return !prof.is(VillagerProfession.NONE) && !prof.is(VillagerProfession.NITWIT)
            && prof.value().getTrades(1) != null;
    }

    /**
     * 判断村民是否尚未发生过任何交易（成年、1 级、0 经验且全部已解锁槽位交易次数为 0）。
     */
    static boolean isUntraded(Villager villager) {
        if (villager == null || villager.isBaby() || !hasTradeableProfession(villager)) {
            return false;
        }
        VillagerData data = villager.getVillagerData();
        if (data.level() != 1 || villager.getVillagerXp() > 0) {
            return false;
        }
        for (MerchantOffer offer : villager.getOffers()) {
            if (offer.getUses() > 0) return false;
        }
        return true;
    }

    /**
     * 判断村民当前是否绑定了本维度内已加载且有效的职业工作站点方块（JOB_SITE）。
     */
    static boolean hasValidJobSite(ServerLevel level, Villager villager) {
        if (level == null || villager == null) return false;
        var jobSiteOpt = villager.getBrain().getMemory(MemoryModuleType.JOB_SITE);
        if (jobSiteOpt.isEmpty()) return false;
        var globalPos = jobSiteOpt.get();
        if (!globalPos.dimension().equals(level.dimension())) return false;
        BlockPos pos = globalPos.pos();
        if (!level.isLoaded(pos)) return false;
        return level.getPoiManager().exists(pos, villager.getVillagerData().profession().value().heldJobSite());
    }

    /**
     * 判断村民当前是否满足刷新交易（Trade Cycling）的全部前置条件。
     */
    static boolean canCycle(ServerLevel level, Villager villager) {
        return isUntraded(villager) && !villager.isTrading() && !villager.isSleeping() && hasValidJobSite(level, villager);
    }

    /**
     * 确保未交易（或已生成过预览）的村民预先生成 {@code currentLevel + 1 .. 5} 级的未来锁定交易项，
     * 行为对齐 Visible Traders。跳过制图师第 2..5 级的预生成，因为探险家地图战利品函数会永久占用世界结构定位记录并创建地图存档文件。
     */
    static void ensurePreviewOffers(ServerLevel level, Villager villager) {
        if (level == null || villager == null || villager.isBaby() || !hasTradeableProfession(villager)) {
            return;
        }
        if (!(villager instanceof KikoVillagerAccess access)) {
            return;
        }
        // 先触发已解锁的第 1 级交易项懒加载初始化
        villager.getOffers();
        if (villager.getVillagerData().profession().is(VillagerProfession.CARTOGRAPHER)) {
            return;
        }

        int currentLevel = villager.getVillagerData().level();
        if (currentLevel >= VillagerData.MAX_VILLAGER_LEVEL) {
            return;
        }
        Map<Integer, MerchantOffers> locked = access.kiko$getLockedTiers();
        if (!isUntraded(villager) && locked.isEmpty()) {
            return;
        }
        VillagerProfession prof = villager.getVillagerData().profession().value();
        for (int tier = currentLevel + 1; tier <= VillagerData.MAX_VILLAGER_LEVEL; tier++) {
            if (locked.containsKey(tier)) continue;
            if (prof.getTrades(tier) == null) continue;
            var tierOffers = new MerchantOffers();
            access.kiko$generateOffersForTier(level, tier, tierOffers);
            if (!tierOffers.isEmpty()) {
                locked.put(tier, tierOffers);
            }
        }
    }

    /**
     * 清空并重新随机生成村民第 1 级已解锁交易及后续锁定等级预览交易（制图师仅重掷第 1 级）。
     */
    static void rerollAllOffers(ServerLevel level, Villager villager) {
        if (!(villager instanceof KikoVillagerAccess access)) return;
        MerchantOffers unlocked = villager.getOffers();
        unlocked.clear();
        access.kiko$clearLockedTiers();
        access.kiko$generateOffersForTier(level, 1, unlocked);
        if (villager.getVillagerData().profession().is(VillagerProfession.CARTOGRAPHER)) {
            return;
        }
        VillagerProfession prof = villager.getVillagerData().profession().value();
        Map<Integer, MerchantOffers> locked = access.kiko$getLockedTiers();
        for (int tier = 2; tier <= VillagerData.MAX_VILLAGER_LEVEL; tier++) {
            if (prof.getTrades(tier) == null) continue;
            var tierOffers = new MerchantOffers();
            access.kiko$generateOffersForTier(level, tier, tierOffers);
            if (!tierOffers.isEmpty()) {
                locked.put(tier, tierOffers);
            }
        }
    }

    /**
     * 在不修改实体上实时 {@link MerchantOffer} 状态的前提下，计算指定观察者视角下的原版折后 {@code costA}
     * （即使其他玩家正打开交易界面也可安全并发调用）。
     */
    static ItemStack computeEffectiveCostA(AbstractVillager merchant, Player viewer, MerchantOffer offer) {
        if (!(merchant instanceof Villager villager) || viewer == null) {
            return offer.getCostA().copy();
        }
        int diff = computeSpecialPriceDiff(villager, viewer, offer);
        MerchantOffer copy = offer.copy();
        copy.resetSpecialPriceDiff();
        if (diff != 0) {
            copy.addToSpecialPriceDiff(diff);
        }
        return copy.getCostA().copy();
    }

    /**
     * 计算玩家声望与村庄英雄状态效果带来的特殊价格差值（负数代表降价）。
     */
    static int computeSpecialPriceDiff(Villager villager, Player viewer, MerchantOffer offer) {
        if (villager == null || viewer == null) return 0;
        int diff = 0;
        int rep = villager.getPlayerReputation(viewer);
        if (rep != 0) {
            diff -= Mth.floor((float) rep * offer.getPriceMultiplier());
        }
        MobEffectInstance hero = viewer.getEffect(MobEffects.HERO_OF_THE_VILLAGE);
        if (hero != null) {
            double ratio = 0.3 + 0.0625 * hero.getAmplifier();
            int discount = (int) Math.floor(ratio * offer.getBaseCostA().getCount());
            diff -= Math.max(discount, 1);
        }
        return diff;
    }

    /**
     * 提取村民或流浪商人全部已解锁（及可选的未解锁未来等级预览）交易快照。
     */
    static List<KikoVillagers.OfferSnapshot> snapshotAllOffers(ServerLevel level, AbstractVillager merchant,
                                                               Player viewer, boolean includeLocked) {
        if (merchant instanceof Villager villager && level != null) {
            ensurePreviewOffers(level, villager);
        }
        MerchantOffers unlocked = merchant.getOffers();
        var list = new ArrayList<KikoVillagers.OfferSnapshot>(unlocked.size() + 8);
        int currentLevel = merchant instanceof Villager v ? v.getVillagerData().level() : 1;
        for (int i = 0; i < unlocked.size(); i++) {
            MerchantOffer o = unlocked.get(i);
            int tier = currentLevel == 1 ? 1 : Math.min(currentLevel, (i / 2) + 1);
            list.add(new KikoVillagers.OfferSnapshot(
                i,
                tier,
                true,
                o.getBaseCostA().copy(),
                computeEffectiveCostA(merchant, viewer, o),
                o.getCostB().copy(),
                o.getResult().copy(),
                o.getUses(),
                o.getMaxUses(),
                o.isOutOfStock(),
                o.getXp()
            ));
        }
        if (includeLocked && merchant instanceof Villager villager && villager instanceof KikoVillagerAccess access) {
            for (var entry : access.kiko$getLockedTiers().entrySet()) {
                int tier = entry.getKey();
                if (tier <= currentLevel) continue;
                for (MerchantOffer o : entry.getValue()) {
                    list.add(new KikoVillagers.OfferSnapshot(
                        -1,
                        tier,
                        false,
                        o.getBaseCostA().copy(),
                        computeEffectiveCostA(merchant, viewer, o),
                        o.getCostB().copy(),
                        o.getResult().copy(),
                        0,
                        o.getMaxUses(),
                        false,
                        o.getXp()
                    ));
                }
            }
        }
        return list;
    }

    /**
     * 将单条交易快照格式化为结构化返回字典。
     */
    static Map<String, Object> formatOfferSnapshot(KikoVillagers.OfferSnapshot snap) {
        var row = new LinkedHashMap<String, Object>();
        row.put("offer_index", snap.offerIndex());
        row.put("tier", snap.tier());
        row.put("unlocked", snap.unlocked());
        row.put("cost_a", KikoEntities.Logic.summarizeItemStack(snap.effectiveCostA()));
        if (snap.baseCostA().getCount() != snap.effectiveCostA().getCount()) {
            row.put("base_cost_a", KikoEntities.Logic.summarizeItemStack(snap.baseCostA()));
        }
        if (!snap.costB().isEmpty()) {
            row.put("cost_b", KikoEntities.Logic.summarizeItemStack(snap.costB()));
        }
        row.put("result", KikoEntities.Logic.summarizeItemStack(snap.result()));
        row.put("uses", snap.uses());
        row.put("max_uses", snap.maxUses());
        if (snap.outOfStock()) {
            row.put("out_of_stock", true);
        }
        return row;
    }

    /**
     * 生成易读的单行交易价格摘要（例如 {@code "14x minecraft:emerald + 1x minecraft:book -> 1x minecraft:enchanted_book"}）。
     */
    static String summarizePrice(KikoVillagers.OfferSnapshot snap) {
        String a = snap.effectiveCostA().getCount() + "x " + itemId(snap.effectiveCostA());
        String b = snap.costB().isEmpty() ? "" : " + " + snap.costB().getCount() + "x " + itemId(snap.costB());
        String r = snap.result().getCount() + "x " + itemId(snap.result());
        return a + b + " -> " + r;
    }

    /**
     * 计算出售筛选结果排序用的消耗数量。
     */
    static int matchingSellCostCount(KikoVillagers.OfferSnapshot snap, Identifier sellItem) {
        if (sellItem == null) return snap.effectiveCostA().getCount();
        if (sellItem.equals(BuiltInRegistries.ITEM.getKey(snap.effectiveCostA().getItem()))) {
            return snap.effectiveCostA().getCount();
        }
        if (!snap.costB().isEmpty() && sellItem.equals(BuiltInRegistries.ITEM.getKey(snap.costB().getItem()))) {
            return snap.costB().getCount();
        }
        return snap.effectiveCostA().getCount();
    }

    static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }
}
