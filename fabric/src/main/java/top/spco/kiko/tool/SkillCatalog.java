package top.spco.kiko.tool;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 麦泽可复用技能（{@code SKILL.md}）目录扫描、解析、原子持久化与按用户权限过滤仓库。
 *
 * <p>合并内置技能与服内 {@code config/kiko/skills/} 自定义技能，
 * 支持 UTF-8 BOM 兼容解析、{@code .disabled} 停用标记、{@code users} 前置头或 {@code .users} 伴生文件的用户范围过滤。
 */
public final class SkillCatalog {
    public static final int MAX_FILE_BYTES = 32768;
    public static final int MAX_USERS_PER_SKILL = 64;
    private static final Logger LOG = LogUtils.getLogger();
    private static final String STAGING_PREFIX = ".kiko-create-";
    private static final String USERS_MARKER = ".users";
    private static final List<String> BUILTINS = List.of("blueprint_lookup", "elytra_flight");

    public record Skill(String name, String description, String body, List<String> allowedUsers) {
        public Skill(String name, String description, String body) {
            this(name, description, body, List.of());
        }

        public Skill {
            allowedUsers = allowedUsers == null ? List.of() : List.copyOf(allowedUsers);
        }

        public boolean isScoped() {
            return !allowedUsers.isEmpty();
        }

        public boolean matchesOwner(String ownerId, String ownerName) {
            return SkillCatalog.matchesUser(allowedUsers, ownerId, ownerName);
        }
    }

    public record SkillDetail(String name, String description, String body, boolean builtin, boolean overridden,
                       boolean enabled, long bytes, long updatedAt, String error, List<String> allowedUsers) {
        public SkillDetail(String name, String description, String body, boolean builtin, boolean overridden,
                           boolean enabled, long bytes, long updatedAt, String error) {
            this(name, description, body, builtin, overridden, enabled, bytes, updatedAt, error, List.of());
        }

        public SkillDetail {
            allowedUsers = allowedUsers == null ? List.of() : List.copyOf(allowedUsers);
        }
    }

    public final Map<String, Skill> entries;

    // 目录扫描与启用过滤结构改编自 DevoxxGenie SkillRegistry.scanAndUpdateCache 与 activeSkillsLocked (MIT)。
    private SkillCatalog(Map<String, Skill> byName, Set<String> disabled) {
        var active = new TreeMap<String, Skill>();
        for (Skill entry : byName.values()) {
            if (disabled.contains(entry.name())) continue;
            active.put(entry.name(), entry);
        }
        entries = Collections.unmodifiableMap(active);
    }

    public SkillCatalog forOwner(String ownerId, String ownerName) {
        if (entries.isEmpty()) return this;
        var filtered = new TreeMap<String, Skill>();
        boolean changed = false;
        for (var entry : entries.entrySet()) {
            if (entry.getValue().matchesOwner(ownerId, ownerName)) {
                filtered.put(entry.getKey(), entry.getValue());
            } else {
                changed = true;
            }
        }
        return changed ? new SkillCatalog(filtered, Set.of()) : this;
    }

    public static boolean matchesUser(List<String> allowedUsers, String ownerId, String ownerName) {
        if (allowedUsers == null || allowedUsers.isEmpty()) return true;
        String oid = ownerId == null ? "" : ownerId.strip().toLowerCase(Locale.ROOT);
        String oname = ownerName == null ? "" : ownerName.strip().toLowerCase(Locale.ROOT);
        if (oid.isEmpty() && oname.isEmpty()) return false;

        boolean isExternal = oid.startsWith("qq:") || oid.startsWith("discord:");
        boolean isConsole = "console".equals(oid);

        for (String raw : allowedUsers) {
            if (raw == null) continue;
            String tl = raw.strip().toLowerCase(Locale.ROOT);
            if (tl.isEmpty()) continue;
            if (isExternal) {
                if (tl.equals(oid)) return true;
                if (!oname.isEmpty() && (oname.startsWith("qq:") || oname.startsWith("discord:")) && tl.equals(oname)) {
                    return true;
                }
            } else if (isConsole) {
                if ("console".equals(tl)) return true;
            } else {
                if (!oid.isEmpty() && tl.equals(oid)) return true;
                if (isUuidLike(oid) && isUuidLike(tl) && oid.replace("-", "").equals(tl.replace("-", ""))) {
                    return true;
                }
                if (!oname.isEmpty() && !tl.startsWith("qq:") && !tl.startsWith("discord:")
                    && !"console".equals(tl) && tl.equals(oname)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isUuidLike(String s) {
        if (s == null) return false;
        String hex = s.replace("-", "");
        if (hex.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    public static List<String> parseUsersText(String raw) {
        return parseUsersText(raw, null, null);
    }

    public static List<String> parseUsersText(String raw, String callerOwnerId, String callerOwnerName) {
        if (raw == null || raw.isBlank()) return List.of();
        String trimmed = raw.strip();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).strip();
        }
        if (trimmed.isEmpty() || isGlobalKeyword(trimmed)) return List.of();
        String[] parts = trimmed.split("[,，;；\\r\\n]+");
        var tokens = new ArrayList<String>(parts.length);
        for (String p : parts) {
            String unquoted = stripWrappingQuotes(p.strip());
            if (!unquoted.isEmpty()) tokens.add(unquoted);
        }
        return resolveAndNormalizeUsers(tokens, callerOwnerId, callerOwnerName);
    }

    public static List<String> normalizeUsers(Collection<String> raw) {
        return resolveAndNormalizeUsers(raw, null, null);
    }

    public static List<String> resolveAndNormalizeUsers(Collection<String> raw, String callerOwnerId, String callerOwnerName) {
        if (raw == null || raw.isEmpty()) return List.of();
        var dedup = new LinkedHashMap<String, String>();
        for (String item : raw) {
            if (item == null) continue;
            // 兼容数组单个元素内继续包含逗号或分号分隔的多名用户写法。
            for (String piece : item.split("[,，;；\\r\\n]+")) {
                String token = stripWrappingQuotes(piece.strip());
                if (token.isEmpty()) continue;
                if (isGlobalKeyword(token)) {
                    return List.of();
                }
                if (isSelfKeyword(token)) {
                    token = resolveSelfToken(callerOwnerId, callerOwnerName);
                }
                validateUserToken(token);
                dedup.putIfAbsent(token.toLowerCase(Locale.ROOT), token);
                if (dedup.size() > MAX_USERS_PER_SKILL) {
                    throw new IllegalArgumentException("单个 Skill 最多限定 " + MAX_USERS_PER_SKILL + " 名用户。");
                }
            }
        }
        return List.copyOf(dedup.values());
    }

    private static boolean isGlobalKeyword(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        return "*".equals(lower) || "all".equals(lower) || "global".equals(lower)
            || "everyone".equals(lower) || "clear".equals(lower)
            || "全部".equals(lower) || "所有".equals(lower)
            || "所有人".equals(lower) || "所有用户".equals(lower) || "全部用户".equals(lower);
    }

    private static boolean isSelfKeyword(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        return "@s".equals(lower) || "self".equals(lower) || "me".equals(lower);
    }

    private static String resolveSelfToken(String callerOwnerId, String callerOwnerName) {
        String oid = callerOwnerId == null ? "" : callerOwnerId.strip();
        String oname = callerOwnerName == null ? "" : callerOwnerName.strip();
        if (oid.isEmpty() && oname.isEmpty()) {
            throw new IllegalArgumentException("当前入口不支持 @s，请直接填写玩家名、UUID、console 或 qq:ID / discord:ID。");
        }
        String oidLower = oid.toLowerCase(Locale.ROOT);
        if (oidLower.startsWith("qq:") || oidLower.startsWith("discord:") || "console".equals(oidLower)) {
            return oid;
        }
        return !oname.isEmpty() ? oname : oid;
    }

    private static void validateUserToken(String token) {
        if (token.length() > 64) {
            throw new IllegalArgumentException("用户标识过长（最多 64 个字符）：" + token.substring(0, 24) + "…");
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x20 || c == 0x7F || c == ',' || c == '，' || c == ';' || c == '；') {
                throw new IllegalArgumentException("用户标识包含无效字符：" + token);
            }
        }
    }

    private static String stripWrappingQuotes(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length() - 1).strip();
            }
        }
        return s;
    }

    private static List<String> readUsersSidecar(Path dir) {
        Path marker = dir.resolve(USERS_MARKER);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try {
            if (Files.size(marker) > 8192) return List.of();
            return parseUsersText(Files.readString(marker, StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException ignored) {
            return List.of();
        }
    }

    private static byte[] builtinBytes(String id) throws IOException {
        try (var in = SkillCatalog.class.getResourceAsStream("/skills/" + id + "/SKILL.md")) {
            if (in == null) throw new IOException("缺少内置 Skill " + id);
            return in.readAllBytes();
        }
    }

    public static SkillCatalog load(Path directory) throws IOException {
        var byName = new TreeMap<String, Skill>();
        var disabled = new HashSet<String>();
        for (String id : BUILTINS) {
            byName.put(id, parse(id, new String(builtinBytes(id), StandardCharsets.UTF_8)));
        }
        if (directory != null && Files.exists(directory)) {
            try (var paths = Files.list(directory)) {
                for (Path path : paths.sorted().toList()) {
                    String id = path.getFileName().toString();
                    if (id.startsWith(STAGING_PREFIX) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    Path file = path.resolve("SKILL.md");
                    if (Files.exists(path.resolve(".disabled"))) { disabled.add(id); continue; }
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        Skill existing = byName.get(id);
                        if (existing != null) {
                            List<String> sidecarUsers = readUsersSidecar(path);
                            if (!sidecarUsers.isEmpty()) {
                                byName.put(id, new Skill(existing.name(), existing.description(), existing.body(), sidecarUsers));
                            }
                        }
                        continue;
                    }
                    try {
                        if (Files.size(file) > MAX_FILE_BYTES) throw new IOException("Skill 超过 32 KiB：" + id);
                        var skill = parse(id, Files.readString(file));
                        if (skill.allowedUsers().isEmpty()) {
                            List<String> sidecarUsers = readUsersSidecar(path);
                            if (!sidecarUsers.isEmpty()) {
                                skill = new Skill(skill.name(), skill.description(), skill.body(), sidecarUsers);
                            }
                        }
                        byName.put(skill.name(), skill);
                    } catch (IOException invalidSkill) {
                        LOG.warn("跳过无效的麦泽 Skill {}: {}", id, invalidSkill.getMessage());
                    }
                }
            }
        }
        return new SkillCatalog(byName, disabled);
    }

    public SkillCatalog create(Path directory, String id, String description, String instructions) throws IOException {
        return create(directory, id, description, instructions, List.of());
    }

    public SkillCatalog create(Path directory, String id, String description, String instructions,
                               List<String> allowedUsers) throws IOException {
        if (!id.matches("[a-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Skill 名称须为 1–64 个小写英文字母、数字、下划线或连字符。");
        if (description.isBlank() || description.length() > 256 || description.matches("(?s).*\\R.*"))
            throw new IllegalArgumentException("Skill 用途须为 1–256 个字符的单行文字。");
        if (instructions.isBlank()) throw new IllegalArgumentException("请填写 Skill 的操作步骤。");
        List<String> normalizedUsers = normalizeUsers(allowedUsers);
        String content = formatSkillMarkdown(id, description, normalizedUsers, instructions);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("Skill 文件超过 32 KiB，请精简步骤。");
        var skill = parse(id, content);
        Path target = directory.resolve(id);
        if (BUILTINS.contains(id) || entries.containsKey(id) || Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException(id);
        Files.createDirectories(directory);
        Path staging = Files.createTempDirectory(directory, STAGING_PREFIX);
        Path file = staging.resolve("SKILL.md");
        try {
            Files.write(file, bytes);
            // 先在临时目录写完 SKILL.md 再原子改名发布目录，避免并发读取器看到半截文件。
            Files.move(staging, target);
        } catch (DirectoryNotEmptyException concurrentCreate) {
            throw new FileAlreadyExistsException(id);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(staging);
        }
        var updated = new TreeMap<>(entries);
        updated.put(id, skill);
        return new SkillCatalog(updated, Set.of());
    }

    public static Skill updateCustomSkill(Path directory, String id, String description, String instructions) throws IOException {
        return updateCustomSkill(directory, id, description, instructions, null);
    }

    public static Skill updateCustomSkill(Path directory, String id, String description, String instructions,
                                          List<String> allowedUsers) throws IOException {
        if (id == null || !id.matches("[a-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Skill 名称须为 1–64 个小写英文字母、数字、下划线或连字符。");
        if (description == null || description.isBlank() || description.strip().length() > 256 || description.matches("(?s).*\\R.*"))
            throw new IllegalArgumentException("Skill 用途须为 1–256 个字符的单行文字。");
        if (instructions == null || instructions.isBlank())
            throw new IllegalArgumentException("请填写 Skill 的操作步骤。");
        if (directory == null)
            throw new IOException("未配置技能目录路径。");

        Path base = directory.toAbsolutePath().normalize();
        Path target = base.resolve(id).normalize();
        if (!base.equals(target.getParent()))
            throw new IllegalArgumentException("无效的 Skill 路径。");

        boolean isBuiltin = BUILTINS.contains(id);
        if (!isBuiltin && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(id);
        }

        List<String> effectiveUsers;
        if (allowedUsers != null) {
            effectiveUsers = normalizeUsers(allowedUsers);
        } else {
            effectiveUsers = readExistingUsers(target, id);
        }

        String content = formatSkillMarkdown(id, description, effectiveUsers, instructions);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES)
            throw new IllegalArgumentException("Skill 文件超过 32 KiB，请精简步骤。");
        var parsed = parse(id, content);

        Files.createDirectories(target);
        writeFileAtomically(base, target.resolve("SKILL.md"), bytes);
        Files.deleteIfExists(target.resolve(USERS_MARKER));
        return parsed;
    }

    public static List<String> setSkillUsers(Path directory, String id, List<String> allowedUsers) throws IOException {
        if (id == null || !id.matches("[a-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("请输入有效的 Skill 名称（小写字母、数字、下划线或连字符）。");
        }
        if (directory == null) {
            throw new IOException("未配置技能目录路径。");
        }
        Path base = directory.toAbsolutePath().normalize();
        Path target = base.resolve(id).normalize();
        if (!base.equals(target.getParent())) {
            throw new IllegalArgumentException("无效的 Skill 路径。");
        }
        List<String> normalizedUsers = normalizeUsers(allowedUsers);
        Path skillFile = target.resolve("SKILL.md");
        if (Files.isRegularFile(skillFile, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.size(skillFile) > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("Skill 文件超过 32 KiB，请先精简文件后再设置作用用户。");
            }
            Skill existing;
            try {
                existing = parse(id, Files.readString(skillFile, StandardCharsets.UTF_8));
            } catch (IOException malformed) {
                throw new IllegalArgumentException("该技能的 SKILL.md 格式有误，请先修复内容后再设置作用用户。");
            }
            String updatedContent = formatSkillMarkdown(id, existing.description(), normalizedUsers, existing.body());
            byte[] bytes = updatedContent.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("Skill 文件超过 32 KiB，请精简用户列表或步骤。");
            }
            writeFileAtomically(base, skillFile, bytes);
            Files.deleteIfExists(target.resolve(USERS_MARKER));
            return normalizedUsers;
        }
        if (BUILTINS.contains(id)) {
            Path marker = target.resolve(USERS_MARKER);
            if (normalizedUsers.isEmpty()) {
                Files.deleteIfExists(marker);
                if (!Files.exists(target.resolve(".disabled"), LinkOption.NOFOLLOW_LINKS)) {
                    deleteTree(target);
                }
            } else {
                Files.createDirectories(target);
                byte[] bytes = (String.join("\n", normalizedUsers) + "\n").getBytes(StandardCharsets.UTF_8);
                writeFileAtomically(base, marker, bytes);
            }
            return normalizedUsers;
        }
        throw new NoSuchFileException(id);
    }

    private static List<String> readExistingUsers(Path target, String id) {
        Path skillFile = target.resolve("SKILL.md");
        if (Files.isRegularFile(skillFile, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (Files.size(skillFile) <= MAX_FILE_BYTES) {
                    var existing = parse(id, Files.readString(skillFile, StandardCharsets.UTF_8));
                    if (!existing.allowedUsers().isEmpty()) return existing.allowedUsers();
                }
            } catch (IOException ignored) {
            }
        }
        return readUsersSidecar(target);
    }

    private static void writeFileAtomically(Path baseDir, Path destination, byte[] bytes) throws IOException {
        Files.createDirectories(baseDir);
        Path staging = Files.createTempFile(baseDir, STAGING_PREFIX, ".tmp");
        try {
            Files.write(staging, bytes);
            try {
                Files.move(staging, destination,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(staging, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private static String formatSkillMarkdown(String id, String description, List<String> allowedUsers, String instructions) {
        var sb = new StringBuilder();
        sb.append("---\n");
        sb.append("name: ").append(id).append("\n");
        sb.append("description: ").append(description.strip()).append("\n");
        if (allowedUsers != null && !allowedUsers.isEmpty()) {
            sb.append("users: ").append(String.join(", ", allowedUsers)).append("\n");
        }
        sb.append("---\n");
        sb.append(instructions.strip()).append("\n");
        return sb.toString();
    }

    /**
     * 校验技能标识与文件存在性，并通过写入或删除 {@code .disabled} 标记切换技能启用状态。
     */
    public static void setSkillEnabled(Path directory, String id, boolean enabled) throws IOException {
        if (id == null || !id.matches("[a-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("请输入有效的 Skill 名称（小写字母、数字、下划线或连字符）。");
        }
        if (directory == null) {
            throw new IOException("未配置技能目录路径。");
        }
        Path base = directory.toAbsolutePath().normalize();
        Path target = base.resolve(id).normalize();
        if (!base.equals(target.getParent())) {
            throw new IllegalArgumentException("无效的 Skill 路径。");
        }
        if (!BUILTINS.contains(id) && !Files.isRegularFile(target.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(id);
        }
        Files.createDirectories(target);
        Path marker = target.resolve(".disabled");
        if (enabled) {
            Files.deleteIfExists(marker);
        } else {
            Files.write(marker, new byte[0]);
        }
    }

    public static boolean deleteCustomSkill(Path directory, String id) throws IOException {
        if (id == null || !id.matches("[a-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("请输入有效的 Skill 名称（小写字母、数字、下划线或连字符）。");
        }
        if (directory == null) {
            throw new IOException("未配置技能目录路径。");
        }
        Path base = directory.toAbsolutePath().normalize();
        Path target = base.resolve(id).normalize();
        if (!base.equals(target.getParent())) {
            throw new IllegalArgumentException("无效的 Skill 路径。");
        }
        boolean isBuiltin = BUILTINS.contains(id);
        if (isBuiltin) {
            Path skillFile = target.resolve("SKILL.md");
            if (!Files.isRegularFile(skillFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("内置技能「" + id + "」不可删除，如需停用请使用 /kiko skill disable " + id + "。");
            }
            Files.deleteIfExists(skillFile);
            if (!Files.exists(target.resolve(".disabled"), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(target.resolve(USERS_MARKER), LinkOption.NOFOLLOW_LINKS)) {
                deleteTree(target);
            }
            return true;
        }
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(id);
        }
        deleteTree(target);
        return false;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static Skill parse(String id, String content) throws IOException {
        String normalized = content.startsWith("\uFEFF") ? content.substring(1) : content;
        String[] parts = normalized.replace("\r\n", "\n").split("(?m)^---[ \\t]*$", 3);
        if (!id.matches("[a-z0-9_-]{1,64}") || parts.length != 3 || !parts[0].isBlank())
            throw new IOException("无效的 SKILL.md：" + id);
        String name = "", description = "";
        var rawUsers = new ArrayList<String>();
        boolean inUsersBlock = false;
        for (String line : parts[1].lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (inUsersBlock) {
                if (trimmed.startsWith("- ")) {
                    rawUsers.add(trimmed.substring(2).strip());
                    continue;
                }
                inUsersBlock = false;
            }
            if (line.startsWith("name:")) {
                name = stripWrappingQuotes(line.substring(5).strip());
            } else if (line.startsWith("description:")) {
                description = line.substring(12).strip();
            } else if (line.startsWith("users:") || line.startsWith("owners:") || line.startsWith("scope_users:")) {
                int colon = line.indexOf(':');
                String rest = line.substring(colon + 1).strip();
                if (rest.isEmpty()) {
                    inUsersBlock = true;
                } else {
                    rawUsers.addAll(parseUsersListField(rest));
                }
            }
        }
        List<String> allowedUsers;
        try {
            allowedUsers = normalizeUsers(rawUsers);
        } catch (IllegalArgumentException invalidUsers) {
            throw new IOException(invalidUsers.getMessage(), invalidUsers);
        }
        if (!id.equals(name) || description.isBlank() || description.length() > 256 || parts[2].isBlank())
            throw new IOException("检查 Skill 的 name、description 和正文：" + id);
        return new Skill(id, description, parts[2].strip(), allowedUsers);
    }

    private static List<String> parseUsersListField(String rest) {
        String s = rest.strip();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1).strip();
        }
        if (s.isEmpty() || isGlobalKeyword(s)) return List.of();
        var items = new ArrayList<String>();
        for (String p : s.split("[,，;；]+")) {
            String cleaned = stripWrappingQuotes(p.strip());
            if (!cleaned.isEmpty()) items.add(cleaned);
        }
        return items;
    }

    public String index() {
        return String.join("\n", entries.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue().description()).toList());
    }

    public static List<SkillDetail> inspectAll(Path directory) {
        var map = new TreeMap<String, SkillDetail>();
        for (String id : BUILTINS) {
            try {
                byte[] bytes = builtinBytes(id);
                var builtin = parse(id, new String(bytes, StandardCharsets.UTF_8));
                map.put(builtin.name(), new SkillDetail(builtin.name(), builtin.description(), builtin.body(),
                    true, false, true, bytes.length, 0L, "", List.of()));
            } catch (IOException invalid) {
                LOG.warn("无法查看内置 Skill {}: {}", id, invalid.getMessage());
            }
        }
        if (directory != null && Files.exists(directory)) {
            try (var paths = Files.list(directory)) {
                for (Path path : paths.sorted().toList()) {
                    String id = path.getFileName().toString();
                    if (id.startsWith(STAGING_PREFIX) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    boolean disabled = Files.exists(path.resolve(".disabled"));
                    List<String> sidecarUsers = readUsersSidecar(path);
                    Path file = path.resolve("SKILL.md");
                    SkillDetail existing = map.get(id);
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        if (existing != null) {
                            map.put(id, new SkillDetail(existing.name(), existing.description(), existing.body(),
                                existing.builtin(), existing.overridden(), !disabled,
                                existing.bytes(), existing.updatedAt(), existing.error(), sidecarUsers));
                        }
                        continue;
                    }
                    try {
                        long size = Files.size(file);
                        long mtime = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis();
                        if (size > MAX_FILE_BYTES) {
                            map.put(id, new SkillDetail(id, "Skill 文件超过 32 KiB", "",
                                existing != null && existing.builtin(), existing != null && existing.builtin(),
                                !disabled, size, mtime, "Skill 超过 32 KiB：" + id, sidecarUsers));
                            continue;
                        }
                        var skill = parse(id, Files.readString(file));
                        List<String> effectiveUsers = !skill.allowedUsers().isEmpty() ? skill.allowedUsers() : sidecarUsers;
                        boolean isBuiltin = existing != null && existing.builtin();
                        map.put(skill.name(), new SkillDetail(skill.name(), skill.description(), skill.body(),
                            isBuiltin, isBuiltin, !disabled, size, mtime, "", effectiveUsers));
                    } catch (IOException err) {
                        String rawBody = "";
                        try { rawBody = Files.readString(file, StandardCharsets.UTF_8); } catch (IOException ignored) {}
                        map.put(id, new SkillDetail(id, "SKILL.md 格式有误", rawBody,
                            existing != null && existing.builtin(), existing != null && existing.builtin(),
                            !disabled, 0L, 0L, err.getMessage(), sidecarUsers));
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return List.copyOf(map.values());
    }
}
