package top.spco.kiko.world;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯种子结构定位与多结构三维球面聚落（AFK 刷怪点）求解器：
 * 支持同心圆环（要塞）与随机间距网格螺旋扫描、结构部件精确检查（末地船、雪屋地下室、下界要塞露天十字路口）
 * 以及基于三维包围盒二分剪枝的非支配聚落搜索。
 */
final class KikoStructureLocator {
    private KikoStructureLocator() {}

    /** 单座命中结构的生成坐标与部件详情记录。 */
    record StructureHit(
        String id,
        BlockPos pos,
        ChunkPos chunkPos,
        double horizDist,
        String biome,
        Boolean hasEndShip,
        BlockPos shipPos,
        Boolean hasBasement,
        Integer openCrossingsCount,
        List<List<Integer>> openCrossings,
        BoundingBox boundingBox
    ) {}

    private record RawCluster(List<Integer> memberIndices, BlockPos afkCenter, double max3dDist, double distFromOrigin) {}

    /**
     * 列出当前维度可生成的全部结构 ID、结构标签与常用简写别名。
     */
    static Map<String, Object> listAvailableStructures(KikoSeedSearch.LevelContext ctx, Registry<Structure> structureReg) {
        var inDimension = new LinkedHashSet<String>();
        for (Holder<StructureSet> setHolder : ctx.structureState().possibleStructureSets()) {
            for (var entry : setHolder.value().structures()) {
                entry.structure().unwrapKey().ifPresent(k -> inDimension.add(k.identifier().toString()));
            }
        }
        var sorted = new ArrayList<>(inDimension);
        Collections.sort(sorted);
        var tags = new ArrayList<String>();
        structureReg.getTags().forEach(named -> tags.add("#" + named.key().location()));
        Collections.sort(tags);
        var out = new LinkedHashMap<String, Object>();
        out.put("dimension", ctx.dimensionId());
        out.put("count", sorted.size());
        out.put("structures", sorted);
        out.put("tags", tags);
        out.put("shorthand_aliases", List.of(
            "village", "ancient_city", "trial_chambers", "mansion", "monument", "swamp_hut",
            "pillager_outpost", "stronghold", "fortress", "bastion_remnant", "end_city",
            "desert_pyramid", "jungle_pyramid", "igloo", "trail_ruins", "abandoned_camp",
            "shipwreck", "buried_treasure", "ocean_ruin", "ruined_portal", "mineshaft", "nether_fossil"
        ));
        return out;
    }

    /**
     * 解析结构查询词（支持标签 {@code #...}、逗号分隔列表及常用英文统称展开）。
     */
    static Set<Holder<Structure>> resolveStructureTargets(Registry<Structure> reg, String rawQuery) {
        var result = new LinkedHashSet<Holder<Structure>>();
        for (String token : rawQuery.split("[,;\\s]+")) {
            String t = token.strip();
            if (t.isEmpty()) continue;
            if (t.startsWith("#")) {
                Identifier tagId = KikoSeedSearch.parseId(t.substring(1));
                if (tagId != null) {
                    reg.get(TagKey.create(Registries.STRUCTURE, tagId)).ifPresent(set -> set.forEach(result::add));
                }
                continue;
            }
            String bare = t.contains(":") ? t.substring(t.indexOf(':') + 1).toLowerCase(Locale.ROOT) : t.toLowerCase(Locale.ROOT);
            List<String> expanded = switch (bare) {
                case "village", "villages" -> List.of("village_plains", "village_desert", "village_savanna", "village_snowy", "village_taiga");
                case "ruined_portal", "ruined_portals" -> List.of(
                    "ruined_portal", "ruined_portal_desert", "ruined_portal_jungle",
                    "ruined_portal_mountain", "ruined_portal_nether", "ruined_portal_ocean", "ruined_portal_swamp");
                case "shipwreck", "shipwrecks" -> List.of("shipwreck", "shipwreck_beached");
                case "ocean_ruin", "ocean_ruins" -> List.of("ocean_ruin_cold", "ocean_ruin_warm");
                case "mineshaft", "mineshafts" -> List.of("mineshaft", "mineshaft_mesa");
                case "abandoned_camp", "abandoned_camps" -> reg.keySet().stream()
                    .filter(id -> id.getPath().startsWith("abandoned_camp"))
                    .map(Identifier::toString)
                    .toList();
                case "woodland_mansion" -> List.of("minecraft:mansion");
                case "ocean_monument" -> List.of("minecraft:monument");
                case "witch_hut" -> List.of("minecraft:swamp_hut");
                case "outpost" -> List.of("minecraft:pillager_outpost");
                case "desert_temple" -> List.of("minecraft:desert_pyramid");
                case "jungle_temple" -> List.of("minecraft:jungle_pyramid");
                case "nether_fortress" -> List.of("minecraft:fortress");
                case "bastion" -> List.of("minecraft:bastion_remnant");
                case "trial_chamber" -> List.of("minecraft:trial_chambers");
                default -> List.of(t);
            };
            for (String cand : expanded) {
                Identifier id = KikoSeedSearch.parseId(cand);
                if (id != null) {
                    reg.get(ResourceKey.create(Registries.STRUCTURE, id)).ifPresent(result::add);
                }
            }
        }
        return result;
    }

    /**
     * 在后台线程执行纯种子结构定位或聚落搜索（零区块加载）。
     */
    static Map<String, Object> runStructureSearch(
        KikoSeedSearch.LevelContext ctx,
        Registry<Structure> structureReg,
        List<Holder<StructureSet>> matchingSets,
        Set<Holder<Structure>> targetHolders,
        String mode,
        int radius,
        int limit,
        boolean requireEndShip,
        boolean requireIglooBasement,
        int minFortressCrossings,
        int minClusterSize,
        int clusterRadius,
        AtomicBoolean cancelled
    ) {
        long deadline = System.nanoTime() + KikoSeedSearch.SEARCH_TIME_BUDGET_NS;
        Climate.Sampler climateSampler = ctx.randomState().createClimateSampler(
            SamplerContext.builder().enableCaches().build());
        BiomeResolver biomeResolver = ctx.biomeSource().createCachingResolver(ctx.randomState());
        StructureTemplate endShipTemplate = safeGetTemplate(ctx.templateManager(), Identifier.withDefaultNamespace("end_city/ship"));

        int ox = ctx.origin().x();
        int oz = ctx.origin().z();
        double radiusSq = (double) radius * radius;
        boolean clusterMode = "cluster".equals(mode);
        boolean timedOut = false;

        var collected = new ArrayList<StructureHit>();

        // 1. 同心圆环放置结构集（如主世界要塞）
        for (Holder<StructureSet> setHolder : matchingSets) {
            if (cancelled.get()) break;
            StructureSet set = setHolder.value();
            if (!(set.placement() instanceof ConcentricRingsStructurePlacement rings)) continue;
            List<ChunkPos> ringChunks = ctx.structureState().getRingPositionsFor(rings);
            if (ringChunks == null) continue;
            var ringSeen = new LongOpenHashSet();
            var sortedRing = new ArrayList<>(ringChunks);
            sortedRing.sort(Comparator.comparingDouble(cp -> KikoSeedSearch.distSq(ox, oz, (cp.x() << 4) + 8, (cp.z() << 4) + 8)));
            for (ChunkPos cp : sortedRing) {
                if (cancelled.get()) break;
                if (System.nanoTime() >= deadline) {
                    timedOut = true;
                    break;
                }
                int approxX = (cp.x() << 4) + 8;
                int approxZ = (cp.z() << 4) + 8;
                if (KikoSeedSearch.distSq(ox, oz, approxX, approxZ) > radiusSq) continue;
                if (!ringSeen.add(cp.pack())) continue;
                StructureHit hit = evaluateStructureAtChunk(
                    ctx, structureReg, set, cp, targetHolders, climateSampler, biomeResolver,
                    endShipTemplate, requireEndShip, requireIglooBasement, minFortressCrossings, ox, oz);
                if (hit != null && hit.horizDist * hit.horizDist <= radiusSq) {
                    collected.add(hit);
                    if (!clusterMode && collected.size() >= limit) break;
                }
            }
        }

        // 2. 随机网格扩散放置结构集（按网格圈层由近及远螺旋扫描）
        var spreadSets = new ArrayList<Holder<StructureSet>>();
        var seenBySet = new ArrayList<LongOpenHashSet>();
        int minSpacingBlocks = Integer.MAX_VALUE;
        for (Holder<StructureSet> setHolder : matchingSets) {
            if (setHolder.value().placement() instanceof RandomSpreadStructurePlacement spread) {
                spreadSets.add(setHolder);
                seenBySet.add(new LongOpenHashSet());
                minSpacingBlocks = Math.min(minSpacingBlocks, Math.max(1, spread.spacing()) * 16);
            }
        }

        if (!spreadSets.isEmpty() && !cancelled.get() && !timedOut) {
            int maxSpacing = spreadSets.stream()
                .mapToInt(s -> ((RandomSpreadStructurePlacement) s.value().placement()).spacing())
                .max().orElse(32);
            int minSpacing = spreadSets.stream()
                .mapToInt(s -> Math.max(1, ((RandomSpreadStructurePlacement) s.value().placement()).spacing()))
                .min().orElse(1);
            int maxRing = (radius / (minSpacing * 16)) + 2;
            int stepCounter = 0;

            for (int ring = 0; ring <= maxRing; ring++) {
                if (cancelled.get()) break;
                if (System.nanoTime() >= deadline) {
                    timedOut = true;
                    break;
                }
                // 最近邻模式下，一旦后续所有外圈理论最近距离已超过当前第 K 近命中，即可提前精确终止
                if (!clusterMode && collected.size() >= limit && ring >= 2) {
                    collected.sort(Comparator.comparingDouble(StructureHit::horizDist));
                    double kthDist = collected.get(limit - 1).horizDist;
                    double minPossibleDistInRing = (double) (ring - 1) * minSpacingBlocks - maxSpacing * 16.0;
                    if (minPossibleDistInRing > kthDist) {
                        break;
                    }
                }

                for (int setIdx = 0; setIdx < spreadSets.size(); setIdx++) {
                    Holder<StructureSet> setHolder = spreadSets.get(setIdx);
                    LongOpenHashSet setSeen = seenBySet.get(setIdx);
                    StructureSet set = setHolder.value();
                    var spread = (RandomSpreadStructurePlacement) set.placement();
                    int spacing = Math.max(1, spread.spacing());
                    int maxRingForSet = (radius / (spacing * 16)) + 2;
                    if (ring > maxRingForSet) continue;

                    int centerGridX = Math.floorDiv(ox >> 4, spacing);
                    int centerGridZ = Math.floorDiv(oz >> 4, spacing);

                    for (int dx = -ring; dx <= ring; dx++) {
                        int dzStep = (Math.abs(dx) == ring || ring == 0) ? 1 : (2 * ring);
                        for (int dz = -ring; dz <= ring; dz += dzStep) {
                            if ((++stepCounter & 31) == 0) {
                                if (cancelled.get()) break;
                                if (System.nanoTime() >= deadline) {
                                    timedOut = true;
                                    break;
                                }
                            }
                            int gx = centerGridX + dx;
                            int gz = centerGridZ + dz;
                            long candChunkX = (long) gx * spacing;
                            long candChunkZ = (long) gz * spacing;
                            if (candChunkX < -1_875_000L || candChunkX > 1_875_000L
                                || candChunkZ < -1_875_000L || candChunkZ > 1_875_000L) {
                                continue;
                            }
                            ChunkPos cp = spread.getPotentialStructureChunk(ctx.seed(), (int) candChunkX, (int) candChunkZ);
                            int approxX = (cp.x() << 4) + 8;
                            int approxZ = (cp.z() << 4) + 8;
                            if (KikoSeedSearch.distSq(ox, oz, approxX, approxZ) > (radius + 32.0) * (radius + 32.0)) continue;
                            if (!spread.isStructureChunk(ctx.structureState(), cp.x(), cp.z())) continue;
                            if (!setSeen.add(cp.pack())) continue;

                            StructureHit hit = evaluateStructureAtChunk(
                                ctx, structureReg, set, cp, targetHolders, climateSampler, biomeResolver,
                                endShipTemplate, requireEndShip, requireIglooBasement, minFortressCrossings, ox, oz);
                            if (hit != null && hit.horizDist <= radius) {
                                collected.add(hit);
                            }
                        }
                        if (timedOut || cancelled.get()) break;
                    }
                    if (timedOut || cancelled.get()) break;
                }
                if (timedOut || cancelled.get()) break;
            }
        }

        collected.sort(Comparator.comparingDouble(StructureHit::horizDist));

        var out = new LinkedHashMap<String, Object>();
        out.put("mode", mode);
        out.put("dimension", ctx.dimensionId());
        out.put("search_center", List.of(ctx.origin().x(), ctx.origin().y(), ctx.origin().z()));
        out.put("center_source", ctx.origin().source());
        out.put("radius", radius);
        if (timedOut) out.put("partial_timeout", true);

        if (clusterMode) {
            long clusterDeadline = deadline + KikoSeedSearch.CLUSTER_TIME_BUDGET_NS;
            var clusters = findStructureClusters(ctx, collected, clusterRadius, minClusterSize, limit, cancelled, clusterDeadline);
            if (System.nanoTime() >= clusterDeadline) out.put("partial_timeout", true);
            out.put("cluster_radius", clusterRadius);
            out.put("min_cluster_size", minClusterSize);
            out.put("total_structures_scanned", collected.size());
            out.put("clusters_found", clusters.size());
            out.put("clusters", clusters);
            return out;
        }

        var results = new ArrayList<Map<String, Object>>();
        int count = Math.min(limit, collected.size());
        for (int i = 0; i < count; i++) {
            results.add(formatStructureHit(ctx, collected.get(i)));
        }
        out.put("found", results.size());
        out.put("results", results);
        return out;
    }

    private static StructureHit evaluateStructureAtChunk(
        KikoSeedSearch.LevelContext ctx,
        Registry<Structure> structureReg,
        StructureSet set,
        ChunkPos cp,
        Set<Holder<Structure>> targetHolders,
        Climate.Sampler climateSampler,
        BiomeResolver biomeResolver,
        StructureTemplate endShipTemplate,
        boolean requireEndShip,
        boolean requireIglooBasement,
        int minFortressCrossings,
        int ox,
        int oz
    ) {
        List<StructureSet.StructureSelectionEntry> entries = set.structures();
        Holder<Structure> winningHolder = null;
        Structure.GenerationStub winningStub = null;

        if (entries.size() == 1) {
            Holder<Structure> candidate = entries.getFirst().structure();
            if (!targetHolders.contains(candidate)) return null;
            winningStub = tryStub(ctx, candidate.value(), cp, climateSampler);
            if (winningStub == null) return null;
            winningHolder = candidate;
        } else if (!entries.isEmpty()) {
            // 复现原版多结构权重抽取与群系回退逻辑（例如下界要塞与堡垒遗迹同集合抽签）
            var pool = new ArrayList<>(entries);
            var rng = new WorldgenRandom(new LegacyRandomSource(0L));
            rng.setLargeFeatureSeed(ctx.seed(), cp.x(), cp.z());
            int totalWeight = 0;
            for (var e : pool) totalWeight += e.weight();

            while (!pool.isEmpty() && totalWeight > 0) {
                int roll = rng.nextInt(totalWeight);
                int chosenIdx = 0;
                for (int i = 0; i < pool.size(); i++) {
                    roll -= pool.get(i).weight();
                    if (roll < 0) {
                        chosenIdx = i;
                        break;
                    }
                }
                var chosen = pool.get(chosenIdx);
                var stub = tryStub(ctx, chosen.structure().value(), cp, climateSampler);
                if (stub != null) {
                    winningHolder = chosen.structure();
                    winningStub = stub;
                    break;
                }
                totalWeight -= chosen.weight();
                pool.remove(chosenIdx);
            }
            if (winningHolder == null || !targetHolders.contains(winningHolder)) {
                return null;
            }
        } else {
            return null;
        }

        Identifier idObj = structureReg.getKey(winningHolder.value());
        String idStr = idObj != null ? idObj.toString() : winningHolder.getRegisteredName();
        BlockPos locateXZ = set.placement().getLocatePos(cp);
        int y = winningStub.position().getY();
        BlockPos pos = new BlockPos(locateXZ.getX(), y, locateXZ.getZ());

        Boolean hasEndShip = null;
        BlockPos shipPos = null;
        Boolean hasBasement = null;
        Integer openCrossingsCount = null;
        List<List<Integer>> openCrossings = null;
        BoundingBox bbox = null;

        boolean isEndCity = "minecraft:end_city".equals(idStr);
        boolean isIgloo = "minecraft:igloo".equals(idStr);
        boolean isFortress = "minecraft:fortress".equals(idStr);

        if (requireEndShip && !isEndCity) return null;
        if (requireIglooBasement && !isIgloo) return null;
        if (minFortressCrossings > 0 && !isFortress) return null;

        if (isEndCity || isIgloo || isFortress) {
            PiecesContainer container = winningStub.getPiecesBuilder().build();
            if (!container.isEmpty()) {
                bbox = container.calculateBoundingBox();
            }
            if (isEndCity) {
                boolean shipFound = false;
                for (StructurePiece piece : container.pieces()) {
                    if (piece instanceof TemplateStructurePiece tp) {
                        boolean match = (endShipTemplate != null && tp.template() == endShipTemplate)
                            || (tp.getBoundingBox().getXSpan() >= 11 && tp.getBoundingBox().getYSpan() >= 20 && tp.getBoundingBox().getZSpan() >= 11
                                && (tp.getBoundingBox().getXSpan() >= 27 || tp.getBoundingBox().getZSpan() >= 27));
                        if (match) {
                            shipFound = true;
                            shipPos = tp.getBoundingBox().getCenter();
                            break;
                        }
                    }
                }
                hasEndShip = shipFound;
                if (requireEndShip && !shipFound) return null;
            }
            if (isIgloo) {
                hasBasement = container.pieces().size() >= 3;
                if (requireIglooBasement && !hasBasement) return null;
            }
            if (isFortress) {
                int crossings = 0;
                var crossCoords = new ArrayList<List<Integer>>();
                for (StructurePiece piece : container.pieces()) {
                    if (piece.getType() == StructurePieceType.NETHER_FORTRESS_BRIDGE_CROSSING) {
                        crossings++;
                        if (crossCoords.size() < 8) {
                            BlockPos center = piece.getBoundingBox().getCenter();
                            crossCoords.add(List.of(center.getX(), center.getY(), center.getZ()));
                        }
                    }
                }
                openCrossingsCount = crossings;
                openCrossings = crossCoords;
                if (crossings < minFortressCrossings) return null;
            }
        }

        Holder<Biome> biomeHolder = biomeResolver.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
        String biomeId = KikoSeedSearch.holderId(biomeHolder);
        double horizDist = Math.hypot(pos.getX() - ox, pos.getZ() - oz);

        return new StructureHit(
            idStr, pos, cp, horizDist, biomeId,
            hasEndShip, shipPos, hasBasement, openCrossingsCount, openCrossings, bbox
        );
    }

    private static Structure.GenerationStub tryStub(
        KikoSeedSearch.LevelContext ctx,
        Structure structure,
        ChunkPos cp,
        Climate.Sampler climateSampler
    ) {
        if (!(ctx.registryAccess() instanceof RegistryAccess fullAccess)) {
            return null;
        }
        HolderSet<Biome> allowedBiomes = structure.biomes();
        if (allowedBiomes instanceof HolderSet.Named<Biome> named && !named.isBound()) {
            return null;
        }
        var genCtx = new Structure.GenerationContext(
            fullAccess,
            ctx.generator(),
            ctx.biomeSource(),
            climateSampler,
            ctx.randomState(),
            ctx.templateManager(),
            ctx.seed(),
            cp,
            ctx.heightAccessor(),
            allowedBiomes::contains
        );
        Optional<Structure.GenerationStub> stub = structure.findValidGenerationPoint(genCtx);
        return stub.orElse(null);
    }

    private static Map<String, Object> formatStructureHit(KikoSeedSearch.LevelContext ctx, StructureHit hit) {
        var row = new LinkedHashMap<String, Object>();
        row.put("structure", hit.id);
        row.put("position", List.of(hit.pos.getX(), hit.pos.getY(), hit.pos.getZ()));
        row.put("chunk", List.of(hit.chunkPos.x(), hit.chunkPos.z()));
        row.put("distance", KikoSeedSearch.round1(hit.horizDist));
        row.put("direction", KikoSeedSearch.compassDirection(hit.pos.getX() - ctx.origin().x(), hit.pos.getZ() - ctx.origin().z()));
        row.put("biome", hit.biome);
        KikoSeedSearch.appendCrossDimensionCoords(row, ctx.dimensionKey(), hit.pos.getX(), hit.pos.getZ());
        if (hit.hasEndShip != null) {
            row.put("has_end_ship", hit.hasEndShip);
            if (hit.shipPos != null) {
                row.put("ship_position", List.of(hit.shipPos.getX(), hit.shipPos.getY(), hit.shipPos.getZ()));
            }
        }
        if (hit.hasBasement != null) {
            row.put("has_basement", hit.hasBasement);
        }
        if (hit.openCrossingsCount != null) {
            row.put("open_crossings_count", hit.openCrossingsCount);
            if (hit.openCrossings != null && !hit.openCrossings.isEmpty()) {
                row.put("open_crossings", hit.openCrossings);
            }
        }
        if (hit.boundingBox != null) {
            BoundingBox b = hit.boundingBox;
            row.put("bounding_box", List.of(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()));
        }
        return row;
    }

    private static StructureTemplate safeGetTemplate(StructureTemplateManager manager, Identifier id) {
        if (manager == null) return null;
        try {
            return manager.get(id).orElse(null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 在命中点集合中求解所有能纳入指定三维半径球体内的极大非支配结构聚落（如多女巫小屋或紫水晶母岩挂机中心）。
     */
    static List<Map<String, Object>> findStructureClusters(
        KikoSeedSearch.LevelContext ctx,
        List<StructureHit> hits,
        int clusterRadius,
        int minClusterSize,
        int limit,
        AtomicBoolean cancelled,
        long deadline
    ) {
        if (hits.size() < minClusterSize) return List.of();
        double cellSize = Math.max(64.0, clusterRadius * 2.0);
        var grid = new Long2ObjectOpenHashMap<List<Integer>>();
        for (int i = 0; i < hits.size(); i++) {
            StructureHit h = hits.get(i);
            int gx = Mth.floor(h.pos.getX() / cellSize);
            int gz = Mth.floor(h.pos.getZ() / cellSize);
            grid.computeIfAbsent(ChunkPos.pack(gx, gz), k -> new ArrayList<>()).add(i);
        }

        var bestByMembers = new HashMap<List<Integer>, RawCluster>();
        double maxPairDistSq = (2.0 * clusterRadius) * (2.0 * clusterRadius);
        double rSq = (double) clusterRadius * clusterRadius;

        for (int i = 0; i < hits.size(); i++) {
            if (cancelled.get() || System.nanoTime() >= deadline) break;
            StructureHit a = hits.get(i);
            int gx = Mth.floor(a.pos.getX() / cellSize);
            int gz = Mth.floor(a.pos.getZ() / cellSize);
            var nearby = new ArrayList<Integer>();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    var cell = grid.get(ChunkPos.pack(gx + dx, gz + dz));
                    if (cell == null) continue;
                    for (int idx : cell) {
                        if (idx < i) continue;
                        StructureHit other = hits.get(idx);
                        if (KikoSeedSearch.dist3dSq(a.pos, other.pos) <= maxPairDistSq) {
                            nearby.add(idx);
                        }
                    }
                }
            }
            if (nearby.size() < minClusterSize) continue;

            Collections.sort(nearby);
            int x0 = a.pos.getX(), x1 = x0, y0 = a.pos.getY(), y1 = y0, z0 = a.pos.getZ(), z1 = z0;
            for (int idx : nearby) {
                BlockPos p = hits.get(idx).pos;
                x0 = Math.min(x0, p.getX()); x1 = Math.max(x1, p.getX());
                y0 = Math.min(y0, p.getY()); y1 = Math.max(y1, p.getY());
                z0 = Math.min(z0, p.getZ()); z1 = Math.max(z1, p.getZ());
            }
            // 将候选球心限制在成员包围盒与锚点半径交集内只会缩小距离，不会漏解
            searchCenterBox(ctx, hits, nearby, i, minClusterSize, rSq,
                Math.max(x0, a.pos.getX() - clusterRadius), Math.min(x1, a.pos.getX() + clusterRadius),
                Math.max(y0, a.pos.getY() - clusterRadius), Math.min(y1, a.pos.getY() + clusterRadius),
                Math.max(z0, a.pos.getZ() - clusterRadius), Math.min(z1, a.pos.getZ() + clusterRadius),
                bestByMembers, cancelled, deadline);
        }

        var allClusters = new ArrayList<>(bestByMembers.values());
        allClusters.sort(Comparator.<RawCluster>comparingInt(c -> c.memberIndices.size()).reversed()
            .thenComparingDouble(RawCluster::distFromOrigin)
            .thenComparingDouble(RawCluster::max3dDist));

        // 剪除被更大聚落完全包含的子集聚落
        var filtered = new ArrayList<RawCluster>();
        for (RawCluster cand : allClusters) {
            boolean dominated = false;
            for (RawCluster kept : filtered) {
                if (kept.memberIndices.size() >= cand.memberIndices.size()
                    && kept.memberIndices.containsAll(cand.memberIndices)) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) {
                filtered.add(cand);
                if (filtered.size() >= limit) break;
            }
        }

        var out = new ArrayList<Map<String, Object>>(filtered.size());
        for (RawCluster c : filtered) {
            var row = new LinkedHashMap<String, Object>();
            row.put("count", c.memberIndices.size());
            row.put("afk_center", List.of(c.afkCenter.getX(), c.afkCenter.getY(), c.afkCenter.getZ()));
            row.put("max_3d_distance_from_afk", KikoSeedSearch.round1(c.max3dDist));
            row.put("distance_from_origin", KikoSeedSearch.round1(c.distFromOrigin));
            row.put("direction", KikoSeedSearch.compassDirection(
                c.afkCenter.getX() - ctx.origin().x(), c.afkCenter.getZ() - ctx.origin().z()));
            KikoSeedSearch.appendCrossDimensionCoords(row, ctx.dimensionKey(), c.afkCenter.getX(), c.afkCenter.getZ());
            var members = new ArrayList<Map<String, Object>>(c.memberIndices.size());
            for (int idx : c.memberIndices) {
                StructureHit h = hits.get(idx);
                var m = new LinkedHashMap<String, Object>();
                m.put("structure", h.id);
                m.put("position", List.of(h.pos.getX(), h.pos.getY(), h.pos.getZ()));
                m.put("distance_to_afk", KikoSeedSearch.round1(Math.sqrt(KikoSeedSearch.dist3dSq(c.afkCenter, h.pos))));
                members.add(m);
            }
            row.put("structures", members);
            out.add(row);
        }
        return out;
    }

    /**
     * 仅当整数中心盒仍有可能覆盖更多未记录成员组合时递归二分三维空间。
     */
    private static void searchCenterBox(KikoSeedSearch.LevelContext ctx, List<StructureHit> hits, List<Integer> neighbors,
                                        int anchor, int minimum, double radiusSq,
                                        int x0, int x1, int y0, int y1, int z0, int z1,
                                        Map<List<Integer>, RawCluster> found, AtomicBoolean cancelled, long deadline) {
        if (cancelled.get() || System.nanoTime() >= deadline) return;
        int x = x0 + (x1 - x0) / 2, y = y0 + (y1 - y0) / 2, z = z0 + (z1 - z0) / 2;
        var center = new BlockPos(x, y, z);
        var possible = new ArrayList<Integer>();
        var covered = new ArrayList<Integer>();
        double farthest = 0;
        for (int idx : neighbors) {
            BlockPos p = hits.get(idx).pos;
            int dx = p.getX() - Math.clamp(p.getX(), x0, x1);
            int dy = p.getY() - Math.clamp(p.getY(), y0, y1);
            int dz = p.getZ() - Math.clamp(p.getZ(), z0, z1);
            if (dx * dx + dy * dy + dz * dz > radiusSq) {
                if (idx == anchor) return;
                continue;
            }
            possible.add(idx);
            double distance = KikoSeedSearch.dist3dSq(center, p);
            if (distance <= radiusSq) {
                covered.add(idx);
                farthest = Math.max(farthest, distance);
            }
        }
        if (possible.size() < minimum || found.containsKey(possible)) return;
        if (covered.size() >= minimum && covered.getFirst() == anchor) {
            var previous = found.get(covered);
            long sx = 0, sy = 0, sz = 0;
            for (int idx : covered) {
                var p = hits.get(idx).pos;
                sx += p.getX(); sy += p.getY(); sz += p.getZ();
            }
            int n = covered.size();
            var centroid = new BlockPos((int) Math.round((double) sx / n), (int) Math.round((double) sy / n),
                (int) Math.round((double) sz / n));
            double centroidMax = 0;
            for (int idx : covered) centroidMax = Math.max(centroidMax, KikoSeedSearch.dist3dSq(centroid, hits.get(idx).pos));
            var chosen = centroidMax <= farthest ? centroid : center;
            double maxDistance = Math.sqrt(Math.min(farthest, centroidMax));
            if (previous == null || maxDistance < previous.max3dDist()) {
                found.put(covered, new RawCluster(covered, chosen, maxDistance,
                    Math.hypot(chosen.getX() - ctx.origin().x(), chosen.getZ() - ctx.origin().z())));
            }
        }
        if (covered.size() == possible.size()) return;
        int w = x1 - x0, h = y1 - y0, d = z1 - z0;
        if (w >= h && w >= d) {
            searchCenterBox(ctx, hits, possible, anchor, minimum, radiusSq, x0, x, y0, y1, z0, z1, found, cancelled, deadline);
            searchCenterBox(ctx, hits, possible, anchor, minimum, radiusSq, x + 1, x1, y0, y1, z0, z1, found, cancelled, deadline);
        } else if (h >= d) {
            searchCenterBox(ctx, hits, possible, anchor, minimum, radiusSq, x0, x1, y0, y, z0, z1, found, cancelled, deadline);
            searchCenterBox(ctx, hits, possible, anchor, minimum, radiusSq, x0, x1, y + 1, y1, z0, z1, found, cancelled, deadline);
        } else {
            searchCenterBox(ctx, hits, possible, anchor, minimum, radiusSq, x0, x1, y0, y1, z0, z, found, cancelled, deadline);
            searchCenterBox(ctx, hits, possible, anchor, minimum, radiusSq, x0, x1, y0, y1, z + 1, z1, found, cancelled, deadline);
        }
    }
}
