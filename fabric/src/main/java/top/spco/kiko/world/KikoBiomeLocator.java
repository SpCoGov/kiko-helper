package top.spco.kiko.world;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯气候噪声生物群系螺旋搜索定位器：
 * 支持地表群系与深暗之域/繁茂洞穴/溶洞等多高度层采样以及结果最小间距去重。
 */
final class KikoBiomeLocator {
    private KikoBiomeLocator() {}

    /**
     * 解析生物群系查询字符串（支持群系标签 {@code #...}、多词分隔与常见别名映射）。
     */
    static Set<Holder<Biome>> resolveBiomeTargets(Registry<Biome> reg, String rawQuery) {
        var result = new LinkedHashSet<Holder<Biome>>();
        for (String token : rawQuery.split("[,;\\s]+")) {
            String t = token.strip();
            if (t.isEmpty()) continue;
            if (t.startsWith("#")) {
                Identifier tagId = KikoSeedSearch.parseId(t.substring(1));
                if (tagId != null) {
                    reg.get(TagKey.create(Registries.BIOME, tagId)).ifPresent(set -> set.forEach(result::add));
                }
                continue;
            }
            String bare = t.contains(":") ? t.substring(t.indexOf(':') + 1).toLowerCase(Locale.ROOT) : t.toLowerCase(Locale.ROOT);
            String mapped = switch (bare) {
                case "mushroom_island", "mooshroom_island" -> "minecraft:mushroom_fields";
                case "mesa" -> "minecraft:badlands";
                case "cherry", "cherry_blossom" -> "minecraft:cherry_grove";
                default -> t;
            };
            Identifier id = KikoSeedSearch.parseId(mapped);
            if (id != null) {
                reg.get(ResourceKey.create(Registries.BIOME, id)).ifPresent(result::add);
            }
        }
        return result;
    }

    /**
     * 沿四分格对齐网格由近及远螺旋采样噪声群系，并对非洞穴群系采样地表高度。
     */
    static Map<String, Object> runBiomeSearch(
        KikoSeedSearch.LevelContext ctx,
        Set<Holder<Biome>> targets,
        int radius,
        int step,
        int limit,
        int minSeparation,
        AtomicBoolean cancelled
    ) {
        long deadline = System.nanoTime() + KikoSeedSearch.SEARCH_TIME_BUDGET_NS;
        BiomeResolver resolver = ctx.biomeSource().createCachingResolver(ctx.randomState());

        boolean caveTarget = targets.stream().allMatch(h -> isCaveBiomeId(KikoSeedSearch.holderId(h)));
        boolean anyCaveTarget = caveTarget || targets.stream().anyMatch(h -> isCaveBiomeId(KikoSeedSearch.holderId(h)));

        int[] sampleYs;
        if (ctx.dimensionKey() == Level.NETHER) {
            sampleYs = new int[]{36, 64, 96};
        } else if (ctx.dimensionKey() == Level.END) {
            sampleYs = new int[]{64};
        } else if (caveTarget) {
            sampleYs = new int[]{-52, -36, -16, 8, 32};
        } else if (anyCaveTarget) {
            sampleYs = new int[]{64, 108, -48, -16, 16};
        } else {
            sampleYs = new int[]{64, 112};
        }

        int ox = ctx.origin().x();
        int oz = ctx.origin().z();
        int alignedStep = Math.max(8, (step >> 2) << 2);
        int maxSteps = radius / alignedStep;
        double radiusSq = (double) radius * radius;
        double minSepSq = (double) minSeparation * minSeparation;
        boolean timedOut = false;

        record AcceptedBiome(int x, int y, int z, String biomeId, double dist) {}
        var accepted = new ArrayList<AcceptedBiome>();
        int stepCounter = 0;

        outer:
        for (int ring = 0; ring <= maxSteps; ring++) {
            if (cancelled.get()) break;
            if (System.nanoTime() >= deadline) {
                timedOut = true;
                break;
            }
            for (int dx = -ring; dx <= ring; dx++) {
                int dzStep = (Math.abs(dx) == ring || ring == 0) ? 1 : (2 * ring);
                for (int dz = -ring; dz <= ring; dz += dzStep) {
                    if ((++stepCounter & 31) == 0) {
                        if (cancelled.get()) break outer;
                        if (System.nanoTime() >= deadline) {
                            timedOut = true;
                            break outer;
                        }
                    }
                    long lx = (long) ox + (long) dx * alignedStep;
                    long lz = (long) oz + (long) dz * alignedStep;
                    if (lx < -KikoSeedSearch.MAX_COORD_BOUND || lx > KikoSeedSearch.MAX_COORD_BOUND
                        || lz < -KikoSeedSearch.MAX_COORD_BOUND || lz > KikoSeedSearch.MAX_COORD_BOUND) {
                        continue;
                    }
                    int x = (int) lx;
                    int z = (int) lz;
                    double dSq = KikoSeedSearch.distSq(ox, oz, x, z);
                    if (dSq > radiusSq) continue;

                    boolean tooClose = false;
                    for (AcceptedBiome prev : accepted) {
                        if (KikoSeedSearch.distSq(prev.x, prev.z, x, z) < minSepSq) {
                            tooClose = true;
                            break;
                        }
                    }
                    if (tooClose) continue;

                    for (int sy : sampleYs) {
                        Holder<Biome> b = resolver.getNoiseBiome(x >> 2, sy >> 2, z >> 2);
                        if (targets.contains(b)) {
                            String bId = KikoSeedSearch.holderId(b);
                            int reportY = sy;
                            if (!isCaveBiomeId(bId) && ctx.dimensionKey() != Level.NETHER) {
                                int surface = ctx.generator().getFirstFreeHeight(
                                    x, z, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, ctx.heightAccessor(), ctx.randomState()) - 1;
                                if (surface > ctx.generator().getMinY()) {
                                    reportY = surface;
                                }
                            }
                            accepted.add(new AcceptedBiome(x, reportY, z, bId, Math.sqrt(dSq)));
                            if (accepted.size() >= limit) break outer;
                            break;
                        }
                    }
                }
            }
        }

        accepted.sort(Comparator.comparingDouble(AcceptedBiome::dist));
        var results = new ArrayList<Map<String, Object>>(accepted.size());
        for (AcceptedBiome hit : accepted) {
            var row = new LinkedHashMap<String, Object>();
            row.put("biome", hit.biomeId);
            row.put("position", List.of(hit.x, hit.y, hit.z));
            row.put("chunk", List.of(hit.x >> 4, hit.z >> 4));
            row.put("distance", KikoSeedSearch.round1(hit.dist));
            row.put("direction", KikoSeedSearch.compassDirection(hit.x - ox, hit.z - oz));
            KikoSeedSearch.appendCrossDimensionCoords(row, ctx.dimensionKey(), hit.x, hit.z);
            results.add(row);
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("dimension", ctx.dimensionId());
        out.put("search_center", List.of(ctx.origin().x(), ctx.origin().y(), ctx.origin().z()));
        out.put("center_source", ctx.origin().source());
        out.put("radius", radius);
        out.put("step", alignedStep);
        if (timedOut) out.put("partial_timeout", true);
        out.put("found", results.size());
        out.put("results", results);
        return out;
    }

    private static boolean isCaveBiomeId(String biomeId) {
        return biomeId.endsWith(":deep_dark") || biomeId.endsWith(":lush_caves") || biomeId.endsWith(":dripstone_caves");
    }
}
