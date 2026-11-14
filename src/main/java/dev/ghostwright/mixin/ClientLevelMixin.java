package dev.ghostwright.mixin;

import dev.ghostwright.render.DeletionRenderer;

import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.GhostLayer;
import dev.ghostwright.GhostMode;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Shadow @Final private BlockStatePredictionHandler blockStatePredictionHandler;

    private ClientLevel ghostwright$self() {
        return (ClientLevel) (Object) this;
    }

    /** Client-predicted place/break in ghost mode: its packet is firewalled, so record it as a ghost edit. */
    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z", at = @At("HEAD"), cancellable = true)
    private void ghostwright$predicted(BlockPos pos, BlockState state, int flags, int maxUpdates, CallbackInfoReturnable<Boolean> cir) {
        if (!GhostMode.active() || GhostLayer.applyingLocalState()) return;
        if (blockStatePredictionHandler.isPredicting())
            cir.setReturnValue(GhostLayer.predicted(ghostwright$self(), pos.immutable(), state));
        if (!cir.isCancelled()) GhostLayer.diagOverwrite(ghostwright$self(), pos, state, flags);
    }

    /**
     * Our local ghost writes happen inside vanilla's prediction window, which would remember the real block as
     * "server state" for rollback. No ack ever comes (the packet is firewalled), so anything that ends predictions
     * later (Buildprint's PendingBlocks.expireStale) would overwrite the ghost block. Don't record them.
     */
    @Redirect(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/prediction/BlockStatePredictionHandler;retainKnownServerState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/player/LocalPlayer;)V"))
    private void ghostwright$noRetain(BlockStatePredictionHandler handler, BlockPos pos, BlockState old, LocalPlayer player) {
        if (!GhostLayer.applyingLocalState()) handler.retainKnownServerState(pos, old, player);
    }

    @Inject(method = "sendBlockUpdated", at = @At("HEAD"))
    private void ghostwright$blockChanged(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        DeletionRenderer.blockChanged(pos);
    }

    /** Covers single-block and section updates from the server: hidden cells update the stash, not the world. */
    @Inject(method = "setServerVerifiedBlockState", at = @At("HEAD"), cancellable = true)
    private void ghostwright$serverUpdate(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
        if (GhostLayer.interceptServerUpdate(ghostwright$self(), pos, state)) ci.cancel();
    }
}
