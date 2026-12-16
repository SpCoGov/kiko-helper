package top.spco.kiko.session;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * 麦泽本体物理控制权与共享背包的先进先出（FIFO）租约队列。
 *
 * <p>在多玩家并发任务与管理员 {@code /kiko goto} 命令之间串行化需要移动麦泽实体或操作其背包的工具，
 * 支持同任务可重入、中途取消时实时刷新后方排队位次，同时保证纯只读世界查询完全无锁并行。
 */
public final class KikoEntityLease {
    private static final Set<String> BODY_TOOLS = Set.of(
        "kiko_walk_to",
        "kiko_fly_to",
        "interact_blocks",
        "manage_special_slot",
        "consume_item",
        "take_from_container",
        "batch_take_from_container",
        "put_into_container",
        "shulker_box_transfer",
        "container_shulker_transfer",
        "drop_items",
        "craft_items",
        "trade_with_villager",
        "cycle_villager_trades",
        "fake_player_spawn",
        "fake_player_transfer"
    );

    public static final class AdminGotoToken {}

    private sealed interface Waiter permits JobWaiter, AdminWaiter {
        Object token();
    }

    private static final class JobWaiter implements Waiter {
        final Object token;
        final IntConsumer onPositionChanged;
        boolean granted;

        JobWaiter(Object token, IntConsumer onPositionChanged) {
            this.token = token;
            this.onPositionChanged = onPositionChanged;
        }

        @Override
        public Object token() {
            return token;
        }
    }

    private static final class AdminWaiter implements Waiter {
        final AdminGotoToken token;
        final Runnable onGranted;

        AdminWaiter(AdminGotoToken token, Runnable onGranted) {
            this.token = token;
            this.onGranted = onGranted;
        }

        @Override
        public Object token() {
            return token;
        }
    }

    private Object currentHolder;
    private final ArrayDeque<Waiter> waiters = new ArrayDeque<>();

    public static boolean requiresBodyLease(String toolName) {
        return toolName != null && BODY_TOOLS.contains(toolName);
    }

    public void acquire(Object token, IntConsumer onPositionChanged)
        throws InterruptedException, IOException {
        acquire(token, 0L, onPositionChanged);
    }

    public void acquire(Object token, long timeoutMillis, IntConsumer onPositionChanged)
        throws InterruptedException, IOException {
        if (token == null) throw new IllegalArgumentException("token must not be null");
        if (Thread.interrupted()) throw new InterruptedException();
        JobWaiter waiter;
        InterruptedException caughtInterrupt = null;
        Runnable interruptedNextAdmin = null;
        synchronized (this) {
            if (currentHolder == null) {
                currentHolder = token;
                return;
            }
            if (currentHolder == token) {
                return;
            }
            waiter = new JobWaiter(token, onPositionChanged);
            waiters.addLast(waiter);
            notifyPositionsLocked();
            boolean hasTimeout = timeoutMillis > 0L;
            long deadline = hasTimeout ? System.nanoTime() + timeoutMillis * 1_000_000L : 0L;
            while (!waiter.granted) {
                try {
                    if (hasTimeout) {
                        long remainingNanos = deadline - System.nanoTime();
                        if (remainingNanos <= 0L) {
                            waiters.remove(waiter);
                            notifyPositionsLocked();
                            throw new IOException("等待麦泽空闲超时，请稍后再试。");
                        }
                        long millis = remainingNanos / 1_000_000L;
                        int nanos = (int) (remainingNanos % 1_000_000L);
                        wait(millis, nanos);
                    } else {
                        wait();
                    }
                } catch (InterruptedException interrupted) {
                    if (waiter.granted) {
                        if (currentHolder == token) {
                            interruptedNextAdmin = grantNextLocked();
                        }
                    } else {
                        waiters.remove(waiter);
                        notifyPositionsLocked();
                    }
                    caughtInterrupt = interrupted;
                    break;
                }
            }
            if (caughtInterrupt == null && Thread.interrupted()) {
                if (currentHolder == token) {
                    interruptedNextAdmin = grantNextLocked();
                }
                caughtInterrupt = new InterruptedException();
            }
        }
        if (interruptedNextAdmin != null) {
            interruptedNextAdmin.run();
        }
        if (caughtInterrupt != null) {
            throw caughtInterrupt;
        }
    }

    /**
     * 为管理员 {@code /kiko goto} 立即获取或排队申请麦泽控制权（若已有排队中的管理员寻路则自动替换），
     * 返回前方等待数（立即获取时返回 {@code 0}）。
     */
    public int acquireOrEnqueueAdmin(AdminGotoToken token, Runnable onGranted) {
        Runnable immediate = null;
        int ahead = 0;
        synchronized (this) {
            removeQueuedAdminLocked();
            if (currentHolder == null || currentHolder instanceof AdminGotoToken) {
                currentHolder = token;
                immediate = onGranted;
            } else {
                waiters.addLast(new AdminWaiter(token, onGranted));
                ahead = waiters.size();
                notifyPositionsLocked();
            }
        }
        if (immediate != null) {
            immediate.run();
        }
        return ahead;
    }

    public synchronized boolean cancelQueuedAdminGoto() {
        boolean removed = removeQueuedAdminLocked();
        if (removed) {
            notifyPositionsLocked();
        }
        return removed;
    }

    public boolean releaseActiveAdminGoto() {
        Runnable nextAdmin = null;
        boolean released = false;
        synchronized (this) {
            if (currentHolder instanceof AdminGotoToken) {
                nextAdmin = grantNextLocked();
                released = true;
            }
        }
        if (nextAdmin != null) {
            nextAdmin.run();
        }
        return released;
    }

    public synchronized boolean isHolding(Object token) {
        return token != null && currentHolder == token;
    }

    /** 管理员寻路可以独立于对话运行，轮到它之前也要保留实体。 */
    synchronized boolean inUse() {
        return currentHolder != null || !waiters.isEmpty();
    }

    public void release(Object token) {
        if (token == null) return;
        Runnable nextAdmin = null;
        synchronized (this) {
            if (currentHolder == token) {
                nextAdmin = grantNextLocked();
            } else {
                boolean removed = waiters.removeIf(w -> w.token() == token);
                if (removed) notifyPositionsLocked();
            }
        }
        if (nextAdmin != null) {
            nextAdmin.run();
        }
    }

    public synchronized void clearAll() {
        currentHolder = null;
        waiters.clear();
        notifyAll();
    }

    public synchronized int queuedCount() {
        return waiters.size();
    }

    private boolean removeQueuedAdminLocked() {
        boolean removed = false;
        for (Iterator<Waiter> it = waiters.iterator(); it.hasNext(); ) {
            if (it.next() instanceof AdminWaiter) {
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    private Runnable grantNextLocked() {
        while (!waiters.isEmpty()) {
            Waiter next = waiters.removeFirst();
            if (next instanceof JobWaiter jobWaiter) {
                currentHolder = jobWaiter.token;
                jobWaiter.granted = true;
                notifyPositionsLocked();
                notifyAll();
                return null;
            }
            if (next instanceof AdminWaiter adminWaiter) {
                currentHolder = adminWaiter.token;
                notifyPositionsLocked();
                notifyAll();
                return adminWaiter.onGranted;
            }
        }
        currentHolder = null;
        notifyAll();
        return null;
    }

    private void notifyPositionsLocked() {
        int index = 0;
        for (Waiter waiter : waiters) {
            index++;
            if (waiter instanceof JobWaiter jobWaiter && jobWaiter.onPositionChanged != null) {
                jobWaiter.onPositionChanged.accept(index);
            }
        }
    }
}
