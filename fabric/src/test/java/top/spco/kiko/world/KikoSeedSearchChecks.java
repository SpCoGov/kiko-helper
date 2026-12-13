package top.spco.kiko.world;

import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoEntityLease;
import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 世界种子保密检索（史莱姆区块聚落、结构挂机球面聚类、群系与地物坐标推算）测试。
 */
public final class KikoSeedSearchChecks {
    private static final long SECRET_TEST_SEED = 20261125987654321L;

    private KikoSeedSearchChecks() {}

    public static void check(Path memory, KikoAiConfig ai) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        HolderLookup.Provider lookup = VanillaRegistries.createWorldLookup();

        checkCompassAndPrivacy();
        checkSlimeChunksAndClusters();
        checkStructureClusterGeometry();
        checkClusterSearchAgainstGrid();
        checkBiomesAndPlacedFeatures(lookup);
        checkToolsetPermissionsAndReadOnly(memory, ai);
    }

    private static void checkCompassAndPrivacy() {
        assert KikoSeedSearch.compassDirection(0, 0).equals("原地");
        assert KikoSeedSearch.compassDirection(100, 0).startsWith("正东");
        assert KikoSeedSearch.compassDirection(-100, 0).startsWith("正西");
        assert KikoSeedSearch.compassDirection(0, -100).startsWith("正北");
        assert KikoSeedSearch.compassDirection(0, 100).startsWith("正南");
        assert KikoSeedSearch.compassDirection(100, -100).startsWith("东北");
        assert KikoSeedSearch.compassDirection(-100, 100).startsWith("西南");
    }

    @SuppressWarnings("unchecked")
    private static void checkSlimeChunksAndClusters() {
        // 1. 9×9 字符网格图校验与原始种子绝对保密断言
        var checkRes = KikoSeedSearch.testSlimeSearch(
            SECRET_TEST_SEED, 0, 0, "check", 512, 5, 4, "contiguous_box", 2, 16);
        String checkJson = OpenAi.JSON.toJson(checkRes);
        assert !checkJson.contains(Long.toString(SECRET_TEST_SEED)) && !checkJson.contains("\"seed\"");
        var ascii = (List<String>) checkRes.get("ascii_map");
        assert ascii.size() == 9 && ascii.get(4).length() == 9;
        char centerChar = ascii.get(4).charAt(4);
        boolean expectedCenterSlime = KikoSeedSearch.isSlimeChunk(SECRET_TEST_SEED, 0, 0);
        assert centerChar == (expectedCenterSlime ? '★' : '○');

        // 2. 按距离由近到远查找史莱姆区块
        var nearestRes = KikoSeedSearch.testSlimeSearch(
            SECRET_TEST_SEED, 100, -200, "nearest", 512, 6, 4, "contiguous_box", 2, 16);
        var nearestList = (List<Map<String, Object>>) nearestRes.get("results");
        assert nearestList.size() == 6;
        double prevDist = -1.0;
        for (var row : nearestList) {
            var chunk = (List<Integer>) row.get("chunk");
            assert KikoSeedSearch.isSlimeChunk(SECRET_TEST_SEED, chunk.get(0), chunk.get(1));
            double d = ((Number) row.get("distance")).doubleValue();
            assert d >= prevDist;
            prevDist = d;
        }

        var edge = KikoSeedSearch.testSlimeSearch(0, 0, 8, "nearest", 31, 4, 0, "", 2, 0);
        assert ((List<Map<String, Object>>) edge.get("results")).stream()
            .anyMatch(hit -> List.of(-2, 0).equals(hit.get("chunk"))) : edge;
        var wide = KikoSeedSearch.testSlimeSearch(1, 8, 8, "cluster", 12_000, 1, 0, "afk_sphere", 2, 42);
        var wideHits = (List<Map<String, Object>>) wide.get("clusters");
        assert !wideHits.isEmpty() && !wide.containsKey("partial_timeout") : wide;
        assert ((Number) wideHits.getFirst().get("slime_chunk_count")).intValue() >= 42;

        // 3. 2×2 紧邻四联史莱姆区块聚落检索
        var quadRes = KikoSeedSearch.testSlimeSearch(
            SECRET_TEST_SEED, 0, 0, "cluster", 4_096, 3, 4, "contiguous_box", 2, 16);
        var quadClusters = (List<Map<String, Object>>) quadRes.get("clusters");
        assert !quadClusters.isEmpty() : "Expected at least one 2x2 slime cluster within 4096 blocks";
        var firstQuad = quadClusters.getFirst();
        var minChunk = (List<Integer>) firstQuad.get("min_chunk");
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                assert KikoSeedSearch.isSlimeChunk(SECRET_TEST_SEED, minChunk.get(0) + dx, minChunk.get(1) + dz);
            }
        }

        // 4. 128 格挂机球体内最大史莱姆区块数量聚落检索
        var sphereRes = KikoSeedSearch.testSlimeSearch(
            SECRET_TEST_SEED, 0, 0, "cluster", 2_048, 2, 4, "afk_sphere", 2, 14);
        var sphereClusters = (List<Map<String, Object>>) sphereRes.get("clusters");
        assert !sphereClusters.isEmpty();
        int topCount = ((Number) sphereClusters.getFirst().get("slime_chunk_count")).intValue();
        assert topCount >= 14;
        for (var cluster : sphereClusters) {
            var center = (List<Integer>) cluster.get("center_chunk");
            var expected = new ArrayList<List<Integer>>();
            for (int dz = -7; dz <= 7; dz++) {
                for (int dx = -7; dx <= 7; dx++) {
                    int cx = center.get(0) + dx, cz = center.get(1) + dz;
                    if (dx * dx + dz * dz <= 56 && KikoSeedSearch.isSlimeChunk(SECRET_TEST_SEED, cx, cz)) {
                        expected.add(List.of(cx, cz));
                    }
                }
            }
            assert cluster.get("slime_chunks").equals(expected);
            assert cluster.get("slime_chunk_count").equals(expected.size());
        }
        assert !OpenAi.JSON.toJson(sphereRes).contains(Long.toString(SECRET_TEST_SEED));
    }

    @SuppressWarnings("unchecked")
    private static void checkStructureClusterGeometry() {
        // 4 座女巫小屋落入半径 128 格挂机球，外加远处 2 座双联与 1 座孤立小屋，自动剪除被支配子集
        var triangle = List.of(new BlockPos(8, 64, 8), new BlockPos(248, 64, 8), new BlockPos(120, 64, 168));
        var triple = KikoSeedSearch.testClusterFinder(triangle, 128, 3, 5);
        assert triple.size() == 1;
        var coords = (List<Integer>) triple.getFirst().get("afk_center");
        var center = new BlockPos(coords.get(0), coords.get(1), coords.get(2));
        assert triangle.stream().allMatch(p -> p.distSqr(center) <= 128 * 128);

        var positions = List.of(
            new BlockPos(920, 64, 940),
            new BlockPos(1080, 65, 940),
            new BlockPos(920, 64, 1060),
            new BlockPos(1080, 63, 1060),
            new BlockPos(3000, 64, 3000),
            new BlockPos(3120, 64, 3040),
            new BlockPos(-5000, 64, -5000)
        );
        var clusters = KikoSeedSearch.testClusterFinder(positions, 128, 2, 5);
        assert clusters.size() == 2 : "Expected 2 non-dominated clusters, got " + clusters;
        var quad = clusters.get(0);
        assert ((Number) quad.get("count")).intValue() == 4;
        assert ((Number) quad.get("max_3d_distance_from_afk")).doubleValue() <= 128.0;
        var afk = (List<Integer>) quad.get("afk_center");
        assert Math.abs(afk.get(0) - 1000) <= 5 && Math.abs(afk.get(2) - 1000) <= 5;
        assert quad.containsKey("nether_portal");

        var pair = clusters.get(1);
        assert ((Number) pair.get("count")).intValue() == 2;
        assert ((Number) pair.get("max_3d_distance_from_afk")).doubleValue() <= 128.0;
    }

    @SuppressWarnings("unchecked")
    private static void checkClusterSearchAgainstGrid() {
        var random = new Random(7163);
        for (int sample = 0; sample < 32; sample++) {
            var positions = new ArrayList<BlockPos>();
            while (positions.size() < 6) {
                var p = new BlockPos(random.nextInt(9) - 4, random.nextInt(9) - 4, random.nextInt(9) - 4);
                if (!positions.contains(p)) positions.add(p);
            }
            var feasible = new HashSet<Integer>();
            for (var center : BlockPos.betweenClosed(-4, -4, -4, 4, 4, 4)) {
                int mask = 0;
                for (int i = 0; i < positions.size(); i++) {
                    if (center.distSqr(positions.get(i)) <= 9) mask |= 1 << i;
                }
                if (Integer.bitCount(mask) >= 2) feasible.add(mask);
            }
            var maximal = new HashSet<>(feasible);
            maximal.removeIf(m -> feasible.stream().anyMatch(other -> !m.equals(other) && (m & other) == m));
            var actual = new HashSet<Integer>();
            for (var group : KikoSeedSearch.testClusterFinder(positions, 3, 2, 64)) {
                int mask = 0;
                for (var member : (List<Map<String, Object>>) group.get("structures")) {
                    var p = (List<Integer>) member.get("position");
                    mask |= 1 << positions.indexOf(new BlockPos(p.get(0), p.get(1), p.get(2)));
                }
                actual.add(mask);
            }
            assert actual.equals(maximal) : positions + " expected " + maximal + " got " + actual;
        }
    }

    @SuppressWarnings("unchecked")
    private static void checkBiomesAndPlacedFeatures(HolderLookup.Provider lookup) {
        var biomeLookup = lookup.lookupOrThrow(Registries.BIOME);
        var preset = lookup.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
            .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD);
        var biomeSource = MultiNoiseBiomeSource.createFromPreset(preset);
        var noiseSettings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
            .getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var generator = new NoiseBasedChunkGenerator(biomeSource, noiseSettings);
        var randomState = RandomState.create(lookup.lookupOrThrow(Registries.NOISE), SECRET_TEST_SEED, noiseSettings.value());

        // 1. 地表与洞穴生物群系检索及种子脱敏校验
        Holder<Biome> plains = biomeLookup.getOrThrow(Biomes.PLAINS);
        Holder<Biome> deepDark = biomeLookup.getOrThrow(Biomes.DEEP_DARK);
        var plainsRes = KikoSeedSearch.testBiomeSearch(
            lookup, generator, randomState, SECRET_TEST_SEED, 0, 0, Set.of(plains), 4_096, 32, 2, 256);
        var plainsHits = (List<Map<String, Object>>) plainsRes.get("results");
        assert plainsHits.size() == 2 : "Expected 2 separated plains patches, got " + plainsRes;
        var p0 = (List<Integer>) plainsHits.get(0).get("position");
        var p1 = (List<Integer>) plainsHits.get(1).get("position");
        assert Math.hypot(p0.get(0) - p1.get(0), p0.get(2) - p1.get(2)) >= 256.0;
        assert p0.get(1) > -64 && p0.get(1) < 320;
        assert !OpenAi.JSON.toJson(plainsRes).contains(Long.toString(SECRET_TEST_SEED));

        var caveRes = KikoSeedSearch.testBiomeSearch(
            lookup, generator, randomState, SECRET_TEST_SEED, 0, 0, Set.of(deepDark), 8_192, 64, 1, 0);
        var caveHits = (List<Map<String, Object>>) caveRes.get("results");
        assert !caveHits.isEmpty() : "Expected to locate deep_dark within 8192 blocks";

        // 2. 地物生成步长索引与 Xoroshiro 紫水晶洞精确坐标及多联挂机点检索
        Map<Identifier, KikoSeedSearch.FeatureStepInfo> featIndex = KikoSeedSearch.testBuildFeatureIndex(lookup, generator);
        var geodeInfo = featIndex.get(Identifier.withDefaultNamespace("amethyst_geode"));
        var wellInfo = featIndex.get(Identifier.withDefaultNamespace("desert_well"));
        var fossilLowerInfo = featIndex.get(Identifier.withDefaultNamespace("fossil_lower"));
        assert geodeInfo != null && Integer.valueOf(24).equals(geodeInfo.rarityChance());
        assert wellInfo != null && Integer.valueOf(1000).equals(wellInfo.rarityChance());
        assert fossilLowerInfo != null && Integer.valueOf(64).equals(fossilLowerInfo.rarityChance());

        var geodeRes = KikoSeedSearch.testFeatureSearch(
            lookup, generator, randomState, SECRET_TEST_SEED, 0, 0, "geode", "nearest", 1_024, 5, 3, 96);
        var geodeHits = (List<Map<String, Object>>) geodeRes.get("results");
        assert geodeHits.size() == 5 : "Expected 5 amethyst geodes within 1024 blocks, got " + geodeRes;
        for (var g : geodeHits) {
            var pos = (List<Integer>) g.get("position");
            assert pos.get(1) >= -58 && pos.get(1) <= 30 : "Geode Y out of vanilla uniform range -58..30: " + pos;
            assert "exact".equals(g.get("confidence"));
        }
        assert !OpenAi.JSON.toJson(geodeRes).contains(Long.toString(SECRET_TEST_SEED));

        var geodeClusterRes = KikoSeedSearch.testFeatureSearch(
            lookup, generator, randomState, SECRET_TEST_SEED, 0, 0, "amethyst_geode", "cluster", 2_048, 3, 3, 96);
        var geodeClusters = (List<Map<String, Object>>) geodeClusterRes.get("clusters");
        assert !geodeClusters.isEmpty() : "Expected at least one 3+ amethyst geode cluster within 2048 blocks";
        assert ((Number) geodeClusters.getFirst().get("count")).intValue() >= 3;
        assert ((Number) geodeClusters.getFirst().get("max_3d_distance_from_afk")).doubleValue() <= 96.0;
    }

    private static void checkToolsetPermissionsAndReadOnly(Path memory, KikoAiConfig ai) throws Exception {
        for (String tool : List.of("locate_structures", "locate_biomes", "find_slime_chunks", "locate_features")) {
            assert KikoSeedSearch.isSeedSearchTool(tool);
            assert KikoAgent.isReadOnlyTool(tool);
            assert !KikoEntityLease.requiresBodyLease(tool);
        }

        // 主代理、外部平台调用方与只读子代理均可通过 enable_toolset("seed_search") 解锁检索工具
        try (var primary = new KikoTools(memory, ai, (name, args) -> Map.of("tool", name), true);
             var external = KikoTools.forExternalCaller(memory, ai, (name, args) -> Map.of("tool", name), null);
             var research = new KikoTools(memory, ai, (name, args) -> Map.of("tool", name), false)) {
            for (var tools : List.of(primary, external, research)) {
                var unlock = JsonParser.parseString(OpenAi.JSON.toJson(
                    tools.call("enable_toolset", "{\"toolsets\":[\"seed_search\"]}"))).getAsJsonObject();
                assert !unlock.has("error") : unlock.toString();
                Set<String> active = tools.activeDefinitions(null).stream()
                    .map(d -> d.get("name").getAsString())
                    .collect(Collectors.toSet());
                assert active.containsAll(List.of(
                    "locate_structures", "locate_biomes", "find_slime_chunks", "locate_features"));
            }
        }
    }
}
