package dev.ghostwright.ui;

import dev.ghostwright.GhostLayer;
import dev.ghostwright.coop.Session;
import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.render.LayerView;

import dev.ghostwright.GhostMode;
import dev.ghostwright.GhostOperations;
import dev.ghostwright.Ghostwright;
import dev.ghostwright.config.Config;

import com.mojang.blaze3d.platform.InputConstants;
import com.moulberry.axiom.buildertools.BuilderToolManager;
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
    private static final int COLOR_SLIDER_FILL = 0xA06070A0;
    private static final int SLIDER_WIDTH = 150;
    /** Vanilla draws button text one pixel low of true centre. */
    private static final int TEXT_BASELINE_NUDGE = 1;

    private static final int TOOLTIP_MAX_WIDTH = 200;
    private static final int TOOLTIP_SCREEN_MARGIN = 4;
    private static final int TOOLTIP_CURSOR_OFFSET_X = 8;
    private static final int TOOLTIP_CURSOR_OFFSET_Y = 12;
    private static final int TOOLTIP_BORDER = 3;
    private static final int COLOR_TOOLTIP_BACKGROUND = 0xF0100010;

    /** A label draws like a button but takes no clicks and keeps normal text color; a slider is dragged, not clicked. */
    private enum Kind { CLICKABLE, DISABLED, LABEL, SLIDER }

    /** {@code changesConfig} marks actions that edit a config value, so only those trigger a save. */
    private record Spec(Component label, int width, Component tooltip, Kind kind, boolean changesConfig, Runnable action) {}

    private record Button(Spec spec, int x, int y) {
        boolean clickable() {
            return spec.kind == Kind.CLICKABLE;
        }

        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + spec.width && mouseY >= y && mouseY < y + BUTTON_HEIGHT;
        }
    }

    private static boolean active;
    /** True between a press on the opacity slider and the button's release (or the bar closing). */
    private static boolean draggingOpacity;

    public static boolean active() {
        return active;
    }

    public static void init() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ghostwright", "quick_settings"), (graphics, tickCounter) -> draw(graphics));
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.quick." + key, args);
    }

    private static Component onOff(boolean enabled) {
        return tr(enabled ? "on" : "off");
    }

    /**
     * The bar is for viewing ghost blocks in regular mode: wanted while they are shown and the quick-settings key is
     * down. Ghost mode leaves the key to Axiom's alt menu, as does Axiom's builder-tool slot.
     */
    public static boolean wanted() {
        if (GhostMode.active() || !Config.INSTANCE.showGhostBlocks || onAxiomToolSlot()) return false;
        return keyHeld();
    }

    static boolean keyHeld() {
        return InputConstants.isKeyDown(KeyMappingHelper.getBoundKeyOf(Ghostwright.quickSettings).getValue());
    }

    /** On its builder-tool slot Axiom's alt menu holds the builder tools and quick toggles (angel blocks, collision, reach). */
    static boolean onAxiomToolSlot() {
        return GhostOperations.AXIOM && BuilderToolManager.isToolSlotActive(); // only touches Axiom classes when Axiom is loaded
    }

    /** Frees the cursor on the press edge and grabs it on the release edge; never per tick, which would make the screen blink. */
    public static void tick(Minecraft mc) {
        boolean inWorld = mc.player != null && mc.level != null && mc.gui.screen() == null;
        boolean held = inWorld && wanted();
        if (held && !active && mc.mouseHandler.isMouseGrabbed()) {
            active = true;
            mc.mouseHandler.releaseMouse();
        } else if (!held && active) {
            release();
            active = false;
            if (mc.gui.screen() == null && mc.level != null) mc.mouseHandler.grabMouse();
        }
    }

    public static void click() {
        Minecraft mc = Minecraft.getInstance();
        Button hovered = hoveredButton(mc, layout(mc));
        if (hovered != null && hovered.spec.kind == Kind.SLIDER) {
            draggingOpacity = true;
            dragOpacity(mc, hovered);
            return;
        }
        if (hovered == null || !hovered.clickable()) return;
        hovered.spec.action.run();
        if (hovered.spec.changesConfig) Config.save();
    }

    /** Ends a slider drag; the value is saved once here rather than on every step of the drag. */
    public static void release() {
        if (!draggingOpacity) return;
        draggingOpacity = false;
        Config.save();
    }

    /** Sets ghost opacity from where the mouse sits along the slider; the ghost re-bakes only when the value changes. */
    private static void dragOpacity(Minecraft mc, Button slider) {
        double fraction = Math.clamp((scaledMouse(mc)[0] - slider.x) / slider.spec.width, 0, 1);
        int opacity = (int) Math.round(Config.MIN_GHOST_OPACITY + fraction * (Config.MAX_GHOST_OPACITY - Config.MIN_GHOST_OPACITY));
        if (opacity == Config.INSTANCE.ghostOpacity) return;
        Config.INSTANCE.ghostOpacity = opacity;
        DeletionRenderer.configChanged();
    }

    private static double opacityFraction() {
        return (double) (Config.INSTANCE.ghostOpacity - Config.MIN_GHOST_OPACITY) / (Config.MAX_GHOST_OPACITY - Config.MIN_GHOST_OPACITY);
    }

    /** Mouse position in GUI-scaled pixels, the space the buttons are laid out in. */
    private static double[] scaledMouse(Minecraft mc) {
        return new double[] {mc.mouseHandler.getScaledXPos(mc.getWindow()), mc.mouseHandler.getScaledYPos(mc.getWindow())};
    }

    private static Button hoveredButton(Minecraft mc, List<Button> buttons) {
        double[] mouse = scaledMouse(mc);
        for (Button button : buttons) if (button.contains(mouse[0], mouse[1])) return button;
        return null;
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        Font font = mc.font;
        List<Button> buttons = layout(mc);
        if (draggingOpacity)
            for (Button button : buttons) if (button.spec.kind == Kind.SLIDER) dragOpacity(mc, button);
        if (draggingOpacity) buttons = layout(mc); // the label shows the new value this frame
        Button hovered = hoveredButton(mc, buttons);
        for (Button button : buttons) {
            Spec spec = button.spec;
            boolean highlighted = button == hovered && (button.clickable() || spec.kind == Kind.SLIDER);
            graphics.fill(button.x, button.y, button.x + spec.width, button.y + BUTTON_HEIGHT, highlighted ? COLOR_HOVER : COLOR_BUTTON);
            if (spec.kind == Kind.SLIDER)
                graphics.fill(button.x, button.y, button.x + (int) Math.round(spec.width * opacityFraction()), button.y + BUTTON_HEIGHT, COLOR_SLIDER_FILL);
            int textX = button.x + (spec.width - font.width(spec.label)) / 2;
            int textY = button.y + (BUTTON_HEIGHT - font.lineHeight) / 2 + TEXT_BASELINE_NUDGE;
            graphics.text(font, spec.label, textX, textY, spec.kind == Kind.DISABLED ? COLOR_TEXT_DISABLED : COLOR_TEXT);
        }
        if (hovered != null) {
            double[] mouse = scaledMouse(mc);
            drawTooltip(graphics, font, hovered.spec.tooltip, (int) mouse[0], (int) mouse[1]);
        }
    }

    private static void drawTooltip(GuiGraphicsExtractor graphics, Font font, Component text, int mouseX, int mouseY) {
        int maxWidth = Math.min(graphics.guiWidth() / 2, TOOLTIP_MAX_WIDTH);
        var lines = font.split(text, maxWidth);
        int width = 0;
        for (var line : lines) width = Math.max(width, font.width(line));
        int height = lines.size() * font.lineHeight;
        int left = Math.max(TOOLTIP_SCREEN_MARGIN,
            Math.min(mouseX + TOOLTIP_CURSOR_OFFSET_X, graphics.guiWidth() - width - TOOLTIP_CURSOR_OFFSET_X));
        int top = Math.max(TOOLTIP_SCREEN_MARGIN, mouseY - height - TOOLTIP_CURSOR_OFFSET_Y);
        graphics.fill(left - TOOLTIP_BORDER, top - TOOLTIP_BORDER, left + width + TOOLTIP_BORDER, top + height + TOOLTIP_BORDER,
            COLOR_TOOLTIP_BACKGROUND);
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
            toggle(font, tr("easy_break", onOff(config.easyBreak)), "easy_break.desc", () -> config.easyBreak = !config.easyBreak),
            toggle(font, tr("easy_place", onOff(config.easyPlace)), "easy_place.desc", () -> config.easyPlace = !config.easyPlace),
            toggle(font, tr("view", config.showAllSlots ? tr("all_slots") : tr("slot_name", slot)), "view.desc",
                () -> config.showAllSlots = !config.showAllSlots));
        Kind slotArrowKind = linked ? Kind.DISABLED : Kind.CLICKABLE;
        List<Spec> slots = List.of(
            new Spec(Component.literal("<"), arrowWidth, tr(linked ? "slot_linked" : "slot_previous"), slotArrowKind, false, () -> stepSlot(mc, -1)),
            new Spec(tr("slot", slot), slotLabelWidth, tr("slot_label"), Kind.LABEL, false, () -> {}),
            new Spec(Component.literal(">"), arrowWidth, tr(linked ? "slot_linked" : "slot_next"), slotArrowKind, false, () -> stepSlot(mc, 1)));
        Component layerLabel = LayerView.enabled()
            ? tr("layer_on", LayerView.currentY(), LayerView.position(), LayerView.levelCount())
            : tr("layer_off");
        Kind layerStepKind = LayerView.enabled() ? Kind.CLICKABLE : Kind.DISABLED;
        List<Spec> layers = List.of(
            new Spec(layerLabel, font.width(layerLabel) + PADDING, tr("layer.desc"), Kind.CLICKABLE, false, LayerView::toggle),
            new Spec(Component.literal("<"), arrowWidth, tr("layer_down"), layerStepKind, false, () -> LayerView.step(-1)),
            new Spec(Component.literal(">"), arrowWidth, tr("layer_up"), layerStepKind, false, () -> LayerView.step(1)));

        int opacityPercent = (int) Math.round(Config.INSTANCE.ghostOpacity * 100.0 / Config.MAX_GHOST_OPACITY);
        List<Spec> opacity = List.of(
            new Spec(tr("opacity", opacityPercent), SLIDER_WIDTH, tr("opacity.desc"), Kind.SLIDER, true, () -> {}));

        List<Button> buttons = new ArrayList<>();
        int rowTop = guiHeight - ABOVE_HOTBAR;
        int rowStep = BUTTON_HEIGHT + ROW_GAP;
        addRow(buttons, guiWidth, rowTop - 2 * rowStep, List.of(opacity));
        addRow(buttons, guiWidth, rowTop - rowStep, List.of(layers));
        addRow(buttons, guiWidth, rowTop, List.of(settings, slots));
        return buttons;
    }

    /** A button that flips one config value; add a setting to the bar with one call to this. */
    private static Spec toggle(Font font, Component label, String tooltipKey, Runnable flip) {
        return new Spec(label, font.width(label) + PADDING, tr(tooltipKey), Kind.CLICKABLE, true, flip);
    }

    /** Moves the active slot one step, wrapping past either end. */
    static void stepSlot(Minecraft mc, int direction) {
        GhostLayer.switchSlot(mc, (GhostLayer.slot() - 1 + direction + GhostLayer.MAX_SLOT) % GhostLayer.MAX_SLOT + 1);
    }

    /** Centers the groups as one row, with a wider gap between groups than between buttons. */
    private static void addRow(List<Button> into, int guiWidth, int top, List<List<Spec>> groups) {
        int rowWidth = GROUP_GAP * (groups.size() - 1);
        for (List<Spec> group : groups) {
            for (Spec spec : group) rowWidth += spec.width();
            rowWidth += SPACING * (group.size() - 1);
        }
        int nextX = (guiWidth - rowWidth) / 2;
        for (List<Spec> group : groups) {
            for (Spec spec : group) {
                into.add(new Button(spec, nextX, top));
                nextX += spec.width() + SPACING;
            }
            nextX += GROUP_GAP - SPACING;
        }
    }
}
