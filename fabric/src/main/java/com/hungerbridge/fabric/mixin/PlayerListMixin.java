package com.hungerbridge.fabric.mixin;

import com.hungerbridge.fabric.HungerBridgeFabric;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerList.class)
abstract class PlayerListMixin {

    @Inject(method = "placeNewPlayer", at = @At("TAIL"))
    private void hungerbridge$onJoin(Connection connection, ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
        HungerBridgeFabric.bridge().playerJoined(player);
    }

    @Inject(method = "remove", at = @At("HEAD"))
    private void hungerbridge$onLeave(ServerPlayer player, CallbackInfo ci) {
        HungerBridgeFabric.bridge().playerLeft(player, ((ServerCommonPacketListenerImplAccessor) player.connection).hungerbridge$connection());
    }

    /** The overload that only chat uses; {@code /say} and {@code /me} use the one with a command source. */
    @Inject(method = "broadcastChatMessage(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/network/chat/ChatType$Bound;)V", at = @At("HEAD"))
    private void hungerbridge$onChat(PlayerChatMessage message, ServerPlayer player, ChatType.Bound type, CallbackInfo ci) {
        HungerBridgeFabric.bridge().playerChatted(player, message.signedContent());
    }
}
