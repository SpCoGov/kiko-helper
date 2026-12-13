package top.spco.kiko.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 玩家个人独立待办任务的先进先出（FIFO）队列（改编自 DevoxxGenie {@code PendingPromptQueue}，MIT）。
 *
 * <p>与 {@link SteeringMessageQueue} 不同，本队列中的任务不会注入正在执行的 Agent 循环，
 * 而是在当前任务结束后按序逐条独立执行。
 */
public class PendingPromptQueue<T> {
    private final Map<String, Queue<T>> pendingByKey = new ConcurrentHashMap<>();

    public synchronized void offer(String memoryKey, T text) {
        if (memoryKey == null) {
            return;
        }
        pendingByKey.computeIfAbsent(memoryKey, key -> new ConcurrentLinkedQueue<>()).add(text);
    }

    /**
     * 取出并移除下一条排队待办，队列为空时返回 {@code null}。
     */
    public synchronized T pollNext(String memoryKey) {
        if (memoryKey == null) {
            return null;
        }
        Queue<T> queue = pendingByKey.get(memoryKey);
        if (queue == null) {
            return null;
        }
        T next = queue.poll();
        if (queue.isEmpty()) {
            pendingByKey.remove(memoryKey, queue);
        }
        return next;
    }

    /**
     * 读取指定玩家当前排队的全部待办快照而不消费队列。
     */
    public synchronized List<T> snapshot(String memoryKey) {
        Queue<T> queue = memoryKey != null ? pendingByKey.get(memoryKey) : null;
        return queue == null ? List.of() : List.copyOf(queue);
    }

    public synchronized boolean hasPending(String memoryKey) {
        Queue<T> queue = memoryKey != null ? pendingByKey.get(memoryKey) : null;
        return queue != null && !queue.isEmpty();
    }

    /**
     * 移除并返回指定玩家的全部排队待办（用于取消任务或清空队列）。
     */
    public synchronized List<T> drain(String memoryKey) {
        Queue<T> queue = memoryKey != null ? pendingByKey.remove(memoryKey) : null;
        if (queue == null) {
            return List.of();
        }
        List<T> drained = new ArrayList<>();
        T prompt;
        while ((prompt = queue.poll()) != null) {
            drained.add(prompt);
        }
        return drained;
    }
}
