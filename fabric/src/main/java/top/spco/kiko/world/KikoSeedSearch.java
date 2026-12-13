package top.spco.kiko.world;

import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.slf4j.Logger;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * 纯种子与气候噪声世界生成定位器统一门面（结构与多结构刷怪聚落、生物群系、史莱姆区块与农场选址、紫水晶母岩等地物定位）。
 * <p>所有计算在独立守护线程池离线执行，零区块加载或落盘生成，且绝不向返回结果泄露原始世界种子。
 * 具体算法实现分别拆分至 {@link KikoStructureLocator}、{@link KikoBiomeLocator}、{@link KikoSlimeLocator} 与 {@link KikoFeatureLocator}。
 */
public final class KikoSeedSearch {
    private static final Logger LOG = LogUtils.getLogger();

    public static final int MAX_STRUCTURE_RADIUS = 50_000;
    public static final int MAX_BIOME_RADIUS = 24_000;
    public static final int MAX_SLIME_RADIUS = 32_000;
    public static final int MAX_FEATURE_RADIUS = 16_000;
    public static final int MAX_RESULTS = 32;

    static final long CLUSTER_TIME_BUDGET_NS = TimeUnit.SECONDS.toNanos(2);
    static final long SEARCH_TIME_BUDGET_NS = TimeUnit.SECONDS.toNanos(8);
    static final int MAX_COORD_BOUND = 29_999_984;

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
        Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)),
        r -> {
            Thread t = new Thread(r, "kiko-seed-search");
            t.setDaemon(true);
            return t;
        }
    );

    /** 装饰地物在群系生成阶段表中的步序与特征索引信息。 */
    public record FeatureStepInfo(
        Identifier id,
        Holder<PlacedFeature> holder,
        PlacedFeature placed,
        int stepOrdinal,
        int featureIndex,
        String stepName,
        Integer rarityChance
    ) {}

    record SearchOrigin(int x, int y, int z, String source) {}

    record LevelContext(
        String dimensionId,
        ResourceKey<Level> dimensionKey,
        long seed,
        HolderLookup.Provider registryAccess,
        ChunkGenerator generator,
        ChunkGeneratorStructureState structureState,
        RandomState randomState,
        BiomeSource biomeSource,
        StructureTemplateManager templateManager,
        LevelHeightAccessor heightAccessor,
        SearchOrigin origin
    ) {}

    private record CapturedResult(LevelContext ctx, String error) {}

    private static final class CancellableSearchFuture<T> extends CompletableFuture<T> {
        private final AtomicBoolean cancelledFlag;

        CancellableSearchFuture(AtomicBoolean cancelledFlag) {
            this.cancelledFlag = cancelledFlag;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelledFlag.set(true);
            return super.cancel(mayInterruptIfRunning);
        }
    }

    private KikoSeedSearch() {}

    public static boolean isSeedSearchTool(String name) {
        return "locate_structures".equals(name)
            || "locate_biomes".equals(name)
            || "find_slime_chunks".equals(name)
            || "locate_features".equals(name);
    }

    public static boolean isSlimeChunk(long worldSeed, int chunkX, int chunkZ) {
        return KikoSlimeLocator.isSlimeChunk(worldSeed, chunkX, chunkZ);
    }

    // ======================== 1. 结构与多结构聚落定位 ========================

    public static Object locateStructures(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        String intErr = checkOptionalInts(args,
            "center_x", "center_y", "center_z", "radius", "limit",
            "min_fortress_crossings", "min_cluster_size", "cluster_radius");
        if (intErr != null) return Map.of("error", intErr);

        String mode = KikoWorldJson.stringArg(args, "mode", "nearest");
        var resolved = captureLevelContext(source, actor, args);
        if (resolved.error != null) return Map.of("error", resolved.error);
        LevelContext ctx = resolved.ctx;

        Registry<Structure> structureReg = ((RegistryAccess) ctx.registryAccess).lookupOrThrow(Registries.STRUCTURE);
        if ("list_types".equals(mode)) {
            return KikoStructureLocator.listAvailableStructures(ctx, structureReg);
        }

        String rawTarget = KikoWorldJson.stringArg(args, "structure", "");
        if (rawTarget.isEmpty()) {
            return Map.of("error", "请提供要搜索的结构名称或标签（如 village、ancient_city、fortress、end_city；不确定可传 mode=\"list_types\" 查看）。");
        }
        Set<Holder<Structure>> targetHolders = KikoStructureLocator.resolveStructureTargets(structureReg, rawTarget);
        if (targetHolders.isEmpty()) {
            return Map.of("error", "未找到匹配「" + rawTarget + "」的结构，可调用 locate_structures(mode=\"list_types\") 查看当前支持的结构列表。");
        }

        List<Holder<StructureSet>> matchingSets = new ArrayList<>();
        for (Holder<StructureSet> setHolder : ctx.structureState.possibleStructureSets()) {
            boolean anyMatch = false;
            for (var entry : setHolder.value().structures()) {
                if (targetHolders.contains(entry.structure())) {
                    anyMatch = true;
                    break;
                }
            }
            if (anyMatch) matchingSets.add(setHolder);
        }
        if (matchingSets.isEmpty()) {
            return Map.of(
                "error", "结构「" + rawTarget + "」不在维度 " + ctx.dimensionId + " 中生成，请指定正确的 dimension（如主世界 minecraft:overworld、下界 minecraft:the_nether、末地 minecraft:the_end）。",
                "dimension", ctx.dimensionId
            );
        }

        int defaultRadius = "cluster".equals(mode) ? 16_000 : 8_000;
        int radius = Mth.clamp(positiveIntArg(args, "radius", defaultRadius), 64, MAX_STRUCTURE_RADIUS);
        int limit = Mth.clamp(positiveIntArg(args, "limit", 5), 1, MAX_RESULTS);
        boolean requireEndShip = KikoWorldJson.boolArg(args, "require_end_ship", false);
        boolean requireIglooBasement = KikoWorldJson.boolArg(args, "require_igloo_basement", false);
        int minFortressCrossings = Mth.clamp(KikoWorldJson.intArg(args, "min_fortress_crossings", 0), 0, 12);
        int minClusterSize = Mth.clamp(positiveIntArg(args, "min_cluster_size", 2), 2, 8);
        int clusterRadius = Mth.clamp(positiveIntArg(args, "cluster_radius", 128), 32, 512);

        // 在主线程预先初始化同心圆环结构坐标缓存，确保后台只读访问线程安全
        ctx.structureState.ensureStructuresGenerated();

        return submitSearch(cancelled -> KikoStructureLocator.runStructureSearch(
            ctx, structureReg, matchingSets, targetHolders, mode, radius, limit,
            requireEndShip, requireIglooBasement, minFortressCrossings,
            minClusterSize, clusterRadius, cancelled
        ));
    }

    // ======================== 2. 生物群系定位 ========================

    public static Object locateBiomes(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        String intErr = checkOptionalInts(args,
            "center_x", "center_y", "center_z", "radius", "step", "limit", "min_separation");
        if (intErr != null) return Map.of("error", intErr);

        String mode = KikoWorldJson.stringArg(args, "mode", "nearest");
        var resolved = captureLevelContext(source, actor, args);
        if (resolved.error != null) return Map.of("error", resolved.error);
        LevelContext ctx = resolved.ctx;

        Registry<Biome> biomeReg = ((RegistryAccess) ctx.registryAccess).lookupOrThrow(Registries.BIOME);
        Set<Holder<Biome>> possibleInDim = ctx.biomeSource.possibleBiomes();

        if ("list_types".equals(mode)) {
            var list = new ArrayList<String>();
            for (Holder<Biome> h : possibleInDim) list.add(holderId(h));
            Collections.sort(list);
            return Map.of("dimension", ctx.dimensionId, "count", list.size(), "biomes", list);
        }

        String rawBiome = KikoWorldJson.stringArg(args, "biome", "");
        if (rawBiome.isEmpty()) {
            return Map.of("error", "请提供要查找的生物群系 ID 或标签（如 cherry_grove、mushroom_fields、pale_garden、deep_dark、#minecraft:is_badlands）。");
        }
        Set<Holder<Biome>> targets = KikoBiomeLocator.resolveBiomeTargets(biomeReg, rawBiome);
        if (targets.isEmpty()) {
            return Map.of("error", "未知的生物群系或标签「" + rawBiome + "」，可调用 locate_biomes(mode=\"list_types\") 查看可用群系。");
        }
        targets.retainAll(possibleInDim);
        if (targets.isEmpty()) {
            return Map.of(
                "error", "群系「" + rawBiome + "」不在维度 " + ctx.dimensionId + " 中生成，请指定正确的 dimension。",
                "dimension", ctx.dimensionId
            );
        }

        int radius = Mth.clamp(positiveIntArg(args, "radius", 8_000), 64, MAX_BIOME_RADIUS);
        int step = Mth.clamp(positiveIntArg(args, "step", 32), 8, 128);
        int limit = Mth.clamp(positiveIntArg(args, "limit", 3), 1, 16);
        int minSeparation = Mth.clamp(KikoWorldJson.intArg(args, "min_separation", limit > 1 ? 256 : 0), 0, 4096);

        return submitSearch(cancelled -> KikoBiomeLocator.runBiomeSearch(
            ctx, targets, radius, step, limit, minSeparation, cancelled));
    }

    // ======================== 3. 史莱姆区块与多区块农场选址 ========================

    public static Object findSlimeChunks(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        String intErr = checkOptionalInts(args,
            "center_x", "center_y", "center_z", "radius", "limit", "grid_radius", "box_size", "min_slime_chunks");
        if (intErr != null) return Map.of("error", intErr);

        // 史莱姆区块仅在主世界生效；未指定维度时自动默认为主世界
        JsonObject adjusted = args == null ? new JsonObject() : args.deepCopy();
        if (KikoWorldJson.stringArg(adjusted, "dimension", "").isEmpty()) {
            adjusted.addProperty("dimension", "minecraft:overworld");
        }
        var resolved = captureLevelContext(source, actor, adjusted);
        if (resolved.error != null) return Map.of("error", resolved.error);
        LevelContext ctx = resolved.ctx;
        if (ctx.dimensionKey != Level.OVERWORLD) {
            return Map.of("error", "史莱姆区块仅在主世界（minecraft:overworld）生效。");
        }

        String mode = KikoWorldJson.stringArg(args, "mode", "nearest");
        int radius = Mth.clamp(positiveIntArg(args, "radius", "cluster".equals(mode) ? 8_000 : 1_024), 16, MAX_SLIME_RADIUS);
        int limit = Mth.clamp(positiveIntArg(args, "limit", 5), 1, MAX_RESULTS);
        int gridRadius = Mth.clamp(KikoWorldJson.intArg(args, "grid_radius", 4), 0, 8);
        String clusterType = KikoWorldJson.stringArg(args, "cluster_type", "contiguous_box");
        int boxSize = Mth.clamp(positiveIntArg(args, "box_size", 2), 2, 4);
        int minSlimeChunks = Mth.clamp(positiveIntArg(args, "min_slime_chunks", 18), 2, 64);

        return submitSearch(cancelled -> KikoSlimeLocator.runSlimeSearch(
            ctx, mode, radius, limit, gridRadius, clusterType, boxSize, minSlimeChunks, cancelled));
    }

    // ======================== 4. 装饰性地物定位 ========================

    public static Object locateFeatures(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        String intErr = checkOptionalInts(args,
            "center_x", "center_y", "center_z", "radius", "limit", "min_cluster_size", "cluster_radius");
        if (intErr != null) return Map.of("error", intErr);

        String mode = KikoWorldJson.stringArg(args, "mode", "nearest");
        var resolved = captureLevelContext(source, actor, args);
        if (resolved.error != null) return Map.of("error", resolved.error);
        LevelContext ctx = resolved.ctx;

        String rawFeature = KikoWorldJson.stringArg(args, "feature", "");
        int radius = Mth.clamp(positiveIntArg(args, "radius", "cluster".equals(mode) ? 4_096 : 2_048), 32, MAX_FEATURE_RADIUS);
        int limit = Mth.clamp(positiveIntArg(args, "limit", 5), 1, MAX_RESULTS);
        int minClusterSize = Mth.clamp(positiveIntArg(args, "min_cluster_size", 3), 2, 12);
        int clusterRadius = Mth.clamp(positiveIntArg(args, "cluster_radius", 96), 16, 128);

        return submitSearch(cancelled -> KikoFeatureLocator.locateFeatures(
            ctx, mode, rawFeature, radius, limit, minClusterSize, clusterRadius, cancelled));
    }

    // ======================== 维度上下文捕获、异步派发与坐标辅助 ========================

    private static CapturedResult captureLevelContext(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        MinecraftServer server = source.getServer();
        ServerPlayer player = source.getPlayer();
        KikoPlayer kiko = actor != null ? actor : KikoPlayer.online(server);

        String rawDim = KikoWorldJson.stringArg(args, "dimension", "");
        ServerLevel targetLevel;
        if (!rawDim.isEmpty()) {
            Identifier dimId = parseId(rawDim);
            targetLevel = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (targetLevel == null) {
                return new CapturedResult(null, "找不到已加载的维度：" + rawDim);
            }
        } else if (player != null) {
            targetLevel = player.level();
        } else if (kiko != null) {
            targetLevel = kiko.level();
        } else {
            targetLevel = server.overworld();
        }

        boolean useCustom = KikoWorldJson.boolArg(args, "use_custom_center", false);
        SearchOrigin origin;
        if (useCustom) {
            origin = new SearchOrigin(
                KikoWorldJson.intArg(args, "center_x", 0),
                KikoWorldJson.intArg(args, "center_y", 64),
                KikoWorldJson.intArg(args, "center_z", 0),
                "custom"
            );
        } else {
            ServerPlayer refEntity = player != null ? player : kiko;
            if (refEntity != null && refEntity.level() == targetLevel) {
                origin = new SearchOrigin(
                    Mth.floor(refEntity.getX()),
                    Mth.floor(refEntity.getY()),
                    Mth.floor(refEntity.getZ()),
                    player != null ? "player:" + player.getGameProfile().name() : "kiko"
                );
            } else if (refEntity != null
                && refEntity.level().dimension() == Level.OVERWORLD
                && targetLevel.dimension() == Level.NETHER) {
                origin = new SearchOrigin(
                    Math.floorDiv(Mth.floor(refEntity.getX()), 8),
                    64,
                    Math.floorDiv(Mth.floor(refEntity.getZ()), 8),
                    "overworld_scaled_to_nether"
                );
            } else if (refEntity != null
                && refEntity.level().dimension() == Level.NETHER
                && targetLevel.dimension() == Level.OVERWORLD) {
                long scaledX = Math.clamp((long) Mth.floor(refEntity.getX()) * 8L, -MAX_COORD_BOUND, MAX_COORD_BOUND);
                long scaledZ = Math.clamp((long) Mth.floor(refEntity.getZ()) * 8L, -MAX_COORD_BOUND, MAX_COORD_BOUND);
                origin = new SearchOrigin((int) scaledX, 64, (int) scaledZ, "nether_scaled_to_overworld");
            } else if (targetLevel.dimension() == Level.OVERWORLD) {
                BlockPos spawn = targetLevel.getRespawnData().pos();
                origin = new SearchOrigin(spawn.getX(), spawn.getY(), spawn.getZ(), "world_spawn");
            } else {
                origin = new SearchOrigin(0, 64, 0, "dimension_origin");
            }
        }

        var chunkSource = targetLevel.getChunkSource();
        ChunkGenerator generator = chunkSource.getGenerator();
        int minY = generator.getMinY();
        int maxY = minY + generator.getGenDepth() - 1;
        origin = new SearchOrigin(
            Mth.clamp(origin.x, -MAX_COORD_BOUND, MAX_COORD_BOUND),
            Mth.clamp(origin.y, minY, maxY),
            Mth.clamp(origin.z, -MAX_COORD_BOUND, MAX_COORD_BOUND),
            origin.source
        );
        LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(minY, generator.getGenDepth());

        return new CapturedResult(new LevelContext(
            targetLevel.dimension().identifier().toString(),
            targetLevel.dimension(),
            targetLevel.getSeed(),
            server.registryAccess(),
            generator,
            chunkSource.getGeneratorState(),
            chunkSource.randomState(),
            generator.getBiomeSource(),
            server.getStructureTemplateManager(),
            heightAccessor,
            origin
        ), null);
    }

    private static CompletableFuture<Map<String, Object>> submitSearch(Function<AtomicBoolean, Map<String, Object>> task) {
        var cancelled = new AtomicBoolean(false);
        var future = new CancellableSearchFuture<Map<String, Object>>(cancelled);
        EXECUTOR.execute(() -> {
            if (cancelled.get()) {
                future.complete(Map.of("status", "interrupted"));
                return;
            }
            try {
                future.complete(task.apply(cancelled));
            } catch (Exception failure) {
                LOG.warn("种子世界生成搜索异常", failure);
                future.complete(Map.of("error", "世界生成计算失败，请检查参数范围或服务端日志。"));
            } catch (Throwable fatal) {
                future.completeExceptionally(fatal);
                throw fatal;
            }
        });
        return future;
    }

    private static String checkOptionalInts(JsonObject args, String... keys) {
        if (args == null) return null;
        for (String key : keys) {
            if (args.has(key) && !args.get(key).isJsonNull() && KikoWorldJson.intArg(args, key) == null) {
                return "参数 " + key + " 必须为有效整数（不支持小数）。";
            }
        }
        return null;
    }

    private static int positiveIntArg(JsonObject args, String key, int defaultValue) {
        int val = KikoWorldJson.intArg(args, key, defaultValue);
        return val > 0 ? val : defaultValue;
    }

    static void appendCrossDimensionCoords(Map<String, Object> row, ResourceKey<Level> dim, int x, int z) {
        if (dim == Level.OVERWORLD) {
            row.put("nether_portal", List.of(Math.floorDiv(x, 8), Math.floorDiv(z, 8)));
        } else if (dim == Level.NETHER) {
            long ox = Math.clamp((long) x * 8L, -MAX_COORD_BOUND, MAX_COORD_BOUND);
            long oz = Math.clamp((long) z * 8L, -MAX_COORD_BOUND, MAX_COORD_BOUND);
            row.put("overworld_equivalent", List.of((int) ox, (int) oz));
        }
    }

    /**
     * 将水平位移转换为中文八方位描述。
     */
    public static String compassDirection(int dx, int dz) {
        if (dx == 0 && dz == 0) return "原地";
        double deg = Math.toDegrees(Math.atan2(dz, dx)); // 0=正东(+X), -90=正北(-Z), +90=正南(+Z), +-180=正西(-X)
        if (deg >= -22.5 && deg < 22.5) return "正东 (+X)";
        if (deg >= 22.5 && deg < 67.5) return "东南 (+X, +Z)";
        if (deg >= 67.5 && deg < 112.5) return "正南 (+Z)";
        if (deg >= 112.5 && deg < 157.5) return "西南 (-X, +Z)";
        if (deg >= -67.5 && deg < -22.5) return "东北 (+X, -Z)";
        if (deg >= -112.5 && deg < -67.5) return "正北 (-Z)";
        if (deg >= -157.5 && deg < -112.5) return "西北 (-X, -Z)";
        return "正西 (-X)";
    }

    static Identifier parseId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.strip().toLowerCase(Locale.ROOT);
        return clean.contains(":") ? Identifier.tryParse(clean) : Identifier.tryParse("minecraft:" + clean);
    }

    static String holderId(Holder<?> holder) {
        return holder.unwrapKey().map(k -> k.identifier().toString()).orElseGet(holder::getRegisteredName);
    }

    static double distSq(int x1, int z1, int x2, int z2) {
        double dx = (double) x1 - x2;
        double dz = (double) z1 - z2;
        return dx * dx + dz * dz;
    }

    static double dist3dSq(BlockPos a, BlockPos b) {
        double dx = (double) a.getX() - b.getX();
        double dy = (double) a.getY() - b.getY();
        double dz = (double) a.getZ() - b.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    // ======================== 单元测试无头钩子 ========================

    static Map<String, Object> testSlimeSearch(
        long seed, int centerX, int centerZ, String mode, int radius, int limit,
        int gridRadius, String clusterType, int boxSize, int minSlimeChunks
    ) {
        var dummyCtx = new LevelContext(
            "minecraft:overworld", Level.OVERWORLD, seed,
            null, null, null, null, null, null,
            LevelHeightAccessor.create(-64, 384),
            new SearchOrigin(centerX, 64, centerZ, "test")
        );
        return KikoSlimeLocator.runSlimeSearch(dummyCtx, mode, radius, limit, gridRadius, clusterType, boxSize, minSlimeChunks, new AtomicBoolean());
    }

    static Map<String, Object> testBiomeSearch(
        HolderLookup.Provider lookup,
        ChunkGenerator generator,
        RandomState randomState,
        long seed,
        int centerX, int centerZ,
        Set<Holder<Biome>> targets,
        int radius, int step, int limit, int minSeparation
    ) {
        var ctx = new LevelContext(
            "minecraft:overworld", Level.OVERWORLD, seed,
            lookup, generator, null, randomState, generator.getBiomeSource(), null,
            LevelHeightAccessor.create(generator.getMinY(), generator.getGenDepth()),
            new SearchOrigin(centerX, 64, centerZ, "test")
        );
        return KikoBiomeLocator.runBiomeSearch(ctx, targets, radius, step, limit, minSeparation, new AtomicBoolean());
    }

    static Map<String, Object> testFeatureSearch(
        HolderLookup.Provider lookup,
        ChunkGenerator generator,
        RandomState randomState,
        long seed,
        int centerX, int centerZ,
        String rawFeature,
        String mode,
        int radius, int limit, int minClusterSize, int clusterRadius
    ) {
        var ctx = new LevelContext(
            "minecraft:overworld", Level.OVERWORLD, seed,
            lookup, generator, null, randomState, generator.getBiomeSource(), null,
            LevelHeightAccessor.create(generator.getMinY(), generator.getGenDepth()),
            new SearchOrigin(centerX, 64, centerZ, "test")
        );
        Map<Identifier, FeatureStepInfo> idx = KikoFeatureLocator.getOrBuildFeatureIndex(ctx);
        List<FeatureStepInfo> targets = KikoFeatureLocator.resolveFeatureTargets(idx, rawFeature);
        return KikoFeatureLocator.runFeatureSearch(ctx, targets, mode, radius, limit, minClusterSize, clusterRadius, new AtomicBoolean());
    }

    static Map<Identifier, FeatureStepInfo> testBuildFeatureIndex(
        HolderLookup.Provider lookup,
        ChunkGenerator generator
    ) {
        var ctx = new LevelContext(
            "minecraft:overworld", Level.OVERWORLD, 0L,
            lookup, generator, null, null, generator.getBiomeSource(), null,
            LevelHeightAccessor.create(generator.getMinY(), generator.getGenDepth()),
            new SearchOrigin(0, 64, 0, "test")
        );
        return KikoFeatureLocator.getOrBuildFeatureIndex(ctx);
    }

    static List<Map<String, Object>> testClusterFinder(List<BlockPos> structurePositions, int clusterRadius, int minClusterSize, int limit) {
        var ctx = new LevelContext(
            "minecraft:overworld", Level.OVERWORLD, 0L,
            null, null, null, null, null, null,
            LevelHeightAccessor.create(-64, 384),
            new SearchOrigin(0, 64, 0, "test")
        );
        var hits = new ArrayList<KikoStructureLocator.StructureHit>(structurePositions.size());
        for (BlockPos p : structurePositions) {
            hits.add(new KikoStructureLocator.StructureHit(
                "minecraft:swamp_hut", p, new ChunkPos(p.getX() >> 4, p.getZ() >> 4), Math.hypot(p.getX(), p.getZ()),
                "minecraft:swamp", null, null, null, null, null, null));
        }
        return KikoStructureLocator.findStructureClusters(ctx, hits, clusterRadius, minClusterSize, limit, new AtomicBoolean(), Long.MAX_VALUE);
    }
}
