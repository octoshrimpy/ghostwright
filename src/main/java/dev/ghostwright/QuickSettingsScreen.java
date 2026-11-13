package dev.ghostwright;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Transparent button bar above the hotbar, shown while the quick-settings key is held. */
public final class QuickSettingsScreen extends Screen {
    private static final int BUTTON_HEIGHT = 20;
    private static final int SPACING = 4;
    private static final int PADDING = 12;
    private static final int ABOVE_HOTBAR = 58;
    private int nextButtonX;

    public QuickSettingsScreen() {
        super(Component.empty());
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.quick." + key, args);
    }

    private static Component onOff(boolean enabled) {
        return tr(enabled ? "on" : "off");
    }

    @Override
    protected void init() {
        Config config = Config.INSTANCE;
        int slot = GhostLayer.slot();
        boolean linked = !Session.ALL.isEmpty();
        Component easyBreak = tr("easy_break", onOff(config.easyBreak));
        Component easyPlace = tr("easy_place", onOff(config.easyPlace));
        Component view = tr("view", config.showAllSlots ? tr("all_slots") : tr("slot_name", slot));
        Component slotLabel = tr("slot", slot);
        int slotLabelWidth = Math.max(font.width(tr("slot", GhostLayer.MAX_SLOT)), font.width(slotLabel)) + PADDING;
        int arrowWidth = font.width("<") + PADDING;
        int barWidth = buttonWidth(easyBreak) + buttonWidth(easyPlace) + buttonWidth(view) + arrowWidth * 2 + slotLabelWidth + SPACING * 5;
        nextButtonX = (width - barWidth) / 2;

        addBarButton(easyBreak, buttonWidth(easyBreak), "easy_break.desc", () -> {
            config.easyBreak = !config.easyBreak;
            Config.save();
        });
        addBarButton(easyPlace, buttonWidth(easyPlace), "easy_place.desc", () -> {
            config.easyPlace = !config.easyPlace;
            Config.save();
        });
        addBarButton(view, buttonWidth(view), "view.desc", () -> {
            config.showAllSlots = !config.showAllSlots;
            Config.save();
        });
        Button previous = addBarButton(Component.literal("<"), arrowWidth, "slot_previous", () -> switchSlot(-1));
        Button label = addBarButton(slotLabel, slotLabelWidth, "slot_label", () -> {});
        Button next = addBarButton(Component.literal(">"), arrowWidth, "slot_next", () -> switchSlot(1));
        label.active = false;
        if (linked) {
            previous.active = false;
            next.active = false;
        }
        if (linked) {
            previous.setTooltip(Tooltip.create(tr("slot_linked")));
            next.setTooltip(Tooltip.create(tr("slot_linked")));
        }
    }

    private int buttonWidth(Component label) {
        return font.width(label) + PADDING;
    }

    private Button addBarButton(Component label, int buttonWidth, String tooltipKey, Runnable action) {
        Button button = Button.builder(label, pressed -> {
            action.run();
            rebuildWidgets();
        }).bounds(nextButtonX, height - ABOVE_HOTBAR, buttonWidth, BUTTON_HEIGHT).tooltip(Tooltip.create(tr(tooltipKey))).build();
        nextButtonX += buttonWidth + SPACING;
        return addRenderableWidget(button);
    }

    private void switchSlot(int direction) {
        GhostLayer.switchSlot(minecraft, (GhostLayer.slot() - 1 + direction + GhostLayer.MAX_SLOT) % GhostLayer.MAX_SLOT + 1);
    }

    /** KeyMapping state is frozen while a screen is open, so ask the keyboard directly. */
    private boolean keyHeld() {
        InputConstants.Key boundKey = KeyMappingHelper.getBoundKeyOf(Ghostwright.quickSettings);
        return InputConstants.isKeyDown(boundKey.getValue());
    }

    @Override
    public void tick() {
        super.tick();
        if (!keyHeld() || minecraft.level == null || minecraft.player == null) onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {}

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (!keyHeld()) {
            onClose();
            return;
        }
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }
}
