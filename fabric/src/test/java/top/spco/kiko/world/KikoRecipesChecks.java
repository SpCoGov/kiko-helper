package top.spco.kiko.world;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonObject;
import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.component.SeededContainerLoot;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapedRecipePattern;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.TransmuteRecipe;
import net.minecraft.world.item.crafting.TransmuteResult;
import net.minecraft.world.level.WorldDataConfiguration;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 原版配方索引查询、多层物料清单（BOM）展开、工作台与切石机安全合成测试。
 */
public final class KikoRecipesChecks {
    private static final DataComponentMap STACK_64 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 64).build();
    private static final DataComponentMap STACK_16 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 16).build();
    private static final DataComponentMap STACK_1 = DataComponentMap.builder()
        .set(DataComponents.MAX_STACK_SIZE, 1).build();

    private KikoRecipesChecks() {}

    public static void check(Path memory, KikoAiConfig ai) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        checkShapedPatternAndQuery();
        checkBomCalculation();
        checkCraftingOps();
        checkToolSchemas(memory, ai);
        checkRealVanillaRecipeManager();
    }

    private static void checkRealVanillaRecipeManager() {
        var packRepo = ServerPacksSource.createVanillaTrustedRepository();
        var initConfig = new WorldLoader.InitConfig(
            new WorldLoader.PackConfig(packRepo, WorldDataConfiguration.DEFAULT, false, true),
            Commands.CommandSelection.DEDICATED,
            PermissionSet.ALL_PERMISSIONS
        );
        var manager = WorldLoader.load(
            initConfig,
            ctx -> new WorldLoader.DataLoadOutput<>(null, ctx.datapackDimensions()),
            (rm, resources, registries, cookie) -> {
                resources.updateComponentsAndStaticRegistryTags();
                rm.close();
                return resources.getRecipeManager();
            },
            Runnable::run,
            Runnable::run
        ).join();

        var holders = manager.getRecipes();
        assert !holders.isEmpty();
        var allViews = KikoRecipes.extractAllViews(holders);
        var byIng = result(KikoRecipes.Logic.query("by_ingredient", "minecraft:redstone_block", "all", 0, 30, 18_000, allViews));
        assert byIng.get("total_matched").getAsInt() >= 1;
        var byRes = result(KikoRecipes.Logic.query("by_result", "minecraft:redstone_block", "all", 0, 30, 18_000, allViews));
        assert byRes.get("total_matched").getAsInt() >= 1;

        var query = new JsonObject();
        query.addProperty("mode", "by_ingredient");
        query.addProperty("item", "minecraft:redstone_block");
        query.addProperty("recipe_type", "all");
        query.addProperty("offset", 0);
        query.addProperty("limit", 30);
        var obsolete = (CompletableFuture<?>) KikoRecipes.lookupRecipes(manager, query);
        KikoRecipes.clearIndex();
        assert obsolete.isCompletedExceptionally();
        var first = (CompletableFuture<?>) KikoRecipes.lookupRecipes(manager, query);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!first.isDone() && System.nanoTime() < deadline) WorldReadQueue.tick();
        assert first.isDone() && byIng.equals(OpenAi.JSON.toJsonTree(first.join()));
        query.addProperty("mode", "by_result");
        var second = (CompletableFuture<?>) KikoRecipes.lookupRecipes(manager, query);
        assert byRes.equals(OpenAi.JSON.toJsonTree(second.orTimeout(5, TimeUnit.SECONDS).join()));
        KikoRecipes.clearIndex();

        // 真实原版 MC 26.3 切石机配方查询与批量切割执行验证
        var stonecutQuery = result(KikoRecipes.Logic.query("by_result", "minecraft:stone_brick_stairs", "stonecutting", 0, 10, 18_000, allViews));
        assert stonecutQuery.get("total_matched").getAsInt() >= 1;
        StonecutterRecipe realStairsCut = holders.stream()
            .filter(h -> h.id().identifier().toString().equals("minecraft:stone_brick_stairs_from_stone_bricks_stonecutting"))
            .map(h -> (StonecutterRecipe) h.value())
            .findFirst().orElse(null);
        assert realStairsCut != null;
        var scBag = new SimpleContainer(36);
        scBag.setItem(0, new ItemStack(Items.STONE_BRICKS, 10));
        assert KikoCrafting.Ops.canStonecutOnce(realStairsCut, scBag, 36, -1, null);
        var scOut = KikoCrafting.Ops.craftStonecut(realStairsCut, scBag, 36, -1, null, 7);
        assert scOut.error() == null && scOut.timesCrafted() == 7 && scOut.totalProduced() == 7
            && "minecraft:stone_brick_stairs".equals(scOut.resultItem())
            && scOut.consumed().equals(Map.of("minecraft:stone_bricks", 7));
        assert countItem(scBag, Items.STONE_BRICKS) == 3 && countItem(scBag, Items.STONE_BRICK_STAIRS) == 7;
    }

    private static void checkShapedPatternAndQuery() {
        // 1. 漏斗 3×3 有序网格构建与原料键自动去重
        var hopperGrid = KikoRecipes.Logic.buildShapedPattern(3, 3, Arrays.asList(
            "minecraft:iron_ingot", null, "minecraft:iron_ingot",
            "minecraft:iron_ingot", "minecraft:chest", "minecraft:iron_ingot",
            null, "minecraft:iron_ingot", null
        ));
        assert hopperGrid.pattern().equals(List.of("A A", "ABA", " A "));
        assert hopperGrid.key().equals(Map.of("A", "minecraft:iron_ingot", "B", "minecraft:chest"));
        assert hopperGrid.materials().equals(Map.of("minecraft:iron_ingot", 5, "minecraft:chest", 1));

        // 2. 按产物、原料（含标签匹配）、配方 ID 查询与分页截断
        var views = sampleRecipeViews();
        var byRes = result(KikoRecipes.Logic.query("by_result", "minecraft:hopper", "all", 0, 10, 18_000, views));
        assert byRes.get("total_matched").getAsInt() == 1 && byRes.get("returned").getAsInt() == 1;
        assert byRes.getAsJsonArray("recipes").get(0).getAsJsonObject().get("id").getAsString().equals("minecraft:hopper");

        var byIng = result(KikoRecipes.Logic.query("by_ingredient", "minecraft:oak_planks", "crafting", 0, 10, 18_000, views));
        assert byIng.get("total_matched").getAsInt() == 2; // 箱子 + 木棍

        var byId = result(KikoRecipes.Logic.query("by_id", "minecraft:glass", "all", 0, 10, 18_000, views));
        assert byId.get("total_matched").getAsInt() == 1
            && byId.getAsJsonArray("recipes").get(0).getAsJsonObject().get("type").getAsString().equals("smelting");

        var paged = result(KikoRecipes.Logic.query("by_ingredient", "minecraft:iron_ingot", "all", 0, 1, 18_000, views));
        assert paged.get("total_matched").getAsInt() >= 2 && paged.get("returned").getAsInt() == 1
            && paged.get("truncated").getAsBoolean();
    }

    private static void checkBomCalculation() {
        var views = sampleRecipeViews();

        // 1. 多层递归展开：4 个漏斗 -> 20 铁锭 + 32 原木板标签，自动屏蔽铁块/铁粒可逆压缩死循环
        var hoppers = result(KikoRecipes.Logic.calculateMaterials(
            List.of(new KikoRecipes.Logic.BomTarget("minecraft:hopper", 4)),
            5, Set.of(), false, views));
        var raw = hoppers.getAsJsonObject("raw_materials");
        assert raw.get("minecraft:iron_ingot").getAsInt() == 20;
        assert raw.get("#minecraft:planks").getAsInt() == 32;
        assert !raw.has("minecraft:iron_block") && !raw.has("minecraft:iron_nugget");
        assert hoppers.getAsJsonArray("steps").size() == 2;

        // 2. stop_at 指定中间半成品（箱子）停止继续向下拆解
        var stopped = result(KikoRecipes.Logic.calculateMaterials(
            List.of(new KikoRecipes.Logic.BomTarget("minecraft:hopper", 2)),
            5, Set.of("minecraft:chest"), false, views));
        assert stopped.getAsJsonObject("raw_materials").get("minecraft:iron_ingot").getAsInt() == 10;
        assert stopped.getAsJsonObject("raw_materials").get("minecraft:chest").getAsInt() == 2;
        assert !stopped.getAsJsonObject("raw_materials").has("#minecraft:planks");

        // 3. 合成批次向上取整与跨目标余料复用（3 + 3 根木棍共合成 2 批 = 8 根，结余 2 根）
        var reused = result(KikoRecipes.Logic.calculateMaterials(
            List.of(
                new KikoRecipes.Logic.BomTarget("minecraft:stick", 3),
                new KikoRecipes.Logic.BomTarget("minecraft:stick", 3)
            ),
            4, Set.of(), false, views));
        assert reused.getAsJsonObject("raw_materials").get("#minecraft:planks").getAsInt() == 4;
        assert reused.getAsJsonObject("leftovers").get("minecraft:stick").getAsInt() == 2;

        // 4. include_smelting 控制是否将玻璃继续拆解为沙子熔炼原料
        var noSmelt = result(KikoRecipes.Logic.calculateMaterials(
            List.of(new KikoRecipes.Logic.BomTarget("minecraft:glass", 10)),
            4, Set.of(), false, views));
        assert noSmelt.getAsJsonObject("raw_materials").get("minecraft:glass").getAsInt() == 10;

        var withSmelt = result(KikoRecipes.Logic.calculateMaterials(
            List.of(new KikoRecipes.Logic.BomTarget("minecraft:glass", 10)),
            4, Set.of(), true, views));
        assert withSmelt.getAsJsonObject("raw_materials").get("minecraft:sand").getAsInt() == 10;
    }

    private static void checkCraftingOps() {
        var planksH = Holder.direct(Items.OAK_PLANKS, STACK_64);
        var stickH = Holder.direct(Items.STICK, STACK_64);
        var ironH = Holder.direct(Items.IRON_INGOT, STACK_64);
        var chestH = Holder.direct(Items.CHEST, STACK_64);
        var hopperH = Holder.direct(Items.HOPPER, STACK_64);
        var milkH = Holder.direct(Items.MILK_BUCKET, STACK_1);
        var bucketH = Holder.direct(Items.BUCKET, STACK_16);
        var cakeH = Holder.direct(Items.CAKE, STACK_1);
        var sugarH = Holder.direct(Items.SUGAR, STACK_64);

        var common = new Recipe.CommonInfo(true);
        var book = new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, "");

        var stickRecipe = new ShapedRecipe(common, book,
            ShapedRecipePattern.of(Map.of('P', Ingredient.of(HolderSet.direct(planksH))), "P", "P"),
            new ItemStackTemplate(stickH, 4, DataComponentPatch.EMPTY));
        assert !KikoCrafting.Ops.requiresCraftingTable(stickRecipe);

        var hopperRecipe = new ShapedRecipe(common, book,
            ShapedRecipePattern.of(Map.of(
                'I', Ingredient.of(HolderSet.direct(ironH)),
                'C', Ingredient.of(HolderSet.direct(chestH))
            ), "I I", "ICI", " I "),
            new ItemStackTemplate(hopperH, 1, DataComponentPatch.EMPTY));
        assert KikoCrafting.Ops.requiresCraftingTable(hopperRecipe);

        // 1. 优先消耗未重命名物品与副手原料，绝不触碰护甲栏 36..39
        var inv = new SimpleContainer(41);
        inv.setItem(0, new ItemStack(planksH, 3));
        var namedPlanks = new ItemStack(planksH, 2);
        namedPlanks.set(DataComponents.CUSTOM_NAME, Component.literal("纪念木板"));
        inv.setItem(1, namedPlanks);
        inv.setItem(36, new ItemStack(planksH, 64));
        inv.setItem(40, new ItemStack(planksH, 1));

        var stickRes = KikoCrafting.Ops.craft(stickRecipe, inv, 36, 40, null, 2);
        assert stickRes.error() == null && stickRes.timesCrafted() == 2 && stickRes.totalProduced() == 8;
        assert stickRes.resultItem().equals("minecraft:stick");
        assert stickRes.consumed().equals(Map.of("minecraft:oak_planks", 4));
        assert inv.getItem(0).isEmpty() && inv.getItem(2).getItem() == Items.STICK && inv.getItem(2).getCount() == 8;
        assert inv.getItem(1).getCount() == 2;
        assert inv.getItem(40).isEmpty();
        assert inv.getItem(36).getCount() == 64;

        // 2. 装有物品的容器（如带 CONTAINER 数据的箱子）禁止被当作普通原料合掉
        var chestProtectInv = new SimpleContainer(36);
        chestProtectInv.setItem(0, new ItemStack(ironH, 10));
        var filledChest = new ItemStack(chestH, 1);
        filledChest.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(ironH, 5))));
        chestProtectInv.setItem(1, filledChest);
        var protectedRes = KikoCrafting.Ops.craft(hopperRecipe, chestProtectInv, 36, -1, null, 1);
        assert protectedRes.error() != null && protectedRes.timesCrafted() == 0;
        assert chestProtectInv.getItem(1).getCount() == 1 && chestProtectInv.getItem(0).getCount() == 10;

        // 3. 牛奶桶返还空桶及背包空间不足时的单次原子回滚
        var remainderRecipe = new ShapelessRecipe(common, book,
            new ItemStackTemplate(cakeH, 1, DataComponentPatch.EMPTY),
            List.of(Ingredient.of(HolderSet.direct(milkH)), Ingredient.of(HolderSet.direct(sugarH)))) {
            @Override
            public NonNullList<ItemStack> getRemainingItems(CraftingInput input) {
                var list = NonNullList.withSize(input.size(), ItemStack.EMPTY);
                for (int i = 0; i < input.size(); i++) {
                    if (input.getItem(i).getItem() == Items.MILK_BUCKET) {
                        list.set(i, new ItemStack(bucketH, 1));
                    }
                }
                return list;
            }
        };
        var remBag = new SimpleContainer(3);
        remBag.setItem(0, new ItemStack(milkH, 1));
        remBag.setItem(1, new ItemStack(sugarH, 2));
        var remRes = KikoCrafting.Ops.craft(remainderRecipe, remBag, 3, -1, null, 2);
        assert remRes.error() == null && remRes.timesCrafted() == 1 && remRes.totalProduced() == 1
            && remRes.stoppedReason().equals("insufficient_materials");
        assert remRes.remainders().equals(Map.of("minecraft:bucket", 1));
        assert countItem(remBag, Items.CAKE) == 1 && countItem(remBag, Items.BUCKET) == 1 && countItem(remBag, Items.SUGAR) == 1;

        var fullBag = new SimpleContainer(2);
        fullBag.setItem(0, new ItemStack(milkH, 1));
        fullBag.setItem(1, new ItemStack(sugarH, 2));
        var fullRes = KikoCrafting.Ops.craft(remainderRecipe, fullBag, 2, -1, null, 1);
        assert fullRes.error() != null && fullRes.timesCrafted() == 0;
        assert fullBag.getItem(0).getItem() == Items.MILK_BUCKET && fullBag.getItem(0).getCount() == 1;
        assert fullBag.getItem(1).getItem() == Items.SUGAR && fullBag.getItem(1).getCount() == 2;

        // 4. MC 26.3 TransmuteRecipe 潜影盒染色：跳过已同色潜影盒与战利品表潜影盒，并支持满盒带物品无损染色
        Item redShulkerItem = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("red_shulker_box"));
        Item redDyeItem = BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace("red_dye"));
        Holder<Item> plainShulkerH = Holder.direct(Items.SHULKER_BOX, STACK_1);
        Holder<Item> redShulkerH = Holder.direct(redShulkerItem, STACK_1);
        Holder<Item> redDyeH = Holder.direct(redDyeItem, STACK_64);
        var dyeShulkerRecipe = new TransmuteRecipe(common, book,
            Ingredient.of(HolderSet.direct(plainShulkerH, redShulkerH)),
            Ingredient.of(HolderSet.direct(redDyeH)),
            TransmuteRecipe.DEFAULT_MATERIAL_COUNT,
            new TransmuteResult(redShulkerH),
            false);
        assert !KikoCrafting.Ops.requiresCraftingTable(dyeShulkerRecipe);

        var dyeBag = new SimpleContainer(4);
        dyeBag.setItem(0, new ItemStack(plainShulkerH, 1));
        dyeBag.setItem(1, new ItemStack(redDyeH, 2));
        dyeBag.setItem(2, new ItemStack(plainShulkerH, 1));
        var lootShulker = new ItemStack(plainShulkerH, 1);
        lootShulker.set(DataComponents.CONTAINER_LOOT, new SeededContainerLoot(
            ResourceKey.create(Registries.LOOT_TABLE, Identifier.withDefaultNamespace("chests/simple_dungeon")), 42L));
        dyeBag.setItem(3, lootShulker);

        var dyeRes = KikoCrafting.Ops.craft(dyeShulkerRecipe, dyeBag, 4, -1, null, 3);
        assert dyeRes.error() == null && dyeRes.timesCrafted() == 2 && dyeRes.totalProduced() == 2
            && "insufficient_materials".equals(dyeRes.stoppedReason());
        assert countItem(dyeBag, redShulkerItem) == 2;
        assert dyeBag.getItem(3).has(DataComponents.CONTAINER_LOOT);

        Holder<Item> rocketH = Holder.direct(Items.FIREWORK_ROCKET, STACK_64);
        var rocketStacks = new ArrayList<ItemStack>(27);
        for (int s = 0; s < 27; s++) rocketStacks.add(new ItemStack(rocketH, 64));
        var filledShulker = new ItemStack(plainShulkerH, 1);
        filledShulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(rocketStacks));
        filledShulker.set(DataComponents.CUSTOM_NAME, Component.literal("满盒烟花"));
        var filledDyeBag = new SimpleContainer(4);
        filledDyeBag.setItem(0, filledShulker);
        filledDyeBag.setItem(1, new ItemStack(redDyeH, 1));
        var filledDyeRes = KikoCrafting.Ops.craft(dyeShulkerRecipe, filledDyeBag, 4, -1, null, 1);
        assert filledDyeRes.error() == null && filledDyeRes.timesCrafted() == 1 && filledDyeRes.totalProduced() == 1;
        ItemStack dyedOut = filledDyeBag.getItem(0);
        assert dyedOut.getItem() == redShulkerItem && dyedOut.getCount() == 1;
        assert "满盒烟花".equals(dyedOut.get(DataComponents.CUSTOM_NAME).getString());
        int totalRocketsAfterDye = 0;
        for (var inside : dyedOut.get(DataComponents.CONTAINER).nonEmptyItems()) {
            assert inside.item().value() == Items.FIREWORK_ROCKET;
            totalRocketsAfterDye += inside.count();
        }
        assert totalRocketsAfterDye == 1728 : totalRocketsAfterDye;

        // 5. 自循环 / 零净增量配方防护：阻止数据包自循环配方卡死主线程
        Holder<Item> birchPlanksH = Holder.direct(Items.BIRCH_PLANKS, STACK_64);
        var cyclicPlanksRecipe = new ShapelessRecipe(common, book,
            new ItemStackTemplate(planksH, 1, DataComponentPatch.EMPTY),
            List.of(Ingredient.of(HolderSet.direct(birchPlanksH, planksH))));
        var pureCycleBag = new SimpleContainer(4);
        pureCycleBag.setItem(0, new ItemStack(planksH, 10));
        var pureCycleRes = KikoCrafting.Ops.craft(cyclicPlanksRecipe, pureCycleBag, 4, -1, null, 2000);
        assert pureCycleRes.error() != null && pureCycleRes.timesCrafted() == 0;
        assert pureCycleBag.getItem(0).getCount() == 10;

        var mixedCycleBag = new SimpleContainer(4);
        mixedCycleBag.setItem(0, new ItemStack(birchPlanksH, 3));
        mixedCycleBag.setItem(1, new ItemStack(planksH, 5));
        var mixedCycleRes = KikoCrafting.Ops.craft(cyclicPlanksRecipe, mixedCycleBag, 4, -1, null, 2000);
        assert mixedCycleRes.error() == null && mixedCycleRes.timesCrafted() == 3 && mixedCycleRes.totalProduced() == 3
            && "no_net_change".equals(mixedCycleRes.stoppedReason());
        assert countItem(mixedCycleBag, Items.BIRCH_PLANKS) == 0 && countItem(mixedCycleBag, Items.OAK_PLANKS) == 8;

        // 6. 切石机批量加工：副手消耗、护甲保护、满包回滚与零净增量阻断
        Holder<Item> stoneH = Holder.direct(Items.STONE, STACK_64);
        Holder<Item> stoneSlabH = Holder.direct(Items.STONE_SLAB, STACK_64);
        var stoneSlabCut = new StonecutterRecipe(common, Ingredient.of(HolderSet.direct(stoneH)),
            new ItemStackTemplate(stoneSlabH, 2, DataComponentPatch.EMPTY));
        var cutInv = new SimpleContainer(41);
        cutInv.setItem(0, new ItemStack(stoneH, 2));
        var namedStone = new ItemStack(stoneH, 3);
        namedStone.set(DataComponents.CUSTOM_NAME, Component.literal("纪念石头"));
        cutInv.setItem(1, namedStone);
        cutInv.setItem(36, new ItemStack(stoneH, 64));
        cutInv.setItem(40, new ItemStack(stoneH, 1));
        var cutRes = KikoCrafting.Ops.craftStonecut(stoneSlabCut, cutInv, 36, 40, null, 3);
        assert cutRes.error() == null && cutRes.timesCrafted() == 3 && cutRes.totalProduced() == 6
            && "minecraft:stone_slab".equals(cutRes.resultItem())
            && cutRes.consumed().equals(Map.of("minecraft:stone", 3));
        assert cutInv.getItem(0).isEmpty() && cutInv.getItem(40).isEmpty()
            && cutInv.getItem(1).getCount() == 3 && cutInv.getItem(36).getCount() == 64
            && countItem(cutInv, Items.STONE_SLAB) == 6;

        var tinyCutBag = new SimpleContainer(1);
        tinyCutBag.setItem(0, new ItemStack(stoneH, 2));
        var fullCutRes = KikoCrafting.Ops.craftStonecut(stoneSlabCut, tinyCutBag, 1, -1, null, 1);
        assert fullCutRes.error() != null && fullCutRes.timesCrafted() == 0 && tinyCutBag.getItem(0).getCount() == 2;

        var cyclicCut = new StonecutterRecipe(common, Ingredient.of(HolderSet.direct(stoneH)),
            new ItemStackTemplate(stoneH, 1, DataComponentPatch.EMPTY));
        var cycCutBag = new SimpleContainer(2);
        cycCutBag.setItem(0, new ItemStack(stoneH, 5));
        assert KikoCrafting.Ops.craftStonecut(cyclicCut, cycCutBag, 2, -1, null, 100).error() != null
            && cycCutBag.getItem(0).getCount() == 5;

        // 7. 超大规模 BOM 运算饱和至 Integer.MAX_VALUE 而不发生有符号整数溢出
        var hugeBom = result(KikoRecipes.Logic.calculateMaterials(
            List.of(new KikoRecipes.Logic.BomTarget("minecraft:hopper", 1_000_000_000)),
            5, Set.of(), false, sampleRecipeViews()));
        assert hugeBom.getAsJsonObject("raw_materials").get("minecraft:iron_ingot").getAsInt() == Integer.MAX_VALUE;
    }

    private static void checkToolSchemas(Path memory, KikoAiConfig ai) throws Exception {
        var recorded = new ArrayList<Map.Entry<String, JsonObject>>();

        // 1. 主代理同时注册配方查询、BOM 核算、合成加工与切石机工位工具
        try (var tools = new KikoTools(memory, ai, (name, input) -> {
            recorded.add(Map.entry(name, input.deepCopy()));
            return Map.of("ok", true, "tool", name);
        }, true)) {
            var defs = tools.definitions(null);
            for (String toolName : List.of("lookup_recipes", "calculate_crafting_materials", "craft_items",
                "find_stonecutters", "warehouse_set_stonecutters")) {
                var def = defs.stream().filter(d -> d.get("name").getAsString().equals(toolName)).findFirst().orElse(null);
                assert def != null : "missing tool " + toolName;
                assert def.get("strict").getAsBoolean();
                if ("craft_items".equals(toolName)) {
                    assert def.get("description").getAsString().contains("切石机");
                }
            }

            String validLookup = """
                {"mode": "by_result", "item": "minecraft:hopper", "recipe_type": "all", "offset": 0, "limit": 10}
                """;
            assert result(tools.call("lookup_recipes", validLookup)).get("ok").getAsBoolean();

            String validBom = """
                {"targets": [{"item": "minecraft:hopper", "count": 16}], "max_depth": 5, "stop_at": [], "include_smelting": false}
                """;
            assert result(tools.call("calculate_crafting_materials", validBom)).get("ok").getAsBoolean();

            String validCraft = """
                {"item": "minecraft:stick", "recipe_id": "", "times": 4}
                """;
            assert result(tools.call("craft_items", validCraft)).get("ok").getAsBoolean();
            assert result(tools.call("craft_items", validCraft.replace("\"times\": 4", "\"times\": " + KikoCrafting.MAX_CRAFT_TIMES))).get("ok").getAsBoolean();
            String validStonecutFind = """
                {"mode": "nearest", "warehouse": "", "center": "kiko", "player": "", "dimension": "", "x": 0, "y": 0, "z": 0}
                """;
            assert result(tools.call("find_stonecutters", validStonecutFind)).get("ok").getAsBoolean();
            assert recorded.size() == 5;
            assert "inspect_stonecutters".equals(recorded.getLast().getKey());

            int beforeInvalid = recorded.size();
            assert result(tools.call("lookup_recipes", validLookup.replace("\"by_result\"", "\"fuzzy\""))).has("error");
            assert result(tools.call("lookup_recipes", validLookup.replace("\"limit\": 10", "\"limit\": 0"))).has("error");
            assert result(tools.call("calculate_crafting_materials", validBom.replace("\"max_depth\": 5", "\"max_depth\": 9"))).has("error");
            assert result(tools.call("calculate_crafting_materials", validBom.replace("\"count\": 16", "\"count\": 0"))).has("error");
            assert result(tools.call("craft_items", validCraft.replace("\"times\": 4", "\"times\": 0"))).has("error");
            assert result(tools.call("craft_items", validCraft.replace("\"times\": 4", "\"times\": " + (KikoCrafting.MAX_CRAFT_TIMES + 1)))).has("error");
            assert result(tools.call("find_stonecutters", validStonecutFind.replace("\"nearest\"", "\"scan\""))).has("error");
            assert result(tools.call("find_stonecutters", validStonecutFind.replace("\"kiko\"", "\"world\""))).has("error");
            assert recorded.size() == beforeInvalid;
        }

        // 2. 只读子代理仅保留配方查询、BOM 核算与切石机查找，不暴露 craft_items 与 warehouse_set_stonecutters
        try (var subTools = new KikoTools(memory, ai, (name, input) -> Map.of("ok", true), false)) {
            var names = subTools.definitions(null).stream().map(d -> d.get("name").getAsString()).toList();
            assert names.contains("lookup_recipes") && names.contains("calculate_crafting_materials") && names.contains("find_stonecutters");
            assert !names.contains("craft_items") && !names.contains("warehouse_set_stonecutters");
            assert result(subTools.call("craft_items", "{\"item\":\"minecraft:stick\",\"recipe_id\":\"\",\"times\":1}")).has("error");
        }
    }

    private static List<KikoRecipes.Logic.RecipeView> sampleRecipeViews() {
        return List.of(
            new KikoRecipes.Logic.RecipeView("minecraft:hopper", "crafting", "crafting_shaped", "minecraft:crafting_table",
                "minecraft:hopper", 1, null, 3, 3, List.of("A A", "ABA", " A "),
                Map.of("A", "minecraft:iron_ingot", "B", "minecraft:chest"),
                Map.of("minecraft:iron_ingot", 5, "minecraft:chest", 1),
                Set.of("minecraft:iron_ingot", "minecraft:chest"), Map.of()),
            new KikoRecipes.Logic.RecipeView("minecraft:chest", "crafting", "crafting_shaped", "minecraft:crafting_table",
                "minecraft:chest", 1, null, 3, 3, List.of("AAA", "A A", "AAA"),
                Map.of("A", "#minecraft:planks"),
                Map.of("#minecraft:planks", 8),
                Set.of("minecraft:oak_planks", "minecraft:spruce_planks"), Map.of()),
            new KikoRecipes.Logic.RecipeView("minecraft:stick", "crafting", "crafting_shaped", "minecraft:crafting_table",
                "minecraft:stick", 4, null, 1, 2, List.of("A", "A"),
                Map.of("A", "#minecraft:planks"),
                Map.of("#minecraft:planks", 2),
                Set.of("minecraft:oak_planks", "minecraft:spruce_planks"), Map.of()),
            // 可逆压缩互转配方：铁锭 <-> 铁块 与 铁锭 <-> 铁粒
            new KikoRecipes.Logic.RecipeView("minecraft:iron_block", "crafting", "crafting_shaped", "minecraft:crafting_table",
                "minecraft:iron_block", 1, null, 3, 3, List.of("AAA", "AAA", "AAA"),
                Map.of("A", "minecraft:iron_ingot"),
                Map.of("minecraft:iron_ingot", 9),
                Set.of("minecraft:iron_ingot"), Map.of()),
            new KikoRecipes.Logic.RecipeView("minecraft:iron_ingot_from_iron_block", "crafting", "crafting_shapeless", "minecraft:crafting_table",
                "minecraft:iron_ingot", 9, null, 0, 0, List.of(), Map.of(),
                Map.of("minecraft:iron_block", 1),
                Set.of("minecraft:iron_block"), Map.of()),
            new KikoRecipes.Logic.RecipeView("minecraft:iron_nugget", "crafting", "crafting_shapeless", "minecraft:crafting_table",
                "minecraft:iron_nugget", 9, null, 0, 0, List.of(), Map.of(),
                Map.of("minecraft:iron_ingot", 1),
                Set.of("minecraft:iron_ingot"), Map.of()),
            new KikoRecipes.Logic.RecipeView("minecraft:iron_ingot_from_nuggets", "crafting", "crafting_shaped", "minecraft:crafting_table",
                "minecraft:iron_ingot", 1, null, 3, 3, List.of("AAA", "AAA", "AAA"),
                Map.of("A", "minecraft:iron_nugget"),
                Map.of("minecraft:iron_nugget", 9),
                Set.of("minecraft:iron_nugget"), Map.of()),
            new KikoRecipes.Logic.RecipeView("minecraft:glass", "smelting", "smelting", "minecraft:furnace",
                "minecraft:glass", 1, null, 0, 0, List.of(), Map.of(),
                Map.of("minecraft:sand", 1),
                Set.of("minecraft:sand"), Map.of("duration_ticks", 200))
        );
    }

    private static int countItem(SimpleContainer inv, Item item) {
        int total = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.getItem() == item) total += s.getCount();
        }
        return total;
    }

    private static JsonObject result(Object value) {
        return OpenAi.JSON.toJsonTree(value).getAsJsonObject();
    }
}
