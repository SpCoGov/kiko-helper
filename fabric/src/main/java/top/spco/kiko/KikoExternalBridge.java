package top.spco.kiko;

import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.KikoIntent.Action;
import top.spco.kiko.session.KikoConversations;
import top.spco.kiko.world.KikoWarehouseVisualizer;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 面向 QQ / Discord 跨服聊天模组的外部桥接入口。
 *
 * <p>识别提及麦泽或 {@code /kiko} 子命令的外部消息，在服务端主线程构造无游戏内管理员权限的
 * {@link CommandSourceStack}，并在回传消息前自动剥离仅游戏内可用的命令点击徽章。
 */
public final class KikoExternalBridge {
    private static final Pattern SLASH_KIKO = Pattern.compile("^/[kK][iI][kK][oO](?:\\s+(.*))?$", Pattern.DOTALL);
    private static final Pattern AGENT_COMMAND = Pattern.compile(
        "^(?:kiko|麦泽)[,，:：\\s]+((?:answer|questions|task|until|timers)(?:\\s+.*)?)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Map<CommandSourceStack, ExternalCaller> CALLERS =
        Collections.synchronizedMap(new WeakHashMap<>());

    private static volatile MinecraftServer activeServer;
    private static volatile KikoConversations activeChats;

    private KikoExternalBridge() {}

    public static void attach(MinecraftServer server, KikoConversations chats) {
        activeServer = server;
        activeChats = chats;
    }

    public static void detach() {
        activeServer = null;
        activeChats = null;
        CALLERS.clear();
    }

    /**
     * 封装单个外部平台调用方的身份标识与回复接收器。
     */
    public static final class ExternalCaller implements CommandSource {
        private final String ownerKey;
        private final String displayOwnerName;
        private final String platformLabel;
        private final String rawUserName;
        private final Consumer<Component> replySink;

        public ExternalCaller(String ownerKey, String displayOwnerName, String platformLabel,
                              String rawUserName, Consumer<Component> replySink) {
            this.ownerKey = Objects.requireNonNull(ownerKey);
            this.displayOwnerName = Objects.requireNonNull(displayOwnerName);
            this.platformLabel = Objects.requireNonNull(platformLabel);
            this.rawUserName = Objects.requireNonNull(rawUserName);
            this.replySink = Objects.requireNonNull(replySink);
        }

        public String ownerKey() { return ownerKey; }
        public String displayOwnerName() { return displayOwnerName; }
        public String platformLabel() { return platformLabel; }
        public String rawUserName() { return rawUserName; }
        public boolean canManageSkills() { return ownerKey.startsWith("qq:"); }

        @Override
        public void sendSystemMessage(Component message) {
            if (message == null) return;
            Component cleaned = sanitizeComponent(message);
            if (!cleaned.getString().isBlank()) {
                replySink.accept(cleaned);
            }
        }

        @Override
        public boolean acceptsSuccess() { return true; }

        @Override
        public boolean acceptsFailure() { return true; }

        @Override
        public boolean shouldInformAdmins() { return false; }
    }

    public static ExternalCaller lookup(CommandSourceStack source) {
        return source == null ? null : CALLERS.get(source);
    }

    public static CommandSourceStack registerTestCaller(CommandSourceStack base, ExternalCaller caller) {
        Objects.requireNonNull(base);
        Objects.requireNonNull(caller);
        CALLERS.put(base, caller);
        return base;
    }

    public static boolean isSilentWorkerEntity(Object entity) {
        return entity instanceof KikoPlayer kp && kp.isWorker();
    }

    /** QQ 与 Discord 也可以直接发送普通文本。只解析消息本身，永远不执行引用预览里的命令。 */
    static String commandBody(String text) {
        var slash = SLASH_KIKO.matcher(text);
        if (slash.matches()) return slash.group(1) == null ? "" : slash.group(1).strip();
        var agent = AGENT_COMMAND.matcher(text);
        return agent.matches() ? agent.group(1) : null;
    }

    public static boolean shouldIntercept(String sourcePlatform, String text, String commandText) {
        if (sourcePlatform == null) return false;
        String src = sourcePlatform.strip().toLowerCase(Locale.ROOT);
        if (!"qq".equals(src) && !"discord".equals(src)) return false;

        String cmd = commandText == null ? "" : commandText.strip();
        if (commandBody(cmd) != null) return true;

        String plain = text == null ? "" : text.strip();
        if (SLASH_KIKO.matcher(plain).matches()) return true;
        if (plain.isEmpty() || plain.startsWith("/") || plain.startsWith("!!")) return false;
        return KikoIntent.mentionsKiko(plain);
    }

    public static boolean submit(String sourcePlatform,
                                 String userId,
                                 String displayName,
                                 String text,
                                 String commandText,
                                 String quotedPreview,
                                 Consumer<Component> replySink) {
        if (replySink == null || !shouldIntercept(sourcePlatform, text, commandText)) {
            return false;
        }
        MinecraftServer server = activeServer;
        KikoConversations chats = activeChats;
        if (server == null || chats == null) {
            return false;
        }

        String src = sourcePlatform.strip().toLowerCase(Locale.ROOT);
        String cleanId = userId == null || userId.isBlank() ? "unknown" : userId.strip();
        String cleanName = displayName == null || displayName.isBlank() ? cleanId : displayName.strip();
        String platformLabel = "qq".equals(src) ? "QQ" : "Discord";
        String ownerKey = src + ":" + cleanId;
        String displayOwnerName = platformLabel + ":" + cleanName;

        String cmd = commandText == null ? "" : commandText.strip();
        String plain = text == null ? "" : text.strip();
        String parsed = commandBody(cmd);
        String command = parsed != null ? parsed : commandBody(plain);
        final String bodyText = plain;
        final String quote = quotedPreview == null ? "" : quotedPreview.strip();

        server.execute(() -> {
            if (activeServer != server || activeChats != chats || server.isStopped()) return;
            CommandSourceStack source = createExternalSource(server, ownerKey, displayOwnerName, platformLabel, cleanName, replySink);
            if(chats.agent()!=null)chats.agent().contact(source);
            if (command != null) {
                dispatchSlashKiko(chats, source, command, quote);
            } else {
                String prompt = quote.isEmpty() ? bodyText : "[引用消息: " + quote + "]\n" + bodyText;
                chats.message(source, prompt);
            }
        });
        return true;
    }

    private static CommandSourceStack createExternalSource(MinecraftServer server,
                                                           String ownerKey,
                                                           String displayOwnerName,
                                                           String platformLabel,
                                                           String rawUserName,
                                                           Consumer<Component> replySink) {
        var caller = new ExternalCaller(ownerKey, displayOwnerName, platformLabel, rawUserName, replySink);
        KikoPlayer kiko = KikoPlayer.online(server);
        ServerLevel level = kiko != null ? kiko.level() : server.overworld();
        Vec3 pos = kiko != null ? kiko.position() : Vec3.atBottomCenterOf(server.getRespawnData().pos());
        Vec2 rot = kiko != null ? new Vec2(kiko.getXRot(), kiko.getYRot()) : Vec2.ZERO;
        var stack = new CommandSourceStack(
            caller, pos, rot, level, PermissionSet.NO_PERMISSIONS,
            Component.literal(displayOwnerName), server
        );
        CALLERS.put(stack, caller);
        return stack;
    }

    public static void dispatchSlashKiko(KikoConversations chats, CommandSourceStack source, String args, String quotedPreview) {
        if (args.isEmpty()) {
            KikoMessages.send(source, Component.literal(
                "用法: /kiko <问题或任务>（也可直接发送含「麦泽」或「kiko」的消息）\n"
                    + "可用子命令: /kiko warehouse | progress | queue | steer <补充> | enqueue <任务> | cancel | new | history [词] | resume [编号] | transcript [页] | delete <编号> | compact | context | model | skill\n"
                    + "发送 Kiko questions 查看待答问题，发送 Kiko answer 问题编号 回答。发送 Kiko task 查看长期任务。"));
            return;
        }
        String[] parts = args.split("\\s+", 2);
        String sub = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].strip() : "";

        if (!"start".equals(sub) && !"stop".equals(sub) && !"autostop".equals(sub) && !"web".equals(sub)
            && !"goto".equals(sub) && !"spawnpoint".equals(sub) && !"scoreboard".equals(sub)
            && !chats.isServiceEnabled()) {
            KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
            return;
        }
        switch (sub) {
            case "questions", "answer", "wait", "until", "timers" ->
                top.spco.kiko.session.AgentInteractions.command(chats,source,sub,rest);
            case "task" -> top.spco.kiko.session.AgentCommands.taskCommand(chats,source,rest);
            case "warehouse", "warehouses" -> {
                if (rest.isEmpty() || rest.equalsIgnoreCase("list")) {
                    KikoWarehouseVisualizer.list(source);
                } else {
                    KikoMessages.send(source, KikoMessages.error("仓库粒子展示仅限管理员在游戏内执行，外部聊天可使用 /kiko warehouse 查看列表。"));
                }
            }
            case "start", "stop", "autostop", "web", "goto", "spawnpoint", "scoreboard" ->
                KikoMessages.send(source, KikoMessages.error("/kiko " + sub + " 仅限在游戏内执行。"));
            case "skill" -> {
                KikoIntent intent = parseSkillCommand(rest);
                if (intent != null) {
                    chats.accept(source, intent.action(), intent.argument(), 0, false);
                } else {
                    var caller = lookup(source);
                    String usage = caller != null && caller.canManageSkills()
                        ? "用法: /kiko skill list | reload | enable <技能名> | disable <技能名> | delete <技能名> | scope <技能名> [用户]。创建或修改内容请直接告诉麦泽。"
                        : "可使用 /kiko skill list 查看技能。";
                    KikoMessages.send(source, KikoMessages.error(usage));
                }
            }
            case "cancel" -> chats.accept(source, Action.CANCEL, "", 0, false);
            case "progress" -> chats.accept(source, Action.PROGRESS, "", 0, false);
            case "new", "clear" -> chats.accept(source, Action.NEW, "", 0, false);
            case "compact" -> chats.accept(source, Action.COMPACT, "", 0, false);
            case "context" -> chats.accept(source, Action.CONTEXT, "", 0, false);
            case "model" -> chats.accept(source, Action.MODEL, rest, 0, false);
            case "steer" -> chats.accept(source, Action.STEER, rest, 0, false);
            case "enqueue" -> {
                String prompt = quotedPreview.isEmpty() || rest.isEmpty() ? rest : "[引用消息: " + quotedPreview + "]\n" + rest;
                chats.accept(source, Action.ASK, prompt, 0, false);
            }
            case "history" -> chats.accept(source, Action.HISTORY, rest, 0, false);
            case "queue" -> {
                long idx = parsePositiveLongOrZero(rest, -1);
                if (idx < 0) KikoMessages.send(source, KikoMessages.error("用法: /kiko queue [正整数序号]"));
                else chats.accept(source, Action.QUEUE, "", idx, false);
            }
            case "resume" -> {
                if (rest.isEmpty()) chats.accept(source, Action.RESUME, "", 0, false);
                else {
                    long id = parsePositiveLongOrZero(rest, -1);
                    if (id <= 0) KikoMessages.send(source, KikoMessages.error("用法: /kiko resume [对话编号]"));
                    else chats.accept(source, Action.RESUME, "", id, false);
                }
            }
            case "transcript" -> {
                if (rest.isEmpty()) chats.accept(source, Action.TRANSCRIPT, "", 1, false);
                else {
                    long page = parsePositiveLongOrZero(rest, -1);
                    if (page <= 0) KikoMessages.send(source, KikoMessages.error("用法: /kiko transcript [正整数页码]"));
                    else chats.accept(source, Action.TRANSCRIPT, "", page, false);
                }
            }
            case "delete" -> {
                long id = parsePositiveLongOrZero(rest, -1);
                if (id <= 0) KikoMessages.send(source, KikoMessages.error("用法: /kiko delete <对话编号>"));
                else chats.accept(source, Action.DELETE, "", id, false);
            }
            default -> {
                String prompt = quotedPreview.isEmpty() ? args : "[引用消息: " + quotedPreview + "]\n" + args;
                chats.message(source, prompt);
            }
        }
    }

    private static long parsePositiveLongOrZero(String raw, long onError) {
        if (raw == null || raw.isEmpty()) return 0L;
        try {
            long v = Long.parseLong(raw.strip());
            return v > 0 ? v : onError;
        } catch (NumberFormatException invalid) {
            return onError;
        }
    }

    static KikoIntent parseSkillCommand(String rest) {
        String[] parts = rest.split("\\s+", 2);
        String argument = parts.length > 1 ? parts[1] : "";
        Action action = switch (parts[0].toLowerCase(Locale.ROOT)) {
            case "", "list" -> Action.SKILL_LIST;
            case "reload" -> Action.SKILL_RELOAD;
            case "enable" -> Action.SKILL_ENABLE;
            case "disable" -> Action.SKILL_DISABLE;
            case "delete", "remove" -> Action.SKILL_DELETE;
            case "scope" -> Action.SKILL_SCOPE;
            default -> null;
        };
        if (action == null) return null;
        boolean valid = switch (action) {
            case SKILL_LIST, SKILL_RELOAD -> argument.isEmpty();
            case SKILL_SCOPE -> !argument.isEmpty();
            default -> argument.matches("[a-z0-9_-]{1,64}");
        };
        return valid ? new KikoIntent(action, argument, 0) : null;
    }

    /**
     * 剥离 {@link ClickEvent.RunCommand} 与 {@link ClickEvent.SuggestCommand} 等仅游戏内可点击的徽章节点，
     * 保留外链与基础样式供外部聊天桥渲染。
     */
    public static Component sanitizeComponent(Component input) {
        if (input == null) return Component.empty();
        MutableComponent stripped = stripMinecraftCommandButtons(input, Style.EMPTY);
        return stripped == null ? Component.empty() : trimLines(stripped);
    }

    private static MutableComponent stripMinecraftCommandButtons(Component node, Style inherited) {
        Style merged = node.getStyle().applyTo(inherited);
        ClickEvent click = merged.getClickEvent();
        if (click instanceof ClickEvent.RunCommand || click instanceof ClickEvent.SuggestCommand) {
            return null;
        }
        Style safeStyle = Style.EMPTY
            .withColor(merged.getColor())
            .withBold(merged.isBold())
            .withItalic(merged.isItalic())
            .withUnderlined(merged.isUnderlined())
            .withStrikethrough(merged.isStrikethrough());
        if (click instanceof ClickEvent.OpenUrl openUrl) {
            safeStyle = safeStyle.withClickEvent(openUrl);
        }

        MutableComponent out = node.plainCopy().setStyle(safeStyle);
        for (Component child : node.getSiblings()) {
            MutableComponent cleanedChild = stripMinecraftCommandButtons(child, merged);
            if (cleanedChild != null) {
                out.append(cleanedChild);
            }
        }
        return out;
    }

    private static Component trimLines(Component component) {
        // 当存在超链接或富文本样式时保留原组件树；纯文本场景下清理移除点击徽章后遗留的行尾多余空格。
        boolean hasRichSpans = hasLinksOrFormatting(component);
        if (!hasRichSpans) {
            String raw = component.getString();
            String[] lines = raw.split("\n", -1);
            var sb = new StringBuilder(raw.length());
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) sb.append('\n');
                sb.append(lines[i].stripTrailing());
            }
            return Component.literal(sb.toString().strip());
        }
        return component;
    }

    private static boolean hasLinksOrFormatting(Component node) {
        Style s = node.getStyle();
        if (s.getClickEvent() instanceof ClickEvent.OpenUrl
            || s.isBold() || s.isItalic() || s.isUnderlined() || s.isStrikethrough()) {
            return true;
        }
        for (Component child : node.getSiblings()) {
            if (hasLinksOrFormatting(child)) return true;
        }
        return false;
    }
}
