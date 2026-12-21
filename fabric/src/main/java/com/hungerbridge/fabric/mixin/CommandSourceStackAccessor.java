package com.hungerbridge.fabric.mixin;

import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes who a command really comes from (the server console, RCON, a player, a command
 * block...). {@link CommandSourceStack#getEntity()} cannot tell: a command block has no
 * entity, just like the console.
 */
@Mixin(CommandSourceStack.class)
public interface CommandSourceStackAccessor {

    @Accessor("source")
    CommandSource hungerbridge$source();
}
