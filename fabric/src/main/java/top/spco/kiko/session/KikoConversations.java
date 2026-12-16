package top.spco.kiko.session;

import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoMessages;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.KikoService;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.KikoIntent.Action;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.EventSubscriptions;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.McwWiki;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.web.KikoWebServer;
import top.spco.kiko.world.AuraRules;
import top.spco.kiko.world.KikoNavigator;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.logging.LogUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 麦泽玩家会话与后台任务总调度器。
 *
 * <p>在服务端主线程按玩家/外部身份维护运行中任务、忙时新消息意图分流信箱（{@code Inbox}）与实体租约排队，
 * 并将命令路由、后台作业运行、玩家界面反馈与技能目录管理分别委托给
 * {@link KikoCommandRouter}、{@link KikoJobRunner}、{@link KikoPlayerHud} 与 {@link KikoSkillService}。
 */
public final class KikoConversations {
    private static final Logger LOG = LogUtils.getLogger();

    private record Incoming(CommandSourceStack source, String text, KikoJob<CommandSourceStack> target, boolean publicChat) {}

    private static final class Inbox {
        final ArrayDeque<Incoming> messages = new ArrayDeque<>();
        Thread worker;
    }

    @FunctionalInterface
    interface HistoryWrite {
        void run(KikoHistory db) throws SQLException;
    }

    // 服务端主线程独占维护运行中任务映射与会话历史状态。
    private final Map<String, KikoJob<CommandSourceStack>> running = new HashMap<>();
    private final Map<String, Inbox> inboxes = new HashMap<>();
    private final Path configFile = FabricLoader.getInstance().getConfigDir().resolve(KikoAiConfig.PATH);
    private final McwWiki wiki = new McwWiki();
    private final KikoSkillService skillService = new KikoSkillService(configFile.resolveSibling("skills"));
    private final KikoPlayerHud hud;
    private final KikoEntityLease entityLease = new KikoEntityLease();
    private final KikoWorldEvents events = new KikoWorldEvents();
    // 仅主线程读取世界，任务线程和面板共享最近一个游戏刻的快照。
    private volatile long gameTick;
    private final KikoAuraControl aura = new KikoAuraControl(System::nanoTime);
    private volatile AgentRuntime agent;

    public void openAgent(MinecraftServer server) {
        gameTick = server.overworld().getGameTime();
        try { agent = new AgentRuntime(this, server); }
        catch (SQLException failed) { LOG.error("无法打开存档任务与记忆数据库", failed); }
    }

    public AgentRuntime agent() { return agent; }

    /**
     * 主世界更新后立即发布新游戏刻。控制台会在当前服务器刻结束前处理命令，
     * 此时新建计时器必须以刚走完的游戏刻为起点。
     * @param level 本次完成更新的世界
     */
    public void publishGameTick(ServerLevel level) {
        if (level == level.getServer().overworld()) gameTick = level.getGameTime();
    }

    long gameTick() { return gameTick; }
    private KikoPlayer observedPlayer;
    private final KikoService service;

    private KikoHistory history;
    private TelemetryWriter telemetryWriter;
    private ExecutorService turnWriter;

    public KikoConversations(KikoService service) {
        this.service = service;
        hud = new KikoPlayerHud(configFile, skillService, wiki, () -> agent() != null, service::status);
    }

    /**
     * 服务器线程上的实体需求。查看上下文、压缩历史或等待下一次唤醒不会独自让麦泽上线。
     * @return 当前有实体任务、直接寻路、尚未发完的公屏消息或依赖本体的现场检查
     */
    public boolean needsPlayer() {
        if (entityLease.inUse() || hud.hasPendingReplies() || (agent != null && agent.needsPlayer())) return true;
        for (var job : running.values()) {
            if (job.kind == KikoJob.Kind.QUESTION || job.kind == KikoJob.Kind.WORLD_EVENT) return true;
        }
        return false;
    }

    /**
     * 一次性停服只等当前已接收的工作。单独保存在数据库中的等待、待答和定时任务不占用服务器。
     * @return 仍有会话、消息分流、现场采样、后台执行、移动或公屏回复在处理
     */
    public boolean hasActiveWork() {
        return !running.isEmpty() || !inboxes.isEmpty() || entityLease.inUse() || hud.hasPendingReplies()
            || (agent != null && agent.hasActiveWork());
    }

    KikoService service() {
        return service;
    }

    KikoSkillService skillService() {
        return skillService;
    }

    KikoPlayerHud hud() {
        return hud;
    }

    McwWiki wiki() {
        return wiki;
    }

    KikoEntityLease entityLease() {
        return entityLease;
    }

    KikoJob<CommandSourceStack> runningJob(String owner) {
        return running.get(owner);
    }

    boolean removeRunningJob(String owner, KikoJob<CommandSourceStack> job, boolean completed) {
        if (!running.remove(owner, job)) return false;
        aura.finish(job, completed);
        return true;
    }

    void markPlayerActive(String owner) {
        if (history != null) history.playerActive(owner, System.nanoTime());
    }

    void sayPublic(MinecraftServer server, String message) {
        hud.say(server, message);
    }

    void invalidateSidebarHistory(String owner) {
        hud.invalidateSidebarHistory(owner);
    }

    void refreshOwnerSidebarNow(MinecraftServer server, String owner) {
        hud.refreshOwnerSidebarNow(server, owner, service.enabled(), running, history);
    }

    KikoHistory ensureHistory(MinecraftServer server) throws SQLException {
        if (history == null) {
            Path file = historyPath(server);
            history = new KikoHistory(file);
            turnWriter = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("kiko-turn-writer").factory());
            telemetryWriter = new TelemetryWriter(file);
        }
        return history;
    }

    CompletableFuture<Void> writeHistory(Path file, HistoryWrite action) {
        return CompletableFuture.runAsync(() -> {
            try (var db = new KikoHistory(file)) {
                action.run(db);
            } catch (SQLException failure) {
                throw new CompletionException(failure);
            }
        }, turnWriter);
    }

    void recordStats(String owner, String name, KikoJob<?> job, KikoTelemetry telemetry) {
        var writer = telemetryWriter;
        var executor = turnWriter;
        if (writer != null && executor != null) {
            executor.execute(() -> writer.submit(owner, name, job.chatId, job.turn, telemetry));
        }
    }

    public void cancelAll() {
        if (agent != null) agent.stop();
        resetEvents();
        aura.reset();
        for (String owner : List.copyOf(inboxes.keySet())) clearInbox(owner);
        for (String owner : List.copyOf(running.keySet())) disconnect(owner);
        entityLease.clearAll();
        hud.clearTransient();
    }

    public void close() {
        cancelAll();
        if (agent != null) { agent.close(); agent = null; }
        hud.closeAll();
        if (history != null) {
            try {
                history.close();
            } catch (SQLException e) {
                LOG.error("关闭麦泽对话库失败", e);
            }
            history = null;
            turnWriter.shutdown();
            try {
                turnWriter.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            turnWriter = null;
            telemetryWriter.close();
            telemetryWriter = null;
        }
        skillService.clear();
    }

    public void playerJoined(ServerPlayer player) {
        if (player instanceof KikoPlayer kiko && !kiko.isWorker() && service.enabled()) observe(kiko);
        hud.playerJoined(player);
        if(!(player instanceof KikoPlayer))AgentInteractions.remind(this,player.createCommandSourceStack());
    }

    /**
     * 正常断线取消会话。已预约空服停机时，仅允许最后一名玩家当前的普通对话收尾。
     * 已入库的会话续接仍使用原有在线要求，不能靠停服命令追加离线授权。
     *
     * @param player 正在断线的玩家
     * @param finishCurrentTurn 是否等待当前这一轮完成
     */
    public void playerDisconnected(ServerPlayer player, boolean finishCurrentTurn) {
        if (player instanceof KikoPlayer) return;
        String owner = player.getUUID().toString();
        clearInbox(owner);
        var current = running.get(owner);
        if (finishCurrentTurn && current != null && current.kind == KikoJob.Kind.QUESTION && current.continuation == null) {
            current.finishOffline();
        } else {
            cancelJob(owner);
        }
        if (history != null) history.playerLeft(owner);
        hud.playerDisconnected(owner);
    }

    public void disconnect(String owner) {
        clearInbox(owner);
        cancelJob(owner);
    }

    void clearInbox(String owner) {
        var inbox = inboxes.remove(owner);
        if (inbox != null && inbox.worker != null) inbox.worker.interrupt();
    }

    static String ownerId(CommandSourceStack source) {
        if (source == null) return "console";
        var external = KikoExternalBridge.lookup(source);
        if (external != null) return external.ownerKey();
        if (source.getPlayer() instanceof KikoPlayer kiko && !kiko.isWorker()) return KikoWorldEvents.OWNER;
        return source.getEntity() == null ? "console" : source.getEntity().getUUID().toString();
    }

    static String ownerName(CommandSourceStack source) {
        if (source == null) return "";
        var external = KikoExternalBridge.lookup(source);
        if (external != null) return external.displayOwnerName();
        var player = source.getPlayer();
        if (player != null) return player.getGameProfile().name();
        return source.getEntity() == null ? "Console" : "";
    }

    private void cancelJob(String owner) {
        hud.onJobCancelled(owner);
        var job = running.remove(owner);
        if (job != null) {
            job.discardPending();
            job.cancelled = true;
            if(agent!=null)agent.endChat(job,false,"续接执行被中断，请核实最后一步后再继续。");
            aura.finish(job, false);
            if (job.worker != null) job.worker.interrupt();
            entityLease.release(job);
            if (history != null) {
                if (job.registration != null) {
                    if (job.source.getPlayer() != null || KikoExternalBridge.lookup(job.source) != null) {
                        history.playerActive(owner, System.nanoTime());
                    }
                    long now = System.currentTimeMillis();
                    writeHistory(historyPath(job.source.getServer()), db -> {
                        if (job.turn != 0) db.finish(job, "cancelled", "任务已取消。已经发生的操作需要重新核实。", now);
                    }).exceptionally(failure -> {
                        LOG.error("保存任务取消状态失败", failure);
                        return null;
                    });
                }
                recordStats(owner, ownerName(job.source), job, job.telemetry);
            }
        }
    }

    public void prepareConfig() {
        try {
            KikoAiConfig.prepareForStartup(configFile);
        } catch (IOException failure) {
            LOG.error("无法初始化麦泽 AI 配置 {}", configFile, failure);
        }
    }

    public void aiConfigChanged() {
        hud.invalidateConfig();
    }

    public void tick(MinecraftServer server, boolean serviceEnabled, boolean draining) {
        if (serviceEnabled) aura.tick(KikoPlayer.online(server));
        if (!draining) tickEvents(server, serviceEnabled);
        if (agent != null) agent.tick(server, serviceEnabled, running.containsKey(KikoWorldEvents.OWNER), draining);
        hud.tick(server, serviceEnabled, running, history);
    }

    private void observe(KikoPlayer kiko) {
        observedPlayer = kiko;
        events.configure(service.subscriptions());
        events.baseline(kiko.getFoodData().getFoodLevel());
        kiko.onAttack((attack, attacker) -> {
            if (!service.enabled()) return;
            if (attacker instanceof LivingEntity living && living.isAlive() && !(living instanceof KikoPlayer))
                aura.damagedBy(attack.attacker_uuid());
            events.configure(service.subscriptions());
            events.attacked(attack);
        });
    }

    public void forgetAttacker(UUID id) {
        aura.forget(id);
    }

    void eventFailed(MinecraftServer server) {
        events.backoff(server.getTickCount());
    }

    private void resetEvents() {
        if (observedPlayer != null) observedPlayer.onAttack(null);
        observedPlayer = null;
        events.reset();
    }

    private void tickEvents(MinecraftServer server, boolean enabled) {
        var kiko = enabled ? KikoPlayer.online(server) : null;
        if (kiko == null || !kiko.hasSession()) {
            if (observedPlayer != null) resetEvents();
            if (running.containsKey(KikoWorldEvents.OWNER)) disconnect(KikoWorldEvents.OWNER);
            return;
        }
        if (kiko != observedPlayer) observe(kiko);
        events.configure(service.subscriptions());
        if (!kiko.isAlive()) return;
        events.foodLevel(kiko.getFoodData().getFoodLevel());
        if (running.containsKey(KikoWorldEvents.OWNER)) return;
        long tick = server.getTickCount();
        var batch = events.poll(tick);
        if (batch == null) return;
        try {
            ensureHistory(server);
            var job = new KikoJob<>(KikoWorldEvents.OWNER, batch.prompt(), kiko.createCommandSourceStack(),
                KikoJob.Kind.WORLD_EVENT, false, batch.disabledTools());
            if (startJob(KikoWorldEvents.OWNER, job) == 0) {
                events.backoff(tick);
                long now = System.currentTimeMillis();
                writeHistory(historyPath(server), db -> {
                    var chat = db.active(KikoWorldEvents.OWNER, "世界事件");
                    long turn = db.begin(chat.id(), batch.prompt(), now);
                    db.finish(turn, batch.prompt(), "无法启动事件任务，请检查模型配置和凭据。", "", "skipped", now);
                }).exceptionally(failure -> {
                    LOG.warn("保存未发送的世界事件失败", failure);
                    return null;
                });
            }
        } catch (SQLException | RuntimeException failure) {
            events.backoff(tick);
            LOG.warn("无法启动麦泽事件任务", failure);
        }
    }

    private EventSubscriptions configureEvents(String action, int threshold) throws IOException {
        var rules = service.configureEvents(action, threshold);
        events.configure(rules);
        return rules;
    }

    public int eventCommand(CommandSourceStack source, String action, int threshold) {
        try {
            var rules = configureEvents(action, threshold);
            KikoMessages.send(source, KikoMessages.info(rules.describe()));
            return 1;
        } catch (IOException | IllegalArgumentException failure) {
            KikoMessages.send(source, KikoMessages.error(failure.getMessage()));
            return 0;
        }
    }

    Object eventTool(JsonObject args) {
        try {
            var rules = configureEvents(args.get("action").getAsString(), args.get("threshold").getAsInt());
            return Map.of("subscriptions", rules, "summary", rules.describe());
        } catch (IOException | IllegalArgumentException failure) {
            return Map.of("error", failure.getMessage());
        }
    }

    Object auraTool(KikoJob<CommandSourceStack> job, String name, JsonObject args) {
        if (!service.enabled()) return Map.of("error", "麦泽服务已停用。");
        var actor = KikoPlayer.online(job.source.getServer());
        if (("set_aura".equals(name) || "set_aura_preset".equals(name))
            && (actor == null || !actor.hasSession() || !actor.isAlive()))
            return Map.of("error", "麦泽尚未就位。");
        var previous = aura.current();
        var result = aura.call(job, name, args);
        if (actor != null && !Objects.equals(previous, aura.current())) actor.aura().restore();
        return result;
    }

    public int auraCommand(CommandSourceStack source, String action) {
        if (!"status".equals(action)) {
            if (!"off".equals(action) && !service.enabled()) {
                KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
                return 0;
            }
            aura.override("off".equals(action) ? null : AuraRules.preset(action));
            var actor = KikoPlayer.online(source.getServer());
            if (actor != null) actor.aura().restore();
        }
        KikoMessages.send(source, KikoMessages.info(aura.describe()));
        return 1;
    }

    public int toggleSidebar(CommandSourceStack source, boolean serviceEnabled) {
        return configureSidebar(source, "", serviceEnabled);
    }

    public int configureSidebar(CommandSourceStack source, String option, boolean serviceEnabled) {
        return hud.configureSidebar(source, option, serviceEnabled, running, history);
    }

    public Path configFile() {
        return configFile;
    }

    public boolean cancelByAdmin(MinecraftServer server, String owner) {
        if (owner == null || owner.isBlank()) return false;
        boolean hadWork = running.containsKey(owner) || inboxes.containsKey(owner);
        if (!hadWork) return false;
        disconnect(owner);
        refreshOwnerSidebarNow(server, owner);
        hud.notifyAdminCancelled(server, owner);
        return true;
    }

    public KikoTelemetry activeChatTelemetry(long chatId) {
        if (chatId <= 0) return null;
        for (var job : running.values()) {
            if (job.chatId == chatId) return job.telemetry;
        }
        return null;
    }

    public int adminGoto(CommandSourceStack source, BlockPos pos, int range, KikoNavigator.Travel travel) {
        return KikoCommandRouter.adminGotoStops(this, source, List.of(new KikoNavigator.Stop(pos, range)), travel);
    }

    public int adminGotoRoute(CommandSourceStack source, String rawWaypoints, KikoNavigator.Travel travel) {
        var parsed = KikoNavigator.parseCommandStops(source, rawWaypoints);
        if (parsed.error() != null) {
            KikoMessages.send(source, KikoMessages.error(parsed.error()));
            return 0;
        }
        return KikoCommandRouter.adminGotoStops(this, source, parsed.stops(), travel.withParticles(parsed.particles()));
    }

    public int adminGotoStop(CommandSourceStack source) {
        return KikoCommandRouter.adminGotoStop(entityLease, source);
    }

    public boolean isServiceEnabled() {
        return service.enabled();
    }

    public List<KikoWebServer.LiveJob> liveJobs(MinecraftServer server) {
        Map<String, String> onlineNames = new HashMap<>();
        for (var player : server.getPlayerList().getPlayers()) {
            onlineNames.put(player.getUUID().toString(), player.getGameProfile().name());
        }
        Set<String> owners = new LinkedHashSet<>(running.keySet());
        owners.addAll(inboxes.keySet());
        var list = new ArrayList<KikoWebServer.LiveJob>(owners.size());
        for (String owner : owners) {
            var job = running.get(owner);
            var inbox = inboxes.get(owner);
            int waiting = inbox == null ? 0 : inbox.messages.size();
            boolean online = "console".equals(owner) || onlineNames.containsKey(owner);
            String name = onlineNames.getOrDefault(owner, "");
            if (name.isEmpty() && job != null) name = ownerName(job.source);
            if (name.isEmpty() && inbox != null && !inbox.messages.isEmpty()) name = ownerName(inbox.messages.peek().source());
            if (job != null) {
                var tok = job.inputTokens;
                list.add(new KikoWebServer.LiveJob(
                    owner, name, online, job.kind.name(), job.chatId, job.turn,
                    job.prompt, job.model == null ? "" : job.model,
                    job.activity, job.progress(), job.modelRound, job.elapsedSeconds(),
                    job.queued(), waiting, tok.value(), tok.estimated()
                ));
            } else if (waiting > 0) {
                var head = inbox.messages.peek();
                list.add(new KikoWebServer.LiveJob(
                    owner, name, online, "INBOX", 0L, 0L,
                    head == null ? "" : head.text(), "",
                    "正在理解新消息", "正在理解新消息 · 待分流 " + waiting + " 条",
                    0, 0L, List.of(), waiting
                ));
            }
        }
        return list;
    }

    public static JsonObject baselineRequest(String model, KikoAiConfig config, KikoTools tools, JsonArray input) {
        return baselineRequest(model, config, tools, input, true);
    }

    static JsonObject baselineRequest(String model, KikoAiConfig config, KikoTools tools, JsonArray input,
                                      boolean agentAvailable) {
        tools.includePreviewTools(agentAvailable, config.maxWorkers());
        var dummyJob = new KikoJob<>("baseline", "", null, KikoJob.Kind.QUESTION);
        dummyJob.config = config;
        dummyJob.model = model;
        dummyJob.startWork = () -> {};
        tools.syncModelRouting(config, model);
        return KikoAgent.request(model, config, tools, dummyJob, input, config.webSearch(),
            config.maxToolCalls() > 0 ? config.maxToolCalls() : -1);
    }

    public static String serviceStatus(MinecraftServer server, boolean enabled) {
        if (!enabled) return "已停用";
        var player = KikoPlayer.online(server);
        if (player == null || !player.hasSession()) return "等待上线";
        return player.isDeadOrDying() ? "等待复活" : "在线";
    }

    public static Path historyPath(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("kiko-chats.sqlite3");
    }

    public int publicMessage(CommandSourceStack source, String text) {
        return dispatchMessage(source, text, true);
    }

    public int message(CommandSourceStack source, String text) {
        return dispatchMessage(source, text, false);
    }

    private int dispatchMessage(CommandSourceStack source, String text, boolean publicChat) {
        if (!service.enabled()) {
            KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
            return 0;
        }
        String owner = ownerId(source);
        var target = running.get(owner);
        if(AgentInteractions.match(this,source,text))return 1;
        if (target == null && !inboxes.containsKey(owner)) return accept(source, Action.ASK, text, 0, publicChat);
        var inbox = inboxes.computeIfAbsent(owner, ignored -> new Inbox());
        if (inbox.messages.size() >= 16) {
            KikoMessages.send(source, KikoMessages.warn("等待理解的新消息已满（上限 16 条），请稍后再试。"));
            return 0;
        }
        inbox.messages.add(new Incoming(source, text, target, publicChat));
        if (inbox.worker == null) readInbox(owner, inbox);
        return 1;
    }

    /**
     * 在后台已有运行中任务时，通过意图分类模型判断新发来的消息属于中途引导、查询进度、取消还是独立新待办。
     */
    private void readInbox(String owner, Inbox inbox) {
        Incoming next;
        // 只有到达时就没有目标的消息才是独立提问。分流排队期间可能已经切换了任务。
        while ((next = inbox.messages.peek()) != null && next.target() == null) {
            inbox.messages.remove();
            accept(next.source(), Action.ASK, next.text(), 0, next.publicChat());
        }
        if (next == null) {
            inboxes.remove(owner, inbox);
            return;
        }
        var message = next;
        var target = message.target();
        var server = message.source().getServer();
        String progress = target.progress();
        inbox.worker = Thread.ofVirtual().start(() -> {
            var telemetry = new KikoTelemetry("intent");
            KikoIntent decision = null;
            String error = null;
            try {
                decision = KikoIntent.whileBusy(message.text(), target.prompt, progress,
                    target.config, OpenAi.transport(target.config), telemetry);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception failed) {
                LOG.warn("麦泽理解忙时新消息失败 (玩家: {})", ownerName(message.source()), failed);
                error = "新消息未处理：" + failed.getMessage();
            }
            var intent = decision;
            var failure = error;
            server.execute(() -> {
                recordStats(owner, ownerName(message.source()), target, telemetry);
                if (inboxes.get(owner) != inbox) return;
                inbox.messages.remove();
                var current = running.get(owner);
                if (failure != null) {
                    KikoMessages.send(message.source(), KikoMessages.error(failure));
                    if (message.source().getPlayer() != null) hud.status(message.source(), current, failure, ChatFormatting.RED);
                } else if (current != target && targetsRunningJob(intent.action())) {
                    KikoMessages.send(message.source(), KikoMessages.warn("你发消息时的任务已经结束。"));
                } else if (intent.action() == Action.CANCEL) {
                    cancelJob(owner);
                    refreshOwnerSidebarNow(server, owner);
                    KikoMessages.send(message.source(), KikoMessages.warn("已取消当前任务并清空待办。"));
                } else if (intent.action() == Action.ASK) {
                    accept(message.source(), Action.ASK, message.text(), 0, message.publicChat());
                } else {
                    accept(message.source(), intent.action(),
                        intent.action() == Action.STEER ? message.text() : intent.argument(), intent.number(), false);
                }
                if (inboxes.get(owner) == inbox) readInbox(owner, inbox);
            });
        });
    }

    static boolean targetsRunningJob(Action action) {
        return action == Action.STEER || action == Action.CANCEL || action == Action.PROGRESS;
    }

    public int accept(CommandSourceStack source, Action action, String argument, long number) {
        return accept(source, action, argument, number, false);
    }

    public int accept(CommandSourceStack source, Action action, String argument, long number, boolean publicReply) {
        return KikoCommandRouter.accept(this, source, action, argument, number, publicReply);
    }

    /**
     * 启动新的玩家问答、手动摘要压缩或上下文详情统计虚拟线程任务。
     */
    int startJob(String owner, KikoJob<CommandSourceStack> job) throws SQLException {
        var source = job.source;
        var externalCaller = KikoExternalBridge.lookup(source);
        if (externalCaller != null) {
            job.externalPlatform = externalCaller.platformLabel();
            job.externalUserName = externalCaller.rawUserName();
        }
        boolean hasAutoIdleSession = source.getPlayer() != null || externalCaller != null;
        boolean compact = job.kind == KikoJob.Kind.COMPACT;
        boolean inspect = job.kind == KikoJob.Kind.CONTEXT;
        boolean question = job.kind == KikoJob.Kind.QUESTION;
        boolean event = job.kind == KikoJob.Kind.WORLD_EVENT;
        KikoHistory.Chat chat;
        int pending;
        KikoAiConfig config;
        try {
            config = KikoAiConfig.load(configFile);
            if (question || event) config.requireCredentials();
            if (event) {
                chat = null;
            } else if(job.continuation!=null) {
                if(!history.ownsChat(owner,job.chatId))throw new IOException("原对话已删除。");
                chat=new KikoHistory.Chat(job.chatId);
            } else if (question || inspect) {
                chat = !hasAutoIdleSession ? history.findActive(owner)
                    : history.inputChat(owner, config.conversationIdleMinutes(), job.receivedAt);
            } else {
                chat = history.findActive(owner);
            }
            pending = compact && chat != null ? history.counts(chat.id(), Long.MAX_VALUE).pending() : 0;
            if (pending > 0) config.requireCredentials();
        } catch (IOException invalid) {
            if (event) {
                LOG.warn("麦泽事件任务未启动，{}", invalid.getMessage());
                return 0;
            }
            String message = "任务未开始。" + invalid.getMessage();
            if (!job.queued().isEmpty()) message += " 后续待办已清空。";
            job.discardPending();
            KikoMessages.send(source, KikoMessages.error(message));
            return 0;
        }
        String model = config.defaultModel();
        job.config = config;
        job.model = model;
        var server = source.getServer();
        if (question) {
            job.progressSink = noteText -> server.execute(() -> {
                if (running.get(owner) == job && !job.finishingOffline()) hud.progressNote(source, job, noteText);
            });
        }
        var historyFile = historyPath(server);
        if (chat != null) job.chatId = chat.id();
        if (question || event) {
            job.startWork = () -> {
                try {
                    server.submit(() -> {
                        if (running.get(owner) != job) throw new CancellationException();
                        return recordQuestion(owner, job);
                    }).thenCompose(registered -> registered).get();
                } catch (ExecutionException failure) {
                    throw new IOException("无法登记当前对话。", failure.getCause());
                }
            };
        }
        var memory = KikoTools.configuredPath("KIKO_MEMORY_DB", Path.of("kiko-memory.sqlite3"));
        String callerName = ownerName(source);
        SkillCatalog fullCatalog = skillService.ensureSkills();
        SkillCatalog initialScoped = fullCatalog == null ? null : fullCatalog.forOwner(owner, callerName);
        var jobCatalogRef = new AtomicReference<>(initialScoped);
        KikoTools.LiveTool live = KikoJobRunner.buildLiveToolExecutor(this, server, owner, source, job);
        var ready = question || event ? service.requestPlayer(server) : CompletableFuture.<Void>completedFuture(null);
        job.worker = Thread.ofVirtual().unstarted(() ->
            KikoJobRunner.executeJobWorker(this, owner, callerName, externalCaller, hasAutoIdleSession,
                compact, inspect, question, chat, pending, config, model, server, historyFile, memory, jobCatalogRef, live, job, ready));
        running.put(owner, job);
        // 事件从派发时就可查看，保留 startWork 以允许首轮调用管理工具。
        if (event) recordQuestion(owner, job);
        job.worker.start();
        if (event) return 1;
        if (source.getPlayer() != null) hud.status(source, job, "已接到任务。");
        if (externalCaller == null) {
            if(job.continuation!=null){
                KikoMessages.send(source,KikoMessages.info("正在继续对话 #"+job.chatId+" · 任务 #"+job.continuation.task()));
            }else if (question && !job.publicReply) {
                KikoMessages.send(source, KikoMessages.taskAccepted(job.prompt));
            } else if (compact) {
                KikoMessages.send(source, KikoMessages.info("正在归纳压缩当前对话摘要…"));
            }
        }
        refreshOwnerSidebarNow(server, owner);
        return 1;
    }

    CompletableFuture<Void> recordQuestion(String owner, KikoJob<CommandSourceStack> job) {
        if (job.registration != null) return job.registration;
        boolean event = job.kind == KikoJob.Kind.WORLD_EVENT;
        String name = event ? "世界事件" : ownerName(job.source);
        boolean autoIdle = !event && job.continuation==null && (job.source.getPlayer() != null || KikoExternalBridge.lookup(job.source) != null);
        boolean startNew = autoIdle && !history.hasRecentActivity(owner, job.config.conversationIdleMinutes(), job.receivedAt);
        if (autoIdle && !job.finishingOffline()) history.playerActive(owner, job.receivedAt);
        hud.invalidateSidebarHistory(owner);
        job.registration = writeHistory(historyPath(job.source.getServer()), db -> {
            if (job.cancelled && !event) throw new CancellationException();
            if(job.continuation!=null){
                if(!db.ownsChat(owner,job.chatId))throw new SQLException("原对话已删除，禁止转入其他对话。");
                job.turn=db.begin(job.chatId,job.prompt);
                return;
            }
            if (startNew) db.select(owner, name, 0);
            var active = db.active(owner, name);
            long turn = db.begin(active.id(), job.prompt);
            job.chatId = active.id();
            job.turn = turn;
        });
        return job.registration;
    }

    void continueQueued(String owner, KikoJob<CommandSourceStack> finished) throws SQLException {
        var next = finished.next();
        if (next == null) return;
        var active = running.get(owner);
        if (active == null) {
            startJob(owner, next);
            return;
        }
        // 空闲态触发的管理动作（如手动压缩或查看上下文）可能先于排队问题立项，将剩余待办转挂到新任务后方。
        while (next != null) {
            if (active.enqueue(next.prompt, next.source, next.kind, next.publicReply) == 0) {
                KikoMessages.send(next.source, KikoMessages.warn("你的个人待办队列已满（上限 16 项）。"));
            }
            next = next.next();
        }
    }

    public CompletableFuture<Suggestions> suggestSkills(SuggestionsBuilder builder, boolean onlyDeletable) {
        return skillService.suggestSkills(builder, onlyDeletable);
    }

    public CompletableFuture<Suggestions> suggestSkillScopeTargets(CommandSourceStack source, SuggestionsBuilder builder) {
        return skillService.suggestSkillScopeTargets(source, builder);
    }

    public String manageSkillByAdmin(String action, String name) {
        return manageSkillByAdmin(action, name, "", "", null);
    }

    public String manageSkillByAdmin(String action, String name, String description, String instructions) {
        return manageSkillByAdmin(action, name, description, instructions, null);
    }

    public String manageSkillByAdmin(String action, String name, String description, String instructions,
                                     List<String> allowedUsers) {
        return skillService.manageSkillByAdmin(action, name, description, instructions, allowedUsers);
    }
}
