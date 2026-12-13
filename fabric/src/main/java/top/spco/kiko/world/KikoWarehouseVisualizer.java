package top.spco.kiko.world;

import top.spco.kiko.KikoMessages;
import top.spco.kiko.tool.KikoTools;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;

/**
 * 仓库三维范围线框与工作站信标粒子可视化控制器：
 * 支持 `/kiko warehouse` 列表检视、按仓库名或通配符播放加减区域彩色线框及工作台/切石机缺失状态粒子。
 */
public final class KikoWarehouseVisualizer {
    private static final Logger LOG = LogUtils.getLogger();
    public static final int DEFAULT_DURATION_SECONDS = 15;
    public static final int MIN_DURATION_SECONDS = 3;
    public static final int MAX_DURATION_SECONDS = 120;
    public static final int PULSE_INTERVAL_TICKS = 5;
    public static final int MAX_PARTICLES_PER_PULSE = 1800;

    public static final int COLOR_SUBTRACT = 0xFF6B6B;
    public static final int COLOR_TABLE_OK = 0x51CF66;
    public static final int COLOR_TABLE_MISSING = 0xFF4D4F;
    public static final int COLOR_STONECUTTER_OK = 0x22B8CF;
    public static final int COLOR_STONECUTTER_MISSING = 0xFF4D4F;
    private static final int[] WAREHOUSE_PALETTE = {
        0x38D9A9, 0x4DABF7, 0xFFD43B, 0xB197FC, 0xF783AC, 0x69DB7C, 0xFFA94D, 0x66D9E8
    };

    public enum PointKind {
        REGION_EDGE, REGION_CORNER, SUBTRACT_EDGE, TABLE_EDGE, TABLE_BEACON, STONECUTTER_EDGE, STONECUTTER_BEACON
    }

    public record ParticlePoint(String dimension, double x, double y, double z, int rgb, float scale, PointKind kind,
                                KikoWarehouses.TablePos station) {
        public ParticlePoint(String dimension, double x, double y, double z, int rgb, float scale, PointKind kind) {
            this(dimension, x, y, z, rgb, scale, kind, null);
        }
    }

    public record TableStatus(int x, int y, int z, String state) {}

    public record WarehouseEntry(KikoWarehouses.Warehouse warehouse,
                                 KikoWarehouses.Bounds bounds,
                                 long effectiveBlocks,
                                 List<TableStatus> tables,
                                 List<TableStatus> stonecutters) {
        public WarehouseEntry(KikoWarehouses.Warehouse warehouse,
                              KikoWarehouses.Bounds bounds,
                              long effectiveBlocks,
                              List<TableStatus> tables) {
            this(warehouse, bounds, effectiveBlocks, tables, List.of());
        }
    }

    public record ParsedTarget(String nameQuery, boolean all, int durationSeconds) {}

    private record ParticleGroup(String dimension, int cellX, int cellY, int cellZ,
                                 KikoWarehouses.TablePos station, boolean stonecutter) {}
    private record PreparedPoint(Vec3 position, ClientboundLevelParticlesPacket normal,
                                 ClientboundLevelParticlesPacket missing) {}
    private record Station(String dimension, KikoWarehouses.TablePos pos, boolean stonecutter) {}
    private record RenderPlan(Map<ParticleGroup, List<PreparedPoint>> groups, List<Station> stations) {}
    private record Viewer(UUID id, String dimension, BlockPos pos) {}
    private static final class ActiveDisplay {
        final CompletableFuture<RenderPlan> plan;
        final int endTick;
        final String label;
        boolean sending;
        ActiveDisplay(CompletableFuture<RenderPlan> plan, int endTick, String label) {
            this.plan = plan;
            this.endTick = endTick;
            this.label = label;
        }
    }

    private static ActiveDisplay activeDisplay;
    private record CachedWarehouses(Path path, long mainMtime, long mainSize, long walMtime, long walSize,
                                    List<KikoWarehouses.Warehouse> warehouses) {}
    private static volatile CachedWarehouses cachedWarehouses;
    private static volatile List<String> cachedSuggestionNames = List.of();
    private static volatile long cachedSuggestionsUntilNanos = 0L;

    private KikoWarehouseVisualizer() {}

    public static boolean hasAdminPermission(CommandSourceStack source) {
        if (source == null || !source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)) {
            return false;
        }
        var player = source.getPlayer();
        return player == null || player.createCommandSourceStack().permissions().hasPermission(Permissions.COMMANDS_ADMIN);
    }

    public static boolean isDisplaying() {
        return activeDisplay != null;
    }

    public static void close() {
        activeDisplay = null;
        cachedWarehouses = null;
        cachedSuggestionNames = List.of();
        cachedSuggestionsUntilNanos = 0L;
    }

    public static Path memoryDbPath() {
        return KikoTools.configuredPath("KIKO_MEMORY_DB", Path.of("kiko-memory.sqlite3"));
    }

    private static long safeMtime(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1L;
        } catch (IOException ignored) {
            return -1L;
        }
    }

    private static long safeSize(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.size(file) : -1L;
        } catch (IOException ignored) {
            return -1L;
        }
    }

    /**
     * 按主数据库文件与 WAL 日志的时间戳及长度缓存读取全部已登记仓库。
     */
    public static List<KikoWarehouses.Warehouse> loadWarehouses(Path dbPath) throws SQLException {
        Path normalized = dbPath.toAbsolutePath().normalize();
        Path wal = normalized.resolveSibling(normalized.getFileName() + "-wal");
        long mainMtime = safeMtime(normalized);
        long mainSize = safeSize(normalized);
        long walMtime = safeMtime(wal);
        long walSize = safeSize(wal);
        CachedWarehouses prev = cachedWarehouses;
        if (prev != null && prev.path().equals(normalized)
            && prev.mainMtime() == mainMtime && prev.mainSize() == mainSize
            && prev.walMtime() == walMtime && prev.walSize() == walSize) {
            return prev.warehouses();
        }
        if (mainMtime < 0L && walMtime < 0L) {
            return List.of();
        }
        try (Connection db = KikoTools.openMemoryDatabase(normalized)) {
            List<KikoWarehouses.Warehouse> loaded = List.copyOf(KikoWarehouses.loadAll(db));
            cachedWarehouses = new CachedWarehouses(
                normalized, safeMtime(normalized), safeSize(normalized), safeMtime(wal), safeSize(wal), loaded);
            return loaded;
        }
    }

    public static KikoWarehouses.Warehouse resolveWarehouse(Path dbPath, String nameOrAlias) throws SQLException {
        try (Connection db = KikoTools.openMemoryDatabase(dbPath)) {
            return KikoWarehouses.resolve(db, nameOrAlias);
        }
    }

    public static List<WarehouseEntry> inspectWarehouses(MinecraftServer server, List<KikoWarehouses.Warehouse> warehouses) {
        var entries = new ArrayList<WarehouseEntry>(warehouses.size());
        for (KikoWarehouses.Warehouse w : warehouses) {
            ServerLevel level = resolveLevel(server, w.dimension());
            var tableStatuses = new ArrayList<TableStatus>(w.craftingTables().size());
            for (KikoWarehouses.TablePos t : w.craftingTables()) {
                String state = inspectBlockState(level, t.x(), t.y(), t.z(), CraftingTableBlock.class);
                tableStatuses.add(new TableStatus(t.x(), t.y(), t.z(), state));
            }
            var stonecutterStatuses = new ArrayList<TableStatus>(w.stonecutters().size());
            for (KikoWarehouses.TablePos s : w.stonecutters()) {
                String state = inspectBlockState(level, s.x(), s.y(), s.z(), StonecutterBlock.class);
                stonecutterStatuses.add(new TableStatus(s.x(), s.y(), s.z(), state));
            }
            entries.add(new WarehouseEntry(
                w,
                KikoWarehouses.boundsOf(w.regions()),
                KikoWarehouses.effectiveBlocks(w.regions()),
                List.copyOf(tableStatuses),
                List.copyOf(stonecutterStatuses)
            ));
        }
        return List.copyOf(entries);
    }

    private static String inspectBlockState(ServerLevel level, int x, int y, int z, Class<? extends Block> blockClass) {
        if (level == null) return "unloaded";
        BlockPos pos = new BlockPos(x, y, z);
        if (!level.isInWorldBounds(pos) || !level.isLoaded(pos)) return "unloaded";
        return blockClass.isInstance(level.getBlockState(pos).getBlock()) ? "valid" : "missing";
    }

    private static ServerLevel resolveLevel(MinecraftServer server, String dimension) {
        if (server == null || dimension == null || dimension.isBlank()) return null;
        Identifier dimId = Identifier.tryParse(dimension.strip());
        return dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
    }

    public static int list(CommandSourceStack source) {
        List<KikoWarehouses.Warehouse> warehouses;
        try {
            warehouses = loadWarehouses(memoryDbPath());
        } catch (SQLException failure) {
            LOG.error("读取仓库列表失败", failure);
            KikoMessages.send(source, KikoMessages.error("读取仓库数据库失败，请检查服务端日志。"));
            return 0;
        }
        var entries = inspectWarehouses(source.getServer(), warehouses);
        boolean isAdmin = hasAdminPermission(source);
        KikoMessages.send(source, KikoMessages.warehouseListPanel(entries, isAdmin, isDisplaying()));
        return 1;
    }

    public static ParsedTarget parseShowTarget(String rawArg, List<KikoWarehouses.Warehouse> allWarehouses) {
        String trimmed = rawArg == null ? "" : rawArg.strip();
        if (trimmed.isEmpty() || trimmed.equals("*") || trimmed.equalsIgnoreCase("all") || trimmed.equals("全部")) {
            return new ParsedTarget("", true, DEFAULT_DURATION_SECONDS);
        }
        // 若存在完全同名的仓库（例如名称末尾本身带数字如「仓库 2」），优先精确匹配仓库名而非拆分末尾秒数。
        if (matchesAnyWarehouse(trimmed, allWarehouses)) {
            return new ParsedTarget(trimmed, false, DEFAULT_DURATION_SECONDS);
        }
        int lastSpace = trimmed.lastIndexOf(' ');
        if (lastSpace > 0) {
            String head = trimmed.substring(0, lastSpace).strip();
            String tail = trimmed.substring(lastSpace + 1).strip();
            try {
                int parsedSec = Integer.parseInt(tail);
                int clampedSec = Math.clamp(parsedSec, MIN_DURATION_SECONDS, MAX_DURATION_SECONDS);
                if (head.equals("*") || head.equalsIgnoreCase("all") || head.equals("全部")) {
                    return new ParsedTarget("", true, clampedSec);
                }
                return new ParsedTarget(head, false, clampedSec);
            } catch (NumberFormatException ignored) {
            }
        }
        return new ParsedTarget(trimmed, false, DEFAULT_DURATION_SECONDS);
    }

    private static boolean matchesAnyWarehouse(String key, List<KikoWarehouses.Warehouse> warehouses) {
        if (warehouses == null) return false;
        for (KikoWarehouses.Warehouse w : warehouses) {
            if (w.name().equalsIgnoreCase(key)) return true;
            for (String alias : w.aliases()) {
                if (alias.equalsIgnoreCase(key)) return true;
            }
        }
        return false;
    }

    public static int showAll(CommandSourceStack source, int durationSeconds) {
        if (!hasAdminPermission(source)) {
            KikoMessages.send(source, KikoMessages.error("只有管理员可以在世界中播放仓库范围粒子。"));
            return 0;
        }
        List<KikoWarehouses.Warehouse> warehouses;
        try {
            warehouses = loadWarehouses(memoryDbPath());
        } catch (SQLException failure) {
            LOG.error("读取仓库列表失败", failure);
            KikoMessages.send(source, KikoMessages.error("读取仓库数据库失败，请检查服务端日志。"));
            return 0;
        }
        if (warehouses.isEmpty()) {
            KikoMessages.send(source, KikoMessages.info("当前还没有已登记的仓库。"));
            return 0;
        }
        return startDisplay(source, warehouses, Math.clamp(durationSeconds, MIN_DURATION_SECONDS, MAX_DURATION_SECONDS),
            "全部 " + warehouses.size() + " 座仓库");
    }

    public static int showByCommand(CommandSourceStack source, String rawArg) {
        if (!hasAdminPermission(source)) {
            KikoMessages.send(source, KikoMessages.error("只有管理员可以在世界中播放仓库范围粒子。"));
            return 0;
        }
        List<KikoWarehouses.Warehouse> all;
        try {
            all = loadWarehouses(memoryDbPath());
        } catch (SQLException failure) {
            LOG.error("读取仓库数据库失败", failure);
            KikoMessages.send(source, KikoMessages.error("读取仓库数据库失败，请检查服务端日志。"));
            return 0;
        }
        if (all.isEmpty()) {
            KikoMessages.send(source, KikoMessages.info("当前还没有已登记的仓库。"));
            return 0;
        }
        ParsedTarget parsed = parseShowTarget(rawArg, all);
        if (parsed.all()) {
            return startDisplay(source, all, parsed.durationSeconds(), "全部 " + all.size() + " 座仓库");
        }
        KikoWarehouses.Warehouse matched = null;
        for (KikoWarehouses.Warehouse w : all) {
            if (w.name().equalsIgnoreCase(parsed.nameQuery())) {
                matched = w;
                break;
            }
            for (String alias : w.aliases()) {
                if (alias.equalsIgnoreCase(parsed.nameQuery())) {
                    matched = w;
                    break;
                }
            }
            if (matched != null) break;
        }
        if (matched == null) {
            KikoMessages.send(source, KikoMessages.error("找不到名为「" + parsed.nameQuery() + "」的仓库（可用 /kiko warehouse 查看全部仓库）。"));
            return 0;
        }
        return startDisplay(source, List.of(matched), parsed.durationSeconds(), "仓库「" + matched.name() + "」");
    }

    private static int startDisplay(CommandSourceStack source, List<KikoWarehouses.Warehouse> targets,
                                    int durationSeconds, String label) {
        MinecraftServer server = source.getServer();
        int endTick = server.getTickCount() + durationSeconds * 20;
        var warehouses = List.copyOf(targets);
        var plan = CompletableFuture.supplyAsync(() -> prepareParticles(warehouses));
        activeDisplay = new ActiveDisplay(plan, endTick, label);

        int tableCount = targets.stream().mapToInt(w -> w.craftingTables().size()).sum();
        int stonecutterCount = targets.stream().mapToInt(w -> w.stonecutters().size()).sum();
        String stationDesc;
        if (tableCount > 0 && stonecutterCount > 0) {
            stationDesc = "与 " + tableCount + " 个工作台、" + stonecutterCount + " 个切石机标记";
        } else if (tableCount > 0) {
            stationDesc = "与 " + tableCount + " 个工作台标记";
        } else if (stonecutterCount > 0) {
            stationDesc = "与 " + stonecutterCount + " 个切石机标记";
        } else {
            stationDesc = "（无工作台/切石机）";
        }
        var msg = KikoMessages.success("正在世界播放" + label + "的范围线框" + stationDesc
                + "（持续 " + durationSeconds + " 秒）  ")
            .append(KikoMessages.runBadge("停止粒子", "/kiko warehouse hide", KikoMessages.CORAL,
                "立即停止仓库范围粒子 (/kiko warehouse hide)"));
        KikoMessages.send(source, msg);
        return 1;
    }

    public static int stop(CommandSourceStack source) {
        if (!hasAdminPermission(source)) {
            KikoMessages.send(source, KikoMessages.error("只有管理员可以控制仓库范围粒子。"));
            return 0;
        }
        if (activeDisplay == null) {
            KikoMessages.send(source, KikoMessages.info("当前没有正在播放的仓库范围粒子。"));
            return 0;
        }
        String label = activeDisplay.label;
        activeDisplay = null;
        KikoMessages.send(source, KikoMessages.success("已停止播放" + label + "的粒子展示。"));
        return 1;
    }

    public static void tick(MinecraftServer server) {
        ActiveDisplay current = activeDisplay;
        if (current == null) return;
        int now = server.getTickCount();
        if (now >= current.endTick) {
            activeDisplay = null;
            return;
        }
        if (now % PULSE_INTERVAL_TICKS != 0 || current.sending || !current.plan.isDone()) return;
        if (current.plan.isCompletedExceptionally()) {
            activeDisplay = null;
            current.plan.whenComplete((ignored, error) ->
                LOG.warn("无法生成仓库粒子展示", error));
            return;
        }
        emitParticles(server, current, current.plan.join());
    }

    public static CompletableFuture<Suggestions> suggestTargets(CommandContext<CommandSourceStack> context,
                                                                SuggestionsBuilder builder) {
        long now = System.nanoTime();
        List<String> names = cachedSuggestionNames;
        if (now >= cachedSuggestionsUntilNanos) {
            var loaded = new ArrayList<String>();
            loaded.add("*");
            try {
                for (KikoWarehouses.Warehouse w : loadWarehouses(memoryDbPath())) {
                    loaded.add(w.name());
                }
            } catch (SQLException ignored) {
            }
            names = List.copyOf(loaded);
            cachedSuggestionNames = names;
            cachedSuggestionsUntilNanos = now + TimeUnit.SECONDS.toNanos(2);
        }
        return SharedSuggestionProvider.suggest(names, builder);
    }

    public static List<ParticlePoint> buildRenderPlan(List<KikoWarehouses.Warehouse> warehouses,
                                                      BiPredicate<String, KikoWarehouses.TablePos> isTableMissing) {
        return buildRenderPlan(warehouses, isTableMissing, null, MAX_PARTICLES_PER_PULSE);
    }

    public static List<ParticlePoint> buildRenderPlan(List<KikoWarehouses.Warehouse> warehouses,
                                                      BiPredicate<String, KikoWarehouses.TablePos> isTableMissing,
                                                      int maxPoints) {
        return buildRenderPlan(warehouses, isTableMissing, null, maxPoints);
    }

    /**
     * 构建仓库区域线框采样点与工作台/切石机信标粒子点集合，自动根据脉冲粒子预算缩放边线采样步长。
     */
    public static List<ParticlePoint> buildRenderPlan(List<KikoWarehouses.Warehouse> warehouses,
                                                      BiPredicate<String, KikoWarehouses.TablePos> isTableMissing,
                                                      BiPredicate<String, KikoWarehouses.TablePos> isStonecutterMissing,
                                                      int maxPoints) {
        if (warehouses == null || warehouses.isEmpty() || maxPoints <= 0) return List.of();

        double totalEdgeLength = 0.0;
        int fixedPoints = 0;
        for (KikoWarehouses.Warehouse w : warehouses) {
            for (KikoWarehouses.RegionBox r : w.regions()) {
                double dx = (double) r.x2() - r.x1() + 1.0;
                double dy = (double) r.y2() - r.y1() + 1.0;
                double dz = (double) r.z2() - r.z1() + 1.0;
                totalEdgeLength += 4.0 * (dx + dy + dz);
                if ("add".equals(r.op())) fixedPoints += 8;
            }
            fixedPoints += (w.craftingTables().size() + w.stonecutters().size()) * 28;
        }

        int edgeBudget = Math.max(48, maxPoints - fixedPoints);
        double step = Math.clamp(totalEdgeLength / edgeBudget, 0.5, 4.0);

        var out = new ArrayList<ParticlePoint>(Math.min(maxPoints, 1024));
        for (int wIdx = 0; wIdx < warehouses.size(); wIdx++) {
            KikoWarehouses.Warehouse w = warehouses.get(wIdx);
            int addColor = WAREHOUSE_PALETTE[wIdx % WAREHOUSE_PALETTE.length];
            String dim = w.dimension();

            for (KikoWarehouses.RegionBox r : w.regions()) {
                boolean isAdd = "add".equals(r.op());
                int color = isAdd ? addColor : COLOR_SUBTRACT;
                float scale = isAdd ? 1.1F : 0.95F;
                PointKind edgeKind = isAdd ? PointKind.REGION_EDGE : PointKind.SUBTRACT_EDGE;
                double minX = r.x1();
                double minY = r.y1();
                double minZ = r.z1();
                double maxX = r.x2() + 1.0;
                double maxY = r.y2() + 1.0;
                double maxZ = r.z2() + 1.0;

                if (isAdd) {
                    double[] xs = {minX, maxX};
                    double[] ys = {minY, maxY};
                    double[] zs = {minZ, maxZ};
                    for (double cx : xs) {
                        for (double cy : ys) {
                            for (double cz : zs) {
                                if (out.size() >= maxPoints) return List.copyOf(out);
                                out.add(new ParticlePoint(dim, cx, cy, cz, addColor, 1.3F, PointKind.REGION_CORNER));
                            }
                        }
                    }
                }
                appendWireframeEdges(out, dim, minX, minY, minZ, maxX, maxY, maxZ, step, color, scale, edgeKind, maxPoints);
                if (out.size() >= maxPoints) return List.copyOf(out);
            }

            for (KikoWarehouses.TablePos t : w.craftingTables()) {
                boolean missing = isTableMissing != null && isTableMissing.test(dim, t);
                int tableColor = missing ? COLOR_TABLE_MISSING : COLOR_TABLE_OK;
                appendStationMarker(out, dim, t, tableColor, PointKind.TABLE_EDGE, PointKind.TABLE_BEACON, maxPoints);
                if (out.size() >= maxPoints) return List.copyOf(out);
            }

            for (KikoWarehouses.TablePos s : w.stonecutters()) {
                boolean missing = isStonecutterMissing != null && isStonecutterMissing.test(dim, s);
                int scColor = missing ? COLOR_STONECUTTER_MISSING : COLOR_STONECUTTER_OK;
                appendStationMarker(out, dim, s, scColor, PointKind.STONECUTTER_EDGE, PointKind.STONECUTTER_BEACON, maxPoints);
                if (out.size() >= maxPoints) return List.copyOf(out);
            }
        }
        return List.copyOf(out);
    }

    private static void appendStationMarker(List<ParticlePoint> out, String dim, KikoWarehouses.TablePos pos,
                                            int color, PointKind edgeKind, PointKind beaconKind, int maxPoints) {
        double minX = pos.x() - 0.03;
        double minY = pos.y() - 0.03;
        double minZ = pos.z() - 0.03;
        double maxX = pos.x() + 1.03;
        double maxY = pos.y() + 1.03;
        double maxZ = pos.z() + 1.03;
        int first = out.size();
        appendWireframeEdges(out, dim, minX, minY, minZ, maxX, maxY, maxZ, 0.5, color, 1.25F, edgeKind, maxPoints);
        double cx = pos.x() + 0.5;
        double cz = pos.z() + 0.5;
        for (double h = 1.15; h <= 2.65 && out.size() < maxPoints; h += 0.5) {
            out.add(new ParticlePoint(dim, cx, pos.y() + h, cz, color, 1.2F, beaconKind));
        }
        for (int i = first; i < out.size(); i++) {
            var p = out.get(i);
            out.set(i, new ParticlePoint(dim, p.x(), p.y(), p.z(), color, p.scale(), p.kind(), pos));
        }
    }

    private static void appendWireframeEdges(List<ParticlePoint> out,
                                             String dim,
                                             double minX, double minY, double minZ,
                                             double maxX, double maxY, double maxZ,
                                             double step,
                                             int rgb,
                                             float scale,
                                             PointKind kind,
                                             int maxPoints) {
        double[] ys = {minY, maxY};
        double[] zs = {minZ, maxZ};
        for (double y : ys) {
            for (double z : zs) {
                sampleSegment(out, dim, minX, y, z, maxX, y, z, step, rgb, scale, kind, maxPoints);
                if (out.size() >= maxPoints) return;
            }
        }
        double[] xs = {minX, maxX};
        for (double x : xs) {
            for (double z : zs) {
                sampleSegment(out, dim, x, minY, z, x, maxY, z, step, rgb, scale, kind, maxPoints);
                if (out.size() >= maxPoints) return;
            }
        }
        for (double x : xs) {
            for (double y : ys) {
                sampleSegment(out, dim, x, y, minZ, x, y, maxZ, step, rgb, scale, kind, maxPoints);
                if (out.size() >= maxPoints) return;
            }
        }
    }

    private static void sampleSegment(List<ParticlePoint> out,
                                      String dim,
                                      double x1, double y1, double z1,
                                      double x2, double y2, double z2,
                                      double step,
                                      int rgb,
                                      float scale,
                                      PointKind kind,
                                      int maxPoints) {
        double len = Math.sqrt((x2 - x1) * (x2 - x1) + (y2 - y1) * (y2 - y1) + (z2 - z1) * (z2 - z1));
        int segments = Math.max(1, (int) Math.ceil(len / Math.max(0.25, step)));
        for (int i = 0; i <= segments && out.size() < maxPoints; i++) {
            double t = (double) i / segments;
            out.add(new ParticlePoint(
                dim,
                x1 + (x2 - x1) * t,
                y1 + (y2 - y1) * t,
                z1 + (z2 - z1) * t,
                rgb,
                scale,
                kind
            ));
        }
    }

    private static RenderPlan prepareParticles(List<KikoWarehouses.Warehouse> targets) {
        var groups = new LinkedHashMap<ParticleGroup, List<PreparedPoint>>();
        for (var p : buildRenderPlan(targets, null)) {
            boolean stonecutter = p.kind() == PointKind.STONECUTTER_BEACON || p.kind() == PointKind.STONECUTTER_EDGE;
            var group = new ParticleGroup(p.dimension(), (int) Math.floor(p.x()) >> 4, (int) Math.floor(p.y()) >> 4,
                (int) Math.floor(p.z()) >> 4, p.station(), stonecutter);
            var normal = particlePacket(p, false);
            groups.computeIfAbsent(group, k -> new ArrayList<>()).add(new PreparedPoint(
                new Vec3(p.x(), p.y(), p.z()), normal, p.station() == null ? normal : particlePacket(p, true)));
        }
        var stations = groups.keySet().stream().filter(g -> g.station() != null)
            .map(g -> new Station(g.dimension(), g.station(), g.stonecutter())).distinct().toList();
        return new RenderPlan(groups, stations);
    }

    private static ClientboundLevelParticlesPacket particlePacket(ParticlePoint p, boolean missing) {
        var type = switch (p.kind()) {
            case REGION_CORNER -> ParticleTypes.END_ROD;
            case TABLE_BEACON -> missing ? ParticleTypes.FLAME : ParticleTypes.HAPPY_VILLAGER;
            case STONECUTTER_BEACON -> missing ? ParticleTypes.FLAME : ParticleTypes.SOUL_FIRE_FLAME;
            default -> new DustParticleOptions(missing ? COLOR_TABLE_MISSING : p.rgb(), p.scale());
        };
        float spread = p.kind() == PointKind.TABLE_BEACON || p.kind() == PointKind.STONECUTTER_BEACON ? 0.04F : 0F;
        return new ClientboundLevelParticlesPacket(type, true, true, p.x(), p.y(), p.z(), spread, spread, spread, 0F, 1);
    }

    private static void emitParticles(MinecraftServer server, ActiveDisplay display, RenderPlan plan) {
        var viewers = server.getPlayerList().getPlayers().stream().map(p ->
            new Viewer(p.getUUID(), p.level().dimension().identifier().toString(), p.blockPosition())).toList();
        if (viewers.isEmpty()) return;
        var missing = new HashSet<Station>();
        for (var station : plan.stations()) {
            var level = resolveLevel(server, station.dimension());
            if (level == null || level.players().isEmpty()) continue;
            var p = station.pos();
            if ("missing".equals(inspectBlockState(level, p.x(), p.y(), p.z(),
                station.stonecutter() ? StonecutterBlock.class : CraftingTableBlock.class))) missing.add(station);
        }
        display.sending = true;
        CompletableFuture.supplyAsync(() -> visiblePackets(plan, viewers, missing)).whenComplete((bundles, error) ->
            server.execute(() -> {
                display.sending = false;
                if (activeDisplay != display || server.getTickCount() >= display.endTick) return;
                if (error != null) {
                    activeDisplay = null;
                    LOG.warn("无法生成仓库粒子数据包", error);
                    return;
                }
                bundles.forEach((viewer, packet) -> {
                    var player = server.getPlayerList().getPlayer(viewer.id());
                    if (player != null && player.level().dimension().identifier().toString().equals(viewer.dimension())
                        && player.blockPosition().distSqr(viewer.pos()) <= 16 * 16) player.connection.send(packet);
                });
            }));
    }

    private static Map<Viewer, ClientboundBundlePacket> visiblePackets(RenderPlan plan, List<Viewer> viewers,
                                                                       Set<Station> missing) {
        var bundles = new HashMap<Viewer, ClientboundBundlePacket>();
        for (var viewer : viewers) {
            var eye = viewer.pos();
            var packets = new ArrayList<Packet<? super ClientGamePacketListener>>();
            for (var entry : plan.groups().entrySet()) {
                var group = entry.getKey();
                if (!viewer.dimension().equals(group.dimension())
                    || Math.abs((eye.getX() >> 4) - group.cellX()) > 32
                    || Math.abs((eye.getY() >> 4) - group.cellY()) > 32
                    || Math.abs((eye.getZ() >> 4) - group.cellZ()) > 32) continue;
                var pos = group.station();
                boolean absent = pos != null && missing.contains(new Station(group.dimension(), pos, group.stonecutter()));
                for (var point : entry.getValue()) {
                    if (eye.closerToCenterThan(point.position(), 512)) packets.add(absent ? point.missing() : point.normal());
                }
            }
            if (!packets.isEmpty()) bundles.put(viewer, new ClientboundBundlePacket(packets));
        }
        return bundles;
    }
}
