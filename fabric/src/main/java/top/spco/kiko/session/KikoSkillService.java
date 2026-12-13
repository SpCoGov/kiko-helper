package top.spco.kiko.session;

import top.spco.kiko.KikoMessages;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.KikoIntent.Action;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoWorld;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 技能目录缓存、热重载、启停与用户作用范围管理服务。
 *
 * <p>统一承载游戏内 {@code /kiko skill} 子命令、Brigadier 自动补全、模型侧技能读写工具及 Web 后台管理操作，
 * 消除 {@code .disabled} 停用标记文件的重复读写逻辑。
 */
final class KikoSkillService {
    private static final Logger LOG = LogUtils.getLogger();

    private final Path skillDir;
    private SkillCatalog skills;

    KikoSkillService(Path skillDir) {
        this.skillDir = skillDir;
    }

    Path skillDir() {
        return skillDir;
    }

    void clear() {
        skills = null;
    }

    SkillCatalog ensureSkills() {
        if (skills != null) return skills;
        try {
            skills = SkillCatalog.load(skillDir);
        } catch (IOException ignored) {
            try {
                skills = SkillCatalog.load(null);
            } catch (IOException ignoredFallback) {
            }
        }
        return skills;
    }

    SkillCatalog reload() throws IOException {
        skills = SkillCatalog.load(skillDir);
        return skills;
    }

    int handleSkillList(CommandSourceStack source, String owner, String ownerName) throws IOException {
        if (skills == null) reload();
        KikoMessages.send(source, KikoMessages.skillListPanel(SkillCatalog.inspectAll(skillDir), owner, ownerName));
        return 1;
    }

    int handleSkillToggleOrReload(CommandSourceStack source, Action action, String arg) throws IOException {
        if (action != Action.SKILL_RELOAD) {
            try {
                SkillCatalog.setSkillEnabled(skillDir, arg, action == Action.SKILL_ENABLE);
            } catch (NoSuchFileException missing) {
                KikoMessages.send(source, KikoMessages.error("找不到名为「" + arg + "」的 Skill。"));
                return 0;
            } catch (IllegalArgumentException invalid) {
                KikoMessages.send(source, KikoMessages.error(invalid.getMessage()));
                return 0;
            }
        }
        reload();
        String tip = action == Action.SKILL_RELOAD
            ? "技能目录已重新加载，下一个任务生效。"
            : action == Action.SKILL_ENABLE
                ? "已启用技能「" + arg + "」，下一个任务生效。"
                : "已停用技能「" + arg + "」，下一个任务生效。";
        KikoMessages.send(source, KikoMessages.success(tip));
        return 1;
    }

    int handleSkillDelete(CommandSourceStack source, String arg) throws IOException {
        try {
            boolean restoredBuiltin = SkillCatalog.deleteCustomSkill(skillDir, arg);
            reload();
            String tip = restoredBuiltin
                ? "已移除「" + arg + "」的服内覆盖，已恢复为内置版本，下一个任务生效。"
                : "已删除自定义技能「" + arg + "」，下一个任务生效。";
            KikoMessages.send(source, KikoMessages.success(tip));
            return 1;
        } catch (NoSuchFileException missing) {
            KikoMessages.send(source, KikoMessages.error("找不到名为「" + arg + "」的自定义 Skill。"));
            return 0;
        } catch (IllegalArgumentException invalid) {
            KikoMessages.send(source, KikoMessages.error(invalid.getMessage()));
            return 0;
        }
    }

    int handleSkillScope(CommandSourceStack source, String owner, String ownerName, String arg) throws IOException {
        String[] parts = arg.split("\\s+", 2);
        String skillName = parts.length > 0 ? parts[0].strip() : "";
        String rawTargets = parts.length > 1 ? parts[1].strip() : null;
        if (!skillName.matches("[a-z0-9_-]{1,64}")) {
            KikoMessages.send(source, KikoMessages.error("请输入有效的 Skill 名称（小写字母、数字、下划线或连字符）。"));
            return 0;
        }
        if (rawTargets == null) {
            SkillCatalog.SkillDetail matched = null;
            for (var sd : SkillCatalog.inspectAll(skillDir)) {
                if (sd.name().equals(skillName)) {
                    matched = sd;
                    break;
                }
            }
            if (matched == null) {
                KikoMessages.send(source, KikoMessages.error("找不到名为「" + skillName + "」的 Skill。"));
                return 0;
            }
            KikoMessages.send(source, KikoMessages.skillScopePanel(matched, owner, ownerName));
            return 1;
        }
        try {
            List<String> parsedUsers = SkillCatalog.parseUsersText(rawTargets, owner, ownerName);
            List<String> savedUsers = SkillCatalog.setSkillUsers(skillDir, skillName, parsedUsers);
            reload();
            String tip = savedUsers.isEmpty()
                ? "已将技能「" + skillName + "」设为对全部用户的对话生效，下一个任务生效。"
                : "已将技能「" + skillName + "」限定仅对以下用户的对话生效：" + String.join("、", savedUsers) + "（下一个任务生效）。";
            KikoMessages.send(source, KikoMessages.success(tip));
            return 1;
        } catch (NoSuchFileException missing) {
            KikoMessages.send(source, KikoMessages.error("找不到名为「" + skillName + "」的 Skill。"));
            return 0;
        } catch (IllegalArgumentException invalid) {
            KikoMessages.send(source, KikoMessages.error(invalid.getMessage()));
            return 0;
        }
    }

    /**
     * 在主线程执行模型请求的技能查看、创建、编辑、限定范围与删除工具，并即时同步当前任务工具目录。
     */
    Object runSkillTool(boolean jobActive, String owner, String callerName, KikoTools tools, String toolName,
                        JsonObject args, AtomicReference<SkillCatalog> jobCatalogRef) {
        if (!jobActive) return Map.of("error", "任务已取消。");
        String name = args.has("name") ? args.get("name").getAsString().strip() : "";
        try {
            return switch (toolName) {
                case "inspect_skill" -> inspectSkillForTool(owner, callerName, name);
                case "create_skill" -> {
                    List<String> scopeUsers = SkillCatalog.resolveAndNormalizeUsers(
                        jsonStringList(args.getAsJsonArray("scope_users")), owner, callerName);
                    skills = ensureSkills().create(skillDir, name,
                        args.get("description").getAsString(), args.get("instructions").getAsString(), scopeUsers);
                    SkillCatalog scoped = skills.forOwner(owner, callerName);
                    jobCatalogRef.set(scoped);
                    tools.updateSkills(scoped);
                    boolean activeHere = scoped.entries.containsKey(name);
                    yield Map.of(
                        "created", name,
                        "scope_users", scopeUsers,
                        "applies_to_current_user", activeHere,
                        "available", activeHere ? "已保存并在当前对话立即生效" : "已保存（仅在指定用户的对话中生效）"
                    );
                }
                case "update_skill" -> {
                    List<String> scopeUsers = SkillCatalog.resolveAndNormalizeUsers(
                        jsonStringList(args.getAsJsonArray("scope_users")), owner, callerName);
                    SkillCatalog.updateCustomSkill(skillDir, name,
                        args.get("description").getAsString(), args.get("instructions").getAsString(), scopeUsers);
                    SkillCatalog loaded = reload();
                    SkillCatalog scoped = loaded.forOwner(owner, callerName);
                    jobCatalogRef.set(scoped);
                    tools.updateSkills(scoped);
                    yield Map.of(
                        "updated", name,
                        "enabled", loaded.entries.containsKey(name),
                        "scope_users", scopeUsers,
                        "applies_to_current_user", scoped.entries.containsKey(name),
                        "available", "已更新并立即生效"
                    );
                }
                case "set_skill_scope" -> {
                    List<String> scopeUsers = SkillCatalog.resolveAndNormalizeUsers(
                        jsonStringList(args.getAsJsonArray("scope_users")), owner, callerName);
                    List<String> savedUsers = SkillCatalog.setSkillUsers(skillDir, name, scopeUsers);
                    SkillCatalog loaded = reload();
                    SkillCatalog scoped = loaded.forOwner(owner, callerName);
                    jobCatalogRef.set(scoped);
                    tools.updateSkills(scoped);
                    yield Map.of(
                        "skill", name,
                        "scope_users", savedUsers,
                        "global", savedUsers.isEmpty(),
                        "applies_to_current_user", scoped.entries.containsKey(name),
                        "status", savedUsers.isEmpty() ? "已恢复为对所有用户的对话生效" : "已限定仅在指定用户的对话中生效"
                    );
                }
                case "delete_skill" -> {
                    boolean restoredBuiltin = SkillCatalog.deleteCustomSkill(skillDir, name);
                    SkillCatalog loaded = reload();
                    SkillCatalog scoped = loaded.forOwner(owner, callerName);
                    jobCatalogRef.set(scoped);
                    tools.updateSkills(scoped);
                    yield restoredBuiltin
                        ? Map.of("deleted_override", name, "status", "已移除服内覆盖并恢复内置版本")
                        : Map.of("deleted", name, "status", "已删除自定义技能");
                }
                default -> Map.of("error", "未知技能操作。");
            };
        } catch (FileAlreadyExistsException duplicate) {
            return Map.of("error", "同名技能或目录已存在；如需修改现有技能请使用 update_skill 或 set_skill_scope，如需新建请另取名。");
        } catch (NoSuchFileException missing) {
            return "update_skill".equals(toolName)
                ? Map.of("error", "找不到名为「" + name + "」的技能；如需新建请使用 create_skill。")
                : Map.of("error", "找不到名为「" + name + "」的技能。");
        } catch (IllegalArgumentException invalid) {
            return Map.of("error", invalid.getMessage());
        } catch (IOException failure) {
            LOG.warn("执行麦泽技能工具 {} 失败", toolName, failure);
            return Map.of("error", "无法读写技能文件，请检查服务端日志。");
        }
    }

    private Object inspectSkillForTool(String owner, String callerName, String name) throws IOException {
        var all = SkillCatalog.inspectAll(skillDir);
        if (name.isEmpty()) {
            var items = new ArrayList<Map<String, Object>>(all.size());
            for (var sd : all) {
                var item = new LinkedHashMap<String, Object>();
                item.put("name", sd.name());
                item.put("description", sd.description());
                item.put("enabled", sd.enabled());
                item.put("builtin", sd.builtin());
                item.put("overridden", sd.overridden());
                item.put("scope_users", sd.allowedUsers());
                item.put("applies_to_current_user", SkillCatalog.matchesUser(sd.allowedUsers(), owner, callerName));
                if (!sd.error().isEmpty()) item.put("error", sd.error());
                items.add(item);
            }
            return Map.of("skills", items);
        }
        SkillCatalog.SkillDetail matched = null;
        for (var sd : all) {
            if (sd.name().equals(name)) {
                matched = sd;
                break;
            }
        }
        if (matched == null) {
            return Map.of("error", "找不到名为「" + name + "」的技能。");
        }
        String body = matched.body();
        if (body.isEmpty() && (!matched.builtin() || matched.overridden())) {
            Path rawFile = skillDir.resolve(name).resolve("SKILL.md");
            if (Files.isRegularFile(rawFile) && Files.size(rawFile) <= SkillCatalog.MAX_FILE_BYTES) {
                body = Files.readString(rawFile);
            }
        }
        var detail = new LinkedHashMap<String, Object>();
        detail.put("name", matched.name());
        detail.put("description", matched.description());
        detail.put("instructions", body);
        detail.put("enabled", matched.enabled());
        detail.put("builtin", matched.builtin());
        detail.put("overridden", matched.overridden());
        detail.put("scope_users", matched.allowedUsers());
        detail.put("applies_to_current_user", SkillCatalog.matchesUser(matched.allowedUsers(), owner, callerName));
        if (!matched.error().isEmpty()) detail.put("error", matched.error());
        return detail;
    }

    private static List<String> jsonStringList(JsonArray array) {
        if (array == null || array.isEmpty()) return List.of();
        var out = new ArrayList<String>(array.size());
        for (var el : array) {
            if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                out.add(el.getAsString());
            }
        }
        return out;
    }

    CompletableFuture<Suggestions> suggestSkills(SuggestionsBuilder builder, boolean onlyDeletable) {
        String rem = builder.getRemainingLowerCase();
        for (var sd : SkillCatalog.inspectAll(skillDir)) {
            if (onlyDeletable && sd.builtin() && !sd.overridden()) continue;
            if (sd.name().toLowerCase(Locale.ROOT).startsWith(rem)) {
                builder.suggest(sd.name());
            }
        }
        return builder.buildFuture();
    }

    CompletableFuture<Suggestions> suggestSkillScopeTargets(CommandSourceStack source, SuggestionsBuilder builder) {
        String rem = builder.getRemainingLowerCase();
        var candidates = new LinkedHashSet<String>();
        candidates.add("all");
        candidates.add("@s");
        candidates.add("console");
        if (source != null && source.getServer() != null) {
            for (var player : source.getServer().getPlayerList().getPlayers()) {
                if (player instanceof KikoPlayer || KikoWorld.isCarpetFakePlayer(player)) continue;
                candidates.add(player.getGameProfile().name());
            }
        }
        for (String c : candidates) {
            if (c.toLowerCase(Locale.ROOT).startsWith(rem)) {
                builder.suggest(c);
            }
        }
        return builder.buildFuture();
    }

    /**
     * 供 Web 管理后台调用的技能增删改、范围变更与启停重载入口；成功返回空字符串，失败返回中文错误说明。
     */
    String manageSkillByAdmin(String action, String name, String description, String instructions, List<String> allowedUsers) {
        try {
            if ("create".equals(action)) {
                skills = ensureSkills().create(skillDir, name == null ? "" : name,
                    description == null ? "" : description, instructions == null ? "" : instructions,
                    allowedUsers == null ? List.of() : allowedUsers);
                return "";
            }
            if ("update".equals(action)) {
                SkillCatalog.updateCustomSkill(skillDir, name, description, instructions, allowedUsers);
                reload();
                return "";
            }
            if ("scope".equals(action)) {
                SkillCatalog.setSkillUsers(skillDir, name, allowedUsers == null ? List.of() : allowedUsers);
                reload();
                return "";
            }
            if ("delete".equals(action)) {
                SkillCatalog.deleteCustomSkill(skillDir, name);
                reload();
                return "";
            }
            if (!"reload".equals(action)) {
                if (!"enable".equals(action) && !"disable".equals(action)) {
                    return "不支持的技能管理操作。";
                }
                if (name == null || !name.matches("[a-z0-9_-]{1,64}")) return "请输入有效的 Skill 名称。";
                try {
                    SkillCatalog.setSkillEnabled(skillDir, name, "enable".equals(action));
                } catch (NoSuchFileException missing) {
                    return "找不到该 Skill。";
                }
            }
            reload();
            return "";
        } catch (FileAlreadyExistsException duplicate) {
            return "同名技能已存在，请换一个名称或直接编辑现有技能。";
        } catch (NoSuchFileException missing) {
            return "scope".equals(action) ? "找不到该 Skill。" : "找不到该自定义 Skill。";
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        } catch (IOException failure) {
            return "无法更新技能目录：" + failure.getMessage();
        }
    }
}
