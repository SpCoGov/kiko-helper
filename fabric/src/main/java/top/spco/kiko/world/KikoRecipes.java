package top.spco.kiko.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.crafting.BrewingRecipe;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.PotionIngredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.display.FurnaceRecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SmithingRecipeDisplay;
import net.minecraft.world.item.crafting.display.StonecutterRecipeDisplay;
import org.slf4j.Logger;
import top.spco.kiko.ai.OpenAi;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * 服务端全类型配方（工作台、切石机、熔炉/高炉/烟熏炉/营火、锻造台、酿造台）异步分片索引与查询门面，
 * 并通过 {@link KikoRecipeBom} 提供多层级原材料折算（BOM）能力。
 */
public final class KikoRecipes {
    private static final Logger LOG = LogUtils.getLogger();

    public static final int MAX_LIMIT = 30;
    public static final int MAX_BOM_TARGETS = 20;
    public static final int MAX_BOM_COUNT = 1_000_000;
    public static final int MAX_STOP_AT = 32;
    public static final int MAX_DEPTH = 8;
    public static final int MAX_RESPONSE_CHARS = 18_000;
    private static final String SYMBOLS = "ABCDEFGHI";

    private static RecipeManager indexedManager;
    private static CompletableFuture<List<Logic.RecipeView>> capture;
    private static CompletableFuture<Index> cachedIndex;

    private KikoRecipes() {}

    public static Object lookupRecipes(CommandSourceStack source, JsonObject args) {
        return lookupRecipes(source.getServer().getRecipeManager(), args);
    }

    /**
     * 按产物（{@code by_result}）、原料（{@code by_ingredient}）或精确配方 ID（{@code by_id}）检索服务端配方。
     */
    static Object lookupRecipes(RecipeManager manager, JsonObject args) {
        String mode = KikoWorldJson.stringArg(args, "mode");
        if (mode == null || (!mode.equals("by_result") && !mode.equals("by_ingredient") && !mode.equals("by_id"))) {
            return Map.of("error", "mode 参数无效，应为 by_result、by_ingredient 或 by_id。");
        }
        String rawItem = KikoWorldJson.stringArg(args, "item");
        if (rawItem == null || rawItem.isEmpty()) {
            return Map.of("error", "请提供要查询的物品 ID 或配方 ID。");
        }
        String recipeType = KikoWorldJson.stringArg(args, "recipe_type");
        if (recipeType == null || !isValidRecipeType(recipeType)) {
            return Map.of("error", "recipe_type 参数无效。");
        }
        Integer offsetVal = KikoWorldJson.intArg(args, "offset");
        Integer limitVal = KikoWorldJson.intArg(args, "limit");
        if (offsetVal == null || offsetVal < 0) return Map.of("error", "offset 必须为非负整数。");
        if (limitVal == null || limitVal < 1 || limitVal > MAX_LIMIT) {
            return Map.of("error", "limit 必须在 1 到 " + MAX_LIMIT + " 之间。");
        }

        Identifier parsedId = Identifier.tryParse(rawItem);
        if (parsedId == null) return Map.of("error", "无效的 ID 格式：" + rawItem);
        String canonicalId = parsedId.toString();

        if (mode.equals("by_id")) {
            var holderOpt = manager.byKey(ResourceKey.create(Registries.RECIPE, parsedId));
            if (holderOpt.isEmpty()) return Map.of("error", "服务端未找到配方 ID：" + canonicalId);
            var views = extractViews(holderOpt.get());
            return CompletableFuture.supplyAsync(() -> Logic.query(mode, canonicalId, recipeType, offsetVal, limitVal, MAX_RESPONSE_CHARS, views));
        }

        if (!BuiltInRegistries.ITEM.containsKey(parsedId)) {
            return Map.of("error", "未知物品 ID：" + rawItem);
        }

        return index(manager).thenApplyAsync(idx -> Logic.page(mode, canonicalId, recipeType, offsetVal, limitVal,
            MAX_RESPONSE_CHARS, ("by_result".equals(mode) ? idx.results : idx.ingredients).getOrDefault(canonicalId, List.of())));
    }

    /**
     * 折算一组目标产物的多层级底层原材料需求清单。
     */
    public static Object calculateCraftingMaterials(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        if (args == null || !args.has("targets") || !args.get("targets").isJsonArray()) {
            return Map.of("error", "targets 参数必须是非空数组。");
        }
        JsonArray targetsArr = args.getAsJsonArray("targets");
        if (targetsArr.isEmpty()) return Map.of("error", "targets 列表不能为空。");
        if (targetsArr.size() > MAX_BOM_TARGETS) {
            return Map.of("error", "单次最多折算 " + MAX_BOM_TARGETS + " 项目标物品。");
        }

        var targets = new ArrayList<Logic.BomTarget>(targetsArr.size());
        for (JsonElement elem : targetsArr) {
            if (!elem.isJsonObject()) return Map.of("error", "targets 条目格式无效。");
            JsonObject obj = elem.getAsJsonObject();
            String raw = KikoWorldJson.stringArg(obj, "item");
            Identifier id = raw == null || raw.isEmpty() ? null : Identifier.tryParse(raw);
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
                return Map.of("error", "未知物品 ID：" + raw);
            }
            Integer count = KikoWorldJson.intArg(obj, "count");
            if (count == null || count < 1) return Map.of("error", "目标数量必须为正整数。");
            if (count > MAX_BOM_COUNT) return Map.of("error", "单项目标数量最多为 " + MAX_BOM_COUNT + "。");
            targets.add(new Logic.BomTarget(id.toString(), count));
        }

        Integer maxDepth = KikoWorldJson.intArg(args, "max_depth");
        if (maxDepth == null || maxDepth < 1 || maxDepth > MAX_DEPTH) {
            return Map.of("error", "max_depth 必须在 1 到 " + MAX_DEPTH + " 之间。");
        }
        boolean includeSmelting = KikoWorldJson.boolArg(args, "include_smelting", false);

        Set<String> stopAt = new HashSet<>();
        if (args.has("stop_at") && !args.get("stop_at").isJsonNull()) {
            if (!args.get("stop_at").isJsonArray()) return Map.of("error", "stop_at 必须是字符串数组。");
            JsonArray arr = args.getAsJsonArray("stop_at");
            if (arr.size() > MAX_STOP_AT) return Map.of("error", "stop_at 最多指定 " + MAX_STOP_AT + " 项。");
            for (JsonElement elem : arr) {
                if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                    return Map.of("error", "stop_at 包含无效元素。");
                }
                String raw = elem.getAsString().strip();
                if (raw.startsWith("#")) {
                    stopAt.add(raw);
                } else {
                    Identifier id = Identifier.tryParse(raw);
                    if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
                        return Map.of("error", "stop_at 包含未知物品 ID：" + raw);
                    }
                    stopAt.add(id.toString());
                }
            }
        }

        return index(server.getRecipeManager()).thenApplyAsync(idx ->
            KikoRecipeBom.calculateMaterials(targets, maxDepth, stopAt, includeSmelting, idx.materials));
    }

    /**
     * 清空已缓存的服务端配方索引（数据包重载或关服时调用）。
     */
    public static void clearIndex() {
        if (capture != null) capture.cancel(false);
        capture = null;
        cachedIndex = null;
        indexedManager = null;
    }

    private static CompletableFuture<Index> index(RecipeManager manager) {
        if (manager == indexedManager && cachedIndex != null && !cachedIndex.isCompletedExceptionally()) return cachedIndex;
        clearIndex();
        indexedManager = manager;
        var recipes = manager.getRecipes().iterator();
        var views = new ArrayList<Logic.RecipeView>();
        capture = WorldReadQueue.submit(() -> {
            // 模组配方在构造显示描述时可能读取主线程注册表或标签，因此经由 WorldReadQueue 分片采集
            if (recipes.hasNext()) appendViews(views, recipes.next());
            return recipes.hasNext() ? null : views;
        });
        cachedIndex = capture.thenApplyAsync(Index::new);
        return cachedIndex;
    }

    private static final class Index {
        final Map<String, List<Logic.RecipeView>> results = new HashMap<>();
        final Map<String, List<Logic.RecipeView>> ingredients = new HashMap<>();
        final Map<String, List<Logic.RecipeView>> materials;

        Index(List<Logic.RecipeView> views) {
            materials = KikoRecipeBom.materialIndex(views);
            views.stream().sorted(Logic.DISPLAY_ORDER).forEach(view -> {
                if (view.resultItem() != null) {
                    results.computeIfAbsent(view.resultItem(), k -> new ArrayList<>()).add(view);
                }
                var ids = new HashSet<>(view.matchedIngredientIds());
                ids.addAll(view.materials().keySet());
                for (String id : ids) ingredients.computeIfAbsent(id, k -> new ArrayList<>()).add(view);
            });
        }
    }

    public static List<Logic.RecipeView> extractAllViews(Collection<RecipeHolder<?>> holders) {
        var views = new ArrayList<Logic.RecipeView>(holders.size());
        for (var holder : holders) appendViews(views, holder);
        return views;
    }

    private static void appendViews(List<Logic.RecipeView> views, RecipeHolder<?> holder) {
        try {
            views.addAll(extractViews(holder));
        } catch (RuntimeException invalid) {
            LOG.warn("解析服务端配方 {} 失败，已跳过", holder.id().identifier(), invalid);
        }
    }

    /**
     * 将单个 {@link RecipeHolder} 转换为一条或多条统一的 {@link Logic.RecipeView} 视图。
     */
    public static List<Logic.RecipeView> extractViews(RecipeHolder<?> holder) {
        String id = holder.id().identifier().toString();
        Recipe<?> recipe = holder.value();
        String category = categoryOf(recipe.getType());

        if (recipe instanceof BrewingRecipe brewing) {
            return List.of(extractBrewingView(id, brewing));
        }

        List<RecipeDisplay> displays = recipe.display();
        Set<String> placementIds = new HashSet<>();
        if (!recipe.placementInfo().isImpossibleToPlace()) {
            for (Ingredient ing : recipe.placementInfo().ingredients()) {
                ing.items().forEach(h -> placementIds.add(h.getRegisteredName()));
            }
        }

        if (displays.isEmpty() || recipe instanceof CustomRecipe) {
            var extra = new LinkedHashMap<String, Object>();
            extra.put("special_dynamic", true);
            extra.put("note", "此配方为特殊动态配方（如烟花/染色/地图扩展/旗帜复制），具体规则可配合 mcw_wiki 查询。");
            String guessedResult = guessResultFromRecipeId(holder.id().identifier());
            return List.of(new Logic.RecipeView(
                id, category, category.equals("crafting") ? "crafting_special" : category + "_special",
                defaultStation(category), guessedResult, 1, null, 0, 0, List.of(), Map.of(),
                Map.of(), Set.copyOf(placementIds), extra));
        }

        var out = new ArrayList<Logic.RecipeView>(displays.size());
        for (RecipeDisplay display : displays) {
            Logic.RecipeView view = convertDisplay(id, category, display, placementIds);
            if (view != null) out.add(view);
        }
        return out;
    }

    private static Logic.RecipeView convertDisplay(String id, String category, RecipeDisplay display,
                                                   Set<String> extraMatchedIds) {
        var matchedIds = new HashSet<>(extraMatchedIds);
        var remainders = new ArrayList<String>();
        var extra = new LinkedHashMap<String, Object>();

        SlotResult res = extractResult(display.result());
        String station = describeSlot(display.craftingStation(), null, null);
        if (station == null) station = defaultStation(category);

        if (display instanceof ShapedCraftingRecipeDisplay shaped) {
            var cellLabels = new ArrayList<String>(shaped.ingredients().size());
            for (SlotDisplay slot : shaped.ingredients()) {
                cellLabels.add(describeSlot(slot, matchedIds, remainders));
            }
            var grid = Logic.buildShapedPattern(shaped.width(), shaped.height(), cellLabels);
            if (!remainders.isEmpty()) extra.put("remainders", remainders);
            return new Logic.RecipeView(
                id, "crafting", "crafting_shaped", station, res.item(), res.count(), res.detail(),
                shaped.width(), shaped.height(), grid.pattern(), grid.key(), grid.materials(),
                Set.copyOf(matchedIds), extra);
        }

        if (display instanceof ShapelessCraftingRecipeDisplay shapeless) {
            var materials = new TreeMap<String, Integer>();
            for (SlotDisplay slot : shapeless.ingredients()) {
                String label = describeSlot(slot, matchedIds, remainders);
                if (label != null) materials.merge(label, 1, Integer::sum);
            }
            if (!remainders.isEmpty()) extra.put("remainders", remainders);
            return new Logic.RecipeView(
                id, "crafting", "crafting_shapeless", station, res.item(), res.count(), res.detail(),
                0, 0, List.of(), Map.of(), materials, Set.copyOf(matchedIds), extra);
        }

        if (display instanceof FurnaceRecipeDisplay furnace) {
            var materials = new TreeMap<String, Integer>();
            String input = describeSlot(furnace.ingredient(), matchedIds, remainders);
            if (input != null) materials.put(input, 1);
            extra.put("duration_ticks", furnace.duration());
            if (furnace.experience() > 0.0F) extra.put("experience", Math.round(furnace.experience() * 100.0) / 100.0);
            if (!remainders.isEmpty()) extra.put("remainders", remainders);
            return new Logic.RecipeView(
                id, category, category, station, res.item(), res.count(), res.detail(),
                0, 0, List.of(), Map.of(), materials, Set.copyOf(matchedIds), extra);
        }

        if (display instanceof StonecutterRecipeDisplay stonecutter) {
            var materials = new TreeMap<String, Integer>();
            String input = describeSlot(stonecutter.input(), matchedIds, remainders);
            if (input != null) materials.put(input, 1);
            return new Logic.RecipeView(
                id, "stonecutting", "stonecutting", station, res.item(), res.count(), res.detail(),
                0, 0, List.of(), Map.of(), materials, Set.copyOf(matchedIds), extra);
        }

        if (display instanceof SmithingRecipeDisplay smithing) {
            var materials = new TreeMap<String, Integer>();
            String tmpl = describeSlot(smithing.template(), matchedIds, remainders);
            String base = describeSlot(smithing.base(), matchedIds, remainders);
            String add = describeSlot(smithing.addition(), matchedIds, remainders);
            if (tmpl != null) {
                extra.put("template", tmpl);
                materials.merge(tmpl, 1, Integer::sum);
            }
            if (base != null) {
                extra.put("base", base);
                materials.merge(base, 1, Integer::sum);
            }
            if (add != null) {
                extra.put("addition", add);
                materials.merge(add, 1, Integer::sum);
            }
            return new Logic.RecipeView(
                id, "smithing", "smithing", station, res.item(), res.count(), res.detail(),
                0, 0, List.of(), Map.of(), materials, Set.copyOf(matchedIds), extra);
        }

        return null;
    }

    private static Logic.RecipeView extractBrewingView(String id, BrewingRecipe brewing) {
        var matchedIds = new HashSet<String>();
        var materials = new TreeMap<String, Integer>();
        var extra = new LinkedHashMap<String, Object>();

        String baseLabel = describePotionIngredient(brewing.getInput(), matchedIds);
        String reagentLabel = describePotionIngredient(brewing.getReagent(), matchedIds);
        if (baseLabel != null) {
            extra.put("base_potion", baseLabel);
            materials.merge(baseLabel, 1, Integer::sum);
        }
        if (reagentLabel != null) {
            extra.put("reagent", reagentLabel);
            materials.merge(reagentLabel, 1, Integer::sum);
        }

        ItemStackTemplate output = brewing.getOutput();
        String resultItem = output.item().getRegisteredName();
        String resultDetail = extractPotionDetail(output);
        return new Logic.RecipeView(
            id, "brewing", "brewing", "minecraft:brewing_stand", resultItem, Math.max(1, output.count()),
            resultDetail, 0, 0, List.of(), Map.of(), materials, Set.copyOf(matchedIds), extra);
    }

    private static String describePotionIngredient(PotionIngredient pi, Set<String> matchedIds) {
        String base = describeSlot(pi.ingredient().display(), matchedIds, null);
        if (base == null) return null;
        var potionsPred = pi.potions();
        if (potionsPred.isPresent() && potionsPred.get().potions().isPresent()) {
            var set = potionsPred.get().potions().get();
            var names = set.stream().map(Holder::getRegisteredName).limit(4).toList();
            if (!names.isEmpty()) {
                return base + "[" + String.join("|", names) + (set.size() > 4 ? "|..." : "") + "]";
            }
        }
        return base;
    }

    private static String extractPotionDetail(ItemStackTemplate template) {
        var potionContents = template.get(DataComponents.POTION_CONTENTS);
        if (potionContents != null && potionContents.potion().isPresent()) {
            return potionContents.potion().get().getRegisteredName();
        }
        return null;
    }

    private record SlotResult(String item, int count, String detail) {}

    private static SlotResult extractResult(SlotDisplay slot) {
        if (slot instanceof SlotDisplay.ItemStackSlotDisplay stackDisplay) {
            ItemStackTemplate tmpl = stackDisplay.stack();
            return new SlotResult(tmpl.item().getRegisteredName(), Math.max(1, tmpl.count()), extractPotionDetail(tmpl));
        }
        if (slot instanceof SlotDisplay.ItemSlotDisplay itemDisplay) {
            return new SlotResult(itemDisplay.item().getRegisteredName(), 1, null);
        }
        if (slot instanceof SlotDisplay.WithRemainder withRemainder) {
            return extractResult(withRemainder.input());
        }
        if (slot instanceof SlotDisplay.OnlyWithComponent onlyWithComponent) {
            return extractResult(onlyWithComponent.source());
        }
        if (slot instanceof SlotDisplay.WithAnyPotion withAnyPotion) {
            return extractResult(withAnyPotion.display());
        }
        if (slot instanceof SlotDisplay.DyedSlotDemo dyed) {
            SlotResult target = extractResult(dyed.target());
            return new SlotResult(target.item(), target.count(), "dyed");
        }
        if (slot instanceof SlotDisplay.SmithingTrimDemoSlotDisplay trim) {
            SlotResult base = extractResult(trim.base());
            return new SlotResult(base.item(), base.count(), "trim:" + trim.pattern().getRegisteredName());
        }
        if (slot instanceof SlotDisplay.Composite composite && !composite.contents().isEmpty()) {
            return extractResult(composite.contents().getFirst());
        }
        String label = describeSlot(slot, null, null);
        return new SlotResult(label, 1, null);
    }

    private static String describeSlot(SlotDisplay slot, Set<String> matchedIds, List<String> remainders) {
        if (slot == null || slot instanceof SlotDisplay.Empty) return null;
        if (slot instanceof SlotDisplay.ItemSlotDisplay item) {
            String name = item.item().getRegisteredName();
            if (matchedIds != null) matchedIds.add(name);
            return name;
        }
        if (slot instanceof SlotDisplay.ItemStackSlotDisplay stack) {
            String name = stack.stack().item().getRegisteredName();
            if (matchedIds != null) matchedIds.add(name);
            return name;
        }
        if (slot instanceof SlotDisplay.TagSlotDisplay tag) {
            if (matchedIds != null) {
                tag.tag().stream().forEach(h -> matchedIds.add(h.getRegisteredName()));
            }
            var keyOpt = tag.tag().unwrapKey();
            if (keyOpt.isPresent()) return "#" + keyOpt.get().location();
            var items = tag.tag().stream().map(Holder::getRegisteredName).limit(6).toList();
            return items.isEmpty() ? null : String.join(" | ", items);
        }
        if (slot instanceof SlotDisplay.WithRemainder wr) {
            String rem = describeSlot(wr.remainder(), null, null);
            if (remainders != null && rem != null) remainders.add(rem);
            return describeSlot(wr.input(), matchedIds, remainders);
        }
        if (slot instanceof SlotDisplay.OnlyWithComponent owc) {
            return describeSlot(owc.source(), matchedIds, remainders);
        }
        if (slot instanceof SlotDisplay.WithAnyPotion wap) {
            return describeSlot(wap.display(), matchedIds, remainders);
        }
        if (slot instanceof SlotDisplay.DyedSlotDemo dyed) {
            return describeSlot(dyed.target(), matchedIds, remainders);
        }
        if (slot instanceof SlotDisplay.SmithingTrimDemoSlotDisplay trim) {
            return describeSlot(trim.base(), matchedIds, remainders);
        }
        if (slot instanceof SlotDisplay.Composite composite) {
            var distinct = new LinkedHashSet<String>();
            for (SlotDisplay child : composite.contents()) {
                String label = describeSlot(child, matchedIds, remainders);
                if (label != null) distinct.add(label);
            }
            if (distinct.isEmpty()) return null;
            if (distinct.size() == 1) return distinct.iterator().next();
            var preview = distinct.stream().limit(6).toList();
            return String.join(" | ", preview) + (distinct.size() > 6 ? " | ...(" + distinct.size() + "种)" : "");
        }
        if (slot instanceof SlotDisplay.AnyFuel) return "#fuel";
        var typeKey = BuiltInRegistries.SLOT_DISPLAY.getKey(slot.type());
        return typeKey == null ? "unknown" : typeKey.toString();
    }

    private static String categoryOf(RecipeType<?> type) {
        if (type == RecipeType.CRAFTING) return "crafting";
        if (type == RecipeType.SMELTING) return "smelting";
        if (type == RecipeType.BLASTING) return "blasting";
        if (type == RecipeType.SMOKING) return "smoking";
        if (type == RecipeType.CAMPFIRE_COOKING) return "campfire";
        if (type == RecipeType.STONECUTTING) return "stonecutting";
        if (type == RecipeType.SMITHING) return "smithing";
        if (type == RecipeType.BREWING) return "brewing";
        var key = BuiltInRegistries.RECIPE_TYPE.getKey(type);
        return key == null ? "other" : key.getPath();
    }

    private static String defaultStation(String category) {
        return switch (category) {
            case "crafting" -> "minecraft:crafting_table";
            case "smelting" -> "minecraft:furnace";
            case "blasting" -> "minecraft:blast_furnace";
            case "smoking" -> "minecraft:smoker";
            case "campfire" -> "minecraft:campfire";
            case "stonecutting" -> "minecraft:stonecutter";
            case "smithing" -> "minecraft:smithing_table";
            case "brewing" -> "minecraft:brewing_stand";
            default -> "unknown";
        };
    }

    private static String guessResultFromRecipeId(Identifier recipeId) {
        return BuiltInRegistries.ITEM.containsKey(recipeId) ? recipeId.toString() : null;
    }

    private static boolean isValidRecipeType(String type) {
        return switch (type) {
            case "all", "crafting", "smelting", "blasting", "smoking", "campfire",
                 "stonecutting", "smithing", "brewing" -> true;
            default -> false;
        };
    }

    /**
     * 配方图案构造、分页检索与 BOM 折算门面逻辑。
     */
    public static final class Logic {
        private Logic() {}

        public record ShapedGrid(List<String> pattern, Map<String, String> key, Map<String, Integer> materials) {}

        public record BomTarget(String item, int count) {}

        public record RecipeView(String id, String category, String subType, String station,
                                 String resultItem, int resultCount, String resultDetail,
                                 int width, int height, List<String> pattern, Map<String, String> key,
                                 Map<String, Integer> materials, Set<String> matchedIngredientIds,
                                 Map<String, Object> extra) {
            public Map<String, Object> toMap() {
                var row = new LinkedHashMap<String, Object>();
                row.put("id", id);
                row.put("type", subType);
                row.put("station", station);
                if (resultItem != null) {
                    var res = new LinkedHashMap<String, Object>();
                    res.put("item", resultItem);
                    res.put("count", resultCount);
                    if (resultDetail != null) res.put("detail", resultDetail);
                    row.put("result", res);
                }
                if (!pattern.isEmpty()) {
                    row.put("size", List.of(width, height));
                    row.put("pattern", pattern);
                    row.put("key", key);
                }
                if (!materials.isEmpty()) {
                    row.put("materials", materials);
                }
                if (extra != null && !extra.isEmpty()) {
                    row.putAll(extra);
                }
                return row;
            }
        }

        static final Comparator<RecipeView> DISPLAY_ORDER =
            Comparator.comparingInt((RecipeView v) -> categoryRank(v.category())).thenComparing(RecipeView::id);

        /**
         * 将有序合成网格槽位标签压缩为字符图案（{@code A..I}）、图例映射与材料计数表。
         */
        public static ShapedGrid buildShapedPattern(int width, int height, List<String> cellLabels) {
            var symbolByLabel = new LinkedHashMap<String, Character>();
            var key = new LinkedHashMap<String, String>();
            var materials = new TreeMap<String, Integer>();
            var pattern = new ArrayList<String>(height);

            for (int r = 0; r < height; r++) {
                var line = new StringBuilder(width);
                for (int c = 0; c < width; c++) {
                    int idx = r * width + c;
                    String label = idx < cellLabels.size() ? cellLabels.get(idx) : null;
                    if (label == null || label.isEmpty()) {
                        line.append(' ');
                    } else {
                        Character sym = symbolByLabel.get(label);
                        if (sym == null) {
                            sym = SYMBOLS.charAt(Math.min(symbolByLabel.size(), SYMBOLS.length() - 1));
                            symbolByLabel.put(label, sym);
                            key.put(sym.toString(), label);
                        }
                        line.append(sym.charValue());
                        materials.merge(label, 1, Integer::sum);
                    }
                }
                pattern.add(line.toString());
            }
            return new ShapedGrid(List.copyOf(pattern), key, materials);
        }

        public static Map<String, Object> query(String mode, String queryId, String recipeType,
                                                int offset, int limit, int maxChars, List<RecipeView> allViews) {
            var matched = new ArrayList<RecipeView>();
            for (RecipeView view : allViews) {
                boolean hit = switch (mode) {
                    case "by_id" -> view.id().equals(queryId);
                    case "by_result" -> queryId.equals(view.resultItem());
                    case "by_ingredient" -> view.matchedIngredientIds().contains(queryId)
                        || view.materials().containsKey(queryId);
                    default -> false;
                };
                if (hit) matched.add(view);
            }

            matched.sort(DISPLAY_ORDER);
            return page(mode, queryId, recipeType, offset, limit, maxChars, matched);
        }

        static Map<String, Object> page(String mode, String queryId, String recipeType,
                                        int offset, int limit, int maxChars, List<RecipeView> candidates) {
            var matched = "all".equals(recipeType) ? candidates
                : candidates.stream().filter(v -> recipeType.equals(v.category())).toList();

            var included = new ArrayList<Map<String, Object>>();
            int approxChars = 200;
            boolean truncated = false;
            int start = Math.min(offset, matched.size());
            for (int i = start; i < matched.size(); i++) {
                if (included.size() >= limit) {
                    truncated = true;
                    break;
                }
                var map = matched.get(i).toMap();
                int rowChars = OpenAi.JSON.toJson(map).length() + 2;
                if (!included.isEmpty() && approxChars + rowChars > maxChars) {
                    truncated = true;
                    break;
                }
                included.add(map);
                approxChars += rowChars;
            }

            var out = new LinkedHashMap<String, Object>();
            out.put("mode", mode);
            out.put("query", queryId);
            out.put("recipe_type", recipeType);
            out.put("total_matched", matched.size());
            out.put("offset", offset);
            out.put("returned", included.size());
            if (truncated) out.put("truncated", true);
            out.put("recipes", included);
            return out;
        }

        private static int categoryRank(String category) {
            return switch (category) {
                case "crafting" -> 0;
                case "stonecutting" -> 1;
                case "smelting" -> 2;
                case "blasting" -> 3;
                case "smoking" -> 4;
                case "campfire" -> 5;
                case "smithing" -> 6;
                case "brewing" -> 7;
                default -> 8;
            };
        }

        public static Map<String, Object> calculateMaterials(List<BomTarget> targets, int maxDepth, Set<String> stopAt,
                                                             boolean includeSmelting, List<RecipeView> allViews) {
            return KikoRecipeBom.calculateMaterials(targets, maxDepth, stopAt, includeSmelting, KikoRecipeBom.materialIndex(allViews));
        }
    }
}
