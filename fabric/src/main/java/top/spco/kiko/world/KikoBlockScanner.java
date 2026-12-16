package top.spco.kiko.world;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 三维方块区域调色板字典（{@code map}）与分层字符图（{@code grid}）扫描器。
 */
public sealed class KikoBlockScanner permits KikoWorld.BlockScan {
    public static final int MAX_VOLUME = 32_768;
    public static final int MAX_MAP_ENTRIES = 1_500;

    private static final int MAX_MAP_CHARS = 20_000;
    private static final int MAX_GRID_CHARS = 18_000;
    private static final String SYMBOLS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789#@$%&*+=~^:;!<>()[]{}/_-";

    protected KikoBlockScanner() {}

    /** 按三维坐标读取方块。null 表示数据源没有覆盖此位置，与空气分开。 */
    @FunctionalInterface
    public interface BlockAt {
        Block get(int x, int y, int z);
    }

    private static String blockName(Block block) {
        var id = BuiltInRegistries.BLOCK.getKey(block);
        return id.getNamespace().equals(Identifier.DEFAULT_NAMESPACE) ? id.getPath() : id.toString();
    }

    /**
     * 校验包围盒总体积是否不超过单次扫描上限。
     */
    public static String validateBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        long sizeX = (long) maxX - minX + 1;
        long sizeY = (long) maxY - minY + 1;
        long sizeZ = (long) maxZ - minZ + 1;
        if (sizeX > MAX_VOLUME || sizeY > MAX_VOLUME || sizeZ > MAX_VOLUME || sizeX * sizeY > MAX_VOLUME / sizeZ) {
            return "查询范围过大，单次最多读取 " + MAX_VOLUME + " 个方块。";
        }
        return null;
    }

    /**
     * 扫描指定包围盒内的方块并以调色板坐标字典或按层字符网格输出。
     */
    public static Map<String, Object> scan(String dimension, int x1, int y1, int z1, int x2, int y2, int z2,
                                           String filterMode, List<String> filterIds, String format, BlockAt reader) {
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        String boxError = validateBox(minX, minY, minZ, maxX, maxY, maxZ);
        if (boxError != null) return Map.of("error", boxError);
        int sizeX = maxX - minX + 1, sizeY = maxY - minY + 1, sizeZ = maxZ - minZ + 1;
        int volume = sizeX * sizeY * sizeZ;

        boolean include = filterMode.equals("include");
        boolean exclude = filterMode.equals("exclude");
        if (!include && !exclude && !filterMode.equals("none")) return Map.of("error", "不支持的过滤模式。");
        Set<Block> filter = Set.of();
        if (include || exclude) {
            if (filterIds.isEmpty()) return Map.of("error", "选择 include 或 exclude 过滤模式时，blocks 列表不能为空。");
            filter = new HashSet<>();
            for (String raw : filterIds) {
                var id = Identifier.tryParse(raw.strip());
                if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
                    return Map.of("error", "未知方块 ID：" + raw);
                }
                filter.add(BuiltInRegistries.BLOCK.getValue(id));
            }
        }

        var nameCache = new IdentityHashMap<Block, String>();
        var result = new LinkedHashMap<String, Object>();
        result.put("dimension", dimension);
        result.put("from", List.of(minX, minY, minZ));
        result.put("to", List.of(maxX, maxY, maxZ));
        result.put("size", List.of(sizeX, sizeY, sizeZ));
        result.put("format", format);
        result.put("filter_mode", filterMode);
        result.put("total_scanned", volume);
        int uncovered = 0;

        if (format.equals("map")) {
            var paletteIds = new IdentityHashMap<Block, Integer>();
            var palette = new LinkedHashMap<String, Integer>();
            var blocks = new LinkedHashMap<String, Integer>();
            int matched = 0;
            int approxChars = 0;
            boolean truncated = false;
            for (int dy = 0; dy < sizeY; dy++) {
                for (int dz = 0; dz < sizeZ; dz++) {
                    for (int dx = 0; dx < sizeX; dx++) {
                        int x = minX + dx, y = minY + dy, z = minZ + dz;
                        var block = reader.get(x, y, z);
                        if (block == null) { uncovered++; continue; }
                        if ((include && !filter.contains(block)) || (exclude && filter.contains(block))) continue;
                        matched++;
                        if (truncated) continue;
                        Integer blockNum = paletteIds.get(block);
                        String newName = null;
                        int id = blockNum != null ? blockNum : palette.size() + 1;
                        int paletteDelta = 0;
                        if (blockNum == null) {
                            newName = nameCache.computeIfAbsent(block, KikoBlockScanner::blockName);
                            paletteDelta = newName.length() + Integer.toString(id).length() + 4;
                        }
                        String key = x + "," + y + "," + z;
                        int entryChars = key.length() + Integer.toString(id).length() + 4;
                        if (blocks.size() >= MAX_MAP_ENTRIES || approxChars + paletteDelta + entryChars > MAX_MAP_CHARS) {
                            truncated = true;
                            continue;
                        }
                        if (newName != null) {
                            paletteIds.put(block, id);
                            palette.put(newName, id);
                        }
                        blocks.put(key, id);
                        approxChars += paletteDelta + entryChars;
                    }
                }
            }
            result.put("matched", matched);
            result.put("truncated", truncated);
            result.put("palette", palette);
            result.put("blocks", blocks);
            if (uncovered > 0) result.put("uncovered", uncovered);
            return result;
        }

        if (format.equals("grid")) {
            long estimatedGridChars = (long) sizeY * ((long) sizeZ * (sizeX + 3) + 24);
            if (estimatedGridChars > MAX_GRID_CHARS) {
                return Map.of("error", "三维字符图超出单次输出上限，请缩小查询范围或改用 map 格式配合过滤。");
            }
            var symbols = new IdentityHashMap<Block, Character>();
            var legend = new LinkedHashMap<String, String>();
            var layers = new ArrayList<Map<String, Object>>(sizeY);
            int nextSymbol = 0;
            int matched = 0;
            int legendChars = 0;
            boolean hasFiltered = false;
            for (int dy = 0; dy < sizeY; dy++) {
                var rows = new ArrayList<String>(sizeZ);
                for (int dz = 0; dz < sizeZ; dz++) {
                    var row = new StringBuilder(sizeX);
                    for (int dx = 0; dx < sizeX; dx++) {
                        var block = reader.get(minX + dx, minY + dy, minZ + dz);
                        if (block == null) { uncovered++; row.append('?'); continue; }
                        if ((include && !filter.contains(block)) || (exclude && filter.contains(block))) {
                            row.append(' ');
                            hasFiltered = true;
                            continue;
                        }
                        matched++;
                        Character symbol = symbols.get(block);
                        if (symbol == null) {
                            String blockName = nameCache.computeIfAbsent(block, KikoBlockScanner::blockName);
                            if (block == Blocks.AIR) symbol = '.';
                            else {
                                if (nextSymbol >= SYMBOLS.length()) {
                                    return Map.of("error", "范围内方块种类过多（超过 " + SYMBOLS.length()
                                        + " 种），无法用单字符图表示，请过滤方块或改用 map 格式。");
                                }
                                symbol = SYMBOLS.charAt(nextSymbol++);
                            }
                            symbols.put(block, symbol);
                            legend.put(symbol.toString(), blockName);
                            legendChars += blockName.length() + 8;
                        }
                        row.append(symbol.charValue());
                    }
                    rows.add(row.toString());
                }
                layers.add(Map.of("y", minY + dy, "rows", rows));
            }
            if (uncovered > 0) {
                result.put("uncovered", uncovered);
                legend.put("?", "(uncovered)");
                legendChars += 19;
            }
            if (hasFiltered) {
                legend.put(" ", "(filtered)");
                legendChars += 18;
            }
            if (estimatedGridChars + legendChars > MAX_MAP_CHARS) {
                return Map.of("error", "三维字符图超出单次输出上限，请缩小查询范围或改用 map 格式配合过滤。");
            }
            result.put("matched", matched);
            result.put("axes", "layers按Y从低到高；每层rows按Z从北到南(Z增大)；每行字符按X从西到东(X增大)");
            result.put("legend", legend);
            result.put("layers", layers);
            return result;
        }
        return Map.of("error", "不支持的返回格式。");
    }
}
