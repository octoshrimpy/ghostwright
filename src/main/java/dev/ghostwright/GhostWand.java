package dev.ghostwright;

import net.minecraft.client.Minecraft;

/** Public entry for the mixins into the package-private selection. */
public final class GhostWand {
    private GhostWand() {}

    public static boolean held() { return GhostSelection.wand(Minecraft.getInstance()); }

    /** Left ctrl: right-click opens the held book instead of setting corner 2 (left alt is Axiom's). */
    public static boolean ctrl() {
        return com.mojang.blaze3d.platform.InputConstants.isKeyDown(com.mojang.blaze3d.platform.InputConstants.KEY_LCONTROL);
    }

    /** @return true when the wand consumed the click (button 0 = attack, 1 = use, 2 = pick). */
    public static boolean click(int button) {
        Minecraft mc = Minecraft.getInstance();
        if (!GhostSelection.wand(mc) || button == 1 && ctrl()) return false;
        GhostSelection.click(mc, button);
        return true;
    }
}
