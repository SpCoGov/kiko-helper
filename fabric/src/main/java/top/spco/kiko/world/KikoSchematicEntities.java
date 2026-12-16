package top.spco.kiko.world;

import com.google.gson.JsonObject;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.world.KikoSchematics.Placement;
import top.spco.kiko.world.KikoSchematics.Region;
import top.spco.kiko.world.KikoSchematics.Transform;
import top.spco.kiko.world.KikoSchematics.Unavailable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/** 只解析保存的实体记录，不在世界中实例化实体。 */
final class KikoSchematicEntities {
    private KikoSchematicEntities() {}

    private static final List<String> FIELDS = List.of("CustomName", "NoAI", "Silent", "Invisible", "NoGravity",
        "Small", "Marker", "ShowArms", "NoBasePlate", "Pose", "Fixed", "Item", "ItemRotation", "equipment",
        "ArmorItems", "HandItems", "VillagerData", "Offers", "variant", "Color", "Sheared", "Sitting", "Size",
        "item", "block_state", "text", "transformation");

    record Entry(String type, Vec3 position, Double yaw, Double pitch, Direction facing, CompoundTag data, String region) {
        Map<String, Object> describe() {
            var row = new LinkedHashMap<String, Object>();
            row.put("type", type);
            row.put("position", List.of(position.x, position.y, position.z));
            if (region != null) row.put("subregion", region);
            if (yaw != null) row.put("yaw", yaw);
            if (pitch != null) row.put("pitch", pitch);
            if (facing != null) row.put("facing", facing.getSerializedName());
            if (!data.isEmpty()) row.put("data", KikoBlockData.Logic.sanitizeGenericNbt(data, 1800));
            return row;
        }
    }

    static Map<String, Object> read(JsonObject args, CompoundTag root, Placement placement) throws InterruptedException {
        var regions = KikoSchematics.regions(root, placement.root(), placement.regions());
        var selection = KikoSchematicLayers.parse(args, regions);
        int offset = KikoWorldJson.intArg(args, "offset", 0);
        int limit = KikoWorldJson.intArg(args, "limit", 32);
        var filter = new HashSet<String>();
        if (args.has("filter_types")) {
            for (var value : args.getAsJsonArray("filter_types")) {
                var id = Identifier.tryParse(value.getAsString());
                if (id == null) throw new Unavailable("filter_types 含无效的实体 ID。");
                filter.add(id.toString());
            }
        }
        var counts = new TreeMap<String, Integer>();
        var rows = new ArrayList<Map<String, Object>>();
        int[] total = {0};
        int missing = visit(regions, selection, root.getIntOr("MinecraftDataVersion", 0), entry -> {
            if (!filter.isEmpty() && !filter.contains(entry.type)) return;
            counts.merge(entry.type, 1, Integer::sum);
            if (total[0]++ < offset || rows.size() >= limit) return;
            var row = entry.describe();
            row.put("layer", selection.index(BlockPos.containing(entry.position)));
            rows.add(row);
        });
        var result = selection.summary();
        result.put("regions_without_entity_list", missing);
        result.put("total_matched", total[0]);
        result.put("counts", counts);
        result.put("entities", rows);
        result.put("offset", offset);
        if (offset + rows.size() < total[0]) result.put("next_offset", offset + rows.size());
        return result;
    }

    static int visit(List<Region> regions, KikoSchematicLayers selection, int version, Consumer<Entry> sink)
        throws InterruptedException {
        int missing = 0;
        for (var region : regions) {
            if (selection.slices(region.placed().bounds()).isEmpty()) continue;
            if (!region.data().contains("Entities")) {
                missing++;
                continue;
            }
            var list = region.data().getList("Entities").orElseThrow(KikoSchematicEntities::invalid);
            for (int i = 0; i < list.size(); i++) {
                if (Thread.interrupted()) throw new InterruptedException();
                var tag = list.getCompound(i).orElseThrow(KikoSchematicEntities::invalid);
                var entry = parse(tag, region, version);
                if (selection.contains(BlockPos.containing(entry.position))) sink.accept(entry);
            }
        }
        return missing;
    }

    private static Unavailable invalid() {
        return new Unavailable("图纸的实体记录、坐标或朝向无效。");
    }

    private static double number(ListTag list, int index) {
        if (index >= list.size() || !(list.get(index) instanceof NumericTag n) || !Double.isFinite(n.doubleValue())) {
            throw invalid();
        }
        return n.doubleValue();
    }

    private static Entry parse(CompoundTag source, Region region, int version) {
        var tag = source.getCompound("EntityData").orElse(source);
        int current = SharedConstants.getCurrentVersion().dataVersion().version();
        if (version > 0 && version < current) {
            var fixed = DataFixers.getDataFixer().update(References.ENTITY, new Dynamic<>(NbtOps.INSTANCE, tag.copy()), version, current);
            if (!(fixed.getValue() instanceof CompoundTag updated)) throw invalid();
            tag = updated;
        }
        var id = Identifier.tryParse(tag.getStringOr("id", ""));
        if (id == null || id.getPath().isEmpty()) throw invalid();
        var pos = tag.getList("Pos").or(() -> source.getList("Pos")).orElseThrow(KikoSchematicEntities::invalid);
        if (pos.size() != 3) throw invalid();
        var point = new Vec3(number(pos, 0), number(pos, 1), number(pos, 2));
        Double yaw = null, pitch = null;
        if (tag.contains("Rotation")) {
            var rotation = tag.getList("Rotation").orElseThrow(KikoSchematicEntities::invalid);
            if (rotation.size() != 2) throw invalid();
            yaw = number(rotation, 0);
            pitch = number(rotation, 1);
        }
        Direction facing = null;
        if (id.getPath().endsWith("item_frame") || id.getPath().equals("painting")) {
            var field = tag.contains("Facing") ? "Facing" : "facing";
            if (tag.get(field) instanceof NumericTag n) {
                // 画用水平四方向编号，物品展示框用包含上、下的六方向编号。
                facing = id.getPath().equals("painting") ? Direction.from2DDataValue(n.intValue())
                    : Direction.from3DDataValue(n.intValue());
            } else if (tag.contains(field)) {
                facing = Direction.byName(tag.getStringOr(field, ""));
            }
        }
        // 实体相对于有方向的第一角，连续坐标绕格子中心旋转。负尺寸也不额外偏移 first。
        var placed = region.placed();
        for (Transform t : List.of(placed.root(), placed.sub())) {
            point = StructureTemplate.transform(point, t.mirror(), t.rotation(), BlockPos.ZERO);
            if (facing != null) facing = t.rotation().rotate(t.mirror().mirror(facing));
            if (yaw != null) {
                double reflected = switch (t.mirror()) {
                    case FRONT_BACK -> -yaw;
                    case LEFT_RIGHT -> 180 - yaw;
                    default -> yaw;
                };
                yaw = Mth.wrapDegrees(reflected + switch (t.rotation()) {
                    case CLOCKWISE_90 -> 90;
                    case COUNTERCLOCKWISE_90 -> -90;
                    case CLOCKWISE_180 -> 180;
                    default -> 0;
                });
            }
        }
        point = point.add(Vec3.atLowerCornerOf(placed.anchor()));
        if (Math.abs(point.x) > Integer.MAX_VALUE || Math.abs(point.y) > Integer.MAX_VALUE
            || Math.abs(point.z) > Integer.MAX_VALUE) throw invalid();
        return new Entry(id.toString(), point, yaw, pitch, facing, details(tag), region.name());
    }

    static Entry snapshot(Entity entity) {
        var out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.level().registryAccess());
        entity.saveWithoutId(out);
        return new Entry(EntityType.getKey(entity.getType()).toString(), entity.position(),
            (double) entity.getYRot(), (double) entity.getXRot(),
            entity instanceof HangingEntity hanging ? hanging.getDirection() : null, details(out.buildResult()), null);
    }

    // 只选取可读字段，不返回 UUID、命令、锁或战利品表。乘客跟随载具，不把保存的乘客绝对坐标当成投影坐标。
    private static CompoundTag details(CompoundTag tag) {
        var data = new CompoundTag();
        for (String key : FIELDS) if (tag.contains(key)) data.put(key, tag.get(key));
        if (tag.contains("LootTable") || tag.contains("lock") || tag.contains("Lock")) {
            data.putBoolean("inventory_protected", true);
        } else {
            for (String key : List.of("Items", "Inventory")) if (tag.contains(key)) data.put(key, tag.get(key));
        }
        tag.getList("Passengers").ifPresent(passengers -> {
            var types = new ListTag();
            for (int i = 0; i < passengers.size(); i++) {
                var passenger = passengers.getCompound(i).orElseThrow(KikoSchematicEntities::invalid);
                types.add(StringTag.valueOf(passenger.getStringOr("id", "?")));
            }
            if (!types.isEmpty()) data.put("passenger_types", types);
        });
        return data;
    }
}
