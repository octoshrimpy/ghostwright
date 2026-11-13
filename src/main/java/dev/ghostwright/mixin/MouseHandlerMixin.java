package dev.ghostwright.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import dev.ghostwright.QuickSettingsBar;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** While the quick-settings bar is up the cursor is free, so clicks belong to the bar and must not attack, use or re-grab the mouse. */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    /** GLFW numbering, which MouseButtonInfo uses; InputConstants.MOUSE_BUTTON_LEFT is a different, 1-based value. */
    private static final int GLFW_LEFT_BUTTON = 0;

    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void ghostwright$quickSettingsClick(long window, MouseButtonInfo buttonInfo, int action, CallbackInfo ci) {
        if (!QuickSettingsBar.active()) return;
        if (action == InputConstants.PRESS && buttonInfo.button() == GLFW_LEFT_BUTTON) QuickSettingsBar.click();
        ci.cancel();
    }
}
