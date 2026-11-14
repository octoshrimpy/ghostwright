package dev.ghostwright.mixin;

import dev.ghostwright.config.Config;

import dev.ghostwright.config.Config;
import dev.ghostwright.GhostMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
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
    private static final String ENSURE_ON_MAIN_THREAD = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V";

    private static LocalPlayer ghostwright$localPlayer() {
        return Minecraft.getInstance().player;
    }

    @Inject(method = "handleMovePlayer", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$teleport(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
        if (GhostMode.serverEvent(Config.INSTANCE.exitOnTeleport, "server teleport", packet)) ci.cancel();
    }

    @Inject(method = "handleRespawn", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER))
    private void ghostwright$respawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
        GhostMode.respawning();
        GhostMode.serverEvent(Config.INSTANCE.exitOnDimensionChange, "respawn / dimension change", null);
    }

    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void ghostwright$respawned(ClientboundRespawnPacket packet, CallbackInfo ci) {
        GhostMode.respawned();
    }

    @Inject(method = "handlePlayerCombatKill", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER))
    private void ghostwright$death(ClientboundPlayerCombatKillPacket packet, CallbackInfo ci) {
        GhostMode.serverEvent(Config.INSTANCE.exitOnDeath, "death", null);
    }

    @Inject(method = "handlePlayerAbilities", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$abilities(ClientboundPlayerAbilitiesPacket packet, CallbackInfo ci) {
        if (GhostMode.serverAbilities(packet)) ci.cancel();
    }

    @Inject(method = "handleGameEvent", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$gameEvent(ClientboundGameEventPacket packet, CallbackInfo ci) {
        if (packet.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE
                && GhostMode.serverGameMode(packet)) ci.cancel();
    }

    @Inject(method = "handleSetHealth", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER))
    private void ghostwright$health(ClientboundSetHealthPacket packet, CallbackInfo ci) {
        LocalPlayer player = ghostwright$localPlayer();
        if (player != null && packet.getHealth() < player.getHealth()) GhostMode.serverEvent(Config.INSTANCE.exitOnDamage, "damage", null);
    }

    @Inject(method = "handleDamageEvent", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER))
    private void ghostwright$damage(ClientboundDamageEventPacket packet, CallbackInfo ci) {
        LocalPlayer player = ghostwright$localPlayer();
        if (player != null && packet.entityId() == player.getId()) GhostMode.serverEvent(Config.INSTANCE.exitOnDamage, "damage", null);
    }

    @Inject(method = "handleContainerSetSlot", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$setSlot(ClientboundContainerSetSlotPacket packet, CallbackInfo ci) {
        if (GhostMode.holdInventory(packet)) ci.cancel();
    }

    @Inject(method = "handleContainerContent", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$content(ClientboundContainerSetContentPacket packet, CallbackInfo ci) {
        if (GhostMode.holdInventory(packet)) ci.cancel();
    }

    @Inject(method = "handleSetPlayerInventory", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$playerInventory(ClientboundSetPlayerInventoryPacket packet, CallbackInfo ci) {
        if (GhostMode.holdInventory(packet)) ci.cancel();
    }

    @Inject(method = "handleSetHeldSlot", at = @At(value = "INVOKE", target = ENSURE_ON_MAIN_THREAD, shift = At.Shift.AFTER), cancellable = true)
    private void ghostwright$heldSlot(ClientboundSetHeldSlotPacket packet, CallbackInfo ci) {
        if (GhostMode.holdInventory(packet)) ci.cancel();
    }
}
