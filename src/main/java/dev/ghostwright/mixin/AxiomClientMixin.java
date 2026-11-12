package dev.ghostwright.mixin;

import com.moulberry.axiom.AxiomClient;
import com.moulberry.axiom.packets.AxiomServerboundPacket;
import dev.ghostwright.GhostMode;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Axiom internals: optional (require = 0) so an Axiom update degrades instead of crashing. */
@Mixin(value = AxiomClient.class, remap = false)
abstract class AxiomClientMixin {
    @Inject(method = "isAxiomActive(Lnet/minecraft/world/level/GameType;)Z", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$active(GameType type, CallbackInfoReturnable<Boolean> cir) {
        // Local mode only: CREATIVE normally, SPECTATOR while the editor UI is open.
        if (GhostMode.active()) {
            var gameMode = Minecraft.getInstance().gameMode;
            cir.setReturnValue(gameMode != null && gameMode.getPlayerMode() == type);
        }
    }

    @Inject(method = "send(Lcom/moulberry/axiom/packets/AxiomServerboundPacket;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$send(AxiomServerboundPacket packet, CallbackInfo ci) {
        if (GhostMode.active()) ci.cancel();
    }
}
