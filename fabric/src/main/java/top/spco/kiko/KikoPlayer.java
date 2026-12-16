package top.spco.kiko;

import top.spco.kiko.config.KikoSettings;
import top.spco.kiko.world.KikoAura;
import top.spco.kiko.world.KikoBlockInteract;
import top.spco.kiko.world.KikoConsume;
import top.spco.kiko.world.KikoElytra;
import top.spco.kiko.world.KikoNavigator;
import top.spco.kiko.world.KikoVillagers;
import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.UnconfiguredPipelineHandler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.FilteredText;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.mixin.ServerGamePacketListenerAccessor;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * 麦泽本体与并行工作分身（{@code Kiko_*}）的服务端虚拟玩家实体。
 *
 * <p>通过 Netty {@link EmbeddedChannel} 建立内存态本地会话，完整参与原版区块加载、背包存档、物理移动、
 * 跨维传送、头顶自定义名称牌渲染以及原版聊天广播管线。
 */
public final class KikoPlayer extends ServerPlayer {
    public static final String NAME = "Kiko";
    public static final String WORKER_PREFIX = "Kiko_";
    // 独立身份使助手、名为 Kiko 的真人和皮肤作者各自使用自己的玩家存档。
    public static final UUID ID = UUID.fromString("48d99507-0abe-49ed-b8b2-4e71798954bc");
    private static volatile Property cachedSkin;
    // ServerPlayer 继承了 WaypointTransmitter.Connection 嵌套接口，此处须显式指向网络层 Connection。
    private final net.minecraft.network.Connection local;
    private final boolean worker;
    private final KikoNameStyle.VirtualNametag virtualNametag;
    private Component cachedStyledDisplayName;
    private int cachedStyledDisplayNameTick = Integer.MIN_VALUE;
    private boolean formattingDisplayName;
    private Vec3 pendingMotion;
    private TeleportTransition respawnAt;
    private BiConsumer<Attack, Entity> attackListener;
    private final KikoAura aura = new KikoAura(this);

    public KikoAura aura() {
        return aura;
    }

    @Override
    public void die(DamageSource source) {
        aura.restore();
        super.die(source);
    }

    public record Attack(UUID attacker_uuid, String attacker_type, String attacker_name, float damage, String damage_type,
                         float raw_damage, float health_lost, float absorption_lost,
                         UUID direct_entity_uuid, String direct_entity_type) {}

    public void onAttack(BiConsumer<Attack, Entity> listener) {
        if (!worker) attackListener = listener;
    }

    // 在原版伤害结算后、死亡保护或重生前取差值。护甲减免、无敌帧和完全格挡不会虚报伤害。
    @Override
    protected void actuallyHurt(ServerLevel level, DamageSource source, float amount) {
        float health = getHealth();
        float absorption = getAbsorptionAmount();
        super.actuallyHurt(level, source, amount);
        float lost = Math.max(0, health - getHealth());
        float absorbed = Math.max(0, absorption - getAbsorptionAmount());
        KikoElytra.recordDamage(this, source, lost + absorbed);
        if (attackListener == null || amount <= 0 || !Float.isFinite(amount)) return;
        var direct = source.getDirectEntity();
        var attacker = source.getEntity() != null ? source.getEntity() : direct;
        if (attacker == null || attacker == this) return;
        if (lost + absorbed <= 0) return;
        attackListener.accept(new Attack(attacker.getUUID(), EntityType.getKey(attacker.getType()).toString(),
            attacker instanceof ServerPlayer player ? player.getGameProfile().name() : null,
            lost + absorbed, source.typeHolder().getRegisteredName(), amount, lost, absorbed,
            direct == null ? null : direct.getUUID(), direct == null ? null : EntityType.getKey(direct.getType()).toString()), attacker);
    }

    private KikoPlayer(MinecraftServer server, ServerLevel level, GameProfile profile,
                       ClientInformation clientInformation, net.minecraft.network.Connection local, boolean worker) {
        super(server, level, profile, clientInformation);
        this.local = local;
        this.worker = worker;
        this.virtualNametag = new KikoNameStyle.VirtualNametag(this);
        getEntityData().set(DATA_PLAYER_MODE_CUSTOMISATION, (byte) 0x7f);
    }

    public boolean isWorker() {
        return worker;
    }

    /**
     * 仅供本次待命期间的条件检查使用。只保存标识与数量，不保留服务器实体、物品栈或世界引用。
     *
     * @param location 下线前的位置与朝向
     * @param items 按物品 ID 汇总的背包数量
     * @param equipment 各装备栏的物品 ID
     */
    public record IdleState(KikoSettings.Spawn location, Map<String, Integer> items, Map<EquipmentSlot, String> equipment) {
        public IdleState {
            items = Map.copyOf(items);
            equipment = Map.copyOf(equipment);
        }
    }

    /** 在回收工作分身和还原临时手持物之后记录待命状态。 */
    IdleState idleState() {
        var location = new KikoSettings.Spawn(level().dimension().identifier().toString(),
            getX(), getY(), getZ(), getYRot(), getXRot());
        var items = new HashMap<String, Integer>();
        var inventory = getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            var stack = inventory.getItem(i);
            if (!stack.isEmpty()) items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),
                stack.getCount(), Integer::sum);
        }
        var equipment = new EnumMap<EquipmentSlot, String>(EquipmentSlot.class);
        for (var slot : EquipmentSlot.VALUES) {
            var stack = getItemBySlot(slot);
            equipment.put(slot, stack.isEmpty() ? "minecraft:air" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
        }
        return new IdleState(location, items, equipment);
    }

    public static boolean isReservedName(String raw) {
        if (raw == null) return false;
        String trimmed = raw.strip();
        return trimmed.equalsIgnoreCase(NAME)
            || trimmed.regionMatches(true, 0, WORKER_PREFIX, 0, WORKER_PREFIX.length());
    }

    public static KikoPlayer online(MinecraftServer server) {
        return server.getPlayerList().getPlayer(ID) instanceof KikoPlayer player && !player.worker ? player : null;
    }

    public static List<KikoPlayer> onlineWorkers(MinecraftServer server) {
        var list = new ArrayList<KikoPlayer>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p instanceof KikoPlayer kp && kp.worker) {
                list.add(kp);
            }
        }
        return list;
    }

    public static void checkAvailable(MinecraftServer server) throws IOException {
        var players = server.getPlayerList();
        if (players.getPlayerByName(NAME) != null || players.getPlayer(ID) != null) {
            throw new IOException("已有玩家使用 Kiko 的名字或 UUID。");
        }
    }

    static ServerLevel validateSpawnLevel(MinecraftServer server, KikoSettings.Spawn point) throws IOException {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(point.dimension())));
        var pos = BlockPos.containing(point.x(), point.y(), point.z());
        if (level == null || !level.isInWorldBounds(pos)) throw new IOException("出生点所在维度或坐标无效。");
        return level;
    }

    private static ServerLevel loadSpawnLevel(MinecraftServer server, KikoSettings.Spawn point) throws IOException {
        var level = validateSpawnLevel(server, point);
        level.getChunkAt(BlockPos.containing(point.x(), point.y(), point.z()));
        return level;
    }

    private static Property loadSkinProperty() throws IOException {
        Property existing = cachedSkin;
        if (existing != null) return existing;
        Properties skin = new Properties();
        try (var input = KikoPlayer.class.getResourceAsStream("/kiko-skin.properties")) {
            if (input == null) throw new IOException("模组缺少 zhMCW_Kiko 皮肤资料。");
            skin.load(input);
        }
        var loaded = new Property("textures", skin.getProperty("value"), skin.getProperty("signature"));
        cachedSkin = loaded;
        return loaded;
    }

    public static void spawn(MinecraftServer server, KikoSettings.Spawn point) throws IOException {
        var players = server.getPlayerList();
        var level = loadSpawnLevel(server, point);
        var textures = loadSkinProperty();
        var profile = new GameProfile(ID, NAME, new PropertyMap(ImmutableMultimap.of("textures", textures)));
        var local = new net.minecraft.network.Connection(PacketFlow.SERVERBOUND);
        initPacketContext(local, server, profile);
        var player = new KikoPlayer(server, level, profile, ClientInformation.createDefault(), local, false);
        players.loadPlayerData(player.nameAndId()).ifPresent(tag ->
            player.load(TagValueInput.create(ProblemReporter.DISCARDING, server.registryAccess(), tag)));
        if (!player.isAlive()) {
            player.setHealth(player.getMaxHealth());
            player.deathTime = 0;
            player.clearFire();
            player.removeAllEffects();
            player.setAirSupply(player.getMaxAirSupply());
        }
        player.resetFallDistance();
        player.setDeltaMovement(Vec3.ZERO);
        player.snapTo(point.x(), point.y(), point.z(), point.yaw(), point.pitch());
        connectPlayer(players, local, profile, player);
    }

    public static KikoPlayer spawnWorker(MinecraftServer server, String workerName, ServerLevel level,
                                         Vec3 pos, float yaw, float pitch) throws IOException {
        return spawnWorker(server, null, workerName, level, pos, yaw, pitch);
    }

    public static KikoPlayer spawnWorker(MinecraftServer server, UUID preferredId, String workerName, ServerLevel level,
                                         Vec3 pos, float yaw, float pitch) throws IOException {
        if (workerName == null || !workerName.matches("Kiko_[A-Za-z0-9_]{1,11}")) {
            throw new IOException("无效的工作分身名称：" + workerName);
        }
        var players = server.getPlayerList();
        if (players.getPlayerByName(workerName) != null) {
            throw new IOException("工作分身 " + workerName + " 已在线。");
        }
        BlockPos blockPos = BlockPos.containing(pos.x, pos.y, pos.z);
        if (level == null || !level.isInWorldBounds(blockPos)) {
            throw new IOException("分身生成位置超出世界范围。");
        }
        level.getChunkAt(blockPos);
        UUID workerId = preferredId;
        if (workerId == null || workerId.equals(ID) || players.getPlayer(workerId) != null) {
            do {
                workerId = UUID.randomUUID();
            } while (workerId.equals(ID) || players.getPlayer(workerId) != null);
        }

        var textures = loadSkinProperty();
        var profile = new GameProfile(workerId, workerName, new PropertyMap(ImmutableMultimap.of("textures", textures)));
        var local = new net.minecraft.network.Connection(PacketFlow.SERVERBOUND);
        initPacketContext(local, server, profile);
        var player = new KikoPlayer(server, level, profile, ClientInformation.createDefault(), local, true);
        player.resetFallDistance();
        player.setDeltaMovement(Vec3.ZERO);
        player.snapTo(pos.x, pos.y, pos.z, yaw, pitch);
        connectPlayer(players, local, profile, player);
        return player;
    }

    /**
     * 挂载本地 {@link EmbeddedChannel} 并将虚拟玩家正式注册进服务端玩家列表。
     */
    private static void connectPlayer(PlayerList players,
                                      net.minecraft.network.Connection local,
                                      GameProfile profile,
                                      KikoPlayer player) throws IOException {
        var channel = new EmbeddedChannel(new UnconfiguredPipelineHandler.Inbound(),
            new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
                    // 玩家攻击发出速度包后会还原服务端速度，等下一拍再应用收到的击退。
                    if (message instanceof ClientboundSetEntityMotionPacket motion
                        && local.getPacketListener() instanceof ServerGamePacketListenerImpl listener
                        && listener.player instanceof KikoPlayer current && motion.id() == current.getId()) {
                        current.pendingMotion = motion.movement();
                    }
                    if (message instanceof Packet<?>) promise.setSuccess();
                    else super.write(ctx, message, promise);
                }
            }, local) {
                @Override protected SocketAddress remoteAddress0() { return new InetSocketAddress("127.0.0.1", 0); }
            };
        try {
            players.placeNewPlayer(local, player, CommonListenerCookie.createInitial(profile, false));
            if (!local.isConnected() || player.isRemoved()) {
                throw new IOException(profile.name() + " 的入服连接被关闭，请检查服务端日志。");
            }
            // 非生存服切换模式时会广播玩家信息，必须等 placeNewPlayer 建好 connection。
            if (player.isWorker()) player.setGameMode(GameType.SURVIVAL);
            player.getEntityData().set(DATA_PLAYER_MODE_CUSTOMISATION, (byte) 0x7f);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            player.connection.resetPosition();
            player.refreshExternalDisplayStyle();
        } catch (IOException | RuntimeException failure) {
            if (players.getPlayer(profile.id()) == player) player.leave();
            channel.finishAndReleaseAll();
            throw failure;
        }
    }

    /**
     * 为 Fabric Networking API 注入服务端与玩家档案上下文，兼容监听入服握手的第三方模组。
     */
    @SuppressWarnings("unchecked")
    public static void initPacketContext(net.minecraft.network.Connection connection, MinecraftServer server, GameProfile profile) {
        if (!(connection instanceof PacketContextProvider provider)) return;
        PacketContext ctx;
        try {
            ctx = provider.getPacketContext();
        } catch (UnsupportedOperationException unmixed) {
            return;
        }
        if (ctx == null) return;
        if (server != null) {
            if (ctx.get(PacketContext.SERVER_INSTANCE) == null) {
                ctx.set((PacketContext.Key<MinecraftServer>) PacketContext.SERVER_INSTANCE, server);
            }
            if (ctx.get(PacketContext.REGISTRY_ACCESS) == null) {
                ctx.set((PacketContext.Key<RegistryAccess>) PacketContext.REGISTRY_ACCESS, server.registryAccess());
            }
        }
        if (profile != null && ctx.get(PacketContext.GAME_PROFILE) == null) {
            ctx.set((PacketContext.Key<GameProfile>) PacketContext.GAME_PROFILE, profile);
        }
    }

    public KikoPlayer recreateForRespawn(ServerPlayer replacement) {
        var player = new KikoPlayer(replacement.level().getServer(), replacement.level(), replacement.getGameProfile(),
            replacement.clientInformation(), local, worker);
        player.attackListener = attackListener;
        return player;
    }

    public boolean hasSession() {
        return local.isConnected() && (!isRemoved() || isDeadOrDying());
    }

    /**
     * 通过原版玩家聊天通道向全服广播过滤与装饰后的公屏回复。
     */
    public void speak(FilteredText text, Component content) {
        if (text.mask().isFullyFiltered()) return;
        Component shown = text.mask().isEmpty() ? content : text.mask().applyWithFormatting(text.raw());
        var decorated = level().getServer().getChatDecorator().decorate(this, shown);
        var message = PlayerChatMessage.system(text.raw()).withUnsignedContent(decorated).filter(text.mask());
        KikoNameStyle.attachStyledChatBaseInput(message, shown);
        ((ServerGamePacketListenerAccessor) connection).kiko$broadcastChatMessage(message);
    }

    @Override
    public Component getDisplayName() {
        Component vanilla = super.getDisplayName();
        if (formattingDisplayName) {
            return vanilla;
        }
        var srv = level().getServer();
        if (srv == null || !srv.isSameThread()) {
            return cachedStyledDisplayName != null ? cachedStyledDisplayName : vanilla;
        }
        if (cachedStyledDisplayName != null && cachedStyledDisplayNameTick == this.tickCount) {
            return cachedStyledDisplayName;
        }
        formattingDisplayName = true;
        try {
            Component resolved = KikoNameStyle.resolveDisplayName(this, vanilla);
            cachedStyledDisplayName = resolved != null ? resolved : vanilla;
            cachedStyledDisplayNameTick = this.tickCount;
            return cachedStyledDisplayName;
        } finally {
            formattingDisplayName = false;
        }
    }

    @Override
    public Component getTabListDisplayName() {
        Component fromMods = super.getTabListDisplayName();
        if (fromMods != null) return fromMods;
        Component display = getDisplayName();
        return KikoNameStyle.hasCustomVisualStyle(display, getScoreboardName()) ? display : null;
    }

    public void refreshExternalDisplayStyle() {
        KikoNameStyle.refreshStyledChatCache(this);
        cachedStyledDisplayNameTick = Integer.MIN_VALUE;
        virtualNametag.forceRefresh();
    }

    @Override
    public void startSeenByPlayer(ServerPlayer viewer) {
        super.startSeenByPlayer(viewer);
        virtualNametag.onStartTracking(viewer);
    }

    @Override
    public void stopSeenByPlayer(ServerPlayer viewer) {
        virtualNametag.onStopTracking(viewer);
        super.stopSeenByPlayer(viewer);
    }

    public boolean readyToRespawn() {
        return isDeadOrDying() && (isRemoved() || level().getGameRules().get(GameRules.IMMEDIATE_RESPAWN));
    }

    public void respawn(MinecraftServer server, KikoSettings.Spawn point) throws IOException {
        var level = loadSpawnLevel(server, point);
        respawnAt = new TeleportTransition(level, new Vec3(point.x(), point.y(), point.z()), Vec3.ZERO,
            point.yaw(), point.pitch(), TeleportTransition.DO_NOTHING);
        try {
            connection.handleClientCommand(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
        } finally {
            respawnAt = null;
        }
    }

    @Override public TeleportTransition findRespawnPositionAndUseSpawnBlock(boolean consume,
                                                                           TeleportTransition.PostTeleportTransition post) {
        return respawnAt != null ? respawnAt : super.findRespawnPositionAndUseSpawnBlock(consume, post);
    }

    @Override
    public void showEndCredits() {
        super.showEndCredits();
        if (wonGame && connection != null) {
            connection.handleClientCommand(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            if (connection.player instanceof KikoPlayer respawned) {
                respawned.refreshExternalDisplayStyle();
            }
        }
    }

    @Override
    public ServerPlayer teleport(TeleportTransition transition) {
        ServerPlayer result = super.teleport(transition);
        if (result != null && connection != null) {
            if (result.wonGame) {
                connection.handleClientCommand(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
                connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
                return connection.player;
            }
            if (result.isChangingDimension()) {
                result.hasChangedDimension();
            }
            connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            connection.resetPosition();
        }
        return result;
    }

    public void leave() {
        leave("麦泽服务已停止");
    }

    /** 断开虚拟连接并交由原版保存玩家数据，日志区分按需下线与停用服务。 */
    void leave(String reason) {
        aura.restore();
        KikoElytra.cancel(this);
        KikoConsume.cancel(this);
        KikoVillagers.cancel(this);
        KikoBlockInteract.cancel(this);
        KikoNavigator.cancel(this);
        stopNavigationInput();
        virtualNametag.destroyAll();
        if (local.isConnected()) {
            local.disconnect(Component.literal(reason));
            local.handleDisconnection();
        }
        var players = level().getServer().getPlayerList();
        // 入服回调已踢出 Kiko 时，原版流程仍可能把它加回玩家列表。
        if (players.getPlayer(getUUID()) == this) players.remove(this);
    }

    public void applyNavigationInput(float forward, float strafe, float yaw, float pitch,
                              boolean jump, boolean sprint, boolean sneak) {
        setYRot(yaw);
        setYHeadRot(yaw);
        setXRot(pitch);
        zza = forward;
        xxa = strafe;
        setJumping(jump);
        setSprinting(sprint);
        setShiftKeyDown(sneak);
    }

    public void stopNavigationInput() {
        zza = 0;
        xxa = 0;
        yya = 0;
        setJumping(false);
        setSprinting(false);
        setShiftKeyDown(false);
    }

    @Override public boolean isClientAuthoritative() { return false; }

    @Override public void tick() {
        int serverTicks = level().getServer().getTickCount();
        if (serverTicks % 10 == 0) {
            connection.resetPosition();
            level().getChunkSource().move(this);
        }
        if (serverTicks % 100 == 0) {
            KikoNameStyle.refreshStyledChatCache(this);
            cachedStyledDisplayNameTick = Integer.MIN_VALUE;
        }
        super.tick();
        if (pendingMotion != null) {
            setDeltaMovement(pendingMotion);
            pendingMotion = null;
        }
        KikoNavigator.tickPlayer(this);
        var before = position();
        doTick();
        if (!isRemoved() && !position().equals(before)) level().getChunkSource().move(this);
        if (!isRemoved() && serverTicks % 10 == 0) {
            virtualNametag.tick();
        }
    }
}
