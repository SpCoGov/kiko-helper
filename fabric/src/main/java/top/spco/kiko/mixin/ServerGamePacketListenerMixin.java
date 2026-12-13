package top.spco.kiko.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.spco.kiko.KikoPlayer;

/**
 * 为麦泽常驻实体与工作分身豁免原版公屏发言频率刷屏踢出，并静默工作分身的退服公屏广播。
 */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class ServerGamePacketListenerMixin {
    @Shadow
    public ServerPlayer player;

    @Inject(method = "detectChatRateSpam", at = @At("HEAD"), cancellable = true)
    private void kiko$exemptAssistantFromChatSpam(CallbackInfo ci) {
        if (player instanceof KikoPlayer) {
            ci.cancel();
        }
    }

    @WrapOperation(
        method = "removePlayerFromWorld",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;broadcastSystemMessage(Lnet/minecraft/network/chat/Component;Z)V")
    )
    private void kiko$muteWorkerLeaveBroadcast(PlayerList instance, Component message, boolean overlay,
                                               Operation<Void> original) {
        if (player instanceof KikoPlayer kiko && kiko.isWorker()) return;
        original.call(instance, message, overlay);
    }
}
