package top.spco.kiko.world;

import com.google.gson.JsonArray;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 仓库定义持久化与检索管理器：基于 SQLite 维护仓库主信息、多别名、CSG 三维区域以及工作台/切石机登记坐标。
 * <p>三维扫描面体积与重叠计算拆分至 {@link KikoWarehouseGeometry}，底层 SQLite 存储与审计拆分至 {@link KikoWarehouseStore}。
 */
public final class KikoWarehouses {
    public static final int MAX_REGIONS_PER_WAREHOUSE = 16;
    public static final int MAX_BOX_SPAN = 128;
    public static final int MAX_UNION_CHUNKS = 121;
    public static final int MAX_NAME_LENGTH = 40;
    public static final int MAX_ALIASES = 32;
    public static final int MAX_DESCRIPTION_LENGTH = 256;
    public static final int MAX_CRAFTING_TABLES_PER_WAREHOUSE = 32;
    public static final int MAX_STONECUTTERS_PER_WAREHOUSE = 32;
    private static final int PAGE_SIZE = 20;

    private KikoWarehouses() {}

    /** 仓库内登记的工作台或切石机坐标。 */
    public record TablePos(int x, int y, int z) {
        public List<Integer> toList() {
            return List.of(x, y, z);
        }
    }

    /** 单个仓库区域布尔操作矩形（{@code add} 或 {@code subtract}）。 */
    public record RegionBox(String op, int x1, int y1, int z1, int x2, int y2, int z2) {
        public static RegionBox normalized(String op, int ax, int ay, int az, int bx, int by, int bz) {
            return new RegionBox(op,
                Math.min(ax, bx), Math.min(ay, by), Math.min(az, bz),
                Math.max(ax, bx), Math.max(ay, by), Math.max(az, bz));
        }

        public boolean contains(int x, int y, int z) {
            return x >= x1 && x <= x2 && y >= y1 && y <= y2 && z >= z1 && z <= z2;
        }

        public int min(int axis) {
            return switch (axis) {
                case 0 -> x1;
                case 1 -> y1;
                default -> z1;
            };
        }

        public int max(int axis) {
            return switch (axis) {
                case 0 -> x2;
                case 1 -> y2;
                default -> z2;
            };
        }

        public Map<String, Object> toMap(int index) {
            var map = new LinkedHashMap<String, Object>();
            map.put("index", index);
            map.put("op", op);
            map.put("from", List.of(x1, y1, z1));
            map.put("to", List.of(x2, y2, z2));
            return map;
        }
    }

    /** 轴对齐整数三维包围盒。 */
    public record Bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public boolean intersects(Bounds other) {
            return minX <= other.maxX && maxX >= other.minX
                && minY <= other.maxY && maxY >= other.minY
                && minZ <= other.maxZ && maxZ >= other.minZ;
        }

        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("from", List.of(minX, minY, minZ));
            map.put("to", List.of(maxX, maxY, maxZ));
            return map;
        }
    }

    /** 两个仓库之间的三维空间重叠报告。 */
    public record Overlap(String warehouseA, String warehouseB, long overlapBlocks, Bounds bounds, List<Integer> sample) {
        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("warehouse_a", warehouseA);
            map.put("warehouse_b", warehouseB);
            map.put("overlap_blocks", overlapBlocks);
            map.put("overlap_bounds", bounds.toMap());
            map.put("sample_position", sample);
            return map;
        }
    }

    /** 完整仓库实体记录。 */
    public record Warehouse(long id, String name, List<String> aliases, String dimension, String description,
                            List<RegionBox> regions, List<TablePos> craftingTables, List<TablePos> stonecutters) {
        public Warehouse(long id, String name, List<String> aliases, String dimension, String description,
                         List<RegionBox> regions) {
            this(id, name, aliases, dimension, description, regions, List.of(), List.of());
        }

        public Warehouse(long id, String name, List<String> aliases, String dimension, String description,
                         List<RegionBox> regions, List<TablePos> craftingTables) {
            this(id, name, aliases, dimension, description, regions, craftingTables, List.of());
        }

        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("name", name);
            map.put("aliases", aliases);
            map.put("dimension", dimension);
            map.put("description", description);
            Bounds bounds = boundsOf(regions);
            if (bounds != null) map.put("bounds", bounds.toMap());
            map.put("effective_blocks", effectiveBlocks(regions));
            var regionMaps = new ArrayList<Map<String, Object>>(regions.size());
            for (int i = 0; i < regions.size(); i++) regionMaps.add(regions.get(i).toMap(i));
            map.put("regions", regionMaps);
            var tableLists = new ArrayList<List<Integer>>(craftingTables.size());
            for (TablePos t : craftingTables) tableLists.add(t.toList());
            map.put("crafting_tables", tableLists);
            var stonecutterLists = new ArrayList<List<Integer>>(stonecutters.size());
            for (TablePos s : stonecutters) stonecutterLists.add(s.toList());
            map.put("stonecutters", stonecutterLists);
            return map;
        }
    }

    // ======================== 几何与解析委托方法 ========================

    public static boolean contains(List<RegionBox> regions, int x, int y, int z) {
        return KikoWarehouseGeometry.contains(regions, x, y, z);
    }

    public static Bounds boundsOf(List<RegionBox> regions) {
        return KikoWarehouseGeometry.boundsOf(regions);
    }

    public static Set<Long> coveredChunks(List<RegionBox> regions) {
        return KikoWarehouseGeometry.coveredChunks(regions);
    }

    public static long packChunk(int cx, int cz) {
        return KikoWarehouseGeometry.packChunk(cx, cz);
    }

    public static int chunkX(long packed) {
        return KikoWarehouseGeometry.chunkX(packed);
    }

    public static int chunkZ(long packed) {
        return KikoWarehouseGeometry.chunkZ(packed);
    }

    public static long effectiveBlocks(List<RegionBox> regions) {
        return KikoWarehouseGeometry.effectiveBlocks(regions);
    }

    public static Overlap computeOverlap(String nameA, List<RegionBox> a, String nameB, List<RegionBox> b) {
        return KikoWarehouseGeometry.computeOverlap(nameA, a, nameB, b);
    }

    public static List<RegionBox> parseRegions(JsonArray array) {
        return KikoWarehouseGeometry.parseRegions(array);
    }

    public static List<TablePos> parseCraftingTables(JsonArray array) {
        return KikoWarehouseGeometry.parseCraftingTables(array);
    }

    public static List<TablePos> parseStonecutters(JsonArray array) {
        return KikoWarehouseGeometry.parseCraftingTables(array);
    }

    public static String validateRegions(List<RegionBox> regions) {
        return KikoWarehouseGeometry.validateRegions(regions);
    }

    // ======================== SQLite 表初始化、查询与增删改 ========================

    public static void init(Connection db) throws SQLException {
        KikoWarehouseStore.init(db);
    }

    public static List<Warehouse> loadAll(Connection db) throws SQLException {
        return KikoWarehouseStore.loadAll(db);
    }

    /**
     * 按忽略大小写的精确主名称或别名解析仓库。
     */
    public static Warehouse resolve(Connection db, String nameOrAlias) throws SQLException {
        String key = nameOrAlias == null ? "" : nameOrAlias.strip();
        if (key.isEmpty()) return null;
        Long id = KikoWarehouseStore.findIdByExactNameOrAlias(db, key);
        return id == null ? null : KikoWarehouseStore.loadById(db, id);
    }

    /**
     * 分页模糊检索仓库清单（关键词为空时按名称排序返回全部仓库）。
     */
    public static Map<String, Object> find(Connection db, String query, int offset) throws SQLException {
        var all = loadAll(db);
        String trimmed = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        List<Warehouse> matched;
        if (trimmed.isEmpty()) {
            matched = all;
        } else {
            String[] tokens = Arrays.stream(trimmed.split("[\\s,，、/|]+"))
                .filter(t -> !t.isEmpty()).toArray(String[]::new);
            record Scored(Warehouse warehouse, int score) {}
            var scored = new ArrayList<Scored>();
            for (Warehouse w : all) {
                int s = KikoWarehouseGeometry.scoreMatch(w, trimmed, tokens);
                if (s > 0) scored.add(new Scored(w, s));
            }
            scored.sort(Comparator.comparingInt(Scored::score).reversed()
                .thenComparing(sc -> sc.warehouse().name(), String.CASE_INSENSITIVE_ORDER));
            matched = scored.stream().map(Scored::warehouse).toList();
        }
        int start = Math.min(Math.max(0, offset), matched.size());
        int end = Math.min(matched.size(), start + PAGE_SIZE);
        var rows = new ArrayList<Map<String, Object>>(end - start);
        for (int i = start; i < end; i++) rows.add(matched.get(i).toMap());
        var out = new LinkedHashMap<String, Object>();
        out.put("warehouses", rows);
        out.put("total", matched.size());
        out.put("nextOffset", end < matched.size() ? end : null);
        return out;
    }

    public static Map<String, Object> create(Connection db, String rawName, List<String> rawAliases, String rawDimension,
                                             String rawDescription, List<RegionBox> regions) throws SQLException {
        String nameErr = validateName(rawName, "仓库名称");
        if (nameErr != null) return Map.of("error", nameErr);
        String name = rawName.strip();
        String dimErr = validateDimension(rawDimension);
        if (dimErr != null) return Map.of("error", dimErr);
        String dimension = rawDimension.strip();
        String description = rawDescription == null ? "" : rawDescription.strip();
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            return Map.of("error", "仓库说明过长（最多 " + MAX_DESCRIPTION_LENGTH + " 个字符）。");
        }
        String regionErr = validateRegions(regions);
        if (regionErr != null) return Map.of("error", regionErr);

        var cleanedAliases = new ArrayList<String>();
        var seenLow = new HashSet<String>();
        seenLow.add(name.toLowerCase(Locale.ROOT));
        for (String raw : rawAliases) {
            String err = validateName(raw, "仓库别名");
            if (err != null) return Map.of("error", err);
            String alias = raw.strip();
            if (seenLow.add(alias.toLowerCase(Locale.ROOT))) {
                cleanedAliases.add(alias);
            }
        }
        if (cleanedAliases.size() > MAX_ALIASES) {
            return Map.of("error", "单个仓库最多设置 " + MAX_ALIASES + " 个别名。");
        }

        var conflicts = KikoWarehouseStore.findNameConflicts(db, -1L, name, cleanedAliases);
        if (!conflicts.isEmpty()) {
            return Map.of("error", "名称或别名与已有仓库冲突，请更换名称或先处理冲突。", "name_conflicts", conflicts);
        }

        var existing = loadAll(db);
        var overlaps = KikoWarehouseGeometry.findRegionOverlaps(existing, -1L, name, dimension, regions);

        long createdId = KikoWarehouseStore.runInTransaction(db, () -> {
            long id;
            try (var ps = db.prepareStatement("INSERT INTO warehouses (name, dimension, description) VALUES (?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name);
                ps.setString(2, dimension);
                ps.setString(3, description);
                ps.executeUpdate();
                try (var keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) throw new SQLException("未能获取新仓库 ID");
                    id = keys.getLong(1);
                }
            }
            if (!cleanedAliases.isEmpty()) {
                try (var ps = db.prepareStatement("INSERT INTO warehouse_aliases (warehouse_id, alias) VALUES (?, ?)")) {
                    for (String alias : cleanedAliases) {
                        ps.setLong(1, id);
                        ps.setString(2, alias);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
            KikoWarehouseStore.insertRegions(db, id, regions);
            return id;
        });

        Warehouse created = KikoWarehouseStore.loadById(db, createdId);
        var out = new LinkedHashMap<String, Object>();
        out.put("created", created.toMap());
        if (!overlaps.isEmpty()) {
            out.put("region_overlaps", overlaps.stream().map(Overlap::toMap).toList());
        }
        return out;
    }

    public static Map<String, Object> rename(Connection db, String targetName, String rawNewName, boolean keepOldAsAlias)
        throws SQLException {
        Warehouse current = resolve(db, targetName);
        if (current == null) return Map.of("error", "找不到名为「" + targetName + "」的仓库。");
        String err = validateName(rawNewName, "新仓库名称");
        if (err != null) return Map.of("error", err);
        String newName = rawNewName.strip();

        if (current.name().equalsIgnoreCase(newName)) {
            if (current.name().equals(newName)) {
                return Map.of("warehouse", current.toMap(), "renamed", false);
            }
            KikoWarehouseStore.runInTransaction(db, () -> {
                try (var ps = db.prepareStatement("UPDATE warehouses SET name = ? WHERE id = ?")) {
                    ps.setString(1, newName);
                    ps.setLong(2, current.id());
                    ps.executeUpdate();
                }
                return null;
            });
            return Map.of("warehouse", KikoWarehouseStore.loadById(db, current.id()).toMap(), "renamed", true, "old_name", current.name());
        }

        var conflicts = KikoWarehouseStore.findNameConflicts(db, current.id(), newName, List.of());
        if (!conflicts.isEmpty()) {
            return Map.of("error", "新名称「" + newName + "」已被其他仓库或其别名占用。", "name_conflicts", conflicts);
        }

        boolean promotedFromSelfAlias = current.aliases().stream().anyMatch(a -> a.equalsIgnoreCase(newName));
        if (keepOldAsAlias && !promotedFromSelfAlias && current.aliases().size() >= MAX_ALIASES) {
            return Map.of("error", "别名数量已达上限（" + MAX_ALIASES + "），无法保留旧名为别名。");
        }

        KikoWarehouseStore.runInTransaction(db, () -> {
            if (promotedFromSelfAlias) {
                try (var ps = db.prepareStatement("DELETE FROM warehouse_aliases WHERE warehouse_id = ? AND alias = ? COLLATE NOCASE")) {
                    ps.setLong(1, current.id());
                    ps.setString(2, newName);
                    ps.executeUpdate();
                }
            }
            try (var ps = db.prepareStatement("UPDATE warehouses SET name = ? WHERE id = ?")) {
                ps.setString(1, newName);
                ps.setLong(2, current.id());
                ps.executeUpdate();
            }
            if (keepOldAsAlias) {
                try (var ps = db.prepareStatement("INSERT INTO warehouse_aliases (warehouse_id, alias) VALUES (?, ?)")) {
                    ps.setLong(1, current.id());
                    ps.setString(2, current.name());
                    ps.executeUpdate();
                }
            }
            return null;
        });

        var out = new LinkedHashMap<String, Object>();
        out.put("renamed", true);
        out.put("old_name", current.name());
        out.put("warehouse", KikoWarehouseStore.loadById(db, current.id()).toMap());
        return out;
    }

    public static Map<String, Object> addAliases(Connection db, String targetName, List<String> rawAliases) throws SQLException {
        Warehouse current = resolve(db, targetName);
        if (current == null) return Map.of("error", "找不到名为「" + targetName + "」的仓库。");
        if (rawAliases.isEmpty()) return Map.of("error", "aliases 列表不能为空。");

        var selfNames = new HashSet<String>();
        selfNames.add(current.name().toLowerCase(Locale.ROOT));
        for (String a : current.aliases()) selfNames.add(a.toLowerCase(Locale.ROOT));

        var toAdd = new ArrayList<String>();
        var alreadyPresent = new ArrayList<String>();
        var seenNew = new HashSet<String>();
        for (String raw : rawAliases) {
            String err = validateName(raw, "仓库别名");
            if (err != null) return Map.of("error", err);
            String alias = raw.strip();
            String low = alias.toLowerCase(Locale.ROOT);
            if (selfNames.contains(low)) {
                alreadyPresent.add(alias);
                continue;
            }
            if (seenNew.add(low)) toAdd.add(alias);
        }
        if (current.aliases().size() + toAdd.size() > MAX_ALIASES) {
            return Map.of("error", "单个仓库最多设置 " + MAX_ALIASES + " 个别名。");
        }
        var conflicts = KikoWarehouseStore.findNameConflicts(db, current.id(), null, toAdd);
        if (!conflicts.isEmpty()) {
            return Map.of("error", "部分别名已被其他仓库占用，未添加任何别名。", "name_conflicts", conflicts);
        }

        if (!toAdd.isEmpty()) {
            KikoWarehouseStore.runInTransaction(db, () -> {
                try (var ps = db.prepareStatement("INSERT INTO warehouse_aliases (warehouse_id, alias) VALUES (?, ?)")) {
                    for (String alias : toAdd) {
                        ps.setLong(1, current.id());
                        ps.setString(2, alias);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("added", toAdd);
        if (!alreadyPresent.isEmpty()) out.put("already_present", alreadyPresent);
        out.put("warehouse", KikoWarehouseStore.loadById(db, current.id()).toMap());
        return out;
    }

    public static Map<String, Object> removeAliases(Connection db, String targetName, List<String> rawAliases) throws SQLException {
        Warehouse current = resolve(db, targetName);
        if (current == null) return Map.of("error", "找不到名为「" + targetName + "」的仓库。");
        if (rawAliases.isEmpty()) return Map.of("error", "aliases 列表不能为空。");

        var existingByLow = new HashMap<String, String>();
        for (String a : current.aliases()) existingByLow.put(a.toLowerCase(Locale.ROOT), a);

        var removed = new ArrayList<String>();
        var notFound = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (String raw : rawAliases) {
            String alias = raw == null ? "" : raw.strip();
            String low = alias.toLowerCase(Locale.ROOT);
            if (alias.isEmpty() || !seen.add(low)) continue;
            if (existingByLow.containsKey(low)) removed.add(existingByLow.get(low));
            else notFound.add(alias);
        }

        if (!removed.isEmpty()) {
            KikoWarehouseStore.runInTransaction(db, () -> {
                try (var ps = db.prepareStatement("DELETE FROM warehouse_aliases WHERE warehouse_id = ? AND alias = ? COLLATE NOCASE")) {
                    for (String alias : removed) {
                        ps.setLong(1, current.id());
                        ps.setString(2, alias);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("removed", removed);
        if (!notFound.isEmpty()) out.put("not_found", notFound);
        out.put("warehouse", KikoWarehouseStore.loadById(db, current.id()).toMap());
        return out;
    }

    public static Map<String, Object> setDescription(Connection db, String targetName, String rawDescription) throws SQLException {
        Warehouse current = resolve(db, targetName);
        if (current == null) return Map.of("error", "找不到名为「" + targetName + "」的仓库。");
        String desc = rawDescription == null ? "" : rawDescription.strip();
        if (desc.length() > MAX_DESCRIPTION_LENGTH) {
            return Map.of("error", "仓库说明过长（最多 " + MAX_DESCRIPTION_LENGTH + " 个字符）。");
        }
        KikoWarehouseStore.runInTransaction(db, () -> {
            try (var ps = db.prepareStatement("UPDATE warehouses SET description = ? WHERE id = ?")) {
                ps.setString(1, desc);
                ps.setLong(2, current.id());
                ps.executeUpdate();
            }
            return null;
        });
        return Map.of("warehouse", KikoWarehouseStore.loadById(db, current.id()).toMap());
    }

    public static Map<String, Object> delete(Connection db, String targetName) throws SQLException {
        Warehouse current = resolve(db, targetName);
        if (current == null) return Map.of("removed", false, "error", "找不到名为「" + targetName + "」的仓库。");
        KikoWarehouseStore.runInTransaction(db, () -> {
            try (var ps = db.prepareStatement("DELETE FROM warehouses WHERE id = ?")) {
                ps.setLong(1, current.id());
                ps.executeUpdate();
            }
            return null;
        });
        return Map.of("removed", true, "name", current.name(), "aliases", current.aliases());
    }

    public static Map<String, Object> editRegions(Connection db, String targetName, String action,
                                                  List<RegionBox> inputRegions, int removeIndex) throws SQLException {
        Warehouse current = resolve(db, targetName);
        if (current == null) return Map.of("error", "找不到名为「" + targetName + "」的仓库。");

        var next = new ArrayList<>(current.regions());
        switch (action) {
            case "append" -> {
                if (inputRegions.isEmpty()) return Map.of("error", "append 操作需要至少提供一个区域矩形。");
                next.addAll(inputRegions);
            }
            case "replace" -> {
                next.clear();
                next.addAll(inputRegions);
            }
            case "remove_at" -> {
                if (removeIndex < 0 || removeIndex >= next.size()) {
                    return Map.of("error", "区域索引超出范围（当前共有 " + next.size() + " 个区域，索引 0–" + (next.size() - 1) + "）。");
                }
                next.remove(removeIndex);
            }
            default -> {
                return Map.of("error", "不支持的区域编辑操作。");
            }
        }

        String regionErr = validateRegions(next);
        if (regionErr != null) return Map.of("error", regionErr);

        var all = loadAll(db);
        var overlaps = KikoWarehouseGeometry.findRegionOverlaps(all, current.id(), current.name(), current.dimension(), next);

        KikoWarehouseStore.runInTransaction(db, () -> {
            try (var del = db.prepareStatement("DELETE FROM warehouse_regions WHERE warehouse_id = ?")) {
                del.setLong(1, current.id());
                del.executeUpdate();
            }
            KikoWarehouseStore.insertRegions(db, current.id(), next);
            return null;
        });

        var out = new LinkedHashMap<String, Object>();
        out.put("warehouse", KikoWarehouseStore.loadById(db, current.id()).toMap());
        if (!overlaps.isEmpty()) {
            out.put("region_overlaps", overlaps.stream().map(Overlap::toMap).toList());
        }
        return out;
    }

    public static Map<String, Object> editCraftingTables(Connection db, String targetName, String action,
                                                         List<TablePos> inputPositions) throws SQLException {
        return KikoWarehouseStore.editStationPositions(db, targetName, action, inputPositions,
            "warehouse_crafting_tables", "工作台", MAX_CRAFTING_TABLES_PER_WAREHOUSE, Warehouse::craftingTables);
    }

    public static Map<String, Object> editStonecutters(Connection db, String targetName, String action,
                                                       List<TablePos> inputPositions) throws SQLException {
        return KikoWarehouseStore.editStationPositions(db, targetName, action, inputPositions,
            "warehouse_stonecutters", "切石机", MAX_STONECUTTERS_PER_WAREHOUSE, Warehouse::stonecutters);
    }

    public static Map<String, Object> checkDuplicates(Connection db, String rawName, String rawDimension,
                                                      List<String> rawAliases, List<RegionBox> candidateRegions) throws SQLException {
        return KikoWarehouseStore.checkDuplicates(db, rawName, rawDimension, rawAliases, candidateRegions);
    }

    private static String validateName(String raw, String label) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty() || s.length() > MAX_NAME_LENGTH || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return label + "须为 1–" + MAX_NAME_LENGTH + " 个非空单行字符。";
        }
        return null;
    }

    private static String validateDimension(String dimension) {
        String d = dimension == null ? "" : dimension.strip();
        if (!d.matches("[a-z0-9_.-]+:[a-z0-9/_.-]+")) {
            return "维度须含命名空间，如 minecraft:overworld。";
        }
        return null;
    }
}
