package top.spco.kiko.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 多层级合成材料清单（BOM）递归折算引擎：
 * 自动跨目标复用整批冗余余料、拦截矿物块与粒可逆压缩自环（如铁锭与铁块/铁粒互转），并使用饱和整数算术防止数量溢出。
 */
final class KikoRecipeBom {
    private KikoRecipeBom() {}

    private static final class StepAccum {
        final KikoRecipes.Logic.RecipeView recipe;
        final int alternatives;
        int crafts;

        StepAccum(KikoRecipes.Logic.RecipeView recipe, int alternatives) {
            this.recipe = recipe;
            this.alternatives = alternatives;
        }
    }

    /**
     * 按产物物品 ID 构建可用于递归折算的工作台与熔炉烧炼配方索引。
     */
    static Map<String, List<KikoRecipes.Logic.RecipeView>> materialIndex(List<KikoRecipes.Logic.RecipeView> allViews) {
        var byResult = new HashMap<String, List<KikoRecipes.Logic.RecipeView>>();
        for (KikoRecipes.Logic.RecipeView view : allViews) {
            if (view.resultItem() == null || view.materials().isEmpty()) continue;
            boolean usable = view.category().equals("crafting")
                && !view.subType().equals("crafting_special")
                || view.category().equals("smelting");
            if (!usable) continue;
            byResult.computeIfAbsent(view.resultItem(), k -> new ArrayList<>()).add(view);
        }
        return byResult;
    }

    /**
     * 计算一组目标物品在给定展开深度与终止集合下的底层原材料总计、合成步骤与批次余料。
     */
    static Map<String, Object> calculateMaterials(List<KikoRecipes.Logic.BomTarget> targets, int maxDepth, Set<String> stopAt,
                                                  boolean includeSmelting,
                                                  Map<String, List<KikoRecipes.Logic.RecipeView>> byResult) {
        var rawMaterials = new TreeMap<String, Integer>();
        var leftovers = new TreeMap<String, Integer>();
        var stepsByRecipe = new LinkedHashMap<String, StepAccum>();
        var unexpanded = new LinkedHashSet<String>();
        var visiting = new HashSet<String>();

        for (KikoRecipes.Logic.BomTarget target : targets) {
            expandItem(target.item(), target.count(), 0, maxDepth, stopAt, includeSmelting,
                byResult, rawMaterials, leftovers, stepsByRecipe, unexpanded, visiting);
        }

        var steps = new ArrayList<Map<String, Object>>(stepsByRecipe.size());
        for (StepAccum acc : stepsByRecipe.values()) {
            var row = new LinkedHashMap<String, Object>();
            row.put("recipe_id", acc.recipe.id());
            row.put("type", acc.recipe.subType());
            row.put("output_item", acc.recipe.resultItem());
            row.put("crafts", acc.crafts);
            row.put("produced", satInt((long) acc.crafts * acc.recipe.resultCount()));
            var scaledInputs = new TreeMap<String, Integer>();
            acc.recipe.materials().forEach((mat, cnt) -> scaledInputs.put(mat, satInt((long) cnt * acc.crafts)));
            row.put("inputs", scaledInputs);
            if (acc.alternatives > 1) row.put("alternative_recipes_count", acc.alternatives);
            steps.add(row);
        }

        var targetList = new ArrayList<Map<String, Object>>(targets.size());
        for (KikoRecipes.Logic.BomTarget t : targets) {
            targetList.add(Map.of("item", t.item(), "count", t.count()));
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("targets", targetList);
        out.put("max_depth", maxDepth);
        out.put("include_smelting", includeSmelting);
        out.put("raw_materials", rawMaterials);
        if (!leftovers.isEmpty()) out.put("leftovers", leftovers);
        out.put("steps", steps);
        if (!unexpanded.isEmpty()) out.put("unexpanded", List.copyOf(unexpanded));
        return out;
    }

    private static int satInt(long value) {
        return Math.clamp(value, 0, Integer.MAX_VALUE);
    }

    private static int satAdd(int a, int b) {
        return Math.clamp((long) a + b, 0, Integer.MAX_VALUE);
    }

    private static void expandItem(String item, int count, int depth, int maxDepth, Set<String> stopAt,
                                   boolean includeSmelting, Map<String, List<KikoRecipes.Logic.RecipeView>> byResult,
                                   Map<String, Integer> rawMaterials, Map<String, Integer> leftovers,
                                   Map<String, StepAccum> stepsByRecipe, Set<String> unexpanded,
                                   Set<String> visiting) {
        if (count <= 0) return;

        // 优先抵扣前序批次取整产生的同种中间产物余料
        int availLeftover = leftovers.getOrDefault(item, 0);
        if (availLeftover > 0) {
            int used = Math.min(availLeftover, count);
            count -= used;
            if (availLeftover == used) leftovers.remove(item);
            else leftovers.put(item, availLeftover - used);
            if (count == 0) return;
        }

        if (item.startsWith("#") || item.contains(" | ") || depth >= maxDepth || stopAt.contains(item) || visiting.contains(item)) {
            rawMaterials.merge(item, count, KikoRecipeBom::satAdd);
            if (depth >= maxDepth && byResult.containsKey(item)) unexpanded.add(item);
            return;
        }

        List<KikoRecipes.Logic.RecipeView> candidates = selectCandidateRecipes(item, byResult, visiting, includeSmelting);
        if (candidates.isEmpty()) {
            rawMaterials.merge(item, count, KikoRecipeBom::satAdd);
            return;
        }

        KikoRecipes.Logic.RecipeView chosen = candidates.getFirst();
        int perCraft = Math.max(1, chosen.resultCount());
        int crafts = satInt(((long) count + perCraft - 1) / perCraft);
        long produced = (long) crafts * perCraft;
        if (produced > count) {
            leftovers.merge(item, satInt(produced - count), KikoRecipeBom::satAdd);
        }

        visiting.add(item);
        try {
            for (var entry : chosen.materials().entrySet()) {
                expandItem(entry.getKey(), satInt((long) entry.getValue() * crafts), depth + 1, maxDepth, stopAt,
                    includeSmelting, byResult, rawMaterials, leftovers, stepsByRecipe, unexpanded, visiting);
            }
        } finally {
            visiting.remove(item);
        }

        StepAccum acc = stepsByRecipe.computeIfAbsent(chosen.id(), k -> new StepAccum(chosen, candidates.size()));
        acc.crafts = satAdd(acc.crafts, crafts);
    }

    private static List<KikoRecipes.Logic.RecipeView> selectCandidateRecipes(
        String item,
        Map<String, List<KikoRecipes.Logic.RecipeView>> byResult,
        Set<String> visiting,
        boolean includeSmelting
    ) {
        List<KikoRecipes.Logic.RecipeView> raw = byResult.get(item);
        if (raw == null || raw.isEmpty()) return List.of();

        var valid = new ArrayList<KikoRecipes.Logic.RecipeView>();
        for (KikoRecipes.Logic.RecipeView r : raw) {
            if (r.category().equals("smelting") && !includeSmelting) continue;
            boolean cyclic = false;
            for (String mat : r.materials().keySet()) {
                if (mat.equals(item) || visiting.contains(mat)) {
                    cyclic = true;
                    break;
                }
            }
            if (cyclic) continue;
            // 排除矿物块与锭/粒等 1:N 与 N:1 双向无损互转存储配方（如铁块 <-> 9 铁锭、铁锭 <-> 9 铁粒）
            if (isReversibleCompressionLoop(item, r, byResult)) continue;
            valid.add(r);
        }
        if (valid.isEmpty()) return List.of();

        String itemPath = item.contains(":") ? item.substring(item.indexOf(':') + 1) : item;
        valid.sort(Comparator
            .comparingInt((KikoRecipes.Logic.RecipeView r) -> r.category().equals("crafting") ? 0 : 1)
            .thenComparingInt((KikoRecipes.Logic.RecipeView r) -> {
                String rPath = r.id().contains(":") ? r.id().substring(r.id().indexOf(':') + 1) : r.id();
                return rPath.equals(itemPath) ? 0 : 1;
            })
            .thenComparingInt((KikoRecipes.Logic.RecipeView r) -> r.materials().size())
            .thenComparing(KikoRecipes.Logic.RecipeView::id));
        return valid;
    }

    private static boolean isReversibleCompressionLoop(String targetItem, KikoRecipes.Logic.RecipeView recipe,
                                                       Map<String, List<KikoRecipes.Logic.RecipeView>> byResult) {
        if (!recipe.category().equals("crafting") || recipe.materials().size() != 1) return false;
        var onlyInput = recipe.materials().entrySet().iterator().next();
        String inputItem = onlyInput.getKey();
        int inputCount = onlyInput.getValue();
        int outputCount = recipe.resultCount();
        if (!((inputCount == 1 && outputCount > 1) || (inputCount > 1 && outputCount == 1))) return false;
        List<KikoRecipes.Logic.RecipeView> reverseCandidates = byResult.get(inputItem);
        if (reverseCandidates == null) return false;
        for (KikoRecipes.Logic.RecipeView rev : reverseCandidates) {
            if (!rev.category().equals("crafting") || rev.materials().size() != 1) continue;
            var revInput = rev.materials().entrySet().iterator().next();
            if (revInput.getKey().equals(targetItem)
                && revInput.getValue() == outputCount
                && rev.resultCount() == inputCount) {
                return true;
            }
        }
        return false;
    }
}
