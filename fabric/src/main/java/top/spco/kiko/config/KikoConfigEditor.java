package top.spco.kiko.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import top.spco.kiko.ai.OpenAi;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 网页只收发已知字段的增量。凭据只读出是否已配置，未提交的字段、注释和扩展表保留在原文件。 */
public final class KikoConfigEditor {
    private static final Set<String> AI = Set.of("provider", "base_url", "api_key", "default_model", "models",
        "subagent_models", "reasoning_effort", "max_output_tokens", "max_tool_calls", "max_workers",
        "compact_threshold_tokens", "history_turns", "conversation_idle_minutes", "context_window_tokens",
        "proxy", "web_search", "mcw_wiki", "openai_project_id", "openai_admin_key", "quota_snapshot");
    private static final Set<String> SERVICE = Set.of("enabled", "dimension", "x", "y", "z", "yaw", "pitch",
        "task_only_online",
        "event_attack", "event_hunger", "event_hunger_threshold", "event_attack_disabled_tools",
        "event_hunger_disabled_tools", "web_enabled", "web_host", "web_port", "web_admin_token");
    private static final Set<String> SECRETS = Set.of("api_key", "openai_admin_key", "web_admin_token");
    private static final Set<String> FLAGS = Set.of("web_search", "mcw_wiki", "enabled", "task_only_online",
        "event_attack", "web_enabled");
    private static final Set<String> LISTS = Set.of("models", "subagent_models", "event_attack_disabled_tools", "event_hunger_disabled_tools");
    private static final Set<String> COUNTS = Set.of("max_output_tokens", "max_tool_calls", "max_workers",
        "compact_threshold_tokens", "history_turns", "conversation_idle_minutes", "web_port", "event_hunger_threshold");
    private static final Set<String> COORDINATES = Set.of("x", "y", "z", "yaw", "pitch");
    private static final Map<String, String> ALIASES = Map.of("active_profile", "profile", "subagent_models", "subagentModels",
        "history_turns", "historyTurns", "conversation_idle_minutes", "conversationIdleMinutes",
        "compact_threshold_tokens", "compactThresholdTokens");
    private static final byte[] SALT = new SecureRandom().generateSeed(32);

    private KikoConfigEditor() {}

    public static final class Conflict extends IOException {
        public Conflict() { super("配置已被其他操作修改。请重新读取配置，再合并你的改动。"); }
    }

    private static String revision(String content) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update(SALT);
            return HexFormat.of().formatHex(hash.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void checkRevision(JsonObject request, String current) throws IOException {
        if (!current.equals(string(request.get("revision"), "revision"))) throw new Conflict();
    }

    private static String string(JsonElement value, String key) throws IOException {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IOException(key + " 应为文本。");
        return value.getAsString();
    }

    private static int integer(JsonElement value, String key) throws IOException {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try { return value.getAsBigDecimal().intValueExact(); }
            catch (ArithmeticException | NumberFormatException ignored) {}
        }
        throw new IOException(key + " 应为整数。");
    }

    private static Object convert(String key, JsonElement value) throws IOException {
        if (FLAGS.contains(key)) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IOException(key + " 应为开关。");
            return value.getAsBoolean();
        }
        if (COUNTS.contains(key)) return integer(value, key);
        if (COORDINATES.contains(key)) {
            if (value.isJsonNull()) return Double.NaN;
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber() || !Double.isFinite(value.getAsDouble()))
                throw new IOException(key + " 应为有限数值。");
            return value.getAsDouble();
        }
        if (LISTS.contains(key)) {
            if (!value.isJsonArray()) throw new IOException(key + " 应为文本列表。");
            var items = new ArrayList<String>();
            for (var item : value.getAsJsonArray()) items.add(string(item, key).strip());
            return items;
        }
        if (key.equals("context_window_tokens")) {
            if (!value.isJsonObject()) throw new IOException("请按模型填写上下文窗口。");
            var table = TomlFormat.instance().createConfig(LinkedHashMap::new);
            for (var entry : value.getAsJsonObject().entrySet()) {
                int size = integer(entry.getValue(), key);
                if (entry.getKey().isBlank() || size < 1) throw new IOException("请填写模型名称和正整数窗口大小。");
                table.set(List.of(entry.getKey()), size);
            }
            return table;
        }
        return string(value, key).strip();
    }

    private static JsonObject fields(UnmodifiableConfig scope, Set<String> keys) {
        var values = new JsonObject();
        for (String key : keys) {
            Object value = scope.get(key);
            if (value == null && ALIASES.containsKey(key)) value = scope.get(ALIASES.get(key));
            if (SECRETS.contains(key)) {
                values.addProperty(key, value instanceof String s && !s.isBlank());
            } else if (value instanceof UnmodifiableConfig table && key.equals("context_window_tokens")) {
                var windows = new JsonObject();
                for (var entry : table.entrySet()) {
                    if (entry.getValue() instanceof Number n) windows.addProperty(entry.getKey(), n);
                }
                values.add(key, windows);
            } else if (value instanceof Double n && !Double.isFinite(n)) {
                values.add(key, null);
            } else if (value instanceof String || value instanceof Number || value instanceof Boolean || value instanceof List<?>) {
                values.add(key, OpenAi.JSON.toJsonTree(value));
            }
        }
        return values;
    }

    private static void patch(CommentedConfig target, Set<String> keys, JsonObject request) throws IOException {
        if (!(request.get("values") instanceof JsonObject updates)) throw new IOException("缺少配置字段。");
        for (var entry : updates.entrySet()) {
            String key = entry.getKey();
            if (!keys.contains(key)) throw new IOException("不支持的配置字段。");
            var value = entry.getValue();
            if (value.isJsonNull() && keys == AI) target.remove(key);
            else target.set(key, convert(key, value));
            if (ALIASES.containsKey(key)) {
                String alias = ALIASES.get(key);
                if (target.contains(key) && target.getComment(key) == null && target.getComment(alias) != null)
                    target.setComment(key, target.getComment(alias));
                target.remove(alias);
            }
        }
    }

    public static JsonObject service(KikoSettings current) {
        var table = TomlFormat.instance().createConfig();
        current.writeValues(table);
        var response = new JsonObject();
        response.addProperty("revision", revision(OpenAi.JSON.toJson(current)));
        response.add("values", fields(table, SERVICE));
        return response;
    }

    public static KikoSettings editService(KikoSettings before, JsonObject request) throws IOException {
        checkRevision(request, revision(OpenAi.JSON.toJson(before)));
        var table = TomlFormat.instance().createConfig();
        before.writeValues(table);
        patch(table, SERVICE, request);
        try {
            return KikoSettings.readValues(table);
        } catch (IllegalArgumentException invalid) {
            throw new IOException(invalid.getMessage());
        }
    }

    private static JsonObject aiDocument(CommentedConfig root, String contents) {
        var response = new JsonObject();
        response.addProperty("revision", revision(contents));
        response.add("values", fields(root, AI));
        String active = root.getOrElse("active_profile", "");
        if (active.isBlank()) active = root.getOrElse("profile", "");
        response.addProperty("activeProfile", active.strip());
        var profiles = new JsonArray();
        for (var name : KikoAiConfig.discoverProfileNames(root)) {
            var group = new JsonObject();
            group.addProperty("name", name);
            group.add("values", fields(KikoAiConfig.findProfileTable(root, name), AI));
            profiles.add(group);
        }
        response.add("profiles", profiles);
        return response;
    }

    public static JsonObject readAi(Path file) throws IOException {
        String contents = Files.readString(file);
        return aiDocument(KikoToml.parse(file, contents), contents);
    }

    public static synchronized JsonObject saveAi(Path file, JsonObject request) throws IOException {
        Path target = file.toRealPath();
        String original = Files.readString(target);
        checkRevision(request, revision(original));
        var root = KikoToml.parse(file, original);
        patch(root, AI, request);
        if (request.has("activeProfile")) {
            root.set("active_profile", string(request.get("activeProfile"), "active_profile").strip());
            if (root.getComment("active_profile") == null && root.getComment("profile") != null)
                root.setComment("active_profile", root.getComment("profile"));
            root.remove("profile");
        }
        if (request.has("profiles")) {
            if (!(request.get("profiles") instanceof JsonArray profiles)) throw new IOException("配置组应为列表。");
            for (var item : profiles) {
                if (!(item instanceof JsonObject group)) throw new IOException("配置组格式无效。");
                String name = string(group.get("name"), "配置组名").strip();
                if (name.isEmpty() || name.equals("profiles") || name.equals("context_window_tokens")
                    || name.chars().anyMatch(Character::isISOControl)) throw new IOException("请使用有效的配置组名。");
                var path = root.get(List.of(name)) instanceof UnmodifiableConfig ? List.of(name) : List.of("profiles", name);
                if (group.has("remove") && group.get("remove").isJsonPrimitive()
                    && group.getAsJsonPrimitive("remove").isBoolean() && group.get("remove").getAsBoolean()) {
                    if (!(root.get(path) instanceof UnmodifiableConfig)) throw new IOException("要删除的配置组不存在。");
                    root.remove(path);
                } else {
                    if (!root.contains(path)) root.set(path, TomlFormat.instance().createConfig(LinkedHashMap::new));
                    if (!(root.get(path) instanceof CommentedConfig scope)) throw new IOException("配置组名称冲突。");
                    patch(scope, AI, group);
                }
            }
        }
        String updated = KikoToml.format(root);
        var parsed = KikoToml.parse(file, updated);
        KikoAiConfig.readValues(parsed);
        KikoAiConfig.readValues(parsed, "");
        for (String name : KikoAiConfig.discoverProfileNames(parsed)) KikoAiConfig.readValues(parsed, name);
        KikoAiConfig.replaceFile(target, original, updated);
        return aiDocument(parsed, updated);
    }
}
