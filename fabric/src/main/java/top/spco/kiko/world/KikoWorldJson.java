package top.spco.kiko.world;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * 世界交互工具通用 JSON 参数解析辅助类：统一提供去首尾空白的字符串提取、
 * 拒绝小数与溢出的严格整数解析（基于 {@code BigDecimal.intValueExact()}）、有限浮点数与布尔值解析。
 */
final class KikoWorldJson {
    private KikoWorldJson() {}

    /**
     * 读取可选字符串字段：字段缺失或为 {@code null} 时返回空字符串 {@code ""}；
     * 若字段存在但不是字符串类型则返回 {@code null}，供调用方做严格类型校验。
     */
    static String stringArg(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return "";
        JsonElement elem = args.get(key);
        if (!(elem instanceof JsonPrimitive prim) || !prim.isString()) return null;
        return prim.getAsString().strip();
    }

    /**
     * 读取带默认值的字符串字段：字段缺失、为 {@code null}、非字符串或去除空白后为空时（若默认非空）按规则回退。
     * 注意：若字段为合法字符串（包括空串），返回去除首尾空白后的结果；缺失或类型不符时返回 {@code defaultValue}。
     */
    static String stringArg(JsonObject args, String key, String defaultValue) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return defaultValue;
        JsonElement elem = args.get(key);
        if (!(elem instanceof JsonPrimitive prim) || !prim.isString()) return defaultValue;
        return prim.getAsString().strip();
    }

    /**
     * 严格解析 JSON 元素为 32 位整数：拒绝非数值类型、带小数部分的浮点数及超出 {@code int} 范围的数值。
     */
    static Integer intArg(JsonElement elem) {
        if (!(elem instanceof JsonPrimitive prim) || !prim.isNumber()) return null;
        try {
            return prim.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 严格读取对象中的整数字段：缺失、为 {@code null}、含小数或越界时均返回 {@code null}。
     */
    static Integer intArg(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return null;
        return intArg(args.get(key));
    }

    /**
     * 读取带默认值的严格整数字段：缺失、非数值、含小数或越界时均回退为 {@code defaultValue}。
     */
    static int intArg(JsonObject args, String key, int defaultValue) {
        Integer parsed = intArg(args, key);
        return parsed != null ? parsed : defaultValue;
    }

    /**
     * 解析 JSON 元素为有限双精度浮点数（拒绝 NaN 与无穷大）。
     */
    static Double doubleArg(JsonElement elem) {
        if (!(elem instanceof JsonPrimitive prim) || !prim.isNumber()) return null;
        try {
            double val = prim.getAsDouble();
            return Double.isFinite(val) ? val : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 读取对象中的有限双精度浮点数字段：缺失、为 {@code null} 或非有限数值时返回 {@code null}。
     */
    static Double doubleArg(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return null;
        return doubleArg(args.get(key));
    }

    /**
     * 读取带默认值的有限双精度浮点数字段。
     */
    static double doubleArg(JsonObject args, String key, double defaultValue) {
        Double parsed = doubleArg(args, key);
        return parsed != null ? parsed : defaultValue;
    }

    /**
     * 读取带默认值的布尔字段：仅当字段为布尔原语时返回其布尔值，否则返回 {@code defaultValue}。
     */
    static boolean boolArg(JsonObject args, String key, boolean defaultValue) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return defaultValue;
        JsonElement elem = args.get(key);
        return elem instanceof JsonPrimitive prim && prim.isBoolean() ? prim.getAsBoolean() : defaultValue;
    }
}
