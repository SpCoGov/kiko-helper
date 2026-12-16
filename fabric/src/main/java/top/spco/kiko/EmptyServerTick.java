package top.spco.kiko;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.server.MinecraftServer;

/**
 * 原版因空服暂停世界时，仅在处理完网络和控制台输入后通知 Kiko。
 * 不代发 Fabric 的正常刻事件，避免其他模组在暂停期间推进世界。
 */
@FunctionalInterface
public interface EmptyServerTick {
    Event<EmptyServerTick> EVENT = EventFactory.createArrayBacked(EmptyServerTick.class,
        callbacks -> server -> {
            for (var callback : callbacks) callback.tick(server);
        });

    /** 在服务器线程检查等待中的工作。 */
    void tick(MinecraftServer server);
}
