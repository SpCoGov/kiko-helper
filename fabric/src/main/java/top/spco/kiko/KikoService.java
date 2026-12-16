package top.spco.kiko;

import top.spco.kiko.ai.KikoWorkers;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoSettings;
import top.spco.kiko.config.EventSubscriptions;
import top.spco.kiko.config.KikoStorage;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoConversations;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.web.KikoWebServer;
import top.spco.kiko.world.KikoBlockInteract;
import top.spco.kiko.world.KikoConsume;
import top.spco.kiko.world.KikoElytra;
import top.spco.kiko.world.KikoNavigator;
import top.spco.kiko.world.KikoVillagers;
import top.spco.kiko.world.KikoWorld;
import com.mojang.logging.LogUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 麦泽核心服务生命周期管理器。
 *
 * <p>负责加载与热重载 {@code service.toml}、维护 Kiko 实体在服存活与自动复活、联动 LuckPerms 权限与样式监听，
 * 以及启停内嵌 Web 管理面板并桥接服务端主线程状态查询。
 */
public final class KikoService {
    private static final Logger LOG = LogUtils.getLogger();
    private volatile KikoSettings settings;
    private CompletableFuture<Runnable> permissions;
    private CompletableFuture<Void> pendingPlayer;
    private long pendingSince;
    private int maintenanceTicks;
    private KikoPlayer.IdleState idlePlayer;
    private KikoSettings.Spawn activeSpawn;
    private Runnable activePermissionsRelease;
    private final List<AutoCloseable> lpSubscriptions = new ArrayList<>();
    private String lastSpawnError;
    private volatile KikoWebServer webServer;
    private KikoConversations conversations;
    private KikoSettings.Web appliedWeb;
    private CompletableFuture<Void> retiringWeb;
    private boolean appliedEnabled;
    private final KikoWebServer.UserCacheReader userCache = new KikoWebServer.UserCacheReader();

    public void prepareConfig(String modId) {
        try {
            KikoSettings.onReload(this::reloadSettingsIfOpen);
            KikoSettings.register(modId);
        } catch (IOException | RuntimeException failure) {
            LOG.error("无法注册麦泽服务配置 {}", KikoSettings.PATH, failure);
        }
    }

    private void reloadSettingsIfOpen() {
        var previous = settings;
        if (previous == null) return;
        try {
            var reloaded = KikoSettings.load();
            settings = reloaded;
            var srv = webServer;
            if (srv != null && (!reloaded.web().enabled()
                || !Objects.equals(previous.web().adminToken(), reloaded.web().adminToken()))) {
                srv.clearSessions();
            }
        } catch (IOException | RuntimeException failure) {
            LOG.warn("重新加载麦泽服务配置失败 {}", KikoSettings.PATH, failure);
        }
    }

    private KikoSettings latestSettings() {
        try {
            return KikoSettings.load();
        } catch (IOException | RuntimeException ignored) {
            return settings;
        }
    }

    public void open(MinecraftServer server, KikoConversations chats) {
        try {
            conversations = chats;
            settings = KikoSettings.load();
            appliedEnabled = settings.enabled();
            appliedWeb = settings.web();
            registerLuckPermsStyleWatcher(server);
            if (wantsPlayer()) maintain(server);
            if (settings.web().enabled()) startWeb(server, chats, settings.web());
        } catch (IOException invalid) {
            settings = null;
            LOG.error("无法加载麦泽服务配置 {}", KikoSettings.PATH, invalid);
        }
    }

    public boolean enabled() { return settings != null && settings.enabled(); }

    private boolean wantsPlayer() {
        var current = settings;
        return current != null && current.enabled()
            && (!current.taskOnlyOnline() || conversations.needsPlayer());
    }

    /** 在侧栏和 Web 面板区分正常待命、权限加载和异常掉线。 */
    public String status(MinecraftServer server) {
        if (enabled() && !wantsPlayer() && KikoPlayer.online(server) == null) return "待命（按需上线）";
        return KikoConversations.serviceStatus(server, enabled());
    }

    /**
     * 在服务器线程为已经接到的任务请求实体。并发任务共享同一次权限加载，调用者不得阻塞服务器线程。
     *
     * @param server 当前专用服务器
     * @return 实体已上线且存活时完成的通知，停用服务或生成失败时以异常结束
     */
    public CompletableFuture<Void> requestPlayer(MinecraftServer server) {
        if (!enabled()) return CompletableFuture.failedFuture(new IOException("麦泽服务已停用。"));
        if (ready(server)) return CompletableFuture.completedFuture(null);
        if (pendingPlayer != null) return pendingPlayer;
        var future = new CompletableFuture<Void>();
        pendingPlayer = future;
        pendingSince = System.nanoTime();
        maintain(server);
        return future;
    }

    private static boolean ready(MinecraftServer server) {
        var player = KikoPlayer.online(server);
        return player != null && player.hasSession() && player.isAlive();
    }

    private void finishPlayerRequest(Throwable failure) {
        var future = pendingPlayer;
        pendingPlayer = null;
        if (future == null) return;
        if (failure == null) future.complete(null);
        else future.completeExceptionally(failure);
    }

    public EventSubscriptions subscriptions() {
        return settings.events();
    }

    public EventSubscriptions configureEvents(String action, int threshold) throws IOException {
        if (settings == null) throw new IOException("麦泽服务配置尚未就绪，请检查服务端日志。");
        var current = latestSettings();
        var next = current.events().update(action, threshold);
        if (!next.equals(current.events()))
            save(current.withEvents(next));
        return next;
    }

    private boolean ensurePlayer(MinecraftServer server, boolean respawnNow) throws IOException {
        var player = KikoPlayer.online(server);
        if (player != null) {
            if (player.hasSession()) {
                if (player.readyToRespawn() || (respawnNow && player.isDeadOrDying())) {
                    player.respawn(server, spawnPoint(server));
                    activeSpawn = settings.spawn();
                    var respawned = KikoPlayer.online(server);
                    if (respawned != null && respawned.hasSession()) respawned.refreshExternalDisplayStyle();
                }
                return true;
            }
            player.leave();
            releaseActivePermissions();
        }
        Runnable release = null;
        if (permissions != null) {
            if (!permissions.isDone()) return false;
            var loaded = permissions;
            permissions = null;
            release = loaded.join();
        }
        boolean spawnedOk = false;
        try {
            KikoPlayer.checkAvailable(server);
            if (release == null && activePermissionsRelease == null && FabricLoader.getInstance().isModLoaded("luckperms")) {
                permissions = LpBridge.saveAndLoadMainKiko();
                return false;
            }
            KikoPlayer.spawn(server, loginPoint(server));
            activeSpawn = settings.spawn();
            idlePlayer = null;
            if (release != null) {
                releaseActivePermissions();
                activePermissionsRelease = release;
                release = null;
            }
            spawnedOk = true;
            return true;
        } finally {
            if (!spawnedOk && release != null) release.run();
        }
    }

    /** 仅限服务器线程。出生点变化或重新上线后不再提供旧位置和背包。 */
    public KikoPlayer.IdleState idlePlayer() {
        return enabled() && Objects.equals(activeSpawn, settings.spawn()) ? idlePlayer : null;
    }

    private KikoSettings.Spawn loginPoint(MinecraftServer server) {
        var previous = idlePlayer();
        if (previous != null) {
            var point = previous.location();
            try {
                var level = KikoPlayer.validateSpawnLevel(server, point);
                if (level.getWorldBorder().isWithinBounds(BlockPos.containing(point.x(), point.y(), point.z())))
                    return point;
            } catch (IOException ignored) {
                // 待命期间维度可能被移除，此时使用最新的出生点。
            }
        }
        return spawnPoint(server);
    }

    private KikoSettings.Spawn spawnPoint(MinecraftServer server) {
        KikoSettings.Spawn point = settings.spawn();
        if (point != null) return point;
        var spawn = server.getRespawnData();
        var pos = Vec3.atBottomCenterOf(spawn.pos());
        return new KikoSettings.Spawn(spawn.dimension().identifier().toString(), pos.x, pos.y, pos.z,
            spawn.yaw(), spawn.pitch());
    }

    public void tick(MinecraftServer server) {
        var current = settings;
        if (current != null && conversations != null) {
            reconcileWeb(server, current.web());
            if (appliedEnabled != current.enabled()) {
                appliedEnabled = current.enabled();
                if (!appliedEnabled) {
                    conversations.cancelAll();
                    stopFakePlayer(server);
                }
            }
        }
        if (!enabled()) {
            if (KikoPlayer.online(server) != null || !KikoPlayer.onlineWorkers(server).isEmpty()) {
                stopFakePlayer(server);
            }
            return;
        }
        if (!wantsPlayer()) return;
        var player = KikoPlayer.online(server);
        if (pendingPlayer != null && ready(server)) finishPlayerRequest(null);
        if (pendingPlayer != null && System.nanoTime() - pendingSince >= TimeUnit.SECONDS.toNanos(30)) {
            finishPlayerRequest(new IOException("等待麦泽上线超时，请检查服务器日志。"));
        }
        if ((player == null && permissions == null && lastSpawnError == null)
            || (permissions != null && permissions.isDone())
            || (lastSpawnError == null && player != null && player.hasSession() && player.readyToRespawn())
            || ++maintenanceTicks >= 100) {
            maintain(server);
        }
    }

    /** 等会话、移动租约、后台步骤和待发公屏消息都结算后再下线，保留服务和任务库。 */
    void releaseIdlePlayer(MinecraftServer server) {
        if (!enabled() || wantsPlayer()) return;
        if (pendingPlayer != null || permissions != null || activePermissionsRelease != null
            || lastSpawnError != null || KikoPlayer.online(server) != null || !KikoPlayer.onlineWorkers(server).isEmpty()) {
            removePlayers(server, true);
        }
    }

    private void maintain(MinecraftServer server) {
        if (!enabled()) return;
        maintenanceTicks = 0;
        try {
            if (ensurePlayer(server, false)) {
                lastSpawnError = null;
                if (pendingPlayer != null && ready(server)) finishPlayerRequest(null);
            }
        } catch (IOException | RuntimeException failure) {
            String reason = failure.toString();
            if (!reason.equals(lastSpawnError)) LOG.error("无法生成 Kiko，将重试", failure);
            lastSpawnError = reason;
            finishPlayerRequest(failure);
        }
    }

    public void close(MinecraftServer server) {
        closeLuckPermsStyleWatcher();
        stopWeb();
        stopFakePlayer(server);
        conversations = null;
        settings = null;
        appliedWeb = null;
    }

    private void stopFakePlayer(MinecraftServer server) {
        idlePlayer = null;
        removePlayers(server, false);
    }

    private void removePlayers(MinecraftServer server, boolean idle) {
        if (pendingPlayer != null) finishPlayerRequest(new IOException("麦泽已下线。"));
        KikoConsume.close();
        KikoElytra.close();
        KikoVillagers.close();
        KikoBlockInteract.close();
        KikoNavigator.close();
        if (permissions != null) {
            permissions.thenAccept(Runnable::run);
            permissions = null;
        }
        KikoWorkers.evacuateAllOnlineWorkers(server);
        var player = KikoPlayer.online(server);
        if (player != null) {
            if (idle && player.isAlive() && player.hasSession()) {
                player.aura().restore();
                idlePlayer = player.idleState();
            }
            player.leave(idle ? "麦泽空闲，按需下线" : "麦泽服务已停止");
        }
        releaseActivePermissions();
        lastSpawnError = null;
    }

    private void releaseActivePermissions() {
        var release = activePermissionsRelease;
        activePermissionsRelease = null;
        if (release != null) {
            try { release.run(); } catch (RuntimeException ignored) {}
        }
    }

    public static boolean shouldRefreshForUserRecalculate(UUID userId) {
        return KikoPlayer.ID.equals(userId);
    }

    private void registerLuckPermsStyleWatcher(MinecraftServer server) {
        closeLuckPermsStyleWatcher();
        if (!FabricLoader.getInstance().isModLoaded("luckperms")) return;
        try {
            var refreshPending = new AtomicBoolean(false);
            Runnable scheduleRefresh = () -> {
                if (!refreshPending.compareAndSet(false, true)) return;
                server.execute(() -> {
                    refreshPending.set(false);
                    if (server.isStopped() || !enabled()) return;
                    var main = KikoPlayer.online(server);
                    if (main != null && main.hasSession()) main.refreshExternalDisplayStyle();
                    KikoWorkers.syncOnlineWorkerGroups(server);
                    for (KikoPlayer worker : KikoPlayer.onlineWorkers(server)) {
                        if (worker.hasSession()) worker.refreshExternalDisplayStyle();
                    }
                });
            };
            lpSubscriptions.addAll(LpBridge.subscribeRecalculations(scheduleRefresh));
        } catch (Throwable ignored) {
        }
    }

    private void closeLuckPermsStyleWatcher() {
        for (AutoCloseable sub : lpSubscriptions) {
            try { sub.close(); } catch (Exception ignored) {}
        }
        lpSubscriptions.clear();
    }

    /**
     * 隔离 LuckPerms 可选依赖的权限加载与事件总线订阅（内部保留全限定类名，避免未安装 LuckPerms 时触发类加载错误）。
     */
    private static final class LpBridge {
        static CompletableFuture<Runnable> saveAndLoadMainKiko() {
            var users = net.luckperms.api.LuckPermsProvider.get().getUserManager();
            return users.savePlayerData(KikoPlayer.ID, KikoPlayer.NAME)
                .thenCompose(ignored -> users.loadUser(KikoPlayer.ID, KikoPlayer.NAME))
                .thenApply(user -> () -> users.cleanupUser(user));
        }

        static List<AutoCloseable> subscribeRecalculations(Runnable onChange) {
            var bus = net.luckperms.api.LuckPermsProvider.get().getEventBus();
            return List.of(
                bus.subscribe(net.luckperms.api.event.user.UserDataRecalculateEvent.class, event -> {
                    if (shouldRefreshForUserRecalculate(event.getUser().getUniqueId())) {
                        onChange.run();
                    }
                }),
                bus.subscribe(net.luckperms.api.event.group.GroupDataRecalculateEvent.class, event -> onChange.run())
            );
        }
    }

    public int setEnabled(CommandSourceStack source, boolean enabled) {
        if (settings == null) return fail(source, "世界或麦泽配置尚未就绪，请检查服务端日志。");
        var server = source.getServer();
        try {
            if (enabled != enabled()) {
                var current = latestSettings();
                save(current.withEnabled(enabled));
            }
            boolean idle = enabled && !wantsPlayer();
            boolean spawned = enabled && !idle && ensurePlayer(server, true);
            if (!enabled) stopFakePlayer(server);
            KikoMessages.send(source, !enabled ? KikoMessages.info("麦泽服务已停用。")
                : idle ? KikoMessages.success("麦泽服务已启用，接到任务后自动上线。")
                : spawned ? KikoMessages.success("麦泽服务已启用，Kiko 已就位。")
                : KikoMessages.info("麦泽服务已启用，正在加载 Kiko 的权限资料…"));
            return 1;
        } catch (IOException | RuntimeException failure) {
            LOG.error("麦泽服务切换失败", failure);
            String message = enabled && enabled() ? "麦泽服务已启用，Kiko 上线或复活失败，将重试。" : "麦泽服务切换失败。";
            return fail(source, message + failure.getMessage());
        }
    }

    public int setSpawn(CommandSourceStack source, Vec3 pos) {
        if (settings == null) return fail(source, "世界或麦泽配置尚未就绪，请检查服务端日志。");
        BlockPos blockPos = BlockPos.containing(pos);
        if (!source.getLevel().isInWorldBounds(blockPos)) return fail(source, "出生点超出世界范围。");
        if (!source.getLevel().getWorldBorder().isWithinBounds(blockPos)) return fail(source, "出生点超出世界边界。");
        if (source.getPlayer() != null
            && !source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)
            && !source.getLevel().isLoaded(blockPos)) {
            return fail(source, "目标位置区块尚未加载，请先走到附近再设置出生点。");
        }
        var rotation = source.getRotation();
        try {
            var spawn = new KikoSettings.Spawn(source.getLevel().dimension().identifier().toString(),
                pos.x, pos.y, pos.z, rotation.y, rotation.x);
            var current = latestSettings();
            save(current.withSpawn(spawn));
            idlePlayer = null;
            String coords = String.format(Locale.ROOT, "(%.1f, %.1f, %.1f)", pos.x, pos.y, pos.z);
            KikoMessages.send(source, KikoMessages.success("已设置 Kiko 下次生成位置：")
                .append(KikoMessages.styled(spawn.dimension() + " " + coords, KikoMessages.SKY)));
            return 1;
        } catch (IOException | IllegalArgumentException failure) {
            return fail(source, "无法保存出生点：" + failure.getMessage());
        }
    }

    public int webInfo(CommandSourceStack source) {
        if (settings == null) return fail(source, "世界或麦泽配置尚未就绪，请检查服务端日志。");
        if (webServer == null) {
            if (!settings.web().enabled()) {
                KikoMessages.send(source, KikoMessages.warn(
                    "麦泽网页管理面板已在 config/kiko/service.toml 中停用，将 web_enabled 改为 true 后自动启用。"));
                return 1;
            }
            return fail(source, "麦泽网页管理面板未能启动，请检查 config/kiko/service.toml 中的监听地址和端口（"
                + settings.web().host() + ":" + settings.web().port() + "）是否被占用及服务端日志。");
        }
        String code = webServer.issueOneTimeCode();
        var addr = webServer.address();
        String endpoint = addr.getHostString() + ":" + addr.getPort();
        if (source.getPlayer() == null) {
            KikoMessages.send(source, KikoMessages.info("管理面板监听于 ")
                .append(KikoMessages.styled(endpoint, KikoMessages.SKY))
                .append(KikoMessages.styled(" · 5 分钟一次性登录码：", KikoMessages.TEXT))
                .append(KikoMessages.styled(code, KikoMessages.CYAN)));
            return 1;
        }
        var message = KikoMessages.header("Web 管理面板", null)
            .append("\n")
            .append(KikoMessages.styled("  监听地址：", KikoMessages.MUTED))
            .append(KikoMessages.styled(endpoint, KikoMessages.SKY))
            .append("\n")
            .append(KikoMessages.styled("  一次性登录码：", KikoMessages.MUTED))
            .append(KikoMessages.copyBadge(code, code, KikoMessages.CYAN, "点击复制一次性登录码"))
            .append(KikoMessages.styled("（点击复制，5 分钟内有效）", KikoMessages.MUTED));
        KikoMessages.send(source, message);
        return 1;
    }

    private void reconcileWeb(MinecraftServer server, KikoSettings.Web web) {
        if (retiringWeb != null) {
            if (!retiringWeb.isDone()) return;
            retiringWeb = null;
        }
        if (web.equals(appliedWeb)) return;
        if (webServer != null && (!web.enabled() || appliedWeb == null
                || appliedWeb.port() != web.port() || !appliedWeb.host().equals(web.host()))) {
            var old = webServer;
            webServer = null;
            retiringWeb = CompletableFuture.runAsync(old::retire, Thread::startVirtualThread);
            appliedWeb = null;
            return;
        }
        appliedWeb = web;
        if (web.enabled() && webServer == null) startWeb(server, conversations, web);
    }

    private void startWeb(MinecraftServer server, KikoConversations chats, KikoSettings.Web web) {
        stopWeb();
        try {
            webServer = new KikoWebServer(web.host(), web.port(), createWebBackend(server, chats));
            LOG.info("麦泽网页管理面板已启动：{}:{}", webServer.address().getHostString(), webServer.address().getPort());
        } catch (IOException | RuntimeException failure) {
            webServer = null;
            LOG.error("无法启动麦泽网页管理面板 {}:{}", web.host(), web.port(), failure);
        }
    }

    private void stopWeb() {
        if (webServer != null) {
            try { webServer.close(); }
            catch (RuntimeException ignored) { }
            webServer = null;
        }
    }

    private KikoWebServer.Backend createWebBackend(MinecraftServer server, KikoConversations chats) {
        Path gameDir = FabricLoader.getInstance().getGameDir();
        Path userCacheFile = gameDir.resolve("usercache.json");
        return new KikoWebServer.Backend() {
            @Override public top.spco.kiko.session.AgentStore agentStore() {
                return chats.agent()==null ? null : chats.agent().store();
            }
            @Override public String agentStatus() {
                return chats.agent()==null ? "任务库未就绪" : chats.agent().status();
            }
            private volatile KikoWebServer.LiveSnapshot lastLiveSnapshot;

            @Override
            public String adminToken() {
                var s = settings;
                return s == null ? "" : s.web().adminToken();
            }

            @Override
            public Path configFile() {
                return chats.configFile();
            }

            @Override
            public KikoSettings serviceSettings() {
                return settings;
            }

            @Override
            public String saveServiceSettings(KikoSettings expected, KikoSettings next) {
                return runOnServer(server, () -> {
                    try {
                        if (!expected.equals(KikoSettings.load())) return "配置已变化，请重新读取后再保存。";
                        var spawn = next.spawn();
                        if (spawn != null && !spawn.equals(expected.spawn())) {
                            try {
                                var level = KikoPlayer.validateSpawnLevel(server, spawn);
                                if (!level.getWorldBorder().isWithinBounds(BlockPos.containing(spawn.x(), spawn.y(), spawn.z())))
                                    return "出生点超出世界边界。";
                            } catch (IOException | IllegalArgumentException invalid) {
                                return "出生点所在维度或坐标无效。";
                            }
                        }
                        save(next);
                        return null;
                    } catch (IOException failure) {
                        return "写入 service.toml 失败，请检查文件权限和配置。";
                    }
                }, "服务端主线程繁忙，请稍后重试。");
            }

            @Override
            public void aiConfigChanged() {
                server.execute(chats::aiConfigChanged);
            }

            @Override
            public KikoStorage.Paths storagePaths() {
                Path worldRoot = server.getWorldPath(LevelResource.ROOT);
                Path quotaSnapshot = null;
                try {
                    if (Files.isRegularFile(chats.configFile())) {
                        quotaSnapshot = KikoAiConfig.load(chats.configFile()).quotaSnapshot();
                    }
                } catch (IOException ignored) {
                }
                return new KikoStorage.Paths(
                    gameDir,
                    KikoConversations.historyPath(server),
                    KikoTools.configuredPath("KIKO_MEMORY_DB", Path.of("kiko-memory.sqlite3")),
                    chats.configFile().getParent(),
                    quotaSnapshot,
                    worldRoot.resolve("syncmatica"),
                    gameDir.resolve("logs")
                );
            }

            @Override
            public KikoWebServer.LiveSnapshot liveSnapshot() {
                var prev = lastLiveSnapshot;
                var fallback = prev != null
                    ? new KikoWebServer.LiveSnapshot("读取中", enabled(), prev.onlinePlayers(), prev.onlineFakePlayers(), prev.jobs(), prev.onlineOwners())
                    : new KikoWebServer.LiveSnapshot("读取中", enabled(), 0, 0, List.of(), Set.of());
                var snap = runOnServer(server, () -> {
                    int realPlayers = 0;
                    int fakePlayers = 0;
                    Set<String> onlineOwners = new LinkedHashSet<>();
                    for (var player : server.getPlayerList().getPlayers()) {
                        onlineOwners.add(player.getUUID().toString());
                        if (player instanceof KikoPlayer) continue;
                        if (KikoWorld.isRealPlayer(player)) realPlayers++;
                        else fakePlayers++;
                    }
                    return new KikoWebServer.LiveSnapshot(
                        status(server),
                        enabled(),
                        realPlayers,
                        fakePlayers,
                        chats.liveJobs(server),
                        onlineOwners
                    );
                }, fallback);
                if (!"读取中".equals(snap.serviceStatus())) {
                    lastLiveSnapshot = snap;
                }
                return snap;
            }

            @Override
            public boolean cancelJob(String owner) {
                return runOnServer(server, () -> chats.cancelByAdmin(server, owner), false);
            }

            @Override
            public String manageSkill(String action, String name, String description, String instructions) {
                return manageSkill(action, name, description, instructions, null);
            }

            @Override
            public String manageSkill(String action, String name, String description, String instructions,
                                      List<String> allowedUsers) {
                return runOnServer(server, () -> chats.manageSkillByAdmin(action, name, description, instructions, allowedUsers),
                    "服务端主线程繁忙，请稍后再试。");
            }

            @Override
            public Map<String, String> knownPlayerNames() {
                var merged = new HashMap<>(userCache.read(userCacheFile));
                Map<String, String> online = runOnServer(server, () -> {
                    var map = new HashMap<String, String>();
                    for (var p : server.getPlayerList().getPlayers()) {
                        map.put(p.getUUID().toString().toLowerCase(Locale.ROOT), p.getGameProfile().name());
                    }
                    return map;
                }, Map.of());
                merged.putAll(online);
                return merged;
            }

            @Override
            public KikoTelemetry liveChatTelemetry(long chatId) {
                return runOnServer(server, () -> chats.activeChatTelemetry(chatId), null);
            }
        };
    }

    /**
     * 在服务端主线程执行只读或管理回调并等待最多 3 秒，超时或中断时安全降级为兜底返回值。
     */
    private static <T> T runOnServer(MinecraftServer server, Supplier<T> action, T fallback) {
        if (server.isSameThread()) return action.get();
        var active = new AtomicBoolean(true);
        var future = CompletableFuture.supplyAsync(() -> active.get() ? action.get() : fallback, server);
        try {
            return future.get(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            active.set(false);
            future.cancel(false);
            Thread.currentThread().interrupt();
            return fallback;
        } catch (Exception failed) {
            active.set(false);
            future.cancel(false);
            return fallback;
        }
    }

    private void save(KikoSettings next) throws IOException {
        next.save();
        settings = next;
    }

    private static int fail(CommandSourceStack source, String message) {
        KikoMessages.send(source, KikoMessages.error(message));
        return 0;
    }
}
