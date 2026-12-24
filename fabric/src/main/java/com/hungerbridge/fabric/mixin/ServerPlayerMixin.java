package com.hungerbridge.fabric.mixin;

import com.hungerbridge.fabric.HungerBridgeFabric;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
abstract class ServerPlayerMixin {

    @Inject(method = "die", at = @At("HEAD"))
    private void hungerbridge$onDeath(DamageSource source, CallbackInfo ci) {
        HungerBridgeFabric.bridge().playerDied((ServerPlayer) (Object) this);
    }
}
