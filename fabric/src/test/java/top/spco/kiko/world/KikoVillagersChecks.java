package top.spco.kiko.world;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 村民报价表达式匹配、职业交易池可行性与价格上下限预判及工具租约权限测试。
 */
public final class KikoVillagersChecks {
    private KikoVillagersChecks() {}

    public static void check(Path memory, KikoAiConfig ai) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        HolderLookup.Provider lookup = VanillaRegistries.createWorldLookup();
        HolderLookup.RegistryLookup<Enchantment> enchantLookup = lookup.lookupOrThrow(Registries.ENCHANTMENT);
        HolderLookup.RegistryLookup<Potion> potionLookup = lookup.lookupOrThrow(Registries.POTION);

        checkOfferFiltering(enchantLookup);
        checkTradePoolValidation(enchantLookup, potionLookup);
        checkToolRegistrationAndLease(memory, ai);
    }

    private static void checkOfferFiltering(HolderLookup.RegistryLookup<Enchantment> enchantLookup) {
        var mendingHolder = enchantLookup.getOrThrow(Enchantments.MENDING);
        var unbreakingHolder = enchantLookup.getOrThrow(Enchantments.UNBREAKING);
        var sharpnessHolder = enchantLookup.getOrThrow(Enchantments.SHARPNESS);
        var smiteHolder = enchantLookup.getOrThrow(Enchantments.SMITE);

        // 1. 盔甲匠收购 4 个铁锭兑换 1 颗绿宝石 vs 收购 15 个煤炭
        var buyIronSnap = new KikoVillagers.OfferSnapshot(
            0, 2, true,
            new ItemStack(Items.IRON_INGOT, 4),
            new ItemStack(Items.IRON_INGOT, 4),
            ItemStack.EMPTY,
            new ItemStack(Items.EMERALD, 1),
            0, 12, false, 10
        );
        var buyCoalSnap = new KikoVillagers.OfferSnapshot(
            1, 1, true,
            new ItemStack(Items.COAL, 15),
            new ItemStack(Items.COAL, 15),
            ItemStack.EMPTY,
            new ItemStack(Items.EMERALD, 1),
            0, 16, false, 2
        );

        // 2. 图书管理员附魔书：未解锁第 3 级低价经验修补（14 绿宝石）、高价经验修补（28 绿宝石）与耐久 III
        ItemStack mendingBook = new ItemStack(Items.ENCHANTED_BOOK);
        var storedMending = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        storedMending.set(mendingHolder, 1);
        mendingBook.set(DataComponents.STORED_ENCHANTMENTS, storedMending.toImmutable());

        ItemStack unbreakingBook = new ItemStack(Items.ENCHANTED_BOOK);
        var storedUnb = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        storedUnb.set(unbreakingHolder, 3);
        unbreakingBook.set(DataComponents.STORED_ENCHANTMENTS, storedUnb.toImmutable());

        var cheapMendingSnap = new KikoVillagers.OfferSnapshot(
            -1, 3, false, // 未解锁的未来第 3 级预览报价
            new ItemStack(Items.EMERALD, 14),
            new ItemStack(Items.EMERALD, 14),
            new ItemStack(Items.BOOK, 1),
            mendingBook,
            0, 12, false, 10
        );
        var expensiveMendingSnap = new KikoVillagers.OfferSnapshot(
            0, 1, true,
            new ItemStack(Items.EMERALD, 28),
            new ItemStack(Items.EMERALD, 28),
            new ItemStack(Items.BOOK, 1),
            mendingBook.copy(),
            0, 12, false, 1
        );
        var unbreakingSnap = new KikoVillagers.OfferSnapshot(
            1, 1, true,
            new ItemStack(Items.EMERALD, 17),
            new ItemStack(Items.EMERALD, 17),
            new ItemStack(Items.BOOK, 1),
            unbreakingBook,
            0, 12, false, 1
        );

        // 3. 武器匠出售不同附魔的钻石剑（含声望打折价）
        ItemStack sharpSword = new ItemStack(Items.DIAMOND_SWORD);
        sharpSword.enchant(sharpnessHolder, 3);
        ItemStack smiteSword = new ItemStack(Items.DIAMOND_SWORD);
        smiteSword.enchant(smiteHolder, 4);

        var swordSnap1 = new KikoVillagers.OfferSnapshot(
            4, 5, true,
            new ItemStack(Items.EMERALD, 19),
            new ItemStack(Items.EMERALD, 15),
            ItemStack.EMPTY,
            sharpSword,
            0, 3, false, 30
        );
        var swordSnap2 = new KikoVillagers.OfferSnapshot(
            -1, 5, false,
            new ItemStack(Items.EMERALD, 22),
            new ItemStack(Items.EMERALD, 22),
            ItemStack.EMPTY,
            smiteSword,
            0, 3, false, 30
        );

        // 场景 A：向村民出售铁锭（仅命中铁锭收购项）
        var sellIronExpr = KikoVillagers.parseExpression(json("""
            {"item":"iron_ingot","min_count":0,"max_count":0,"payment_item":"","min_price":0,"max_price":0,
             "use_base_price":false,"max_tier":0,"enchantments":[],"potion":"","suspicious_stew_effect":""}"""),
            "sell", true).expr();
        assert KikoVillagers.Logic.matchesOffer(buyIronSnap, sellIronExpr);
        assert !KikoVillagers.Logic.matchesOffer(buyCoalSnap, sellIronExpr);
        assert !KikoVillagers.Logic.matchesOffer(cheapMendingSnap, sellIronExpr);

        // 场景 B：购买经验修补附魔书，叠加最高价格与最高职业等级过滤
        var buyMendingAnyPrice = KikoVillagers.parseExpression(json("""
            {"item":"minecraft:enchanted_book","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":0,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"mending","min_level":1,"max_level":0}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", true).expr();
        assert KikoVillagers.Logic.matchesOffer(cheapMendingSnap, buyMendingAnyPrice);
        assert KikoVillagers.Logic.matchesOffer(expensiveMendingSnap, buyMendingAnyPrice);
        assert !KikoVillagers.Logic.matchesOffer(unbreakingSnap, buyMendingAnyPrice);

        var buyMendingUnder20 = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":20,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"minecraft:mending","min_level":1,"max_level":1}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        assert KikoVillagers.Logic.matchesOffer(cheapMendingSnap, buyMendingUnder20);
        assert !KikoVillagers.Logic.matchesOffer(expensiveMendingSnap, buyMendingUnder20);

        var buyMendingTier1Only = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":20,"use_base_price":false,"max_tier":1,
             "enchantments":[{"id":"minecraft:mending","min_level":1,"max_level":1}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        assert !KikoVillagers.Logic.matchesOffer(cheapMendingSnap, buyMendingTier1Only);

        // 场景 C：enchantments=[] 时通配任意附魔的钻石剑
        var buyAnyDiamondSword = KikoVillagers.parseExpression(json("""
            {"item":"diamond_sword","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":0,"use_base_price":false,"max_tier":0,
             "enchantments":[],"potion":"","suspicious_stew_effect":""}"""),
            "buy", true).expr();
        assert KikoVillagers.Logic.matchesOffer(swordSnap1, buyAnyDiamondSword);
        assert KikoVillagers.Logic.matchesOffer(swordSnap2, buyAnyDiamondSword);
        assert !KikoVillagers.Logic.matchesOffer(cheapMendingSnap, buyAnyDiamondSword);

        // 场景 D：跨村民 1..5 级报价的多条件全满足（all）与任一满足（any）匹配
        var unbreaking3Expr = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":0,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"unbreaking","min_level":3,"max_level":3}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        var librarianSnaps = List.of(unbreakingSnap, cheapMendingSnap);
        var bothMatched = KikoVillagers.Logic.findMatchingSnapshots(
            librarianSnaps, List.of(buyMendingUnder20, unbreaking3Expr), true);
        assert bothMatched != null && bothMatched.size() == 2;
        assert KikoVillagers.Logic.findMatchingSnapshots(
            List.of(unbreakingSnap), List.of(buyMendingUnder20, unbreaking3Expr), true) == null;
        assert KikoVillagers.Logic.findMatchingSnapshots(
            List.of(unbreakingSnap), List.of(buyMendingUnder20, unbreaking3Expr), false) != null;
    }

    private static void checkTradePoolValidation(HolderLookup.RegistryLookup<Enchantment> enchantLookup,
                                                 HolderLookup.RegistryLookup<Potion> potionLookup) {
        JsonObject librarianBookTrade = json("""
            {
              "additional_wants": { "id": "minecraft:book" },
              "double_trade_price_enchantments": ["minecraft:mending", "minecraft:frost_walker"],
              "given_item_modifier": [
                {
                  "type": "minecraft:enchant_randomly",
                  "include_additional_cost_component": true,
                  "only_compatible": false,
                  "options": ["minecraft:mending", "minecraft:unbreaking", "minecraft:sharpness", "minecraft:efficiency"]
                }
              ],
              "gives": { "id": "minecraft:enchanted_book" },
              "max_uses": 12,
              "reputation_discount": 0.2,
              "wants": { "count": 0, "id": "minecraft:emerald" },
              "xp": 1
            }""");

        // 1. 未治愈图书管理员的经验修补 I 合法价格区间为 10..38 颗绿宝石
        var validMending = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":16,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"mending","min_level":1,"max_level":1}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        var checkOk = KikoVillagers.evaluateTradeJson(librarianBookTrade, validMending, enchantLookup, potionLookup, 0, null);
        assert checkOk.itemMatched() && checkOk.attributesAndPriceMatched()
            && checkOk.minPrice() == 10 && checkOk.maxPrice() == 38;

        // 2. 对未治愈村民要求 <= 8 颗绿宝石刷出经验修补在数学上不可能，直接拦截并给出区间说明
        var impossibleCheapMending = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":8,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"mending","min_level":1,"max_level":1}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        var checkTooCheap = KikoVillagers.evaluateTradeJson(librarianBookTrade, impossibleCheapMending, enchantLookup, potionLookup, 0, null);
        assert checkTooCheap.itemMatched() && !checkTooCheap.attributesAndPriceMatched()
            && checkTooCheap.failureReason().contains("10–38");

        // 3. 已治愈村民（声望 125）在折后价模式下最低可降至 1 绿宝石，但强制基础价模式下仍不低于 10
        var curedCheck = KikoVillagers.evaluateTradeJson(librarianBookTrade, impossibleCheapMending, enchantLookup, potionLookup, 125, null);
        assert curedCheck.attributesAndPriceMatched() && curedCheck.minPrice() == 1;

        var basePriceMending = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":8,"use_base_price":true,"max_tier":0,
             "enchantments":[{"id":"mending","min_level":1,"max_level":1}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        assert !KikoVillagers.evaluateTradeJson(librarianBookTrade, basePriceMending, enchantLookup, potionLookup, 125, null)
            .attributesAndPriceMatched();

        // 4. 非交易池附魔（灵魂疾行 soul_speed）在刷职业前即被精准拒绝
        var soulSpeedExpr = KikoVillagers.parseExpression(json("""
            {"item":"enchanted_book","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":0,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"soul_speed","min_level":1,"max_level":0}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        var checkSoulSpeed = KikoVillagers.evaluateTradeJson(librarianBookTrade, soulSpeedExpr, enchantLookup, potionLookup, 0, null);
        assert checkSoulSpeed.itemMatched() && !checkSoulSpeed.attributesAndPriceMatched()
            && checkSoulSpeed.failureReason().contains("soul_speed");

        // 5. 武器匠附魔钻石剑（等级 5..19）：允许锋利，拒绝经验修补或保护等不兼容魔咒
        JsonObject weaponsmithSwordTrade = json("""
            {
              "given_item_modifier": [
                {
                  "type": "minecraft:enchant_with_levels",
                  "include_additional_cost_component": true,
                  "levels": { "type": "minecraft:uniform", "min": 5, "max": 19 },
                  "options": ["minecraft:sharpness", "minecraft:smite", "minecraft:unbreaking", "minecraft:knockback", "minecraft:fire_aspect", "minecraft:looting", "minecraft:protection"]
                }
              ],
              "gives": { "id": "minecraft:diamond_sword" },
              "max_uses": 3,
              "reputation_discount": 0.2,
              "wants": { "count": 8, "id": "minecraft:emerald" },
              "xp": 15
            }""");

        var sharpSwordExpr = KikoVillagers.parseExpression(json("""
            {"item":"diamond_sword","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":20,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"sharpness","min_level":1,"max_level":0}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        var sharpCheck = KikoVillagers.evaluateTradeJson(weaponsmithSwordTrade, sharpSwordExpr, enchantLookup, potionLookup, 0, null);
        assert sharpCheck.attributesAndPriceMatched() && sharpCheck.minPrice() == 13 && sharpCheck.maxPrice() == 27;

        var mendingSwordExpr = KikoVillagers.parseExpression(json("""
            {"item":"diamond_sword","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":0,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"mending","min_level":1,"max_level":1}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        assert !KikoVillagers.evaluateTradeJson(weaponsmithSwordTrade, mendingSwordExpr, enchantLookup, potionLookup, 0, null)
            .attributesAndPriceMatched();

        var protSwordExpr = KikoVillagers.parseExpression(json("""
            {"item":"diamond_sword","min_count":0,"max_count":0,"payment_item":"",
             "min_price":0,"max_price":0,"use_base_price":false,"max_tier":0,
             "enchantments":[{"id":"protection","min_level":1,"max_level":0}],"potion":"","suspicious_stew_effect":""}"""),
            "buy", false).expr();
        assert !KikoVillagers.evaluateTradeJson(weaponsmithSwordTrade, protSwordExpr, enchantLookup, potionLookup, 0, null)
            .attributesAndPriceMatched();

        // 6. 盔甲匠固定 4 个铁锭换 1 颗绿宝石的基础价校验
        JsonObject armorerIronTrade = json("""
            {
              "gives": { "id": "minecraft:emerald" },
              "max_uses": 12,
              "reputation_discount": 0.05,
              "wants": { "count": 4, "id": "minecraft:iron_ingot" },
              "xp": 10
            }""");
        var sellIronOk = KikoVillagers.parseExpression(json("""
            {"item":"iron_ingot","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":4,"use_base_price":true,"max_tier":0,
             "enchantments":[],"potion":"","suspicious_stew_effect":""}"""),
            "sell", false).expr();
        assert KikoVillagers.evaluateTradeJson(armorerIronTrade, sellIronOk, enchantLookup, potionLookup, 0, null)
            .attributesAndPriceMatched();

        var sellIronImpossiblePrice = KikoVillagers.parseExpression(json("""
            {"item":"iron_ingot","min_count":0,"max_count":0,"payment_item":"emerald",
             "min_price":0,"max_price":2,"use_base_price":true,"max_tier":0,
             "enchantments":[],"potion":"","suspicious_stew_effect":""}"""),
            "sell", false).expr();
        assert !KikoVillagers.evaluateTradeJson(armorerIronTrade, sellIronImpossiblePrice, enchantLookup, potionLookup, 0, null)
            .attributesAndPriceMatched();
    }

    private static void checkToolRegistrationAndLease(Path memory, KikoAiConfig ai) throws Exception {
        assert !KikoEntityLease.requiresBodyLease("search_villagers");
        assert KikoEntityLease.requiresBodyLease("trade_with_villager");
        assert KikoEntityLease.requiresBodyLease("cycle_villager_trades");

        // 主代理、外部平台调用方与分身均开放村民搜索、交易与刷职业；只读子代理仅保留 search_villagers
        try (var extTools = KikoTools.forExternalCaller(memory, ai, (name, args) -> Map.of("tool", name), null)) {
            var unlock = OpenAi.JSON.toJsonTree(extTools.call("enable_toolset",
                "{\"toolsets\":[\"world_scan\",\"logistics_action\"]}")).getAsJsonObject();
            assert !unlock.has("error");
            Set<String> names = extTools.activeDefinitions(null).stream()
                .map(d -> d.get("name").getAsString())
                .collect(Collectors.toSet());
            assert names.contains("search_villagers");
            assert names.contains("trade_with_villager");
            assert names.contains("cycle_villager_trades");
        }

        try (var researchTools = new KikoTools(memory, ai, (name, args) -> Map.of(), false, null)) {
            researchTools.call("enable_toolset", "{\"toolsets\":[\"world_scan\"]}");
            Set<String> names = researchTools.definitions(null).stream()
                .map(d -> d.get("name").getAsString())
                .collect(Collectors.toSet());
            assert names.contains("search_villagers");
            assert !names.contains("trade_with_villager");
            assert !names.contains("cycle_villager_trades");
        }
    }

    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }
}
