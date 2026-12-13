package top.spco.kiko.world;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.WorldgenRandom;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 史莱姆区块与多区块史莱姆农场选址定位器：
 * 支持原版史莱姆区块公式校验、周围 ASCII 俯视图、最近史莱姆区块搜索、
 * 连续正方阵（如 2x2 四联/3x3 九联）以及 15 行滑动前缀和加速的 128 格挂机球最大化搜索。
 */
final class KikoSlimeLocator {
    private static final long SLIME_SCRAMBLER = 987234911L;

    private KikoSlimeLocator() {}

    /**
     * 按原版种子公式判断指定区块是否为史莱姆生成区块。
     */
    static boolean isSlimeChunk(long worldSeed, int chunkX, int chunkZ) {
        return WorldgenRandom.seedSlimeChunk(chunkX, chunkZ, worldSeed, SLIME_SCRAMBLER).nextInt(10) == 0;
    }

    /**
     * 执行史莱姆区块检查、最近搜索或聚落选址。
     */
    static Map<String, Object> runSlimeSearch(
        KikoSeedSearch.LevelContext ctx,
        String mode,
        int radius,
        int limit,
        int gridRadius,
        String clusterType,
        int boxSize,
        int minSlimeChunks,
        AtomicBoolean cancelled
    ) {
        int ox = ctx.origin().x();
        int oz = ctx.origin().z();
        int centerCx = ox >> 4;
        int centerCz = oz >> 4;

        var out = new LinkedHashMap<String, Object>();
        out.put("mode", mode);
        out.put("dimension", ctx.dimensionId());
        out.put("search_center", List.of(ox, ctx.origin().y(), oz));
        out.put("center_source", ctx.origin().source());

        if ("check".equals(mode)) {
            boolean centerSlime = isSlimeChunk(ctx.seed(), centerCx, centerCz);
            var slimeInGrid = new ArrayList<Map<String, Object>>();
            var mapLines = new ArrayList<String>(gridRadius * 2 + 1);
            for (int dz = -gridRadius; dz <= gridRadius; dz++) {
                var sb = new StringBuilder(gridRadius * 2 + 1);
                for (int dx = -gridRadius; dx <= gridRadius; dx++) {
                    int cx = centerCx + dx;
                    int cz = centerCz + dz;
                    boolean slime = isSlimeChunk(ctx.seed(), cx, cz);
                    if (dx == 0 && dz == 0) {
                        sb.append(slime ? '★' : '○');
                    } else {
                        sb.append(slime ? '■' : '□');
                    }
                    if (slime) {
                        slimeInGrid.add(formatSlimeChunkEntry(cx, cz, ox, oz));
                    }
                }
                mapLines.add(sb.toString());
            }
            out.put("center_chunk", List.of(centerCx, centerCz));
            out.put("is_slime_chunk", centerSlime);
            out.put("grid_radius", gridRadius);
            out.put("ascii_map_legend", "上北(-Z)下南(+Z)左西(-X)右东(+X)：★=中心且为史莱姆区块，○=中心非史莱姆区块，■=史莱姆区块，□=普通区块");
            out.put("ascii_map", mapLines);
            out.put("slime_chunks_in_grid", slimeInGrid);
            return out;
        }

        long deadline = System.nanoTime() + KikoSeedSearch.SEARCH_TIME_BUDGET_NS;
        boolean timedOut = false;

        if ("nearest".equals(mode)) {
            int maxChunkR = (radius + 8) >> 4;
            double radiusSq = (double) radius * radius;
            var hits = new ArrayList<ChunkPos>();
            int stepCounter = 0;
            outer:
            for (int ring = 0; ring <= maxChunkR; ring++) {
                if (cancelled.get()) break;
                if (System.nanoTime() >= deadline) {
                    timedOut = true;
                    break;
                }
                for (int dx = -ring; dx <= ring; dx++) {
                    int dzStep = (Math.abs(dx) == ring || ring == 0) ? 1 : (2 * ring);
                    for (int dz = -ring; dz <= ring; dz += dzStep) {
                        if ((++stepCounter & 63) == 0) {
                            if (cancelled.get()) break outer;
                            if (System.nanoTime() >= deadline) {
                                timedOut = true;
                                break outer;
                            }
                        }
                        int cx = centerCx + dx;
                        int cz = centerCz + dz;
                        int bx = (cx << 4) + 8;
                        int bz = (cz << 4) + 8;
                        if (KikoSeedSearch.distSq(ox, oz, bx, bz) > radiusSq) continue;
                        if (isSlimeChunk(ctx.seed(), cx, cz)) {
                            hits.add(new ChunkPos(cx, cz));
                        }
                    }
                }
                if (hits.size() >= limit && ring >= 2) {
                    hits.sort(Comparator.comparingDouble(cp -> KikoSeedSearch.distSq(ox, oz, (cp.x() << 4) + 8, (cp.z() << 4) + 8)));
                    double kth = Math.sqrt(KikoSeedSearch.distSq(ox, oz, (hits.get(limit - 1).x() << 4) + 8, (hits.get(limit - 1).z() << 4) + 8));
                    if ((ring - 1) * 16.0 > kth) break outer;
                }
            }
            hits.sort(Comparator.comparingDouble(cp -> KikoSeedSearch.distSq(ox, oz, (cp.x() << 4) + 8, (cp.z() << 4) + 8)));
            var rows = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < Math.min(limit, hits.size()); i++) {
                ChunkPos cp = hits.get(i);
                rows.add(formatSlimeChunkEntry(cp.x(), cp.z(), ox, oz));
            }
            out.put("radius", radius);
            if (timedOut) out.put("partial_timeout", true);
            out.put("found", rows.size());
            out.put("results", rows);
            return out;
        }

        // 聚落模式：contiguous_box（连续方阵）或 afk_sphere（128 格刷怪球内最多史莱姆区块）
        out.put("cluster_type", clusterType);
        out.put("radius", radius);

        if ("afk_sphere".equals(clusterType)) {
            int minCx = Math.ceilDiv(ox - radius - 8, 16);
            int maxCx = Math.floorDiv(ox + radius - 8, 16);
            int minCz = Math.ceilDiv(oz - radius - 8, 16);
            int maxCz = Math.floorDiv(oz + radius - 8, 16);
            int width = maxCx - minCx + 15;
            short[][] prefix = new short[15][width + 1];
            int[] halfWidths = new int[15];
            for (int dz = -7; dz <= 7; dz++) halfWidths[dz + 7] = (int) Math.sqrt(56.25 - dz * dz);
            record SphereSpot(int cx, int cz, int count, double distSq) {}
            var order = Comparator.<SphereSpot>comparingInt(SphereSpot::count).reversed()
                .thenComparingDouble(SphereSpot::distSq).thenComparingInt(SphereSpot::cz).thenComparingInt(SphereSpot::cx);
            // 每个已选中心最多排斥周围 15 x 15 个重叠中心候选点
            int keep = 1 + (limit - 1) * 225;
            var best = new PriorityQueue<SphereSpot>(keep, order.reversed());
            double radiusSq = (double) radius * radius;
            int nextCz = minCz;
            for (int rowZ = minCz - 7; rowZ <= maxCz + 7; rowZ++) {
                if (cancelled.get() || System.nanoTime() >= deadline) {
                    timedOut = !cancelled.get();
                    break;
                }
                short[] row = prefix[Math.floorMod(rowZ, 15)];
                for (int x = 0; x < width; x++) {
                    row[x + 1] = (short) (row[x] + (isSlimeChunk(ctx.seed(), minCx - 7 + x, rowZ) ? 1 : 0));
                }
                int cz = rowZ - 7;
                if (cz < minCz) continue;
                int bz = (cz << 4) + 8;
                int firstRow = Math.floorMod(cz - 7, 15);
                for (int cx = minCx; cx <= maxCx; cx++) {
                    int bx = (cx << 4) + 8;
                    double dSq = KikoSeedSearch.distSq(ox, oz, bx, bz);
                    if (dSq > radiusSq || Math.abs(bx) > KikoSeedSearch.MAX_COORD_BOUND || Math.abs(bz) > KikoSeedSearch.MAX_COORD_BOUND) {
                        continue;
                    }
                    int base = cx - minCx + 7;
                    int count = 0;
                    int rowIndex = firstRow;
                    for (int half : halfWidths) {
                        short[] band = prefix[rowIndex];
                        count += band[base + half + 1] - band[base - half];
                        if (++rowIndex == 15) rowIndex = 0;
                    }
                    if (count < minSlimeChunks) continue;
                    var worst = best.peek();
                    if (best.size() == keep) {
                        if (count < worst.count || (count == worst.count && dSq >= worst.distSq)) continue;
                        best.remove();
                    }
                    best.add(new SphereSpot(cx, cz, count, dSq));
                }
                nextCz = cz + 1;
            }
            if (timedOut) out.put("unsearched_center_chunk_z", List.of(nextCz, maxCz));
            var candidates = new ArrayList<>(best);
            candidates.sort(order);
            var chosen = new ArrayList<SphereSpot>();
            for (SphereSpot s : candidates) {
                boolean overlaps = false;
                for (SphereSpot prev : chosen) {
                    if (Math.abs(prev.cx - s.cx) < 8 && Math.abs(prev.cz - s.cz) < 8) {
                        overlaps = true;
                        break;
                    }
                }
                if (!overlaps) {
                    chosen.add(s);
                    if (chosen.size() >= limit) break;
                }
            }
            var clusters = new ArrayList<Map<String, Object>>(chosen.size());
            for (SphereSpot s : chosen) {
                int afkX = (s.cx << 4) + 8;
                int afkZ = (s.cz << 4) + 8;
                var chunksList = new ArrayList<List<Integer>>();
                for (int dz = -7; dz <= 7; dz++) {
                    int scz = s.cz + dz;
                    for (int dx = -halfWidths[dz + 7]; dx <= halfWidths[dz + 7]; dx++) {
                        int scx = s.cx + dx;
                        if (isSlimeChunk(ctx.seed(), scx, scz)) chunksList.add(List.of(scx, scz));
                    }
                }
                var row = new LinkedHashMap<String, Object>();
                row.put("slime_chunk_count", s.count);
                row.put("afk_horizontal_center", List.of(afkX, afkZ));
                row.put("center_chunk", List.of(s.cx, s.cz));
                row.put("distance", KikoSeedSearch.round1(Math.sqrt(s.distSq)));
                row.put("direction", KikoSeedSearch.compassDirection(afkX - ox, afkZ - oz));
                row.put("nether_portal", List.of(Math.floorDiv(afkX, 8), Math.floorDiv(afkZ, 8)));
                row.put("slime_chunks", chunksList);
                clusters.add(row);
            }
            if (timedOut) out.put("partial_timeout", true);
            out.put("min_slime_chunks", minSlimeChunks);
            out.put("found", clusters.size());
            out.put("clusters", clusters);
            return out;
        }

        // 连续正方阵模式（如 2x2 四联或 3x3 九联史莱姆区块）
        int maxChunkR = Math.ceilDiv(radius + boxSize * 8, 16);
        double radiusSq = (double) radius * radius;
        record BoxCluster(int minCx, int minCz, double dist) {}
        var boxes = new ArrayList<BoxCluster>();
        int boxSteps = 0;
        outerBox:
        for (int ring = 0; ring <= maxChunkR; ring++) {
            if (cancelled.get()) break;
            if ((ring & 15) == 0 && System.nanoTime() >= deadline) {
                timedOut = true;
                break;
            }
            for (int dx = -ring; dx <= ring; dx++) {
                int dzStep = (Math.abs(dx) == ring || ring == 0) ? 1 : (2 * ring);
                for (int dz = -ring; dz <= ring; dz += dzStep) {
                    if ((++boxSteps & 63) == 0) {
                        if (cancelled.get()) break outerBox;
                        if (System.nanoTime() >= deadline) {
                            timedOut = true;
                            break outerBox;
                        }
                    }
                    int cx = centerCx + dx;
                    int cz = centerCz + dz;
                    long lcx = ((long) cx << 4) + (long) boxSize * 8L;
                    long lcz = ((long) cz << 4) + (long) boxSize * 8L;
                    if (lcx < -KikoSeedSearch.MAX_COORD_BOUND || lcx > KikoSeedSearch.MAX_COORD_BOUND
                        || lcz < -KikoSeedSearch.MAX_COORD_BOUND || lcz > KikoSeedSearch.MAX_COORD_BOUND) {
                        continue;
                    }
                    int centerX = (int) lcx;
                    int centerZ = (int) lcz;
                    double dSq = KikoSeedSearch.distSq(ox, oz, centerX, centerZ);
                    if (dSq > radiusSq) continue;
                    boolean allSlime = true;
                    for (int bz = 0; bz < boxSize && allSlime; bz++) {
                        for (int bx = 0; bx < boxSize; bx++) {
                            if (!isSlimeChunk(ctx.seed(), cx + bx, cz + bz)) {
                                allSlime = false;
                                break;
                            }
                        }
                    }
                    if (allSlime) {
                        boxes.add(new BoxCluster(cx, cz, Math.sqrt(dSq)));
                    }
                }
            }
            if (boxes.size() >= limit && ring >= 2) {
                boxes.sort(Comparator.comparingDouble(BoxCluster::dist));
                if ((ring - 1) * 16.0 > boxes.get(limit - 1).dist + boxSize * 16.0) {
                    break outerBox;
                }
            }
        }
        boxes.sort(Comparator.comparingDouble(BoxCluster::dist));
        var clusters = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < Math.min(limit, boxes.size()); i++) {
            BoxCluster b = boxes.get(i);
            int centerX = (b.minCx << 4) + boxSize * 8;
            int centerZ = (b.minCz << 4) + boxSize * 8;
            var row = new LinkedHashMap<String, Object>();
            row.put("box_size", boxSize + "x" + boxSize);
            row.put("slime_chunk_count", boxSize * boxSize);
            row.put("min_chunk", List.of(b.minCx, b.minCz));
            row.put("max_chunk", List.of(b.minCx + boxSize - 1, b.minCz + boxSize - 1));
            row.put("block_bounds", List.of(
                b.minCx << 4, b.minCz << 4,
                ((b.minCx + boxSize) << 4) - 1, ((b.minCz + boxSize) << 4) - 1));
            row.put("afk_horizontal_center", List.of(centerX, centerZ));
            row.put("distance", KikoSeedSearch.round1(b.dist));
            row.put("direction", KikoSeedSearch.compassDirection(centerX - ox, centerZ - oz));
            row.put("nether_portal", List.of(Math.floorDiv(centerX, 8), Math.floorDiv(centerZ, 8)));
            clusters.add(row);
        }
        if (timedOut) out.put("partial_timeout", true);
        out.put("box_size", boxSize);
        out.put("found", clusters.size());
        out.put("clusters", clusters);
        return out;
    }

    private static Map<String, Object> formatSlimeChunkEntry(int cx, int cz, int ox, int oz) {
        int centerX = (cx << 4) + 8;
        int centerZ = (cz << 4) + 8;
        var row = new LinkedHashMap<String, Object>();
        row.put("chunk", List.of(cx, cz));
        row.put("center_xz", List.of(centerX, centerZ));
        row.put("block_bounds_xz", List.of(cx << 4, cz << 4, (cx << 4) + 15, (cz << 4) + 15));
        row.put("max_spawn_y", 39);
        row.put("distance", KikoSeedSearch.round1(Math.hypot(centerX - ox, centerZ - oz)));
        row.put("direction", KikoSeedSearch.compassDirection(centerX - ox, centerZ - oz));
        return row;
    }
}
