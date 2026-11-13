package dev.ghostwright.mixin;

import dev.ghostwright.EasyPlace;
import dev.ghostwright.GhostMode;
import dev.ghostwright.GhostWand;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Selection wand: with a book and quill held in ghost mode, attack/use set the box corners instead of breaking/placing. */
@Mixin(value = Minecraft.class, priority = 500) // before other mods' pick hooks (Axiom)
abstract class MinecraftMixin {
    @Shadow private int rightClickDelay;

    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void ghostwright$corner1(CallbackInfoReturnable<Boolean> cir) {
        if (GhostMode.active() && GhostWand.click(0)) cir.setReturnValue(false);
    }

    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void ghostwright$corner2(CallbackInfo ci) {
        if (GhostMode.active() && GhostWand.click(1)) ci.cancel();
    }

    // Runs for looking at air too, which no block-use callback sees.
    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void ghostwright$easyPlace(CallbackInfo ci) {
        if (!EasyPlace.tryPlace((Minecraft)(Object)this)) return;
        rightClickDelay = 4;
        ci.cancel();
    }

    // Creative pick (and Axiom's) never reaches MultiPlayerGameMode.handlePickItemFromBlock, so catch middle-click here.
    @Inject(method = "pickBlockOrEntity", at = @At("HEAD"), cancellable = true)
    private void ghostwright$extend(CallbackInfo ci) {
        if (GhostMode.active() && GhostWand.click(2)) ci.cancel();
    }
}
