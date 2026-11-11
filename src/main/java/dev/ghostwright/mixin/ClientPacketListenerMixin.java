package dev.ghostwright.mixin;

import dev.ghostwright.Config;
import dev.ghostwright.GhostMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Server-driven state changes end ghost mode before vanilla applies them (main thread, after the
 * thread hop). Inventory sync is queued while active (ghost inventory is live) and replayed onto the real one on exit.
 */
@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
    private static final String ENSURE = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V";

    @Inject(method = "handleMovePlayer", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$teleport(ClientboundPlayerPositionPacket p, CallbackInfo ci) {
        if (GhostMode.serverEvent(Config.INSTANCE.exitOnTeleport, "server teleport", p)) ci.cancel();
    }

    @Inject(method = "handleRespawn", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER))
    private void ghostwright$respawn(ClientboundRespawnPacket p, CallbackInfo ci) {
        GhostMode.respawning();
        GhostMode.serverEvent(Config.INSTANCE.exitOnDimensionChange, "respawn / dimension change", null);
    }

    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void ghostwright$respawned(ClientboundRespawnPacket p, CallbackInfo ci) {
        GhostMode.respawned();
    }

    @Inject(method = "handlePlayerCombatKill", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER))
    private void ghostwright$death(ClientboundPlayerCombatKillPacket p, CallbackInfo ci) {
        GhostMode.serverEvent(Config.INSTANCE.exitOnDeath, "death", null);
    }

    @Inject(method = "handlePlayerAbilities", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$abilities(ClientboundPlayerAbilitiesPacket p, CallbackInfo ci) {
        if (GhostMode.serverAbilities(p)) ci.cancel();
    }

    @Inject(method = "handleGameEvent", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$gameEvent(ClientboundGameEventPacket p, CallbackInfo ci) {
        if (p.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE
                && GhostMode.serverGameMode(p)) ci.cancel();
    }

    @Inject(method = "handleSetHealth", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER))
    private void ghostwright$health(ClientboundSetHealthPacket p, CallbackInfo ci) {
        var player = Minecraft.getInstance().player;
        if (player != null && p.getHealth() < player.getHealth()) GhostMode.serverEvent(Config.INSTANCE.exitOnDamage, "damage", null);
    }

    @Inject(method = "handleDamageEvent", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER))
    private void ghostwright$damage(ClientboundDamageEventPacket p, CallbackInfo ci) {
        var player = Minecraft.getInstance().player;
        if (player != null && p.entityId() == player.getId()) GhostMode.serverEvent(Config.INSTANCE.exitOnDamage, "damage", null);
    }

    @Inject(method = "handleContainerSetSlot", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$setSlot(ClientboundContainerSetSlotPacket p, CallbackInfo ci) {
        if (GhostMode.holdInventory(p)) ci.cancel();
    }

    @Inject(method = "handleContainerContent", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$content(ClientboundContainerSetContentPacket p, CallbackInfo ci) {
        if (GhostMode.holdInventory(p)) ci.cancel();
    }

    @Inject(method = "handleSetPlayerInventory", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$playerInventory(ClientboundSetPlayerInventoryPacket p, CallbackInfo ci) {
        if (GhostMode.holdInventory(p)) ci.cancel();
    }

    @Inject(method = "handleSetHeldSlot", at = @At(value = "INVOKE", target = ENSURE, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$heldSlot(ClientboundSetHeldSlotPacket p, CallbackInfo ci) {
        if (GhostMode.holdInventory(p)) ci.cancel();
    }
}
