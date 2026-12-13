package top.spco.kiko.world;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 服务端主线程分帧只读任务队列：将大范围世界或注册表读取拆分为增量步进任务，
 * 在每刻限定的纳秒预算内依次执行；当单步返回 {@code null} 时让出当前时间片并在后续刻继续执行。
 */
public final class WorldReadQueue {
    private static final ArrayDeque<Read<?>> PENDING = new ArrayDeque<>();

    private record Read<T>(Supplier<T> step, CompletableFuture<T> result) {
        void run() {
            if (result.isDone()) return;
            try {
                T value = step.get();
                if (value == null) PENDING.addLast(this);
                else result.complete(value);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        }
    }

    private WorldReadQueue() {}

    /**
     * 提交一个分步读取任务；当 {@code step.get()} 返回非空值时完成对应的 {@link CompletableFuture}。
     */
    public static <T> CompletableFuture<T> submit(Supplier<T> step) {
        var result = new CompletableFuture<T>();
        PENDING.addLast(new Read<>(step, result));
        return result;
    }

    /**
     * 在服务端每刻末尾推进待执行的分步读取任务，单刻最多消耗约 1 毫秒预算。
     */
    public static void tick() {
        long deadline = System.nanoTime() + 1_000_000L;
        while (!PENDING.isEmpty()) {
            PENDING.removeFirst().run();
            if (System.nanoTime() >= deadline) break;
        }
    }

    /**
     * 清空并取消所有尚未完成的读取任务（用于服务端关闭清理）。
     */
    public static void close() {
        while (!PENDING.isEmpty()) PENDING.removeFirst().result().cancel(false);
    }
}
