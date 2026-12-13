package top.spco.kiko.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 仓库三维布尔区域（{@code add} / {@code subtract} CSG 矩形序列）扫描面精确体积计算、
 * 区块覆盖求解、跨仓库三维重叠检测与模糊名称评分工具类。
 */
final class KikoWarehouseGeometry {
    private KikoWarehouseGeometry() {}

    /**
     * 按区域操作顺序判断指定方块坐标是否位于仓库有效空间内。
     */
    static boolean contains(List<KikoWarehouses.RegionBox> regions, int x, int y, int z) {
        boolean inside = false;
        for (int i = 0; i < regions.size(); i++) {
            KikoWarehouses.RegionBox r = regions.get(i);
            if (r.contains(x, y, z)) {
                inside = r.op().equals("add");
            }
        }
        return inside;
    }

    /**
     * 计算所有 {@code add} 区域合并后的外接轴对齐包围盒；不存在 {@code add} 区域时返回 {@code null}。
     */
    static KikoWarehouses.Bounds boundsOf(List<KikoWarehouses.RegionBox> regions) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        boolean found = false;
        for (KikoWarehouses.RegionBox r : regions) {
            if (!r.op().equals("add")) continue;
            found = true;
            if (r.x1() < minX) minX = r.x1();
            if (r.y1() < minY) minY = r.y1();
            if (r.z1() < minZ) minZ = r.z1();
            if (r.x2() > maxX) maxX = r.x2();
            if (r.y2() > maxY) maxY = r.y2();
            if (r.z2() > maxZ) maxZ = r.z2();
        }
        return found ? new KikoWarehouses.Bounds(minX, minY, minZ, maxX, maxY, maxZ) : null;
    }

    /**
     * 计算仓库经扣减后实际包含至少一个有效方块的区块压缩键集合。
     */
    static Set<Long> coveredChunks(List<KikoWarehouses.RegionBox> regions) {
        var chunks = new LinkedHashSet<Long>();
        KikoWarehouses.Bounds bounds = boundsOf(regions);
        if (bounds == null) return chunks;
        boolean hasSubtract = false;
        for (KikoWarehouses.RegionBox r : regions) {
            if ("subtract".equals(r.op())) {
                hasSubtract = true;
                break;
            }
        }
        var candidates = new LinkedHashSet<Long>();
        for (KikoWarehouses.RegionBox r : regions) {
            if (!r.op().equals("add")) continue;
            int minCx = r.x1() >> 4, maxCx = r.x2() >> 4;
            int minCz = r.z1() >> 4, maxCz = r.z2() >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    candidates.add(packChunk(cx, cz));
                    if (!hasSubtract && candidates.size() > KikoWarehouses.MAX_UNION_CHUNKS) return candidates;
                }
            }
        }
        if (!hasSubtract) return candidates;
        for (long packed : candidates) {
            int cx = chunkX(packed), cz = chunkZ(packed);
            if (chunkHasEffectiveBlocks(regions, cx, cz, bounds.minY(), bounds.maxY())) {
                chunks.add(packed);
                if (chunks.size() > KikoWarehouses.MAX_UNION_CHUNKS) return chunks;
            }
        }
        return chunks;
    }

    private static boolean chunkHasEffectiveBlocks(List<KikoWarehouses.RegionBox> regions, int cx, int cz, int minY, int maxY) {
        int cMinX = cx << 4, cMaxX = cMinX + 15;
        int cMinZ = cz << 4, cMaxZ = cMinZ + 15;
        long[] xs = uniqueAxisPlanes(regions, null, 0, cMinX, cMaxX);
        long[] ys = uniqueAxisPlanes(regions, null, 1, minY, maxY);
        long[] zs = uniqueAxisPlanes(regions, null, 2, cMinZ, cMaxZ);
        if (xs.length < 2 || ys.length < 2 || zs.length < 2) return false;
        for (int i = 0; i < xs.length - 1; i++) {
            int sx = (int) xs[i];
            for (int j = 0; j < ys.length - 1; j++) {
                int sy = (int) ys[j];
                for (int k = 0; k < zs.length - 1; k++) {
                    if (contains(regions, sx, sy, (int) zs[k])) return true;
                }
            }
        }
        return false;
    }

    static long packChunk(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xffffffffL);
    }

    static int chunkX(long packed) {
        return (int) (packed >> 32);
    }

    static int chunkZ(long packed) {
        return (int) packed;
    }

    /**
     * 基于三维坐标离散化（扫描面细分）精确计算 CSG 区域的有效方块总体积。
     */
    static long effectiveBlocks(List<KikoWarehouses.RegionBox> regions) {
        KikoWarehouses.Bounds bounds = boundsOf(regions);
        if (bounds == null) return 0L;
        long[] xs = uniqueAxisPlanes(regions, null, 0, bounds.minX(), bounds.maxX());
        long[] ys = uniqueAxisPlanes(regions, null, 1, bounds.minY(), bounds.maxY());
        long[] zs = uniqueAxisPlanes(regions, null, 2, bounds.minZ(), bounds.maxZ());
        if (xs.length < 2 || ys.length < 2 || zs.length < 2) return 0L;
        long total = 0L;
        for (int i = 0; i < xs.length - 1; i++) {
            long dx = xs[i + 1] - xs[i];
            int sx = (int) xs[i];
            for (int j = 0; j < ys.length - 1; j++) {
                long dy = ys[j + 1] - ys[j];
                int sy = (int) ys[j];
                for (int k = 0; k < zs.length - 1; k++) {
                    int sz = (int) zs[k];
                    if (contains(regions, sx, sy, sz)) {
                        total += dx * dy * (zs[k + 1] - zs[k]);
                    }
                }
            }
        }
        return total;
    }

    /**
     * 精确计算两个仓库有效三维区域的交集体积、重叠包围盒与一个重叠样本坐标；无重叠时返回 {@code null}。
     */
    static KikoWarehouses.Overlap computeOverlap(String nameA, List<KikoWarehouses.RegionBox> a,
                                                 String nameB, List<KikoWarehouses.RegionBox> b) {
        KikoWarehouses.Bounds ba = boundsOf(a);
        KikoWarehouses.Bounds bb = boundsOf(b);
        if (ba == null || bb == null || !ba.intersects(bb)) return null;

        int clipMinX = Math.max(ba.minX(), bb.minX()), clipMaxX = Math.min(ba.maxX(), bb.maxX());
        int clipMinY = Math.max(ba.minY(), bb.minY()), clipMaxY = Math.min(ba.maxY(), bb.maxY());
        int clipMinZ = Math.max(ba.minZ(), bb.minZ()), clipMaxZ = Math.min(ba.maxZ(), bb.maxZ());

        long[] xs = uniqueAxisPlanes(a, b, 0, clipMinX, clipMaxX);
        long[] ys = uniqueAxisPlanes(a, b, 1, clipMinY, clipMaxY);
        long[] zs = uniqueAxisPlanes(a, b, 2, clipMinZ, clipMaxZ);
        if (xs.length < 2 || ys.length < 2 || zs.length < 2) return null;

        long volume = 0L;
        int ovMinX = Integer.MAX_VALUE, ovMinY = Integer.MAX_VALUE, ovMinZ = Integer.MAX_VALUE;
        int ovMaxX = Integer.MIN_VALUE, ovMaxY = Integer.MIN_VALUE, ovMaxZ = Integer.MIN_VALUE;
        List<Integer> sample = null;

        for (int i = 0; i < xs.length - 1; i++) {
            long dx = xs[i + 1] - xs[i];
            int sx = (int) xs[i];
            int ex = (int) (xs[i + 1] - 1L);
            for (int j = 0; j < ys.length - 1; j++) {
                long dy = ys[j + 1] - ys[j];
                int sy = (int) ys[j];
                int ey = (int) (ys[j + 1] - 1L);
                for (int k = 0; k < zs.length - 1; k++) {
                    int sz = (int) zs[k];
                    if (contains(a, sx, sy, sz) && contains(b, sx, sy, sz)) {
                        int ez = (int) (zs[k + 1] - 1L);
                        volume += dx * dy * (zs[k + 1] - zs[k]);
                        if (sx < ovMinX) ovMinX = sx;
                        if (ex > ovMaxX) ovMaxX = ex;
                        if (sy < ovMinY) ovMinY = sy;
                        if (ey > ovMaxY) ovMaxY = ey;
                        if (sz < ovMinZ) ovMinZ = sz;
                        if (ez > ovMaxZ) ovMaxZ = ez;
                        if (sample == null) sample = List.of(sx, sy, sz);
                    }
                }
            }
        }
        if (volume <= 0L) return null;
        return new KikoWarehouses.Overlap(nameA, nameB, volume,
            new KikoWarehouses.Bounds(ovMinX, ovMinY, ovMinZ, ovMaxX, ovMaxY, ovMaxZ), sample);
    }

    static List<KikoWarehouses.Overlap> findRegionOverlaps(List<KikoWarehouses.Warehouse> existing, long excludeId,
                                                           String name, String dimension,
                                                           List<KikoWarehouses.RegionBox> regions) {
        var overlaps = new ArrayList<KikoWarehouses.Overlap>();
        for (KikoWarehouses.Warehouse other : existing) {
            if (other.id() == excludeId || !other.dimension().equals(dimension)) continue;
            KikoWarehouses.Overlap ov = computeOverlap(name, regions, other.name(), other.regions());
            if (ov != null) overlaps.add(ov);
        }
        return overlaps;
    }

    private static long[] uniqueAxisPlanes(List<KikoWarehouses.RegionBox> a, List<KikoWarehouses.RegionBox> b,
                                           int axis, int clipMin, int clipMax) {
        int cap = (a.size() + (b == null ? 0 : b.size())) * 2 + 2;
        long[] raw = new long[cap];
        int n = 0;
        raw[n++] = clipMin;
        raw[n++] = (long) clipMax + 1L;
        for (KikoWarehouses.RegionBox r : a) {
            long lo = Math.max((long) clipMin, r.min(axis));
            long hi = Math.min((long) clipMax + 1L, (long) r.max(axis) + 1L);
            if (lo < hi) {
                raw[n++] = lo;
                raw[n++] = hi;
            }
        }
        if (b != null) {
            for (KikoWarehouses.RegionBox r : b) {
                long lo = Math.max((long) clipMin, r.min(axis));
                long hi = Math.min((long) clipMax + 1L, (long) r.max(axis) + 1L);
                if (lo < hi) {
                    raw[n++] = lo;
                    raw[n++] = hi;
                }
            }
        }
        Arrays.sort(raw, 0, n);
        int unique = 0;
        for (int i = 0; i < n; i++) {
            if (unique == 0 || raw[i] != raw[unique - 1]) {
                raw[unique++] = raw[i];
            }
        }
        return Arrays.copyOf(raw, unique);
    }

    static List<KikoWarehouses.RegionBox> parseRegions(JsonArray array) {
        var list = new ArrayList<KikoWarehouses.RegionBox>(array.size());
        for (JsonElement elem : array) {
            JsonObject obj = elem.getAsJsonObject();
            list.add(KikoWarehouses.RegionBox.normalized(
                obj.get("op").getAsString(),
                obj.get("x1").getAsInt(), obj.get("y1").getAsInt(), obj.get("z1").getAsInt(),
                obj.get("x2").getAsInt(), obj.get("y2").getAsInt(), obj.get("z2").getAsInt()));
        }
        return list;
    }

    static List<KikoWarehouses.TablePos> parseCraftingTables(JsonArray array) {
        if (array == null || array.isEmpty()) return List.of();
        var list = new ArrayList<KikoWarehouses.TablePos>(array.size());
        for (JsonElement elem : array) {
            JsonObject obj = elem.getAsJsonObject();
            list.add(new KikoWarehouses.TablePos(obj.get("x").getAsInt(), obj.get("y").getAsInt(), obj.get("z").getAsInt()));
        }
        return list;
    }

    static String validateRegions(List<KikoWarehouses.RegionBox> regions) {
        if (regions.isEmpty()) return "仓库至少需要一个 add 矩形区域。";
        if (regions.size() > KikoWarehouses.MAX_REGIONS_PER_WAREHOUSE) {
            return "单个仓库最多包含 " + KikoWarehouses.MAX_REGIONS_PER_WAREHOUSE + " 个合并/减去矩形区域。";
        }
        if (!regions.getFirst().op().equals("add")) {
            return "第一个区域操作必须为 add（合并），不能先从空区域做 subtract（减去）。";
        }
        for (int i = 0; i < regions.size(); i++) {
            KikoWarehouses.RegionBox r = regions.get(i);
            if (!r.op().equals("add") && !r.op().equals("subtract")) {
                return "区域操作 op 必须为 add 或 subtract。";
            }
            long sx = (long) r.x2() - r.x1() + 1L;
            long sy = (long) r.y2() - r.y1() + 1L;
            long sz = (long) r.z2() - r.z1() + 1L;
            if (sx > KikoWarehouses.MAX_BOX_SPAN || sy > KikoWarehouses.MAX_BOX_SPAN || sz > KikoWarehouses.MAX_BOX_SPAN) {
                return "第 " + i + " 个矩形单轴跨度超过上限（最多 " + KikoWarehouses.MAX_BOX_SPAN + " 格）。";
            }
        }
        if (coveredChunks(regions).size() > KikoWarehouses.MAX_UNION_CHUNKS) {
            return "仓库合并后覆盖的区块数过多（上限 " + KikoWarehouses.MAX_UNION_CHUNKS + " 个区块）。";
        }
        if (effectiveBlocks(regions) <= 0L) {
            return "经过 subtract 扣减后仓库有效区域为空，请检查区域坐标。";
        }
        return null;
    }

    /**
     * 计算查询词与仓库名称、别名及描述的匹配得分（含中文字符覆盖率模糊回退）。
     */
    static int scoreMatch(KikoWarehouses.Warehouse w, String fullQuery, String[] tokens) {
        String nameLow = w.name().toLowerCase(Locale.ROOT);
        String descLow = w.description().toLowerCase(Locale.ROOT);
        var aliasLows = new ArrayList<String>(w.aliases().size());
        for (String a : w.aliases()) aliasLows.add(a.toLowerCase(Locale.ROOT));

        int score = 0;
        if (nameLow.equals(fullQuery)) score += 200;
        for (String a : aliasLows) {
            if (a.equals(fullQuery)) score += 180;
        }
        if (nameLow.contains(fullQuery) || fullQuery.contains(nameLow)) score += 80;
        for (String a : aliasLows) {
            if (a.contains(fullQuery) || fullQuery.contains(a)) score += 70;
        }
        if (!descLow.isEmpty() && descLow.contains(fullQuery)) score += 45;

        int tokenHits = 0;
        for (String token : tokens) {
            int tokenBest = 0;
            if (nameLow.equals(token)) tokenBest = Math.max(tokenBest, 100);
            else if (nameLow.contains(token) || (nameLow.length() >= 2 && token.contains(nameLow))) tokenBest = Math.max(tokenBest, 60);
            for (String a : aliasLows) {
                if (a.equals(token)) tokenBest = Math.max(tokenBest, 95);
                else if (a.contains(token) || (a.length() >= 2 && token.contains(a))) tokenBest = Math.max(tokenBest, 55);
            }
            if (!descLow.isEmpty() && descLow.contains(token)) tokenBest = Math.max(tokenBest, 35);
            if (tokenBest == 0 && token.length() >= 2) {
                tokenBest = Math.max(tokenBest, charCoverageScore(token, nameLow, 28));
                for (String a : aliasLows) {
                    tokenBest = Math.max(tokenBest, charCoverageScore(token, a, 26));
                }
                if (!descLow.isEmpty()) {
                    tokenBest = Math.max(tokenBest, charCoverageScore(token, descLow, 18));
                }
            }
            if (tokenBest > 0) {
                tokenHits++;
                score += tokenBest;
            }
        }
        if (tokens.length > 1 && tokenHits == tokens.length) score += 30;
        return score;
    }

    private static int charCoverageScore(String token, String candidate, int maxPoints) {
        if (candidate.isEmpty()) return 0;
        int matched = 0;
        int total = 0;
        for (int i = 0; i < token.length(); ) {
            int cp = token.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) continue;
            total++;
            if (candidate.indexOf(cp) >= 0) matched++;
        }
        if (total < 2) return 0;
        double ratio = (double) matched / total;
        return ratio >= 0.75 ? (int) Math.round(maxPoints * ratio) : 0;
    }
}
