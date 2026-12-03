package dev.ghostwright.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import dev.ghostwright.Materials;
import dev.ghostwright.ui.QuickSettingsBar;
import dev.ghostwright.ui.TreePanel;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** While the quick-settings bar or tree panel is up the cursor is free, so clicks belong to it and must not attack, use or re-grab the mouse. */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {
    // MouseButtonInfo carries SDL button numbers (left = 1), which is what InputConstants.MOUSE_BUTTON_* use.
    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void ghostwright$quickSettingsClick(long window, MouseButtonInfo buttonInfo, int action, CallbackInfo ci) {
        boolean quickSettings = QuickSettingsBar.active();
        if (!quickSettings && !TreePanel.active()) return;
        if (buttonInfo.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            if (action == InputConstants.PRESS) {
                if (!Materials.clickHeader()) {
                    if (quickSettings) QuickSettingsBar.click();
                    else TreePanel.click();
                }
            } else if (action == InputConstants.RELEASE && quickSettings) QuickSettingsBar.release();
        }
        ci.cancel();
    }

    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void ghostwright$scrollTreePanel(long window, double scrollX, double scrollY, CallbackInfo ci) {
        if (TreePanel.active() && TreePanel.scroll(scrollY)) ci.cancel();
    }
}
