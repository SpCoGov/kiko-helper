package top.spco.kiko.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 仓库合成站点（3×3 工作台与切石机）坐标校验、区块截面自动扫描、最近可用站点查询与未登记切石机附近回退检索器。
 */
public sealed class KikoWarehouseStations permits KikoCrafting.Tables {
    private static final int MAX_NEAREST_CANDIDATES = 10;
    private static final int FALLBACK_STONECUTTER_SCAN_RADIUS = 24;
    private static final int MAX_FALLBACK_STONECUTTERS = 10;

    protected KikoWarehouseStations() {}

    /** 仓库加工站点类型枚举。 */
    public enum StationKind {
        CRAFTING_TABLE("工作台", "tables", "invalid_tables", "warehouse_set_crafting_tables"),
        STONECUTTER("切石机", "stonecutters", "invalid_stonecutters", "warehouse_set_stonecutters");

        public final String label;
        public final String listKey;
        public final String invalidKey;
        public final String configTool;

        StationKind(String label, String listKey, String invalidKey, String configTool) {
            this.label = label;
            this.listKey = listKey;
            this.invalidKey = invalidKey;
            this.configTool = configTool;
        }
    }

    /** 单个已登记仓库站点的实时加载状态与交互可达快照。 */
    public record ConfiguredTable(String warehouse, String dimension, int x, int y, int z,
                                  String status, String blockId, boolean kikoWithinReach) {}

    private record MergedTable(String primaryWarehouse, List<String> warehouses, String dimension,
                               int x, int y, int z, String status, String blockId, boolean kikoWithinReach) {}

    private record PosKey(String dimension, int x, int y, int z) {}

    /**
     * 校验待登记的一组站点坐标在已加载区块中是否为对应的工作台或切石机方块（并对填错到上方 1 格的情况给出提示）。
     */
    static Map<String, Object> validateStations(CommandSourceStack source, JsonObject args,
                                                Class<? extends Block> blockClass, String stationLabel) {
        var server = source.getServer();
        String dimension = KikoWorldJson.stringArg(args, "dimension");
        if (dimension == null || dimension.isEmpty()) {
            return Map.of("error", "仓库所在维度不能为空。");
        }
        Identifier dimId = Identifier.tryParse(dimension);
        ServerLevel level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) {
            return Map.of("error", "仓库所在维度未加载或无效：" + dimension);
        }
        var positions = KikoWarehouses.parseCraftingTables(args.getAsJsonArray("positions"));
        var unverifiedUnloaded = new ArrayList<List<Integer>>();
        for (KikoWarehouses.TablePos t : positions) {
            BlockPos pos = new BlockPos(t.x(), t.y(), t.z());
            if (!level.isInWorldBounds(pos)) {
                return Map.of("error", "坐标 (" + t.x() + ", " + t.y() + ", " + t.z() + ") 超出当前维度的世界边界或建造高度。");
            }
            if (!level.isLoaded(pos)) {
                unverifiedUnloaded.add(t.toList());
                continue;
            }
            BlockState state = level.getBlockState(pos);
            if (!blockClass.isInstance(state.getBlock())) {
                String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                BlockPos below = pos.below();
                if (level.isInWorldBounds(below) && blockClass.isInstance(level.getBlockState(below).getBlock())) {
                    return Map.of("error", "坐标 (" + t.x() + ", " + t.y() + ", " + t.z() + ") 当前方块为 " + blockId
                        + "，不是" + stationLabel + "（注：其正下方 (" + below.getX() + ", " + below.getY() + ", " + below.getZ()
                        + ") 是" + stationLabel + "方块，请确认是否应填下方坐标）。");
                }
                return Map.of("error", "坐标 (" + t.x() + ", " + t.y() + ", " + t.z()
                    + ") 当前方块为 " + blockId + "，不是" + stationLabel + "方块，请核实坐标后再设置。");
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("valid", true);
        if (!unverifiedUnloaded.isEmpty()) out.put("unverified_unloaded", unverifiedUnloaded);
        return out;
    }

    /**
     * 利用区块截面调色板预筛选快速扫描仓库有效区域内的全部工作台或切石机方块，并自动清理已失效的旧记录。
     */
    static Map<String, Object> scanWarehouseStations(CommandSourceStack source, JsonObject args,
                                                     Class<? extends Block> blockClass, String existingField,
                                                     String stationLabel, int maxCount) {
        var server = source.getServer();
        String warehouseName = args.get("name").getAsString();
        String dimension = args.get("dimension").getAsString();
        Identifier dimId = Identifier.tryParse(dimension.strip());
        ServerLevel level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) {
            return Map.of("error", "仓库所在维度未加载：" + dimension);
        }
        var regions = KikoWarehouses.parseRegions(args.getAsJsonArray("regions"));
        String regionErr = KikoWarehouses.validateRegions(regions);
        if (regionErr != null) return Map.of("error", regionErr);
        var bounds = KikoWarehouses.boundsOf(regions);
        if (bounds == null) return Map.of("error", "仓库有效区域为空。");

        for (var box : regions) {
            if (!box.op().equals("add")) continue;
            if (!level.isInWorldBounds(new BlockPos(box.x1(), box.y1(), box.z1()))
                || !level.isInWorldBounds(new BlockPos(box.x2(), box.y2(), box.z2()))) {
                return Map.of("error", "仓库区域超出当前维度的世界边界或建造高度。");
            }
        }

        var existing = args.has(existingField) && args.get(existingField).isJsonArray()
            ? KikoWarehouses.parseCraftingTables(args.getAsJsonArray(existingField))
            : List.<KikoWarehouses.TablePos>of();

        int loadedChunks = 0;
        int unloadedChunks = 0;
        boolean truncated = false;
        var discovered = new ArrayList<KikoWarehouses.TablePos>();

        int worldMinY = Math.max(bounds.minY(), level.getMinY());
        int worldMaxY = Math.min(bounds.maxY(), level.getMaxY());
        var chunkKeys = KikoWarehouses.coveredChunks(regions);
        outer:
        for (long packed : chunkKeys) {
            int cx = KikoWarehouses.chunkX(packed);
            int cz = KikoWarehouses.chunkZ(packed);
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                unloadedChunks++;
                continue;
            }
            loadedChunks++;
            int minX = Math.max(bounds.minX(), cx << 4);
            int maxX = Math.min(bounds.maxX(), (cx << 4) + 15);
            int minZ = Math.max(bounds.minZ(), cz << 4);
            int maxZ = Math.min(bounds.maxZ(), (cz << 4) + 15);
            if (minX > maxX || minZ > maxZ || worldMinY > worldMaxY) continue;

            int minSecY = SectionPos.blockToSectionCoord(worldMinY);
            int maxSecY = SectionPos.blockToSectionCoord(worldMaxY);
            for (int sy = minSecY; sy <= maxSecY; sy++) {
                var section = chunk.getSection(level.getSectionIndexFromSectionY(sy));
                if (section == null || section.hasOnlyAir()
                    || !section.maybeHas(s -> blockClass.isInstance(s.getBlock()))) {
                    continue;
                }
                int y0 = Math.max(worldMinY, sy << 4);
                int y1 = Math.min(worldMaxY, (sy << 4) + 15);
                for (int y = y0; y <= y1; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            if (!KikoWarehouses.contains(regions, x, y, z)) continue;
                            if (blockClass.isInstance(section.getBlockState(x & 15, y & 15, z & 15).getBlock())) {
                                discovered.add(new KikoWarehouses.TablePos(x, y, z));
                                if (discovered.size() >= maxCount) {
                                    truncated = true;
                                    break outer;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (loadedChunks == 0) {
            return Map.of("error", "仓库「" + warehouseName + "」所在区块尚未加载，请靠近仓库后再扫描，或直接用 add/set 传入" + stationLabel + "坐标。");
        }

        discovered.sort(Comparator.comparingInt(KikoWarehouses.TablePos::y)
            .thenComparingInt(KikoWarehouses.TablePos::z)
            .thenComparingInt(KikoWarehouses.TablePos::x));

        var merged = new LinkedHashSet<KikoWarehouses.TablePos>();
        var prunedInvalid = new ArrayList<List<Integer>>();
        for (KikoWarehouses.TablePos oldPos : existing) {
            BlockPos bp = new BlockPos(oldPos.x(), oldPos.y(), oldPos.z());
            if (!level.isLoaded(bp) || blockClass.isInstance(level.getBlockState(bp).getBlock())) {
                merged.add(oldPos);
            } else {
                prunedInvalid.add(oldPos.toList());
            }
        }
        for (KikoWarehouses.TablePos found : discovered) {
            if (merged.size() >= maxCount) {
                truncated = true;
                break;
            }
            merged.add(found);
        }

        var mergedMaps = new ArrayList<Map<String, Integer>>(merged.size());
        for (KikoWarehouses.TablePos p : merged) {
            mergedMaps.add(Map.of("x", p.x(), "y", p.y(), "z", p.z()));
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("positions", mergedMaps);
        out.put("scanned_found", discovered.size());
        out.put("unloaded_chunks", unloadedChunks);
        out.put("truncated", truncated);
        if (!prunedInvalid.isEmpty()) out.put("pruned_invalid", prunedInvalid);
        return out;
    }

    /**
     * 检视已登记仓库站点的实时状态并按 {@code list} 或 {@code nearest} 模式返回（切石机未登记时支持附近已加载区块回退发现）。
     */
    static Map<String, Object> inspectStations(CommandSourceStack source, KikoPlayer kiko, JsonObject args,
                                               StationKind kind, Class<? extends Block> blockClass) {
        var server = source.getServer();
        String mode = KikoWorldJson.stringArg(args, "mode");
        if (mode == null || (!mode.equals("list") && !mode.equals("nearest"))) {
            return Map.of("error", "mode 参数无效，应为 list 或 nearest。");
        }
        String warehouseFilter = KikoWorldJson.stringArg(args, "warehouse");
        if (warehouseFilter == null) warehouseFilter = "";
        String center = KikoWorldJson.stringArg(args, "center");
        if (center == null || center.isEmpty()) {
            return Map.of("error", "center 参数无效，应为 kiko、player 或 coords。");
        }
        String rawDim = KikoWorldJson.stringArg(args, "dimension");
        if (rawDim == null) return Map.of("error", "dimension 参数必须为字符串。");

        boolean kikoAlive = kiko != null && !kiko.isDeadOrDying();
        String kikoDim = kikoAlive ? kiko.level().dimension().identifier().toString() : null;
        Vec3 kikoEye = kikoAlive ? kiko.getEyePosition() : null;

        String refDim = null;
        ServerLevel refLevel = null;
        Vec3 refPos = null;
        switch (center) {
            case "kiko" -> {
                if (kikoAlive) {
                    refDim = kikoDim;
                    refLevel = kiko.level();
                    refPos = kiko.position();
                } else if (mode.equals("nearest")) {
                    return Map.of("error", "麦泽尚未就位，无法按麦泽当前位置搜索最近可用" + kind.label + "（可改用 center=\"player\" 或 \"coords\"）。");
                }
            }
            case "player" -> {
                String playerName = KikoWorldJson.stringArg(args, "player");
                if (playerName == null) return Map.of("error", "player 参数必须为字符串。");
                var players = server.getPlayerList();
                boolean self = playerName.isEmpty() || playerName.equals("@s");
                if (self && source.getPlayer() == null) {
                    if (mode.equals("nearest")) return Map.of("error", "请指定要作为参考中心的在线玩家名。");
                } else {
                    var target = self ? players.getPlayer(source.getPlayer().getUUID()) : players.getPlayerByName(playerName);
                    if (target == null) {
                        if (mode.equals("nearest")) return Map.of("error", "找不到这名在线玩家。");
                    } else {
                        refDim = target.level().dimension().identifier().toString();
                        refLevel = target.level();
                        refPos = target.position();
                    }
                }
            }
            case "coords" -> {
                ServerLevel coordLevel = source.getLevel();
                if (!rawDim.isEmpty()) {
                    Identifier dimId = Identifier.tryParse(rawDim);
                    if (dimId == null) return Map.of("error", "无效的维度 ID：" + rawDim);
                    coordLevel = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                    if (coordLevel == null && mode.equals("nearest")) {
                        refDim = dimId.toString();
                    }
                }
                if (refDim == null && coordLevel != null) {
                    refDim = coordLevel.dimension().identifier().toString();
                }
                refLevel = coordLevel;
                Integer x = KikoWorldJson.intArg(args, "x");
                Integer y = KikoWorldJson.intArg(args, "y");
                Integer z = KikoWorldJson.intArg(args, "z");
                if (x == null || y == null || z == null) {
                    return Map.of("error", "coords 模式需要有效的整数坐标 x/y/z。");
                }
                refPos = new Vec3(x + 0.5, y + 0.5, z + 0.5);
            }
            default -> {
                return Map.of("error", "不支持的 center 模式：" + center);
            }
        }

        String listDimensionFilter = "";
        if (mode.equals("list") && !rawDim.isEmpty()) {
            Identifier filterDimId = Identifier.tryParse(rawDim);
            if (filterDimId == null) return Map.of("error", "无效的维度 ID：" + rawDim);
            listDimensionFilter = filterDimId.toString();
        }

        JsonArray rawEntries = args != null && args.has("entries") && args.get("entries").isJsonArray()
            ? args.getAsJsonArray("entries")
            : new JsonArray();
        var inspected = new ArrayList<ConfiguredTable>(rawEntries.size());
        for (JsonElement elem : rawEntries) {
            JsonObject row = elem.getAsJsonObject();
            String whName = row.get("warehouse").getAsString();
            String tableDim = row.get("dimension").getAsString();
            int x = row.get("x").getAsInt();
            int y = row.get("y").getAsInt();
            int z = row.get("z").getAsInt();
            BlockPos pos = new BlockPos(x, y, z);

            Identifier tDimId = Identifier.tryParse(tableDim);
            ServerLevel tLevel = tDimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, tDimId));
            String status;
            String blockId = null;
            if (tLevel != null && tLevel.isLoaded(pos)) {
                BlockState state = tLevel.getBlockState(pos);
                blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                status = blockClass.isInstance(state.getBlock()) ? "available" : "missing_block";
            } else {
                status = "unloaded";
            }
            boolean withinReach = kikoAlive
                && tableDim.equals(kikoDim)
                && "available".equals(status)
                && KikoCrafting.isWithinCraftingReach(kikoEye, pos);
            inspected.add(new ConfiguredTable(whName, tableDim, x, y, z, status, blockId, withinReach));
        }

        var result = query(kind, mode, warehouseFilter, listDimensionFilter, center, refDim, refPos, inspected);
        if (kind == StationKind.STONECUTTER
            && "nearest".equals(mode)
            && warehouseFilter.isEmpty()
            && Boolean.FALSE.equals(result.get("found"))
            && refLevel != null && refPos != null) {
            var nearby = scanNearbyUnconfiguredStonecutters(refLevel, refPos, kikoAlive ? kiko.level() : null, kikoEye,
                "kiko".equals(center), FALLBACK_STONECUTTER_SCAN_RADIUS);
            if (!nearby.isEmpty()) {
                var enriched = new LinkedHashMap<>(result);
                enriched.put("nearby_unconfigured", nearby);
                enriched.put("message", enriched.get("message")
                    + " 但在参考中心半径 " + FALLBACK_STONECUTTER_SCAN_RADIUS + " 格内发现 " + nearby.size()
                    + " 处未登记切石机（见 nearby_unconfigured），可直接前往使用，或用 warehouse_set_stonecutters 登记到对应仓库。");
                return enriched;
            }
        }
        return result;
    }

    /**
     * 在执行体眼部交互半径（4 格）内检索距离最近的指定工作站点方块。
     */
    static BlockPos findNearbyBlock(ServerLevel level, Vec3 eye, Class<? extends Block> blockClass) {
        int radiusCeil = Mth.ceil(KikoWorld.Containers.INTERACT_RADIUS) + 1;
        int cx = Mth.floor(eye.x);
        int cy = Mth.floor(eye.y);
        int cz = Mth.floor(eye.z);
        BlockPos best = null;
        double bestDistSqr = Double.MAX_VALUE;
        var mutable = new BlockPos.MutableBlockPos();
        for (int dy = -radiusCeil; dy <= radiusCeil; dy++) {
            for (int dz = -radiusCeil; dz <= radiusCeil; dz++) {
                for (int dx = -radiusCeil; dx <= radiusCeil; dx++) {
                    mutable.set(cx + dx, cy + dy, cz + dz);
                    if (!level.isLoaded(mutable)) continue;
                    double d2 = KikoWorld.Containers.distanceSqr(eye, mutable);
                    if (d2 > KikoWorld.Containers.INTERACT_RADIUS * KikoWorld.Containers.INTERACT_RADIUS) continue;
                    if (blockClass.isInstance(level.getBlockState(mutable).getBlock()) && d2 < bestDistSqr) {
                        bestDistSqr = d2;
                        best = mutable.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static List<Map<String, Object>> scanNearbyUnconfiguredStonecutters(ServerLevel level, Vec3 refPos,
                                                                                ServerLevel kikoLevel, Vec3 kikoEye,
                                                                                boolean preferReach, int radius) {
        int minX = Mth.floor(refPos.x) - radius;
        int maxX = Mth.floor(refPos.x) + radius;
        int minY = Math.max(level.getMinY(), Mth.floor(refPos.y) - radius);
        int maxY = Math.min(level.getMaxY(), Mth.floor(refPos.y) + radius);
        int minZ = Mth.floor(refPos.z) - radius;
        int maxZ = Mth.floor(refPos.z) + radius;
        if (minX > maxX || minY > maxY || minZ > maxZ) return List.of();

        var found = new ArrayList<BlockPos>();
        int minCx = SectionPos.blockToSectionCoord(minX);
        int maxCx = SectionPos.blockToSectionCoord(maxX);
        int minCz = SectionPos.blockToSectionCoord(minZ);
        int maxCz = SectionPos.blockToSectionCoord(maxZ);
        int minSy = SectionPos.blockToSectionCoord(minY);
        int maxSy = SectionPos.blockToSectionCoord(maxY);
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                int x0 = Math.max(minX, cx << 4);
                int x1 = Math.min(maxX, (cx << 4) + 15);
                int z0 = Math.max(minZ, cz << 4);
                int z1 = Math.min(maxZ, (cz << 4) + 15);
                for (int sy = minSy; sy <= maxSy; sy++) {
                    var section = chunk.getSection(level.getSectionIndexFromSectionY(sy));
                    if (section == null || section.hasOnlyAir()
                        || !section.maybeHas(s -> s.getBlock() instanceof StonecutterBlock)) {
                        continue;
                    }
                    int y0 = Math.max(minY, sy << 4);
                    int y1 = Math.min(maxY, (sy << 4) + 15);
                    for (int y = y0; y <= y1; y++) {
                        for (int z = z0; z <= z1; z++) {
                            for (int x = x0; x <= x1; x++) {
                                if (section.getBlockState(x & 15, y & 15, z & 15).getBlock() instanceof StonecutterBlock) {
                                    found.add(new BlockPos(x, y, z));
                                }
                            }
                        }
                    }
                }
            }
        }
        if (found.isEmpty()) return List.of();

        record NearbyEntry(BlockPos pos, double dist, boolean withinReach) {}
        var entries = new ArrayList<NearbyEntry>(found.size());
        for (BlockPos bp : found) {
            double dist = refPos.distanceTo(Vec3.atCenterOf(bp));
            boolean within = kikoEye != null && kikoLevel == level && KikoCrafting.isWithinCraftingReach(kikoEye, bp);
            entries.add(new NearbyEntry(bp, dist, within));
        }
        entries.sort((a, b) -> {
            if (preferReach && a.withinReach() != b.withinReach()) return a.withinReach() ? -1 : 1;
            int cmp = Double.compare(a.dist(), b.dist());
            if (cmp != 0) return cmp;
            int cy = Integer.compare(a.pos().getY(), b.pos().getY());
            if (cy != 0) return cy;
            int cz = Integer.compare(a.pos().getZ(), b.pos().getZ());
            if (cz != 0) return cz;
            return Integer.compare(a.pos().getX(), b.pos().getX());
        });

        String dim = level.dimension().identifier().toString();
        int cap = Math.min(MAX_FALLBACK_STONECUTTERS, entries.size());
        var rows = new ArrayList<Map<String, Object>>(cap);
        for (int i = 0; i < cap; i++) {
            NearbyEntry e = entries.get(i);
            var row = new LinkedHashMap<String, Object>();
            row.put("dimension", dim);
            row.put("position", List.of(e.pos().getX(), e.pos().getY(), e.pos().getZ()));
            row.put("distance", round2(e.dist()));
            row.put("kiko_within_reach", e.withinReach());
            rows.add(row);
        }
        return rows;
    }

    public static Map<String, Object> query(String mode, String warehouseFilter, String dimensionFilter,
                                            String center, String refDimension, Vec3 refPos,
                                            List<ConfiguredTable> entries) {
        return query(StationKind.CRAFTING_TABLE, mode, warehouseFilter, dimensionFilter, center, refDimension, refPos, entries);
    }

    /**
     * 对已检视站点列表执行纯内存过滤、跨仓坐标合并、距离/可达性优先级排序与格式化。
     */
    public static Map<String, Object> query(StationKind kind, String mode, String warehouseFilter, String dimensionFilter,
                                            String center, String refDimension, Vec3 refPos,
                                            List<ConfiguredTable> entries) {
        StationKind station = kind == null ? StationKind.CRAFTING_TABLE : kind;
        String whFilter = warehouseFilter == null ? "" : warehouseFilter.strip();
        String dimFilter = dimensionFilter == null ? "" : dimensionFilter.strip();

        if ("list".equals(mode)) {
            var usable = new ArrayList<ConfiguredTable>();
            var invalid = new ArrayList<ConfiguredTable>();
            for (ConfiguredTable e : entries) {
                if (!dimFilter.isEmpty() && !e.dimension().equals(dimFilter)) continue;
                if ("missing_block".equals(e.status())) invalid.add(e);
                else usable.add(e);
            }
            usable.sort((a, b) -> {
                if (a.kikoWithinReach() != b.kikoWithinReach()) return a.kikoWithinReach() ? -1 : 1;
                boolean aSameDim = refPos != null && a.dimension().equals(refDimension);
                boolean bSameDim = refPos != null && b.dimension().equals(refDimension);
                if (aSameDim != bSameDim) return aSameDim ? -1 : 1;
                if (aSameDim) {
                    int cmpDist = Double.compare(distanceToBlock(refPos, a.x(), a.y(), a.z()),
                        distanceToBlock(refPos, b.x(), b.y(), b.z()));
                    if (cmpDist != 0) return cmpDist;
                }
                boolean aLoaded = "available".equals(a.status());
                boolean bLoaded = "available".equals(b.status());
                if (aLoaded != bLoaded) return aLoaded ? -1 : 1;
                int cmpWh = a.warehouse().compareToIgnoreCase(b.warehouse());
                if (cmpWh != 0) return cmpWh;
                int cmpY = Integer.compare(a.y(), b.y());
                if (cmpY != 0) return cmpY;
                int cmpZ = Integer.compare(a.z(), b.z());
                if (cmpZ != 0) return cmpZ;
                return Integer.compare(a.x(), b.x());
            });

            var tableRows = new ArrayList<Map<String, Object>>(usable.size());
            for (ConfiguredTable e : usable) {
                var row = new LinkedHashMap<String, Object>();
                row.put("warehouse", e.warehouse());
                row.put("dimension", e.dimension());
                row.put("position", List.of(e.x(), e.y(), e.z()));
                row.put("status", e.status());
                if (e.blockId() != null) row.put("block", e.blockId());
                row.put("kiko_within_reach", e.kikoWithinReach());
                if (refPos != null && e.dimension().equals(refDimension)) {
                    row.put("distance", round2(distanceToBlock(refPos, e.x(), e.y(), e.z())));
                }
                tableRows.add(row);
            }

            var invalidRows = new ArrayList<Map<String, Object>>(invalid.size());
            for (ConfiguredTable e : invalid) {
                invalidRows.add(invalidRow(e.warehouse(), List.of(e.warehouse()), e.dimension(),
                    e.x(), e.y(), e.z(), e.blockId()));
            }

            var out = new LinkedHashMap<String, Object>();
            out.put("mode", "list");
            if (!whFilter.isEmpty()) out.put("warehouse", whFilter);
            if (!dimFilter.isEmpty()) out.put("dimension_filter", dimFilter);
            out.put("total_configured", usable.size() + invalid.size());
            out.put("available_count", usable.size());
            out.put(station.listKey, tableRows);
            if (!invalidRows.isEmpty()) out.put(station.invalidKey, invalidRows);
            return out;
        }

        if (refPos == null || refDimension == null || refDimension.isEmpty()) {
            return Map.of("error", "无法确定搜索最近" + station.label + "的参考维度与坐标。");
        }

        var byPos = new LinkedHashMap<PosKey, MergedBuilder>();
        for (ConfiguredTable e : entries) {
            if (!e.dimension().equals(refDimension)) continue;
            var key = new PosKey(e.dimension(), e.x(), e.y(), e.z());
            var builder = byPos.computeIfAbsent(key,
                k -> new MergedBuilder(e.warehouse(), e.dimension(), e.x(), e.y(), e.z(), e.status(), e.blockId(), e.kikoWithinReach()));
            builder.addWarehouse(e.warehouse());
        }

        var usable = new ArrayList<MergedTable>();
        var invalid = new ArrayList<MergedTable>();
        for (MergedBuilder b : byPos.values()) {
            MergedTable m = b.build();
            if ("missing_block".equals(m.status())) invalid.add(m);
            else usable.add(m);
        }

        boolean preferKikoReach = "kiko".equals(center);
        usable.sort((a, b) -> {
            if (preferKikoReach && a.kikoWithinReach() != b.kikoWithinReach()) {
                return a.kikoWithinReach() ? -1 : 1;
            }
            int cmpDist = Double.compare(distanceToBlock(refPos, a.x(), a.y(), a.z()),
                distanceToBlock(refPos, b.x(), b.y(), b.z()));
            if (cmpDist != 0) return cmpDist;
            boolean aLoaded = "available".equals(a.status());
            boolean bLoaded = "available".equals(b.status());
            if (aLoaded != bLoaded) return aLoaded ? -1 : 1;
            int cmpY = Integer.compare(a.y(), b.y());
            if (cmpY != 0) return cmpY;
            int cmpZ = Integer.compare(a.z(), b.z());
            if (cmpZ != 0) return cmpZ;
            return Integer.compare(a.x(), b.x());
        });

        var invalidRows = new ArrayList<Map<String, Object>>(invalid.size());
        for (MergedTable m : invalid) {
            invalidRows.add(invalidRow(m.primaryWarehouse(), m.warehouses(), m.dimension(),
                m.x(), m.y(), m.z(), m.blockId()));
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("mode", "nearest");
        out.put("center", center);
        out.put("dimension", refDimension);
        out.put("reference_position", List.of(round2(refPos.x), round2(refPos.y), round2(refPos.z)));
        if (!whFilter.isEmpty()) out.put("warehouse", whFilter);

        if (usable.isEmpty()) {
            out.put("found", false);
            out.put("total_available", 0);
            out.put("nearest", null);
            out.put("candidates", List.of());
            if (!invalidRows.isEmpty()) {
                out.put("message", "当前维度已配置的仓库" + station.label + "方块均已缺失或被替换，请检查 "
                    + station.invalidKey + " 或通过 " + station.configTool + " 更新设置。");
            } else if (!whFilter.isEmpty()) {
                out.put("message", "仓库「" + whFilter + "」在维度 " + refDimension + " 尚未配置可用"
                    + station.label + "，可先通过 " + station.configTool + " 配置。");
            } else {
                out.put("message", "当前维度（" + refDimension + "）暂无已配置的仓库可用" + station.label
                    + "，可先通过 " + station.configTool + " 为仓库设置可用" + station.label + "。");
            }
        } else {
            var candidates = new ArrayList<Map<String, Object>>(Math.min(MAX_NEAREST_CANDIDATES, usable.size()));
            int cap = Math.min(MAX_NEAREST_CANDIDATES, usable.size());
            for (int i = 0; i < cap; i++) {
                candidates.add(mergedToRow(usable.get(i), refPos));
            }
            out.put("found", true);
            out.put("total_available", usable.size());
            out.put("nearest", candidates.getFirst());
            out.put("candidates", candidates);
        }
        if (!invalidRows.isEmpty()) out.put(station.invalidKey, invalidRows);
        return out;
    }

    private static Map<String, Object> mergedToRow(MergedTable m, Vec3 refPos) {
        var row = new LinkedHashMap<String, Object>();
        row.put("warehouse", m.primaryWarehouse());
        if (m.warehouses().size() > 1) row.put("warehouses", m.warehouses());
        row.put("dimension", m.dimension());
        row.put("position", List.of(m.x(), m.y(), m.z()));
        row.put("distance", round2(distanceToBlock(refPos, m.x(), m.y(), m.z())));
        row.put("status", m.status());
        if (m.blockId() != null) row.put("block", m.blockId());
        row.put("kiko_within_reach", m.kikoWithinReach());
        return row;
    }

    private static Map<String, Object> invalidRow(String primaryWarehouse, List<String> warehouses,
                                                  String dimension, int x, int y, int z, String actualBlock) {
        var row = new LinkedHashMap<String, Object>();
        row.put("warehouse", primaryWarehouse);
        if (warehouses.size() > 1) row.put("warehouses", warehouses);
        row.put("dimension", dimension);
        row.put("position", List.of(x, y, z));
        row.put("status", "missing_block");
        if (actualBlock != null) row.put("actual_block", actualBlock);
        return row;
    }

    private static double distanceToBlock(Vec3 refPos, int x, int y, int z) {
        return refPos.distanceTo(new Vec3(x + 0.5, y + 0.5, z + 0.5));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static final class MergedBuilder {
        final String primaryWarehouse;
        final LinkedHashSet<String> warehouses = new LinkedHashSet<>();
        final String dimension;
        final int x, y, z;
        final String status;
        final String blockId;
        final boolean kikoWithinReach;

        MergedBuilder(String primaryWarehouse, String dimension, int x, int y, int z,
                      String status, String blockId, boolean kikoWithinReach) {
            this.primaryWarehouse = primaryWarehouse;
            this.warehouses.add(primaryWarehouse);
            this.dimension = dimension;
            this.x = x;
            this.y = y;
            this.z = z;
            this.status = status;
            this.blockId = blockId;
            this.kikoWithinReach = kikoWithinReach;
        }

        void addWarehouse(String wh) {
            if (wh != null && !wh.isEmpty()) warehouses.add(wh);
        }

        MergedTable build() {
            return new MergedTable(primaryWarehouse, List.copyOf(warehouses),
                dimension, x, y, z, status, blockId, kikoWithinReach);
        }
    }
}
