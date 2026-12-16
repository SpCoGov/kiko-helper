package top.spco.kiko.session;

import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoMessages;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.KikoSidebar;
import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.McwWiki;
import top.spco.kiko.tool.SkillCatalog;
import com.google.gson.JsonArray;
import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.FilteredText;
import net.minecraft.util.StringUtil;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * 玩家界面反馈与侧边栏状态同步控制器。
 *
 * <p>集中管理每位玩家的侧边栏实例与持久化偏好、空闲态上下文基准 Token 异步探测缓存、
 * ActionBar 实时状态条提示，以及经过原版文本过滤器（{@code TextFilter}）串行广播的公屏回复队列。
 */
final class KikoPlayerHud {
    private static final Logger LOG = LogUtils.getLogger();
    private static final AttachmentType<Boolean> SIDEBAR_ENABLED = AttachmentRegistry.create(
        Identifier.fromNamespaceAndPath("kiko_helper", "sidebar_enabled"),
        builder -> builder.persistent(Codec.BOOL).copyOnDeath());
    private static final AttachmentType<String> SIDEBAR_THEME = AttachmentRegistry.create(
        Identifier.fromNamespaceAndPath("kiko_helper", "sidebar_theme"),
        builder -> builder.persistent(Codec.STRING).copyOnDeath());

    private static final int MAX_BASELINE_CACHE = 32;
    private static final long BASELINE_RETRY_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_REPLIES = 256;

    private record Notice(Component text, int until) {}
    private record LastTask(long chatId, long seconds) {}
    private record BaselineKey(KikoHistory.ContextStamp stamp, KikoAiConfig config, Map<String, SkillCatalog.Skill> skills) {}
    private record BaselineAttempt(BaselineKey key, boolean loading, long retryAfterNanos) {}
    private record SidebarHistory(long target, KikoHistory.ContextStamp stamp, long retryAt) {}

    private final Path configFile;
    private final KikoSkillService skillService;
    private final McwWiki wiki;

    private final Map<String, Notice> notices = new HashMap<>();
    private final Map<String, KikoSidebar> sidebars = new HashMap<>();
    private final Map<String, SidebarHistory> sidebarHistory = new HashMap<>();
    private final Map<String, LastTask> lastTasks = new HashMap<>();
    private final Map<BaselineKey, ContextCompression.TokenCount> baselineCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<BaselineKey, ContextCompression.TokenCount> eldest) {
            return size() > MAX_BASELINE_CACHE;
        }
    };
    private final Map<String, BaselineAttempt> baselineAttempts = new HashMap<>();
    private final ArrayDeque<Component> replies = new ArrayDeque<>();

    private KikoAiConfig cachedSidebarConfig;
    private long cachedConfigMtime = Long.MIN_VALUE;
    private long cachedConfigSize = -1L;
    private CompletableFuture<FilteredText> filteredReply;

    private final java.util.function.BooleanSupplier agentAvailable;
    private final java.util.function.Function<MinecraftServer, String> serviceStatus;

    KikoPlayerHud(Path configFile, KikoSkillService skillService, McwWiki wiki,
                  java.util.function.BooleanSupplier agentAvailable,
                  java.util.function.Function<MinecraftServer, String> serviceStatus) {
        this.agentAvailable = agentAvailable;
        this.serviceStatus = serviceStatus;
        this.configFile = configFile;
        this.skillService = skillService;
        this.wiki = wiki;
    }

    void playerJoined(ServerPlayer player) {
        if (player instanceof KikoPlayer) return;
        if (player.getAttachedOrElse(SIDEBAR_ENABLED, false)) {
            sidebars.put(player.getUUID().toString(), new KikoSidebar());
        }
    }

    void playerDisconnected(String owner) {
        sidebars.remove(owner);
        sidebarHistory.remove(owner);
        lastTasks.remove(owner);
        baselineAttempts.remove(owner);
    }

    void onJobCancelled(String owner) {
        notices.remove(owner);
        sidebarHistory.remove(owner);
    }

    void invalidateSidebarHistory(String owner) {
        sidebarHistory.remove(owner);
    }

    void recordLastTask(String owner, long chatId, long elapsedSeconds) {
        lastTasks.put(owner, new LastTask(chatId, elapsedSeconds));
    }

    void cacheBaselineCount(KikoHistory.ContextStamp stamp, KikoAiConfig config,
                            Map<String, SkillCatalog.Skill> entries, ContextCompression.TokenCount tokens) {
        baselineCache.put(new BaselineKey(stamp, config, entries), tokens);
    }

    void clearTransient() {
        notices.clear();
        replies.clear();
        filteredReply = null;
    }

    void closeAll() {
        clearTransient();
        sidebars.clear();
        sidebarHistory.clear();
        lastTasks.clear();
        invalidateConfig();
    }

    void invalidateConfig() {
        baselineCache.clear();
        baselineAttempts.clear();
        cachedSidebarConfig = null;
        cachedConfigMtime = Long.MIN_VALUE;
        cachedConfigSize = -1L;
    }

    /**
     * 将格式化后的公屏回复排入待过滤队列，并在 Kiko 在线时立即驱动原版文本审查与广播。
     */
    void say(MinecraftServer server, String message) {
        var formatted = KikoMessages.publicReply(message);
        if (formatted.getString().isBlank()) return;
        if (replies.size() >= MAX_REPLIES) {
            replies.removeFirst();
            filteredReply = null;
        }
        replies.addLast(formatted);
        if (server != null) flushReplies(server);
    }

    boolean hasPendingReplies() {
        return !replies.isEmpty();
    }

    void flushReplies(MinecraftServer server) {
        if (replies.isEmpty()) return;
        var kiko = KikoPlayer.online(server);
        if (kiko == null || !kiko.hasSession()) return;
        while (!replies.isEmpty()) {
            if (filteredReply == null) {
                var pending = kiko.getTextFilter().processStreamMessage(replies.getFirst().getString());
                filteredReply = pending;
                if (!pending.isDone()) {
                    pending.whenCompleteAsync((ignored, err) -> flushReplies(server), server);
                    return;
                }
            }
            if (!filteredReply.isDone()) return;
            var ready = filteredReply;
            filteredReply = null;
            var content = replies.removeFirst();
            try {
                kiko.speak(ready.join(), content);
            } catch (CancellationException | CompletionException failure) {
                LOG.warn("过滤麦泽的聊天消息失败", failure);
            }
        }
    }

    static Component hud(String message, ChatFormatting color) {
        return Component.literal("麦泽").withStyle(ChatFormatting.GOLD)
            .append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY))
            .append(Component.literal(message).withStyle(color));
    }

    void status(CommandSourceStack source, KikoJob<?> job, String message) {
        status(source, job, message, ChatFormatting.YELLOW);
    }

    void status(CommandSourceStack source, KikoJob<?> job, String message, ChatFormatting color) {
        if (KikoExternalBridge.lookup(source) != null) return;
        var text = hud(message, color);
        var player = source.getPlayer();
        if (player == null) {
            source.sendSystemMessage(text);
            return;
        }
        player.connection.send(new ClientboundSetActionBarTextPacket(text));
        int duration = (job == null ? 8 : 4) * SharedConstants.TICKS_PER_SECOND;
        notices.put(player.getUUID().toString(), new Notice(text, source.getServer().getTickCount() + duration));
    }

    void progressNote(CommandSourceStack source, KikoJob<?> job, String message) {
        if (KikoExternalBridge.lookup(source) != null) return;
        String clean = StringUtil.filterText(StringUtil.stripColor(message)).strip();
        if (clean.isEmpty()) return;
        KikoMessages.send(source, KikoMessages.progressLine(clean));
        if (source.getPlayer() != null) {
            status(source, job, KikoSidebar.clip(clean, 48), ChatFormatting.AQUA);
        }
    }

    void notifyAdminCancelled(MinecraftServer server, String owner) {
        for (var player : server.getPlayerList().getPlayers()) {
            if (player.getUUID().toString().equals(owner)) {
                player.sendSystemMessage(KikoMessages.warn("管理员已在后台取消你的任务并清空待办。"));
                var text = hud("管理员已在后台取消你的任务并清空待办。", ChatFormatting.RED);
                player.connection.send(new ClientboundSetActionBarTextPacket(text));
                notices.put(owner, new Notice(text, server.getTickCount() + 8 * SharedConstants.TICKS_PER_SECOND));
                break;
            }
        }
    }

    /**
     * 每秒刷新一次所有开启侧边栏的玩家面板、维护 ActionBar 任务进度提示，并冲刷待发送的公屏回复。
     */
    void tick(MinecraftServer server, boolean serviceEnabled,
              Map<String, KikoJob<CommandSourceStack>> running, KikoHistory history) {
        int tick = server.getTickCount();
        if (tick % SharedConstants.TICKS_PER_SECOND != 0) return;
        if (!sidebars.isEmpty()) {
            var config = sidebarConfig();
            String serviceStatus = this.serviceStatus.apply(server);
            for (var player : server.getPlayerList().getPlayers()) {
                String owner = player.getUUID().toString();
                var sidebar = sidebars.get(owner);
                if (sidebar != null) {
                    updateSidebar(server, player, owner, sidebar, config, serviceStatus, serviceEnabled, running, history);
                }
            }
        }
        notices.values().removeIf(notice -> tick >= notice.until());
        if (!running.isEmpty() || !notices.isEmpty()) {
            for (var player : server.getPlayerList().getPlayers()) {
                String owner = player.getUUID().toString();
                var notice = notices.get(owner);
                var job = running.get(owner);
                if (notice != null) {
                    player.connection.send(new ClientboundSetActionBarTextPacket(notice.text()));
                } else if (job != null) {
                    String progress = job.progress();
                    var color = progress.startsWith("正在联网搜索") ? ChatFormatting.AQUA : ChatFormatting.LIGHT_PURPLE;
                    player.connection.send(new ClientboundSetActionBarTextPacket(hud(progress, color)));
                }
            }
        }
        flushReplies(server);
    }

    int configureSidebar(CommandSourceStack source, String option, boolean serviceEnabled,
                         Map<String, KikoJob<CommandSourceStack>> running, KikoHistory history) {
        var player = source.getPlayer();
        if (player == null) {
            KikoMessages.send(source, KikoMessages.error("请在游戏内设置麦泽侧栏。"));
            return 0;
        }
        String owner = player.getUUID().toString();
        String trimmed = option == null ? "" : option.strip();
        boolean currentlyEnabled = player.getAttachedOrElse(SIDEBAR_ENABLED, false);

        if (trimmed.isEmpty()) {
            if (currentlyEnabled) {
                disablePlayerSidebar(source, player, owner);
                return 1;
            }
            KikoSidebar.Theme theme = KikoSidebar.Theme.byIdOrDefault(
                player.getAttachedOrElse(SIDEBAR_THEME, KikoSidebar.Theme.GOLD.id));
            enablePlayerSidebar(source, player, owner, theme, serviceEnabled, "麦泽右侧状态栏已开启", running, history);
            return 1;
        }

        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals("off") || lower.equals("hide") || lower.equals("close") || lower.equals("关闭")) {
            if (!currentlyEnabled) {
                KikoMessages.send(source, KikoMessages.info("麦泽右侧状态栏当前已是关闭状态。"));
                return 1;
            }
            disablePlayerSidebar(source, player, owner);
            return 1;
        }
        if (lower.equals("on") || lower.equals("show") || lower.equals("open") || lower.equals("开启") || lower.equals("打开")) {
            KikoSidebar.Theme theme = KikoSidebar.Theme.byIdOrDefault(
                player.getAttachedOrElse(SIDEBAR_THEME, KikoSidebar.Theme.GOLD.id));
            enablePlayerSidebar(source, player, owner, theme, serviceEnabled, "麦泽右侧状态栏已开启", running, history);
            return 1;
        }

        KikoSidebar.Theme chosen = KikoSidebar.Theme.fromInput(trimmed);
        if (chosen == null) {
            KikoMessages.send(source, KikoMessages.error("未知侧栏颜色「" + trimmed + "」，可选：gold（金色）、blue（蓝色）、pink（粉色）、green（绿色）。"));
            return 0;
        }
        player.setAttached(SIDEBAR_THEME, chosen.id);
        enablePlayerSidebar(source, player, owner, chosen, serviceEnabled,
            "麦泽右侧状态栏颜色已切换为" + chosen.displayName, running, history);
        return 1;
    }

    private void disablePlayerSidebar(CommandSourceStack source, ServerPlayer player, String owner) {
        player.removeAttached(SIDEBAR_ENABLED);
        var sidebar = sidebars.remove(owner);
        sidebarHistory.remove(owner);
        if (sidebar != null) sidebar.hide(source.getServer().getScoreboard(), player.connection::send);
        KikoMessages.send(source, KikoMessages.info("麦泽右侧状态栏已关闭。")
            .append("  ")
            .append(KikoMessages.runBadge("重新开启", "/kiko scoreboard on", KikoMessages.MINT, "点击开启麦泽状态侧栏")));
    }

    private void enablePlayerSidebar(CommandSourceStack source, ServerPlayer player, String owner,
                                     KikoSidebar.Theme theme, boolean serviceEnabled, String titleMsg,
                                     Map<String, KikoJob<CommandSourceStack>> running, KikoHistory history) {
        player.setAttached(SIDEBAR_ENABLED, true);
        var sidebar = sidebars.computeIfAbsent(owner, ignored -> new KikoSidebar());
        var server = source.getServer();
        updateSidebar(server, player, owner, sidebar, sidebarConfig(),
            serviceStatus.apply(server), serviceEnabled, running, history);
        var msg = KikoMessages.success(titleMsg + "（" + theme.displayName + "）")
            .append("\n")
            .append(KikoMessages.styled("  侧栏颜色：", KikoMessages.MUTED))
            .append(" ")
            .append(KikoMessages.runBadge("金色", "/kiko scoreboard gold", 0xFFB84D, "切换为金色"))
            .append(" ")
            .append(KikoMessages.runBadge("蓝色", "/kiko scoreboard blue", 0x4DABF7, "切换为蓝色"))
            .append(" ")
            .append(KikoMessages.runBadge("粉色", "/kiko scoreboard pink", 0xFF85C0, "切换为粉色"))
            .append(" ")
            .append(KikoMessages.runBadge("绿色", "/kiko scoreboard green", 0x69DB7C, "切换为绿色"))
            .append("  ")
            .append(KikoMessages.runBadge("关闭", "/kiko scoreboard off", KikoMessages.CORAL, "关闭右侧状态栏"));
        KikoMessages.send(source, msg);
    }

    private KikoAiConfig sidebarConfig() {
        try {
            if (!Files.isRegularFile(configFile)) {
                cachedSidebarConfig = KikoAiConfig.load(configFile);
                cachedConfigMtime = Long.MIN_VALUE;
                cachedConfigSize = -1L;
                return cachedSidebarConfig;
            }
            long mtime = Files.getLastModifiedTime(configFile).toMillis();
            long size = Files.size(configFile);
            if (cachedSidebarConfig != null && mtime == cachedConfigMtime && size == cachedConfigSize) {
                return cachedSidebarConfig;
            }
            cachedSidebarConfig = KikoAiConfig.load(configFile);
            cachedConfigMtime = mtime;
            cachedConfigSize = size;
            return cachedSidebarConfig;
        } catch (IOException invalid) {
            return null;
        }
    }

    void refreshOwnerSidebarNow(MinecraftServer server, String owner, boolean serviceEnabled,
                                Map<String, KikoJob<CommandSourceStack>> running, KikoHistory history) {
        var sidebar = sidebars.get(owner);
        if (sidebar == null) return;
        for (var player : server.getPlayerList().getPlayers()) {
            if (player.getUUID().toString().equals(owner)) {
                updateSidebar(server, player, owner, sidebar, sidebarConfig(),
                    serviceStatus.apply(server), serviceEnabled, running, history);
                break;
            }
        }
    }

    /**
     * 在后台虚拟线程探测空闲会话的基础上下文 Token 数，失败时自动退避 30 秒重试，静默不干扰玩家。
     */
    private void requestBaselineCount(MinecraftServer server, String owner, String ownerName, BaselineKey key,
                                      boolean serviceEnabled, Map<String, KikoJob<CommandSourceStack>> running,
                                      KikoHistory history) {
        Path historyFile = KikoConversations.historyPath(server);
        Path memoryFile = KikoTools.configuredPath("KIKO_MEMORY_DB", Path.of("kiko-memory.sqlite3"));
        SkillCatalog fullCatalog = skillService.ensureSkills();
        SkillCatalog catalog = fullCatalog == null ? null : fullCatalog.forOwner(owner, ownerName);
        McwWiki currentWiki = wiki;
        baselineAttempts.put(owner, new BaselineAttempt(key, true, 0L));
        Thread.ofVirtual().start(() -> {
            ContextCompression.TokenCount computed = null;
            try {
                KikoAiConfig cfg = key.config();
                String model = cfg.defaultModel();
                KikoTools.LiveTool placeholderLive = (name, args) -> Map.of();
                var compression = new ContextCompression(model, cfg, OpenAi.transport(cfg), null, "sidebar");
                try (var tools = new KikoTools(memoryFile, cfg, placeholderLive, true, catalog)) {
                    if (cfg.mcwWiki() && currentWiki != null) tools.enableWiki(currentWiki.withProxy(cfg.proxy()));
                    tools.enableSkillCreation((ignored, args) -> Map.of());
                    tools.enableChatReading((ignored, args) -> Map.of());
                    tools.enableResearch((ignored, args) -> Map.of());
                    JsonArray input;
                    long chatId = key.stamp().chatId();
                    if (chatId <= 0 || cfg.historyTurns() == 0 || !Files.isRegularFile(historyFile)) {
                        input = new JsonArray();
                    } else {
                        try (var reader = new KikoHistory(historyFile)) {
                            input = reader.preview(chatId, cfg.historyTurns());
                        }
                    }
                    var body = KikoConversations.baselineRequest(model, cfg, tools, input, agentAvailable.getAsBoolean());
                    computed = compression.tokens(body);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ignored) {
                // 后台侧边栏预检异常保持静默，等待退避窗口结束后再重试。
            }
            var finalCount = computed;
            server.execute(() -> {
                if (finalCount != null && finalCount.value() >= 0) {
                    baselineCache.put(key, finalCount);
                    var attempt = baselineAttempts.get(owner);
                    if (attempt != null && attempt.key().equals(key)) {
                        baselineAttempts.remove(owner);
                    }
                } else {
                    var attempt = baselineAttempts.get(owner);
                    if (attempt != null && attempt.key().equals(key)) {
                        baselineAttempts.put(owner, new BaselineAttempt(key, false, System.nanoTime() + BASELINE_RETRY_BACKOFF_NANOS));
                    }
                }
                refreshOwnerSidebarNow(server, owner, serviceEnabled, running, history);
            });
        });
    }

    private SidebarHistory loadSidebarHistory(MinecraftServer server, String owner, long target, long now,
                                              boolean serviceEnabled, Map<String, KikoJob<CommandSourceStack>> running,
                                              KikoHistory history) {
        if (target == 0) {
            sidebarHistory.remove(owner);
            return new SidebarHistory(0, KikoHistory.ContextStamp.NEW_CHAT, 0);
        }
        var cached = sidebarHistory.get(owner);
        if (cached != null && cached.target() == target && (cached.retryAt() == 0 || now < cached.retryAt())) return cached;

        var pending = new SidebarHistory(target, null, 0);
        sidebarHistory.put(owner, pending);
        var file = KikoConversations.historyPath(server);
        Thread.ofVirtual().start(() -> {
            SidebarHistory result;
            try (var reader = new KikoHistory(file)) {
                var chat = target < 0 ? reader.findActive(owner) : new KikoHistory.Chat(target);
                var stamp = chat == null ? KikoHistory.ContextStamp.NEW_CHAT : reader.contextStamp(chat.id());
                result = new SidebarHistory(target, stamp, 0);
            } catch (SQLException e) {
                result = new SidebarHistory(target, null, System.nanoTime() + BASELINE_RETRY_BACKOFF_NANOS);
            }
            var completed = result;
            server.execute(() -> {
                // 若期间发生了对话切换、玩家下线或发起了更新的查询，则丢弃本次过期读取。
                if (sidebarHistory.get(owner) != pending) return;
                sidebarHistory.put(owner, completed);
                refreshOwnerSidebarNow(server, owner, serviceEnabled, running, history);
            });
        });
        return pending;
    }

    private void updateSidebar(MinecraftServer server, ServerPlayer player, String owner, KikoSidebar sidebar,
                               KikoAiConfig idleConfig, String serviceStatus, boolean serviceEnabled,
                               Map<String, KikoJob<CommandSourceStack>> running, KikoHistory history) {
        var job = running.get(owner);
        long nowNanos = System.nanoTime();
        int idleMinutes = idleConfig == null ? 10 : idleConfig.conversationIdleMinutes();
        // 负数 target 表示由后台读取器在自身独立 SQLite 连接上查询当前选中的活跃对话。
        long target = job != null ? job.chatId
            : history != null && history.hasRecentActivity(owner, idleMinutes, nowNanos) ? -1 : 0;
        var snapshot = loadSidebarHistory(server, owner, target, nowNanos, serviceEnabled, running, history);
        var stamp = snapshot.stamp();
        long nextChatId = stamp == null ? Math.max(0, target) : stamp.chatId();
        int chatTotalTurns = stamp == null ? 0 : stamp.totalTurns();
        boolean chatReadFailed = snapshot.retryAt() != 0;
        ContextCompression.TokenCount baselineTokens = ContextCompression.TokenCount.UNKNOWN;
        boolean baselineLoading = stamp == null && !chatReadFailed;
        if (job == null && stamp != null && idleConfig != null
            && !idleConfig.defaultModel().isBlank() && !idleConfig.apiKey().isBlank()) {
            String playerName = player.getGameProfile().name();
            SkillCatalog fullCatalog = skillService.ensureSkills();
            SkillCatalog catalog = fullCatalog == null ? null : fullCatalog.forOwner(owner, playerName);
            var key = new BaselineKey(stamp, idleConfig, catalog == null ? Map.of() : catalog.entries);
            var cached = baselineCache.get(key);
            if (cached != null) {
                baselineTokens = cached;
            } else {
                var attempt = baselineAttempts.get(owner);
                if (attempt != null && attempt.key().equals(key)) {
                    if (attempt.loading()) {
                        baselineLoading = true;
                    } else if (nowNanos >= attempt.retryAfterNanos()) {
                        requestBaselineCount(server, owner, playerName, key, serviceEnabled, running, history);
                        baselineLoading = true;
                    }
                } else {
                    requestBaselineCount(server, owner, playerName, key, serviceEnabled, running, history);
                    baselineLoading = true;
                }
            }
        }

        var last = lastTasks.get(owner);
        var view = KikoSidebar.computeView(job, idleConfig, nextChatId, chatTotalTurns, chatReadFailed,
            baselineTokens, baselineLoading,
            last == null ? 0L : last.chatId(), last == null ? -1L : last.seconds());
        var theme = KikoSidebar.Theme.byIdOrDefault(
            player.getAttachedOrElse(SIDEBAR_THEME, KikoSidebar.Theme.GOLD.id));
        sidebar.updateLines(server.getScoreboard(), player.getScoreboardName(),
            theme.title(), view.toStyledLines(serviceStatus, theme), player.connection::send);
    }
}
