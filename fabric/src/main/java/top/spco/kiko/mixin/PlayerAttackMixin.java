package top.spco.kiko.mixin;

import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import top.spco.kiko.KikoPlayer;

/** 原版横扫不会检查光环的排除条件或视线。仅对光环发起的单次攻击取消横扫。 */
@Mixin(Player.class)
abstract class PlayerAttackMixin {
    @Inject(method = "isSweepAttack", at = @At("HEAD"), cancellable = true)
    private void kiko$singleTarget(CallbackInfoReturnable<Boolean> result) {
        if ((Object) this instanceof KikoPlayer actor && actor.aura().attacking()) result.setReturnValue(false);
    }
}
