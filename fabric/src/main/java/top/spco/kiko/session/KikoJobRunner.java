package top.spco.kiko.session;

import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoMessages;
import top.spco.kiko.KikoSidebar;
import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoIntent.Action;
import top.spco.kiko.ai.KikoResearch;
import top.spco.kiko.ai.KikoWorkers;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoSchematics;
import com.google.gson.JsonArray;
import com.mojang.logging.LogUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单个玩家任务的后台虚拟线程执行器与主线程收尾协调器。
 *
 * <p>负责组装世界实时工具回调（含麦泽实体排他租约排队与服务端主线程调度）、
 * 执行问答/手动压缩/上下文统计三类任务，并在落库后回主线程投递聊天回复与推进待办队列。
 */
final class KikoJobRunner {
    private static final Logger LOG = LogUtils.getLogger();

    private KikoJobRunner() {}

    static KikoTools.LiveTool buildLiveToolExecutor(KikoConversations conv, MinecraftServer server, String owner,
                                                    CommandSourceStack source, KikoJob<CommandSourceStack> job) {
        return (name, args) -> {
            if (KikoSchematics.isFileQuery(name)) {
                return KikoSchematics.query(server, name, args,
                    () -> conv.runningJob(owner) == job);
            }
            if (KikoEntityLease.requiresBodyLease(name)) {
                String prevActivity = job.activity;
                var step = job.telemetry.beginStep("等待麦泽使用权", name + " · 与其他玩家共享实体，按先后顺序排队");
                try {
                    conv.entityLease().acquire(job, ahead -> {
                        job.activity = "等待麦泽空闲（前方排队 " + ahead + " 项）";
                        step.detail(name + " · 前方排队 " + ahead + " 项");
                    });
                } catch (IOException leaseTimeout) {
                    step.failed(leaseTimeout);
                    return Map.of("error", leaseTimeout.getMessage());
                } catch (InterruptedException interrupted) {
                    step.failed(interrupted);
                    throw interrupted;
                } finally {
                    step.close();
                    job.activity = prevActivity;
                }
            }
            var queued = job.telemetry.beginStep("等待服务器调度", name + " · 等待服务器主线程接收任务");
            try {
                var call = server.submit(() -> {
                    queued.close();
                    var execution = job.telemetry.beginStep("服务器同步处理", name + " · 主线程查询或启动世界动作");
                    try {
                        if (conv.runningJob(owner) != job || (job.continuation!=null &&
                                (conv.agent()==null || !conv.agent().store().valid(job.continuation)))) {
                            execution.finish("cancelled");
                            return Map.of("error", "任务已取消。");
                        }
                        if (name.equals("execute_command") && !job.beginCommand(args.get("command").getAsString())) {
                            execution.finish("skipped");
                            return Map.of("skipped", "本次请求已提交过这条命令，或玩家刚刚更新了要求。");
                        }
                        Object response = switch (name) {
                            case "get_aura_status", "set_aura", "set_aura_preset", "stop_aura" -> conv.auraTool(job, name, args);
                            case "manage_event_subscriptions" -> conv.eventTool(args);
                            case "send_public_chat" -> {
                                String message = args.get("message").getAsString().strip();
                                conv.sayPublic(server, message);
                                yield Map.of("status", "queued", "message", message);
                            }
                            default -> AgentRuntime.world(job, source, top.spco.kiko.KikoPlayer.online(server), name, args);
                        };
                        execution.finish(response instanceof CompletableFuture<?>
                            ? "completed"
                            : KikoTelemetry.classifyToolResult(response));
                        return response;
                    } catch (SQLException failure) {
                        execution.failed(failure);
                        throw new java.util.concurrent.CompletionException(failure);
                    } catch (Exception failure) {
                        execution.failed(failure);
                        throw failure;
                    } finally {
                        execution.close();
                    }
                });
                return job.awaitWorldTool(name, call);
            } catch (Exception failure) {
                queued.failed(failure);
                throw failure;
            } finally {
                queued.close();
            }
        };
    }

    static void executeJobWorker(KikoConversations conv, String owner, String callerName,
                                 KikoExternalBridge.ExternalCaller externalCaller, boolean hasAutoIdleSession,
                                 boolean compact, boolean inspect, boolean question,
                                 KikoHistory.Chat chat, int pending, KikoAiConfig config, String model,
                                 MinecraftServer server, Path historyFile, Path memory,
                                 AtomicReference<SkillCatalog> jobCatalogRef, KikoTools.LiveTool live,
                                 KikoJob<CommandSourceStack> job, CompletableFuture<Void> ready) {
        var source = job.source;
        String result;
        KikoHistory.Note note = null;
        KikoHistory.ContextStamp inspectedStamp = null;
        KikoHistory.Counts inspectedCounts = null;
        String inspectedProblem = "";
        boolean ok;
        try {
            // LuckPerms 可能异步加载身份。只阻塞当前虚拟线程，其他会话共用同一份上线通知。
            if (!ready.isDone()) job.activity = "等待麦泽上线";
            ready.get(30, TimeUnit.SECONDS);
            if (job.cancelled) throw new InterruptedException();
            try (var reader = new KikoHistory(historyFile)) {
                OpenAi.Transport baseTransport = OpenAi.transport(config);
                var compression = new ContextCompression(model, config, baseTransport, job.telemetry, compact ? "compact" : "main");
                if (compact) {
                    job.activity = "正在压缩对话";
                    if (chat == null) result = "当前没有需要压缩的对话记录。";
                    else if (pending == 0) result = "对话 #" + chat.id() + " 没有需要压缩的新记录。";
                    else {
                        note = reader.compact(chat.id(), compression);
                        result = "已将对话 #" + chat.id() + " 的 " + pending + " 轮新增记录写入摘要，完整原文仍可查阅。";
                        if (config.historyTurns() == 0) result += " 当前 historyTurns=0，后续提问不会携带历史。";
                    }
                } else try (var tools = job.kind == KikoJob.Kind.WORLD_EVENT
                    ? KikoTools.forWorldEvents(memory, config, live, jobCatalogRef.get(), job.disabledTools)
                    : externalCaller != null
                    ? KikoTools.forExternalCaller(memory, config, live, jobCatalogRef.get())
                    : new KikoTools(memory, config, live, true, jobCatalogRef.get())) {
                    if (!inspect && conv.agent() != null) conv.agent().attach(tools, job, owner, callerName);
                    tools.enableChatReading((ignored, args) -> reader.readChat(
                        args.get("player").getAsString(), args.get("chat_id").getAsLong(), args.get("page").getAsInt()));
                    if (config.mcwWiki() && conv.wiki() != null) tools.enableWiki(conv.wiki().withProxy(config.proxy()));
                    if (externalCaller == null || externalCaller.canManageSkills()) {
                        tools.enableSkillCreation((toolName, args) -> server.submit(() ->
                            conv.skillService().runSkillTool(
                                conv.runningJob(owner) == job, owner, callerName, tools, toolName, args, jobCatalogRef)).get());
                    }
                    tools.enableResearch((ignored, args) ->
                        KikoResearch.run(args, job.model, config, live, jobCatalogRef.get(), memory, baseTransport,
                            job.telemetry, job.disabledTools));
                    if (!inspect && config.maxWorkers() > 0) {
                        tools.enableWorkers(config.maxWorkers(), (ignored, args) ->
                            KikoWorkers.run(args, source, job, job.model, config, jobCatalogRef.get(), memory,
                                () -> job.cancelled, baseTransport));
                    }
                    if (inspect) {
                        job.activity = "正在统计上下文";
                        var counts = chat == null ? new KikoHistory.Counts(0, 0) : reader.counts(chat.id(), Long.MAX_VALUE);
                        inspectedCounts = counts;
                        inspectedStamp = chat == null ? KikoHistory.ContextStamp.NEW_CHAT : reader.contextStamp(chat.id());
                        var input = chat == null ? new JsonArray() : reader.preview(chat.id(), config.historyTurns());
                        var body = KikoConversations.baselineRequest(model, config, tools, input, conv.agent() != null);
                        String problem = "";
                        try {
                            config.requireCredentials();
                            job.inputTokens = compression.tokens(body);
                        } catch (IOException unavailable) {
                            problem = "计数服务不可用。" + unavailable.getMessage();
                        }
                        inspectedProblem = problem;
                        result = KikoSidebar.windowDetails(chat == null ? 0L : chat.id(), job.model, config, counts,
                            "当前上下文占用", job.inputTokens) + (problem.isEmpty() ? "" : "\n" + problem);
                    } else {
                        JsonArray context;
                        var contextStep = job.telemetry.beginStep("读取对话上下文", "加载历史问答；必要时请求模型压缩历史");
                        try {
                            context = chat == null ? new JsonArray() : reader.context(chat.id(), Long.MAX_VALUE, config.historyTurns(), compression);
                        } catch (Exception failure) {
                            contextStep.failed(failure);
                            throw failure;
                        } finally {
                            contextStep.close();
                        }
                        OpenAi.Transport transport = req -> OpenAi.send(req, config, searching -> {
                            job.searchActivity(searching);
                            if (searching) server.execute(() -> {
                                if (conv.runningJob(owner) == job && !job.finishingOffline()) {
                                    conv.hud().status(source, job, "正在联网搜索", ChatFormatting.AQUA);
                                }
                            });
                        });
                        result = KikoAgent.run(job.prompt, model, config, tools, transport, context, job, true);
                    }
                }
            } finally {
                conv.entityLease().release(job);
            }
            ok = true;
        } catch (Throwable failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            else LOG.error("麦泽任务失败", failure);
            result = KikoJob.failureReason(failure);
            ok = false;
        }

        String answer = result;
        var finishedNote = note;
        var finishedStamp = inspectedStamp;
        var finishedCounts = inspectedCounts;
        String finishedProblem = inspectedProblem;
        boolean completed = ok;
        boolean saved = true;
        var saveStep = job.telemetry.beginStep("保存任务结果", "等待服务器调度及 SQLite 写入");
        try {
            server.submit(() -> {
                if (conv.runningJob(owner) != job || (completed && job.control != null && job.kind != KikoJob.Kind.WORLD_EVENT)) {
                    return CompletableFuture.<Void>completedFuture(null);
                }
                if (!completed && job.registration == null) conv.recordQuestion(owner, job);
                if (job.registration == null && finishedNote == null) return CompletableFuture.<Void>completedFuture(null);
                long finishedAt = System.currentTimeMillis();
                return conv.writeHistory(historyFile, db -> {
                    if (job.registration != null) {
                        job.registration.join();
                        db.finish(job, completed ? "completed" : "failed", answer, finishedAt);
                    }
                    if (finishedNote != null && chat != null) db.saveNote(chat.id(), finishedNote, finishedAt);
                });
            }).thenCompose(write -> write).get();
        } catch (Exception failure) {
            saveStep.failed(failure);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            else LOG.error("保存麦泽任务结果失败", failure);
            saved = false;
        } finally {
            saveStep.close();
        }

        boolean persisted = saved;
        server.execute(() -> finishJobOnMainThread(conv, owner, source, externalCaller, hasAutoIdleSession,
            compact, inspect, question, chat, config, server, jobCatalogRef, job,
            answer, finishedNote, finishedStamp, finishedCounts, finishedProblem, completed, persisted));
    }

    private static void finishJobOnMainThread(KikoConversations conv, String owner, CommandSourceStack source,
                                              KikoExternalBridge.ExternalCaller externalCaller, boolean hasAutoIdleSession,
                                              boolean compact, boolean inspect, boolean question,
                                              KikoHistory.Chat chat, KikoAiConfig config, MinecraftServer server,
                                              AtomicReference<SkillCatalog> jobCatalogRef, KikoJob<CommandSourceStack> job,
                                              String answer, KikoHistory.Note finishedNote,
                                              KikoHistory.ContextStamp finishedStamp, KikoHistory.Counts finishedCounts,
                                              String finishedProblem, boolean completed, boolean persisted) {
        if (!conv.removeRunningJob(owner, job, completed)) {
            conv.recordStats(owner, KikoConversations.ownerName(source), job, job.telemetry);
            return;
        }
        if(conv.agent()!=null)conv.agent().endChat(job,completed && persisted,answer);
        try {
            conv.invalidateSidebarHistory(owner);
            // 保存已经完成。原玩家离线后不再运行会话管理动作，也不向旧连接投递私信。
            if (job.finishingOffline() && (job.control != null || source.getPlayer() == null
                || server.getPlayerList().getPlayer(source.getPlayer().getUUID()) == null)) {
                if (conv.isServiceEnabled()) conv.continueQueued(owner, job);
                return;
            }
            if (job.kind == KikoJob.Kind.WORLD_EVENT && job.control == null) {
                if (!completed || !persisted) conv.eventFailed(server);
                return;
            }
            if (!persisted) {
                KikoMessages.send(source, KikoMessages.error("对话写入失败，已停止你的队列。"));
                return;
            }
            if (completed && job.control != null) {
                var intent = job.control;
                if (intent.action() == Action.CANCEL) {
                    job.discardPending();
                    conv.clearInbox(owner);
                    KikoMessages.send(source, KikoMessages.info("当前没有其他正在执行的任务，待办已清空。"));
                    conv.refreshOwnerSidebarNow(server, owner);
                    return;
                }
                conv.accept(source, intent.action(), intent.argument(), intent.number(), false);
                if (conv.isServiceEnabled()) conv.continueQueued(owner, job);
                conv.refreshOwnerSidebarNow(server, owner);
                return;
            }
            if (job.turn != 0 && hasAutoIdleSession && job.continuation==null) conv.markPlayerActive(owner);
            if (job.chatId != 0 && !inspect) {
                conv.hud().recordLastTask(owner, job.chatId, job.elapsedSeconds());
            }
            if (inspect && finishedStamp != null && job.inputTokens.value() >= 0) {
                var activeCat = jobCatalogRef.get();
                conv.hud().cacheBaselineCount(finishedStamp, config,
                    activeCat == null ? Map.of() : activeCat.entries, job.inputTokens);
            }
            if (completed) {
                if(job.suspended!=null){
                    AgentInteractions.notify(source,job.suspended);
                    if(source.getPlayer()!=null)conv.hud().status(source,null,
                        switch(AgentTaskState.of(job.suspended)){
                            case WAITING_USER -> "等待你的回答。";
                            case WAITING_CONDITION -> "等待现场条件满足。";
                            default -> "已设置唤醒时间。";
                        },ChatFormatting.AQUA);
                }else if (question && job.publicReply) {
                    conv.sayPublic(server, answer);
                    conv.hud().status(source, null,
                        job.searched ? "联网搜索完成，答复已发到公屏。" : "处理完成，答复已发到公屏。", ChatFormatting.GREEN);
                } else if (question && externalCaller != null) {
                    KikoMessages.send(source, KikoMessages.externalReply(answer));
                } else if (question) {
                    KikoMessages.send(source, KikoMessages.replyPanel(job.chatId, job.model, job.elapsedSeconds(), answer));
                    if (source.getPlayer() != null) {
                        conv.hud().status(source, null, job.searched ? "联网搜索完成。" : "处理完成。", ChatFormatting.GREEN);
                    }
                } else if (compact) {
                    KikoMessages.send(source, finishedNote != null ? KikoMessages.success(answer) : KikoMessages.info(answer));
                    if (source.getPlayer() != null) {
                        conv.hud().status(source, null, "对话压缩处理完成。", ChatFormatting.GREEN);
                    }
                } else {
                    KikoMessages.send(source, KikoMessages.contextPanel(
                        chat == null ? 0L : chat.id(), job.model, config,
                        finishedCounts == null ? new KikoHistory.Counts(0, 0) : finishedCounts,
                        "基础上下文（不含下一条消息与动态召回）", job.inputTokens, finishedProblem));
                }
            } else {
                KikoMessages.send(source, KikoMessages.error(job.formatInterruptedAnswer(answer)));
                if (source.getPlayer() != null) conv.hud().status(source, null, answer, ChatFormatting.RED);
            }
            conv.continueQueued(owner, job);
            conv.refreshOwnerSidebarNow(server, owner);
        } catch (SQLException failure) {
            KikoMessages.send(source, KikoMessages.error("对话写入失败，已停止你的队列。"));
        } finally {
            conv.recordStats(owner, KikoConversations.ownerName(source), job, job.telemetry);
        }
    }
}
