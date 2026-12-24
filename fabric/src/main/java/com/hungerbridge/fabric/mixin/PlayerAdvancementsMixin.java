package com.hungerbridge.fabric.mixin;

import com.hungerbridge.fabric.HungerBridgeFabric;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerAdvancements.class)
abstract class PlayerAdvancementsMixin {

    @Shadow
    private ServerPlayer player;

    /** Rewards are granted exactly when a criterion completes an advancement. */
    @Inject(method = "award", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/advancements/AdvancementRewards;grant(Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void hungerbridge$onAdvancement(AdvancementHolder advancement, String criterion, CallbackInfoReturnable<Boolean> cir) {
        HungerBridgeFabric.bridge().advancementEarned(player, advancement);
    }
}
