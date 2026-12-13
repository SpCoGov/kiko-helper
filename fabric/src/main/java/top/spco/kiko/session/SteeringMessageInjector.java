package top.spco.kiko.session;

import java.util.List;

/**
 * 将玩家在任务执行期间发来的补充消息（Steering）包装并注入当前轮次的对话上下文窗口。
 *
 * <p>结构改编自 DevoxxGenie {@code SteeringMessageInjector} (MIT)。
 */
public final class SteeringMessageInjector {
    private static final String STEERING_CONTEXT_NOTE =
        "[玩家在你处理上一条请求期间发来了以下补充消息：请不要丢弃原请求，继续完成原任务（含最终答复），同时结合这条新消息调整当前执行方向，若属于额外提问请一并回答。]";

    private SteeringMessageInjector() {}

    public static void inject(TaskPreservingMessageWindow memory, List<String> pending) {
        if (pending.isEmpty()) return;
        memory.addUserMessage(STEERING_CONTEXT_NOTE + "\n\n" + String.join("\n\n", pending));
    }
}
