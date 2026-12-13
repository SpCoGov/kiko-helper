package top.spco.kiko.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

/**
 * 内置主流模型费率快照查询与 Token 成本（纳美元精度）估算工具。
 *
 * <p>从类路径 {@code /pricing/model-prices.json} 读取费率目录，支持剥离日期后缀与 {@code -thinking} 后缀匹配模型费率，
 * 并计算输入、输出及提示词缓存节省金额。
 */
public final class KikoModelPrices {
    private static final JsonObject SNAPSHOT = readSnapshot();

    private KikoModelPrices() {}

    public static String snapshotDate() {
        return SNAPSHOT.get("as_of").getAsString();
    }

    public static JsonObject rate(String model) {
        if (model == null || model.isBlank()) return null;
        String key = model.strip().toLowerCase(Locale.ROOT);
        if (key.startsWith("models/")) key = key.substring("models/".length());
        String baseKey = stripDateSuffix(key);
        String noThinkingKey = stripDateSuffix(baseKey.endsWith("-thinking")
            ? baseKey.substring(0, baseKey.length() - "-thinking".length()) : baseKey);
        JsonObject qualifiedMatch = null;
        JsonObject baseModelMatch = null;
        JsonObject baseQualifiedMatch = null;
        JsonObject noThinkingMatch = null;
        for (var element : SNAPSHOT.getAsJsonArray("models")) {
            var row = element.getAsJsonObject();
            String provider = row.get("provider").getAsString().toLowerCase(Locale.ROOT);
            String id = row.get("model").getAsString().toLowerCase(Locale.ROOT);
            if (id.equals(key)) return row.deepCopy();
            String qualified = provider + "/" + id;
            if (qualifiedMatch == null && qualified.equals(key)) qualifiedMatch = row;
            if (baseModelMatch == null && id.equals(baseKey)) baseModelMatch = row;
            if (baseQualifiedMatch == null && qualified.equals(baseKey)) baseQualifiedMatch = row;
            if (noThinkingMatch == null && !noThinkingKey.equals(baseKey) && id.equals(noThinkingKey)) noThinkingMatch = row;
        }
        if (qualifiedMatch != null) return qualifiedMatch.deepCopy();
        if (baseModelMatch != null) return baseModelMatch.deepCopy();
        if (baseQualifiedMatch != null) return baseQualifiedMatch.deepCopy();
        if (noThinkingMatch != null) return noThinkingMatch.deepCopy();
        return null;
    }

    private static String stripDateSuffix(String id) {
        String withoutIsoDate = id.replaceFirst("-[0-9]{4}-[0-9]{2}-[0-9]{2}$", "");
        if (!withoutIsoDate.equals(id)) return withoutIsoDate;
        return id.replaceFirst("-[0-9]{8}$", "");
    }

    public static Long estimateNanos(String model, String responseModel, long inputTokens, long cachedInputTokens, long outputTokens) {
        if (inputTokens < 0 || cachedInputTokens < 0 || outputTokens < 0 || cachedInputTokens > inputTokens) return null;
        JsonObject price = rate(model);
        if (price == null && responseModel != null && !responseModel.isBlank()) price = rate(responseModel);
        if (price == null) return null;
        try {
            long uncached = inputTokens - cachedInputTokens;
            BigDecimal inputRate = price.get("input").getAsBigDecimal();
            BigDecimal cachedRate = price.has("cached_input") ? price.get("cached_input").getAsBigDecimal() : inputRate;
            BigDecimal outputRate = price.get("output").getAsBigDecimal();
            BigDecimal microUsd = inputRate.multiply(BigDecimal.valueOf(uncached))
                .add(cachedRate.multiply(BigDecimal.valueOf(cachedInputTokens)))
                .add(outputRate.multiply(BigDecimal.valueOf(outputTokens)));
            return microUsd.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException | NumberFormatException | IllegalStateException invalid) {
            return null;
        }
    }

    public static long estimateCacheSavedNanos(String model, long cachedInputTokens) {
        if (cachedInputTokens <= 0) return 0L;
        JsonObject price = rate(model);
        if (price == null || !price.has("cached_input")) return 0L;
        try {
            BigDecimal diff = price.get("input").getAsBigDecimal().subtract(price.get("cached_input").getAsBigDecimal());
            if (diff.signum() <= 0) return 0L;
            return diff.multiply(BigDecimal.valueOf(cachedInputTokens))
                .movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException | NumberFormatException | IllegalStateException invalid) {
            return 0L;
        }
    }

    public static String formatUsd(long nanos) {
        return BigDecimal.valueOf(nanos, 9).setScale(6, RoundingMode.HALF_UP).toPlainString();
    }

    public static JsonObject lookup(String query, int offset) {
        String key = query.strip().toLowerCase(Locale.ROOT);
        var exact = new ArrayList<JsonObject>();
        var partial = new ArrayList<JsonObject>();
        for (var element : SNAPSHOT.getAsJsonArray("models")) {
            var row = element.getAsJsonObject();
            String provider = row.get("provider").getAsString().toLowerCase(Locale.ROOT);
            String id = row.get("model").getAsString().toLowerCase(Locale.ROOT);
            String name = row.get("name").getAsString().toLowerCase(Locale.ROOT);
            String qualified = provider + "/" + id;
            if (key.equals(qualified)) {
                exact.clear();
                exact.add(row);
                break;
            }
            if (key.equals(provider) || key.equals(id) || key.equals(name)) exact.add(row);
            else if (qualified.contains(key) || name.contains(key)) partial.add(row);
        }
        var matches = exact.isEmpty() ? partial : exact;
        int safeOffset = Math.max(0, offset);
        int start = Math.min(safeOffset, matches.size());
        int end = start + Math.min(15, matches.size() - start);
        var rows = new JsonArray();
        for (var row : matches.subList(start, end)) rows.add(row.deepCopy());
        var result = new JsonObject();
        result.add("source", SNAPSHOT.get("source"));
        result.add("as_of", SNAPSHOT.get("as_of"));
        result.add("unit", SNAPSHOT.get("unit"));
        if (key.isEmpty()) result.add("providers", SNAPSHOT.getAsJsonArray("providers").deepCopy());
        result.add("models", rows);
        result.addProperty("total", matches.size());
        if (end < matches.size()) result.addProperty("nextOffset", end);
        else result.add("nextOffset", JsonNull.INSTANCE);
        return result;
    }

    private static JsonObject readSnapshot() {
        try (var stream = KikoModelPrices.class.getResourceAsStream("/pricing/model-prices.json")) {
            if (stream == null) throw new IOException("缺少内置模型价格快照 /pricing/model-prices.json");
            return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
