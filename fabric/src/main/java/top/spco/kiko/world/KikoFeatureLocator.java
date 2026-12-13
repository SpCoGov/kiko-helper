package top.spco.kiko.world;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.BlockPredicateFilter;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.FixedPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.OffsetPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RandomChancePlacement;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.placement.RepeatingPlacement;
import net.minecraft.world.level.levelgen.placement.SurfaceWaterDepthFilter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 装饰性地物（{@link PlacedFeature}）独立种子重演定位器：
 * 通过 {@link FeatureSorter} 建立生成步序索引，基于 {@link XoroshiroRandomSource} 精确复现放置修饰器链
 * 与基础地形柱验证（支持紫水晶母岩洞、沙漠水井、含煤/含钻化石与刷怪笼地牢定位及多母岩聚落求解）。
 */
final class KikoFeatureLocator {
    private static final Map<ChunkGenerator, Map<Identifier, KikoSeedSearch.FeatureStepInfo>> FEATURE_INDEX_CACHE =
        Collections.synchronizedMap(new WeakHashMap<>());

    private KikoFeatureLocator() {}

    private record FeatureHit(String id, BlockPos pos, ChunkPos chunkPos, double horizDist, String biome, String confidence) {}

    private record HolderLookupFeatureHelper(Map<PlacedFeature, Holder<PlacedFeature>> byValue) {
        static HolderLookupFeatureHelper from(HolderLookup.Provider provider) {
            var map = new IdentityHashMap<PlacedFeature, Holder<PlacedFeature>>();
            var lookup = provider.lookupOrThrow(Registries.PLACED_FEATURE);
            lookup.listElements().forEach(ref -> map.putIfAbsent(ref.value(), ref));
            return new HolderLookupFeatureHelper(map);
        }

        Holder<PlacedFeature> holderFor(PlacedFeature pf) {
            return byValue.get(pf);
        }
    }

    /**
     * 执行地物列表展示或按指定模式搜索目标装饰地物。
     */
    static Map<String, Object> locateFeatures(
        KikoSeedSearch.LevelContext ctx,
        String mode,
        String rawFeature,
        int radius,
        int limit,
        int minClusterSize,
        int clusterRadius,
        AtomicBoolean cancelled
    ) {
        Map<Identifier, KikoSeedSearch.FeatureStepInfo> featureIndex = getOrBuildFeatureIndex(ctx);
        if ("list_types".equals(mode)) {
            var notable = new ArrayList<Map<String, Object>>();
            var allIds = new ArrayList<String>(featureIndex.size());
            for (KikoSeedSearch.FeatureStepInfo info : featureIndex.values()) {
                String idStr = info.id().toString();
                allIds.add(idStr);
                if (info.rarityChance() != null
                    || idStr.contains("geode")
                    || idStr.contains("fossil")
                    || idStr.contains("well")
                    || idStr.contains("monster_room")
                    || idStr.contains("end_island")
                    || idStr.contains("blue_ice")) {
                    var item = new LinkedHashMap<String, Object>();
                    item.put("feature", idStr);
                    item.put("step", info.stepName());
                    if (info.rarityChance() != null) item.put("rarity_one_in_chunks", info.rarityChance());
                    notable.add(item);
                }
            }
            Collections.sort(allIds);
            var out = new LinkedHashMap<String, Object>();
            out.put("dimension", ctx.dimensionId());
            out.put("notable_features", notable);
            out.put("total_indexed_features", allIds.size());
            out.put("all_features", allIds);
            return out;
        }

        if (rawFeature.isEmpty()) {
            return Map.of("error", "请提供要定位的地物 ID（如 amethyst_geode、desert_well、fossil_lower、fossil_upper、monster_room；不确定可传 mode=\"list_types\"）。");
        }
        List<KikoSeedSearch.FeatureStepInfo> targets = resolveFeatureTargets(featureIndex, rawFeature);
        if (targets.isEmpty()) {
            return Map.of(
                "error", "地物「" + rawFeature + "」未在维度 " + ctx.dimensionId() + " 的群系装饰表中注册，请检查名称或切换 dimension（可用 mode=\"list_types\" 查看）。",
                "dimension", ctx.dimensionId()
            );
        }

        return runFeatureSearch(ctx, targets, mode, radius, limit, minClusterSize, clusterRadius, cancelled);
    }

    /**
     * 构建或复用指定 {@link ChunkGenerator} 下全部 {@link PlacedFeature} 的生成阶段序号与特征下标缓存。
     */
    static Map<Identifier, KikoSeedSearch.FeatureStepInfo> getOrBuildFeatureIndex(KikoSeedSearch.LevelContext ctx) {
        return FEATURE_INDEX_CACHE.computeIfAbsent(ctx.generator(), gen -> {
            HolderLookupFeatureHelper helper = HolderLookupFeatureHelper.from(ctx.registryAccess());
            List<Holder<Biome>> biomes = List.copyOf(gen.getBiomeSource().possibleBiomes());
            List<FeatureSorter.StepFeatureData> steps = FeatureSorter.buildFeaturesPerStep(
                biomes, b -> gen.getBiomeGenerationSettings(b).features(), true);

            var map = new LinkedHashMap<Identifier, KikoSeedSearch.FeatureStepInfo>();
            GenerationStep.Decoration[] decoValues = GenerationStep.Decoration.values();
            for (int stepOrd = 0; stepOrd < steps.size(); stepOrd++) {
                FeatureSorter.StepFeatureData stepData = steps.get(stepOrd);
                String stepName = stepOrd < decoValues.length
                    ? decoValues[stepOrd].name().toLowerCase(Locale.ROOT)
                    : "step_" + stepOrd;
                List<PlacedFeature> list = stepData.features();
                for (int featIdx = 0; featIdx < list.size(); featIdx++) {
                    PlacedFeature pf = list.get(featIdx);
                    Holder<PlacedFeature> holder = helper.holderFor(pf);
                    if (holder == null) continue;
                    Identifier id = holder.unwrapKey().map(ResourceKey::identifier).orElse(null);
                    if (id == null) continue;
                    Integer rarity = null;
                    for (PlacementModifier pm : pf.placement()) {
                        if (pm instanceof RarityFilter rf) {
                            rarity = rf.chance();
                            break;
                        }
                    }
                    map.putIfAbsent(id, new KikoSeedSearch.FeatureStepInfo(
                        id, holder, pf, stepOrd, featIdx, stepName, rarity));
                }
            }
            return Collections.unmodifiableMap(map);
        });
    }

    /**
     * 解析地物查询名称（支持常见英文简写如 geode、fossil、well、dungeon 等）。
     */
    static List<KikoSeedSearch.FeatureStepInfo> resolveFeatureTargets(
        Map<Identifier, KikoSeedSearch.FeatureStepInfo> index,
        String rawQuery
    ) {
        var out = new ArrayList<KikoSeedSearch.FeatureStepInfo>();
        for (String token : rawQuery.split("[,;\\s]+")) {
            String t = token.strip();
            if (t.isEmpty()) continue;
            String bare = t.contains(":") ? t.substring(t.indexOf(':') + 1).toLowerCase(Locale.ROOT) : t.toLowerCase(Locale.ROOT);
            List<String> expanded = switch (bare) {
                case "geode", "amethyst" -> List.of("minecraft:amethyst_geode");
                case "fossil", "fossils" -> List.of("minecraft:fossil_upper", "minecraft:fossil_lower");
                case "fossil_diamonds", "diamond_fossil" -> List.of("minecraft:fossil_lower");
                case "fossil_coal", "coal_fossil" -> List.of("minecraft:fossil_upper");
                case "well" -> List.of("minecraft:desert_well");
                case "dungeon", "spawner", "monster_rooms" -> List.of("minecraft:monster_room", "minecraft:monster_room_deep");
                default -> List.of(t);
            };
            for (String cand : expanded) {
                Identifier id = KikoSeedSearch.parseId(cand);
                if (id != null && index.containsKey(id)) {
                    KikoSeedSearch.FeatureStepInfo info = index.get(id);
                    if (!out.contains(info)) out.add(info);
                }
            }
        }
        return out;
    }

    /**
     * 沿区块圈层由近及远重演装饰种子并检验基础地形柱可达性。
     */
    static Map<String, Object> runFeatureSearch(
        KikoSeedSearch.LevelContext ctx,
        List<KikoSeedSearch.FeatureStepInfo> targets,
        String mode,
        int radius,
        int limit,
        int minClusterSize,
        int clusterRadius,
        AtomicBoolean cancelled
    ) {
        long deadline = System.nanoTime() + KikoSeedSearch.SEARCH_TIME_BUDGET_NS;
        BiomeResolver biomeResolver = ctx.biomeSource().createCachingResolver(ctx.randomState());
        var worldGenCtx = new WorldGenerationContext(ctx.generator(), ctx.heightAccessor());
        var rng = new WorldgenRandom(new XoroshiroRandomSource(0L));

        int ox = ctx.origin().x();
        int oz = ctx.origin().z();
        int centerCx = ox >> 4;
        int centerCz = oz >> 4;
        int maxChunkR = Math.max(1, radius >> 4);
        double radiusSq = (double) radius * radius;
        boolean clusterMode = "cluster".equals(mode);
        boolean timedOut = false;

        var hits = new ArrayList<FeatureHit>();
        int stepCounter = 0;
        outer:
        for (int ring = 0; ring <= maxChunkR; ring++) {
            if (cancelled.get()) break;
            if ((ring & 7) == 0 && System.nanoTime() >= deadline) {
                timedOut = true;
                break;
            }
            for (int dx = -ring; dx <= ring; dx++) {
                int dzStep = (Math.abs(dx) == ring || ring == 0) ? 1 : (2 * ring);
                for (int dz = -ring; dz <= ring; dz += dzStep) {
                    if ((++stepCounter & 15) == 0) {
                        if (cancelled.get()) break outer;
                        if (System.nanoTime() >= deadline) {
                            timedOut = true;
                            break outer;
                        }
                    }
                    int cx = centerCx + dx;
                    int cz = centerCz + dz;
                    long lox = (long) cx << 4;
                    long loz = (long) cz << 4;
                    if (lox < -KikoSeedSearch.MAX_COORD_BOUND || lox > KikoSeedSearch.MAX_COORD_BOUND
                        || loz < -KikoSeedSearch.MAX_COORD_BOUND || loz > KikoSeedSearch.MAX_COORD_BOUND) {
                        continue;
                    }
                    int originX = (int) lox;
                    int originZ = (int) loz;
                    if (KikoSeedSearch.distSq(ox, oz, originX + 8, originZ + 8) > (radius + 16.0) * (radius + 16.0)) continue;

                    long decorationSeed = rng.setDecorationSeed(ctx.seed(), originX, originZ);
                    BlockPos chunkOrigin = new BlockPos(originX, 0, originZ);

                    for (int t = 0; t < targets.size(); t++) {
                        KikoSeedSearch.FeatureStepInfo info = targets.get(t);
                        rng.setFeatureSeed(decorationSeed, info.featureIndex(), info.stepOrdinal());
                        List<BlockPos> placedPositions = evaluateFeaturePlacements(
                            ctx, worldGenCtx, biomeResolver, info, rng, chunkOrigin);
                        for (int pIdx = 0; pIdx < placedPositions.size(); pIdx++) {
                            BlockPos pos = placedPositions.get(pIdx);
                            if (info.id().getPath().startsWith("fossil_")) {
                                int oceanFloor = ctx.generator().getFirstOccupiedHeight(
                                    pos.getX(), pos.getZ(), Heightmap.Types.OCEAN_FLOOR_WG, ctx.heightAccessor(), ctx.randomState());
                                if (oceanFloor <= ctx.generator().getMinY() + 10) continue;
                                // 复现原版 FossilFeature 的旋转、模板抽取及掩埋深度（OCEAN_FLOOR_WG 下方 15..24 格）随机数消耗
                                rng.nextInt(4);
                                rng.nextInt(8);
                                int burial = 15 + rng.nextInt(10);
                                pos = pos.atY(Math.max(oceanFloor - burial, ctx.generator().getMinY() + 10));
                            }
                            double dSq = KikoSeedSearch.distSq(ox, oz, pos.getX(), pos.getZ());
                            if (dSq > radiusSq) continue;
                            String confidence = verifyFeatureTerrain(ctx, info, pos);
                            if (confidence == null) continue;
                            String biomeId = KikoSeedSearch.holderId(biomeResolver.getNoiseBiome(
                                pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2));
                            hits.add(new FeatureHit(
                                info.id().toString(), pos, new ChunkPos(cx, cz), Math.sqrt(dSq), biomeId, confidence));
                        }
                    }
                }
            }
            if (!clusterMode && hits.size() >= limit && ring >= 2) {
                hits.sort(Comparator.comparingDouble(FeatureHit::horizDist));
                if ((ring - 1) * 16.0 > hits.get(limit - 1).horizDist + 16.0) {
                    break outer;
                }
            }
        }

        hits.sort(Comparator.comparingDouble(FeatureHit::horizDist));
        var out = new LinkedHashMap<String, Object>();
        out.put("mode", mode);
        out.put("dimension", ctx.dimensionId());
        out.put("search_center", List.of(ctx.origin().x(), ctx.origin().y(), ctx.origin().z()));
        out.put("center_source", ctx.origin().source());
        out.put("radius", radius);
        if (timedOut) out.put("partial_timeout", true);

        if (clusterMode) {
            var structureLikeHits = new ArrayList<KikoStructureLocator.StructureHit>(hits.size());
            for (FeatureHit fh : hits) {
                structureLikeHits.add(new KikoStructureLocator.StructureHit(
                    fh.id, fh.pos, fh.chunkPos, fh.horizDist, fh.biome,
                    null, null, null, null, null, null));
            }
            long clusterDeadline = deadline + KikoSeedSearch.CLUSTER_TIME_BUDGET_NS;
            var clusters = KikoStructureLocator.findStructureClusters(
                ctx, structureLikeHits, clusterRadius, minClusterSize, limit, cancelled, clusterDeadline);
            if (System.nanoTime() >= clusterDeadline) out.put("partial_timeout", true);
            out.put("cluster_radius", clusterRadius);
            out.put("min_cluster_size", minClusterSize);
            out.put("total_features_scanned", hits.size());
            out.put("clusters_found", clusters.size());
            out.put("clusters", clusters);
            return out;
        }

        var results = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            FeatureHit fh = hits.get(i);
            var row = new LinkedHashMap<String, Object>();
            row.put("feature", fh.id);
            row.put("position", List.of(fh.pos.getX(), fh.pos.getY(), fh.pos.getZ()));
            row.put("chunk", List.of(fh.chunkPos.x(), fh.chunkPos.z()));
            row.put("distance", KikoSeedSearch.round1(fh.horizDist));
            row.put("direction", KikoSeedSearch.compassDirection(fh.pos.getX() - ox, fh.pos.getZ() - oz));
            row.put("biome", fh.biome);
            row.put("confidence", fh.confidence);
            KikoSeedSearch.appendCrossDimensionCoords(row, ctx.dimensionKey(), fh.pos.getX(), fh.pos.getZ());
            results.add(row);
        }
        out.put("found", results.size());
        out.put("results", results);
        return out;
    }

    private static List<BlockPos> evaluateFeaturePlacements(
        KikoSeedSearch.LevelContext ctx,
        WorldGenerationContext worldGenCtx,
        BiomeResolver biomeResolver,
        KikoSeedSearch.FeatureStepInfo info,
        RandomSource random,
        BlockPos chunkOrigin
    ) {
        List<PlacementModifier> modifiers = info.placed().placement();
        List<BlockPos> current = List.of(chunkOrigin);

        for (int m = 0; m < modifiers.size(); m++) {
            if (current.isEmpty()) return List.of();
            PlacementModifier mod = modifiers.get(m);
            var next = new ArrayList<BlockPos>(current.size());

            for (int i = 0; i < current.size(); i++) {
                BlockPos pos = current.get(i);
                switch (mod) {
                    case RarityFilter rf -> {
                        if (rf.shouldPlace(null, random, pos)) next.add(pos);
                    }
                    case RandomChancePlacement rc -> {
                        if (rc.shouldPlace(null, random, pos)) next.add(pos);
                    }
                    case RepeatingPlacement rp -> rp.modify(null, random, pos, next::add);
                    case InSquarePlacement sq -> sq.modify(null, random, pos, next::add);
                    case OffsetPlacement off -> off.modify(null, random, pos, next::add);
                    case FixedPlacement fp -> fp.modify(null, random, pos, next::add);
                    case HeightRangePlacement hr -> {
                        int y = hr.height().sample(random, worldGenCtx);
                        next.add(pos.atY(y));
                    }
                    case HeightmapPlacement hm -> {
                        int y = ctx.generator().getFirstFreeHeight(
                            pos.getX(), pos.getZ(), hm.heightmap(), ctx.heightAccessor(), ctx.randomState());
                        if (y > ctx.generator().getMinY()) next.add(pos.atY(y));
                    }
                    case SurfaceWaterDepthFilter swd -> {
                        int oceanFloor = ctx.generator().getFirstFreeHeight(
                            pos.getX(), pos.getZ(), Heightmap.Types.OCEAN_FLOOR, ctx.heightAccessor(), ctx.randomState());
                        int worldSurface = ctx.generator().getFirstFreeHeight(
                            pos.getX(), pos.getZ(), Heightmap.Types.WORLD_SURFACE, ctx.heightAccessor(), ctx.randomState());
                        if (worldSurface - oceanFloor <= swd.maxWaterDepth()) next.add(pos);
                    }
                    case BiomeFilter ignored -> {
                        Holder<Biome> biome = biomeResolver.getNoiseBiome(
                            pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
                        if (ctx.generator().getBiomeGenerationSettings(biome).hasFeature(info.placed())) {
                            next.add(pos);
                        }
                    }
                    case BlockPredicateFilter ignored -> {
                        // 地表覆盖方块（如沙漠表层沙子）尚未写入基础 NoiseColumn，延后至 verifyFeatureTerrain 校验
                        next.add(pos);
                    }
                    case EnvironmentScanPlacement scan -> {
                        NoiseColumn col = ctx.generator().getBaseColumn(pos.getX(), pos.getZ(), ctx.heightAccessor(), ctx.randomState());
                        int dirY = scan.directionOfSearch().getStepY();
                        int cy = pos.getY();
                        int minY = ctx.generator().getMinY();
                        int maxY = minY + ctx.generator().getGenDepth();
                        for (int s = 0; s < scan.maxSteps(); s++) {
                            if (cy < minY || cy >= maxY || !col.getBlock(cy).isAir()) break;
                            int ny = cy + dirY;
                            if (ny < minY || ny >= maxY) break;
                            if (!col.getBlock(ny).isAir()) {
                                next.add(pos.atY(cy));
                                break;
                            }
                            cy = ny;
                        }
                    }
                    default -> next.add(pos);
                }
            }
            current = next;
        }
        return current;
    }

    /**
     * 校验目标坐标的基础噪声地形柱是否允许该地物生成，返回置信度（{@code "exact"} / {@code "high"} / {@code "candidate"}）或 {@code null}。
     */
    private static String verifyFeatureTerrain(
        KikoSeedSearch.LevelContext ctx,
        KikoSeedSearch.FeatureStepInfo info,
        BlockPos pos
    ) {
        String path = info.id().getPath();
        if ("amethyst_geode".equals(path)) {
            int top = ctx.generator().getFirstOccupiedHeight(
                pos.getX(), pos.getZ(), Heightmap.Types.OCEAN_FLOOR_WG, ctx.heightAccessor(), ctx.randomState());
            if (pos.getY() > top + 4) return null;
            NoiseColumn col = ctx.generator().getBaseColumn(pos.getX(), pos.getZ(), ctx.heightAccessor(), ctx.randomState());
            if (top + 1 < ctx.generator().getMinY() + ctx.generator().getGenDepth()
                && !col.getBlock(top + 1).getFluidState().isEmpty()
                && pos.getY() > top - 4) {
                return pos.getY() > top + 2 ? null : "candidate";
            }
            return "exact";
        }
        if ("desert_well".equals(path)) {
            NoiseColumn col = ctx.generator().getBaseColumn(pos.getX(), pos.getZ(), ctx.heightAccessor(), ctx.randomState());
            if (pos.getY() - 1 < ctx.generator().getMinY()) return null;
            BlockState below = col.getBlock(pos.getY() - 1);
            BlockState at = col.getBlock(pos.getY());
            if (below.isAir() || !below.getFluidState().isEmpty() || !at.isAir() || !at.getFluidState().isEmpty()) {
                return null;
            }
            return "high";
        }
        if (path.startsWith("fossil_")) {
            return "high";
        }
        if ("monster_room".equals(path) || "monster_room_deep".equals(path)) {
            NoiseColumn centerCol = ctx.generator().getBaseColumn(pos.getX(), pos.getZ(), ctx.heightAccessor(), ctx.randomState());
            if (centerCol.getBlock(pos.getY() - 1).isAir() || centerCol.getBlock(pos.getY() + 4).isAir()) {
                return null;
            }
            // 原版刷怪笼地牢要求四周侧墙存在 1..5 处连通地下空洞的开口
            int[][] cardinals = {{4, 0}, {-4, 0}, {0, 4}, {0, -4}};
            boolean adjacentCavity = false;
            for (int[] d : cardinals) {
                NoiseColumn sideCol = ctx.generator().getBaseColumn(
                    pos.getX() + d[0], pos.getZ() + d[1], ctx.heightAccessor(), ctx.randomState());
                if (sideCol.getBlock(pos.getY()).isAir() && sideCol.getBlock(pos.getY() + 1).isAir()) {
                    int topY = ctx.generator().getFirstOccupiedHeight(
                        pos.getX() + d[0], pos.getZ() + d[1], Heightmap.Types.WORLD_SURFACE_WG, ctx.heightAccessor(), ctx.randomState());
                    if (pos.getY() + 2 < topY) {
                        adjacentCavity = true;
                        break;
                    }
                }
            }
            return adjacentCavity ? "candidate" : null;
        }
        return "exact";
    }
}
