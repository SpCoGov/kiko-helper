package top.spco.kiko.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 玩家在任务运行期间发来的实时补充引导消息队列（改编自 DevoxxGenie {@code SteeringMessageQueue}，MIT）。
 *
 * <p>消息按会话归属键隔离存储，仅当对应任务处于活跃状态时接受新引导，并由工作线程在下一轮模型请求前集中取出注入。
 * 线程安全：服务端主线程投递消息，Agent 循环虚拟线程消费并排空队列。
 */
public class SteeringMessageQueue {
    private final Map<String, Queue<String>> pendingByKey = new ConcurrentHashMap<>();
    private final Set<String> activeKeys = ConcurrentHashMap.newKeySet();

    // 空键名直接忽略：ConcurrentHashMap 不接受 null 键，测试或无上下文命令可能传入空标识。
    public synchronized void offer(String memoryKey, String text) {
        if (memoryKey == null) {
            return;
        }
        pendingByKey.computeIfAbsent(memoryKey, key -> new ConcurrentLinkedQueue<>()).add(text);
    }

    public synchronized List<String> drain(String memoryKey) {
        Queue<String> queue = memoryKey != null ? pendingByKey.remove(memoryKey) : null;
        if (queue == null) {
            return List.of();
        }
        List<String> drained = new ArrayList<>();
        String message;
        while ((message = queue.poll()) != null) {
            drained.add(message);
        }
        return drained;
    }

    /**
     * 返回指定玩家尚未被模型消费的补充引导条数，用于限制队列上限。
     */
    public synchronized int pendingCount(String memoryKey) {
        Queue<String> queue = memoryKey != null ? pendingByKey.get(memoryKey) : null;
        return queue == null ? 0 : queue.size();
    }

    public synchronized boolean hasPending(String memoryKey) {
        Queue<String> queue = memoryKey != null ? pendingByKey.get(memoryKey) : null;
        return queue != null && !queue.isEmpty();
    }

    public synchronized void activate(String memoryKey) {
        if (memoryKey != null) {
            activeKeys.add(memoryKey);
        }
    }

    public synchronized void deactivate(String memoryKey) {
        if (memoryKey != null) {
            activeKeys.remove(memoryKey);
        }
    }

    public synchronized boolean isActive(String memoryKey) {
        return memoryKey != null && activeKeys.contains(memoryKey);
    }

    public synchronized List<String> drainAndDeactivate(String memoryKey) {
        deactivate(memoryKey);
        return drain(memoryKey);
    }
}
