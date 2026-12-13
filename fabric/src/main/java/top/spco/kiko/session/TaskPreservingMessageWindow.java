package top.spco.kiko.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 保护活跃任务目标与近期写操作回执的滑动上下文消息窗口。
 *
 * <p>改编自 DevoxxGenie {@code TaskPreservingMessageWindowChatMemory} (MIT)，支持三级渐进式上下文回收：
 * 优先归纳早期只读工具轮次，其次剥离已完成轮次的旧推理块，最后在超长写任务中将较早写批次折叠为交接笔记。
 */
public final class TaskPreservingMessageWindow {
    private record Batch(JsonArray items, boolean evictable, boolean summaryNote, boolean hasToolCalls) {}
    private final List<Batch> messages = new ArrayList<>();
    private int latestToolExchange = -1;

    public TaskPreservingMessageWindow(JsonArray history) {
        // SQLite 按时间正序返回成对的 user/assistant 完整历史轮次。
        JsonArray turn = null;
        for (JsonElement item : history) {
            if (turn == null || "user".equals(item.getAsJsonObject().get("role").getAsString())) {
                turn = new JsonArray();
                messages.add(new Batch(turn, true, false, false));
            }
            turn.add(item);
        }
    }

    public void addUserMessage(String text) {
        var message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", text);
        var items = new JsonArray();
        items.add(message);
        messages.add(new Batch(items, false, false, false));
    }

    public void addExchange(JsonArray items, boolean hasToolCalls, boolean evictable) {
        if (hasToolCalls) latestToolExchange = messages.size();
        messages.add(new Batch(items, evictable, false, hasToolCalls));
    }

    public JsonArray messages() {
        var result = new JsonArray();
        for (Batch batch : messages) result.addAll(batch.items());
        return result;
    }

    /**
     * 在中途将任务交接给其他模型前，剥离绑定在原模型上的加密或签名推理块（OpenAI reasoning、Anthropic thinking、Gemini thought）。
     */
    public void stripModelSpecificReasoning() {
        stripReasoningBefore(messages.size(), true);
    }

    /**
     * 剥离 {@code latestToolExchange} 之前所有已完成批次中的推理块，在保留全部写操作调用与回执原文的前提下释放上下文空间。
     */
    public boolean stripOlderReasoning() {
        int limit = latestToolExchange >= 0 ? latestToolExchange : messages.size();
        return stripReasoningBefore(limit, false);
    }

    private boolean stripReasoningBefore(int limit, boolean crossModelHandoff) {
        boolean changed = false;
        for (int i = Math.min(limit, messages.size()) - 1; i >= 0; i--) {
            Batch batch = messages.get(i);
            var cleaned = new JsonArray();
            boolean batchChanged = false;
            boolean strippedOpenAiReasoning = false;
            for (JsonElement elem : batch.items()) {
                if (!elem.isJsonObject()) {
                    cleaned.add(elem);
                    continue;
                }
                JsonObject obj = elem.getAsJsonObject();
                String type = obj.has("type") && obj.get("type").isJsonPrimitive() ? obj.get("type").getAsString() : "";
                if (!"reasoning".equals(type)) {
                    cleaned.add(obj);
                    continue;
                }
                if (obj.has("anthropic_content") && obj.get("anthropic_content").isJsonArray()) {
                    var filtered = new JsonArray();
                    for (JsonElement blockElem : obj.getAsJsonArray("anthropic_content")) {
                        if (blockElem.isJsonObject()) {
                            var block = blockElem.getAsJsonObject();
                            String bType = block.has("type") && block.get("type").isJsonPrimitive()
                                ? block.get("type").getAsString() : "";
                            if ("thinking".equals(bType) || "redacted_thinking".equals(bType)) {
                                batchChanged = true;
                                continue;
                            }
                        }
                        filtered.add(blockElem);
                    }
                    if (!filtered.isEmpty()) {
                        if (batchChanged) {
                            JsonObject copy = obj.deepCopy();
                            copy.add("anthropic_content", filtered);
                            cleaned.add(copy);
                        } else {
                            cleaned.add(obj);
                        }
                    } else {
                        batchChanged = true;
                    }
                } else if (obj.has("gemini_content") && obj.get("gemini_content").isJsonArray()) {
                    var filtered = new JsonArray();
                    for (JsonElement partElem : obj.getAsJsonArray("gemini_content")) {
                        if (partElem.isJsonObject()) {
                            var part = partElem.getAsJsonObject();
                            boolean isThought = part.has("thought") && part.get("thought").isJsonPrimitive()
                                && part.get("thought").getAsJsonPrimitive().isBoolean()
                                && part.get("thought").getAsBoolean();
                            if (isThought && !part.has("functionCall")) {
                                batchChanged = true;
                                continue;
                            }
                        }
                        filtered.add(partElem);
                    }
                    boolean needsSigFlag = crossModelHandoff
                        && !(obj.has("signature_stripped") && obj.get("signature_stripped").isJsonPrimitive()
                            && obj.get("signature_stripped").getAsBoolean());
                    if (!filtered.isEmpty()) {
                        if (batchChanged || needsSigFlag) {
                            JsonObject copy = obj.deepCopy();
                            copy.add("gemini_content", filtered);
                            if (crossModelHandoff) copy.addProperty("signature_stripped", true);
                            cleaned.add(copy);
                            batchChanged = true;
                        } else {
                            cleaned.add(obj);
                        }
                    } else {
                        batchChanged = true;
                    }
                } else {
                    // 非 Anthropic/Gemini 的推理条目（如 OpenAI encrypted_content）整体移除，并清理同轮关联条目的 id。
                    batchChanged = true;
                    strippedOpenAiReasoning = true;
                }
            }
            if (!batchChanged) continue;
            if (strippedOpenAiReasoning) {
                var sanitized = new JsonArray();
                for (JsonElement elem : cleaned) {
                    if (elem.isJsonObject()) {
                        JsonObject itemObj = elem.getAsJsonObject();
                        String itemType = itemObj.has("type") && itemObj.get("type").isJsonPrimitive()
                            ? itemObj.get("type").getAsString() : "";
                        if (itemObj.has("id") && ("function_call".equals(itemType)
                            || "message".equals(itemType) || "web_search_call".equals(itemType))) {
                            JsonObject copy = itemObj.deepCopy();
                            copy.remove("id");
                            sanitized.add(copy);
                            continue;
                        }
                    }
                    sanitized.add(elem);
                }
                cleaned = sanitized;
            }
            changed = true;
            if (cleaned.isEmpty()) {
                messages.remove(i);
                if (i == latestToolExchange) latestToolExchange = -1;
                else if (i < latestToolExchange) latestToolExchange--;
            } else {
                messages.set(i, new Batch(cleaned, batch.evictable(), batch.summaryNote(), batch.hasToolCalls()));
            }
        }
        return changed;
    }

    @FunctionalInterface
    public interface Summarizer {
        JsonObject summarize(JsonArray items) throws IOException, InterruptedException;
    }

    public boolean summarizeOldestFinished(Summarizer summarizer) throws IOException, InterruptedException {
        for (int i = 0; i < messages.size(); i++) {
            if (i == latestToolExchange || !messages.get(i).evictable()) continue;
            int start = i > 0 && messages.get(i - 1).summaryNote() ? i - 1 : i;
            int end = i;
            while (end < messages.size() && end != latestToolExchange
                && (messages.get(end).evictable() || messages.get(end).summaryNote())) {
                end++;
            }
            var records = new JsonArray();
            for (int k = start; k < end; k++) {
                records.addAll(messages.get(k).items());
            }
            var summary = new JsonArray();
            summary.add(summarizer.summarize(records));
            messages.subList(start, end).clear();
            messages.add(start, new Batch(summary, false, true, false));
            if (end <= latestToolExchange) latestToolExchange -= end - start - 1;
            return true;
        }
        return false;
    }

    /**
     * 当所有只读批次与旧推理块均已回收但仍超限时，作为兜底手段将较早完成的写操作批次折叠为交接笔记，
     * 同时始终保留初始用户指令与最新一轮工具交互（{@code latestToolExchange}）。
     */
    public boolean summarizeOldestWriteBatch(Summarizer summarizer) throws IOException, InterruptedException {
        if (latestToolExchange <= 0) return false;
        int firstToolIdx = -1;
        int completedToolBatches = 0;
        for (int i = 0; i < latestToolExchange; i++) {
            if (messages.get(i).hasToolCalls()) {
                if (firstToolIdx < 0) firstToolIdx = i;
                completedToolBatches++;
            }
        }
        if (firstToolIdx < 0) return false;
        int takeTools = Math.max(1, (completedToolBatches + 1) / 2);
        int start = firstToolIdx > 0 && messages.get(firstToolIdx - 1).summaryNote() ? firstToolIdx - 1 : firstToolIdx;
        int end = firstToolIdx;
        int seenTools = 0;
        while (end < latestToolExchange) {
            Batch b = messages.get(end);
            if (!b.hasToolCalls() && !b.summaryNote() && !b.evictable()) break;
            if (b.hasToolCalls() && ++seenTools > takeTools) break;
            end++;
        }
        if (end <= firstToolIdx) return false;
        var records = new JsonArray();
        for (int k = start; k < end; k++) {
            records.addAll(messages.get(k).items());
        }
        var summary = new JsonArray();
        summary.add(summarizer.summarize(records));
        messages.subList(start, end).clear();
        messages.add(start, new Batch(summary, false, true, false));
        latestToolExchange -= end - start - 1;
        return true;
    }
}
