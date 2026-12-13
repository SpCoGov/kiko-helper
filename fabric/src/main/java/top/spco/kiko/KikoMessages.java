package top.spco.kiko;

import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.session.KikoHistory;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoWarehouseVisualizer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.StringUtil;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 麦泽游戏内聊天消息色板、交互式点击徽章与各类状态面板构建器。
 *
 * <p>Markdown 正文解析委托给 {@link KikoMarkdown}，本类保留统一入口以兼容外部调用。
 */
public final class KikoMessages {
    public static final int GOLD = 0xF5B841;
    public static final int TEXT = 0xE6EDF3;
    public static final int BRIGHT = 0xFFFFFF;
    public static final int MUTED = 0x8B949E;
    public static final int DIM = 0x6E7681;
    public static final int SKY = 0x6CB6FF;
    public static final int CYAN = 0x56D4DD;
    public static final int CODE = 0xA5D6FF;
    public static final int PROGRESS_TEXT = 0xBEE3F8;
    public static final int MINT = 0x56D364;
    public static final int AMBER = 0xE3B341;
    public static final int CORAL = 0xFF7B72;
    public static final int LAVENDER = 0xD2A8FF;

    private KikoMessages() {}

    public static Style style(int rgb) {
        return Style.EMPTY.withColor(TextColor.fromRgb(rgb)).withBold(false);
    }

    public static MutableComponent styled(String text, int rgb) {
        return Component.literal(text).setStyle(style(rgb));
    }

    /**
     * 向命令发起方发送系统消息；若发起方为玩家，优先通过当前在线实例投递以兼容跨轮异步完成后玩家重连。
     */
    public static void send(CommandSourceStack source, Component message) {
        if (source == null || message == null) return;
        var player = source.getPlayer();
        if (player == null) {
            source.sendSystemMessage(message);
            return;
        }
        var server = source.getServer();
        ServerPlayer live = server == null ? player : server.getPlayerList().getPlayer(player.getUUID());
        (live != null ? live : player).sendSystemMessage(message);
    }

    public static MutableComponent joinLines(List<? extends Component> lines) {
        var root = Component.empty();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) root.append("\n");
            root.append(lines.get(i));
        }
        return root;
    }

    public static MutableComponent prefix() {
        return Component.empty()
            .append(styled("麦泽", GOLD))
            .append(styled(" · ", DIM));
    }

    public static MutableComponent header(String title, String subtitle) {
        var line = Component.empty()
            .append(styled("✦ ", GOLD))
            .append(styled("麦泽", GOLD))
            .append(styled(" · ", DIM))
            .append(styled(title, SKY));
        if (subtitle != null && !subtitle.isBlank()) {
            line.append(styled("  " + subtitle, MUTED));
        }
        return line;
    }

    public static MutableComponent info(String message) {
        return prefix().append(styled(message, TEXT));
    }

    public static MutableComponent success(String message) {
        return prefix().append(styled("✔ ", MINT)).append(styled(message, TEXT));
    }

    public static MutableComponent warn(String message) {
        return prefix().append(styled("! ", AMBER)).append(styled(message, AMBER));
    }

    public static MutableComponent error(String message) {
        return prefix().append(styled("✖ ", CORAL)).append(styled(message, CORAL));
    }

    public static MutableComponent progressLine(String message) {
        String plain = message == null ? "" : message.replace("**", "").replace("`", "");
        return Component.empty()
            .append(styled("麦泽", GOLD))
            .append(styled(" ▸ ", CYAN))
            .append(styled(plain, PROGRESS_TEXT));
    }

    public static MutableComponent runBadge(String label, String command, int rgb, String hover) {
        return Component.literal("[" + label + "]").setStyle(style(rgb)
            .withClickEvent(new ClickEvent.RunCommand(command))
            .withHoverEvent(new HoverEvent.ShowText(styled(hover, TEXT))));
    }

    public static MutableComponent suggestBadge(String label, String command, int rgb, String hover) {
        return Component.literal("[" + label + "]").setStyle(style(rgb)
            .withClickEvent(new ClickEvent.SuggestCommand(command))
            .withHoverEvent(new HoverEvent.ShowText(styled(hover, TEXT))));
    }

    public static MutableComponent copyBadge(String label, String value, int rgb, String hover) {
        return Component.literal("[" + label + "]").setStyle(style(rgb)
            .withUnderlined(true)
            .withClickEvent(new ClickEvent.CopyToClipboard(value))
            .withHoverEvent(new HoverEvent.ShowText(styled(hover, TEXT))));
    }

    public static MutableComponent urlLink(String label, URI url, int rgb, String hover) {
        return Component.literal(label).setStyle(style(rgb)
            .withUnderlined(true)
            .withClickEvent(new ClickEvent.OpenUrl(url))
            .withHoverEvent(new HoverEvent.ShowText(styled(hover, TEXT))));
    }

    public static List<MutableComponent> formatMarkdownLines(String markdown) {
        return KikoMarkdown.formatMarkdownLines(markdown);
    }

    public static MutableComponent formatMarkdown(String markdown) {
        return KikoMarkdown.formatMarkdown(markdown);
    }

    public static MutableComponent publicReply(String answer) {
        return KikoMarkdown.publicReply(answer);
    }

    public static MutableComponent externalReply(String answer) {
        return KikoMarkdown.externalReply(answer);
    }

    public static MutableComponent taskAccepted(String prompt) {
        return info("已接到任务：")
            .append(styled(KikoSidebar.clip(prompt, 44), CYAN))
            .append(styled("  ", DIM))
            .append(runBadge("取消", "/kiko cancel", CORAL, "点击取消当前任务并清空待办 (/kiko cancel)"));
    }

    public static MutableComponent taskQueued(int position, String label) {
        return info("已排入个人待办第 ")
            .append(styled(Integer.toString(position), SKY))
            .append(styled(" 位（" + KikoSidebar.clip(label, 32) + "）  ", TEXT))
            .append(runBadge("查看待办", "/kiko queue", SKY, "查看个人待办队列 (/kiko queue)"))
            .append(styled(" ", DIM))
            .append(runBadge("取消全部", "/kiko cancel", CORAL, "取消当前任务并清空待办 (/kiko cancel)"));
    }

    public static MutableComponent replyPanel(long chatId, String model, long elapsedSeconds, String answer) {
        var metaParts = new ArrayList<String>(3);
        if (chatId > 0) metaParts.add("#" + chatId);
        if (model != null && !model.isBlank()) metaParts.add(model);
        if (elapsedSeconds > 0) metaParts.add(KikoSidebar.duration(elapsedSeconds));

        var lines = new ArrayList<Component>();
        var head = Component.empty()
            .append(styled("✦ ", GOLD))
            .append(styled("麦泽", GOLD));
        if (!metaParts.isEmpty()) {
            head.append(styled("  " + String.join(" · ", metaParts), MUTED));
        }
        lines.add(head);

        var bodyLines = formatMarkdownLines(answer);
        if (bodyLines.isEmpty()) {
            lines.add(styled(StringUtil.filterText(StringUtil.stripColor(answer == null ? "" : answer)), TEXT));
        } else {
            lines.addAll(bodyLines);
        }

        return joinLines(lines);
    }

    public static MutableComponent progressPanel(KikoJob<?> job) {
        if (job == null) {
            return info("当前空闲，没有正在执行的任务。");
        }
        var lines = new ArrayList<Component>();
        String chatTag = job.chatId > 0 ? "对话 #" + job.chatId : "新对话";
        lines.add(header("任务进度", chatTag));
        lines.add(styled("  任务：", MUTED).append(styled(KikoSidebar.clip(job.prompt, 72), TEXT)));
        lines.add(styled("  状态：", MUTED).append(styled(job.activity, CYAN)));
        String modelName = job.model == null || job.model.isBlank() ? "未配置" : job.model;
        String roundText = job.modelRound > 0 ? "第 " + job.modelRound + " 轮" : "准备中";
        lines.add(styled("  执行：", MUTED)
            .append(styled(modelName, SKY))
            .append(styled(" · " + roundText + " · 已用时 " + KikoSidebar.duration(job.elapsedSeconds()), TEXT)));

        var queued = job.queued();
        var actionRow = styled("  待办：", MUTED)
            .append(styled(queued.size() + " 项  ", queued.isEmpty() ? MUTED : AMBER));
        if (!queued.isEmpty()) {
            actionRow.append(runBadge("查看待办", "/kiko queue", SKY, "查看待办队列 (/kiko queue)"))
                .append(styled(" ", DIM));
        }
        actionRow.append(runBadge("取消任务", "/kiko cancel", CORAL, "取消当前任务并清空待办 (/kiko cancel)"));
        lines.add(actionRow);
        return joinLines(lines);
    }

    public static MutableComponent queuePanel(List<String> pending, int index) {
        if (pending == null || pending.isEmpty()) {
            return info("当前没有待办任务。");
        }
        if (index != 0 && (index < 1 || index > pending.size())) {
            return warn("请指定第 1 到 " + pending.size() + " 项待办。");
        }
        var lines = new ArrayList<Component>();
        if (index == 0) {
            lines.add(header("个人待办队列", "共 " + pending.size() + " / 16 项")
                .append(styled("  ", DIM))
                .append(runBadge("取消全部", "/kiko cancel", CORAL, "取消当前任务并清空待办 (/kiko cancel)")));
            for (int i = 0; i < pending.size(); i++) {
                int no = i + 1;
                lines.add(styled("  #" + no + " ", SKY)
                    .append(styled(KikoSidebar.clip(pending.get(i), 64), TEXT)));
            }
        } else {
            lines.add(header("待办详情", "第 " + index + " / " + pending.size() + " 项")
                .append(styled("  ", DIM))
                .append(runBadge("全部待办", "/kiko queue", SKY, "查看完整待办列表 (/kiko queue)")));
            lines.add(styled("  " + StringUtil.filterText(StringUtil.stripColor(pending.get(index - 1))), TEXT));
        }
        return joinLines(lines);
    }

    /**
     * 构建模型配置与多供应商配置组概览面板（{@code /kiko model}）。
     */
    public static MutableComponent modelPanel(KikoAiConfig config, String runningModel) {
        String defaultName = config == null || config.defaultModel().isEmpty() ? "未配置" : config.defaultModel();
        List<String> tier = config == null ? List.of() : config.models();
        var lines = new ArrayList<Component>();
        lines.add(header("模型配置", null));
        if (config != null && (!config.activeProfile().isEmpty() || !config.profiles().isEmpty())) {
            String activeLabel = config.activeProfile().isEmpty() ? "顶层默认" : config.activeProfile();
            var profileLine = styled("  当前配置组：", MUTED)
                .append(styled(activeLabel, config.activeProfile().isEmpty() ? TEXT : LAVENDER));
            if (!config.profiles().isEmpty()) {
                profileLine.append(styled("（可选：" + String.join("、", config.profiles()) + "）", MUTED));
            }
            lines.add(profileLine);
        }
        lines.add(styled("  默认模型：", MUTED).append(styled(defaultName, CYAN)));
        if (runningModel != null && !runningModel.isBlank()) {
            lines.add(styled("  当前任务：", MUTED).append(styled(runningModel, MINT)));
        }
        var tierLine = styled("  模型梯队：", MUTED);
        if (tier.isEmpty()) {
            tierLine.append(styled("未配置", MUTED));
        } else {
            for (int i = 0; i < tier.size(); i++) {
                if (i > 0) tierLine.append(styled(" → ", DIM));
                tierLine.append(styled(tier.get(i), i == 0 ? CYAN : SKY));
            }
        }
        lines.add(tierLine);
        lines.add(styled("  调度方式：", MUTED).append(styled("由模型根据任务客观复杂度自主决定是否升档", TEXT)));
        return joinLines(lines);
    }

    public static MutableComponent skillListPanel(List<SkillCatalog.SkillDetail> details) {
        return skillListPanel(details, "", "");
    }

    public static MutableComponent skillListPanel(List<SkillCatalog.SkillDetail> details,
                                                  String viewerOwnerId, String viewerOwnerName) {
        var lines = new ArrayList<Component>();
        lines.add(header("技能目录", "共 " + details.size() + " 项")
            .append(styled("  ", DIM))
            .append(runBadge("↻ 重载", "/kiko skill reload", SKY, "重新加载 config/kiko/skills 目录 (/kiko skill reload)")));
        if (details.isEmpty()) {
            lines.add(styled("  当前没有任何可用或已安装的 Skill。", MUTED));
            return joinLines(lines);
        }
        boolean hasViewer = (viewerOwnerId != null && !viewerOwnerId.isBlank())
            || (viewerOwnerName != null && !viewerOwnerName.isBlank());
        for (var skill : details) {
            boolean hasError = skill.error() != null && !skill.error().isBlank();
            var row = styled("  ", DIM);
            if (hasError) {
                row.append(styled("[异常] ", CORAL));
            } else if (skill.enabled()) {
                row.append(styled("[启用] ", MINT));
            } else {
                row.append(styled("[停用] ", MUTED));
            }
            row.append(styled(skill.name(), CYAN));
            if (skill.overridden()) row.append(styled(" (服内覆盖)", AMBER));
            else if (skill.builtin()) row.append(styled(" (内置)", MUTED));
            if (!skill.allowedUsers().isEmpty()) {
                boolean applies = !hasViewer || SkillCatalog.matchesUser(skill.allowedUsers(), viewerOwnerId, viewerOwnerName);
                row.append(styled(" [仅限: " + String.join(", ", skill.allowedUsers()) + "]", applies ? LAVENDER : MUTED));
            }
            row.append(styled(" — ", DIM))
                .append(styled(hasError ? skill.error() : skill.description(), hasError ? CORAL : TEXT))
                .append(styled("  ", DIM));
            if (skill.enabled()) {
                row.append(runBadge("停用", "/kiko skill disable " + skill.name(), AMBER,
                    "点击停用技能 " + skill.name()));
            } else {
                row.append(runBadge("启用", "/kiko skill enable " + skill.name(), MINT,
                    "点击启用技能 " + skill.name()));
            }
            row.append(styled(" ", DIM))
                .append(suggestBadge("范围", "/kiko skill scope " + skill.name() + " ", LAVENDER,
                    "设置技能仅对特定用户的对话生效（如 /kiko skill scope " + skill.name() + " @s 或 all）"));
            if (!skill.builtin() || skill.overridden()) {
                row.append(styled(" ", DIM))
                    .append(suggestBadge(skill.overridden() ? "移除覆盖" : "删除",
                        "/kiko skill delete " + skill.name(), CORAL,
                        skill.overridden()
                            ? "点击填入命令，移除服内覆盖并恢复内置版本 (/kiko skill delete " + skill.name() + ")"
                            : "点击填入删除命令 (/kiko skill delete " + skill.name() + ")"));
            }
            lines.add(row);
        }
        return joinLines(lines);
    }

    public static MutableComponent skillScopePanel(SkillCatalog.SkillDetail skill,
                                                   String viewerOwnerId, String viewerOwnerName) {
        var lines = new ArrayList<Component>();
        lines.add(header("技能作用范围", skill.name()));
        if (skill.allowedUsers().isEmpty()) {
            lines.add(styled("  当前范围：", MUTED).append(styled("全部用户（对所有用户的对话生效）", MINT)));
        } else {
            boolean applies = SkillCatalog.matchesUser(skill.allowedUsers(), viewerOwnerId, viewerOwnerName);
            lines.add(styled("  当前范围：", MUTED)
                .append(styled("仅限指定用户 — " + String.join("、", skill.allowedUsers()), LAVENDER))
                .append(styled(applies ? "（对你的对话生效）" : "（对你的对话不生效）", applies ? MINT : AMBER)));
        }
        var actions = styled("  快捷设置：", MUTED)
            .append(runBadge("设为仅自己", "/kiko skill scope " + skill.name() + " @s", LAVENDER,
                "将该技能限定为仅在你的对话中生效"))
            .append(styled(" ", DIM))
            .append(runBadge("恢复全部用户", "/kiko skill scope " + skill.name() + " all", MINT,
                "取消用户限制，对所有用户的对话生效"))
            .append(styled(" ", DIM))
            .append(suggestBadge("指定其他用户", "/kiko skill scope " + skill.name() + " ", SKY,
                "填入命令并手动输入玩家名、UUID、console 或 qq:账号（多个用逗号分隔）"));
        lines.add(actions);
        return joinLines(lines);
    }

    public static MutableComponent historyPanel(List<KikoHistory.HistoryItem> items, String keyword, boolean forResume) {
        String cleanKeyword = keyword == null ? "" : keyword.strip();
        String title = forResume ? "恢复历史对话" : "历史对话";
        String sub = cleanKeyword.isEmpty() ? "最近 " + items.size() + " 段" : "搜索「" + cleanKeyword + "」";
        var lines = new ArrayList<Component>();
        lines.add(header(title, sub)
            .append(styled("  ", DIM))
            .append(runBadge("+ 新对话", "/kiko new", MINT, "开启一段新对话 (/kiko new)")));
        if (items.isEmpty()) {
            lines.add(styled(cleanKeyword.isEmpty() ? "  还没有历史对话记录。" : "  没有匹配的对话记录。", MUTED));
            return joinLines(lines);
        }
        for (var item : items) {
            var row = styled("  #" + item.id() + " ", SKY);
            if (item.active()) {
                row.append(styled("[当前] ", MINT));
            } else {
                row.append(runBadge("恢复", "/kiko resume " + item.id(), MINT,
                        "点击恢复对话 #" + item.id() + " (/kiko resume " + item.id() + ")"))
                    .append(styled(" ", DIM));
            }
            row.append(suggestBadge("删除", "/kiko delete " + item.id(), CORAL,
                    "点击填入删除命令 (/kiko delete " + item.id() + ")"))
                .append(styled(" (" + item.turnCount() + " 轮) ", MUTED))
                .append(styled(KikoSidebar.clip(item.preview(), 45), TEXT));
            lines.add(row);
        }
        return joinLines(lines);
    }

    public static MutableComponent transcriptPanel(long chatId, KikoHistory.TranscriptPage pageData) {
        if (chatId <= 0 || pageData == null || pageData.totalTurns() == 0) {
            return info("当前对话还没有消息记录。");
        }
        if (pageData.turns().isEmpty()) {
            return warn("第 " + pageData.page() + " 页没有记录（共 " + pageData.totalPages() + " 页）。  ")
                .append(runBadge("第 1 页", "/kiko transcript 1", SKY, "查看第 1 页记录"))
                .append(styled(" ", DIM))
                .append(runBadge("末页", "/kiko transcript " + pageData.totalPages(), SKY,
                    "查看第 " + pageData.totalPages() + " 页记录"));
        }
        var lines = new ArrayList<Component>();
        lines.add(header("对话 #" + chatId + " 记录",
            "第 " + pageData.page() + " / " + pageData.totalPages() + " 页 · 共 " + pageData.totalTurns() + " 轮"));
        for (var turn : pageData.turns()) {
            lines.add(Component.empty()
                .append(styled("  ▸ 你：", LAVENDER))
                .append(styled(StringUtil.filterText(StringUtil.stripColor(turn.prompt())), TEXT)));
            var answerLines = formatMarkdownLines(turn.answer());
            if (answerLines.isEmpty()) {
                lines.add(Component.empty()
                    .append(styled("  ▸ 麦泽：", GOLD))
                    .append(styled("（无内容）", MUTED)));
            } else {
                lines.add(Component.empty()
                    .append(styled("  ▸ 麦泽：", GOLD))
                    .append(answerLines.getFirst()));
                for (int i = 1; i < answerLines.size(); i++) {
                    lines.add(styled("    ", DIM).append(answerLines.get(i)));
                }
            }
        }
        if (pageData.totalPages() > 1) {
            var nav = styled("  ", DIM);
            if (pageData.page() > 1) {
                nav.append(runBadge("« 上一页", "/kiko transcript " + (pageData.page() - 1), SKY,
                        "查看第 " + (pageData.page() - 1) + " 页"))
                    .append(styled("  ", DIM));
            }
            nav.append(styled("第 " + pageData.page() + " / " + pageData.totalPages() + " 页", MUTED));
            if (pageData.page() < pageData.totalPages()) {
                nav.append(styled("  ", DIM))
                    .append(runBadge("下一页 »", "/kiko transcript " + (pageData.page() + 1), SKY,
                        "查看第 " + (pageData.page() + 1) + " 页"));
            }
            lines.add(nav);
        }
        return joinLines(lines);
    }

    /**
     * 构建当前对话上下文窗口占用与压缩门槛面板（{@code /kiko context}）。
     */
    public static MutableComponent contextPanel(long chatId, String model, KikoAiConfig config,
                                                KikoHistory.Counts counts, String label,
                                                ContextCompression.TokenCount count, String problem) {
        int tokens = count.value();
        int limit = config.compactThresholdTokens();
        String chatTitle = chatId > 0 ? "对话 #" + chatId : "新对话（下一轮将新建）";
        String modelTitle = model == null || model.isBlank() ? "未配置" : model;

        var lines = new ArrayList<Component>();
        lines.add(header("上下文占用", chatTitle + " · 模型 " + modelTitle));

        var meterLine = styled("  " + count.label(label) + "：", MUTED);
        if (tokens < 0) {
            meterLine.append(styled("尚无计数", AMBER));
        } else {
            double ratio = limit > 0 ? (double) tokens / limit : 0.0;
            int barColor = ratio >= 0.85 ? CORAL : ratio >= 0.60 ? AMBER : MINT;
            int filled = Math.clamp((int) Math.round(ratio * 10.0), 0, 10);
            String bar = "■".repeat(filled) + "□".repeat(10 - filled);
            meterLine.append(styled(bar + " ", barColor))
                .append(styled(String.format(Locale.ROOT, "%,d token", tokens), barColor))
                .append(styled(String.format(Locale.ROOT, "（占压缩门槛 %.1f%%，距门槛 %,d token）",
                    100.0 * ratio, Math.max(0, limit - tokens)), TEXT));
        }
        lines.add(meterLine);

        Integer capacity = config.contextWindows().get(model);
        String windowText = capacity == null ? "未配置" : String.format(Locale.ROOT, "%,d token", capacity);
        if (capacity != null && tokens >= 0 && capacity > 0) {
            windowText += String.format(Locale.ROOT, "（已用 %.1f%%）", 100.0 * tokens / capacity);
        }
        String maxOutputText = config.maxOutputTokens() > 0
            ? String.format(Locale.ROOT, "%,d", config.maxOutputTokens()) : "不限";
        String toolLimitText = config.maxToolCalls() > 0 ? config.maxToolCalls() + " 次" : "不限";
        lines.add(styled("  模型窗口：", MUTED).append(styled(windowText, SKY))
            .append(styled(" · 压缩门槛 ", MUTED)).append(styled(String.format(Locale.ROOT, "%,d", limit), TEXT))
            .append(styled(" · 最大输出 ", MUTED)).append(styled(maxOutputText, TEXT))
            .append(styled(" · 工具上限 ", MUTED)).append(styled(toolLimitText, TEXT)));

        int keep = config.historyTurns();
        String keepText = keep == 0 ? "历史输入已关闭" : "近期原文最多携带 " + keep + " 轮";
        if (keep > 0 && counts.pending() > keep) keepText += "（下次提问前自动归纳旧轮次）";
        var historyLine = styled("  历史轮次：", MUTED)
            .append(styled("共 " + counts.total() + " 轮", TEXT))
            .append(styled("（已摘要 " + counts.summarized() + " · 待归纳 " + counts.pending() + "）· " + keepText, MUTED));
        if (counts.pending() > 0 && chatId > 0) {
            historyLine.append(styled("  ", DIM))
                .append(runBadge("立即压缩", "/kiko compact", MINT, "将已完成轮次归纳进摘要 (/kiko compact)"));
        }
        lines.add(historyLine);

        if (problem != null && !problem.isBlank()) {
            lines.add(styled("  ! " + problem.strip(), AMBER));
        }
        return joinLines(lines);
    }

    /**
     * 构建已登记仓库列表面板（{@code /kiko warehouse}），管理员视图附带粒子展示快捷徽章。
     */
    public static MutableComponent warehouseListPanel(List<KikoWarehouseVisualizer.WarehouseEntry> entries,
                                                      boolean isAdmin,
                                                      boolean displayingParticles) {
        var lines = new ArrayList<Component>();
        long withTables = entries == null ? 0L : entries.stream().filter(e -> !e.tables().isEmpty()).count();
        long withStonecutters = entries == null ? 0L : entries.stream().filter(e -> !e.stonecutters().isEmpty()).count();
        String subtitle = entries == null || entries.isEmpty()
            ? "共 0 座"
            : "共 " + entries.size() + " 座 · 含工作台 " + withTables + " 座 · 含切石机 " + withStonecutters + " 座";
        var head = header("仓库列表", subtitle);
        if (isAdmin && entries != null && !entries.isEmpty()) {
            head.append(styled("  ", DIM))
                .append(runBadge("✦ 展示全部粒子", "/kiko warehouse show *", CYAN,
                    "在世界中播放全部仓库的范围线框、工作台与切石机粒子 (/kiko warehouse show *)"));
        }
        if (isAdmin && displayingParticles) {
            head.append(styled(" ", DIM))
                .append(runBadge("停止粒子", "/kiko warehouse hide", CORAL,
                    "停止正在播放的仓库粒子 (/kiko warehouse hide)"));
        }
        lines.add(head);

        if (entries == null || entries.isEmpty()) {
            lines.add(styled("  当前还没有已登记的仓库。", MUTED));
            return joinLines(lines);
        }

        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            var w = entry.warehouse();
            var row = styled("  " + (i + 1) + ". ", GOLD)
                .append(styled(w.name(), CYAN));
            if (!w.aliases().isEmpty()) {
                row.append(styled(" [" + String.join("、", w.aliases()) + "]", MUTED));
            }
            row.append(styled(" · ", DIM))
                .append(styled(w.dimension(), SKY));
            if (entry.bounds() != null) {
                var b = entry.bounds();
                String span = String.format(Locale.ROOT, " (%d, %d, %d)→(%d, %d, %d)",
                    b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
                row.append(styled(span, TEXT));
            }
            row.append(styled(String.format(Locale.ROOT, " · %,d 格", entry.effectiveBlocks()), MUTED));
            if (isAdmin) {
                row.append(styled("  ", DIM))
                    .append(runBadge("播放粒子", "/kiko warehouse show " + w.name(), MINT,
                        "在世界中展示「" + w.name() + "」的范围、工作台与切石机粒子"));
            }
            lines.add(row);

            var tableLine = styled("     工作台：", MUTED);
            if (entry.tables().isEmpty()) {
                tableLine.append(styled("无", AMBER));
            } else {
                tableLine.append(styled("有（" + entry.tables().size() + " 个）", MINT));
                for (int tIdx = 0; tIdx < entry.tables().size(); tIdx++) {
                    var t = entry.tables().get(tIdx);
                    tableLine.append(styled(tIdx == 0 ? " " : "、", DIM));
                    String coord = "(" + t.x() + ", " + t.y() + ", " + t.z() + ")";
                    if ("missing".equals(t.state())) {
                        tableLine.append(styled(coord + "[方块缺失]", CORAL));
                    } else {
                        tableLine.append(styled(coord, CODE));
                    }
                }
            }
            if (w.description() != null && !w.description().isBlank()) {
                tableLine.append(styled(" · ", DIM))
                    .append(styled(KikoSidebar.clip(w.description(), 42), MUTED));
            }
            lines.add(tableLine);

            var stonecutterLine = styled("     切石机：", MUTED);
            if (entry.stonecutters().isEmpty()) {
                stonecutterLine.append(styled("无", AMBER));
            } else {
                stonecutterLine.append(styled("有（" + entry.stonecutters().size() + " 个）", CYAN));
                for (int sIdx = 0; sIdx < entry.stonecutters().size(); sIdx++) {
                    var s = entry.stonecutters().get(sIdx);
                    stonecutterLine.append(styled(sIdx == 0 ? " " : "、", DIM));
                    String coord = "(" + s.x() + ", " + s.y() + ", " + s.z() + ")";
                    if ("missing".equals(s.state())) {
                        stonecutterLine.append(styled(coord + "[方块缺失]", CORAL));
                    } else {
                        stonecutterLine.append(styled(coord, CODE));
                    }
                }
            }
            lines.add(stonecutterLine);
        }
        return joinLines(lines);
    }
}
