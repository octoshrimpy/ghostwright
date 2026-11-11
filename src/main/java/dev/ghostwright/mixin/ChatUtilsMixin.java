package dev.ghostwright.mixin;

import com.moulberry.axiom.utils.ChatUtils;
import dev.ghostwright.GhostMode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The editor's player menu teleports via "/tp"; that would move the real body. Typed commands still pass. */
@Mixin(value = ChatUtils.class, remap = false)
abstract class ChatUtilsMixin {
    @Inject(method = "sendCommand(Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private static void ghostwright$command(String command, CallbackInfo ci) {
        if (GhostMode.active()) ci.cancel();
    }
}
