package dev.ghostwright.mixin;

import com.moulberry.axiom.ContextMenuManager;
import dev.ghostwright.ui.QuickSettingsBar;
import dev.ghostwright.ui.TreePanel;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Axiom's context-menu key defaults to left alt, the same as the quick-settings key. An open Axiom context menu
 * takes every mouse click, so the quick-settings bar's buttons could not be clicked. The bar, or the tree panel in ghost mode, wins while it is wanted (key held).
 */
@Mixin(value = ContextMenuManager.class, remap = false)
abstract class ContextMenuManagerMixin {
    @Inject(method = "open(Lnet/minecraft/client/gui/screens/Screen;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private void ghostwright$yieldToQuickSettings(Screen screen, CallbackInfo ci) {
        if (QuickSettingsBar.wanted() || TreePanel.wanted()) ci.cancel();
    }
}
