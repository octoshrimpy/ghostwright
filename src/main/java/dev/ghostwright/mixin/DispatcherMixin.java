package dev.ghostwright.mixin;

import com.moulberry.axiom.world_modification.BiomeBuffer;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.BlockOrBiomeBuffer;
import com.moulberry.axiom.world_modification.ChunkDataConsumer;
import com.moulberry.axiom.world_modification.DataStatus;
import com.moulberry.axiom.world_modification.Dispatcher;
import com.moulberry.axiom.world_modification.EntityDataConsumer;
import com.moulberry.axiom.world_modification.HistoryIdentifier;
import dev.ghostwright.axiom.AxiomBridge;
import dev.ghostwright.axiom.AxiomOperations;
import dev.ghostwright.GhostLayer;
import dev.ghostwright.GhostMode;
import dev.ghostwright.LocalChunkData;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ghost mode: block edits go to the Buildprint blueprint, biome edits are dropped.
 * Every target carries its full descriptor plus require = 0: if Axiom renames or re-signs a method the injection
 * simply matches nothing (no signature-mismatch error), and MixinPlugin skips the whole mixin if Dispatcher is gone.
 */
@Mixin(value = Dispatcher.class, remap = false)
public abstract class DispatcherMixin {
    /** Ghost metadata changes share Axiom's isolated undo stack, but never go through its world-write path. */
    @Inject(method = "apply(Lcom/moulberry/axiom/world_modification/BlockOrBiomeBuffer;Z)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$change(BlockOrBiomeBuffer buffer, boolean select, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        if (buffer instanceof AxiomOperations.Change change) {
            GhostLayer.applyChange(change.snapshot(), change.discard());
            ci.cancel();
        } else if (buffer instanceof AxiomOperations.EntityChange change) {
            change.action().run();
            ci.cancel();
        }
    }

    @Inject(method = "applyBlockBuffer(Lcom/moulberry/axiom/world_modification/BlockBuffer;Z)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$blocks(BlockBuffer buffer, boolean select, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        ci.cancel();
        AxiomOperations.redirect(buffer);
    }

    /**
     * Copy/move/paste ask the server for block data; in ghost mode that packet never leaves, so answer from the
     * client level (which holds the ghost blocks) instead of leaving the tool waiting for a reply.
     * Like the other hooks this uses require = 0, but MixinPlugin does not verify it: if it stops matching, the
     * tool waits for a server reply that never comes, which is a stuck tool, not a write to the real world.
     */
    @Inject(method = "requestChunkData(Lit/unimi/dsi/fastutil/longs/LongSet;Lit/unimi/dsi/fastutil/longs/LongSet;ZLcom/moulberry/axiom/world_modification/ChunkDataConsumer;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$chunkData(LongSet blockEntities, LongSet sections, boolean entitiesInSections, ChunkDataConsumer consumer, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        ci.cancel();
        LocalChunkData.answer(blockEntities, sections, entitiesInSections, consumer);
    }

    /** Entities are real server state with no ghost counterpart: complete the request with none. */
    @Inject(method = "requestEntityData(Ljava/util/List;Lcom/moulberry/axiom/world_modification/EntityDataConsumer;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$entityData(List<UUID> entities, EntityDataConsumer consumer, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        ci.cancel();
        consumer.accept(DataStatus.SUCCESS, Map.of());
    }

    /** A history switch requested while active is parked and applied when the real history is restored. */
    @Inject(method = "tryLoadHistory(Lcom/moulberry/axiom/world_modification/HistoryIdentifier;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$loadHistory(HistoryIdentifier identifier, CallbackInfo ci) {
        if (GhostMode.active()) {
            AxiomBridge.deferHistoryLoad(identifier);
            ci.cancel();
        }
    }

    @Inject(method = "applyBiomeBuffer(Lcom/moulberry/axiom/world_modification/BiomeBuffer;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$biomes(BiomeBuffer buffer, CallbackInfo ci) {
        if (GhostMode.active()) ci.cancel();
    }
}
