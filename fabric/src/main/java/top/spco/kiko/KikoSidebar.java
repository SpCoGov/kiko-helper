package top.spco.kiko;

import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoJob;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundResetScorePacket;
import net.minecraft.network.protocol.game.ClientboundSetDisplayObjectivePacket;
import net.minecraft.network.protocol.game.ClientboundSetObjectivePacket;
import net.minecraft.network.protocol.game.ClientboundSetScorePacket;
import net.minecraft.util.StringUtil;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.TeamColor;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 玩家个人侧边栏计分板渲染器。
 *
 * <p>通过纯发包形式为每位玩家维护独立的虚拟计分板目标（不污染服务器共享 {@link Scoreboard}），
 * 支持多主题渐变配色、上下文占用水位色阶与按行增量差量发包。
 */
public final class KikoSidebar {
    public enum Theme {
        GOLD("gold", "金色",
            new int[]{0xFFE066, 0xFFA94D, 0xFF922B},
            0xFFB84D, 0xD8DEE9, 0x74C0FC, 0xB197FC, 0xB197FC),
        BLUE("blue", "蓝色",
            new int[]{0x38D9A9, 0x4DABF7, 0x9775FA},
            0x4DABF7, 0xD8E2EC, 0x66D9E8, 0x748FFC, 0x74C0FC),
        PINK("pink", "粉色",
            new int[]{0xFF85C0, 0xF783AC, 0xE599F7},
            0xFF85C0, 0xEADCF0, 0xF783AC, 0xDA77F2, 0xE599F7),
        GREEN("green", "绿色",
            new int[]{0x69DB7C, 0x38D9A9, 0xA9E34B},
            0x69DB7C, 0xDCE8DF, 0x63E6BE, 0x94D82D, 0x8CE99A);

        public final String id;
        public final String displayName;
        public final int[] titleStops;
        public final int bulletRgb;
        public final int labelRgb;
        public final int modelStartRgb;
        public final int modelEndRgb;
        public final int chatAccentRgb;

        Theme(String id, String displayName, int[] titleStops, int bulletRgb, int labelRgb,
              int modelStartRgb, int modelEndRgb, int chatAccentRgb) {
            this.id = id;
            this.displayName = displayName;
            this.titleStops = titleStops;
            this.bulletRgb = bulletRgb;
            this.labelRgb = labelRgb;
            this.modelStartRgb = modelStartRgb;
            this.modelEndRgb = modelEndRgb;
            this.chatAccentRgb = chatAccentRgb;
        }

        public Component title() {
            return gradient("麦泽 · Kiko", true, titleStops);
        }

        public static Theme fromInput(String raw) {
            if (raw == null) return null;
            String key = raw.strip().toLowerCase(Locale.ROOT);
            return switch (key) {
                case "gold", "yellow", "amber", "default", "金", "金色", "黄", "黄色", "默认" -> GOLD;
                case "blue", "cyan", "ocean", "蓝", "蓝色", "青", "青色" -> BLUE;
                case "pink", "sakura", "粉", "粉色" -> PINK;
                case "green", "emerald", "绿", "绿色" -> GREEN;
                default -> null;
            };
        }

        public static Theme byIdOrDefault(String id) {
            Theme matched = fromInput(id);
            return matched == null ? GOLD : matched;
        }
    }

    public record Line(Component left, Component right) {}

    private static final int RGB_MUTED = 0x5C6470;
    private static final int RGB_SUBTLE = 0x868E96;
    private static final int RGB_SILVER = 0xADB5BD;
    private static final int RGB_BRIGHT = 0xEDF2F7;
    private static final int RGB_GREEN = 0x51CF66;
    private static final int RGB_MINT = 0x63E6BE;
    private static final int RGB_CYAN = 0x66D9E8;
    private static final int RGB_SKY = 0x74C0FC;
    private static final int RGB_AMBER = 0xFCC419;
    private static final int RGB_RED = 0xFF6B6B;
    private static final int RGB_ORCHID = 0xE599F7;

    // 使用独立私有 Scoreboard 实例承载任务内容，避免写入服务器全局共享计分板。
    private final Objective objective = new Objective(new Scoreboard(),
        "kiko_" + UUID.randomUUID().toString().substring(0, 8), ObjectiveCriteria.DUMMY,
        Theme.GOLD.title(),
        ObjectiveCriteria.RenderType.INTEGER, false, BlankFormat.INSTANCE);
    private DisplaySlot slot;
    private Component currentTitle = Theme.GOLD.title();
    private List<Line> lines = List.of();

    public void update(Scoreboard serverBoard, String playerName, List<Component> next, Consumer<Packet<?>> send) {
        var converted = new ArrayList<Line>(next.size());
        for (Component row : next) converted.add(new Line(row, null));
        updateLines(serverBoard, playerName, currentTitle, converted, send);
    }

    public void updateLines(Scoreboard serverBoard, String playerName, Component title,
                            List<Line> next, Consumer<Packet<?>> send) {
        var team = serverBoard.getPlayersTeam(playerName);
        var teamSlot = team == null ? null : team.getColor().map(TeamColor::displaySlot).orElse(null);
        var display = teamSlot != null && serverBoard.getDisplayObjective(teamSlot) != null ? teamSlot : DisplaySlot.SIDEBAR;
        Component resolvedTitle = title == null ? Theme.GOLD.title() : title;
        if (slot == null) {
            objective.setDisplayName(resolvedTitle);
            currentTitle = resolvedTitle;
            send.accept(new ClientboundSetObjectivePacket(objective, ClientboundSetObjectivePacket.METHOD_ADD));
        } else {
            if (!resolvedTitle.equals(currentTitle)) {
                objective.setDisplayName(resolvedTitle);
                currentTitle = resolvedTitle;
                send.accept(new ClientboundSetObjectivePacket(objective, ClientboundSetObjectivePacket.METHOD_CHANGE));
            }
            if (slot != display) {
                send.accept(new ClientboundSetDisplayObjectivePacket(slot, serverBoard.getDisplayObjective(slot)));
            }
        }
        for (int i = 0; i < next.size(); i++) {
            Line line = next.get(i);
            if (i >= lines.size() || !line.equals(lines.get(i))) {
                Optional<NumberFormat> rightFormat = line.right() == null
                    ? Optional.empty()
                    : Optional.of(new FixedFormat(line.right()));
                send.accept(new ClientboundSetScorePacket(entry(i), objective.getName(), -i,
                    Optional.of(line.left()), rightFormat));
            }
        }
        for (int i = next.size(); i < lines.size(); i++) {
            send.accept(new ClientboundResetScorePacket(entry(i), objective.getName()));
        }
        // 在原版计分板变更后重新声明显示槽位，防止侧边栏被覆盖隐藏。
        send.accept(new ClientboundSetDisplayObjectivePacket(display, objective));
        lines = List.copyOf(next);
        slot = display;
    }

    public void hide(Scoreboard serverBoard, Consumer<Packet<?>> send) {
        if (slot == null) return;
        send.accept(new ClientboundSetDisplayObjectivePacket(slot, serverBoard.getDisplayObjective(slot)));
        send.accept(new ClientboundSetObjectivePacket(objective, ClientboundSetObjectivePacket.METHOD_REMOVE));
        slot = null;
        lines = List.of();
    }

    private String entry(int index) {
        return objective.getName() + "_" + index;
    }

    public static Component row(String label, String value) {
        return Component.literal(label + " ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(value).withStyle(ChatFormatting.WHITE));
    }

    public static String clip(String text, int limit) {
        String clean = StringUtil.filterText(StringUtil.stripColor(text.replaceAll("\\s+", " ").strip()));
        int count = clean.codePointCount(0, clean.length());
        return count <= limit ? clean : clean.substring(0, clean.offsetByCodePoints(0, limit - 1)) + "…";
    }

    /**
     * 按字符显示宽度（CJK 计 2 单位，ASCII 计 1 单位）裁剪文本并追加省略号。
     */
    public static String clipWidth(String text, int maxUnits) {
        String clean = StringUtil.filterText(StringUtil.stripColor(text.replaceAll("\\s+", " ").strip()));
        int total = 0;
        for (int i = 0; i < clean.length(); ) {
            int cp = clean.codePointAt(i);
            total += cp > 0xFF ? 2 : 1;
            i += Character.charCount(cp);
        }
        if (total <= maxUnits) return clean;
        int budget = Math.max(1, maxUnits - 2);
        int used = 0;
        int end = 0;
        while (end < clean.length()) {
            int cp = clean.codePointAt(end);
            int w = cp > 0xFF ? 2 : 1;
            if (used + w > budget) break;
            used += w;
            end += Character.charCount(cp);
        }
        return clean.substring(0, end) + "…";
    }

    public static String usage(int tokens, KikoAiConfig config, String model) {
        if (tokens < 0 || config == null) return "未计数";
        Integer capacity = config.contextWindows().get(model);
        int limit = capacity == null ? config.compactThresholdTokens() : capacity;
        String label = capacity == null ? "压缩门槛" : "模型窗口";
        return String.format(Locale.ROOT, "%,d / %,d · %.1f%% %s", tokens, limit, 100.0 * tokens / limit, label);
    }

    public static String duration(long seconds) {
        return seconds < 3600 ? "%02d:%02d".formatted(seconds / 60, seconds % 60)
            : "%d:%02d:%02d".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    public static MutableComponent colored(String text, int rgb) {
        return Component.literal(text).setStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb)));
    }

    public static MutableComponent colored(String text, int rgb, boolean bold) {
        return Component.literal(text).setStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb)).withBold(bold));
    }

    public static int lerpRgb(int rgbA, int rgbB, double t) {
        double clamped = Math.clamp(t, 0.0, 1.0);
        int rA = (rgbA >> 16) & 0xFF, gA = (rgbA >> 8) & 0xFF, bA = rgbA & 0xFF;
        int rB = (rgbB >> 16) & 0xFF, gB = (rgbB >> 8) & 0xFF, bB = rgbB & 0xFF;
        int r = (int) Math.round(rA + (rB - rA) * clamped);
        int g = (int) Math.round(gA + (gB - gA) * clamped);
        int b = (int) Math.round(bA + (bB - bA) * clamped);
        return (r << 16) | (g << 8) | b;
    }

    public static MutableComponent gradient(String text, boolean bold, int... stops) {
        if (text == null || text.isEmpty()) return Component.empty();
        if (stops == null || stops.length == 0) return Component.literal(text);
        int[] cps = text.codePoints().toArray();
        if (cps.length == 1 || stops.length == 1) {
            return colored(text, stops[0], bold);
        }
        MutableComponent out = Component.empty();
        int segments = stops.length - 1;
        for (int i = 0; i < cps.length; i++) {
            double t = (double) i / (cps.length - 1);
            double scaled = t * segments;
            int seg = Math.min((int) Math.floor(scaled), segments - 1);
            int rgb = lerpRgb(stops[seg], stops[seg + 1], scaled - seg);
            out.append(colored(Character.toString(cps[i]), rgb, bold));
        }
        return out;
    }

    private static int loadColor(double ratio) {
        if (ratio < 0.5) return lerpRgb(RGB_GREEN, 0x94D82D, ratio / 0.5);
        if (ratio < 0.8) return lerpRgb(0x94D82D, RGB_AMBER, (ratio - 0.5) / 0.3);
        return lerpRgb(0xFF922B, RGB_RED, Math.min(1.0, (ratio - 0.8) / 0.2));
    }

    private static MutableComponent styledLabel(Theme theme, String text) {
        return colored("▸ ", theme.bulletRgb).append(colored(text + "  ", theme.labelRgb));
    }

    private static Component styledServiceValue(String serviceStatus) {
        return switch (serviceStatus) {
            case "在线" -> colored("● ", RGB_GREEN).append(colored("在线", 0xB2F2BB));
            case "等待上线", "等待复活" -> colored("◐ ", RGB_AMBER).append(colored(serviceStatus, 0xFFE066));
            case "已停用" -> colored("○ ", RGB_RED).append(colored("已停用", 0xFFA8A8));
            default -> colored(serviceStatus, RGB_BRIGHT);
        };
    }

    private static Component styledUsageValue(int tokens, int limit, String fallbackText) {
        if (tokens < 0 || limit <= 0) {
            if ("统计中…".equals(fallbackText)) {
                return colored("◌ 统计中…", RGB_CYAN);
            }
            if ("压缩中…".equals(fallbackText)) {
                return colored("◌ 压缩中…", RGB_AMBER);
            }
            return colored(fallbackText, RGB_SUBTLE);
        }
        double ratio = Math.clamp((double) tokens / limit, 0.0, 1.0);
        int pctRgb = loadColor(ratio);
        double pct = 100.0 * tokens / limit;
        return colored(String.format(Locale.ROOT, "%,d", tokens), pctRgb)
            .append(colored("/", RGB_MUTED))
            .append(colored(String.format(Locale.ROOT, "%,d ", limit), RGB_SILVER))
            .append(colored(String.format(Locale.ROOT, "%.1f%%", pct), pctRgb));
    }

    private static Component styledChatValue(String chatValue, Theme theme) {
        if ("读取失败".equals(chatValue)) return colored("读取失败", RGB_RED);
        int sep = chatValue.indexOf(" · ");
        if (sep < 0) return colored(chatValue, RGB_BRIGHT);
        String head = chatValue.substring(0, sep);
        String tail = chatValue.substring(sep + 3);
        int headRgb = head.startsWith("新对话") ? RGB_MINT : theme.chatAccentRgb;
        int tailRgb = tail.startsWith("第 ") ? RGB_AMBER : RGB_BRIGHT;
        return colored(head, headRgb)
            .append(colored(" · ", RGB_MUTED))
            .append(colored(tail, tailRgb));
    }

    private static int usageLimit(KikoAiConfig config, String model) {
        if (config == null) return -1;
        Integer capacity = config.contextWindows().get(model);
        return capacity == null ? config.compactThresholdTokens() : capacity;
    }

    public record View(String modelLabel, String modelValue,
                       String usageLabel, String usageValue, int usageTokens, int usageLimit,
                       String chatValue, String taskValue, String progressValue,
                       String elapsedLabel, String elapsedValue, String roundValue) {
        public List<Component> toRows(String serviceStatus) {
            return List.of(
                row("服务", serviceStatus),
                row(modelLabel, modelValue),
                row(usageLabel, usageValue),
                row("对话", chatValue),
                row("任务", taskValue),
                row("进度", progressValue),
                row(elapsedLabel, elapsedValue),
                row("模型轮次", roundValue)
            );
        }

        public List<Line> toStyledLines(String serviceStatus, Theme theme) {
            Theme t = theme == null ? Theme.GOLD : theme;
            Component modelRight = "未配置".equals(modelValue)
                ? colored(modelValue, RGB_SUBTLE)
                : gradient(modelValue, false, t.modelStartRgb, t.modelEndRgb);
            Component taskRight = "空闲".equals(taskValue)
                ? colored("空闲", RGB_SUBTLE)
                : gradient(taskValue, false, 0xFFE066, 0xFFA94D);
            Component progressRight;
            if ("—".equals(progressValue)) {
                progressRight = colored("—", RGB_MUTED);
            } else if (progressValue.contains("联网搜索") || progressValue.contains("Wiki")) {
                progressRight = colored(progressValue, RGB_CYAN);
            } else if (progressValue.contains("等待麦泽空闲")) {
                progressRight = colored(progressValue, RGB_AMBER);
            } else {
                progressRight = colored(progressValue, RGB_ORCHID);
            }
            Component elapsedRight = "—".equals(elapsedValue)
                ? colored("—", RGB_MUTED)
                : colored(elapsedValue, "耗时".equals(elapsedLabel) ? RGB_SKY : RGB_SILVER);
            Component roundRight = "—".equals(roundValue)
                ? colored("—", RGB_MUTED)
                : colored("#" + roundValue, RGB_MINT);

            return List.of(
                new Line(styledLabel(t, "服务"), styledServiceValue(serviceStatus)),
                new Line(styledLabel(t, modelLabel), modelRight),
                new Line(styledLabel(t, usageLabel), styledUsageValue(usageTokens, usageLimit, usageValue)),
                new Line(styledLabel(t, "对话"), styledChatValue(chatValue, t)),
                new Line(styledLabel(t, "任务"), taskRight),
                new Line(styledLabel(t, "进度"), progressRight),
                new Line(styledLabel(t, elapsedLabel), elapsedRight),
                new Line(styledLabel(t, "模型轮次"), roundRight)
            );
        }
    }

    /**
     * 根据当前任务或空闲态上下文缓存计算侧边栏展示视图快照。
     */
    public static View computeView(KikoJob<?> job, KikoAiConfig idleConfig,
                                   long nextChatId, int chatTotalTurns, boolean chatReadFailed,
                                   ContextCompression.TokenCount baselineTokens, boolean baselineLoading,
                                   long lastChatId, long lastSeconds) {
        if (job != null) {
            var config = job.config;
            String model = job.model == null ? "" : job.model;
            var tokens = job.inputTokens;
            int limit = usageLimit(config, model);
            String usageLabel = tokens.label("上下文");
            String usageValue = tokens.value() >= 0
                ? usage(tokens.value(), config, model)
                : (job.kind == KikoJob.Kind.COMPACT ? "压缩中…" : "统计中…");
            String chatValue;
            if (chatReadFailed) {
                chatValue = "读取失败";
            } else if (job.chatId > 0) {
                if (job.kind == KikoJob.Kind.QUESTION) {
                    int turnNo = job.turn == 0 ? chatTotalTurns + 1 : Math.max(1, chatTotalTurns);
                    chatValue = "#" + job.chatId + " · 第 " + turnNo + " 轮";
                } else {
                    chatValue = "#" + job.chatId + " · " + chatTotalTurns + " 轮";
                }
            } else {
                chatValue = job.kind == KikoJob.Kind.QUESTION ? "新对话 · 第 1 轮" : "新对话 · 0 轮";
            }
            return new View(
                "模型",
                model.isEmpty() ? "未配置" : clipWidth(model, 24),
                usageLabel,
                usageValue,
                tokens.value(),
                limit,
                chatValue,
                clipWidth(job.prompt, 20),
                clipWidth(job.progress(), 22),
                "耗时",
                duration(job.elapsedSeconds()),
                job.modelRound == 0 ? "—" : Integer.toString(job.modelRound)
            );
        }

        String model = idleConfig == null ? "" : idleConfig.defaultModel();
        var tokens = baselineTokens == null ? ContextCompression.TokenCount.UNKNOWN : baselineTokens;
        int limit = usageLimit(idleConfig, model);
        String usageLabel = tokens.label("上下文");
        String usageValue;
        if (tokens.value() >= 0) {
            usageValue = usage(tokens.value(), idleConfig, model);
        } else if (baselineLoading) {
            usageValue = "统计中…";
        } else {
            usageValue = "未计数";
        }
        String chatValue;
        if (chatReadFailed) {
            chatValue = "读取失败";
        } else if (nextChatId > 0) {
            chatValue = "#" + nextChatId + " · " + chatTotalTurns + " 轮";
        } else {
            chatValue = "新对话 · 0 轮";
        }
        String elapsed = nextChatId > 0 && lastChatId == nextChatId && lastSeconds >= 0
            ? duration(lastSeconds) : "—";
        return new View(
            "模型",
            model.isEmpty() ? "未配置" : clipWidth(model, 24),
            usageLabel,
            usageValue,
            tokens.value(),
            limit,
            chatValue,
            "空闲",
            "—",
            "上次耗时",
            elapsed,
            "—"
        );
    }

    public static String windowDetails(long chatId, String model, KikoAiConfig config,
                                       KikoHistory.Counts counts, String label, ContextCompression.TokenCount count) {
        int tokens = count.value();
        int limit = config.compactThresholdTokens();
        String meter = tokens < 0 ? "尚无计数" : "%,d token（占压缩门槛 %.1f%%，距门槛 %,d token）"
            .formatted(tokens, 100.0 * tokens / limit, Math.max(0, limit - tokens));
        int keep = config.historyTurns();
        Integer capacity = config.contextWindows().get(model);
        String window = capacity == null ? "模型总窗口未配置" : "模型总窗口 %,d token".formatted(capacity);
        if (capacity != null && tokens >= 0) window += "（已用 %.1f%%）".formatted(100.0 * tokens / capacity);
        String history = keep == 0 ? "历史输入已关闭" : "近期原文最多携带 " + keep + " 轮";
        if (keep > 0 && counts.pending() > keep) history += "，下次提问前还需整理旧轮次";
        String chatTitle = chatId > 0 ? "对话 #" + chatId : "对话 新对话（下一轮将新建）";
        return chatTitle + " · 当前模型 " + (model == null || model.isBlank() ? "未配置" : model)
            + "\n" + count.label(label) + " · " + meter
            + "\n" + window + " · 自动压缩门槛 " + limit + " token · 单次最大输出 "
            + (config.maxOutputTokens() > 0 ? config.maxOutputTokens() + " token" : "不限")
            + " · 工具调用上限 " + (config.maxToolCalls() > 0 ? config.maxToolCalls() + " 次" : "不限")
            + "\n历史共 " + counts.total() + " 轮，摘要覆盖 " + counts.summarized() + " 轮，尚未归纳 " + counts.pending() + " 轮。" + history + "。";
    }
}
