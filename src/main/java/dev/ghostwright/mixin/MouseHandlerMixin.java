package dev.ghostwright.mixin;

import dev.ghostwright.ui.QuickSettingsBar;

import com.mojang.blaze3d.platform.InputConstants;
import dev.ghostwright.ui.QuickSettingsBar;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** While the quick-settings bar is up the cursor is free, so clicks belong to the bar and must not attack, use or re-grab the mouse. */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    // MouseButtonInfo carries SDL button numbers (left = 1), which is what InputConstants.MOUSE_BUTTON_* use.
    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void ghostwright$quickSettingsClick(long window, MouseButtonInfo buttonInfo, int action, CallbackInfo ci) {
        if (!QuickSettingsBar.active()) return;
        if (buttonInfo.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            if (action == InputConstants.PRESS) QuickSettingsBar.click();
            else if (action == InputConstants.RELEASE) QuickSettingsBar.release();
        }
        ci.cancel();
    }
}
