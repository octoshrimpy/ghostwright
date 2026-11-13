package dev.ghostwright;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Button bar above the hotbar while the quick-settings key is held. It is a HUD element, not a screen, so other HUD
 * layers keep drawing; the cursor is freed once on press and grabbed once on release.
 */
public final class QuickSettingsBar {
    private QuickSettingsBar() {}

    private static final int BUTTON_HEIGHT = 20;
    private static final int SPACING = 4;
    private static final int PADDING = 12;
    private static final int ABOVE_HOTBAR = 58;
    private static final int GROUP_GAP = 12;
    private static final int ROW_GAP = 4;
    private static final int COLOR_BUTTON = 0xA0000000;
    private static final int COLOR_HOVER = 0xC0505070;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_TEXT_DISABLED = 0xFF808080;

    private record Button(int x, int y, int width, Component label, Component tooltip, boolean enabled, Runnable action) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + BUTTON_HEIGHT;
        }
    }

    private record Spec(Component label, int width, Component tooltip, boolean enabled, Runnable action) {}

    private static boolean active;

    public static boolean active() {
        return active;
    }

    static void init() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ghostwright", "quick_settings"), (graphics, tickCounter) -> draw(graphics));
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.quick." + key, args);
    }

    private static Component onOff(boolean enabled) {
        return tr(enabled ? "on" : "off");
    }

    /** The key is held while ghost blocks are on screen; otherwise the key stays free for Axiom and others. */
    public static boolean wanted() {
        boolean ghostsShown = GhostMode.active() || Config.INSTANCE.showGhostBlocks;
        return ghostsShown && InputConstants.isKeyDown(KeyMappingHelper.getBoundKeyOf(Ghostwright.quickSettings).getValue());
    }

    /** Frees the cursor on the press edge and grabs it on the release edge; never per tick, which would make the screen blink. */
    static void tick(Minecraft mc) {
        boolean inWorld = mc.player != null && mc.level != null && mc.gui.screen() == null;
        boolean held = inWorld && wanted();
        if (held && !active && mc.mouseHandler.isMouseGrabbed()) {
            active = true;
            mc.mouseHandler.releaseMouse();
        } else if (!held && active) {
            active = false;
            if (mc.gui.screen() == null && mc.level != null) mc.mouseHandler.grabMouse();
        }
    }

    public static void click() {
        Minecraft mc = Minecraft.getInstance();
        Button hovered = hoveredButton(mc, layout(mc));
        if (hovered != null && hovered.enabled) {
            hovered.action.run();
            Config.save();
        }
    }

    private static Button hoveredButton(Minecraft mc, List<Button> buttons) {
        double mouseX = mc.mouseHandler.getScaledXPos(mc.getWindow());
        double mouseY = mc.mouseHandler.getScaledYPos(mc.getWindow());
        for (Button button : buttons) if (button.contains(mouseX, mouseY)) return button;
        return null;
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        Font font = mc.font;
        List<Button> buttons = layout(mc);
        Button hovered = hoveredButton(mc, buttons);
        for (Button button : buttons) {
            boolean highlighted = button == hovered && button.enabled;
            graphics.fill(button.x, button.y, button.x + button.width, button.y + BUTTON_HEIGHT, highlighted ? COLOR_HOVER : COLOR_BUTTON);
            int textX = button.x + (button.width - font.width(button.label)) / 2;
            graphics.text(font, button.label, textX, button.y + (BUTTON_HEIGHT - font.lineHeight) / 2 + 1,
                button.enabled ? COLOR_TEXT : COLOR_TEXT_DISABLED);
        }
        if (hovered != null) {
            int mouseX = (int)mc.mouseHandler.getScaledXPos(mc.getWindow());
            int mouseY = (int)mc.mouseHandler.getScaledYPos(mc.getWindow());
            drawTooltip(graphics, font, hovered.tooltip, mouseX, mouseY);
        }
    }

    private static void drawTooltip(GuiGraphicsExtractor graphics, Font font, Component text, int mouseX, int mouseY) {
        int maxWidth = Math.min(graphics.guiWidth() / 2, 200);
        var lines = font.split(text, maxWidth);
        int width = 0;
        for (var line : lines) width = Math.max(width, font.width(line));
        int height = lines.size() * font.lineHeight;
        int left = Math.max(4, Math.min(mouseX + 8, graphics.guiWidth() - width - 8));
        int top = Math.max(4, mouseY - height - 12);
        graphics.fill(left - 3, top - 3, left + width + 3, top + height + 3, 0xF0100010);
        for (int index = 0; index < lines.size(); index++)
            graphics.text(font, lines.get(index), left, top + index * font.lineHeight, COLOR_TEXT);
    }

    /** The one place the bar's buttons and their positions are defined; drawing and clicking both read it. */
    private static List<Button> layout(Minecraft mc) {
        Font font = mc.font;
        Config config = Config.INSTANCE;
        int slot = GhostLayer.slot();
        boolean linked = !Session.ALL.isEmpty();
        int guiWidth = mc.getWindow().getGuiScaledWidth();
        int guiHeight = mc.getWindow().getGuiScaledHeight();

        int arrowWidth = font.width("<") + PADDING;
        int slotLabelWidth = Math.max(font.width(tr("slot", GhostLayer.MAX_SLOT)), font.width(tr("slot", slot))) + PADDING;

        List<Spec> settings = List.of(
            labeled(font, tr("easy_break", onOff(config.easyBreak)), "easy_break.desc", true, () -> config.easyBreak = !config.easyBreak),
            labeled(font, tr("easy_place", onOff(config.easyPlace)), "easy_place.desc", true, () -> config.easyPlace = !config.easyPlace),
            labeled(font, tr("view", config.showAllSlots ? tr("all_slots") : tr("slot_name", slot)), "view.desc", true,
                () -> config.showAllSlots = !config.showAllSlots));
        List<Spec> slots = List.of(
            new Spec(Component.literal("<"), arrowWidth, tr(linked ? "slot_linked" : "slot_previous"), !linked, () -> switchSlot(mc, -1)),
            new Spec(tr("slot", slot), slotLabelWidth, tr("slot_label"), false, () -> {}),
            new Spec(Component.literal(">"), arrowWidth, tr(linked ? "slot_linked" : "slot_next"), !linked, () -> switchSlot(mc, 1)));
        Component layerLabel = LayerView.enabled()
            ? tr("layer_on", LayerView.currentY(), LayerView.position(), LayerView.levelCount())
            : tr("layer_off");
        List<Spec> layers = List.of(
            labeled(font, layerLabel, "layer.desc", true, LayerView::toggle),
            new Spec(Component.literal("<"), arrowWidth, tr("layer_down"), LayerView.enabled(), () -> LayerView.step(-1)),
            new Spec(Component.literal(">"), arrowWidth, tr("layer_up"), LayerView.enabled(), () -> LayerView.step(1)));

        List<Button> buttons = new ArrayList<>();
        int rowTop = guiHeight - ABOVE_HOTBAR;
        addRow(buttons, guiWidth, rowTop - BUTTON_HEIGHT - ROW_GAP, List.of(layers));
        addRow(buttons, guiWidth, rowTop, List.of(settings, slots));
        return buttons;
    }

    private static Spec labeled(Font font, Component label, String tooltipKey, boolean enabled, Runnable action) {
        return new Spec(label, font.width(label) + PADDING, tr(tooltipKey), enabled, action);
    }

    private static void switchSlot(Minecraft mc, int direction) {
        GhostLayer.switchSlot(mc, (GhostLayer.slot() - 1 + direction + GhostLayer.MAX_SLOT) % GhostLayer.MAX_SLOT + 1);
    }

    /** Centers the groups as one row, with a wider gap between groups than between buttons. */
    private static void addRow(List<Button> into, int guiWidth, int top, List<List<Spec>> groups) {
        int rowWidth = GROUP_GAP * (groups.size() - 1);
        for (List<Spec> group : groups) {
            for (Spec spec : group) rowWidth += spec.width;
            rowWidth += SPACING * (group.size() - 1);
        }
        int nextX = (guiWidth - rowWidth) / 2;
        for (List<Spec> group : groups) {
            for (Spec spec : group) {
                into.add(new Button(nextX, top, spec.width, spec.label, spec.tooltip, spec.enabled, spec.action));
                nextX += spec.width + SPACING;
            }
            nextX += GROUP_GAP - SPACING;
        }
    }
}
