package top.spco.kiko.session;

import top.spco.kiko.KikoSidebar;
import top.spco.kiko.ai.ContextCompression;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.apache.commons.lang3.exception.ExceptionUtils;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 单个玩家或工作分身的运行中任务上下文与队列状态机。
 *
 * <p>承载任务提示词、实时状态文案、待办队列（{@link PendingPromptQueue}）、中途补充引导（{@link SteeringMessageQueue}）、
 * 世界工具异步等待以及任务异常中断时的已执行写操作回执汇总。
 */
public final class KikoJob<C> {
    public enum Kind { QUESTION, COMPACT, CONTEXT, WORLD_EVENT }

    @FunctionalInterface
    public interface StartWork {
        void run() throws IOException, InterruptedException;
    }

    private record Request<C>(String text, C source, Kind kind, boolean publicReply, long receivedAt) {}

    public final C source;
    public final String prompt;
    public final Kind kind;
    public final boolean publicReply;
    public final Set<String> disabledTools;
    public final long receivedAt;
    public final List<String> consumed = new ArrayList<>();
    public final KikoTelemetry telemetry = new KikoTelemetry("main");

    private final String owner;
    private final long startedAt = System.nanoTime();
    private final Set<String> dispatchedCommands = new HashSet<>();
    private final PendingPromptQueue<Request<C>> pending;
    private final SteeringMessageQueue steering = new SteeringMessageQueue();
    private final List<String> progressNotes = new ArrayList<>();

    private volatile CompletableFuture<?> walking;
    private volatile String lastTool;
    private String lastProgressNotice;

    public volatile Thread worker;
    public volatile boolean cancelled;
    private volatile boolean finishingOffline;
    public volatile StartWork startWork;
    public volatile Consumer<String> progressSink;
    public volatile KikoIntent control;
    CompletableFuture<Void> registration;
    long auraRevision = -1; // 只由主线程更新，本任务最近一次可写的光环快照。
    public volatile long chatId;
    public String agentContext = "";
    public volatile boolean checkpointed;
    public volatile AgentStore.Run continuation;
    public volatile com.google.gson.JsonObject suspended;
    public volatile String suspensionMessage="";
    public volatile long turn;
    public volatile KikoAiConfig config;
    public volatile String model;
    public volatile String externalPlatform;
    public volatile String externalUserName;
    public volatile ContextCompression.TokenCount inputTokens = ContextCompression.TokenCount.UNKNOWN;
    public volatile int modelRound;
    public volatile String activity = "正在读取对话";
    public volatile boolean searched;

    /** 空服停机收尾时清空尚未开始的个人待办，保留正在执行的一轮。 */
    void finishOffline() {
        finishingOffline = true;
        discardPending();
    }

    /** 离线收尾不再继承委托人原来的命令权限。 */
    public boolean finishingOffline() {
        return finishingOffline;
    }

    public KikoJob(String owner, String prompt, C source) {
        this(owner, prompt, source, Kind.QUESTION, false);
    }

    public KikoJob(String owner, String prompt, C source, Kind kind) {
        this(owner, prompt, source, kind, false);
    }

    public KikoJob(String owner, String prompt, C source, Kind kind, boolean publicReply) {
        this(owner, prompt, source, kind, publicReply, Set.of());
    }

    public KikoJob(String owner, String prompt, C source, Kind kind, boolean publicReply, Set<String> disabledTools) {
        this(owner, prompt, source, kind, publicReply, new PendingPromptQueue<>(), System.nanoTime(), disabledTools);
    }

    private KikoJob(String owner, String prompt, C source, Kind kind, boolean publicReply,
                    PendingPromptQueue<Request<C>> pending, long receivedAt, Set<String> disabledTools) {
        this.disabledTools = Set.copyOf(disabledTools);
        this.source = source;
        this.owner = owner;
        this.prompt = prompt;
        this.kind = kind;
        this.publicReply = publicReply;
        this.receivedAt = receivedAt;
        this.pending = pending;
        this.steering.activate(owner);
    }

    public Object awaitWorldTool(String name, CompletableFuture<?> scheduled) throws Exception {
        return awaitWorldTool(name, scheduled, telemetry);
    }

    /**
     * 等待提交至服务端主线程的世界工具完成；若工具返回跨游戏刻执行的二级 {@link CompletableFuture}（如寻路、交互），
     * 则继续跟踪等待并在玩家中途发来引导或取消时及时中断动作。
     */
    public Object awaitWorldTool(String name, CompletableFuture<?> scheduled, KikoTelemetry timings) throws Exception {
        Object result;
        try {
            // 仅纯只读查询允许在等待主线程调度时设置 5 秒超时，避免有副作用的写操作在超时后仍在主线程静默执行。
            result = switch (name) {
                case "get_kiko_inventory", "get_player_inventory", "get_player_info", "get_world_info",
                     "read_blocks", "read_chest", "read_container", "read_containers", "read_warehouse",
                     "read_shulker_boxes", "list_fake_players", "list_nearby_entities", "get_entities_info",
                     "syncmatica_placements" -> scheduled.get(5, TimeUnit.SECONDS);
                default -> scheduled.get();
            };
        } catch (InterruptedException stopped) {
            scheduled.whenComplete((late, error) -> {
                if (late instanceof CompletableFuture<?> action) action.cancel(false);
            });
            throw stopped;
        }
        if (!(result instanceof CompletableFuture<?> action)) return result;
        boolean watchable = switch (name) {
            case "fake_player_walk_to", "kiko_walk_to", "kiko_fly_to", "interact_blocks", "consume_item", "trade_with_villager", "cycle_villager_trades" -> true;
            default -> false;
        };
        if (watchable) watchWalk(action);
        var step = timings.beginStep("等待世界动作完成", name + " · " + switch (name) {
            case "kiko_walk_to", "fake_player_walk_to" -> "寻路计算、分段行走与到达判定";
            case "kiko_fly_to" -> "等待鞘翅起飞、自动导航和着陆";
            case "interact_blocks" -> "接近目标、逐方块交互及等待状态变化";
            case "consume_item" -> "等待原版进食或饮用完成";
            default -> "等待游戏刻推进的异步操作";
        });
        try {
            Object completed = action.get();
            step.finish(KikoTelemetry.classifyToolResult(completed));
            return completed;
        } catch (CancellationException stopped) {
            step.finish("cancelled");
            return Map.of("status", "interrupted");
        } catch (InterruptedException stopped) {
            step.failed(stopped);
            action.cancel(false);
            throw stopped;
        } catch (Exception failure) {
            step.failed(failure);
            throw failure;
        } finally {
            step.close();
            if (watchable) watchWalk(null);
        }
    }

    public synchronized void emitProgress(String text) {
        if (text == null) return;
        String clean = text.replaceAll("\\s+", " ").strip();
        if (clean.isEmpty()) return;
        String clipped = KikoSidebar.clip(clean, 180);
        if (clipped.equals(lastProgressNotice)) return;
        lastProgressNotice = clipped;
        if (progressNotes.size() >= 20) progressNotes.removeFirst();
        progressNotes.add(clipped);
        Consumer<String> sink = progressSink;
        if (sink != null) sink.accept(clipped);
    }

    public static String failureReason(Throwable failure) {
        if (failure instanceof IOException && failure.getCause() == null && failure.getMessage() != null) {
            return OpenAi.sanitizeDiagnostic(failure.getMessage());
        }
        String reason = OpenAi.sanitizeDiagnostic(failure.toString());
        Throwable root = ExceptionUtils.getRootCause(failure);
        return root == null || root == failure ? reason
            : reason + "（根因：" + OpenAi.sanitizeDiagnostic(root.toString()) + "）";
    }

    /**
     * 当任务因报错或取消而中断时，附加已发送的中途进展与已成功执行的写操作回执摘要，方便下一轮断点续做。
     */
    public synchronized String formatInterruptedAnswer(String headline) {
        List<String> writeOps = summarizeExecutedWrites();
        if (progressNotes.isEmpty() && writeOps.isEmpty()) return headline;
        var sb = new StringBuilder(headline);
        if (!progressNotes.isEmpty()) {
            sb.append("\n中断前已汇报的进展：");
            for (String note : progressNotes) {
                sb.append("\n- ").append(note);
            }
        }
        if (!writeOps.isEmpty()) {
            sb.append("\n中断前的操作回执：");
            for (String op : writeOps) {
                sb.append("\n- ").append(op);
            }
        }
        sb.append("\n（继续操作前请先核实现场状态。）");
        return sb.toString();
    }

    private List<String> summarizeExecutedWrites() {
        var calls = telemetry.toolCallsSnapshot();
        if (calls.isEmpty()) return List.of();
        final class CraftTotals {
            long produced;
            final Map<String, Long> consumed = new TreeMap<>();
        }
        // 按不同动作首次出现的顺序保留条目，并将重复的数量型存取、合成操作合并累计。
        var orderedKeys = new ArrayList<String>();
        var quantities = new LinkedHashMap<String, Long>();
        var crafts = new LinkedHashMap<String, CraftTotals>();
        // 单例状态型动作（如最近一次步行终点）按角色键覆盖保留最新值。
        var singletons = new LinkedHashMap<String, String>();
        // 非数量型离散动作按文本统计执行次数。
        var rawEvents = new LinkedHashMap<String, Integer>();
        boolean hasWorkerSubWrites = false;

        for (var call : calls) {
            if (!"ok".equals(call.status())) continue;
            String tool = call.tool();
            if (tool == null || tool.isEmpty() || KikoAgent.isReadOnlyTool(tool)) continue;
            if (tool.equals("web_search") || tool.equals("escalate_task")
                || tool.equals(KikoIntent.TOOL) || tool.equals("parallel_research")) continue;
            if (call.source() != null && call.source().startsWith("worker:")) hasWorkerSubWrites = true;
        }

        for (var call : calls) {
            if (!"ok".equals(call.status())) continue;
            String tool = call.tool();
            if (tool == null || tool.isEmpty() || KikoAgent.isReadOnlyTool(tool)) continue;
            if (tool.equals("web_search") || tool.equals("escalate_task")
                || tool.equals(KikoIntent.TOOL) || tool.equals("parallel_research")) continue;
            if (tool.equals("dispatch_workers") && hasWorkerSubWrites) continue;

            String actorPrefix = "";
            if (call.source() != null && call.source().startsWith("worker:")) {
                actorPrefix = "[分身 " + call.source().substring("worker:".length()) + "] ";
            }
            JsonObject out = parseJsonObject(call.output());
            JsonObject arg = parseJsonObject(call.arguments());

            switch (tool) {
                case "cycle_villager_trades" -> {
                    if (out == null || !(out.get("matched") instanceof JsonPrimitive matched) || !matched.isBoolean()
                        || !(out.get("attempts") instanceof JsonPrimitive attempts) || !attempts.isNumber()) continue;
                    String id = stringField(out, "villager_uuid");
                    if (id.isEmpty()) id = stringField(arg, "uuid");
                    String key = "cycle|" + actorPrefix + "村民 " + id;
                    if (!quantities.containsKey(key)) orderedKeys.add(key);
                    long total = quantities.merge(key, longField(out, "attempts"), Long::sum);
                    boolean manual = arg != null && arg.get("expressions") instanceof JsonArray expressions && expressions.isEmpty();
                    String outcome = manual ? "最后一次为手动刷新" : (matched.getAsBoolean() ? "最后一次已命中" : "最后一次未命中") + "指定的交易条件";
                    singletons.put(key, key.substring(6) + " 累计刷新 " + total + " 次，" + outcome + "。");
                }
                case "take_from_container" -> {
                    long moved = out != null ? longField(out, "moved") : 0L;
                    if (moved <= 0L) continue;
                    String pos = formatPos(out, "position");
                    String item = stringField(out, "item");
                    if (item.isEmpty()) item = "指定槽位物品";
                    addQuantity(orderedKeys, quantities, actorPrefix + "从容器 " + pos + " 取出 " + item, moved);
                }
                case "batch_take_from_container", "put_into_container" -> {
                    if (out == null || longField(out, "total_moved") <= 0L) continue;
                    String pos = formatPos(out, "position");
                    String verb = tool.equals("put_into_container") ? "向容器 " + pos + " 存入 " : "从容器 " + pos + " 取出 ";
                    if (out.get("results") instanceof JsonArray arr) {
                        for (JsonElement elem : arr) {
                            if (!(elem instanceof JsonObject itemObj)) continue;
                            long moved = longField(itemObj, "moved");
                            if (moved <= 0L) continue;
                            String item = stringField(itemObj, "item");
                            if (item.isEmpty()) item = "指定槽位物品";
                            addQuantity(orderedKeys, quantities, actorPrefix + verb + item, moved);
                        }
                    }
                }
                case "craft_items" -> {
                    long produced = out != null ? longField(out, "total_produced") : 0L;
                    if (produced <= 0L) continue;
                    String resultItem = stringField(out, "result_item");
                    if (resultItem.isEmpty()) resultItem = arg != null ? stringField(arg, "item") : "物品";
                    String key = "craft|" + actorPrefix + "合成 " + resultItem;
                    CraftTotals totals = crafts.get(key);
                    if (totals == null) {
                        totals = new CraftTotals();
                        crafts.put(key, totals);
                        orderedKeys.add(key);
                    }
                    totals.produced += produced;
                    if (out.get("consumed") instanceof JsonObject consumedObj) {
                        for (var entry : consumedObj.entrySet()) {
                            long n = entry.getValue() instanceof JsonPrimitive p && p.isNumber() ? p.getAsLong() : 0L;
                            if (n > 0L) totals.consumed.merge(entry.getKey(), n, Long::sum);
                        }
                    }
                }
                case "shulker_box_transfer" -> {
                    long moved = out != null ? longField(out, "moved") : 0L;
                    if (moved <= 0L) continue;
                    String action = stringField(out, "action");
                    String location = stringField(out, "location");
                    long slot = longField(out, "slot");
                    String item = stringField(out, "item");
                    if (item.isEmpty()) item = "指定槽位物品";
                    String target = "container".equals(location)
                        ? "容器 " + formatPos(out, "position") + " 槽 " + slot + " 潜影盒"
                        : "背包槽 " + slot + " 潜影盒";
                    String verb = "take".equals(action) ? "从" + target + "取出 " : "向" + target + "装入 ";
                    addQuantity(orderedKeys, quantities, actorPrefix + verb + item, moved);
                }
                case "container_shulker_transfer" -> {
                    if (out == null || longField(out, "total_moved") <= 0L) continue;
                    String action = stringField(out, "action");
                    String cPos = formatPos(out, "container_position");
                    String sLoc = stringField(out, "shulker_location");
                    long sSlot = longField(out, "shulker_slot");
                    String shulker = "container".equals(sLoc)
                        ? "容器 " + formatPos(out, "shulker_position") + " 槽 " + sSlot + " 潜影盒"
                        : "背包槽 " + sSlot + " 潜影盒";
                    String verb = "unpack".equals(action)
                        ? "从" + shulker + "卸货到容器 " + cPos + " "
                        : "从容器 " + cPos + " 装入" + shulker + " ";
                    if (out.get("results") instanceof JsonArray arr) {
                        for (JsonElement elem : arr) {
                            if (!(elem instanceof JsonObject itemObj)) continue;
                            long moved = longField(itemObj, "moved");
                            if (moved <= 0L) continue;
                            String item = stringField(itemObj, "item");
                            if (item.isEmpty()) item = "指定槽位物品";
                            addQuantity(orderedKeys, quantities, actorPrefix + verb + item, moved);
                        }
                    }
                }
                case "drop_items" -> {
                    if (out == null) continue;
                    long total = Math.max(longField(out, "total_dropped"), longField(out, "total_moved"));
                    if (total <= 0L) continue;
                    if (out.get("results") instanceof JsonArray arr) {
                        for (JsonElement elem : arr) {
                            if (!(elem instanceof JsonObject itemObj)) continue;
                            long n = Math.max(longField(itemObj, "dropped"), longField(itemObj, "moved"));
                            if (n <= 0L) continue;
                            String item = stringField(itemObj, "item");
                            if (item.isEmpty()) item = "指定槽位物品";
                            addQuantity(orderedKeys, quantities, actorPrefix + "向地面丢出 " + item, n);
                        }
                    } else {
                        addQuantity(orderedKeys, quantities, actorPrefix + "向地面丢出物品", total);
                    }
                }
                case "fake_player_transfer", "handover_to_kiko" -> {
                    if (out == null || longField(out, "total_moved") <= 0L) continue;
                    String from = stringField(out, "from");
                    String to = stringField(out, "to");
                    String label = (!from.isEmpty() && !to.isEmpty())
                        ? actorPrefix + from + " → " + to + " 移交 "
                        : actorPrefix + "移交 ";
                    if (out.get("results") instanceof JsonArray arr) {
                        for (JsonElement elem : arr) {
                            if (!(elem instanceof JsonObject itemObj)) continue;
                            long moved = longField(itemObj, "moved");
                            if (moved <= 0L) continue;
                            String item = stringField(itemObj, "item");
                            if (item.isEmpty()) item = "指定槽位物品";
                            addQuantity(orderedKeys, quantities, label + item, moved);
                        }
                    }
                }
                case "kiko_fly_to" -> {
                    if (out == null || !(out.get("player") instanceof JsonObject p)) continue;
                    String action = switch (stringField(out, "status")) {
                        case "arrived" -> "鞘翅飞行到达 ";
                        case "landed" -> "鞘翅提前降落于 ";
                        default -> "鞘翅飞行中断于 ";
                    };
                    addEvent(orderedKeys, rawEvents, actorPrefix + action + formatPos(p, "position")
                        + "，助推 " + longField(out, "boosts") + " 次"
                        + (longField(out, "detours") > 0 ? "，避障 " + longField(out, "detours") + " 次" : "")
                        + (longField(out, "relaunches") > 0 ? "，重新起飞 " + longField(out, "relaunches") + " 次" : ""));
                }
                case "kiko_walk_to" -> {
                    if (out == null || (!"arrived".equals(stringField(out, "status")) && longField(out, "waypoints_completed") <= 0L)) continue;
                    String pos = out.get("player") instanceof JsonObject p ? formatPos(p, "position") : formatPos(out, "goal");
                    String key = "walk|" + actorPrefix;
                    if (!singletons.containsKey(key)) orderedKeys.add(key);
                    singletons.put(key, (actorPrefix.isEmpty() ? "麦泽" : actorPrefix) + "步行至 " + pos);
                }
                case "set_aura", "set_aura_preset", "stop_aura", "manage_event_subscriptions" -> {
                    if (out == null || arg == null || "status".equals(stringField(arg, "action"))) continue;
                    String summary = stringField(out, "summary");
                    if (!summary.isEmpty()) addEvent(orderedKeys, rawEvents, summary);
                }
                case "consume_item" -> {
                    if (!"consumed".equals(stringField(out, "status")) || !(out.get("before") instanceof JsonObject before)) continue;
                    String verb = "drink".equals(stringField(out, "action")) ? "喝下 " : "吃下 ";
                    String item = stringField(before, "item");
                    String potion = stringField(before, "potion");
                    addEvent(orderedKeys, rawEvents, actorPrefix + verb + item + (potion.isEmpty() ? "" : "（" + potion + "）"));
                }
                case "manage_special_slot" -> {
                    if (out == null || !(out.get("before") instanceof JsonObject before)
                        || !(out.get("after") instanceof JsonObject after)) continue;
                    String slot = switch (stringField(out, "slot")) {
                        case "head" -> "头部";
                        case "chest" -> "胸部";
                        case "legs" -> "腿部";
                        case "feet" -> "脚部";
                        default -> "副手";
                    };
                    String summary = switch (stringField(out, "action")) {
                        case "put" -> "将 " + stringField(after, "item") + " ×" + longField(after, "count") + " 放入" + slot + "栏";
                        case "take" -> "从" + slot + "栏取回 " + stringField(before, "item") + " ×" + longField(before, "count");
                        case "swap_hands" -> "交换主副手，副手现为" + (longField(after, "count") == 0 ? "空" : stringField(after, "item"));
                        default -> "";
                    };
                    if (!summary.isEmpty()) addEvent(orderedKeys, rawEvents, actorPrefix + summary);
                }
                case "interact_blocks" -> {
                    if (out == null) continue;
                    long processed = longField(out, "processed");
                    if (processed <= 0L) continue;
                    long totalTargets = longField(out, "targets_total");
                    long changed = longField(out, "states_changed");
                    String btn = "left".equals(stringField(out, "button")) ? "左键" : "右键";
                    String pm = "hold".equals(stringField(out, "press_mode")) ? "长按" : "点按";
                    String summary = actorPrefix + btn + pm + "交互方块 " + processed + "/" + Math.max(processed, totalTargets)
                        + " 格" + (changed > 0 ? "（状态变化 " + changed + " 格）" : "");
                    addEvent(orderedKeys, rawEvents, summary);
                }
                case "fake_player_spawn" -> {
                    String botName = out != null && out.get("player") instanceof JsonObject p
                        ? stringField(p, "name") : (arg != null ? stringField(arg, "name") : "");
                    String pos = out != null && out.get("player") instanceof JsonObject p ? " " + formatPos(p, "position") : "";
                    addEvent(orderedKeys, rawEvents, actorPrefix + "召唤假人 " + botName + pos);
                }
                case "fake_player_despawn" -> {
                    String botName = out != null ? stringField(out, "name") : (arg != null ? stringField(arg, "name") : "");
                    addEvent(orderedKeys, rawEvents, actorPrefix + "让假人 " + botName + " 下线");
                }
                case "fake_player_walk_to" -> {
                    if (out == null || (!"arrived".equals(stringField(out, "status")) && longField(out, "waypoints_completed") <= 0L)) continue;
                    String botName = arg != null ? stringField(arg, "name") : "";
                    String pos = out.get("player") instanceof JsonObject p ? formatPos(p, "position") : formatPos(out, "goal");
                    String key = "botwalk|" + actorPrefix + botName;
                    if (!singletons.containsKey(key)) orderedKeys.add(key);
                    singletons.put(key, actorPrefix + "假人 " + botName + " 步行至 " + pos);
                }
                case "execute_command" -> {
                    String cmd = arg != null ? KikoSidebar.clip(stringField(arg, "command"), 80) : "";
                    addEvent(orderedKeys, rawEvents, actorPrefix + "执行指令 " + cmd);
                }
                default -> {
                    String targetName = arg != null ? stringField(arg, "name") : "";
                    String desc = targetName.isEmpty() ? tool : tool + "（" + KikoSidebar.clip(targetName, 32) + "）";
                    addEvent(orderedKeys, rawEvents, actorPrefix + "执行 " + desc);
                }
            }
        }

        var lines = new ArrayList<String>();
        for (String key : orderedKeys) {
            if (key.startsWith("qty|")) {
                long n = quantities.get(key);
                lines.add(key.substring(4) + " ×" + n);
            } else if (key.startsWith("craft|")) {
                CraftTotals totals = crafts.get(key);
                var sb = new StringBuilder(key.substring(6)).append(" ×").append(totals.produced);
                if (!totals.consumed.isEmpty()) {
                    sb.append("（消耗 ");
                    boolean first = true;
                    for (var e : totals.consumed.entrySet()) {
                        if (!first) sb.append("、");
                        sb.append(e.getKey()).append(" ×").append(e.getValue());
                        first = false;
                    }
                    sb.append("）");
                }
                lines.add(sb.toString());
            } else if (singletons.containsKey(key)) {
                lines.add(singletons.get(key));
            } else if (key.startsWith("evt|")) {
                int count = rawEvents.get(key);
                String text = key.substring(4);
                lines.add(count > 1 ? text + "（×" + count + "）" : text);
            }
        }
        int maxLines = 20;
        if (lines.size() > maxLines) {
            int omitted = lines.size() - maxLines;
            var clipped = new ArrayList<>(lines.subList(0, maxLines));
            clipped.add("…其余 " + omitted + " 项写操作已省略");
            return clipped;
        }
        return lines;
    }

    private static void addQuantity(List<String> orderedKeys, Map<String, Long> quantities, String label, long amount) {
        String key = "qty|" + label;
        if (!quantities.containsKey(key)) orderedKeys.add(key);
        quantities.merge(key, amount, Long::sum);
    }

    private static void addEvent(List<String> orderedKeys, Map<String, Integer> events, String label) {
        String key = "evt|" + label;
        if (!events.containsKey(key)) orderedKeys.add(key);
        events.merge(key, 1, Integer::sum);
    }

    private static JsonObject parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            var parsed = JsonParser.parseString(raw);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String stringField(JsonObject obj, String field) {
        if (obj == null) return "";
        return obj.get(field) instanceof JsonPrimitive p && p.isString() ? p.getAsString().strip() : "";
    }

    private static long longField(JsonObject obj, String field) {
        if (obj == null) return 0L;
        if (obj.get(field) instanceof JsonPrimitive p && p.isNumber()) {
            try { return p.getAsLong(); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    private static String formatPos(JsonObject obj, String field) {
        if (obj == null || !(obj.get(field) instanceof JsonArray arr) || arr.size() < 3) return "(未知坐标)";
        try {
            int x = (int) Math.floor(arr.get(0).getAsDouble());
            int y = (int) Math.floor(arr.get(1).getAsDouble());
            int z = (int) Math.floor(arr.get(2).getAsDouble());
            return "(" + x + ", " + y + ", " + z + ")";
        } catch (RuntimeException ignored) {
            return "(未知坐标)";
        }
    }

    public void searchActivity(boolean searching) {
        searched = true;
        activity = searching ? "正在联网搜索" : "已完成联网搜索，正在整理答复";
    }

    public void usingTool(String label) {
        lastTool = label;
        activity = "正在" + label;
    }

    public void waitingForModel() {
        String prev = lastTool;
        activity = prev == null ? "正在等模型回复" : "正在等模型回复 · 上一步：" + prev;
    }

    public String progress() {
        int pendingCount = queued().size();
        return activity + (pendingCount == 0 ? "" : " · 待办 " + pendingCount + " 项");
    }

    public long elapsedSeconds() {
        return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt);
    }

    public synchronized List<String> queued() {
        return pending.snapshot(owner).stream().map(Request::text).toList();
    }

    public synchronized int enqueue(String text, C source, Kind kind) {
        return enqueue(text, source, kind, false);
    }

    public synchronized int enqueue(String text, C source, Kind kind, boolean publicReply) {
        int position = queued().size() + 1;
        if (position > 16) return 0;
        pending.offer(owner, new Request<>(text, source, kind, publicReply, System.nanoTime()));
        return position;
    }

    public synchronized List<String> consumedSnapshot() {
        return List.copyOf(consumed);
    }

    // 串行化投递与排空，防止上游在拉取前将按键队列移除时发生竞态丢失。
    public synchronized boolean steer(String text) {
        if (!steering.isActive(owner) || steering.pendingCount(owner) >= 16) return false;
        dispatchedCommands.clear();
        steering.offer(owner, text);
        if (walking != null) walking.cancel(false);
        return true;
    }

    public synchronized void watchWalk(CompletableFuture<?> walk) {
        walking = walk;
        if (walk != null && steering.pendingCount(owner) > 0) walk.cancel(false);
    }

    public synchronized boolean beginCommand(String command) {
        if (steering.pendingCount(owner) > 0) return false;
        String text = command.strip();
        return dispatchedCommands.add(text.startsWith("/") ? text.substring(1) : text);
    }

    public synchronized List<String> drain() {
        var batch = steering.drain(owner);
        consumed.addAll(batch);
        return batch;
    }

    public synchronized KikoJob<C> next() {
        // 任务刚结束瞬间抵达的晚到引导优先立项跟进，再执行后续独立待办。
        var late = steering.drainAndDeactivate(owner);
        if (!late.isEmpty()) {
            return new KikoJob<>(owner, String.join("\n", late), source, Kind.QUESTION, publicReply, pending, System.nanoTime(), disabledTools);
        }
        var next = pending.pollNext(owner);
        return next == null ? null : new KikoJob<>(owner, next.text(), next.source(), next.kind(), next.publicReply(),
            pending, next.receivedAt(), disabledTools);
    }

    public synchronized void discardPending() {
        steering.drainAndDeactivate(owner);
        pending.drain(owner);
    }
}
