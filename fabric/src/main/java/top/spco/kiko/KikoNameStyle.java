package top.spco.kiko;

import io.netty.buffer.Unpooled;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;
import org.joml.Vector3f;
import top.spco.kiko.mixin.DisplayAccessor;
import top.spco.kiko.mixin.TextDisplayAccessor;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 麦泽与工作分身的自定义名称样式解析器及头顶虚拟名称牌（{@link Display.TextDisplay}）同步器。
 *
 * <p>兼容 StyledChat 与 LuckPerms 显示名模板（支持渐变色与十六进制颜色标签），并在头顶通过骑乘虚拟展示实体
 * 突破原版玩家计分板名称牌仅支持纯色前缀后缀的限制。
 */
public final class KikoNameStyle {
    private static final Pattern GRADIENT_TAG = Pattern.compile(
        "<(?:gr|gradient)(?:\\s+|:)([^>]+)>(.*?)</(?:gr|gradient)>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern COLOR_TAG = Pattern.compile(
        "<(?:color\\s+|c:|#)?(#[0-9a-fA-F]{6})>(.*?)</(?:color|c|#[0-9a-fA-F]{6})?>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HEX_STOP = Pattern.compile("#([0-9a-fA-F]{6})");

    private static final MethodHandle STYLED_CHAT_GET_DISPLAY_NAME;
    private static final MethodHandle STYLED_CHAT_UPDATE_STYLE;
    private static final MethodHandle STYLED_CHAT_SET_MSG_ARG;

    static {
        MethodHandle getDisplay = null;
        MethodHandle updateStyle = null;
        MethodHandle setMsgArg = null;
        if (FabricLoader.getInstance().isModLoaded("styledchat")) {
            try {
                var lookup = MethodHandles.publicLookup();
                Class<?> stylesCls = Class.forName("eu.pb4.styledchat.StyledChatStyles");
                getDisplay = lookup.findStatic(stylesCls, "getDisplayName",
                    MethodType.methodType(Component.class, ServerPlayer.class, Component.class));
                Class<?> utilsCls = Class.forName("eu.pb4.styledchat.StyledChatUtils");
                updateStyle = lookup.findStatic(utilsCls, "updateStyle",
                    MethodType.methodType(void.class, ServerPlayer.class));
                Class<?> extMsgCls = Class.forName("eu.pb4.styledchat.ducks.ExtPlayerChatMessage");
                setMsgArg = lookup.findVirtual(extMsgCls, "styledChat_setArg",
                    MethodType.methodType(void.class, String.class, Component.class));
            } catch (Throwable ignored) {
            }
        }
        STYLED_CHAT_GET_DISPLAY_NAME = getDisplay;
        STYLED_CHAT_UPDATE_STYLE = updateStyle;
        STYLED_CHAT_SET_MSG_ARG = setMsgArg;
    }

    private KikoNameStyle() {}

    public static Component resolveDisplayName(ServerPlayer player, Component vanillaDisplayName) {
        if (STYLED_CHAT_GET_DISPLAY_NAME != null) {
            try {
                Component styled = (Component) STYLED_CHAT_GET_DISPLAY_NAME.invoke(player, vanillaDisplayName);
                if (styled != null && !styled.getString().isEmpty()) {
                    return styled;
                }
            } catch (Throwable ignored) {
            }
        }
        if (FabricLoader.getInstance().isModLoaded("luckperms")) {
            String template = LpMetaLookup.displayNameTemplate(player);
            if (template != null && !template.isBlank()) {
                Component parsed = parseSimpleDisplayTemplate(template, player.getGameProfile().name(), vanillaDisplayName.getStyle());
                if (parsed != null) return parsed;
            }
        }
        return vanillaDisplayName;
    }

    public static void refreshStyledChatCache(ServerPlayer player) {
        if (STYLED_CHAT_UPDATE_STYLE != null) {
            try {
                STYLED_CHAT_UPDATE_STYLE.invoke(player);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void attachStyledChatBaseInput(PlayerChatMessage message, Component formattedContent) {
        if (STYLED_CHAT_SET_MSG_ARG == null || message == null || formattedContent == null) return;
        try {
            // 使用 TranslatableContents("%s", formattedContent) 包装富文本组件，使 StyledChat 识别为非空内容，
            // 在套用 <Kiko> 名称样式的同时原样保留麦泽的多行 Markdown 排版。
            Component nonPlainWrapper = Component.translatable("%s", formattedContent);
            STYLED_CHAT_SET_MSG_ARG.invoke(message, "base_input", nonPlainWrapper);
        } catch (Throwable ignored) {
        }
    }

    public static boolean hasCustomVisualStyle(Component candidate, String plainName) {
        if (candidate == null) return false;
        if (!plainName.equals(candidate.getString())) return true;
        boolean[] styled = {false};
        candidate.visit((style, part) -> {
            if (part.isEmpty()) return Optional.empty();
            if (style.getColor() != null || style.getShadowColor() != null
                || style.isBold() || style.isItalic()
                || style.isUnderlined() || style.isStrikethrough() || style.isObfuscated()) {
                styled[0] = true;
                return Optional.of(Boolean.TRUE);
            }
            return Optional.empty();
        }, Style.EMPTY);
        return styled[0];
    }

    public static Component stripInteractiveEvents(Component src) {
        if (src == null) return Component.empty();
        var out = Component.empty();
        src.visit((style, part) -> {
            if (!part.isEmpty()) {
                Style clean = style
                    .withClickEvent(null)
                    .withHoverEvent(null)
                    .withInsertion(null);
                out.append(Component.literal(part).setStyle(clean));
            }
            return Optional.empty();
        }, Style.EMPTY);
        return out;
    }

    public static Component parseSimpleDisplayTemplate(String rawTemplate, String playerName, Style baseStyle) {
        if (rawTemplate == null || rawTemplate.isBlank()) return null;
        String expanded = rawTemplate
            .replace("${name}", playerName)
            .replace("${default}", playerName)
            .replace("${vanillaDisplayName}", playerName)
            .replace("%player:name%", playerName);

        Matcher gr = GRADIENT_TAG.matcher(expanded);
        if (gr.find()) {
            var root = Component.empty().setStyle(baseStyle != null ? baseStyle : Style.EMPTY);
            int cursor = 0;
            do {
                if (gr.start() > cursor) {
                    appendColorOrLiteral(root, expanded.substring(cursor, gr.start()));
                }
                List<Integer> stops = extractHexStops(gr.group(1));
                String inner = gr.group(2);
                if (stops.size() >= 2) {
                    root.append(applyGradient(inner, stops));
                } else if (stops.size() == 1) {
                    root.append(Component.literal(inner).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(stops.getFirst()))));
                } else {
                    root.append(Component.literal(inner));
                }
                cursor = gr.end();
            } while (gr.find());
            if (cursor < expanded.length()) {
                appendColorOrLiteral(root, expanded.substring(cursor));
            }
            return root;
        }

        var root = Component.empty().setStyle(baseStyle != null ? baseStyle : Style.EMPTY);
        return appendColorOrLiteral(root, expanded) ? root : null;
    }

    private static boolean appendColorOrLiteral(MutableComponent out, String segment) {
        if (segment.isEmpty()) return false;
        Matcher col = COLOR_TAG.matcher(segment);
        if (!col.find()) {
            out.append(Component.literal(segment));
            return false;
        }
        int cursor = 0;
        do {
            if (col.start() > cursor) {
                out.append(Component.literal(segment.substring(cursor, col.start())));
            }
            int rgb = Integer.parseInt(col.group(1).substring(1), 16);
            out.append(Component.literal(col.group(2)).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb))));
            cursor = col.end();
        } while (col.find());
        if (cursor < segment.length()) {
            out.append(Component.literal(segment.substring(cursor)));
        }
        return true;
    }

    private static List<Integer> extractHexStops(String spec) {
        var stops = new ArrayList<Integer>(4);
        Matcher m = HEX_STOP.matcher(spec);
        while (m.find()) {
            stops.add(Integer.parseInt(m.group(1), 16));
        }
        return stops;
    }

    public static MutableComponent applyGradient(String text, List<Integer> stops) {
        int[] codePoints = text.codePoints().toArray();
        var out = Component.empty();
        int n = codePoints.length;
        if (n == 0) return out;
        for (int i = 0; i < n; i++) {
            double t = n == 1 ? 0.0 : (double) i / (n - 1);
            int rgb = sampleStops(stops, t);
            out.append(Component.literal(new String(codePoints, i, 1))
                .setStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb))));
        }
        return out;
    }

    private static int sampleStops(List<Integer> stops, double t) {
        if (stops.size() == 1 || t <= 0.0) return stops.getFirst();
        if (t >= 1.0) return stops.getLast();
        double scaled = t * (stops.size() - 1);
        int idx = Math.min((int) Math.floor(scaled), stops.size() - 2);
        double local = scaled - idx;
        int c0 = stops.get(idx);
        int c1 = stops.get(idx + 1);
        int r = (int) Math.round(((c0 >> 16) & 0xFF) * (1.0 - local) + ((c1 >> 16) & 0xFF) * local);
        int g = (int) Math.round(((c0 >> 8) & 0xFF) * (1.0 - local) + ((c1 >> 8) & 0xFF) * local);
        int b = (int) Math.round((c0 & 0xFF) * (1.0 - local) + (c1 & 0xFF) * local);
        return (Math.clamp(r, 0, 255) << 16) | (Math.clamp(g, 0, 255) << 8) | Math.clamp(b, 0, 255);
    }

    public static ClientboundSetPassengersPacket createPassengersPacket(int vehicleId, List<Entity> realPassengers, int extraPassengerId) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeVarInt(vehicleId);
            buf.writeVarInt(realPassengers.size() + 1);
            for (Entity passenger : realPassengers) {
                buf.writeVarInt(passenger.getId());
            }
            buf.writeVarInt(extraPassengerId);
            return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }

    /**
     * 按观察者粒度维护头顶自定义 {@link Display.TextDisplay} 骑乘包与隐藏原版名称牌的私有队伍包。
     */
    public static final class VirtualNametag {
        private final KikoPlayer owner;
        private final Set<UUID> trackingViewers = new LinkedHashSet<>();
        private final Set<UUID> activeDisplayViewers = new LinkedHashSet<>();
        private final Set<UUID> hiddenVanillaTeamViewers = new LinkedHashSet<>();
        private final PlayerTeam hiddenTeam;
        private Display.TextDisplay virtualEntity;
        private Component lastRenderedText;
        private boolean lastSneaking;
        private boolean lastHadOwnerTeam;
        private List<Integer> lastPassengerIds = List.of();

        public VirtualNametag(KikoPlayer owner) {
            this.owner = owner;
            var privateBoard = new Scoreboard();
            String teamName = "kiko_nt_" + Integer.toHexString(owner.getId());
            if (teamName.length() > 16) teamName = teamName.substring(0, 16);
            this.hiddenTeam = new PlayerTeam(privateBoard, teamName);
            this.hiddenTeam.setNameTagVisibility(Team.Visibility.NEVER);
            this.hiddenTeam.getPlayers().add(owner.getScoreboardName());
        }

        private List<Integer> currentPassengerIds() {
            var passengers = owner.getPassengers();
            if (passengers.isEmpty()) return List.of();
            var ids = new ArrayList<Integer>(passengers.size());
            for (Entity p : passengers) ids.add(p.getId());
            return ids;
        }

        private Display.TextDisplay ensureEntity() {
            if (virtualEntity == null) {
                virtualEntity = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, owner.level());
                var data = virtualEntity.getEntityData();
                data.set(DisplayAccessor.kiko$translationId(), new Vector3f(0.0f, 0.25f, 0.0f));
                data.set(DisplayAccessor.kiko$billboardId(), (byte) Display.BillboardConstraints.CENTER.ordinal());
                data.set(DisplayAccessor.kiko$viewRangeId(), 0.6f);
                data.set(TextDisplayAccessor.kiko$styleFlagsId(), Display.TextDisplay.FLAG_USE_DEFAULT_BACKGROUND);
            }
            return virtualEntity;
        }

        public void onStartTracking(ServerPlayer viewer) {
            if (viewer instanceof KikoPlayer || viewer.connection == null) return;
            trackingViewers.add(viewer.getUUID());
            syncViewer(viewer, currentStyledText(), false);
        }

        public void onStopTracking(ServerPlayer viewer) {
            UUID id = viewer.getUUID();
            trackingViewers.remove(id);
            tearDownViewer(viewer);
        }

        public void tick() {
            if (trackingViewers.isEmpty()) return;
            Component targetText = currentStyledText();
            boolean sneaking = owner.isShiftKeyDown();
            boolean hasOwnerTeam = owner.getTeam() != null;
            List<Integer> passengerIds = currentPassengerIds();
            if (Objects.equals(targetText, lastRenderedText)
                && sneaking == lastSneaking
                && hasOwnerTeam == lastHadOwnerTeam
                && passengerIds.equals(lastPassengerIds)) {
                return;
            }
            refreshAll(targetText);
        }

        public void forceRefresh() {
            Component current = owner.getDisplayName();
            var server = owner.level().getServer();
            if (server != null) {
                server.getPlayerList().broadcastAll(new ClientboundPlayerInfoUpdatePacket(
                    EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME,
                        ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LIST_ORDER),
                    List.of(owner)));
            }
            if (!trackingViewers.isEmpty()) {
                Component target = shouldShowCustomNametag(current) ? stripInteractiveEvents(current) : null;
                refreshAll(target);
            }
        }

        public void destroyAll() {
            var server = owner.level().getServer();
            if (server != null) {
                var players = server.getPlayerList();
                for (UUID id : List.copyOf(trackingViewers)) {
                    ServerPlayer viewer = players.getPlayer(id);
                    if (viewer != null) tearDownViewer(viewer);
                }
            }
            trackingViewers.clear();
            activeDisplayViewers.clear();
            hiddenVanillaTeamViewers.clear();
            lastRenderedText = null;
            lastHadOwnerTeam = false;
            lastPassengerIds = List.of();
        }

        private Component currentStyledText() {
            Component display = owner.getDisplayName();
            return shouldShowCustomNametag(display) ? stripInteractiveEvents(display) : null;
        }

        private boolean shouldShowCustomNametag(Component display) {
            if (owner.isInvisible() || owner.isSpectator() || owner.isDeadOrDying()) return false;
            if (owner.getTeam() != null && owner.getTeam().getNameTagVisibility() != Team.Visibility.NEVER) return false;
            return hasCustomVisualStyle(display, owner.getScoreboardName());
        }

        private void refreshAll(Component targetText) {
            var server = owner.level().getServer();
            if (server == null) return;
            var players = server.getPlayerList();
            if (targetText != null) {
                var entity = ensureEntity();
                var data = entity.getEntityData();
                data.set(TextDisplayAccessor.kiko$textId(), targetText);
                data.set(TextDisplayAccessor.kiko$textOpacityId(), owner.isShiftKeyDown() ? (byte) 100 : (byte) -1);
            }
            boolean hasOwnerTeam = owner.getTeam() != null;
            if (lastHadOwnerTeam && !hasOwnerTeam) {
                hiddenVanillaTeamViewers.clear();
            }
            List<Integer> passengerIds = currentPassengerIds();
            boolean passengersChanged = !passengerIds.equals(lastPassengerIds);
            lastRenderedText = targetText;
            lastSneaking = owner.isShiftKeyDown();
            lastHadOwnerTeam = hasOwnerTeam;
            lastPassengerIds = passengerIds;

            for (UUID id : List.copyOf(trackingViewers)) {
                ServerPlayer viewer = players.getPlayer(id);
                if (viewer == null || viewer.connection == null) continue;
                syncViewer(viewer, targetText, passengersChanged);
            }
        }

        private void syncViewer(ServerPlayer viewer, Component targetText, boolean resendPassengers) {
            UUID id = viewer.getUUID();
            if (targetText == null) {
                tearDownViewer(viewer);
                return;
            }

            if (owner.getTeam() == null) {
                if (hiddenVanillaTeamViewers.add(id)) {
                    viewer.connection.send(ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(hiddenTeam, true));
                }
            } else if (hiddenVanillaTeamViewers.remove(id)) {
                viewer.connection.send(ClientboundSetPlayerTeamPacket.createRemovePacket(hiddenTeam));
            }

            var entity = ensureEntity();
            var data = entity.getEntityData();
            data.set(TextDisplayAccessor.kiko$textId(), targetText);
            data.set(TextDisplayAccessor.kiko$textOpacityId(), owner.isShiftKeyDown() ? (byte) 100 : (byte) -1);

            var values = data.getNonDefaultValues();
            if (activeDisplayViewers.add(id)) {
                viewer.connection.send(new ClientboundAddEntityPacket(
                    entity.getId(), entity.getUUID(),
                    owner.getX(), owner.getY() + owner.getBbHeight(), owner.getZ(),
                    0.0f, 0.0f, EntityTypes.TEXT_DISPLAY, 0, Vec3.ZERO, 0.0));
                if (values != null) {
                    viewer.connection.send(new ClientboundSetEntityDataPacket(entity.getId(), values));
                }
                viewer.connection.send(createPassengersPacket(owner.getId(), owner.getPassengers(), entity.getId()));
            } else {
                if (values != null) {
                    viewer.connection.send(new ClientboundSetEntityDataPacket(entity.getId(), values));
                }
                if (resendPassengers) {
                    viewer.connection.send(createPassengersPacket(owner.getId(), owner.getPassengers(), entity.getId()));
                }
            }
        }

        private void tearDownViewer(ServerPlayer viewer) {
            UUID id = viewer.getUUID();
            if (viewer.connection == null) {
                activeDisplayViewers.remove(id);
                hiddenVanillaTeamViewers.remove(id);
                return;
            }
            if (activeDisplayViewers.remove(id) && virtualEntity != null) {
                viewer.connection.send(new ClientboundRemoveEntitiesPacket(virtualEntity.getId()));
                viewer.connection.send(new ClientboundSetPassengersPacket(owner));
            }
            if (hiddenVanillaTeamViewers.remove(id)) {
                viewer.connection.send(ClientboundSetPlayerTeamPacket.createRemovePacket(hiddenTeam));
            }
        }
    }

    /**
     * 隔离 LuckPerms 可选依赖的元数据查询（内部保留全限定类名，避免未安装 LuckPerms 时触发类加载错误）。
     */
    private static final class LpMetaLookup {
        static String displayNameTemplate(ServerPlayer player) {
            try {
                var lp = net.luckperms.api.LuckPermsProvider.get();
                var user = lp.getUserManager().getUser(player.getUUID());
                if (user == null) return null;
                return user.getCachedData().getMetaData().getMetaValue("styledchat.style.display_name");
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
