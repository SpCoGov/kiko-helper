package top.spco.kiko.session;

import com.google.gson.JsonObject;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.EventSubscriptions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

/** 只在服务端主线程采样和排队。独立任务处理期间合并后续通知，保留每次变化的明细。 */
final class KikoWorldEvents {
    static final String OWNER = "kiko:events";
    record Batch(String prompt, Set<String> disabledTools) {}
    private static final int MAX_PENDING = 64;
    private final ArrayDeque<JsonObject> pending = new ArrayDeque<>();
    private EventSubscriptions rules = EventSubscriptions.DEFAULT;
    private int lastFood = -1;
    private int dropped;
    private long nextDispatch;

    void configure(EventSubscriptions next) {
        if (next.equals(rules)) return;
        boolean hungerChanged = !rules.hunger().equals(next.hunger()) || rules.threshold() != next.threshold();
        pending.removeIf(event -> event.has("foodLevel") ? hungerChanged : !next.attack());
        if (pending.isEmpty()) dropped = 0;
        rules = next;
    }

    void attacked(KikoPlayer.Attack attack) {
        if (!rules.attack()) return;
        var event = OpenAi.JSON.toJsonTree(attack).getAsJsonObject();
        event.addProperty("event", "attacked");
        enqueue(event);
    }

    void baseline(int current) {
        lastFood = current;
    }

    void foodLevel(int current) {
        if (lastFood >= 0 && rules.notifyHunger(lastFood, current)) {
            var event = new JsonObject();
            event.addProperty("event", "hunger");
            event.addProperty("previousFoodLevel", lastFood);
            event.addProperty("foodLevel", current);
            enqueue(event);
        }
        lastFood = current;
    }

    private void enqueue(JsonObject event) {
        event.addProperty("occurred_at", System.currentTimeMillis());
        if (pending.size() >= MAX_PENDING) {
            // 持续受击时保留只在越过阈值时发生一次的饥饿通知。
            var oldestAttack = pending.stream().filter(e -> !e.has("foodLevel")).findFirst().orElse(null);
            if (oldestAttack != null) pending.removeFirstOccurrence(oldestAttack);
            else pending.removeFirst();
            dropped++;
        }
        pending.addLast(event);
    }

    Batch poll(long tick) {
        if (pending.isEmpty() || tick < nextDispatch) return null;
        // 不同权限的事件分批处理。按最早待处理事件选择本批，另一类留待下次调度。
        boolean hunger = pending.getFirst().has("foodLevel");
        var disabled = hunger ? rules.hungerDisabledTools() : rules.attackDisabledTools();
        boolean sameRules = rules.attackDisabledTools().equals(rules.hungerDisabledTools());
        var selected = new ArrayList<JsonObject>();
        for (var it = pending.iterator(); it.hasNext();) {
            var event = it.next();
            if (sameRules || event.has("foodLevel") == hunger) {
                selected.add(event);
                it.remove();
            }
        }
        String message = OpenAi.JSON.toJson(Map.of("events", selected, "omitted", dropped,
            "public_chat_disabled", disabled.contains("send_public_chat"),
            "subscriptions", Map.of("attack", rules.attack(), "hunger", rules.hunger(), "threshold", rules.threshold())));
        dropped = 0;
        nextDispatch = tick + 40;
        return new Batch(message, Set.copyOf(disabled));
    }

    void backoff(long tick) {
        nextDispatch = tick + 1200;
    }

    void reset() {
        pending.clear();
        lastFood = -1;
        dropped = 0;
        nextDispatch = 0;
    }
}
