package top.spco.kiko.config;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.NOW;
import static top.spco.kiko.KikoChecks.PLACEMENTS;
import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.page;
import static top.spco.kiko.KikoChecks.response;
import static top.spco.kiko.KikoChecks.result;

import top.spco.kiko.KikoMessages;
import top.spco.kiko.KikoSidebar;
import top.spco.kiko.ai.Anthropic;
import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.Gemini;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoModelPrices;
import top.spco.kiko.ai.KikoQuota;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 配置文件加载与迁移、多供应商配置组切换、模型单价表、地标存储与官方账单配额测试。
 */
public final class KikoConfigChecks {
    private KikoConfigChecks() {}

    public static void check(Path dir, Path memory, Path quota) throws Exception {
        checkServiceSettings(dir);
        checkAiConfig(dir, memory);
        checkMultiProviderProfilesAndSnakeCase(dir);
        checkModelPrices(memory);
        checkLocations(memory, quota);
        checkQuota(dir);
    }

    private static void checkModelPrices(Path memory) throws Exception {
        try (var tools = new KikoTools(memory, AI, null, false)) {
            var exact = result(tools.call("get_model_pricing", "{\"query\":\"OpenAI/GPT-6-Luna\",\"offset\":0}"));
            assert exact.get("total").getAsInt() == 1 && exact.get("nextOffset").isJsonNull();
            var price = exact.getAsJsonArray("models").get(0).getAsJsonObject();
            assert price.get("provider").getAsString().equals("openai");
            assert price.get("input").getAsDouble() == 0.10 && price.get("cached_input").getAsDouble() == 0.01;
            assert price.get("output").getAsDouble() == 0.50;

            var catalog = KikoModelPrices.lookup("", 0);
            assert catalog.getAsJsonArray("providers").size() >= 10;
            int next = catalog.get("nextOffset").getAsInt();
            assert next == catalog.getAsJsonArray("models").size();
            assert !KikoModelPrices.lookup("", next).getAsJsonArray("models").get(0).equals(catalog.getAsJsonArray("models").get(0));
            assert KikoModelPrices.lookup("no-such-model-id", 0).getAsJsonArray("models").isEmpty();

            // 跨供应商直接按模型 ID 匹配费率，不依赖 config.provider 过滤
            assert KikoModelPrices.rate("gpt-6-luna").get("provider").getAsString().equals("openai");
            assert KikoModelPrices.rate("gpt-6-luna-2026-09-22").get("model").getAsString().equals("gpt-6-luna");
            assert KikoModelPrices.rate("claude-haiku-5-5").get("provider").getAsString().equals("anthropic");
            assert KikoModelPrices.rate("claude-haiku-5-5-20261101").get("model").getAsString().equals("claude-haiku-5-5");
            assert KikoModelPrices.rate("anthropic/claude-haiku-5-5").get("provider").getAsString().equals("anthropic");
            assert KikoModelPrices.rate("gemini-4-carbon").get("provider").getAsString().equals("google");
            assert KikoModelPrices.rate("deepseek-v4-pro").get("provider").getAsString().equals("deepseek");
            assert KikoModelPrices.rate("openai/gpt-5.4").get("provider").getAsString().equals("openrouter");
            assert KikoModelPrices.rate("gemma-4-31b-it").get("input").getAsDouble() == 0.0;
            assert KikoModelPrices.rate("google/gemma-4-31b-it").get("input").getAsDouble() == 0.2;
            assert KikoModelPrices.rate("unknown-custom-model") == null;

            Long lunaNanos = KikoModelPrices.estimateNanos("gpt-6-luna-2026-09-22", null, 1_000_000, 200_000, 500_000);
            assert lunaNanos != null && lunaNanos == 332_000_000L && KikoModelPrices.formatUsd(lunaNanos).equals("0.332000");
            Long aliasNanos = KikoModelPrices.estimateNanos("gateway-default", "claude-haiku-5-5", 1_000, 400, 200);
            assert aliasNanos != null && aliasNanos == 164_000L && KikoModelPrices.formatUsd(aliasNanos).equals("0.000164");
            assert KikoModelPrices.estimateNanos("unknown-custom-model", null, 100, 0, 50) == null;
        }
    }

    private static void checkServiceSettings(Path dir) throws IOException {
        Path path = dir.resolve("config").resolve(KikoSettings.PATH);
        Path legacy = path.resolveSibling("service.properties");
        try {
            var defaults = TomlFormat.instance().createConfig();
            KikoSettings.SPEC.correct(defaults);
            assert defaults.entrySet().stream().allMatch(entry -> entry.getComment() != null);
            assert KikoSettings.readValues(defaults).equals(new KikoSettings(false, null));
            assert defaults.get("task_only_online") == Boolean.FALSE;
            assert !defaults.contains("auto_stop") && !defaults.contains("autostop");
            defaults.remove("task_only_online");
            assert !KikoSettings.readValues(defaults).taskOnlyOnline();
            assert defaults.entrySet().stream().noneMatch(e -> e.getKey().startsWith("aura_"));
            defaults.set("aura_enabled", true);
            defaults.set("aura_types", List.of("minecraft:zombie"));
            KikoSettings.SPEC.correct(defaults);
            assert !defaults.contains("aura_enabled") && !defaults.contains("aura_types");
            assert KikoSettings.readValues(defaults).events().equals(new EventSubscriptions(true, "below", 15));
            assert KikoSettings.Web.DEFAULT.enabled() && KikoSettings.Web.DEFAULT.host().equals("0.0.0.0")
                && KikoSettings.Web.DEFAULT.port() == 9910 && KikoSettings.Web.DEFAULT.adminToken().isEmpty();
            var spawn = new KikoSettings.Spawn("minecraft:the_nether", -10.25, 74, 33.5, 81, -6);
            String old = "enabled=true\ndimension=minecraft\\:the_nether\nx=-10.25\ny=74\nz=33.5\nyaw=81.0\npitch=-6.0\n";
            Files.createDirectories(path.getParent());
            Files.writeString(legacy, old);
            KikoSettings.migrate(path);
            var values = KikoToml.read(path);
            assert KikoSettings.SPEC.isCorrect(values);
            assert values.entrySet().stream().allMatch(entry -> entry.getComment() != null);
            assert KikoSettings.readValues(values).equals(new KikoSettings(true, spawn));
            assert Files.readString(legacy).equals(old);
            for (boolean enabled : new boolean[]{false, true, false}) {
                var settings = new KikoSettings(enabled, spawn);
                settings.writeValues(values);
                Files.writeString(path, KikoToml.format(values));
                assert KikoSettings.readValues(KikoToml.read(path)).equals(settings);
            }
            var customWeb = new KikoSettings.Web(false, "127.0.0.1", 9090, "admin-secret-token-1234");
            assert !customWeb.toString().contains("admin-secret-token-1234");
            var eventRules = new EventSubscriptions(false, "any", 7, List.of("execute_command"),
                List.of("send_public_chat", "dispatch_workers"));
            assert eventRules.update("attack_on", 0).update("hunger_below", 3).hungerDisabledTools()
                .equals(List.of("dispatch_workers", "send_public_chat"));
            assert eventRules.update("hunger_off", 0).attackDisabledTools().equals(List.of("execute_command"));
            var withWeb = new KikoSettings(true, spawn, customWeb, eventRules, true);
            var changed = withWeb.withEnabled(false).withSpawn(null).withEvents(EventSubscriptions.DEFAULT);
            assert changed.taskOnlyOnline() && !changed.enabled() && changed.spawn() == null;
            assert changed.web().equals(customWeb) && changed.events().equals(EventSubscriptions.DEFAULT);
            withWeb.writeValues(values);
            Files.writeString(path, KikoToml.format(values));
            assert KikoSettings.SPEC.isCorrect(KikoToml.read(path));
            assert KikoSettings.readValues(KikoToml.read(path)).equals(withWeb);
            assert !Files.readString(path).contains("auto_stop") && !Files.readString(path).contains("autostop");
            try {
                new KikoSettings.Web(true, "0.0.0.0", 9910, "too-short");
                throw new AssertionError("Short web_admin_token accepted");
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().contains("16");
            }
            try {
                new KikoSettings.Web(true, "0.0.0.0", 70000, "");
                throw new AssertionError("Invalid port accepted");
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().contains("端口");
            }
            Files.writeString(path, "enabled = true\ndimension = \"minecraft:the_nether\"");
            values = KikoToml.read(path);
            KikoSettings.SPEC.correct(values);
            try {
                KikoSettings.readValues(values);
                throw new AssertionError("Incomplete spawn accepted");
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().contains("出生点");
            }
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(legacy);
            Files.deleteIfExists(path.getParent());
            Files.deleteIfExists(dir.resolve("config"));
        }
    }

    private static void checkAiConfig(Path dir, Path memory) throws Exception {
        Path file = dir.resolve("config").resolve(KikoAiConfig.PATH);
        Path legacy = file.resolveSibling("ai.properties");
        try {
            KikoAiConfig.prepareForStartup(file);
            var initial = KikoAiConfig.load(file);
            assert "openai".equals(KikoToml.read(file).get("provider"));
            var generated = KikoToml.read(file);
            assert generated.entrySet().stream().allMatch(entry -> entry.getComment() != null);
            assert generated.getComment("models").contains("前三个");
            assert generated.getComment("subagent_models").contains("子代理");
            assert generated.contains("active_profile") && generated.contains("compact_threshold_tokens");
            assert initial.apiKey().isEmpty() && initial.defaultModel().isEmpty();
            assert initial.baseUrl().toString().equals("https://api.openai.com/v1/") && initial.reasoningEffort().isEmpty();
            assert initial.maxOutputTokens() == 0 && initial.maxToolCalls() == 0 && initial.maxWorkers() == 4;
            assert initial.activeProfile().isEmpty() && initial.profiles().isEmpty();
            assert KikoSidebar.windowDetails(1L, "test", initial, new KikoHistory.Counts(0, 0),
                "当前上下文", ContextCompression.TokenCount.UNKNOWN).contains("单次最大输出 不限");
            assert initial.compactThresholdTokens() == 90000 && initial.historyTurns() == 5;
            assert initial.conversationIdleMinutes() == 10;
            assert initial.webSearch() && initial.mcwWiki();
            assert Objects.equals(initial.quotaSnapshot(), KikoTools.configuredPath("KIKO_QUOTA_SNAPSHOT", null));
            String withBom = "\uFEFF" + Files.readString(file);
            Files.writeString(file, withBom);
            assert KikoAiConfig.load(file).equals(initial) && Files.readString(file).equals(withBom);
            try { initial.requireCredentials(); throw new AssertionError("missing credentials accepted"); }
            catch (IOException expected) { assert expected.getMessage().contains("ai.toml"); }

            // 旧版缺少 provider 字段的 ai.toml 在启动预检时无损插入默认 provider，保留 BOM 与 CRLF
            String oldToml = "# provider example\r\nbase_url = 'https://proxy.example/v1/'\r\n"
                + "api_key = 'fixture' # keep\r\ndefault_model = 'first'\r\n"
                + "[context_window_tokens]\r\nfirst = 300000\r\n";
            Files.writeString(file, "\uFEFF" + oldToml);
            KikoAiConfig.prepareForStartup(file);
            String upgraded = Files.readString(file);
            assert upgraded.startsWith("\uFEFF") && upgraded.endsWith(oldToml) && !upgraded.replace("\r\n", "").contains("\n");
            assert "openai".equals(KikoToml.read(file).get("provider"));
            var upgradedConfig = KikoAiConfig.load(file);
            assert upgradedConfig.apiKey().equals("fixture") && upgradedConfig.baseUrl().getHost().equals("proxy.example");
            assert upgradedConfig.contextWindows().equals(Map.of("first", 300000));
            KikoAiConfig.prepareForStartup(file);
            assert Files.readString(file).equals(upgraded);
            String custom = "provider = 'anthropic' # chosen\n";
            Files.writeString(file, custom);
            KikoAiConfig.prepareForStartup(file);
            assert Files.readString(file).equals(custom) && KikoAiConfig.load(file).provider().equals("anthropic");
            Files.writeString(file, "api_key = private-data");
            expectIOException("TOML", () -> KikoAiConfig.prepareForStartup(file));
            assert Files.readString(file).equals("api_key = private-data");

            // 从旧版 ai.properties 自动迁移（含驼峰键名兼容）
            String legacyContents = """
                apiKey=first-test-key
                default_model=first
                defaultModel=ignored
                models= other.v1,first,other.v1
                subagentModels=,other.v1
                compactThresholdTokens=250000
                historyTurns=0
                context_window_tokens.other.v1=300000
                quota_snapshot=snapshots/usage report.json
                """;
            Files.delete(file);
            Files.writeString(legacy, legacyContents);
            var first = KikoAiConfig.load(file);
            assert Files.readString(legacy).equals(legacyContents);
            assert first.models().equals(List.of("first", "other.v1")) && first.subagentModels().equals(List.of("", "other.v1"));
            assert first.historyTurns() == 0 && first.compactThresholdTokens() == 250000;
            assert first.contextWindows().equals(Map.of("other.v1", 300000));
            assert KikoSidebar.usage(75000, first, "other.v1").contains("25.0% 模型窗口");
            assert first.quotaSnapshot().equals(Path.of("snapshots", "usage report.json"));
            assert first.defaultModel().equals("first");
            assert !first.toString().contains(first.apiKey());

            String edited = """
                # 管理员自定义配置
                api_key = "second-test-key"
                default_model = "second"
                compactThresholdTokens = 100
                conversationIdleMinutes = 30
                max_tool_calls = 25
                task_timeout_seconds = 900
                models = [
                    "other.v1",
                ]
                """;
            Files.writeString(file, edited);
            var second = KikoAiConfig.load(file);
            assert second.models().equals(List.of("second", "other.v1")) && Files.readString(file).equals(edited);
            assert second.historyTurns() == 5 && second.defaultModel().equals("second");
            assert second.conversationIdleMinutes() == 30 && second.maxToolCalls() == 25;
            try (var tools = new KikoTools(memory, null, null, false)) {
                int[] summaryTriggered = {0};
                var priorHistory = new JsonArray();
                priorHistory.add(OpenAi.JSON.toJsonTree(Map.of("role", "user", "content", "旧问题")));
                priorHistory.add(OpenAi.JSON.toJsonTree(Map.of("role", "assistant", "content", "旧回答")));
                OpenAi.Transport mock = req -> {
                    var request = json(body(req));
                    String model = request.get("model").getAsString();
                    boolean old = model.equals("first");
                    assert req.headers().firstValue("Authorization").orElseThrow()
                        .equals("Bearer " + (old ? "first-test-key" : "second-test-key"));
                    assert !request.has("reasoning");
                    if (req.uri().getPath().endsWith("/input_tokens")) return response("{\"input_tokens\":100}");
                    if (!request.has("tools")) {
                        assert !old : "high threshold must not compact";
                        summaryTriggered[0]++;
                        return answer("旧对话摘要");
                    }
                    assert request.get("instructions").getAsString().contains("本轮实际使用的模型 ID 为 " + OpenAi.JSON.toJson(model) + "，玩家询问时如实回答。");
                    return answer("完成");
                };
                assert KikoAgent.run("查仓库", first.defaultModel(), first, tools, mock, priorHistory, null, false).equals("完成");
                assert summaryTriggered[0] == 0;
                assert KikoAgent.run("查仓库", second.defaultModel(), second, tools, mock, priorHistory, null, false).equals("完成");
                assert summaryTriggered[0] == 1;
            }

            // 顶层配置类型与取值范围校验（同时覆盖旧版驼峰键与新版下划线键，确保不泄露 api_key）
            for (String invalid : List.of(
                    "compactThresholdTokens=0", "compactThresholdTokens=-1", "compactThresholdTokens=\"250k\"",
                    "compact_threshold_tokens=0", "compact_threshold_tokens=-1", "compact_threshold_tokens=\"250k\"",
                    "conversationIdleMinutes=0", "conversationIdleMinutes=1.5",
                    "conversation_idle_minutes=0", "conversation_idle_minutes=1.5",
                    "historyTurns=-1", "historyTurns=51", "historyTurns=1.5",
                    "history_turns=-1", "history_turns=51", "history_turns=1.5",
                    "max_output_tokens=-1", "max_output_tokens=15", "max_output_tokens=1.5",
                    "max_tool_calls=-1", "max_tool_calls=5001", "max_tool_calls=1.5",
                    "max_workers=-1", "max_workers=17", "max_workers=1.5",
                    "models=\"other,first\"", "subagentModels=[\"other\", 2]", "subagent_models=[\"other\", 2]",
                    "context_window_tokens=12",
                    "reasoning_effort=\"typo\"", "quota_snapshot=\"broken\\u0000path\"", "base_url=\"\"", "base_url=\"/relative\"",
                    "base_url=\"file:///tmp\"", "base_url=\"https://test-secret@localhost/v1\"", "base_url=\"https://localhost:70000\"",
                    "base_url=\"https://localhost/v1?key=test-secret\"", "base_url=\"https://localhost/v1#fragment\"",
                    "proxy=\"socks5://127.0.0.1:1080\"", "proxy=\"http://test-secret@127.0.0.1:7890\"",
                    "proxy=\"http://127.0.0.1:70000\"", "proxy=\"http://127.0.0.1\"",
                    "proxy=\"http://127.0.0.1:7890?key=test-secret\"", "proxy=\"ftp://127.0.0.1:7890\"")) {
                String content = "api_key=\"test-secret\"\n" + invalid;
                Files.writeString(file, content);
                try { KikoAiConfig.load(file); throw new AssertionError("invalid setting accepted: " + invalid); }
                catch (IOException expected) {
                    assert expected.getMessage().contains(invalid.split("=")[0]) && !expected.getMessage().contains("test-secret");
                }
                assert Files.readString(file).equals(content);
            }
            Files.writeString(file, "api_key = private-data");
            expectIOException("TOML", () -> KikoAiConfig.load(file));
            assert Files.readString(file).equals("api_key = private-data");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(legacy);
            Files.deleteIfExists(file.getParent());
            Files.deleteIfExists(dir.resolve("config"));
        }
    }

    private static void checkMultiProviderProfilesAndSnakeCase(Path dir) throws Exception {
        Path file = dir.resolve("profiles-test.toml");
        try {
            // 1. 验证 snake_case 与 legacy camelCase 在等价配置下解析结果完全一致
            Files.writeString(file, """
                api_key = "same-key"
                default_model = "gpt-5"
                compact_threshold_tokens = 128000
                history_turns = 12
                conversation_idle_minutes = 25
                subagent_models = ["gpt-5-mini", ""]
                """);
            var snakeCfg = KikoAiConfig.load(file);

            Files.writeString(file, """
                api_key = "same-key"
                default_model = "gpt-5"
                compactThresholdTokens = 128000
                historyTurns = 12
                conversationIdleMinutes = 25
                subagentModels = ["gpt-5-mini", ""]
                """);
            var camelCfg = KikoAiConfig.load(file);
            assert snakeCfg.equals(camelCfg);
            assert snakeCfg.compactThresholdTokens() == 128000 && snakeCfg.historyTurns() == 12
                && snakeCfg.conversationIdleMinutes() == 25
                && snakeCfg.subagentModels().equals(List.of("gpt-5-mini", ""));

            // 2. 多供应商配置组切换、供应商字段完全隔离、全局阈值继承与组内覆盖
            String multiProfileBase = """
                base_url = "https://api.openai.com/v1/"
                api_key = "root-openai-key"
                default_model = "gpt-root"
                models = ["gpt-root", "gpt-root-pro"]
                subagent_models = ["gpt-root-mini"]
                proxy = "127.0.0.1:7890"
                compact_threshold_tokens = 150000
                history_turns = 9
                max_workers = 6
                web_search = false

                [context_window_tokens]
                "gpt-root" = 128000
                "claude-sonnet-4-5" = 200000
                "gemini-2.5-pro" = 1048576

                [openai_grp]
                provider = "openai"
                base_url = "https://gateway.example/v1"
                api_key = "oai-grp-key"
                default_model = "gpt-6-luna"
                models = ["gpt-6-luna", "gpt-6.2-sol"]

                [claude_grp]
                provider = "anthropic"
                api_key = "ant-key"
                default_model = "claude-sonnet-4-5"

                [claude_grp.context_window_tokens]
                "claude-sonnet-4-5" = 500000

                [gemini_grp]
                provider = "gemini"
                api_key = "gem-key"
                default_model = "gemini-2.5-pro"
                models = ["gemini-2.5-pro", "gemini-3.1-pro-preview"]
                subagent_models = ["gemini-2.5-flash"]
                proxy = "direct"
                compact_threshold_tokens = 240000
                history_turns = 15
                max_workers = 2
                web_search = true

                [profiles.nested_grp]
                provider = "openai"
                base_url = "http://127.0.0.1:11434/v1"
                api_key = "local-key"
                default_model = "qwen3-coder"
                """;

            // 切换至 claude_grp：不继承顶层 OpenAI base_url / models / subagent_models，自动使用 Anthropic 官方地址，同时继承顶层全局项并应用组内窗口覆盖
            Files.writeString(file, "active_profile = \"claude_grp\"\n" + multiProfileBase);
            KikoAiConfig.prepareForStartup(file); // 含 active_profile 的文件不应被强行插入顶层 provider
            assert Files.readString(file).startsWith("active_profile = \"claude_grp\"\n");
            var claudeCfg = KikoAiConfig.load(file);
            assert claudeCfg.activeProfile().equals("claude_grp");
            assert claudeCfg.profiles().size() == 4
                && Set.copyOf(claudeCfg.profiles()).equals(Set.of("openai_grp", "claude_grp", "gemini_grp", "nested_grp"));
            assert claudeCfg.provider().equals("anthropic");
            assert claudeCfg.baseUrl().equals(Anthropic.DEFAULT_BASE_URL);
            assert claudeCfg.apiKey().equals("ant-key");
            assert claudeCfg.defaultModel().equals("claude-sonnet-4-5");
            assert claudeCfg.models().equals(List.of("claude-sonnet-4-5"));
            assert claudeCfg.subagentModels().isEmpty();
            assert claudeCfg.proxy().equals("http://127.0.0.1:7890");
            assert claudeCfg.compactThresholdTokens() == 150000 && claudeCfg.historyTurns() == 9
                && claudeCfg.maxWorkers() == 6 && !claudeCfg.webSearch();
            assert claudeCfg.contextWindows().equals(Map.of("claude-sonnet-4-5", 500000));
            assert claudeCfg.toString().contains("profile=claude_grp") && !claudeCfg.toString().contains("ant-key");

            // 验证 /kiko model 面板展示当前启用配置组与可选配置组列表
            String modelPanel = KikoMessages.modelPanel(claudeCfg, null).getString();
            assert modelPanel.contains("当前配置组：claude_grp")
                && modelPanel.contains("openai_grp")
                && modelPanel.contains("gemini_grp")
                && modelPanel.contains("nested_grp")
                && modelPanel.contains("claude-sonnet-4-5") : modelPanel;

            // 通过 profile 别名切换至 gemini_grp：验证组内覆盖全局阈值、代理及继承顶层 context_window_tokens
            Files.writeString(file, "profile = \"gemini_grp\"\n" + multiProfileBase);
            var geminiCfg = KikoAiConfig.load(file);
            assert geminiCfg.activeProfile().equals("gemini_grp");
            assert geminiCfg.provider().equals("gemini");
            assert geminiCfg.baseUrl().equals(Gemini.DEFAULT_BASE_URL);
            assert geminiCfg.apiKey().equals("gem-key");
            assert geminiCfg.models().equals(List.of("gemini-2.5-pro", "gemini-3.1-pro-preview"));
            assert geminiCfg.subagentModels().equals(List.of("gemini-2.5-flash"));
            assert geminiCfg.proxy().equals("direct");
            assert geminiCfg.compactThresholdTokens() == 240000 && geminiCfg.historyTurns() == 15
                && geminiCfg.maxWorkers() == 2 && geminiCfg.webSearch();
            assert geminiCfg.contextWindows().equals(Map.of("gemini-2.5-pro", 1048576));

            // 切换至 [profiles.nested_grp] 嵌套配置组
            Files.writeString(file, "active_profile = \"nested_grp\"\n" + multiProfileBase);
            var nestedCfg = KikoAiConfig.load(file);
            assert nestedCfg.activeProfile().equals("nested_grp")
                && nestedCfg.baseUrl().equals(URI.create("http://127.0.0.1:11434/v1/"))
                && nestedCfg.defaultModel().equals("qwen3-coder");

            // 3. 错误处理：不存在的配置组、active_profile 与 profile 冲突、保留表名、组内非法配置项定位且不泄露密钥、组内缺失凭据提示
            Files.writeString(file, "active_profile = \"nonexistent\"\n" + multiProfileBase);
            expectIOException("nonexistent", () -> KikoAiConfig.load(file));

            Files.writeString(file, "active_profile = \"openai_grp\"\nprofile = \"claude_grp\"\n" + multiProfileBase);
            expectIOException("active_profile", () -> KikoAiConfig.load(file));

            Files.writeString(file, "active_profile = \"context_window_tokens\"\n" + multiProfileBase);
            expectIOException("context_window_tokens", () -> KikoAiConfig.load(file));

            Files.writeString(file, """
                active_profile = "claude_grp"
                [claude_grp]
                provider = "anthropic"
                api_key = "secret-ant-profile-key"
                default_model = "claude-sonnet-4-5"
                max_workers = 99
                """);
            try {
                KikoAiConfig.load(file);
                throw new AssertionError("invalid group max_workers accepted");
            } catch (IOException expected) {
                assert expected.getMessage().contains("claude_grp.max_workers")
                    && !expected.getMessage().contains("secret-ant-profile-key") : expected.getMessage();
            }

            Files.writeString(file, """
                active_profile = "claude_grp"
                [claude_grp]
                provider = "anthropic"
                """);
            var missingCredCfg = KikoAiConfig.load(file);
            expectIOException("[claude_grp]", missingCredCfg::requireCredentials);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkLocations(Path memory, Path quota) throws Exception {
        Files.writeString(quota, """
            {"projectId":"internal","startTime":"2026-11-01T00:00:00Z","endTime":"2026-11-20T00:00:00Z",
            "completions":{"requests":1},"costs":{"usd":"0.02"}}
            """);
        String location = """
            {"name":"木材箱","kind":"chest","dimension":"minecraft:overworld","x":1,"y":65,"z":-2}
            """;
        var quotaConfig = new KikoAiConfig("openai", OpenAi.DEFAULT_BASE_URL, "", "", "", 4096, KikoAgent.MAX_TOOL_CALLS,
            List.of(), List.of(), 1000, 5, 10, Map.of(), quota, "", "", false, false);
        try (KikoTools tools = new KikoTools(memory, quotaConfig, (name, input) -> {
            assert name.equals("syncmatica_placements") && input.isEmpty();
            return json(PLACEMENTS);
        })) {
            assert result(tools.call("find_schematics", "{\"query\":\"iron\",\"offset\":0}")).get("total").getAsInt() == 1;
            var old = result(tools.call("find_schematics", "{\"query\":\"old\",\"offset\":0}"));
            assert old.get("total").getAsInt() == 1 && old.get("skipped").getAsInt() == 1;
            var legacy = old.getAsJsonArray("placements").get(0).getAsJsonObject();
            assert legacy.get("name").getAsString().equals("old.litematic") && legacy.get("owner").isJsonNull();
            assert result(tools.call("remember_location", location.replace("65", "65.5"))).has("error");
            assert result(tools.call("remember_location", location)).getAsJsonObject("saved").equals(json(location));
            assert result(tools.call("read_api_usage", "{}")).getAsJsonObject("costs").get("usd").getAsString().equals("0.02");
            assert !result(tools.call("read_api_usage", "{}")).has("projectId");
        }
        var chestJob = new KikoJob<>("player-b", "查库存", null);
        try (KikoTools tools = new KikoTools(memory, null, (name, input) -> {
            assert name.equals("read_chest") && input.equals(json(location));
            assert chestJob.progress().equals("正在核对「木材箱」库存");
            return Map.of("items", Map.of("minecraft:oak_log", 28));
        })) {
            assert result(tools.call("get_location", "{\"name\":\"木材箱\"}")).getAsJsonObject("location").equals(json(location));
            assert result(tools.call("read_chest", "{\"name\":\"木材箱\"}", chestJob)).getAsJsonObject("items").get("minecraft:oak_log").getAsInt() == 28;
            assert result(tools.call("forget_location", "{\"name\":\"木材箱\"}")).get("removed").getAsBoolean();
            assert result(tools.call("get_location", "{\"name\":\"木材箱\"}")).get("location").isJsonNull();
            assert result(tools.call("list_locations", "{}")).getAsJsonArray("locations").isEmpty();
        }
    }

    private static void checkQuota(Path dir) throws Exception {
        String spendLimit = """
            {"object":"project.spend_limit","threshold_amount":1000,"currency":"USD","interval":"month",
             "enforcement":{"status":"enforcing"}}
            """;
        OpenAi.Transport transport = request -> {
            assert "https".equals(request.uri().getScheme()) && "api.openai.com".equals(request.uri().getHost());
            assert request.headers().firstValue("Authorization").orElseThrow().equals("Bearer admin-key");
            assert request.method().equals("GET");
            if (request.uri().getPath().equals("/v1/organization/projects/proj_test/spend_limit")) return response(spendLimit);
            String query = request.uri().getRawQuery();
            assert query.contains("project_ids%5B%5D=proj_test") && query.contains("group_by%5B%5D=project_id");
            if (request.uri().getPath().endsWith("/usage/completions")) {
                assert query.contains("group_by%5B%5D=model") && query.contains("group_by%5B%5D=batch")
                    && query.contains("group_by%5B%5D=service_tier");
                return page("{\"project_id\":\"proj_test\",\"num_model_requests\":2,\"input_tokens\":300,\"output_tokens\":50}", null);
            }
            assert request.uri().getPath().endsWith("/organization/costs") && !query.contains("group_by%5B%5D=model");
            boolean next = query.contains("&page=a%2Bb");
            return page("{\"project_id\":\"proj_test\",\"amount\":{\"currency\":\"usd\",\"value\":" + (next ? "-0.03" : "0.22") + "}}",
                next ? null : "a+b");
        };
        JsonObject report = KikoQuota.read("proj_test", "admin-key", NOW, transport);
        assert report.getAsJsonObject("completions").get("inputTokens").getAsInt() == 300;
        assert report.getAsJsonObject("costs").get("usd").getAsString().equals("0.190000");
        assert report.get("startTime").getAsString().equals("2026-11-01T00:00:00Z");
        var limit = report.getAsJsonObject("projectSpendLimit");
        assert limit.get("monthlyLimitUsd").getAsString().equals("10.00");
        assert limit.get("remainingByReportedCostsUsd").getAsString().equals("9.810000");
        assert !report.has("estimatedCompletionCost");

        OpenAi.Transport emptyCosts = request -> {
            String resource = request.uri().getPath();
            if (resource.endsWith("/spend_limit")) return new OpenAi.Response(404, "private-data");
            if (resource.endsWith("/costs")) return page("", null);
            return page("""
                {"project_id":"proj_test","model":"gpt-6-luna-2026-09-22","service_tier":"default","batch":false,
                 "num_model_requests":2,"input_tokens":1000000,"input_cached_tokens":200000,"output_tokens":500000},
                {"project_id":"proj_test","model":"gpt-6.2-sol","service_tier":"fast","batch":false,
                 "num_model_requests":1,"input_tokens":100,"output_tokens":100},
                {"project_id":"proj_test","model":"unknown-model","num_model_requests":3,"input_tokens":10,"output_tokens":10}
                """, null);
        };
        var fallback = KikoQuota.read("proj_test", "admin-key", NOW, emptyCosts);
        assert fallback.getAsJsonObject("costs").isEmpty() && fallback.getAsJsonObject("completions").get("requests").getAsInt() == 6;
        var estimate = fallback.getAsJsonObject("estimatedCompletionCost");
        assert estimate.get("usd").getAsString().equals("0.332000");
        assert estimate.get("pricedRequests").getAsInt() == 2 && estimate.get("unpricedRequests").getAsInt() == 4;
        assert fallback.getAsJsonObject("projectSpendLimit").get("httpStatus").getAsInt() == 404;
        assert fallback.getAsJsonObject("projectSpendLimit").get("status").getAsString().equals("unavailable");
        assert !fallback.toString().contains("private-data") && !fallback.toString().contains("remainingByReportedCostsUsd");
        var withoutLimit = KikoQuota.read("proj_test", "admin-key", NOW, request ->
            request.uri().getPath().endsWith("/spend_limit")
                ? new OpenAi.Response(404, "{\"error\":{\"message\":\"No project spend limit is configured.\"}}")
                : emptyCosts.send(request));
        assert withoutLimit.getAsJsonObject("projectSpendLimit").get("status").getAsString().equals("not_configured");
        assert withoutLimit.getAsJsonObject("estimatedCompletionCost").equals(estimate);
        expectIOException("项目归属", () -> KikoQuota.read("proj_test", "test", NOW, ignored -> page("{\"project_id\":\"proj_other\"}", null)));
        expectIOException("分页游标", () -> KikoQuota.read("proj_test", "test", NOW, ignored -> page("", "repeat")));
        expectIOException("HTTP 403", () -> KikoQuota.read("proj_test", "test", NOW, ignored -> new OpenAi.Response(403, "private-data")));

        Path configFile = dir.resolve("quota-test.toml");
        Path legacy = dir.resolve("ai.properties");
        try {
            Files.writeString(legacy, """
                base_url=http://127.0.0.1:8080/v1/
                openai_project_id=proj_test
                openai_admin_key=admin-key
                """);
            var config = KikoAiConfig.load(configFile);
            assert Files.readString(configFile).contains("[context_window_tokens]");
            var usage = KikoQuota.readConfigured(config, NOW, transport);
            var expected = report.deepCopy();
            expected.remove("projectId");
            assert usage.equals(expected) && !config.toString().contains("admin-key");
            Files.writeString(configFile, "openai_project_id = \"proj_test\"\n");
            expectIOException("openai_admin_key", () -> KikoQuota.readConfigured(KikoAiConfig.load(configFile), NOW,
                ignored -> { throw new AssertionError("Incomplete configuration sent an API request"); }));
        } finally {
            Files.deleteIfExists(configFile);
            Files.deleteIfExists(legacy);
        }
    }
}
