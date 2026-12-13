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
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.PlacementInfo;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.TransmuteRecipe;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 2×2 手工、3×3 工作台、变质配方（潜影盒带内容物染色）与切石机自动制作执行器，
 * 同时提供仓库合成站点管理门面（委托至 {@link KikoWarehouseStations}）。
 */
public final class KikoCrafting {
    public static final int MAX_CRAFT_TIMES = 2304;

    private KikoCrafting() {}

    /** 仓库工作台与切石机查询门面（继承自 {@link KikoWarehouseStations}）。 */
    public static final class Tables extends KikoWarehouseStations {
        private Tables() {}
    }

    public static Map<String, Object> craftItems(CommandSourceStack source, JsonObject args) {
        return craftItems(source, KikoPlayer.online(source.getServer()), args);
    }

    /**
     * 按目标产物或配方 ID 自动选择最优可行配方，并在快照事务中安全执行至多 {@code times} 次工作台/手工合成或切石。
     */
    public static Map<String, Object> craftItems(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (kiko == null || kiko.isDeadOrDying()) {
            return Map.of("error", "麦泽尚未就位。");
        }

        String rawItem = KikoWorldJson.stringArg(args, "item");
        String rawRecipeId = KikoWorldJson.stringArg(args, "recipe_id");
        if (rawItem == null || rawRecipeId == null) {
            return Map.of("error", "item 和 recipe_id 参数必须为字符串。");
        }
        if (rawItem.isEmpty() && rawRecipeId.isEmpty()) {
            return Map.of("error", "请至少指定目标产物 item 或精确配方 ID recipe_id。");
        }
        Integer times = KikoWorldJson.intArg(args, "times");
        if (times == null || times < 1 || times > MAX_CRAFT_TIMES) {
            return Map.of("error", "合成次数 times 必须在 1 到 " + MAX_CRAFT_TIMES + " 之间。");
        }

        var manager = server.getRecipeManager();
        record Candidate(RecipeHolder<?> holder, boolean stonecutter, int resultCount, int ingredientCount) {
            double yieldPerIngredient() {
                return ingredientCount <= 0 ? 0.0 : (double) resultCount / ingredientCount;
            }
        }
        var candidates = new ArrayList<Candidate>();

        if (!rawRecipeId.isEmpty()) {
            Identifier recipeId = Identifier.tryParse(rawRecipeId);
            if (recipeId == null) return Map.of("error", "无效的配方 ID：" + rawRecipeId);
            var holderOpt = manager.byKey(ResourceKey.create(Registries.RECIPE, recipeId));
            if (holderOpt.isEmpty()) return Map.of("error", "服务端未找到配方：" + recipeId);
            var holder = holderOpt.get();
            Recipe<?> rawRecipe = holder.value();
            if (rawRecipe instanceof CraftingRecipe crafting) {
                if (crafting instanceof CustomRecipe || crafting.isSpecial() || crafting.placementInfo().isImpossibleToPlace()) {
                    return Map.of("error", "该配方为特殊动态合成配方，暂不支持自动合成。");
                }
                candidates.add(new Candidate(holder, false, 1, Math.max(1, Ops.effectiveIngredientCount(crafting))));
            } else if (rawRecipe instanceof StonecutterRecipe stonecutter) {
                if (stonecutter.isSpecial() || stonecutter.placementInfo().isImpossibleToPlace()) {
                    return Map.of("error", "该切石机配方为特殊动态配方，暂不支持自动制作。");
                }
                candidates.add(new Candidate(holder, true, 1, 1));
            } else {
                return Map.of("error", "该配方不是工作台或切石机配方（可能为烧炼或锻造），无法使用 craft_items 制作。");
            }
        } else {
            Identifier itemId = Identifier.tryParse(rawItem);
            if (itemId == null || !BuiltInRegistries.ITEM.containsKey(itemId)) {
                return Map.of("error", "未知物品 ID：" + rawItem);
            }
            String canonicalItem = itemId.toString();
            for (RecipeHolder<?> holder : manager.getRecipes()) {
                Recipe<?> rawRecipe = holder.value();
                boolean isCrafting = rawRecipe instanceof CraftingRecipe crafting
                    && !(crafting instanceof CustomRecipe)
                    && !crafting.isSpecial()
                    && !crafting.placementInfo().isImpossibleToPlace();
                boolean isStonecutter = rawRecipe instanceof StonecutterRecipe sc
                    && !sc.isSpecial()
                    && !sc.placementInfo().isImpossibleToPlace();
                if (!isCrafting && !isStonecutter) continue;
                var views = KikoRecipes.extractViews(holder);
                int maxResultCount = 0;
                for (var view : views) {
                    if (canonicalItem.equals(view.resultItem())) {
                        maxResultCount = Math.max(maxResultCount, Math.max(1, view.resultCount()));
                    }
                }
                if (maxResultCount > 0) {
                    int ingCount = isStonecutter ? 1 : Math.max(1, Ops.effectiveIngredientCount((CraftingRecipe) rawRecipe));
                    candidates.add(new Candidate(holder, isStonecutter, maxResultCount, ingCount));
                }
            }
            if (candidates.isEmpty()) {
                return Map.of("error", "服务端没有找到产出「" + canonicalItem + "」的可自动制作工作台或切石机配方（可先用 lookup_recipes 查看）。");
            }
            String itemPath = itemId.getPath();
            candidates.sort(Comparator
                .comparingDouble((Candidate c) -> -c.yieldPerIngredient())
                .thenComparingInt(c -> !c.stonecutter() && c.holder().id().identifier().getPath().equals(itemPath) ? 0 : 1)
                .thenComparingInt(c -> c.stonecutter() ? 1 : 0)
                .thenComparingInt(Candidate::ingredientCount)
                .thenComparing(c -> c.holder().id().identifier().toString()));
        }

        var kikoInv = kiko.getInventory();
        int storageSlots = kikoInv.getNonEquipmentItems().size();
        BlockPos nearbyTable = KikoWarehouseStations.findNearbyBlock(kiko.level(), kiko.getEyePosition(), CraftingTableBlock.class);
        BlockPos nearbyStonecutter = KikoWarehouseStations.findNearbyBlock(kiko.level(), kiko.getEyePosition(), StonecutterBlock.class);

        // 优先挑选麦泽背包材料充足且所需加工站点已在 4 格内的最佳候选配方
        Candidate chosen = null;
        boolean tableBlocked = false;
        boolean stonecutterBlocked = false;
        for (Candidate candidate : candidates) {
            if (candidate.stonecutter()) {
                if (nearbyStonecutter == null) {
                    stonecutterBlocked = true;
                    continue;
                }
                var sc = (StonecutterRecipe) candidate.holder().value();
                if (Ops.canStonecutOnce(sc, kikoInv, storageSlots, Inventory.SLOT_OFFHAND, kiko.level())) {
                    chosen = candidate;
                    break;
                }
            } else {
                var cr = (CraftingRecipe) candidate.holder().value();
                boolean needsTable = Ops.requiresCraftingTable(cr);
                if (needsTable && nearbyTable == null) {
                    tableBlocked = true;
                    continue;
                }
                if (Ops.canCraftOnce(cr, kikoInv, storageSlots, Inventory.SLOT_OFFHAND, kiko.level())) {
                    chosen = candidate;
                    break;
                }
            }
        }
        if (chosen == null) {
            boolean allNeedStonecutter = candidates.stream().allMatch(Candidate::stonecutter);
            boolean allNeedTable = candidates.stream().allMatch(c -> !c.stonecutter() && Ops.requiresCraftingTable((CraftingRecipe) c.holder().value()));
            boolean allNeedStation = candidates.stream().allMatch(c -> c.stonecutter() || Ops.requiresCraftingTable((CraftingRecipe) c.holder().value()));
            if (stonecutterBlocked && allNeedStonecutter && nearbyStonecutter == null) {
                return Map.of("error", "该配方需要切石机（minecraft:stonecutter），但麦泽半径 4 格内没有切石机。请先用 find_stonecutters（mode=\"nearest\"）查找最近可用切石机，再用 kiko_walk_to 走到切石机附近后制作。");
            }
            if (tableBlocked && allNeedTable && nearbyTable == null) {
                return Map.of("error", "该配方需要 3×3 工作台，但麦泽半径 4 格内没有工作台。请先用 find_crafting_tables（mode=\"nearest\"）查找最近可用工作台，再用 kiko_walk_to 走到工作台附近后合成。");
            }
            if (allNeedStation && (tableBlocked || stonecutterBlocked) && nearbyTable == null && nearbyStonecutter == null) {
                return Map.of("error", "该物品需要 3×3 工作台或切石机，但麦泽半径 4 格内均未找到。请先用 find_crafting_tables 或 find_stonecutters 查找并靠近后再制作。");
            }
            chosen = candidates.stream()
                .filter(c -> c.stonecutter() ? nearbyStonecutter != null
                    : (!Ops.requiresCraftingTable((CraftingRecipe) c.holder().value()) || nearbyTable != null))
                .findFirst()
                .orElse(candidates.getFirst());
            if (chosen.stonecutter() && nearbyStonecutter == null) {
                return Map.of("error", "该配方需要切石机（minecraft:stonecutter），但麦泽半径 4 格内没有切石机。请先用 find_stonecutters（mode=\"nearest\"）查找最近可用切石机，再用 kiko_walk_to 走到切石机附近后制作。");
            }
            if (!chosen.stonecutter() && Ops.requiresCraftingTable((CraftingRecipe) chosen.holder().value()) && nearbyTable == null) {
                return Map.of("error", "该配方需要 3×3 工作台，但麦泽半径 4 格内没有工作台。请先用 find_crafting_tables（mode=\"nearest\"）查找最近可用工作台，再用 kiko_walk_to 走到工作台附近后合成。");
            }
        }

        boolean usedStonecutter = chosen.stonecutter();
        boolean usedTable = !usedStonecutter && Ops.requiresCraftingTable((CraftingRecipe) chosen.holder().value());
        Ops.CraftResult craftRes = usedStonecutter
            ? Ops.craftStonecut((StonecutterRecipe) chosen.holder().value(), kikoInv, storageSlots, Inventory.SLOT_OFFHAND, kiko.level(), times)
            : Ops.craft((CraftingRecipe) chosen.holder().value(), kikoInv, storageSlots, Inventory.SLOT_OFFHAND, kiko.level(), times);
        if (craftRes.error() != null) {
            return Map.of("error", craftRes.error());
        }
        if (craftRes.timesCrafted() > 0) {
            kiko.containerMenu.broadcastChanges();
        }

        var result = new LinkedHashMap<String, Object>();
        result.put("player", kiko.getGameProfile().name());
        result.put("recipe_id", chosen.holder().id().identifier().toString());
        result.put("station", usedStonecutter ? "minecraft:stonecutter" : (usedTable ? "minecraft:crafting_table" : "hand"));
        result.put("used_crafting_table", usedTable);
        result.put("used_stonecutter", usedStonecutter);
        if (usedTable && nearbyTable != null) {
            result.put("crafting_table_position", List.of(nearbyTable.getX(), nearbyTable.getY(), nearbyTable.getZ()));
        }
        if (usedStonecutter && nearbyStonecutter != null) {
            result.put("stonecutter_position", List.of(nearbyStonecutter.getX(), nearbyStonecutter.getY(), nearbyStonecutter.getZ()));
        }
        result.put("times_requested", times);
        result.put("times_crafted", craftRes.timesCrafted());
        if (craftRes.resultItem() != null) result.put("result_item", craftRes.resultItem());
        result.put("total_produced", craftRes.totalProduced());
        result.put("consumed", craftRes.consumed());
        if (!craftRes.remainders().isEmpty()) {
            result.put("remainders", craftRes.remainders());
        }
        if (craftRes.stoppedReason() != null) {
            result.put("stopped_reason", craftRes.stoppedReason());
        }
        return result;
    }

    public static boolean isWithinCraftingReach(Vec3 kikoEye, BlockPos pos) {
        if (kikoEye == null || pos == null) return false;
        return KikoWorld.Containers.distanceSqr(kikoEye, pos)
            <= KikoWorld.Containers.INTERACT_RADIUS * KikoWorld.Containers.INTERACT_RADIUS;
    }

    public static Map<String, Object> validateCraftingTables(CommandSourceStack source, JsonObject args) {
        return KikoWarehouseStations.validateStations(source, args, CraftingTableBlock.class, "工作台");
    }

    public static Map<String, Object> validateStonecutters(CommandSourceStack source, JsonObject args) {
        return KikoWarehouseStations.validateStations(source, args, StonecutterBlock.class, "切石机");
    }

    public static Map<String, Object> scanWarehouseCraftingTables(CommandSourceStack source, JsonObject args) {
        return KikoWarehouseStations.scanWarehouseStations(source, args, CraftingTableBlock.class, "craftingTables",
            "工作台", KikoWarehouses.MAX_CRAFTING_TABLES_PER_WAREHOUSE);
    }

    public static Map<String, Object> scanWarehouseStonecutters(CommandSourceStack source, JsonObject args) {
        return KikoWarehouseStations.scanWarehouseStations(source, args, StonecutterBlock.class, "stonecutters",
            "切石机", KikoWarehouses.MAX_STONECUTTERS_PER_WAREHOUSE);
    }

    public static Map<String, Object> inspectCraftingTables(CommandSourceStack source, JsonObject args) {
        return inspectCraftingTables(source, KikoPlayer.online(source.getServer()), args);
    }

    public static Map<String, Object> inspectCraftingTables(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        return KikoWarehouseStations.inspectStations(source, kiko, args, Tables.StationKind.CRAFTING_TABLE, CraftingTableBlock.class);
    }

    public static Map<String, Object> inspectStonecutters(CommandSourceStack source, JsonObject args) {
        return inspectStonecutters(source, KikoPlayer.online(source.getServer()), args);
    }

    public static Map<String, Object> inspectStonecutters(CommandSourceStack source, KikoPlayer kiko, JsonObject args) {
        return KikoWarehouseStations.inspectStations(source, kiko, args, Tables.StationKind.STONECUTTER, StonecutterBlock.class);
    }

    /**
     * 纯内存原子合成与切石操作集：保护护甲槽与贵重功能组件物品（{@link KikoItemGuards}），
     * 优先消耗无自定义命名堆叠，并在背包空间不足时整批无损回滚当前轮次。
     */
    public static final class Ops {
        private Ops() {}

        public record CraftResult(int timesCrafted, String resultItem, int totalProduced,
                                  Map<String, Integer> consumed, Map<String, Integer> remainders,
                                  String stoppedReason, String error) {
            public static CraftResult fail(String error) {
                return new CraftResult(0, null, 0, Map.of(), Map.of(), null, error);
            }
        }

        public static int effectiveIngredientCount(CraftingRecipe recipe) {
            if (recipe instanceof TransmuteRecipe) {
                for (RecipeDisplay d : recipe.display()) {
                    if (d instanceof ShapelessCraftingRecipeDisplay shapeless) {
                        return Math.max(1, shapeless.ingredients().size());
                    }
                }
                return Math.min(2, recipe.placementInfo().ingredients().size());
            }
            return recipe.placementInfo().ingredients().size();
        }

        public static boolean requiresCraftingTable(CraftingRecipe recipe) {
            if (recipe instanceof ShapedRecipe shaped) {
                return shaped.getWidth() > 2 || shaped.getHeight() > 2;
            }
            return effectiveIngredientCount(recipe) > 4;
        }

        public static boolean canCraftOnce(CraftingRecipe recipe, Container inv, int storageSlots, int offhandSlot, Level level) {
            int limitStorage = Math.min(Math.max(0, storageSlots), inv.getContainerSize());
            boolean hasOffhand = offhandSlot >= limitStorage && offhandSlot < inv.getContainerSize();
            SimpleContainer snap = snapshot(inv, limitStorage, hasOffhand ? offhandSlot : -1);
            int snapOffhand = hasOffhand ? limitStorage : -1;
            CraftingInput input = buildInput(recipe, snap, limitStorage, snapOffhand, level, null);
            return input != null && (level == null || recipe.matches(input, level));
        }

        public static boolean canStonecutOnce(StonecutterRecipe recipe, Container inv, int storageSlots, int offhandSlot, Level level) {
            if (recipe.isSpecial() || recipe.placementInfo().isImpossibleToPlace()) return false;
            int limitStorage = Math.min(Math.max(0, storageSlots), inv.getContainerSize());
            boolean hasOffhand = offhandSlot >= limitStorage && offhandSlot < inv.getContainerSize();
            SimpleContainer snap = snapshot(inv, limitStorage, hasOffhand ? offhandSlot : -1);
            int snapOffhand = hasOffhand ? limitStorage : -1;
            ItemStack picked = pullMatchingOne(snap, limitStorage, snapOffhand, recipe.input());
            if (picked.isEmpty()) return false;
            SingleRecipeInput input = new SingleRecipeInput(picked);
            return level == null || recipe.matches(input, level);
        }

        /**
         * 原子执行至多 {@code times} 次切石机配方：保护护甲槽与贵重组件物品，拦截零净变化自环配方，并在满包时回滚单步。
         */
        public static CraftResult craftStonecut(StonecutterRecipe recipe, Container inv, int storageSlots, int offhandSlot,
                                                Level level, int times) {
            if (times <= 0) return CraftResult.fail("合成次数必须为正整数。");
            if (recipe.isSpecial() || recipe.placementInfo().isImpossibleToPlace()) {
                return CraftResult.fail("该切石机配方为特殊动态配方，暂不支持自动制作。");
            }
            int limitStorage = Math.min(Math.max(0, storageSlots), inv.getContainerSize());
            boolean hasOffhand = offhandSlot >= limitStorage && offhandSlot < inv.getContainerSize();
            int snapOffhand = hasOffhand ? limitStorage : -1;

            SimpleContainer work = snapshot(inv, limitStorage, hasOffhand ? offhandSlot : -1);
            int crafted = 0;
            int totalProduced = 0;
            String resultItem = null;
            var consumed = new TreeMap<String, Integer>();
            String stoppedReason = null;

            for (int iter = 0; iter < times; iter++) {
                SimpleContainer snap = snapshot(work, limitStorage, hasOffhand ? snapOffhand : -1);
                ItemStack picked = pullMatchingOne(snap, limitStorage, snapOffhand, recipe.input());
                if (picked.isEmpty()) {
                    if (crafted == 0) {
                        return CraftResult.fail("麦泽背包中的材料不足以执行该切石机配方（已自动保护附魔装备与非空潜影盒不被误消耗）。");
                    }
                    stoppedReason = "insufficient_materials";
                    break;
                }
                SingleRecipeInput input = new SingleRecipeInput(picked);
                if (level != null && !recipe.matches(input, level)) {
                    if (crafted == 0) return CraftResult.fail("切石材料未通过服务端配方校验。");
                    stoppedReason = "recipe_mismatch";
                    break;
                }
                ItemStack output = recipe.assemble(input);
                if (output.isEmpty()) {
                    if (crafted == 0) return CraftResult.fail("配方产物为空，已中止切石。");
                    stoppedReason = "empty_output";
                    break;
                }
                String inId = BuiltInRegistries.ITEM.getKey(picked.getItem()).toString();
                String outId = BuiltInRegistries.ITEM.getKey(output.getItem()).toString();
                if (inId.equals(outId) && output.getCount() == 1) {
                    if (crafted == 0) return CraftResult.fail("该切石配方消耗与产物完全相同，无净变化，已中止制作。");
                    stoppedReason = "no_net_change";
                    break;
                }

                int insertedOut = KikoWorld.Containers.insert(snap, limitStorage, output, output.getCount());
                if (insertedOut != output.getCount()) {
                    if (crafted == 0) return CraftResult.fail("麦泽背包剩余空间不足，无法容纳切石产物。");
                    stoppedReason = "inventory_full";
                    break;
                }

                work = snap;
                crafted++;
                resultItem = outId;
                totalProduced += output.getCount();
                consumed.merge(inId, 1, Integer::sum);
            }

            if (crafted > 0) {
                commitSnapshot(work, inv, limitStorage, hasOffhand ? offhandSlot : -1);
                inv.setChanged();
            }
            return new CraftResult(crafted, resultItem, totalProduced, consumed, Map.of(), stoppedReason, null);
        }

        /**
         * 原子执行至多 {@code times} 次工作台或手工配方：同时处理桶类返还容器（{@code getRemainingItems}）与变质染色配方。
         */
        public static CraftResult craft(CraftingRecipe recipe, Container inv, int storageSlots, int offhandSlot,
                                        Level level, int times) {
            if (times <= 0) return CraftResult.fail("合成次数必须为正整数。");
            if (recipe instanceof CustomRecipe || recipe.isSpecial() || recipe.placementInfo().isImpossibleToPlace()) {
                return CraftResult.fail("该配方为特殊动态合成配方，暂不支持自动合成。");
            }
            int limitStorage = Math.min(Math.max(0, storageSlots), inv.getContainerSize());
            boolean hasOffhand = offhandSlot >= limitStorage && offhandSlot < inv.getContainerSize();
            int snapOffhand = hasOffhand ? limitStorage : -1;

            SimpleContainer work = snapshot(inv, limitStorage, hasOffhand ? offhandSlot : -1);
            int crafted = 0;
            int totalProduced = 0;
            String resultItem = null;
            var consumed = new TreeMap<String, Integer>();
            var remainders = new TreeMap<String, Integer>();
            String stoppedReason = null;

            for (int iter = 0; iter < times; iter++) {
                SimpleContainer snap = snapshot(work, limitStorage, hasOffhand ? snapOffhand : -1);
                var iterConsumed = new TreeMap<String, Integer>();
                CraftingInput input = buildInput(recipe, snap, limitStorage, snapOffhand, level, iterConsumed);
                if (input == null) {
                    if (crafted == 0) {
                        return CraftResult.fail("麦泽背包中的材料不足以合成该配方（已自动保护附魔装备与非空潜影盒不被误消耗）。");
                    }
                    stoppedReason = "insufficient_materials";
                    break;
                }
                if (level != null && !recipe.matches(input, level)) {
                    if (crafted == 0) return CraftResult.fail("构建的合成网格未通过服务端配方校验。");
                    stoppedReason = "recipe_mismatch";
                    break;
                }

                ItemStack output = recipe.assemble(input);
                if (output.isEmpty()) {
                    if (crafted == 0) return CraftResult.fail("配方产物为空，已中止合成。");
                    stoppedReason = "empty_output";
                    break;
                }
                NonNullList<ItemStack> remList = recipe.getRemainingItems(input);
                String outId = BuiltInRegistries.ITEM.getKey(output.getItem()).toString();
                var iterProduced = new TreeMap<String, Integer>();
                iterProduced.merge(outId, output.getCount(), Integer::sum);

                // 提交前验证合成产物及全部返还容器（如空桶）均可完整装入主存储槽
                int insertedOut = KikoWorld.Containers.insert(snap, limitStorage, output, output.getCount());
                boolean fits = insertedOut == output.getCount();
                var iterRemainders = new TreeMap<String, Integer>();
                if (fits) {
                    for (ItemStack rem : remList) {
                        if (rem.isEmpty()) continue;
                        int insRem = KikoWorld.Containers.insert(snap, limitStorage, rem, rem.getCount());
                        if (insRem != rem.getCount()) {
                            fits = false;
                            break;
                        }
                        String remId = BuiltInRegistries.ITEM.getKey(rem.getItem()).toString();
                        iterRemainders.merge(remId, rem.getCount(), Integer::sum);
                        iterProduced.merge(remId, rem.getCount(), Integer::sum);
                    }
                }
                if (!fits) {
                    if (crafted == 0) return CraftResult.fail("麦泽背包剩余空间不足，无法容纳合成产物或返还容器。");
                    stoppedReason = "inventory_full";
                    break;
                }
                if (iterConsumed.equals(iterProduced)) {
                    if (crafted == 0) return CraftResult.fail("该合成配方消耗与产物完全相同，无净变化，已中止合成。");
                    stoppedReason = "no_net_change";
                    break;
                }

                work = snap;
                crafted++;
                resultItem = outId;
                totalProduced += output.getCount();
                iterConsumed.forEach((k, v) -> consumed.merge(k, v, Integer::sum));
                iterRemainders.forEach((k, v) -> remainders.merge(k, v, Integer::sum));
            }

            if (crafted > 0) {
                commitSnapshot(work, inv, limitStorage, hasOffhand ? offhandSlot : -1);
                inv.setChanged();
            }
            return new CraftResult(crafted, resultItem, totalProduced, consumed, remainders, stoppedReason, null);
        }

        private static SimpleContainer snapshot(Container inv, int storageSlots, int offhandSlot) {
            boolean hasOffhand = offhandSlot >= 0 && offhandSlot < inv.getContainerSize();
            var snap = new SimpleContainer(storageSlots + (hasOffhand ? 1 : 0));
            for (int i = 0; i < storageSlots; i++) {
                ItemStack s = inv.getItem(i);
                if (!s.isEmpty()) snap.setItem(i, s.copy());
            }
            if (hasOffhand) {
                ItemStack off = inv.getItem(offhandSlot);
                if (!off.isEmpty()) snap.setItem(storageSlots, off.copy());
            }
            return snap;
        }

        private static void commitSnapshot(SimpleContainer snap, Container inv, int storageSlots, int offhandSlot) {
            for (int i = 0; i < storageSlots; i++) {
                inv.setItem(i, snap.getItem(i));
            }
            if (offhandSlot >= 0 && offhandSlot < inv.getContainerSize()) {
                inv.setItem(offhandSlot, snap.getItem(storageSlots));
            }
        }

        private static CraftingInput buildInput(CraftingRecipe recipe, SimpleContainer snap,
                                                int storageSlots, int snapOffhand, Level level,
                                                Map<String, Integer> consumedOut) {
            PlacementInfo info = recipe.placementInfo();
            if (info.isImpossibleToPlace()) return null;
            List<Ingredient> ingredients = info.ingredients();

            if (recipe instanceof ShapedRecipe shaped) {
                int w = shaped.getWidth();
                int h = shaped.getHeight();
                var grid = new ArrayList<ItemStack>(w * h);
                var slots = info.slotsToIngredientIndex();
                for (int i = 0; i < w * h; i++) {
                    int ingIdx = i < slots.size() ? slots.getInt(i) : PlacementInfo.EMPTY_SLOT;
                    if (ingIdx == PlacementInfo.EMPTY_SLOT || ingIdx < 0 || ingIdx >= ingredients.size()) {
                        grid.add(ItemStack.EMPTY);
                    } else {
                        ItemStack picked = pullMatchingOne(snap, storageSlots, snapOffhand, ingredients.get(ingIdx));
                        if (picked.isEmpty()) return null;
                        if (consumedOut != null) {
                            consumedOut.merge(BuiltInRegistries.ITEM.getKey(picked.getItem()).toString(), 1, Integer::sum);
                        }
                        grid.add(picked);
                    }
                }
                return CraftingInput.of(w, h, grid);
            }

            if (recipe instanceof TransmuteRecipe && !ingredients.isEmpty()) {
                int count = Math.min(ingredients.size(), effectiveIngredientCount(recipe));
                int side = count <= 4 ? 2 : 3;
                var materialPicks = new ArrayList<ItemStack>(Math.max(0, count - 1));
                for (int i = 1; i < count; i++) {
                    ItemStack mat = pullMatchingOne(snap, storageSlots, snapOffhand, ingredients.get(i));
                    if (mat.isEmpty()) return null;
                    materialPicks.add(mat);
                }
                Ingredient baseIng = ingredients.getFirst();
                for (int pass = 0; pass < 2; pass++) {
                    boolean allowWithComponents = pass == 1;
                    int chosenSlot = findMatchingTransmuteSlot(snap, storageSlots, snapOffhand, baseIng,
                        allowWithComponents, side, materialPicks, recipe, level);
                    if (chosenSlot >= 0) {
                        ItemStack base = snap.removeItem(chosenSlot, 1);
                        if (consumedOut != null) {
                            consumedOut.merge(BuiltInRegistries.ITEM.getKey(base.getItem()).toString(), 1, Integer::sum);
                            for (ItemStack mat : materialPicks) {
                                consumedOut.merge(BuiltInRegistries.ITEM.getKey(mat.getItem()).toString(), 1, Integer::sum);
                            }
                        }
                        return packShapelessGrid(side, base, materialPicks);
                    }
                }
                return null;
            }

            int count = ingredients.size();
            int side = count <= 4 ? 2 : 3;
            var grid = new ArrayList<ItemStack>(side * side);
            for (int i = 0; i < side * side; i++) {
                if (i < count) {
                    ItemStack picked = pullMatchingOne(snap, storageSlots, snapOffhand, ingredients.get(i));
                    if (picked.isEmpty()) return null;
                    if (consumedOut != null) {
                        consumedOut.merge(BuiltInRegistries.ITEM.getKey(picked.getItem()).toString(), 1, Integer::sum);
                    }
                    grid.add(picked);
                } else {
                    grid.add(ItemStack.EMPTY);
                }
            }
            return CraftingInput.of(side, side, grid);
        }

        private static int findMatchingTransmuteSlot(SimpleContainer snap, int storageSlots, int snapOffhand,
                                                     Ingredient baseIng, boolean allowWithComponents, int side,
                                                     List<ItemStack> materialPicks, CraftingRecipe recipe, Level level) {
            for (int i = 0; i < storageSlots; i++) {
                if (canUseTransmuteSlot(snap, i, baseIng, allowWithComponents, side, materialPicks, recipe, level)) return i;
            }
            if (snapOffhand >= 0 && snapOffhand < snap.getContainerSize()
                && canUseTransmuteSlot(snap, snapOffhand, baseIng, allowWithComponents, side, materialPicks, recipe, level)) {
                return snapOffhand;
            }
            return -1;
        }

        private static boolean canUseTransmuteSlot(SimpleContainer snap, int slot, Ingredient baseIng,
                                                   boolean allowWithComponents, int side, List<ItemStack> materialPicks,
                                                   CraftingRecipe recipe, Level level) {
            ItemStack stack = snap.getItem(slot);
            if (stack.isEmpty() || !baseIng.test(stack) || !KikoItemGuards.isSafeToTransmuteBase(stack)) return false;
            if (!allowWithComponents && KikoItemGuards.isValuable(stack)) return false;
            CraftingInput candidate = packShapelessGrid(side, stack.copyWithCount(1), materialPicks);
            return recipe.matches(candidate, level);
        }

        private static CraftingInput packShapelessGrid(int side, ItemStack first, List<ItemStack> rest) {
            var grid = new ArrayList<ItemStack>(side * side);
            grid.add(first);
            for (ItemStack mat : rest) grid.add(mat);
            while (grid.size() < side * side) grid.add(ItemStack.EMPTY);
            return CraftingInput.of(side, side, grid);
        }

        private static ItemStack pullMatchingOne(SimpleContainer snap, int storageSlots, int snapOffhand,
                                                 Ingredient ingredient) {
            // 第一遍优先消耗无自定义名称的普通物品；第二遍允许消耗仅带自定义名称但无贵重功能组件的物品
            for (int pass = 0; pass < 2; pass++) {
                boolean allowNamed = pass == 1;
                for (int i = 0; i < storageSlots; i++) {
                    ItemStack taken = tryTakeOne(snap, i, ingredient, allowNamed);
                    if (!taken.isEmpty()) return taken;
                }
                if (snapOffhand >= 0 && snapOffhand < snap.getContainerSize()) {
                    ItemStack taken = tryTakeOne(snap, snapOffhand, ingredient, allowNamed);
                    if (!taken.isEmpty()) return taken;
                }
            }
            return ItemStack.EMPTY;
        }

        private static ItemStack tryTakeOne(SimpleContainer snap, int slot, Ingredient ingredient, boolean allowNamed) {
            ItemStack stack = snap.getItem(slot);
            if (stack.isEmpty() || !ingredient.test(stack)) return ItemStack.EMPTY;
            if (KikoItemGuards.hasProtectedComponents(stack)) return ItemStack.EMPTY;
            if (!allowNamed && stack.has(DataComponents.CUSTOM_NAME)) return ItemStack.EMPTY;
            return snap.removeItem(slot, 1);
        }
    }
}
