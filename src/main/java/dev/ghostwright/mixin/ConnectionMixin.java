package dev.ghostwright.mixin;

import dev.ghostwright.GhostMode;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Packet firewall: every outgoing packet funnels through this overload. */
@Mixin(Connection.class)
abstract class ConnectionMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V", at = @At("HEAD"), cancellable = true)
    private void ghostwright$firewall(Packet<?> packet, ChannelFutureListener listener, boolean flush, CallbackInfo ci) {
        if (GhostMode.active() && !GhostMode.allowed(packet)) ci.cancel();
    }
}
