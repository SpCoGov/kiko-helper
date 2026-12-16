package top.spco.kiko.session;

import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoMessages;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.KikoIntent.Action;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.world.KikoNavigator;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import org.slf4j.Logger;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;

/**
 * {@code /kiko} 子命令与自然语言控制意图（{@link Action}）执行路由器。
 *
 * <p>从 {@link KikoConversations} 拆分，统一处理启停服务、出生点设置、管理员寻路、任务取消/进度/待办/中途引导、
 * 模型与技能面板、历史会话切换删除以及新提问立项入队。
 */
final class KikoCommandRouter {
    private static final Logger LOG = LogUtils.getLogger();

    private KikoCommandRouter() {}

    static int accept(KikoConversations conv, CommandSourceStack source, Action action,
                      String argument, long number, boolean publicReply) {
        var externalCaller = KikoExternalBridge.lookup(source);
        if (externalCaller != null) {
            publicReply = false;
            if (!KikoIntent.isAllowedForExternal(action, externalCaller.canManageSkills())) {
                KikoMessages.send(source, KikoMessages.error("当前聊天平台不支持该管理操作。"));
                return 0;
            }
        }
        String owner = KikoConversations.ownerId(source);
        String arg = argument.strip();
        var job = conv.runningJob(owner);
        try {
            if (action == Action.OFF_TOPIC) {
                String scopeNote = "我负责 Minecraft 和本服的事。可以问我游戏玩法、查仓库库存，或让我帮忙备料。";
                if (publicReply) conv.sayPublic(source.getServer(), scopeNote);
                else KikoMessages.send(source, KikoMessages.info(scopeNote));
                return 1;
            }
            if (action == Action.SCOREBOARD) {
                return conv.configureSidebar(source, arg, conv.isServiceEnabled());
            }
            if (action == Action.START || action == Action.STOP) {
                var player = source.getPlayer();
                if (!source.permissions().hasPermission(Permissions.COMMANDS_ADMIN) || (player != null
                        && !player.createCommandSourceStack().permissions().hasPermission(Permissions.COMMANDS_ADMIN))) {
                    KikoMessages.send(source, KikoMessages.error("只有管理员可以启停麦泽服务。"));
                    return 0;
                }
                int result = conv.service().setEnabled(source, action == Action.START);
                if (!conv.isServiceEnabled()) conv.cancelAll();
                return result;
            }
            if (action == Action.SPAWNPOINT) {
                if (arg.isEmpty()) return conv.service().setSpawn(source, source.getPosition());
                var coordinates = new StringReader(arg);
                try {
                    var pos = Vec3Argument.vec3(false).parse(coordinates).getPosition(source);
                    if (!coordinates.canRead()) return conv.service().setSpawn(source, pos);
                } catch (CommandSyntaxException ignored) {
                }
                KikoMessages.send(source, KikoMessages.error("请输入完整的出生点坐标（x y z）。"));
                return 0;
            }
            if (action == Action.CANCEL) {
                if(job!=null && job.continuation!=null && conv.agent()!=null){
                    var run=job.continuation;
                    var args=new com.google.gson.JsonObject();
                    args.addProperty("id",run.task());args.addProperty("version",run.version());
                    try{
                        conv.agent().store().call(new AgentStore.Actor(owner,KikoConversations.ownerName(source),
                            job.chatId,job.turn,false),"cancel",args);
                    }catch(AgentStore.Conflict changed){
                        KikoMessages.send(source,KikoMessages.warn("任务状态已更新，请用 /kiko task show "+run.task()+" 查看。"));
                    }
                }
                conv.disconnect(owner);
                conv.refreshOwnerSidebarNow(source.getServer(), owner);
                KikoMessages.send(source, job == null
                    ? KikoMessages.info("当前没有正在执行的任务。")
                    : KikoMessages.warn("已取消当前任务并清空待办，已执行的世界操作会保留。"));
                return 1;
            }
            if (action == Action.PROGRESS) {
                KikoMessages.send(source, KikoMessages.progressPanel(job));
                return 1;
            }
            if (action == Action.QUEUE) {
                var pending = job == null ? List.<String>of() : job.queued();
                KikoMessages.send(source, KikoMessages.queuePanel(pending, (int) number));
                return 1;
            }
            if (action == Action.STEER) {
                if (job == null || arg.isEmpty()) {
                    KikoMessages.send(source, KikoMessages.warn("需要有正在执行的任务并填写补充内容。"));
                    return 0;
                }
                if (!job.steer(arg)) {
                    KikoMessages.send(source, KikoMessages.warn("待处理的补充引导已满（上限 16 条）。"));
                    return 0;
                }
                KikoMessages.send(source, KikoMessages.success("已收到补充说明，将在下一轮并入当前任务。"));
                return 1;
            }
            if (action == Action.ASK && arg.isEmpty()) {
                KikoMessages.send(source, KikoMessages.warn("请写明要处理的任务或问题。"));
                return 0;
            }
            if (action == Action.ASK && !conv.isServiceEnabled()) {
                KikoMessages.send(source, KikoMessages.error("麦泽服务已停用。管理员可用 /kiko start 启用。"));
                return 0;
            }
            if (action == Action.MODEL) {
                if (!arg.isEmpty()) {
                    KikoMessages.send(source, KikoMessages.warn("不支持手动切换模型，任务中由模型按复杂度自主决定是否升档。"));
                    return 0;
                }
                var config = KikoAiConfig.load(conv.configFile());
                KikoMessages.send(source, KikoMessages.modelPanel(config, job == null ? null : job.model));
                return 1;
            }
            var skillSvc = conv.skillService();
            if (action == Action.SKILL_SCOPE) {
                return skillSvc.handleSkillScope(source, owner, KikoConversations.ownerName(source), arg);
            }
            if (action == Action.SKILL_DELETE) {
                return skillSvc.handleSkillDelete(source, arg);
            }
            if (action == Action.SKILL_RELOAD || action == Action.SKILL_ENABLE || action == Action.SKILL_DISABLE) {
                return skillSvc.handleSkillToggleOrReload(source, action, arg);
            }
            if (action == Action.SKILL_LIST) {
                return skillSvc.handleSkillList(source, owner, KikoConversations.ownerName(source));
            }
            skillSvc.ensureSkills();

            KikoHistory history = conv.ensureHistory(source.getServer());
            if (action == Action.HISTORY || (action == Action.RESUME && number == 0)) {
                KikoMessages.send(source, KikoMessages.historyPanel(
                    history.listItems(owner, arg), arg, action == Action.RESUME));
                return 1;
            }
            if (action == Action.NEW || action == Action.RESUME || action == Action.DELETE) {
                return handleSessionSwitchOrDelete(conv, history, source, owner, externalCaller != null, job, action, number);
            }
            if (action == Action.CONTEXT && job != null) {
                long activeChatId = job.chatId;
                var counts = activeChatId > 0
                    ? history.counts(activeChatId, job.turn == 0 ? Long.MAX_VALUE : job.turn)
                    : new KikoHistory.Counts(0, 0);
                KikoMessages.send(source, KikoMessages.contextPanel(
                    activeChatId, job.model, job.config, counts, "当前上下文占用", job.inputTokens, null));
                return 1;
            }
            if (action == Action.TRANSCRIPT) {
                var chat = history.findActive(owner);
                if (chat == null) {
                    KikoMessages.send(source, KikoMessages.info("当前还没有对话记录。"));
                } else {
                    KikoMessages.send(source, KikoMessages.transcriptPanel(
                        chat.id(), history.transcriptPage(chat.id(), Math.max(1, (int) number))));
                }
                return 1;
            }
            var kind = switch (action) {
                case ASK -> KikoJob.Kind.QUESTION;
                case COMPACT -> KikoJob.Kind.COMPACT;
                case CONTEXT -> KikoJob.Kind.CONTEXT;
                default -> throw new IllegalArgumentException("Unsupported Kiko action " + action);
            };
            String prompt = switch (kind) {
                case QUESTION, WORLD_EVENT -> argument;
                case COMPACT -> "压缩对话";
                case CONTEXT -> "上下文详情";
            };
            boolean sendPublic = kind == KikoJob.Kind.QUESTION && publicReply;
            if (job != null) {
                int position = job.enqueue(prompt, source, kind, sendPublic);
                if (position == 0) {
                    KikoMessages.send(source, KikoMessages.warn("你的个人待办队列已满（上限 16 项）。"));
                    return 0;
                }
                KikoMessages.send(source, KikoMessages.taskQueued(position, prompt));
                return 1;
            }
            return conv.startJob(owner, new KikoJob<>(owner, prompt, source, kind, sendPublic));
        } catch (IOException | SQLException failure) {
            LOG.error("麦泽无法读取会话或 Skill", failure);
            KikoMessages.send(source, KikoMessages.error("无法读取会话或 Skill，请检查服务端日志。"));
            return 0;
        }
    }

    private static int handleSessionSwitchOrDelete(KikoConversations conv, KikoHistory history,
                                                   CommandSourceStack source, String owner,
                                                   boolean isExternalCaller, KikoJob<CommandSourceStack> job,
                                                   Action action, long number) throws SQLException {
        if (job != null) {
            KikoMessages.send(source, KikoMessages.warn("请等待当前任务队列结束，或先取消任务。  ")
                .append(KikoMessages.runBadge("取消任务", "/kiko cancel", KikoMessages.CORAL,
                    "取消当前任务并清空待办 (/kiko cancel)")));
            return 0;
        }
        String name = KikoConversations.ownerName(source);
        boolean ok = action == Action.DELETE ? history.delete(owner, number) : history.select(owner, name, number);
        if (ok && action != Action.DELETE && (source.getPlayer() != null || isExternalCaller)) {
            history.playerActive(owner, System.nanoTime());
        }
        if (ok) {
            conv.invalidateSidebarHistory(owner);
            conv.refreshOwnerSidebarNow(source.getServer(), owner);
        }
        if (action == Action.NEW && ok) {
            long newId = history.active(owner, name).id();
            KikoMessages.send(source, KikoMessages.success("已开启新对话 #" + newId + "，旧对话仍保留在历史记录中。  ")
                .append(KikoMessages.runBadge("历史对话", "/kiko history", KikoMessages.SKY,
                    "查看历史对话 (/kiko history)")));
        } else if (action == Action.RESUME && ok) {
            KikoMessages.send(source, KikoMessages.success("已恢复对话 #" + number + "。  ")
                .append(KikoMessages.runBadge("查看记录", "/kiko transcript", KikoMessages.SKY,
                    "查看当前对话记录 (/kiko transcript)")));
        } else if (action == Action.DELETE && ok) {
            KikoMessages.send(source, KikoMessages.success("已删除历史对话 #" + number + "。"));
        } else {
            KikoMessages.send(source, KikoMessages.error("找不到编号为 #" + number + " 的个人对话。"));
        }
        return ok ? 1 : 0;
    }

    /**
     * 通过实体控制权租约立即执行或排队执行管理员 {@code /kiko goto} 路线。
     */
    static int adminGotoStops(KikoConversations conv, CommandSourceStack source, List<KikoNavigator.Stop> stops,
                              KikoNavigator.Travel travel) {
        var server = source.getServer();
        var entityLease = conv.entityLease();
        var token = new KikoEntityLease.AdminGotoToken();
        var requesterId = source.getPlayer() != null ? source.getPlayer().getUUID() : null;
        int[] immediateResult = {1};
        int ahead = entityLease.acquireOrEnqueueAdmin(token, () -> {
            Runnable start = () -> {
                if (!entityLease.isHolding(token)) return;
                var ready = conv.service().requestPlayer(server);
                if (!ready.isDone()) KikoMessages.send(source, KikoMessages.info("等待麦泽上线后开始寻路。"));
                ready.whenComplete((ignored, failure) -> {
                    // 等待权限资料期间允许 /kiko goto stop 或新路线取代当前请求。
                    if (!entityLease.isHolding(token)) return;
                    var live = requesterId != null && server.getPlayerList().getPlayer(requesterId) instanceof ServerPlayer online
                        ? online.createCommandSourceStack() : source;
                    try {
                        if (failure == null) {
                            immediateResult[0] = KikoNavigator.gotoRouteCommand(live, stops, travel, () -> entityLease.release(token));
                            return;
                        }
                        KikoMessages.send(live, KikoMessages.error("麦泽上线失败，未开始寻路。"));
                    } catch (RuntimeException err) {
                        LOG.error("启动麦泽寻路失败", err);
                        KikoMessages.send(live, KikoMessages.error("麦泽寻路启动失败。"));
                    }
                    immediateResult[0] = 0;
                    entityLease.release(token);
                });
            };
            if (server.isSameThread()) start.run();
            else server.execute(start);
        });
        if (ahead > 0) {
            KikoMessages.send(source, KikoMessages.info("麦泽正在执行任务，已排入移动队列（前方 " + ahead + " 项）  ")
                .append(KikoMessages.runBadge("取消寻路", "/kiko goto stop", KikoMessages.CORAL,
                    "取消排队中的麦泽寻路 (/kiko goto stop)")));
            return 1;
        }
        return immediateResult[0];
    }

    static int adminGotoStop(KikoEntityLease entityLease, CommandSourceStack source) {
        if (entityLease.cancelQueuedAdminGoto()) {
            KikoMessages.send(source, KikoMessages.success("已取消排队中的麦泽寻路。"));
            return 1;
        }
        if (!KikoNavigator.hasActiveCommand() && entityLease.releaseActiveAdminGoto()) {
            KikoMessages.send(source, KikoMessages.success("已取消排队中的麦泽寻路。"));
            return 1;
        }
        int stopped = KikoNavigator.stopCommand(source);
        entityLease.releaseActiveAdminGoto();
        return stopped;
    }
}
