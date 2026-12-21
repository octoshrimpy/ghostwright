package dev.ghostwright.ui;

import dev.ghostwright.GhostMode;
import dev.ghostwright.config.Config;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/** A small ghost left of the hotbar while ghost blocks are shown, so the setting is visible with no ghost nearby. */
public final class GhostIndicator {
    private static final String[] GHOST = {
        "..####..",
        ".######.",
        "########",
        "#..##..#",
        "#..##..#",
        "########",
        "########",
        "########",
        "#.##.##.",
    };
    private static final int PIXEL = 2;
    private static final int COLOR_BODY = 0xC0E8F0FF;
    private static final int COLOR_OUTLINE = 0x80000000;
    /** Half the hotbar, the offhand slot beside it, and a gap. */
    private static final int OFFSET_FROM_CENTER = 91 + 29 + 6;

    private GhostIndicator() {}

    public static void init() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ghostwright", "ghost_indicator"), (graphics, tickCounter) -> draw(graphics));
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        Minecraft mc = Minecraft.getInstance();
        if (!Config.INSTANCE.showGhostBlocks || GhostMode.active() || mc.player == null) return;
        int width = GHOST[0].length() * PIXEL, height = GHOST.length * PIXEL;
        int left = graphics.guiWidth() / 2 - OFFSET_FROM_CENTER - width;
        int top = graphics.guiHeight() - 3 - height;
        graphics.fill(left - 1, top - 1, left + width + 1, top + height + 1, COLOR_OUTLINE);
        for (int row = 0; row < GHOST.length; row++)
            for (int column = 0; column < GHOST[row].length(); column++)
                if (GHOST[row].charAt(column) == '#')
                    graphics.fill(left + column * PIXEL, top + row * PIXEL, left + (column + 1) * PIXEL, top + (row + 1) * PIXEL, COLOR_BODY);
    }
}
