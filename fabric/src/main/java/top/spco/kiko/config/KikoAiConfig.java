package top.spco.kiko.config;

import top.spco.kiko.ai.Anthropic;
import top.spco.kiko.ai.Gemini;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoProxy;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.tool.KikoTools;
import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlFormat;
import java.io.IOException;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 麦泽 AI 模型、接口协议、多供应商配置组与上下文窗口配置（{@code config/kiko/ai.toml}）。
 *
 * <p>支持两种配置结构并保持向后兼容：
 * <ul>
 *   <li>单供应商平铺格式（传统顶层键值，兼容旧版驼峰键名自动读取）；</li>
 *   <li>多供应商配置组格式：通过 {@code active_profile = "组名"} 选择 {@code [组名]}（或 {@code [profiles.组名]}）表，
 *       供应商凭据与模型列表按组完全隔离，代理与全局阈值支持顶层共用及组内按需覆盖。</li>
 * </ul>
 */
public record KikoAiConfig(
    String provider,
    URI baseUrl,
    String apiKey,
    String defaultModel,
    String reasoningEffort,
    int maxOutputTokens,
    int maxToolCalls,
    int maxWorkers,
    List<String> models,
    List<String> subagentModels,
    int compactThresholdTokens,
    int historyTurns,
    int conversationIdleMinutes,
    Map<String, Integer> contextWindows,
    Path quotaSnapshot,
    String openAiProjectId,
    String openAiAdminKey,
    boolean webSearch,
    boolean mcwWiki,
    String proxy,
    String activeProfile,
    List<String> profiles
) {
    public static final Path PATH = Path.of("kiko", "ai.toml");
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 0;
    public static final int DEFAULT_MAX_WORKERS = 4;
    public static final int DEFAULT_COMPACT_THRESHOLD_TOKENS = 90000;
    public static final int DEFAULT_HISTORY_TURNS = 5;
    public static final int DEFAULT_CONVERSATION_IDLE_MINUTES = 10;

    private static final String DEFAULT_PROVIDER = "openai";
    private static final String PROVIDER_COMMENT = "模型协议可填 openai、anthropic 或 gemini。默认 openai。";
    private static final Set<String> PROVIDERS = Set.of("openai", "anthropic", "gemini");
    private static final Set<String> EFFORTS = Set.of("", "none", "minimal", "low", "medium", "high", "xhigh", "max");
    private static final Set<String> RESERVED_TABLES = Set.of("context_window_tokens", "profiles");

    public KikoAiConfig {
        if (proxy == null) proxy = "";
        if (activeProfile == null) activeProfile = "";
        profiles = profiles == null ? List.of() : List.copyOf(profiles);
    }

    public KikoAiConfig(
        String provider, URI baseUrl, String apiKey, String defaultModel, String reasoningEffort, int maxOutputTokens,
        int maxToolCalls, int maxWorkers, List<String> models, List<String> subagentModels,
        int compactThresholdTokens, int historyTurns, int conversationIdleMinutes, Map<String, Integer> contextWindows,
        Path quotaSnapshot, String openAiProjectId, String openAiAdminKey, boolean webSearch, boolean mcwWiki, String proxy
    ) {
        this(provider, baseUrl, apiKey, defaultModel, reasoningEffort, maxOutputTokens,
            maxToolCalls, maxWorkers, models, subagentModels,
            compactThresholdTokens, historyTurns, conversationIdleMinutes, contextWindows, quotaSnapshot,
            openAiProjectId, openAiAdminKey, webSearch, mcwWiki, proxy, "", List.of());
    }

    public KikoAiConfig(
        String provider, URI baseUrl, String apiKey, String defaultModel, String reasoningEffort, int maxOutputTokens,
        int maxToolCalls, int maxWorkers, List<String> models, List<String> subagentModels,
        int compactThresholdTokens, int historyTurns, int conversationIdleMinutes, Map<String, Integer> contextWindows,
        Path quotaSnapshot, String openAiProjectId, String openAiAdminKey, boolean webSearch, boolean mcwWiki
    ) {
        this(provider, baseUrl, apiKey, defaultModel, reasoningEffort, maxOutputTokens,
            maxToolCalls, maxWorkers, models, subagentModels,
            compactThresholdTokens, historyTurns, conversationIdleMinutes, contextWindows, quotaSnapshot,
            openAiProjectId, openAiAdminKey, webSearch, mcwWiki, "", "", List.of());
    }

    public KikoAiConfig(
        String provider, URI baseUrl, String apiKey, String defaultModel, String reasoningEffort, int maxOutputTokens,
        int maxToolCalls, List<String> models, List<String> subagentModels,
        int compactThresholdTokens, int historyTurns, int conversationIdleMinutes, Map<String, Integer> contextWindows,
        Path quotaSnapshot, String openAiProjectId, String openAiAdminKey, boolean webSearch, boolean mcwWiki
    ) {
        this(provider, baseUrl, apiKey, defaultModel, reasoningEffort, maxOutputTokens,
            maxToolCalls, DEFAULT_MAX_WORKERS, models, subagentModels,
            compactThresholdTokens, historyTurns, conversationIdleMinutes, contextWindows, quotaSnapshot,
            openAiProjectId, openAiAdminKey, webSearch, mcwWiki, "", "", List.of());
    }

    /**
     * 服务端启动时确保配置文件存在，并为缺少协议字段的早期版本补充默认 {@code provider} 声明。
     */
    public static void prepareForStartup(Path file) throws IOException {
        createIfMissing(file);
        Path target = file.toRealPath();
        String original = Files.readString(target);
        CommentedConfig parsed = KikoToml.parse(target, original);
        if (parsed.contains("provider") || parsed.contains("active_profile") || parsed.contains("profile")) {
            return;
        }

        // 在任意 TOML 表头之前无损插入 provider 字段，保留原有注释、换行符与 BOM。
        String eol = original.contains("\r\n") ? "\r\n" : "\n";
        int start = original.startsWith("\uFEFF") ? 1 : 0;
        String updated = original.substring(0, start) + "# " + PROVIDER_COMMENT + eol
            + "provider = \"" + DEFAULT_PROVIDER + "\"" + eol + original.substring(start);
        replaceFile(target, original, updated);
    }

    static void replaceFile(Path target, String original, String updated) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".kiko-", ".tmp");
        try {
            Files.copy(target, temporary, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            Files.writeString(temporary, updated);
            if (!Files.readString(target).equals(original)) {
                throw new IOException("ai.toml 已被其他操作修改，请重新读取后再保存。");
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * 加载并校验 {@code ai.toml}（若启用了 {@code active_profile} 则解析对应供应商配置组）。
     */
    public static KikoAiConfig load(Path file) throws IOException {
        createIfMissing(file);
        return readValues(KikoToml.read(file));
    }

    static KikoAiConfig readValues(UnmodifiableConfig root) throws IOException {
        return readValues(root, resolveActiveProfileName(root));
    }

    static KikoAiConfig readValues(UnmodifiableConfig root, String activeProfile) throws IOException {
        List<String> availableProfiles = discoverProfileNames(root);

        UnmodifiableConfig group = null;
        String groupPrefix = "";
        if (!activeProfile.isEmpty()) {
            group = findProfileTable(root, activeProfile);
            if (group == null) {
                throw new IOException("请检查 ai.toml 中的 active_profile：未找到名为 \"" + activeProfile + "\" 的供应商配置组 [" + activeProfile + "]。");
            }
            groupPrefix = activeProfile + ".";
        }

        // 先校验顶层已知配置项（兼容 snake_case 与旧版 camelCase），若选择了配置组则同时校验该配置组。
        validateKnownKeys(root, "");
        if (group != null) {
            validateKnownKeys(group, groupPrefix);
        }

        UnmodifiableConfig providerScope = group != null ? group : root;
        String providerPrefix = group != null ? groupPrefix : "";

        String provider = stringOrDefault(providerScope, "provider", DEFAULT_PROVIDER, providerPrefix);
        boolean explicitBase = providerScope.contains("base_url");
        String rawBase = stringOrDefault(providerScope, "base_url", OpenAi.DEFAULT_BASE_URL.toString(), providerPrefix);
        URI base = baseUrl(rawBase, providerPrefix + "base_url");
        if (provider.equals("anthropic") && !explicitBase) base = Anthropic.DEFAULT_BASE_URL;
        if (provider.equals("gemini") && !explicitBase) base = Gemini.DEFAULT_BASE_URL;
        validateProviderHostMatch(provider, base, providerPrefix);

        String rawProxy = inheritedString(group, root, "proxy", "", groupPrefix);
        String proxy = KikoProxy.normalizeConfigProxy(rawProxy);

        String key = stringOrDefault(providerScope, "api_key", "", providerPrefix);
        String primary = stringOrDefault(providerScope, "default_model", "", providerPrefix);
        String effort = stringOrDefault(providerScope, "reasoning_effort", "", providerPrefix);
        if (provider.equals("anthropic") && (effort.equals("minimal") || effort.equals("none"))) {
            throw new IOException("Anthropic 的 reasoning_effort 请留空或使用模型支持的 low、medium、high、xhigh、max。");
        }

        var allowed = new LinkedHashSet<String>();
        if (!primary.isEmpty()) allowed.add(primary);
        for (String model : stringListOrDefault(providerScope, "models", null, providerPrefix)) {
            if (!model.isEmpty()) allowed.add(model);
        }
        List<String> subagents = stringListOrDefault(providerScope, "subagent_models", "subagentModels", providerPrefix);

        var windows = new HashMap<String, Integer>();
        collectContextWindows(root.get("context_window_tokens"), allowed, windows, "context_window_tokens");
        if (group != null && group.contains("context_window_tokens")) {
            collectContextWindows(group.get("context_window_tokens"), allowed, windows, groupPrefix + "context_window_tokens");
        }

        String projectId = stringOrDefault(providerScope, "openai_project_id", "", providerPrefix);
        String adminKey = stringOrDefault(providerScope, "openai_admin_key", "", providerPrefix);
        Path quotaSnapshot = null;
        if (projectId.isEmpty() && adminKey.isEmpty()) {
            String snapshot = stringOrDefault(providerScope, "quota_snapshot", "", providerPrefix);
            try {
                quotaSnapshot = snapshot.isEmpty()
                    ? KikoTools.configuredPath("KIKO_QUOTA_SNAPSHOT", null)
                    : Path.of(snapshot);
            } catch (InvalidPathException _) {
                throw new IOException("请检查 ai.toml 的 " + providerPrefix + "quota_snapshot 或环境变量 KIKO_QUOTA_SNAPSHOT 中的文件路径。");
            }
        }

        int maxOutputTokens = inheritedInt(group, root, "max_output_tokens", null, DEFAULT_MAX_OUTPUT_TOKENS, groupPrefix);
        int maxToolCalls = inheritedInt(group, root, "max_tool_calls", null, KikoAgent.MAX_TOOL_CALLS, groupPrefix);
        int maxWorkers = inheritedInt(group, root, "max_workers", null, DEFAULT_MAX_WORKERS, groupPrefix);
        int compactThreshold = inheritedInt(group, root, "compact_threshold_tokens", "compactThresholdTokens",
            DEFAULT_COMPACT_THRESHOLD_TOKENS, groupPrefix);
        int historyTurns = inheritedInt(group, root, "history_turns", "historyTurns", DEFAULT_HISTORY_TURNS, groupPrefix);
        int idleMinutes = inheritedInt(group, root, "conversation_idle_minutes", "conversationIdleMinutes",
            DEFAULT_CONVERSATION_IDLE_MINUTES, groupPrefix);
        boolean webSearch = inheritedBoolean(group, root, "web_search", true, groupPrefix);
        boolean mcwWiki = inheritedBoolean(group, root, "mcw_wiki", true, groupPrefix);

        return new KikoAiConfig(
            provider, base, key, primary, effort,
            maxOutputTokens, maxToolCalls, maxWorkers,
            List.copyOf(allowed), subagents,
            compactThreshold, historyTurns, idleMinutes,
            Map.copyOf(windows), quotaSnapshot, projectId, adminKey,
            webSearch, mcwWiki, proxy, activeProfile, availableProfiles
        );
    }

    /**
     * 校验当前生效配置是否已填写必要的 API 密钥与默认模型。
     */
    public void requireCredentials() throws IOException {
        if (apiKey.isEmpty() || defaultModel.isEmpty()) {
            if (!activeProfile.isEmpty()) {
                throw new IOException("请在 config/kiko/ai.toml 的 [" + activeProfile + "] 配置组中填写 api_key 和 default_model。");
            }
            throw new IOException("请在 config/kiko/ai.toml 中填写 api_key 和 default_model。");
        }
    }

    @Override
    public String toString() {
        return activeProfile.isEmpty()
            ? "KikoAiConfig[密钥已隐藏]"
            : "KikoAiConfig[profile=" + activeProfile + ", 密钥已隐藏]";
    }

    private static void createIfMissing(Path file) throws IOException {
        if (!Files.notExists(file)) return;
        CommentedConfig values = buildDefaultCommentedConfig();
        Path legacy = file.resolveSibling("ai.properties");
        if (!Files.notExists(legacy)) {
            migrate(legacy, values);
        }
        try {
            KikoToml.writeNew(file, KikoToml.format(values));
        } catch (FileAlreadyExistsException _) {
            // 其他线程或进程已先行创建配置文件。
        }
    }

    private static CommentedConfig buildDefaultCommentedConfig() {
        var c = TomlFormat.instance().createConfig(LinkedHashMap::new);
        putWithComment(c, "active_profile", "",
            "可选：当前启用的供应商配置组名称（如 \"openai\"、\"claude\"、\"gemini\"）；留空则直接使用本文件顶层配置。\n"
                + "如需配置多个供应商快速切换，可在文件末尾添加 [组名] 表（支持覆盖 provider、base_url、api_key、default_model、models 等），再将本项改为对应组名。");
        putWithComment(c, "provider", DEFAULT_PROVIDER, PROVIDER_COMMENT);
        putWithComment(c, "base_url", OpenAi.DEFAULT_BASE_URL.toString(),
            "模型服务的 HTTP(S) API 根地址，包含 /v1 等路径前缀。此文件保存后从下一项任务生效。");
        putWithComment(c, "proxy", "",
            "可选 HTTP 代理设置：留空自动读取环境变量（HTTPS_PROXY / HTTP_PROXY）与系统代理（如 Windows 系统代理）；填 direct 强制直连；或填 http://地址:端口（如 http://127.0.0.1:7890）。保存后从下一项任务生效。");
        putWithComment(c, "api_key", "", "与 base_url 对应的模型 API 密钥，发起模型请求时必填。");
        putWithComment(c, "default_model", "", "新对话使用的模型 ID，所选模型须支持配置的协议和工具调用。");
        putWithComment(c, "web_search", true, "是否使用所选模型服务的托管联网搜索，搜索调用会产生费用。默认 true，设为 false 可关闭。");
        putWithComment(c, "mcw_wiki", true,
            "允许主代理直接查询多语言 Minecraft Wiki（默认中文，支持按需查询英文/文言等分站），不需要托管联网搜索。默认 true，设为 false 可关闭。");
        putWithComment(c, "reasoning_effort", "",
            "思考强度可填模型支持的 none、minimal、low、medium、high、xhigh 或 max。留空使用模型默认值。");
        putWithComment(c, "max_output_tokens", DEFAULT_MAX_OUTPUT_TOKENS,
            "单次模型回复的输出上限，包含可见文本和推理 token。设为 0 表示不限制（默认 0；Anthropic 协议必填该项时将自动使用宽裕上限与流式传输），也可填至少 16 的整数。");
        putWithComment(c, "max_tool_calls", KikoAgent.MAX_TOOL_CALLS,
            "单次任务最多允许调用工具的次数，设为 0 表示不限制（默认 0），也可填 1 到 5000 限制上限。");
        putWithComment(c, "max_workers", DEFAULT_MAX_WORKERS,
            "允许麦泽同时调度的最大工作分身（Kiko_xxx）数量，范围为 0 到 16（0 表示停用工作分身，默认 4）。");
        putWithComment(c, "compact_threshold_tokens", DEFAULT_COMPACT_THRESHOLD_TOKENS,
            "输入 token 数达到这个门槛时压缩上下文。至少为 1，请按模型的上下文容量设置。");
        putWithComment(c, "history_turns", DEFAULT_HISTORY_TURNS,
            "每次最多携带的近期对话原文轮数，范围为 0 到 50。设为 0 时只使用当前消息。");
        putWithComment(c, "conversation_idle_minutes", DEFAULT_CONVERSATION_IDLE_MINUTES,
            "玩家对话空闲多少分钟后，下次提问自动开启新对话。填写正整数，默认 10 分钟。");
        putWithComment(c, "models", List.of(),
            "模型按能力从低到高填写。default_model 自动排第一，重复项忽略。麦泽按任务难度使用前三个。");
        putWithComment(c, "subagent_models", List.of(),
            "按数组前两个位置指定并行只读子代理的模型 ID，空字符串或省略该位置时沿用主模型。");
        putWithComment(c, "openai_project_id", "",
            "查询本月用量和费用的 OpenAI 项目 ID，以 proj_ 开头，和 openai_admin_key 一起填写。");
        putWithComment(c, "openai_admin_key", "",
            "OpenAI 项目所属组织的 Admin API Key，仅用于官方用量和费用接口。");
        putWithComment(c, "quota_snapshot", "",
            "项目 ID 和管理员密钥都留空时，可读取已有的 JSON 用量快照。相对路径以启动目录为准，留空时读取环境变量 KIKO_QUOTA_SNAPSHOT。");
        putWithComment(c, "context_window_tokens", TomlFormat.instance().createConfig(LinkedHashMap::new),
            "可选，仅用于 /kiko context 与侧栏显示。按模型填写完整上下文窗口的 token 数，填正整数，例如 \"模型 ID\" = 128000。");
        return c;
    }

    private static void putWithComment(CommentedConfig config, String key, Object value, String comment) {
        config.set(key, value);
        config.setComment(key, " " + comment.replace("\n", "\n "));
    }

    private static void migrate(Path legacy, CommentedConfig values) throws IOException {
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(legacy)) {
            properties.load(reader);
        } catch (IllegalArgumentException _) {
            throw new IOException("无法迁移 config/kiko/ai.properties，请检查文件格式。");
        }
        for (String name : List.of("active_profile", "base_url", "proxy", "reasoning_effort",
            "openai_project_id", "openai_admin_key", "quota_snapshot")) {
            if (properties.containsKey(name)) {
                values.set(name, properties.getProperty(name));
            }
        }
        values.set("api_key", properties.getProperty("api_key", properties.getProperty("apiKey", "")));
        values.set("default_model", properties.getProperty("default_model", properties.getProperty("defaultModel", "")));

        String modelsRaw = properties.getProperty("models", "");
        if (!modelsRaw.isBlank()) {
            values.set("models", Arrays.stream(modelsRaw.split(",", -1)).map(String::strip).toList());
        }
        String subagentsRaw = properties.getProperty("subagent_models", properties.getProperty("subagentModels", ""));
        if (!subagentsRaw.isBlank()) {
            values.set("subagent_models", Arrays.stream(subagentsRaw.split(",", -1)).map(String::strip).toList());
        }

        for (String boolKey : List.of("web_search", "mcw_wiki")) {
            if (properties.containsKey(boolKey)) {
                String flag = properties.getProperty(boolKey).strip();
                if (!flag.equals("true") && !flag.equals("false")) throw migrationError(boolKey);
                values.set(boolKey, Boolean.parseBoolean(flag));
            }
        }

        migrateIntProperty(properties, values, "max_output_tokens", null);
        migrateIntProperty(properties, values, "max_tool_calls", null);
        migrateIntProperty(properties, values, "max_workers", null);
        migrateIntProperty(properties, values, "compact_threshold_tokens", "compactThresholdTokens");
        migrateIntProperty(properties, values, "history_turns", "historyTurns");
        migrateIntProperty(properties, values, "conversation_idle_minutes", "conversationIdleMinutes");

        String prefix = "context_window_tokens.";
        for (String name : properties.stringPropertyNames()) {
            String model = name.startsWith(prefix) ? name.substring(prefix.length()) : "";
            if (!model.isBlank()) {
                values.set(List.of("context_window_tokens", model), legacyInteger(properties.getProperty(name), name));
            }
        }
    }

    private static void migrateIntProperty(Properties props, CommentedConfig values, String snakeKey, String legacyCamelKey) throws IOException {
        if (props.containsKey(snakeKey)) {
            values.set(snakeKey, legacyInteger(props.getProperty(snakeKey), snakeKey));
        } else if (legacyCamelKey != null && props.containsKey(legacyCamelKey)) {
            values.set(snakeKey, legacyInteger(props.getProperty(legacyCamelKey), legacyCamelKey));
        }
    }

    private static int legacyInteger(String value, String name) throws IOException {
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException _) {
            throw migrationError(name);
        }
    }

    private static IOException migrationError(String name) {
        return new IOException("无法迁移 config/kiko/ai.properties，请检查 " + name + "。");
    }

    static List<String> discoverProfileNames(UnmodifiableConfig root) {
        var names = new LinkedHashSet<String>();
        for (var entry : root.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (!(val instanceof UnmodifiableConfig sub)) continue;
            if ("context_window_tokens".equals(key)) continue;
            if ("profiles".equals(key)) {
                for (var subEntry : sub.entrySet()) {
                    if (subEntry.getValue() instanceof UnmodifiableConfig) {
                        names.add(subEntry.getKey());
                    }
                }
            } else {
                names.add(key);
            }
        }
        return List.copyOf(names);
    }

    private static String resolveActiveProfileName(UnmodifiableConfig root) throws IOException {
        String active = "";
        if (root.contains("active_profile")) {
            Object raw = root.get("active_profile");
            if (!(raw instanceof String s)) {
                throw new IOException("请检查 ai.toml 中的 active_profile，值必须为字符串。");
            }
            active = s.strip();
        }
        String alias = "";
        if (root.contains("profile")) {
            Object raw = root.get("profile");
            if (!(raw instanceof String s)) {
                throw new IOException("请检查 ai.toml 中的 profile，值必须为字符串。");
            }
            alias = s.strip();
        }
        if (!active.isEmpty() && !alias.isEmpty() && !active.equals(alias)) {
            throw new IOException("请检查 ai.toml：active_profile 与 profile 同时填写且不一致，请仅保留 active_profile。");
        }
        String chosen = !active.isEmpty() ? active : alias;
        if (RESERVED_TABLES.contains(chosen)) {
            throw new IOException("请检查 ai.toml 中的 active_profile：\"" + chosen + "\" 为保留表名，请使用其他供应商组名。");
        }
        return chosen;
    }

    static UnmodifiableConfig findProfileTable(UnmodifiableConfig root, String profileName) {
        Object direct = root.get(List.of(profileName));
        if (direct instanceof UnmodifiableConfig table && !RESERVED_TABLES.contains(profileName)) {
            return table;
        }
        Object nested = root.get(List.of("profiles", profileName));
        if (nested instanceof UnmodifiableConfig table) {
            return table;
        }
        return null;
    }

    private static void validateKnownKeys(UnmodifiableConfig scope, String prefix) throws IOException {
        var invalid = new ArrayList<String>();
        checkString(scope, "provider", v -> PROVIDERS.contains(v), invalid, prefix);
        checkString(scope, "base_url", v -> true, invalid, prefix);
        checkString(scope, "proxy", v -> true, invalid, prefix);
        checkString(scope, "api_key", v -> true, invalid, prefix);
        checkString(scope, "default_model", v -> true, invalid, prefix);
        checkBoolean(scope, "web_search", invalid, prefix);
        checkBoolean(scope, "mcw_wiki", invalid, prefix);
        checkString(scope, "reasoning_effort", v -> EFFORTS.contains(v.strip()), invalid, prefix);
        checkMaxOutputTokens(scope, "max_output_tokens", invalid, prefix);
        checkIntRange(scope, "max_tool_calls", 0, 5000, invalid, prefix);
        checkIntRange(scope, "max_workers", 0, 16, invalid, prefix);
        checkIntRange(scope, "compact_threshold_tokens", 1, Integer.MAX_VALUE, invalid, prefix);
        checkIntRange(scope, "compactThresholdTokens", 1, Integer.MAX_VALUE, invalid, prefix);
        checkIntRange(scope, "history_turns", 0, 50, invalid, prefix);
        checkIntRange(scope, "historyTurns", 0, 50, invalid, prefix);
        checkIntRange(scope, "conversation_idle_minutes", 1, Integer.MAX_VALUE, invalid, prefix);
        checkIntRange(scope, "conversationIdleMinutes", 1, Integer.MAX_VALUE, invalid, prefix);
        checkStringList(scope, "models", invalid, prefix);
        checkStringList(scope, "subagent_models", invalid, prefix);
        checkStringList(scope, "subagentModels", invalid, prefix);
        checkString(scope, "openai_project_id", v -> true, invalid, prefix);
        checkString(scope, "openai_admin_key", v -> true, invalid, prefix);
        checkString(scope, "quota_snapshot", v -> true, invalid, prefix);
        if (scope.contains("context_window_tokens") && !(scope.get("context_window_tokens") instanceof UnmodifiableConfig)) {
            invalid.add(prefix + "context_window_tokens");
        }
        if (!invalid.isEmpty()) {
            throw new IOException("请检查 ai.toml 中的 " + String.join("、", invalid) + "，值的类型或范围不正确。");
        }
    }

    private static void checkString(UnmodifiableConfig scope, String key, Predicate<String> extra,
                                    List<String> invalid, String prefix) {
        if (!scope.contains(key)) return;
        Object val = scope.get(key);
        if (!(val instanceof String s) || !extra.test(s)) {
            invalid.add(prefix + key);
        }
    }

    private static void checkBoolean(UnmodifiableConfig scope, String key, List<String> invalid, String prefix) {
        if (!scope.contains(key)) return;
        if (!(scope.get(key) instanceof Boolean)) {
            invalid.add(prefix + key);
        }
    }

    private static void checkMaxOutputTokens(UnmodifiableConfig scope, String key, List<String> invalid, String prefix) {
        if (!scope.contains(key)) return;
        Object val = scope.get(key);
        if (!(val instanceof Integer || val instanceof Long)) {
            invalid.add(prefix + key);
            return;
        }
        long n = ((Number) val).longValue();
        if (n != 0 && (n < 16 || n > Integer.MAX_VALUE)) {
            invalid.add(prefix + key);
        }
    }

    private static void checkIntRange(UnmodifiableConfig scope, String key, int min, int max, List<String> invalid, String prefix) {
        if (!scope.contains(key)) return;
        Object val = scope.get(key);
        if (!(val instanceof Integer || val instanceof Long)) {
            invalid.add(prefix + key);
            return;
        }
        long n = ((Number) val).longValue();
        if (n < min || n > max) {
            invalid.add(prefix + key);
        }
    }

    private static void checkStringList(UnmodifiableConfig scope, String key, List<String> invalid, String prefix) {
        if (!scope.contains(key)) return;
        Object val = scope.get(key);
        if (!(val instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            invalid.add(prefix + key);
        }
    }

    private static void validateProviderHostMatch(String provider, URI base, String prefix) throws IOException {
        String host = base.getHost() == null ? "" : base.getHost();
        if ((provider.equals("openai") && ("api.anthropic.com".equalsIgnoreCase(host) || "generativelanguage.googleapis.com".equalsIgnoreCase(host)))
            || (provider.equals("anthropic") && ("api.openai.com".equalsIgnoreCase(host) || "generativelanguage.googleapis.com".equalsIgnoreCase(host)))
            || (provider.equals("gemini") && ("api.openai.com".equalsIgnoreCase(host) || "api.anthropic.com".equalsIgnoreCase(host)))) {
            throw new IOException("请检查 ai.toml 中的 " + prefix + "provider 和 " + prefix + "base_url，模型协议与官方地址不匹配。");
        }
    }

    private static void collectContextWindows(Object rawTable, Set<String> allowedModels,
                                              Map<String, Integer> out, String label) throws IOException {
        if (!(rawTable instanceof UnmodifiableConfig table)) return;
        for (String model : allowedModels) {
            Object size = table.get(List.of(model));
            if (size == null) continue;
            int tokens = integer(size, label);
            if (tokens < 1) {
                throw new IOException("请将 ai.toml 中的 " + label + " 设为正整数。");
            }
            out.put(model, tokens);
        }
    }

    private static String stringOrDefault(UnmodifiableConfig scope, String key, String defaultValue, String prefix) throws IOException {
        if (!scope.contains(key)) return defaultValue;
        Object raw = scope.get(key);
        if (raw instanceof String s) return s.strip();
        throw new IOException("请检查 ai.toml 中的 " + prefix + key + "，值必须为字符串。");
    }

    private static String inheritedString(UnmodifiableConfig group, UnmodifiableConfig root,
                                          String key, String defaultValue, String groupPrefix) throws IOException {
        if (group != null && group.contains(key)) {
            return stringOrDefault(group, key, defaultValue, groupPrefix);
        }
        return stringOrDefault(root, key, defaultValue, "");
    }

    private static boolean inheritedBoolean(UnmodifiableConfig group, UnmodifiableConfig root,
                                            String key, boolean defaultValue, String groupPrefix) throws IOException {
        if (group != null && group.contains(key)) {
            Object raw = group.get(key);
            if (raw instanceof Boolean b) return b;
            throw new IOException("请检查 ai.toml 中的 " + groupPrefix + key + "，值必须为布尔值。");
        }
        if (root.contains(key)) {
            Object raw = root.get(key);
            if (raw instanceof Boolean b) return b;
            throw new IOException("请检查 ai.toml 中的 " + key + "，值必须为布尔值。");
        }
        return defaultValue;
    }

    private static int inheritedInt(UnmodifiableConfig group, UnmodifiableConfig root,
                                    String snakeKey, String legacyCamelKey, int defaultValue, String groupPrefix) throws IOException {
        if (group != null) {
            if (group.contains(snakeKey)) return integer(group.get(snakeKey), groupPrefix + snakeKey);
            if (legacyCamelKey != null && group.contains(legacyCamelKey)) {
                return integer(group.get(legacyCamelKey), groupPrefix + legacyCamelKey);
            }
        }
        if (root.contains(snakeKey)) return integer(root.get(snakeKey), snakeKey);
        if (legacyCamelKey != null && root.contains(legacyCamelKey)) {
            return integer(root.get(legacyCamelKey), legacyCamelKey);
        }
        return defaultValue;
    }

    private static List<String> stringListOrDefault(UnmodifiableConfig scope, String snakeKey, String legacyCamelKey, String prefix) {
        List<?> raw = null;
        if (scope.contains(snakeKey) && scope.get(snakeKey) instanceof List<?> list) {
            raw = list;
        } else if (legacyCamelKey != null && scope.contains(legacyCamelKey) && scope.get(legacyCamelKey) instanceof List<?> list) {
            raw = list;
        }
        if (raw == null) return List.of();
        return raw.stream().map(item -> ((String) item).strip()).toList();
    }

    private static URI baseUrl(String value, String label) throws IOException {
        if (!value.isEmpty()) {
            try {
                URI uri = URI.create(value.endsWith("/") ? value : value + "/");
                if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && uri.getPort() != 0
                    && uri.getPort() <= 65535) {
                    return uri;
                }
            } catch (IllegalArgumentException _) {
            }
        }
        throw new IOException("请检查 ai.toml 中的 " + label + "。填写 HTTP(S) API 根地址，凭据放在 api_key，地址中请省略查询参数和片段。");
    }

    private static int integer(Object value, String name) throws IOException {
        if (value instanceof Integer n) return n;
        if (value instanceof Long n && n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE) return n.intValue();
        throw new IOException("请将 ai.toml 中的 " + name + " 设为整数。");
    }
}
