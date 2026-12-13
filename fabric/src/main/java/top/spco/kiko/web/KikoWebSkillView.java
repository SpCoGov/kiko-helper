package top.spco.kiko.web;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.web.KikoWebServer.Backend;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Web 管理后台的技能目录与使用量统计、CRUD/启停/用户范围管理及 {@code usercache.json} 解析器。
 */
final class KikoWebSkillView {
    private static final Logger LOG = LoggerFactory.getLogger(KikoWebSkillView.class);
    private static final Set<String> ALLOWED_ACTIONS = Set.of(
        "reload", "enable", "disable", "delete", "create", "update", "scope"
    );

    private static final class SkillAcc {
        long loadCalls;
        long okLoads;
        long errorLoads;
        long createCalls;
        long lastUsedAt;
        final Set<Long> chats = new HashSet<>();
    }

    private static final class SkillStats {
        final Map<String, SkillAcc> bySkill = new TreeMap<>();
        final Set<Long> allSkillChats = new HashSet<>();
        long totalLoadCalls;
        long okLoadCalls;
        long totalCreateCalls;
        long manageSkillCalls;
        long earliest = Long.MAX_VALUE;
        List<KikoHistory.ToolCallRecord> recent = List.of();
    }

    private record SkillWindow(Path file, String model, long from, long to, long lastId, SkillStats stats) {}

    /**
     * 基于文件最后修改时间增量缓存 Minecraft {@code usercache.json} 的 UUID -> 玩家名映射。
     */
    static final class UserCacheStore {
        private FileTime lastModified;
        private Map<String, String> cached = Map.of();

        synchronized Map<String, String> read(Path file) {
            if (file == null || !Files.isRegularFile(file)) return Map.of();
            try {
                FileTime current = Files.getLastModifiedTime(file);
                if (current.equals(lastModified)) return cached;
                JsonElement parsed = JsonParser.parseString(Files.readString(file));
                if (!(parsed instanceof JsonArray arr)) return cached;
                var map = new HashMap<String, String>();
                for (JsonElement el : arr) {
                    if (el instanceof JsonObject row && row.has("uuid") && row.has("name")) {
                        String uuid = KikoWebServer.textField(row, "uuid").toLowerCase(Locale.ROOT);
                        String name = KikoWebServer.textField(row, "name");
                        if (!uuid.isEmpty() && !name.isEmpty()) map.put(uuid, name);
                    }
                }
                lastModified = current;
                cached = Map.copyOf(map);
                return cached;
            } catch (IOException | JsonParseException ignored) {
                return cached;
            }
        }
    }

    private final Backend backend;
    private final KikoWebChatView chatView;
    private SkillWindow skillWindow;

    KikoWebSkillView(Backend backend, KikoWebChatView chatView) {
        this.backend = backend;
        this.chatView = chatView;
    }

    /**
     * 构建技能目录、使用量排行与最近技能管理流水视图（{@code /api/skills}）。
     */
    JsonObject buildSkills(Map<String, String> params) {
        long from = KikoWebServer.longParam(params, "from", 0L);
        long to = KikoWebServer.longParam(params, "to", 0L);
        String model = params.getOrDefault("model", "").strip();

        Path cfgDir = backend.storagePaths().configDir();
        Path skillsDir = cfgDir == null ? null : cfgDir.resolve("skills");
        List<SkillCatalog.SkillDetail> installed = SkillCatalog.inspectAll(skillsDir);

        var stats = new SkillStats();
        var recentEvents = new JsonArray();

        Map<String, String> names = backend.knownPlayerNames();
        Map<String, String> chatOwners = new LinkedHashMap<>();

        Path chatsDb = backend.storagePaths().chatsDb();
        if (chatsDb != null && Files.isRegularFile(chatsDb)) {
            try (var history = new KikoHistory(chatsDb)) {
                chatOwners.putAll(history.knownChatOwners());
                stats = skillStatistics(history, chatsDb, from, to, model);
                for (var tc : stats.recent) {
                    if ("manage_kiko".equals(tc.tool()) && !isManageSkillCall(tc.arguments())) continue;
                    JsonObject ev = KikoWebServer.toolCallToJson(tc, names);
                    ev.addProperty("skillName", extractSkillName(tc.tool(), tc.arguments()));
                    ev.addProperty("skillAction", extractSkillAction(tc.tool(), tc.arguments()));
                    recentEvents.add(ev);
                }
            } catch (SQLException failure) {
                LOG.warn("读取技能统计失败", failure);
            }
        }

        var bySkill = new TreeMap<>(stats.bySkill);
        Map<String, SkillCatalog.SkillDetail> installedMap = new LinkedHashMap<>();
        int enabledCount = 0;
        int disabledCount = 0;
        int customCount = 0;
        int scopedCount = 0;
        for (var sd : installed) {
            installedMap.put(sd.name(), sd);
            bySkill.putIfAbsent(sd.name(), new SkillAcc());
            if (sd.enabled() && sd.error().isEmpty()) enabledCount++;
            else disabledCount++;
            if (!sd.builtin() || sd.overridden()) customCount++;
            if (!sd.allowedUsers().isEmpty()) scopedCount++;
        }

        var catalogJson = new JsonArray();
        for (var entry : bySkill.entrySet()) {
            String name = entry.getKey();
            SkillAcc acc = entry.getValue();
            SkillCatalog.SkillDetail sd = installedMap.get(name);
            List<String> allowedUsers = sd != null ? sd.allowedUsers() : List.of();
            var labelsArr = new JsonArray();
            for (String u : allowedUsers) {
                labelsArr.add(resolveUserScopeLabel(u, names, chatOwners));
            }
            var item = new JsonObject();
            item.addProperty("name", name);
            item.addProperty("installed", sd != null);
            item.addProperty("builtin", sd != null && sd.builtin());
            item.addProperty("overridden", sd != null && sd.overridden());
            item.addProperty("enabled", sd != null && sd.enabled());
            item.addProperty("description", sd != null ? sd.description() : "历史记录中使用过的技能（当前目录已移除或属于旧版未带参调用）");
            item.addProperty("body", sd != null ? sd.body() : "");
            item.addProperty("bytes", sd != null ? sd.bytes() : 0L);
            item.addProperty("updatedAt", sd != null ? sd.updatedAt() : 0L);
            item.addProperty("error", sd != null ? sd.error() : "");
            item.add("allowedUsers", OpenAi.JSON.toJsonTree(allowedUsers));
            item.add("allowedUserLabels", labelsArr);
            item.addProperty("loadCalls", acc.loadCalls);
            item.addProperty("okLoads", acc.okLoads);
            item.addProperty("errorLoads", acc.errorLoads);
            item.addProperty("createCalls", acc.createCalls);
            item.addProperty("uniqueChats", acc.chats.size());
            item.addProperty("lastUsedAt", acc.lastUsedAt);
            catalogJson.add(item);
        }

        var summary = new JsonObject();
        summary.addProperty("totalSkills", installed.size());
        summary.addProperty("enabledSkills", enabledCount);
        summary.addProperty("disabledSkills", disabledCount);
        summary.addProperty("customSkills", customCount);
        summary.addProperty("scopedSkills", scopedCount);
        summary.addProperty("totalLoadCalls", stats.totalLoadCalls);
        summary.addProperty("okLoadCalls", stats.okLoadCalls);
        summary.addProperty("totalCreateCalls", stats.totalCreateCalls);
        summary.addProperty("manageSkillCalls", stats.manageSkillCalls);
        summary.addProperty("uniqueChats", stats.allSkillChats.size());

        var out = new JsonObject();
        out.add("summary", summary);
        out.add("catalog", catalogJson);
        out.add("recentEvents", recentEvents);
        out.add("knownUsers", buildKnownUsersJson(names, chatOwners));
        return out;
    }

    /**
     * 解析请求体中的 {@code allowedUsers} 数组或逗号分隔字符串。
     */
    static List<String> parseAllowedUsersField(JsonObject body) {
        if (body == null || !body.has("allowedUsers") || body.get("allowedUsers").isJsonNull()) {
            return null;
        }
        JsonElement el = body.get("allowedUsers");
        if (el.isJsonArray()) {
            var raw = new ArrayList<String>();
            for (JsonElement item : el.getAsJsonArray()) {
                if (item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
                    raw.add(item.getAsString());
                }
            }
            return SkillCatalog.normalizeUsers(raw);
        }
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            return SkillCatalog.parseUsersText(el.getAsString());
        }
        throw new IllegalArgumentException("allowedUsers 字段格式无效。");
    }

    /**
     * 执行技能目录创建、更新、限定用户、启停（复用 {@link SkillCatalog#setSkillEnabled}）或删除操作。
     */
    String applySkillManage(String action, String name, String description, String instructions,
                            List<String> allowedUsers) {
        if (!ALLOWED_ACTIONS.contains(action)) {
            return "不支持的技能管理操作。";
        }
        String delegated = backend.manageSkill(action, name, description, instructions, allowedUsers);
        if (delegated != null) {
            chatView.invalidateSkillsMetaCache();
            return delegated;
        }

        Path cfgDir = backend.storagePaths().configDir();
        if (cfgDir == null) return "未配置技能目录路径。";
        Path skillDir = cfgDir.resolve("skills");
        try {
            switch (action) {
                case "create" -> SkillCatalog.load(skillDir).create(skillDir, name, description, instructions,
                    allowedUsers == null ? List.of() : allowedUsers);
                case "update" -> SkillCatalog.updateCustomSkill(skillDir, name, description, instructions, allowedUsers);
                case "scope" -> SkillCatalog.setSkillUsers(skillDir, name, allowedUsers == null ? List.of() : allowedUsers);
                case "delete" -> SkillCatalog.deleteCustomSkill(skillDir, name);
                case "enable", "disable" -> SkillCatalog.setSkillEnabled(skillDir, name, "enable".equals(action));
                default -> {}
            }
            SkillCatalog.load(skillDir);
            chatView.invalidateSkillsMetaCache();
            return "";
        } catch (FileAlreadyExistsException duplicate) {
            return "同名技能已存在，请换一个名称或直接编辑现有技能。";
        } catch (NoSuchFileException missing) {
            return ("scope".equals(action) || "enable".equals(action) || "disable".equals(action))
                ? "找不到该 Skill。"
                : "找不到该自定义 Skill。";
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        } catch (IOException failure) {
            return "无法更新技能目录：" + failure.getMessage();
        }
    }

    private synchronized SkillStats skillStatistics(KikoHistory history, Path file, long from, long to, String model)
        throws SQLException {
        var old = skillWindow;
        if (old == null || !file.equals(old.file())) history.prepareSkillStatsIndex();
        long lastId = history.latestSkillCallId();
        if (old != null && file.equals(old.file()) && old.model().equals(model) && old.lastId() == lastId
            && old.to() == to && from >= old.from() && (from == old.from() || from <= old.stats().earliest)) {
            return old.stats();
        }
        var stats = new SkillStats();
        for (var row : history.listSkillStatRows(from, to, model)) {
            stats.earliest = Math.min(stats.earliest, row.createdAt());
            String skillName = extractSkillName(row.tool(), row.arguments());
            if ("load_skill".equals(row.tool())) {
                stats.totalLoadCalls++;
                if ("ok".equals(row.status())) stats.okLoadCalls++;
                if (row.chatId() > 0) stats.allSkillChats.add(row.chatId());
                String key = skillName.isEmpty() ? "(未记录名称)" : skillName;
                var acc = stats.bySkill.computeIfAbsent(key, ignored -> new SkillAcc());
                acc.loadCalls++;
                if ("ok".equals(row.status())) acc.okLoads++;
                else acc.errorLoads++;
                if (row.chatId() > 0) acc.chats.add(row.chatId());
                acc.lastUsedAt = Math.max(acc.lastUsedAt, row.createdAt());
            } else if ("create_skill".equals(row.tool())) {
                if ("ok".equals(row.status())) {
                    stats.totalCreateCalls++;
                    if (row.chatId() > 0) stats.allSkillChats.add(row.chatId());
                    if (!skillName.isEmpty()) {
                        var acc = stats.bySkill.computeIfAbsent(skillName, ignored -> new SkillAcc());
                        acc.createCalls++;
                        if (row.chatId() > 0) acc.chats.add(row.chatId());
                        acc.lastUsedAt = Math.max(acc.lastUsedAt, row.createdAt());
                    }
                }
            } else if ("update_skill".equals(row.tool()) || "set_skill_scope".equals(row.tool()) || "delete_skill".equals(row.tool())) {
                stats.manageSkillCalls++;
                if (row.chatId() > 0) stats.allSkillChats.add(row.chatId());
                if (!skillName.isEmpty()) {
                    var acc = stats.bySkill.computeIfAbsent(skillName, ignored -> new SkillAcc());
                    if (row.chatId() > 0) acc.chats.add(row.chatId());
                    acc.lastUsedAt = Math.max(acc.lastUsedAt, row.createdAt());
                }
            } else if ("manage_kiko".equals(row.tool()) && isManageSkillCall(row.arguments())) {
                stats.manageSkillCalls++;
            }
        }
        stats.recent = history.recentSkillToolCalls(from, to, model, 60);
        skillWindow = new SkillWindow(file, model, from, to, lastId, stats);
        return stats;
    }

    private static String resolveUserScopeLabel(String rawUser, Map<String, String> knownPlayerNames,
                                                Map<String, String> chatOwners) {
        if (rawUser == null || rawUser.isBlank()) return "";
        String lower = rawUser.strip().toLowerCase(Locale.ROOT);
        if ("console".equals(lower)) return "Console";
        if (knownPlayerNames != null) {
            String playerName = knownPlayerNames.get(lower);
            if (playerName != null && !playerName.isBlank() && !playerName.equalsIgnoreCase(rawUser)) {
                String shortId = rawUser.length() > 8 ? rawUser.substring(0, 8) + "…" : rawUser;
                return playerName + " (" + shortId + ")";
            }
        }
        if (chatOwners != null) {
            for (var entry : chatOwners.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(rawUser)) {
                    String cname = entry.getValue();
                    if (cname != null && !cname.isBlank() && !cname.equalsIgnoreCase(rawUser)) {
                        return cname + " (" + rawUser + ")";
                    }
                    break;
                }
            }
        }
        return rawUser;
    }

    private static JsonArray buildKnownUsersJson(Map<String, String> knownPlayerNames, Map<String, String> chatOwners) {
        var seenValues = new HashSet<String>();
        var arr = new JsonArray();
        if (chatOwners != null) {
            for (var entry : chatOwners.entrySet()) {
                String owner = entry.getKey();
                if (owner == null || owner.isBlank()) continue;
                String lowerOwner = owner.toLowerCase(Locale.ROOT);
                String storedName = entry.getValue() == null ? "" : entry.getValue().strip();
                if ("console".equals(lowerOwner)) {
                    if (seenValues.add("console")) {
                        var obj = new JsonObject();
                        obj.addProperty("value", "console");
                        obj.addProperty("label", "Console");
                        arr.add(obj);
                    }
                    continue;
                }
                if (lowerOwner.startsWith("qq:") || lowerOwner.startsWith("discord:")) {
                    if (seenValues.add(lowerOwner)) {
                        var obj = new JsonObject();
                        obj.addProperty("value", owner);
                        obj.addProperty("label", storedName.isEmpty() ? owner : storedName + " (" + owner + ")");
                        arr.add(obj);
                    }
                    continue;
                }
                String pName = !storedName.isEmpty() ? storedName
                    : (knownPlayerNames != null ? knownPlayerNames.getOrDefault(lowerOwner, "") : "");
                String val = !pName.isEmpty() ? pName : owner;
                if (seenValues.add(val.toLowerCase(Locale.ROOT))) {
                    var obj = new JsonObject();
                    obj.addProperty("value", val);
                    obj.addProperty("label", val);
                    arr.add(obj);
                }
            }
        }
        if (knownPlayerNames != null) {
            for (var entry : knownPlayerNames.entrySet()) {
                String pName = entry.getValue();
                if (pName == null || pName.isBlank() || "Kiko".equalsIgnoreCase(pName)
                    || pName.toLowerCase(Locale.ROOT).startsWith("kiko_")) continue;
                if (seenValues.add(pName.toLowerCase(Locale.ROOT))) {
                    var obj = new JsonObject();
                    obj.addProperty("value", pName);
                    obj.addProperty("label", pName);
                    arr.add(obj);
                }
            }
        }
        if (arr.size() > 80) {
            var trimmed = new JsonArray();
            for (int i = 0; i < 80; i++) trimmed.add(arr.get(i));
            return trimmed;
        }
        return arr;
    }

    private static String extractSkillName(String tool, String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) return "";
        try {
            JsonElement parsed = JsonParser.parseString(rawArgs);
            if (!(parsed instanceof JsonObject obj)) return "";
            if ("load_skill".equals(tool) || "create_skill".equals(tool) || "set_skill_scope".equals(tool)
                || "inspect_skill".equals(tool) || "update_skill".equals(tool) || "delete_skill".equals(tool)) {
                return KikoWebServer.textField(obj, "name");
            }
            if ("manage_kiko".equals(tool)) {
                return KikoWebServer.textField(obj, "argument");
            }
        } catch (JsonParseException ignored) {
        }
        return "";
    }

    private static String extractSkillAction(String tool, String rawArgs) {
        if ("load_skill".equals(tool)) return "读取技能步骤";
        if ("create_skill".equals(tool)) return "创建新技能";
        if ("update_skill".equals(tool)) return "修改技能";
        if ("set_skill_scope".equals(tool)) return "设置作用用户";
        if ("delete_skill".equals(tool)) return "删除技能";
        if ("inspect_skill".equals(tool)) {
            return extractSkillName(tool, rawArgs).isEmpty() ? "列出全部技能" : "查看技能详情";
        }
        if ("manage_kiko".equals(tool) && rawArgs != null && !rawArgs.isBlank()) {
            try {
                JsonElement parsed = JsonParser.parseString(rawArgs);
                if (parsed instanceof JsonObject obj) {
                    return switch (KikoWebServer.textField(obj, "action")) {
                        case "SKILL_LIST" -> "列出启用技能";
                        case "SKILL_RELOAD" -> "重载技能目录";
                        case "SKILL_ENABLE" -> "启用技能";
                        case "SKILL_DISABLE" -> "停用技能";
                        case "SKILL_DELETE" -> "删除技能";
                        default -> "管理技能";
                    };
                }
            } catch (JsonParseException ignored) {
            }
        }
        return tool;
    }

    private static boolean isManageSkillCall(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) return false;
        try {
            JsonElement parsed = JsonParser.parseString(rawArgs);
            return parsed instanceof JsonObject obj && KikoWebServer.textField(obj, "action").startsWith("SKILL_");
        } catch (JsonParseException ignored) {
            return false;
        }
    }
}
