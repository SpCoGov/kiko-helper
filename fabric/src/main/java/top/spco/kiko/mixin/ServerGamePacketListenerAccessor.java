package top.spco.kiko.mixin;

import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * 调用 {@link ServerGamePacketListenerImpl} 内部的聊天消息广播方法，使麦泽以原版玩家聊天通道发出公屏回复。
 */
@Mixin(ServerGamePacketListenerImpl.class)
public interface ServerGamePacketListenerAccessor {
    @Invoker("broadcastChatMessage")
    void kiko$broadcastChatMessage(PlayerChatMessage message);
}
