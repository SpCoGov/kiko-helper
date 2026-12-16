package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import top.spco.kiko.world.KikoSchematicEntities.Entry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/** 在工作线程比对快照。统计始终覆盖选中范围，过滤和分页只影响返回的明细。 */
final class KikoSchematicDiff {
    private static final Set<String> DYNAMIC = Set.of("power", "powered", "lit", "triggered", "extended", "enabled",
        "occupied", "stage", "age");
    private static final Set<String> TIMERS = Set.of("output_signal", "powered", "success_count", "is_playing",
        "lit_time_remaining", "cooking_time_spent", "cooking_total_time", "BrewTime", "Fuel");
    private static final Set<String> INVENTORY = Set.of("inventory_status", "inventory_completeness", "items",
        "slots", "nested_items", "container_slots");
    private final KikoSchematicLayers selection;
    private final HolderLookup.Provider registries;
    private final int version;
    private final boolean construction;
    private final double positionTolerance, rotationTolerance;
    private final int offset, limit;
    private final Set<String> filter = new HashSet<>();
    private final Map<String, Integer> counts = new TreeMap<>();
    private final Map<String, Integer> unverified = new TreeMap<>();
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private final List<Map<String, Object>> unknown = new ArrayList<>();
    private int matched, checked, correct, inventories, expectedEntities, actualEntities;

    KikoSchematicDiff(JsonObject args, KikoSchematicLayers selection, HolderLookup.Provider registries, int version) {
        this.selection = selection;
        this.registries = registries;
        this.version = version;
        construction = "construction".equals(KikoWorldJson.stringArg(args, "mode"));
        positionTolerance = args.has("position_tolerance") ? args.get("position_tolerance").getAsDouble() : 0.1;
        rotationTolerance = args.has("rotation_tolerance") ? args.get("rotation_tolerance").getAsDouble() : 5;
        offset = KikoWorldJson.intArg(args, "offset", 0);
        limit = KikoWorldJson.intArg(args, "limit", 32);
        if (args.has("filter_errors")) for (var key : args.getAsJsonArray("filter_errors")) filter.add(key.getAsString());
    }

    void skip(String reason, int count, BlockPos pos) {
        if (count <= 0) return;
        unverified.merge(reason, count, Integer::sum);
        if (pos != null && unknown.size() < 10) {
            unknown.add(Map.of("reason", reason, "position", List.of(pos.getX(), pos.getY(), pos.getZ())));
        }
    }

    private void error(String kind, BlockPos pos, Supplier<?> expected, Supplier<?> actual) {
        counts.merge(kind, 1, Integer::sum);
        if (!filter.isEmpty() && !filter.contains(kind)) return;
        if (matched++ < offset || rows.size() >= limit) return;
        rows.add(Map.of("error", kind, "position", List.of(pos.getX(), pos.getY(), pos.getZ()),
            "layer", selection.index(pos), "expected", expected.get(), "actual", actual.get()));
    }

    void block(BlockPos pos, BlockState target, CompoundTag saved, BlockState actual, CompoundTag live) {
        if (actual == null) {
            skip("unloaded_block", 1, pos);
            return;
        }
        checked++;
        if (target.isAir() && actual.isAir()) {
            correct++;
            return;
        }
        if (!actual.is(target.getBlock())) {
            String kind = target.isAir() ? "extra_block" : actual.isAir() ? "missing_block" : "wrong_block";
            error(kind, pos, () -> KikoBlockData.blockRow(pos, target), () -> KikoBlockData.blockRow(pos, actual));
            return;
        }
        if (target == actual || (construction && state(target).equals(state(actual)))) {
            correct++;
        } else {
            error("wrong_state", pos, () -> KikoBlockData.blockRow(pos, target), () -> KikoBlockData.blockRow(pos, actual));
        }
        if (target.hasBlockEntity() && target.getBlock() instanceof EntityBlock factory) {
            var left = new ArrayList<ItemStack>();
            var right = new ArrayList<ItemStack>();
            var expected = KikoBlockData.schematicBlockEntity(pos, target, factory, saved, registries, version, left);
            var observed = KikoBlockData.schematicBlockEntity(pos, actual, factory, live, registries, 0, right);
            if (!"read".equals(expected.get("status")) || !"read".equals(observed.get("status"))) {
                String reason = !"read".equals(expected.get("status")) ? "schematic_" + expected.get("status")
                    : "world_" + observed.get("status");
                skip(reason + "_block_entity", 1, pos);
                return;
            }
            if (expected.containsKey("inventory_status")) inventory(pos, expected, observed, left, right);
            for (var data : List.of(expected, observed)) {
                data.keySet().removeAll(INVENTORY);
                if (construction) data.keySet().removeAll(TIMERS);
            }
            if (!expected.equals(observed)) error("wrong_block_entity", pos, () -> expected, () -> observed);
        }
    }

    private Map<String, Object> state(BlockState state) {
        var properties = KikoBlockData.Logic.extractBlockStateProperties(state);
        properties.keySet().removeAll(DYNAMIC);
        return properties;
    }

    private void inventory(BlockPos pos, Map<String, Object> expected, Map<String, Object> observed,
                           List<ItemStack> left, List<ItemStack> right) {
        // 客户端导出的空列表无法证明库存已同步。现场快照则直接来自服务端，允许省略空 Items。
        if (!"present".equals(expected.get("inventory_status"))) {
            skip("schematic_inventory_" + expected.get("inventory_status"), 1, pos);
            return;
        }
        if ("protected".equals(observed.get("inventory_status")) || left.size() != right.size()) {
            skip("world_inventory_unavailable", 1, pos);
            return;
        }
        inventories++;
        var different = new ArrayList<String>();
        for (int i = 0; i < left.size(); i++) {
            if (!ItemStack.matches(left.get(i), right.get(i))) different.add("slot_" + i);
        }
        if (!different.isEmpty()) {
            error("wrong_inventory", pos, () -> slots(expected, different), () -> slots(observed, different));
        }
    }

    private static Map<String, Object> slots(Map<String, Object> data, List<String> different) {
        var result = new LinkedHashMap<String, Object>();
        var slots = data.get("slots") instanceof Map<?, ?> map ? map : Map.of();
        for (var key : different) result.put(key, slots.containsKey(key) ? slots.get(key) : Map.of("empty", true));
        return result;
    }

    void entities(List<Entry> expected, List<Entry> actual) throws InterruptedException {
        expectedEntities = expected.size();
        actualEntities = actual.size();
        var ordered = actual.stream().sorted(Comparator.comparing(Entry::type)
            .thenComparingDouble(e -> e.position().x).thenComparingDouble(e -> e.position().y)
            .thenComparingDouble(e -> e.position().z)).toList();
        var used = new boolean[ordered.size()];
        var found = new boolean[expected.size()];
        // 先保留原位同类，再判断原位异类、附近移位同类，避免移位实体抢走别人的正确匹配。
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < expected.size(); i++) {
                if (Thread.interrupted()) throw new InterruptedException();
                if (found[i]) continue;
                var target = expected.get(i);
                int best = -1;
                double nearest = pass == 2 ? 16 : positionTolerance * positionTolerance;
                for (int j = 0; j < ordered.size(); j++) {
                    if (used[j]) continue;
                    var candidate = ordered.get(j);
                    boolean sameType = target.type().equals(candidate.type());
                    if (pass == 1 ? sameType : !sameType) continue;
                    double distance = target.position().distanceToSqr(candidate.position());
                    if (distance > nearest) continue;
                    if (best < 0 || distance < nearest || betterTie(target, candidate, ordered.get(best))) {
                        best = j;
                        nearest = distance;
                    }
                }
                if (best >= 0) {
                    found[i] = true;
                    used[best] = true;
                    compareEntity(target, ordered.get(best), pass);
                }
            }
        }
        for (int i = 0; i < found.length; i++) {
            var entry = expected.get(i);
            if (!found[i]) error("missing_entity", BlockPos.containing(entry.position()), entry::describe, Map::of);
        }
        for (int j = 0; j < used.length; j++) {
            var entry = ordered.get(j);
            if (!used[j]) error("extra_entity", BlockPos.containing(entry.position()), Map::of, entry::describe);
        }
    }

    private boolean betterTie(Entry target, Entry candidate, Entry previous) {
        if (rotated(target, candidate) != rotated(target, previous)) return !rotated(target, candidate);
        return target.data().equals(candidate.data()) && !target.data().equals(previous.data());
    }

    private boolean rotated(Entry target, Entry actual) {
        if (target.facing() != null) return target.facing() != actual.facing();
        return target.yaw() != null && (actual.yaw() == null || Math.abs(Mth.wrapDegrees(target.yaw() - actual.yaw())) > rotationTolerance
            || Math.abs(target.pitch() - actual.pitch()) > rotationTolerance);
    }

    private void compareEntity(Entry target, Entry actual, int pass) {
        var pos = BlockPos.containing(target.position());
        if (pass == 1) {
            error("wrong_entity_type", pos, target::describe, actual::describe);
            return;
        }
        if (pass == 2) error("wrong_entity_position", pos, target::describe, actual::describe);
        if (target.yaw() == null && target.facing() == null) skip("schematic_rotation_missing", 1, pos);
        else if (rotated(target, actual)) error("wrong_entity_rotation", pos, target::describe, actual::describe);
        if (target.data().contains("inventory_protected") || actual.data().contains("inventory_protected")) {
            skip("protected_entity_inventory", 1, pos);
        } else if (!target.data().equals(actual.data())) {
            error("wrong_entity_data", pos, target::describe, actual::describe);
        }
    }

    Map<String, Object> result() {
        var result = selection.summary();
        result.put("mode", construction ? "construction" : "strict");
        result.put("checked_blocks", checked);
        result.put("matching_block_states", correct);
        result.put("checked_inventories", inventories);
        result.put("expected_entities", expectedEntities);
        result.put("actual_entities", actualEntities);
        result.put("error_counts", counts);
        result.put("total_errors", counts.values().stream().mapToInt(Integer::intValue).sum());
        result.put("unverified_counts", unverified);
        if (!unknown.isEmpty()) result.put("unverified_examples", unknown);
        result.put("status", !counts.isEmpty() ? "different" : unverified.isEmpty() ? "match" : "incomplete");
        result.put("total_matched", matched);
        result.put("offset", offset);
        result.put("differences", rows);
        if (offset + rows.size() < matched) result.put("next_offset", offset + rows.size());
        return result;
    }
}
