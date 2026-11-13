package dev.ghostwright.mixin;

import dev.ghostwright.EasyPlace;
import dev.ghostwright.GhostEntities;
import dev.ghostwright.GhostMode;
import dev.ghostwright.GhostWand;
import dev.ghostwright.Ghostwright;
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
    private static final int EASY_PLACE_RIGHT_CLICK_DELAY_TICKS = 4;

    @Shadow private int rightClickDelay;

    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void ghostwright$wandFirstCorner(CallbackInfoReturnable<Boolean> cir) {
        if (GhostMode.active() && GhostWand.click(Ghostwright.BUTTON_ATTACK)) cir.setReturnValue(false);
    }

    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void ghostwright$removeGhostEntity(CallbackInfoReturnable<Boolean> cir) {
        if (GhostMode.active() && GhostEntities.removeLooked()) cir.setReturnValue(false);
    }

    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void ghostwright$wandSecondCorner(CallbackInfo ci) {
        if (GhostMode.active() && GhostWand.click(Ghostwright.BUTTON_USE)) ci.cancel();
    }

    // Runs for looking at air too, which no block-use callback sees.
    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void ghostwright$easyPlace(CallbackInfo ci) {
        if (!EasyPlace.tryPlace((Minecraft) (Object) this)) return;
        rightClickDelay = EASY_PLACE_RIGHT_CLICK_DELAY_TICKS;
        ci.cancel();
    }

    // Creative pick (and Axiom's) never reaches MultiPlayerGameMode.handlePickItemFromBlock, so catch middle-click here.
    @Inject(method = "pickBlockOrEntity", at = @At("HEAD"), cancellable = true)
    private void ghostwright$wandExtendBox(CallbackInfo ci) {
        if (GhostMode.active() && GhostWand.click(Ghostwright.BUTTON_PICK)) ci.cancel();
    }
}
