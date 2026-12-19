package com.hungerbridge.fabric.mixin;

import com.hungerbridge.fabric.FabricCompat;
import com.hungerbridge.fabric.HungerBridgeFabric;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Commands.class)
abstract class CommandsMixin {

    @Inject(method = "registerVanillaCommands", at = @At("HEAD") )
    private static void hungerbridge$captureDispatcher(
            CommandDispatcher<CommandSourceStack> dispatcher,
            Commands.CommandSelection selection,
            net.minecraft.commands.CommandBuildContext context,
            CallbackInfo ci
    ) {
        FabricCompat.captureDispatcher(dispatcher);
        HungerBridgeFabric.registerCapturedCommands(dispatcher);
    }
}
