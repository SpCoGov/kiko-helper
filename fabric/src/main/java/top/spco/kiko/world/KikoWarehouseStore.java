package top.spco.kiko.world;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * 仓库 SQLite 底层表结构管理、批量加载、站点坐标编辑与重名/空间重叠审计辅助工具。
 */
final class KikoWarehouseStore {
    private KikoWarehouseStore() {}

    /**
     * 初始化仓库相关的 5 张 SQLite 数据表并启用外键级联删除。
     */
    static void init(Connection db) throws SQLException {
        try (var st = db.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
            st.execute("""
                CREATE TABLE IF NOT EXISTS warehouses (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL COLLATE NOCASE UNIQUE,
                    dimension TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT ''
                )
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS warehouse_aliases (
                    warehouse_id INTEGER NOT NULL REFERENCES warehouses(id) ON DELETE CASCADE,
                    alias TEXT NOT NULL COLLATE NOCASE UNIQUE,
                    PRIMARY KEY (warehouse_id, alias)
                )
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS warehouse_regions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    warehouse_id INTEGER NOT NULL REFERENCES warehouses(id) ON DELETE CASCADE,
                    seq INTEGER NOT NULL,
                    op TEXT NOT NULL CHECK (op IN ('add', 'subtract')),
                    x1 INTEGER NOT NULL, y1 INTEGER NOT NULL, z1 INTEGER NOT NULL,
                    x2 INTEGER NOT NULL, y2 INTEGER NOT NULL, z2 INTEGER NOT NULL
                )
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS warehouse_crafting_tables (
                    warehouse_id INTEGER NOT NULL REFERENCES warehouses(id) ON DELETE CASCADE,
                    seq INTEGER NOT NULL,
                    x INTEGER NOT NULL,
                    y INTEGER NOT NULL,
                    z INTEGER NOT NULL,
                    PRIMARY KEY (warehouse_id, x, y, z)
                )
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS warehouse_stonecutters (
                    warehouse_id INTEGER NOT NULL REFERENCES warehouses(id) ON DELETE CASCADE,
                    seq INTEGER NOT NULL,
                    x INTEGER NOT NULL,
                    y INTEGER NOT NULL,
                    z INTEGER NOT NULL,
                    PRIMARY KEY (warehouse_id, x, y, z)
                )
                """);
        }
    }

    static List<KikoWarehouses.Warehouse> loadAll(Connection db) throws SQLException {
        return loadWarehouses(db, null);
    }

    static KikoWarehouses.Warehouse loadById(Connection db, long id) throws SQLException {
        var list = loadWarehouses(db, id);
        return list.isEmpty() ? null : list.getFirst();
    }

    private static List<KikoWarehouses.Warehouse> loadWarehouses(Connection db, Long filterId) throws SQLException {
        var byId = new LinkedHashMap<Long, WarehouseBuilder>();
        String mainSql = filterId == null
            ? "SELECT id, name, dimension, description FROM warehouses ORDER BY name COLLATE NOCASE"
            : "SELECT id, name, dimension, description FROM warehouses WHERE id = ?";
        try (var ps = db.prepareStatement(mainSql)) {
            if (filterId != null) ps.setLong(1, filterId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    byId.put(id, new WarehouseBuilder(id, rs.getString("name"), rs.getString("dimension"), rs.getString("description")));
                }
            }
        }
        if (byId.isEmpty()) return List.of();

        String whereClause = filterId == null ? "" : " WHERE warehouse_id = ?";
        try (var ps = db.prepareStatement("SELECT warehouse_id, alias FROM warehouse_aliases" + whereClause + " ORDER BY alias COLLATE NOCASE")) {
            if (filterId != null) ps.setLong(1, filterId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var b = byId.get(rs.getLong("warehouse_id"));
                    if (b != null) b.aliases.add(rs.getString("alias"));
                }
            }
        }
        try (var ps = db.prepareStatement("SELECT warehouse_id, op, x1, y1, z1, x2, y2, z2 FROM warehouse_regions" + whereClause + " ORDER BY warehouse_id, seq")) {
            if (filterId != null) ps.setLong(1, filterId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var b = byId.get(rs.getLong("warehouse_id"));
                    if (b != null) {
                        b.regions.add(KikoWarehouses.RegionBox.normalized(rs.getString("op"),
                            rs.getInt("x1"), rs.getInt("y1"), rs.getInt("z1"),
                            rs.getInt("x2"), rs.getInt("y2"), rs.getInt("z2")));
                    }
                }
            }
        }
        loadStationsInto(db, "warehouse_crafting_tables", filterId, byId, b -> b.craftingTables);
        loadStationsInto(db, "warehouse_stonecutters", filterId, byId, b -> b.stonecutters);

        var result = new ArrayList<KikoWarehouses.Warehouse>(byId.size());
        for (var builder : byId.values()) result.add(builder.build());
        return result;
    }

    private static void loadStationsInto(Connection db, String tableName, Long filterId,
                                         Map<Long, WarehouseBuilder> byId,
                                         Function<WarehouseBuilder, List<KikoWarehouses.TablePos>> target) throws SQLException {
        String whereClause = filterId == null ? "" : " WHERE warehouse_id = ?";
        try (var ps = db.prepareStatement("SELECT warehouse_id, x, y, z FROM " + tableName + whereClause + " ORDER BY warehouse_id, seq")) {
            if (filterId != null) ps.setLong(1, filterId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var b = byId.get(rs.getLong("warehouse_id"));
                    if (b != null) {
                        target.apply(b).add(new KikoWarehouses.TablePos(rs.getInt("x"), rs.getInt("y"), rs.getInt("z")));
                    }
                }
            }
        }
    }

    private static final class WarehouseBuilder {
        final long id;
        final String name;
        final String dimension;
        final String description;
        final List<String> aliases = new ArrayList<>();
        final List<KikoWarehouses.RegionBox> regions = new ArrayList<>();
        final List<KikoWarehouses.TablePos> craftingTables = new ArrayList<>();
        final List<KikoWarehouses.TablePos> stonecutters = new ArrayList<>();

        WarehouseBuilder(long id, String name, String dimension, String description) {
            this.id = id;
            this.name = name;
            this.dimension = dimension;
            this.description = description;
        }

        KikoWarehouses.Warehouse build() {
            return new KikoWarehouses.Warehouse(id, name, List.copyOf(aliases), dimension, description,
                List.copyOf(regions), List.copyOf(craftingTables), List.copyOf(stonecutters));
        }
    }

    static Long findIdByExactNameOrAlias(Connection db, String key) throws SQLException {
        try (var ps = db.prepareStatement("SELECT id FROM warehouses WHERE name = ? COLLATE NOCASE")) {
            ps.setString(1, key);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) return rs.getLong("id");
            }
        }
        try (var ps = db.prepareStatement("SELECT warehouse_id FROM warehouse_aliases WHERE alias = ? COLLATE NOCASE")) {
            ps.setString(1, key);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) return rs.getLong("warehouse_id");
            }
        }
        return null;
    }

    static List<Map<String, Object>> findNameConflicts(Connection db, long excludeWarehouseId,
                                                       String candidateName, List<String> candidateAliases)
        throws SQLException {
        var checkValues = new ArrayList<String>();
        if (candidateName != null && !candidateName.isEmpty()) checkValues.add(candidateName);
        checkValues.addAll(candidateAliases);
        if (checkValues.isEmpty()) return List.of();

        var conflicts = new ArrayList<Map<String, Object>>();
        for (String value : checkValues) {
            try (var ps = db.prepareStatement("SELECT id, name FROM warehouses WHERE name = ? COLLATE NOCASE")) {
                ps.setString(1, value);
                try (var rs = ps.executeQuery()) {
                    if (rs.next() && rs.getLong("id") != excludeWarehouseId) {
                        conflicts.add(Map.of("value", value, "existing_warehouse", rs.getString("name"), "matched_as", "name"));
                        continue;
                    }
                }
            }
            try (var ps = db.prepareStatement("""
                SELECT w.id, w.name, a.alias
                FROM warehouse_aliases a JOIN warehouses w ON w.id = a.warehouse_id
                WHERE a.alias = ? COLLATE NOCASE
                """)) {
                ps.setString(1, value);
                try (var rs = ps.executeQuery()) {
                    if (rs.next() && rs.getLong("id") != excludeWarehouseId) {
                        conflicts.add(Map.of("value", value, "existing_warehouse", rs.getString("name"),
                            "matched_as", "alias", "existing_alias", rs.getString("alias")));
                    }
                }
            }
        }
        return conflicts;
    }

    static void insertRegions(Connection db, long warehouseId, List<KikoWarehouses.RegionBox> regions) throws SQLException {
        try (var ps = db.prepareStatement(
            "INSERT INTO warehouse_regions (warehouse_id, seq, op, x1, y1, z1, x2, y2, z2) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            for (int i = 0; i < regions.size(); i++) {
                KikoWarehouses.RegionBox r = regions.get(i);
                ps.setLong(1, warehouseId);
                ps.setInt(2, i);
                ps.setString(3, r.op());
                ps.setInt(4, r.x1());
                ps.setInt(5, r.y1());
                ps.setInt(6, r.z1());
                ps.setInt(7, r.x2());
                ps.setInt(8, r.y2());
                ps.setInt(9, r.z2());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    static void insertStationPositions(Connection db, String tableName, long warehouseId,
                                       List<KikoWarehouses.TablePos> positions) throws SQLException {
        try (var ps = db.prepareStatement(
            "INSERT INTO " + tableName + " (warehouse_id, seq, x, y, z) VALUES (?, ?, ?, ?, ?)")) {
            for (int i = 0; i < positions.size(); i++) {
                KikoWarehouses.TablePos t = positions.get(i);
                ps.setLong(1, warehouseId);
                ps.setInt(2, i);
                ps.setInt(3, t.x());
                ps.setInt(4, t.y());
                ps.setInt(5, t.z());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    static Map<String, Object> editStationPositions(Connection db, String targetName, String action,
                                                    List<KikoWarehouses.TablePos> inputPositions, String tableName,
                                                    String stationLabel, int maxCount,
                                                    Function<KikoWarehouses.Warehouse, List<KikoWarehouses.TablePos>> existingGetter)
        throws SQLException {
        KikoWarehouses.Warehouse current = KikoWarehouses.resolve(db, targetName);
        if (current == null) return Map.of("error", "找不到名为「" + targetName + "」的仓库。");
        List<KikoWarehouses.TablePos> existing = existingGetter.apply(current);

        var dedupInput = new ArrayList<KikoWarehouses.TablePos>();
        var seenInput = new LinkedHashSet<KikoWarehouses.TablePos>();
        if (inputPositions != null) {
            for (KikoWarehouses.TablePos pos : inputPositions) {
                if (pos != null && seenInput.add(pos)) {
                    dedupInput.add(pos);
                }
            }
        }

        var next = new ArrayList<KikoWarehouses.TablePos>();
        var added = new ArrayList<List<Integer>>();
        var alreadyPresent = new ArrayList<List<Integer>>();
        var removed = new ArrayList<List<Integer>>();
        var notFound = new ArrayList<List<Integer>>();
        int clearedCount = 0;

        switch (action) {
            case "add" -> {
                if (dedupInput.isEmpty()) return Map.of("error", "add 操作请至少提供一个" + stationLabel + "坐标。");
                var existingSet = new LinkedHashSet<>(existing);
                next.addAll(existing);
                for (KikoWarehouses.TablePos pos : dedupInput) {
                    if (existingSet.add(pos)) {
                        next.add(pos);
                        added.add(pos.toList());
                    } else {
                        alreadyPresent.add(pos.toList());
                    }
                }
                if (next.size() > maxCount) {
                    return Map.of("error", "单个仓库最多配置 " + maxCount + " 个可用" + stationLabel + "。");
                }
            }
            case "set" -> {
                if (dedupInput.size() > maxCount) {
                    return Map.of("error", "单个仓库最多配置 " + maxCount + " 个可用" + stationLabel + "。");
                }
                next.addAll(dedupInput);
            }
            case "remove" -> {
                if (dedupInput.isEmpty()) return Map.of("error", "remove 操作请至少提供一个要移除的" + stationLabel + "坐标。");
                var existingSet = new HashSet<>(existing);
                var removeSet = new HashSet<>(dedupInput);
                for (KikoWarehouses.TablePos pos : dedupInput) {
                    if (existingSet.contains(pos)) removed.add(pos.toList());
                    else notFound.add(pos.toList());
                }
                for (KikoWarehouses.TablePos pos : existing) {
                    if (!removeSet.contains(pos)) next.add(pos);
                }
            }
            case "clear" -> clearedCount = existing.size();
            default -> {
                return Map.of("error", "不支持的仓库" + stationLabel + "编辑操作：" + action);
            }
        }

        runInTransaction(db, () -> {
            try (var del = db.prepareStatement("DELETE FROM " + tableName + " WHERE warehouse_id = ?")) {
                del.setLong(1, current.id());
                del.executeUpdate();
            }
            if (!next.isEmpty()) {
                insertStationPositions(db, tableName, current.id(), next);
            }
            return null;
        });

        var out = new LinkedHashMap<String, Object>();
        out.put("action", action);
        if (action.equals("add")) {
            out.put("added", added);
            if (!alreadyPresent.isEmpty()) out.put("already_present", alreadyPresent);
        } else if (action.equals("remove")) {
            out.put("removed", removed);
            if (!notFound.isEmpty()) out.put("not_found", notFound);
        } else if (action.equals("clear")) {
            out.put("cleared_count", clearedCount);
        }
        out.put("warehouse", loadById(db, current.id()).toMap());
        return out;
    }

    /**
     * 执行全库空间重叠审计、单仓重叠检查或候选名称/别名/区域新建预检。
     */
    static Map<String, Object> checkDuplicates(Connection db, String rawName, String rawDimension,
                                               List<String> rawAliases, List<KikoWarehouses.RegionBox> candidateRegions)
        throws SQLException {
        var all = loadAll(db);
        String name = rawName == null ? "" : rawName.strip();
        String dim = rawDimension == null ? "" : rawDimension.strip();
        boolean hasCandidateAliases = !rawAliases.isEmpty();
        boolean hasCandidateRegions = !candidateRegions.isEmpty();

        var nameConflicts = new ArrayList<Map<String, Object>>();
        var regionOverlaps = new ArrayList<Map<String, Object>>();

        if (name.isEmpty() && !hasCandidateAliases && !hasCandidateRegions) {
            for (int i = 0; i < all.size(); i++) {
                KikoWarehouses.Warehouse a = all.get(i);
                for (int j = i + 1; j < all.size(); j++) {
                    KikoWarehouses.Warehouse b = all.get(j);
                    if (!a.dimension().equals(b.dimension())) continue;
                    KikoWarehouses.Overlap ov = KikoWarehouses.computeOverlap(a.name(), a.regions(), b.name(), b.regions());
                    if (ov != null) regionOverlaps.add(ov.toMap());
                }
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("scope", "all");
            out.put("checked_warehouses", all.size());
            out.put("has_conflicts", !regionOverlaps.isEmpty());
            out.put("name_conflicts", nameConflicts);
            out.put("region_overlaps", regionOverlaps);
            return out;
        }

        KikoWarehouses.Warehouse existing = name.isEmpty() ? null : KikoWarehouses.resolve(db, name);
        if (existing != null && !hasCandidateAliases && !hasCandidateRegions) {
            for (KikoWarehouses.Overlap ov : KikoWarehouseGeometry.findRegionOverlaps(
                all, existing.id(), existing.name(), existing.dimension(), existing.regions())) {
                regionOverlaps.add(ov.toMap());
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("scope", "warehouse");
            out.put("warehouse", existing.name());
            out.put("has_conflicts", !regionOverlaps.isEmpty());
            out.put("name_conflicts", nameConflicts);
            out.put("region_overlaps", regionOverlaps);
            return out;
        }

        var cleanedAliases = new ArrayList<String>();
        var selfSeen = new HashSet<String>();
        if (!name.isEmpty()) selfSeen.add(name.toLowerCase(Locale.ROOT));
        for (String raw : rawAliases) {
            String alias = raw == null ? "" : raw.strip();
            if (alias.isEmpty()) continue;
            if (!selfSeen.add(alias.toLowerCase(Locale.ROOT))) {
                nameConflicts.add(Map.of("value", alias, "reason", "候选列表中重复出现或与主名称重复"));
            } else {
                cleanedAliases.add(alias);
            }
        }
        nameConflicts.addAll(findNameConflicts(db, -1L, name.isEmpty() ? null : name, cleanedAliases));

        if (hasCandidateRegions) {
            String regionErr = KikoWarehouses.validateRegions(candidateRegions);
            if (regionErr != null) return Map.of("error", regionErr);
            String targetDim = !dim.isEmpty() ? dim : (existing != null ? existing.dimension() : "");
            if (targetDim.isEmpty()) return Map.of("error", "预检区域重叠时请提供 dimension。");
            String label = name.isEmpty() ? "(candidate)" : name;
            for (KikoWarehouses.Overlap ov : KikoWarehouseGeometry.findRegionOverlaps(all, -1L, label, targetDim, candidateRegions)) {
                regionOverlaps.add(ov.toMap());
            }
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("scope", "candidate");
        out.put("has_conflicts", !nameConflicts.isEmpty() || !regionOverlaps.isEmpty());
        out.put("name_conflicts", nameConflicts);
        out.put("region_overlaps", regionOverlaps);
        return out;
    }

    @FunctionalInterface
    interface SqlWork<T> {
        T run() throws SQLException;
    }

    static <T> T runInTransaction(Connection db, SqlWork<T> work) throws SQLException {
        boolean previous = db.getAutoCommit();
        if (previous) db.setAutoCommit(false);
        try {
            T result = work.run();
            if (previous) db.commit();
            return result;
        } catch (SQLException | RuntimeException failure) {
            if (previous) {
                try { db.rollback(); } catch (SQLException rollbackErr) { failure.addSuppressed(rollbackErr); }
            }
            throw failure;
        } finally {
            if (previous) db.setAutoCommit(true);
        }
    }
}
