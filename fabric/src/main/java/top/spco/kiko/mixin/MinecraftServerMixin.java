package top.spco.kiko.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.spco.kiko.EmptyServerTick;

import java.util.function.BooleanSupplier;

/** 空服暂停时 tickServer 提前返回，Fabric 的 END_SERVER_TICK 不会触发。 */
@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
    // 正常游戏刻在 tickChildren 中调用 tickConnection，只有空服分支在 tickServer 中直接调用。
    @Inject(method = "tickServer", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V", shift = At.Shift.AFTER))
    private void kiko$tickPausedServer(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        EmptyServerTick.EVENT.invoker().tick((MinecraftServer) (Object) this);
    }
}
