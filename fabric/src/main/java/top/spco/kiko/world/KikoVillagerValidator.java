package top.spco.kiko.world;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.util.Unit;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.trading.TradeSet;
import net.minecraft.world.item.trading.VillagerTrade;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 数据驱动村民交易池（{@link TradeSet} / {@link VillagerTrade}）静态可达性校验器：
 * 在执行刷新前精确验证目标物品、附魔池与附魔等级区间、药水/炖菜效果、群系变种条件以及声望折扣后的价格上下界。
 */
final class KikoVillagerValidator {
    private KikoVillagerValidator() {}

    /**
     * 针对目标村民的真实职业交易表与当前玩家声望，验证交易筛选表达式是否存在理论可刷出的交易项。
     */
    static KikoVillagers.ValidationResult validateExpressionForVillager(ServerLevel level, Villager villager,
                                                                        Player viewer, KikoVillagers.TradeExpression expr) {
        if (expr.item() == null) {
            return KikoVillagers.ValidationResult.fail("必须指定目标物品 item。");
        }
        RegistryAccess registries = level.registryAccess();
        Registry<TradeSet> tradeSetRegistry = registries.lookupOrThrow(Registries.TRADE_SET);
        Registry<Enchantment> enchantRegistry = registries.lookupOrThrow(Registries.ENCHANTMENT);
        Registry<Potion> potionRegistry = registries.lookupOrThrow(Registries.POTION);
        RegistryOps<JsonElement> registryOps = registries.createSerializationContext(JsonOps.INSTANCE);

        // 先校验附魔自身等级范围与多附魔互斥性
        for (KikoVillagers.EnchantConstraint ec : expr.enchantments()) {
            var holderOpt = enchantRegistry.getOptional(ec.id());
            if (holderOpt.isEmpty()) {
                return KikoVillagers.ValidationResult.fail("未知附魔 ID：" + ec.id());
            }
            Enchantment ench = holderOpt.get();
            int maxLvl = ench.getMaxLevel();
            int minLvl = ench.getMinLevel();
            int reqMin = ec.minLevel() <= 0 ? minLvl : ec.minLevel();
            int reqMax = ec.maxLevel() <= 0 ? maxLvl : ec.maxLevel();
            if (reqMin > maxLvl || reqMax < minLvl || reqMin > reqMax) {
                return KikoVillagers.ValidationResult.fail("附魔 " + ec.id() + " 的有效等级范围为 " + minLvl + "–" + maxLvl
                    + "，请求的等级范围无法刷出。");
            }
        }
        if (expr.enchantments().size() > 1) {
            var holders = new ArrayList<Holder<Enchantment>>(expr.enchantments().size());
            for (KikoVillagers.EnchantConstraint ec : expr.enchantments()) {
                enchantRegistry.get(ec.id()).ifPresent(holders::add);
            }
            for (int i = 0; i < holders.size(); i++) {
                for (int j = i + 1; j < holders.size(); j++) {
                    if (!Enchantment.areCompatible(holders.get(i), holders.get(j))) {
                        return KikoVillagers.ValidationResult.fail("附魔 " + expr.enchantments().get(i).id()
                            + " 与 " + expr.enchantments().get(j).id() + " 互斥，无法同时出现在同一件物品上。");
                    }
                }
            }
        }

        LootParams lootParams = new LootParams.Builder(level)
            .withParameter(LootContextParams.ORIGIN, villager.position())
            .withParameter(LootContextParams.THIS_ENTITY, villager)
            .withParameter(LootContextParams.ADDITIONAL_COST_COMPONENT_ALLOWED, Unit.INSTANCE)
            .create(LootContextParamSets.VILLAGER_TRADE);
        LootContext lootContext = new LootContext.Builder(lootParams).create(Optional.empty());

        VillagerProfession prof = villager.getVillagerData().profession().value();
        boolean isCartographer = villager.getVillagerData().profession().is(VillagerProfession.CARTOGRAPHER);
        int maxSafeTier = isCartographer ? 1 : VillagerData.MAX_VILLAGER_LEVEL;
        int allowedMaxTier = expr.maxTier() > 0 ? Math.min(expr.maxTier(), maxSafeTier) : maxSafeTier;

        int playerRep = viewer == null ? 0 : villager.getPlayerReputation(viewer);
        MobEffectInstance heroEffect = viewer == null ? null : viewer.getEffect(MobEffects.HERO_OF_THE_VILLAGE);
        Integer heroAmplifier = heroEffect == null ? null : heroEffect.getAmplifier();

        var validTiers = new ArrayList<Integer>();
        int globalMinPrice = Integer.MAX_VALUE;
        int globalMaxPrice = Integer.MIN_VALUE;

        var higherOnlyTiers = new ArrayList<Integer>();
        boolean failedVariantPredicate = false;
        String specificFailure = null;

        for (int tier = 1; tier <= VillagerData.MAX_VILLAGER_LEVEL; tier++) {
            ResourceKey<TradeSet> setKey = prof.getTrades(tier);
            if (setKey == null) continue;
            Optional<TradeSet> tradeSetOpt = tradeSetRegistry.getOptional(setKey);
            if (tradeSetOpt.isEmpty()) continue;

            for (Holder<VillagerTrade> holder : tradeSetOpt.get().trades()) {
                var encoded = VillagerTrade.CODEC.encodeStart(registryOps, holder.value()).result();
                if (encoded.isEmpty() || !encoded.get().isJsonObject()) continue;
                JsonObject json = encoded.get().getAsJsonObject();

                // 先检查物品匹配，以便在群系变种受限时给出精确诊断提示
                KikoVillagers.CandidateCheck check = evaluateTradeJson(
                    json, expr, enchantRegistry, potionRegistry,
                    playerRep, heroAmplifier
                );
                if (!check.itemMatched()) continue;

                // 对实时村民评估 merchant_predicate（如沼泽/雪原群系村民外观条件）
                if (json.has("merchant_predicate")) {
                    var condOpt = LootItemCondition.CODEC.parse(registryOps, json.get("merchant_predicate")).result();
                    if (condOpt.isPresent() && !condOpt.get().value().test(lootContext)) {
                        failedVariantPredicate = true;
                        continue;
                    }
                }

                if (!check.attributesAndPriceMatched()) {
                    if (specificFailure == null && check.failureReason() != null) {
                        specificFailure = check.failureReason();
                    }
                    continue;
                }

                if (tier <= allowedMaxTier) {
                    if (!validTiers.contains(tier)) validTiers.add(tier);
                    globalMinPrice = Math.min(globalMinPrice, check.minPrice());
                    globalMaxPrice = Math.max(globalMaxPrice, check.maxPrice());
                } else {
                    if (!higherOnlyTiers.contains(tier)) higherOnlyTiers.add(tier);
                }
            }
        }

        if (!validTiers.isEmpty()) {
            return KikoVillagers.ValidationResult.ok(globalMinPrice, globalMaxPrice, validTiers);
        }
        if (!higherOnlyTiers.isEmpty()) {
            if (isCartographer && expr.maxTier() != 1) {
                return KikoVillagers.ValidationResult.fail("制图师第 " + higherOnlyTiers
                    + " 级包含探险家地图，预生成会消耗世界结构定位记录并生成大量地图存档，仅支持刷新制图师第 1 级交易（请先升级至对应等级解锁）。");
            }
            return KikoVillagers.ValidationResult.fail("该交易仅在职业第 " + higherOnlyTiers + " 级交易池中可刷出，当前限制 max_tier=" + allowedMaxTier + " 无法刷出。");
        }
        if (specificFailure != null) {
            return KikoVillagers.ValidationResult.fail(specificFailure);
        }
        if (failedVariantPredicate) {
            return KikoVillagers.ValidationResult.fail("该交易受村民群系外观（villager/variant）限制，当前群系类型的村民（"
                + villager.getVillagerData().type().getRegisteredName() + "）无法刷出。");
        }
        String actionText = "buy".equals(expr.direction()) ? "出售 " : "收购 ";
        return KikoVillagers.ValidationResult.fail("该职业交易表中不存在" + actionText + expr.item() + " 的交易项。");
    }

    /**
     * 针对编码后的单条 {@link VillagerTrade} JSON 定义，计算物品匹配、附魔/药水可达性与价格区间重叠情况。
     */
    static KikoVillagers.CandidateCheck evaluateTradeJson(JsonObject json,
                                                          KikoVillagers.TradeExpression expr,
                                                          HolderLookup.RegistryLookup<Enchantment> enchantRegistry,
                                                          HolderLookup.RegistryLookup<Potion> potionRegistry,
                                                          int playerReputation,
                                                          Integer heroAmplifier) {
        JsonObject givesObj = json.has("gives") && json.get("gives").isJsonObject() ? json.getAsJsonObject("gives") : null;
        JsonObject wantsObj = json.has("wants") && json.get("wants").isJsonObject() ? json.getAsJsonObject("wants") : null;
        if (givesObj == null || wantsObj == null) {
            return new KikoVillagers.CandidateCheck(false, false, 0, 0, null);
        }
        JsonObject addWantsObj = json.has("additional_wants") && json.get("additional_wants").isJsonObject()
            ? json.getAsJsonObject("additional_wants") : null;

        Identifier givesId = KikoVillagerMatcher.normalizeId(KikoWorldJson.stringArg(givesObj, "id"));
        int givesCount = givesObj.has("count") ? givesObj.get("count").getAsInt() : 1;

        Identifier wantsId = KikoVillagerMatcher.normalizeId(KikoWorldJson.stringArg(wantsObj, "id"));
        int[] wantsBaseRange = parseIntProviderBounds(wantsObj.get("count"), 1);

        Identifier addWantsId = addWantsObj == null ? null : KikoVillagerMatcher.normalizeId(KikoWorldJson.stringArg(addWantsObj, "id"));
        int[] addWantsRange = addWantsObj == null ? null : parseIntProviderBounds(addWantsObj.get("count"), 1);

        float repDiscount = parseFloatProviderConstant(json.get("reputation_discount"), 0.0F);

        if ("sell".equals(expr.direction())) {
            boolean matchA = expr.item().equals(wantsId);
            boolean matchB = addWantsId != null && expr.item().equals(addWantsId);
            if (!matchA && !matchB) {
                return new KikoVillagers.CandidateCheck(false, false, 0, 0, null);
            }
            if (expr.paymentItem() != null && !expr.paymentItem().equals(givesId)) {
                return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                    "村民收购 " + expr.item() + " 时支付的是 " + givesId + "，而非 " + expr.paymentItem() + "。");
            }
            if (!expr.enchantments().isEmpty() || expr.potion() != null || expr.stewEffect() != null) {
                return new KikoVillagers.CandidateCheck(true, false, 0, 0, "村民收购交易不支持指定附魔或药水产物条件。");
            }
            int maxStack = maxStackSize(matchA ? wantsId : addWantsId);
            int[] rawRange = matchA ? wantsBaseRange : addWantsRange;
            int minCost = Mth.clamp(rawRange[0], 1, maxStack);
            int maxCost = Mth.clamp(rawRange[1], 1, maxStack);
            if (matchA && !expr.useBasePrice()) {
                int[] discounted = applyVillagerDiscountBounds(minCost, maxCost, maxStack, playerReputation, repDiscount, heroAmplifier);
                minCost = discounted[0];
                maxCost = discounted[1];
            }
            if (!rangeOverlaps(minCost, maxCost, expr.minCount(), expr.maxCount())) {
                return new KikoVillagers.CandidateCheck(true, false, minCost, maxCost,
                    "每次交易所需数量范围为 " + minCost + "–" + maxCost + "，与请求的 min_count/max_count 不重叠。");
            }
            if (!rangeOverlaps(minCost, maxCost, expr.minPrice(), expr.maxPrice())) {
                return new KikoVillagers.CandidateCheck(true, false, minCost, maxCost,
                    "该收购交易所需物品数量范围为 " + minCost + "–" + maxCost + "，不在请求的预期价格范围（"
                        + formatRequestedRange(expr.minPrice(), expr.maxPrice()) + "）内。");
            }
            return new KikoVillagers.CandidateCheck(true, true, minCost, maxCost, null);
        }

        // 买入方向（EnchantRandomlyFunction 会将 gives 为 minecraft:book 的产物转化为 minecraft:enchanted_book）
        List<JsonObject> modifiers = extractModifiers(json.get("given_item_modifier"));
        boolean hasEnchantRandomly = modifiers.stream()
            .anyMatch(m -> "minecraft:enchant_randomly".equals(KikoVillagerMatcher.normalizeIdString(KikoWorldJson.stringArg(m, "type"))));
        Identifier effectiveGivesId = (Items.BOOK.builtInRegistryHolder().key().identifier().equals(givesId) && hasEnchantRandomly)
            ? Items.ENCHANTED_BOOK.builtInRegistryHolder().key().identifier()
            : givesId;

        if (!expr.item().equals(effectiveGivesId)) {
            return new KikoVillagers.CandidateCheck(false, false, 0, 0, null);
        }
        if (!rangeOverlaps(givesCount, givesCount, expr.minCount(), expr.maxCount())) {
            return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                "该交易单次产出数量固定为 " + givesCount + "，不在请求的 min_count/max_count 范围内。");
        }
        if (expr.paymentItem() != null && !expr.paymentItem().equals(wantsId) && !expr.paymentItem().equals(addWantsId)) {
            return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                "购买 " + expr.item() + " 需要支付 " + wantsId + "，而非 " + expr.paymentItem() + "。");
        }

        // 附魔修饰器引入的附加价格区间
        int minAddCost = 0;
        int maxAddCost = 0;
        Set<Identifier> doublePriceEnchants = resolveHolderSetIds(json.get("double_trade_price_enchantments"), enchantRegistry);

        JsonObject enchantRandomlyMod = findModifier(modifiers, "minecraft:enchant_randomly");
        JsonObject enchantLevelsMod = findModifier(modifiers, "minecraft:enchant_with_levels");

        if (enchantRandomlyMod != null) {
            boolean includeCost = !enchantRandomlyMod.has("include_additional_cost_component")
                || enchantRandomlyMod.get("include_additional_cost_component").getAsBoolean();
            Set<Identifier> pool = enchantRandomlyMod.has("options")
                ? resolveHolderSetIds(enchantRandomlyMod.get("options"), enchantRegistry)
                : allRegistryIds(enchantRegistry);

            if (expr.enchantments().size() > 1) {
                return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                    "村民的单本随机附魔书交易每次只能刷出 1 种附魔，无法在同一本书上同时刷出多种附魔。");
            }
            if (expr.enchantments().size() == 1) {
                KikoVillagers.EnchantConstraint ec = expr.enchantments().getFirst();
                if (!pool.contains(ec.id())) {
                    return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                        "附魔 " + ec.id() + " 不在该村民的可交易附魔池内（如灵魂疾行、迅捷潜行、风爆等无法由图书管理员刷出）。");
                }
                Enchantment ench = enchantRegistry.getOrThrow(ResourceKey.create(Registries.ENCHANTMENT, ec.id())).value();
                int lMin = Math.max(ench.getMinLevel(), ec.minLevel() <= 0 ? ench.getMinLevel() : ec.minLevel());
                int lMax = Math.min(ench.getMaxLevel(), ec.maxLevel() <= 0 ? ench.getMaxLevel() : ec.maxLevel());
                if (includeCost) {
                    int cMin = 2 + 3 * lMin;
                    int cMax = 6 + 13 * lMax;
                    if (doublePriceEnchants.contains(ec.id())) {
                        cMin *= 2;
                        cMax *= 2;
                    }
                    minAddCost = cMin;
                    maxAddCost = cMax;
                }
            } else if (includeCost) {
                minAddCost = 5; // 1 级非双倍附魔最低附加价：2 + 3*1 = 5
                maxAddCost = 64;
            }
        } else if (enchantLevelsMod != null) {
            boolean includeCost = !enchantLevelsMod.has("include_additional_cost_component")
                || enchantLevelsMod.get("include_additional_cost_component").getAsBoolean();
            int[] lvlBounds = parseIntProviderBounds(enchantLevelsMod.get("levels"), 5);
            if (includeCost) {
                minAddCost = Math.max(0, lvlBounds[0]);
                maxAddCost = Math.max(0, lvlBounds[1]);
            }
            if (!expr.enchantments().isEmpty()) {
                Set<Identifier> pool = enchantLevelsMod.has("options")
                    ? resolveHolderSetIds(enchantLevelsMod.get("options"), enchantRegistry)
                    : allRegistryIds(enchantRegistry);
                Item targetItemObj = BuiltInRegistries.ITEM.getValue(effectiveGivesId);
                ItemStack probeStack = new ItemStack(targetItemObj);
                for (KikoVillagers.EnchantConstraint ec : expr.enchantments()) {
                    if (!pool.contains(ec.id())) {
                        return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                            "附魔 " + ec.id() + " 不在该村民装备附魔池（#minecraft:on_traded_equipment）中（例如宝藏附魔经验修补不能在铁匠出售的装备上直接刷出）。");
                    }
                    Enchantment ench = enchantRegistry.getOrThrow(ResourceKey.create(Registries.ENCHANTMENT, ec.id())).value();
                    if (!ench.isPrimaryItem(probeStack) && !ench.isSupportedItem(probeStack)) {
                        return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                            "附魔 " + ec.id() + " 无法附在物品 " + effectiveGivesId + " 上。");
                    }
                    // 校验最高附魔台修正等级是否可达目标附魔最低等级要求
                    var enchantable = probeStack.get(DataComponents.ENCHANTABLE);
                    int enchValue = enchantable == null ? 1 : enchantable.value();
                    int maxModifiedLevel = Math.round((lvlBounds[1] + 1 + (enchValue / 4) * 2) * 1.15F);
                    int reqMinLvl = ec.minLevel() <= 0 ? ench.getMinLevel() : ec.minLevel();
                    if (ench.getMinCost(reqMinLvl) > maxModifiedLevel) {
                        return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                            "该村民装备附魔等级上限（" + lvlBounds[0] + "–" + lvlBounds[1] + " 级）不足以刷出 "
                                + ec.id() + " 等级 " + reqMinLvl + "。");
                    }
                }
            }
        } else if (!expr.enchantments().isEmpty()) {
            Set<Identifier> staticEnchants = extractStaticEnchantIds(givesObj);
            for (KikoVillagers.EnchantConstraint ec : expr.enchantments()) {
                if (!staticEnchants.contains(ec.id())) {
                    return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                        "该村民出售的 " + effectiveGivesId + " 为无附魔或固定属性物品，无法刷出附魔 " + ec.id() + "。");
                }
            }
        }

        // 校验药水属性约束
        if (expr.potion() != null) {
            JsonObject randPotionMod = findModifier(modifiers, "minecraft:set_random_potion");
            JsonObject fixedPotionMod = findModifier(modifiers, "minecraft:set_potion");
            if (randPotionMod != null) {
                Set<Identifier> pool = randPotionMod.has("options")
                    ? resolveHolderSetIds(randPotionMod.get("options"), potionRegistry)
                    : allRegistryIds(potionRegistry);
                if (!pool.contains(expr.potion())) {
                    return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                        "药水类型 " + expr.potion() + " 不在该村民的可刷出药水池内。");
                }
            } else if (fixedPotionMod != null) {
                Identifier fixedId = KikoVillagerMatcher.normalizeId(KikoWorldJson.stringArg(fixedPotionMod, "id"));
                if (!expr.potion().equals(fixedId)) {
                    return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                        "该交易固定药水为 " + fixedId + "，无法刷出 " + expr.potion() + "。");
                }
            } else {
                return new KikoVillagers.CandidateCheck(true, false, 0, 0, "该交易产物不包含药水属性。");
            }
        }

        // 校验迷之炖菜药水效果约束
        if (expr.stewEffect() != null) {
            JsonObject stewMod = findModifier(modifiers, "minecraft:set_stew_effect");
            if (stewMod == null || !stewModContainsEffect(stewMod, expr.stewEffect())) {
                return new KikoVillagers.CandidateCheck(true, false, 0, 0,
                    "该迷之炖菜交易池中不包含药水效果 " + expr.stewEffect() + "。");
            }
        }

        // 计算支付槽位精确价格区间
        boolean checkSecondSlot = expr.paymentItem() != null && expr.paymentItem().equals(addWantsId) && !expr.paymentItem().equals(wantsId);
        int maxStack = maxStackSize(checkSecondSlot ? addWantsId : wantsId);
        int minPrice;
        int maxPrice;
        if (checkSecondSlot) {
            minPrice = Mth.clamp(addWantsRange[0], 1, maxStack);
            maxPrice = Mth.clamp(addWantsRange[1], 1, maxStack);
        } else {
            minPrice = Mth.clamp(wantsBaseRange[0] + minAddCost, 1, maxStack);
            maxPrice = Mth.clamp(wantsBaseRange[1] + maxAddCost, 1, maxStack);
            if (!expr.useBasePrice()) {
                int[] discounted = applyVillagerDiscountBounds(minPrice, maxPrice, maxStack, playerReputation, repDiscount, heroAmplifier);
                minPrice = discounted[0];
                maxPrice = discounted[1];
            }
        }

        if (!rangeOverlaps(minPrice, maxPrice, expr.minPrice(), expr.maxPrice())) {
            return new KikoVillagers.CandidateCheck(true, false, minPrice, maxPrice,
                "价格范围超出该村民交易表界限：该交易可能的价格范围为 " + minPrice + "–" + maxPrice
                    + "（" + (checkSecondSlot ? addWantsId : wantsId) + "），与请求的预期价格范围（"
                    + formatRequestedRange(expr.minPrice(), expr.maxPrice()) + "）无交集。");
        }
        return new KikoVillagers.CandidateCheck(true, true, minPrice, maxPrice, null);
    }

    private static int[] applyVillagerDiscountBounds(int baseMin, int baseMax, int maxStack,
                                                     int playerReputation, float repMultiplier,
                                                     Integer heroAmplifier) {
        int adjMin = applySingleDiscount(baseMin, maxStack, playerReputation, repMultiplier, heroAmplifier);
        int adjMax = applySingleDiscount(baseMax, maxStack, playerReputation, repMultiplier, heroAmplifier);
        return new int[]{Math.min(adjMin, adjMax), Math.max(adjMin, adjMax)};
    }

    private static int applySingleDiscount(int baseCount, int maxStack, int playerReputation,
                                           float repMultiplier, Integer heroAmplifier) {
        int diff = 0;
        if (playerReputation != 0) {
            diff -= Mth.floor((float) playerReputation * repMultiplier);
        }
        if (heroAmplifier != null) {
            double ratio = 0.3 + 0.0625 * heroAmplifier;
            int hero = (int) Math.floor(ratio * baseCount);
            diff -= Math.max(hero, 1);
        }
        return Mth.clamp(baseCount + diff, 1, maxStack);
    }

    private static int maxStackSize(Identifier itemId) {
        if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) return 64;
        return BuiltInRegistries.ITEM.getValue(itemId).getDefaultMaxStackSize();
    }

    private static int[] parseIntProviderBounds(JsonElement elem, int defaultVal) {
        if (elem == null || elem.isJsonNull()) return new int[]{defaultVal, defaultVal};
        if (elem.isJsonPrimitive() && elem.getAsJsonPrimitive().isNumber()) {
            int v = elem.getAsInt();
            return new int[]{v, v};
        }
        if (elem.isJsonObject()) {
            JsonObject obj = elem.getAsJsonObject();
            String type = KikoVillagerMatcher.normalizeIdString(KikoWorldJson.stringArg(obj, "type"));
            if ("minecraft:uniform".equals(type)) {
                int[] minB = parseIntProviderBounds(obj.get("min"), defaultVal);
                int[] maxB = parseIntProviderBounds(obj.get("max"), defaultVal);
                return new int[]{Math.min(minB[0], maxB[0]), Math.max(minB[1], maxB[1])};
            }
            if ("minecraft:constant".equals(type) && obj.has("value")) {
                int v = obj.get("value").getAsInt();
                return new int[]{v, v};
            }
            if ("minecraft:binomial".equals(type) && obj.has("n")) {
                int[] nB = parseIntProviderBounds(obj.get("n"), defaultVal);
                return new int[]{0, Math.max(0, nB[1])};
            }
            if (obj.has("min") && obj.has("max")) {
                int[] minB = parseIntProviderBounds(obj.get("min"), defaultVal);
                int[] maxB = parseIntProviderBounds(obj.get("max"), defaultVal);
                return new int[]{Math.min(minB[0], maxB[0]), Math.max(minB[1], maxB[1])};
            }
        }
        return new int[]{defaultVal, defaultVal};
    }

    private static float parseFloatProviderConstant(JsonElement elem, float defaultVal) {
        if (elem == null || elem.isJsonNull()) return defaultVal;
        if (elem.isJsonPrimitive() && elem.getAsJsonPrimitive().isNumber()) {
            return elem.getAsFloat();
        }
        if (elem.isJsonObject() && elem.getAsJsonObject().has("value")) {
            return elem.getAsJsonObject().get("value").getAsFloat();
        }
        return defaultVal;
    }

    private static List<JsonObject> extractModifiers(JsonElement elem) {
        if (elem == null || elem.isJsonNull()) return List.of();
        var out = new ArrayList<JsonObject>();
        if (elem.isJsonObject()) {
            out.add(elem.getAsJsonObject());
        } else if (elem.isJsonArray()) {
            for (JsonElement child : elem.getAsJsonArray()) {
                if (child.isJsonObject()) out.add(child.getAsJsonObject());
            }
        }
        return out;
    }

    private static JsonObject findModifier(List<JsonObject> modifiers, String targetType) {
        for (JsonObject m : modifiers) {
            if (targetType.equals(KikoVillagerMatcher.normalizeIdString(KikoWorldJson.stringArg(m, "type")))) {
                return m;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> Set<Identifier> resolveHolderSetIds(JsonElement elem, HolderLookup.RegistryLookup<T> registry) {
        var ids = new HashSet<Identifier>();
        if (elem == null || elem.isJsonNull()) return ids;
        ResourceKey<? extends Registry<T>> regKey = (ResourceKey<? extends Registry<T>>) registry.key();
        if (elem.isJsonPrimitive() && elem.getAsJsonPrimitive().isString()) {
            String raw = elem.getAsString().strip();
            if (raw.startsWith("#")) {
                Identifier tagId = KikoVillagerMatcher.normalizeId(raw.substring(1));
                if (tagId != null) {
                    TagKey<T> tagKey = TagKey.create(regKey, tagId);
                    Optional<HolderSet.Named<T>> named = registry.get(tagKey);
                    if (named.isPresent()) {
                        try {
                            for (Holder<T> holder : named.get()) {
                                holder.unwrapKey().ifPresent(k -> ids.add(k.identifier()));
                            }
                        } catch (IllegalStateException | UnsupportedOperationException ignoredUnbound) {
                        }
                    }
                }
            } else {
                Identifier id = KikoVillagerMatcher.normalizeId(raw);
                if (id != null && registry.get(ResourceKey.create(regKey, id)).isPresent()) ids.add(id);
            }
        } else if (elem.isJsonArray()) {
            for (JsonElement item : elem.getAsJsonArray()) {
                if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
                    Identifier id = KikoVillagerMatcher.normalizeId(item.getAsString());
                    if (id != null && registry.get(ResourceKey.create(regKey, id)).isPresent()) ids.add(id);
                }
            }
        }
        return ids;
    }

    private static <T> Set<Identifier> allRegistryIds(HolderLookup.RegistryLookup<T> registry) {
        var set = new HashSet<Identifier>();
        registry.listElementIds().forEach(k -> set.add(k.identifier()));
        return set;
    }

    private static Set<Identifier> extractStaticEnchantIds(JsonObject givesObj) {
        var ids = new HashSet<Identifier>();
        if (!givesObj.has("components") || !givesObj.get("components").isJsonObject()) return ids;
        JsonObject comps = givesObj.getAsJsonObject("components");
        for (String key : List.of("minecraft:enchantments", "minecraft:stored_enchantments")) {
            if (comps.has(key) && comps.get(key).isJsonObject()) {
                JsonObject mapObj = comps.getAsJsonObject(key);
                JsonObject levels = mapObj.has("levels") && mapObj.get("levels").isJsonObject()
                    ? mapObj.getAsJsonObject("levels") : mapObj;
                for (String enchKey : levels.keySet()) {
                    Identifier id = KikoVillagerMatcher.normalizeId(enchKey);
                    if (id != null) ids.add(id);
                }
            }
        }
        return ids;
    }

    private static boolean stewModContainsEffect(JsonObject stewMod, Identifier effectId) {
        if (!stewMod.has("effects") || !stewMod.get("effects").isJsonArray()) return false;
        for (JsonElement elem : stewMod.getAsJsonArray("effects")) {
            if (elem.isJsonObject()) {
                Identifier type = KikoVillagerMatcher.normalizeId(KikoWorldJson.stringArg(elem.getAsJsonObject(), "type"));
                if (effectId.equals(type)) return true;
            }
        }
        return false;
    }

    private static boolean rangeOverlaps(int possibleMin, int possibleMax, int reqMin, int reqMax) {
        int lo = reqMin > 0 ? reqMin : Integer.MIN_VALUE;
        int hi = reqMax > 0 ? reqMax : Integer.MAX_VALUE;
        return possibleMax >= lo && possibleMin <= hi;
    }

    private static String formatRequestedRange(int min, int max) {
        if (min > 0 && max > 0) return min + "–" + max;
        if (min > 0) return ">= " + min;
        if (max > 0) return "<= " + max;
        return "不限";
    }
}
