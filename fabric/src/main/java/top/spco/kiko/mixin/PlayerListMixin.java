package top.spco.kiko.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import top.spco.kiko.KikoPlayer;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 拦截 {@link PlayerList} 的玩家入服、重生与存档流程：
 * <ul>
 *   <li>为虚拟连接补齐 Fabric 网络包上下文；</li>
 *   <li>在重生实例刚创建（早于 {@code restoreFrom} 与加入玩家列表）时将其替换为 {@link KikoPlayer}；</li>
 *   <li>静默工作分身（{@code Kiko_xxx}）的入服广播并跳过其离线存档落盘。</li>
 * </ul>
 */
@Mixin(PlayerList.class)
abstract class PlayerListMixin {
    @Inject(method = "placeNewPlayer", at = @At("HEAD"))
    private void kiko$ensureSyntheticPacketContext(Connection connection, ServerPlayer player,
                                                   CommonListenerCookie cookie, CallbackInfo ci) {
        KikoPlayer.initPacketContext(connection, player.level().getServer(), player.getGameProfile());
    }

    /**
     * Carpet 已对 {@code respawn} 内的 {@code new ServerPlayer} 构造器使用了 {@code @Redirect}；
     * 此处在局部变量首次写入（{@code STORE, ordinal = 1}）时将其替换为 {@link KikoPlayer}，
     * 既避免与 Carpet 冲突，又保证后续 {@code restoreFrom}、连接绑定与实体注册均作用于新 {@link KikoPlayer} 实例。
     */
    @ModifyVariable(method = "respawn", at = @At("STORE"), ordinal = 1)
    private ServerPlayer kiko$keepPlayerType(ServerPlayer replacement, @Local(argsOnly = true) ServerPlayer previous) {
        return previous instanceof KikoPlayer kiko ? kiko.recreateForRespawn(replacement) : replacement;
    }

    @Inject(method = "save", at = @At("HEAD"), cancellable = true)
    private void kiko$skipSavingWorkerPlayerData(ServerPlayer player, CallbackInfo ci) {
        if (player instanceof KikoPlayer kiko && kiko.isWorker()) {
            ci.cancel();
        }
    }

    @WrapOperation(
        method = "placeNewPlayer",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;broadcastSystemMessage(Lnet/minecraft/network/chat/Component;Z)V")
    )
    private void kiko$muteWorkerJoinBroadcast(PlayerList instance, Component message, boolean overlay,
                                              Operation<Void> original, @Local(argsOnly = true) ServerPlayer player) {
        if (player instanceof KikoPlayer kiko && kiko.isWorker()) return;
        original.call(instance, message, overlay);
    }
}
