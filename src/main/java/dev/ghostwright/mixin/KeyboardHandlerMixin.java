package dev.ghostwright.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import dev.ghostwright.Ghostwright;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Reserve the operations shortcut while ghosting, before Axiom's editor shortcut can consume it. */
@Mixin(value = KeyboardHandler.class, priority = 1100)
abstract class KeyboardHandlerMixin {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void ghostwright$operations(long window, int action, KeyEvent event, CallbackInfo ci) {
        if (window == minecraft.getWindow().handle() && action == InputConstants.PRESS && Ghostwright.openOperationsOnKey(event))
            ci.cancel();
    }
}
