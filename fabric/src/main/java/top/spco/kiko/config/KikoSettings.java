package top.spco.kiko.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.core.concurrent.ConcurrentCommentedConfig;
import com.electronwill.nightconfig.core.io.WritingException;
import com.electronwill.nightconfig.toml.TomlFormat;
import fuzs.forgeconfigapiport.fabric.api.v5.ConfigRegistry;
import fuzs.forgeconfigapiport.fabric.api.v5.ModConfigEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraftforge.common.ForgeConfigSpec;
import net.neoforged.fml.config.IConfigSpec.ILoadedConfig;
import net.neoforged.fml.config.ModConfig;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/**
 * 麦泽服务、上下线策略、出生点与 Web 管理面板配置（{@code config/kiko/service.toml}）。
 */
public record KikoSettings(boolean enabled, Spawn spawn, Web web, EventSubscriptions events, boolean taskOnlyOnline) {
    private static final String FILE_NAME = "kiko/service.toml";
    public static final Path PATH = Path.of(FILE_NAME);
    public static final int DEFAULT_WEB_PORT = 9910;
    public static final ForgeConfigSpec SPEC = buildSpec();

    private static volatile ILoadedConfig loaded;
    private static volatile Runnable reloadListener;

    public KikoSettings {
        if (web == null) web = Web.DEFAULT;
        if (events == null) events = EventSubscriptions.DEFAULT;
    }

    public KikoSettings(boolean enabled, Spawn spawn, Web web, EventSubscriptions events) {
        this(enabled, spawn, web, events, false);
    }

    public KikoSettings(boolean enabled, Spawn spawn, Web web) {
        this(enabled, spawn, web, EventSubscriptions.DEFAULT);
    }

    public KikoSettings(boolean enabled, Spawn spawn) {
        this(enabled, spawn, Web.DEFAULT);
    }

    /** 修改服务开关时保留管理员配置的上下线方式。 */
    public KikoSettings withEnabled(boolean value) {
        return new KikoSettings(value, spawn, web, events, taskOnlyOnline);
    }

    /** 修改出生点时保留其余服务设置。 */
    public KikoSettings withSpawn(Spawn point) {
        return new KikoSettings(enabled, point, web, events, taskOnlyOnline);
    }

    /** 单独保存世界事件订阅。 */
    public KikoSettings withEvents(EventSubscriptions subscriptions) {
        return new KikoSettings(enabled, spawn, web, subscriptions, taskOnlyOnline);
    }

    /**
     * 麦泽上线与死亡重生时使用的世界坐标与朝向。
     */
    public record Spawn(String dimension, double x, double y, double z, float yaw, float pitch) {
        public Spawn {
            if (dimension == null || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                throw new IllegalArgumentException("出生点格式无效。");
            }
        }
    }

    /**
     * Web 管理面板监听开关、网卡地址、端口与固定访问密钥配置。
     */
    public record Web(boolean enabled, String host, int port, String adminToken) {
        public static final Web DEFAULT = new Web(true, "0.0.0.0", DEFAULT_WEB_PORT, "");

        public Web {
            if (host == null || host.isBlank()) throw new IllegalArgumentException("网页监听地址不能为空。");
            host = host.strip();
            if (port < 0 || port > 65535) throw new IllegalArgumentException("网页监听端口必须在 0 到 65535 之间。");
            adminToken = adminToken == null ? "" : adminToken.strip();
            if (!validTokenValue(adminToken)) {
                throw new IllegalArgumentException("网页管理密钥须留空，或设为至少 16 位可见 ASCII 字符。");
            }
        }

        public static boolean validTokenValue(Object value) {
            if (!(value instanceof String text)) return false;
            String trimmed = text.strip();
            if (trimmed.isEmpty()) return true;
            return trimmed.length() >= 16 && trimmed.length() <= 256
                && trimmed.chars().allMatch(c -> c >= 33 && c <= 126);
        }

        @Override
        public String toString() {
            return "Web[enabled=" + enabled + ", host=" + host + ", port=" + port
                + ", adminToken=" + (adminToken.isEmpty() ? "empty" : "hidden") + "]";
        }
    }

    public static void onReload(Runnable listener) {
        reloadListener = listener;
    }

    private static ForgeConfigSpec buildSpec() {
        var builder = new ForgeConfigSpec.Builder();
        builder.comment("设为 true 时自动启用 Kiko。网页保存和 /kiko start、/kiko stop 都会更新此项。")
            .define("enabled", false);
        builder.comment("设为 true 时，仅在任务执行期间让麦泽实体上线。空闲时服务仍能接收消息和调度任务。")
            .define("task_only_online", false);
        builder.comment("麦泽本体受到实体攻击并实际受伤时通知麦泽。可用 /kiko events attack on|off 修改。")
            .define("event_attack", EventSubscriptions.DEFAULT.attack());
        builder.comment("饥饿度通知模式。any 每次下降，below 降至阈值以下，off 关闭。")
            .define("event_hunger", EventSubscriptions.DEFAULT.hunger(),
                value -> "any".equals(value) || "below".equals(value) || "off".equals(value));
        builder.comment("below 模式的 foodLevel 阈值，范围 1 到 20。恢复到阈值后才会再次触发。")
            .defineInRange("event_hunger_threshold", EventSubscriptions.DEFAULT.threshold(), 1, 20);
        builder.comment("被攻击时禁用的工具 ID 列表，空列表默认全部开放。示例 [\"execute_command\", \"dispatch_workers\"]。")
            .defineListAllowEmpty("event_attack_disabled_tools", List.<String>of(), KikoSettings::validToolName);
        builder.comment("饥饿事件禁用的工具 ID 列表，空列表默认全部开放。示例 [\"send_public_chat\"]。")
            .defineListAllowEmpty("event_hunger_disabled_tools", List.<String>of(), KikoSettings::validToolName);
        builder.comment("Kiko 上线和复活使用的维度 ID，例如 minecraft:overworld。留空使用世界出生点，填写时须同时设置下面五项，也可用 /kiko spawnpoint 自动填写。")
            .define("dimension", "");
        // 出生点五项参数未全部填齐时保持 NaN，避免读取不完整的坐标。
        builder.comment("出生点的 X 坐标，可以填小数。nan 表示尚未设置。").define("x", Double.NaN, Number.class::isInstance);
        builder.comment("出生点的 Y 坐标，也就是高度，可以填小数。nan 表示尚未设置。").define("y", Double.NaN, Number.class::isInstance);
        builder.comment("出生点的 Z 坐标，可以填小数。nan 表示尚未设置。").define("z", Double.NaN, Number.class::isInstance);
        builder.comment("出生时的水平朝向，单位为度。nan 表示尚未设置。").define("yaw", Double.NaN, Number.class::isInstance);
        builder.comment("出生时的抬头或低头角度，单位为度。nan 表示尚未设置。").define("pitch", Double.NaN, Number.class::isInstance);
        builder.comment("设为 true 时运行管理员网页管理面板，默认开启。关闭后可在本文件重新启用。")
            .define("web_enabled", true);
        builder.comment("网页管理面板监听的网卡地址，默认 0.0.0.0。修改后自动重新监听。")
            .define("web_host", "0.0.0.0", value -> value instanceof String host && !host.isBlank());
        builder.comment("网页管理面板监听的 TCP 端口，范围为 1 到 65535，默认 9910。修改后自动重新监听。")
            .defineInRange("web_port", DEFAULT_WEB_PORT, 1, 65535);
        builder.comment("可选的网页管理面板固定访问密钥。留空时仅允许通过管理员命令 /kiko web 生成一次性登录码登录；填写时须为至少 16 位可见 ASCII 字符。")
            .define("web_admin_token", "", Web::validTokenValue);
        return builder.build();
    }

    public static void register(String modId) throws IOException {
        migrate(FabricLoader.getInstance().getConfigDir().resolve(PATH));
        ModConfigEvents.loading(modId).register(KikoSettings::configChanged);
        ModConfigEvents.reloading(modId).register(KikoSettings::configChanged);
        ConfigRegistry.INSTANCE.register(modId, ModConfig.Type.COMMON, SPEC, FILE_NAME);
    }

    private static void configChanged(ModConfig config) {
        if (FILE_NAME.equals(config.getFileName())) {
            loaded = config.getLoadedConfig();
            Runnable listener = reloadListener;
            if (listener != null) listener.run();
        }
    }

    public static void migrate(Path path) throws IOException {
        if (!Files.notExists(path)) return;
        Path legacy = path.resolveSibling("service.properties");
        if (Files.notExists(legacy)) return;
        var values = TomlFormat.instance().createConfig();
        SPEC.correct(values);
        readLegacy(legacy).writeValues(values);
        try {
            KikoToml.writeNew(path, KikoToml.format(values));
        } catch (FileAlreadyExistsException _) {
            // 其他进程已先行写入新配置文件。
        }
    }

    public static KikoSettings load() throws IOException {
        var data = requireLoaded();
        try {
            return ((ConcurrentCommentedConfig) data.config()).bulkRead(KikoSettings::readValues);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("麦泽配置无效，请检查 " + PATH, invalid);
        }
    }

    public static KikoSettings readValues(UnmodifiableConfig values) {
        boolean enabled = Boolean.TRUE.equals(values.get("enabled"));
        String dimension = values.getOrElse("dimension", "");
        Spawn spawn = dimension.isEmpty() ? null : new Spawn(
            dimension,
            coordinate(values, "x"),
            coordinate(values, "y"),
            coordinate(values, "z"),
            (float) coordinate(values, "yaw"),
            (float) coordinate(values, "pitch")
        );
        boolean webEnabled = Boolean.TRUE.equals(values.getOrElse("web_enabled", true));
        String webHost = values.getOrElse("web_host", "0.0.0.0");
        int webPort = integer(values, "web_port", DEFAULT_WEB_PORT);
        String webToken = values.getOrElse("web_admin_token", "");
        if (webPort < 1 || webPort > 65535) {
            throw new IllegalArgumentException("网页监听端口必须在 1 到 65535 之间。");
        }
        var defaults = EventSubscriptions.DEFAULT;
        var events = new EventSubscriptions(values.getOrElse("event_attack", defaults.attack()),
            values.getOrElse("event_hunger", defaults.hunger()),
            integer(values, "event_hunger_threshold", defaults.threshold()),
            disabledTools(values, "event_attack_disabled_tools"), disabledTools(values, "event_hunger_disabled_tools"));
        return new KikoSettings(enabled, spawn, new Web(webEnabled, webHost, webPort, webToken), events,
            values.getOrElse("task_only_online", false));
    }

    public void save() throws IOException {
        var data = requireLoaded();
        var values = (ConcurrentCommentedConfig) data.config();
        CommentedConfig previous = values.bulkCommentedUpdate(config -> {
            var copy = CommentedConfig.copy(config);
            writeValues(config);
            return copy;
        });
        try {
            data.save();
        } catch (WritingException failure) {
            values.bulkCommentedUpdate(config -> { config.putAll(previous); });
            throw new IOException("无法写入 " + PATH, failure);
        }
    }

    public void writeValues(CommentedConfig values) {
        values.set("enabled", enabled);
        values.set("task_only_online", taskOnlyOnline);
        values.set("event_attack", events.attack());
        values.set("event_hunger", events.hunger());
        values.set("event_hunger_threshold", events.threshold());
        values.set("event_attack_disabled_tools", events.attackDisabledTools());
        values.set("event_hunger_disabled_tools", events.hungerDisabledTools());
        values.set("dimension", spawn == null ? "" : spawn.dimension());
        values.set("x", spawn == null ? Double.NaN : spawn.x());
        values.set("y", spawn == null ? Double.NaN : spawn.y());
        values.set("z", spawn == null ? Double.NaN : spawn.z());
        values.set("yaw", spawn == null ? Double.NaN : spawn.yaw());
        values.set("pitch", spawn == null ? Double.NaN : spawn.pitch());
        values.set("web_enabled", web.enabled());
        values.set("web_host", web.host());
        values.set("web_port", web.port());
        values.set("web_admin_token", web.adminToken());
    }

    private static boolean validToolName(Object value) {
        return value instanceof String name && !name.isBlank();
    }

    private static List<String> disabledTools(UnmodifiableConfig values, String key) {
        Object raw = values.getOrElse(key, List.of());
        if (!(raw instanceof List<?> list) || !list.stream().allMatch(KikoSettings::validToolName))
            throw new IllegalArgumentException(key + " 应为工具名称字符串列表。");
        return list.stream().map(String.class::cast).toList();
    }

    private static int integer(UnmodifiableConfig values, String key, int fallback) {
        Object raw = values.getOrElse(key, fallback);
        if (raw instanceof Integer n) return n;
        if (raw instanceof Long n && n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE) return n.intValue();
        throw new IllegalArgumentException(key + " 必须为整数。");
    }

    private static double coordinate(UnmodifiableConfig values, String name) {
        if (values.get(name) instanceof Number coordinate) return coordinate.doubleValue();
        throw new IllegalArgumentException("出生点的 " + name + " 必须为数字。");
    }

    private static KikoSettings readLegacy(Path path) throws IOException {
        var props = new Properties();
        try (var input = Files.newInputStream(path)) {
            props.load(input);
            boolean enabled = switch (props.getProperty("enabled", "")) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException("缺少有效的启停状态。");
            };
            if (!props.containsKey("dimension")) {
                return new KikoSettings(enabled, null);
            }
            return new KikoSettings(enabled, new Spawn(
                props.getProperty("dimension"),
                Double.parseDouble(props.getProperty("x", "")),
                Double.parseDouble(props.getProperty("y", "")),
                Double.parseDouble(props.getProperty("z", "")),
                Float.parseFloat(props.getProperty("yaw", "")),
                Float.parseFloat(props.getProperty("pitch", ""))
            ));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("麦泽配置无效，请检查 " + path, invalid);
        }
    }

    private static ILoadedConfig requireLoaded() throws IOException {
        var data = loaded;
        if (data == null) throw new IOException("尚未加载 " + PATH);
        return data;
    }
}
