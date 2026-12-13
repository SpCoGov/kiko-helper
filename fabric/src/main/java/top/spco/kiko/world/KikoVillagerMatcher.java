package top.spco.kiko.world;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SuspiciousStewEffects;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 村民交易表达式解析与交易快照纯内存匹配规则引擎。
 */
public sealed class KikoVillagerMatcher permits KikoVillagers.Logic {
    protected KikoVillagerMatcher() {}

    /**
     * 判断单条交易快照是否满足给定的交易筛选表达式（支持买入/卖出方向、数量、基础价/折后价、附魔等级、药水及迷之炖菜效果）。
     */
    public static boolean matchesOffer(KikoVillagers.OfferSnapshot snap, KikoVillagers.TradeExpression expr) {
        if (expr.maxTier() > 0 && snap.tier() > expr.maxTier()) {
            return false;
        }
        ItemStack costA = expr.useBasePrice() ? snap.baseCostA() : snap.effectiveCostA();
        ItemStack costB = snap.costB();
        ItemStack result = snap.result();

        if ("sell".equals(expr.direction())) {
            boolean matchA = expr.item() != null && expr.item().equals(BuiltInRegistries.ITEM.getKey(costA.getItem()));
            boolean matchB = !costB.isEmpty() && expr.item() != null
                && expr.item().equals(BuiltInRegistries.ITEM.getKey(costB.getItem()));
            if (!matchA && !matchB) return false;

            if (expr.paymentItem() != null && !expr.paymentItem().equals(BuiltInRegistries.ITEM.getKey(result.getItem()))) {
                return false;
            }
            int requiredCount = matchA ? costA.getCount() : costB.getCount();
            if (!inBounds(requiredCount, expr.minCount(), expr.maxCount())) return false;
            return inBounds(requiredCount, expr.minPrice(), expr.maxPrice());
        }

        // 买入方向（actor 购买村民出售的 result）
        if (expr.item() != null && !expr.item().equals(BuiltInRegistries.ITEM.getKey(result.getItem()))) {
            return false;
        }
        if (!inBounds(result.getCount(), expr.minCount(), expr.maxCount())) {
            return false;
        }

        int priceCount;
        if (expr.paymentItem() != null) {
            boolean payA = expr.paymentItem().equals(BuiltInRegistries.ITEM.getKey(costA.getItem()));
            boolean payB = !costB.isEmpty() && expr.paymentItem().equals(BuiltInRegistries.ITEM.getKey(costB.getItem()));
            if (!payA && !payB) return false;
            priceCount = payA ? costA.getCount() : costB.getCount();
        } else {
            priceCount = costA.getCount();
        }
        if (!inBounds(priceCount, expr.minPrice(), expr.maxPrice())) {
            return false;
        }

        if (!expr.enchantments().isEmpty()) {
            Map<Identifier, Integer> present = extractEnchantLevels(result);
            for (KikoVillagers.EnchantConstraint ec : expr.enchantments()) {
                Integer lvl = present.get(ec.id());
                if (lvl == null) return false;
                if (ec.minLevel() > 0 && lvl < ec.minLevel()) return false;
                if (ec.maxLevel() > 0 && lvl > ec.maxLevel()) return false;
            }
        }

        if (expr.potion() != null) {
            var potionContents = result.get(DataComponents.POTION_CONTENTS);
            if (potionContents == null || potionContents.potion().isEmpty()) return false;
            Identifier actual = Identifier.tryParse(potionContents.potion().get().getRegisteredName());
            if (!expr.potion().equals(actual)) return false;
        }

        if (expr.stewEffect() != null) {
            SuspiciousStewEffects stew = result.get(DataComponents.SUSPICIOUS_STEW_EFFECTS);
            if (stew == null || stew.effects().isEmpty()) return false;
            boolean hit = false;
            for (SuspiciousStewEffects.Entry e : stew.effects()) {
                if (expr.stewEffect().equals(Identifier.tryParse(e.effect().getRegisteredName()))) {
                    hit = true;
                    break;
                }
            }
            if (!hit) return false;
        }

        return true;
    }

    /**
     * 在一组交易快照中按 {@code any}（任一表达式命中）或 {@code all}（全部表达式均命中）筛选匹配的去重快照列表；未命中时返回 {@code null}。
     */
    public static List<KikoVillagers.OfferSnapshot> findMatchingSnapshots(List<KikoVillagers.OfferSnapshot> snaps,
                                                                          List<KikoVillagers.TradeExpression> expressions,
                                                                          boolean requireAll) {
        if (expressions.isEmpty()) return List.of();
        var matchedUnique = new ArrayList<KikoVillagers.OfferSnapshot>();
        for (KikoVillagers.TradeExpression expr : expressions) {
            boolean exprHit = false;
            for (KikoVillagers.OfferSnapshot snap : snaps) {
                if (matchesOffer(snap, expr)) {
                    exprHit = true;
                    if (!matchedUnique.contains(snap)) {
                        matchedUnique.add(snap);
                    }
                }
            }
            if (requireAll && !exprHit) {
                return null;
            }
        }
        return matchedUnique.isEmpty() ? null : matchedUnique;
    }

    /**
     * 将 JSON 对象解析并校验为 {@link KikoVillagers.TradeExpression}。
     */
    static KikoVillagers.ParsedExpression parseExpression(JsonObject obj, String direction, boolean allowItemlessEnchantSearch) {
        String rawItem = KikoWorldJson.stringArg(obj, "item");
        if (rawItem == null) return new KikoVillagers.ParsedExpression(null, "item 参数必须为字符串。");
        Identifier itemId = null;
        if (!rawItem.isEmpty()) {
            itemId = normalizeId(rawItem);
            if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) {
                return new KikoVillagers.ParsedExpression(null, "未知物品 ID：" + rawItem);
            }
        }

        String rawPayment = KikoWorldJson.stringArg(obj, "payment_item");
        Identifier paymentId = null;
        if (rawPayment != null && !rawPayment.isEmpty()) {
            paymentId = normalizeId(rawPayment);
            if (paymentId == null || !BuiltInRegistries.ITEM.containsKey(paymentId)) {
                return new KikoVillagers.ParsedExpression(null, "未知交换物 ID：" + rawPayment);
            }
        }

        int minCount = optNonNegInt(obj, "min_count", 0);
        int maxCount = optNonNegInt(obj, "max_count", 0);
        if (minCount < 0 || maxCount < 0 || (minCount > 0 && maxCount > 0 && minCount > maxCount)) {
            return new KikoVillagers.ParsedExpression(null, "min_count / max_count 范围无效。");
        }

        int minPrice = optNonNegInt(obj, "min_price", 0);
        int maxPrice = optNonNegInt(obj, "max_price", 0);
        if (minPrice < 0 || maxPrice < 0 || (minPrice > 0 && maxPrice > 0 && minPrice > maxPrice)) {
            return new KikoVillagers.ParsedExpression(null, "min_price / max_price 范围无效。");
        }

        boolean useBasePrice = KikoWorldJson.boolArg(obj, "use_base_price", false);
        int maxTier = optNonNegInt(obj, "max_tier", 0);
        if (maxTier < 0 || maxTier > VillagerData.MAX_VILLAGER_LEVEL) {
            return new KikoVillagers.ParsedExpression(null, "max_tier 必须在 0 到 5 之间。");
        }

        var enchants = new ArrayList<KikoVillagers.EnchantConstraint>();
        if (obj != null && obj.has("enchantments") && !obj.get("enchantments").isJsonNull()) {
            if (!obj.get("enchantments").isJsonArray()) {
                return new KikoVillagers.ParsedExpression(null, "enchantments 必须为数组。");
            }
            for (JsonElement elem : obj.getAsJsonArray("enchantments")) {
                if (!(elem instanceof JsonObject eo)) {
                    return new KikoVillagers.ParsedExpression(null, "enchantments 元素必须为对象。");
                }
                String rawEnchId = KikoWorldJson.stringArg(eo, "id");
                Identifier enchId = normalizeId(rawEnchId);
                if (enchId == null) {
                    return new KikoVillagers.ParsedExpression(null, "无效的附魔 ID：" + rawEnchId);
                }
                int minLvl = optNonNegInt(eo, "min_level", 1);
                int maxLvl = optNonNegInt(eo, "max_level", 0);
                if (minLvl < 0 || maxLvl < 0 || (minLvl > 0 && maxLvl > 0 && minLvl > maxLvl)) {
                    return new KikoVillagers.ParsedExpression(null, "附魔 " + enchId + " 的 min_level / max_level 范围无效。");
                }
                enchants.add(new KikoVillagers.EnchantConstraint(enchId, minLvl, maxLvl));
            }
        }

        String rawPotion = KikoWorldJson.stringArg(obj, "potion");
        Identifier potionId = null;
        if (rawPotion != null && !rawPotion.isEmpty()) {
            potionId = normalizeId(rawPotion);
            if (potionId == null || !BuiltInRegistries.POTION.containsKey(potionId)) {
                return new KikoVillagers.ParsedExpression(null, "未知药水 ID：" + rawPotion);
            }
        }

        String rawStew = KikoWorldJson.stringArg(obj, "suspicious_stew_effect");
        Identifier stewId = null;
        if (rawStew != null && !rawStew.isEmpty()) {
            stewId = normalizeId(rawStew);
            if (stewId == null || !BuiltInRegistries.MOB_EFFECT.containsKey(stewId)) {
                return new KikoVillagers.ParsedExpression(null, "未知药水效果 ID：" + rawStew);
            }
        }

        if (itemId == null && !(allowItemlessEnchantSearch && (!enchants.isEmpty() || potionId != null || stewId != null))) {
            return new KikoVillagers.ParsedExpression(null, "请指定目标物品 ID（item）。");
        }

        return new KikoVillagers.ParsedExpression(new KikoVillagers.TradeExpression(
            direction, itemId, minCount, maxCount, paymentId,
            minPrice, maxPrice, useBasePrice, maxTier,
            List.copyOf(enchants), potionId, stewId
        ), null);
    }

    /**
     * 规范化命名空间标识符（缺省命名空间自动补全 {@code minecraft:}）。
     */
    static Identifier normalizeId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) return null;
        if (trimmed.indexOf(':') < 0) {
            trimmed = "minecraft:" + trimmed;
        }
        return Identifier.tryParse(trimmed);
    }

    static String normalizeIdString(String raw) {
        Identifier id = normalizeId(raw);
        return id == null ? "" : id.toString();
    }

    static boolean inBounds(int value, int min, int max) {
        if (min > 0 && value < min) return false;
        return max <= 0 || value <= max;
    }

    private static int optNonNegInt(JsonObject args, String key, int fallback) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return fallback;
        Integer v = KikoWorldJson.intArg(args, key);
        return v == null ? -1 : v;
    }

    private static Map<Identifier, Integer> extractEnchantLevels(ItemStack stack) {
        var map = new HashMap<Identifier, Integer>();
        ItemEnchantments direct = stack.get(DataComponents.ENCHANTMENTS);
        if (direct != null) {
            for (var e : direct.entrySet()) {
                Identifier id = Identifier.tryParse(e.getKey().getRegisteredName());
                if (id != null) map.put(id, e.getIntValue());
            }
        }
        ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
        if (stored != null) {
            for (var e : stored.entrySet()) {
                Identifier id = Identifier.tryParse(e.getKey().getRegisteredName());
                if (id != null) map.put(id, e.getIntValue());
            }
        }
        return map;
    }
}
