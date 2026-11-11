package dev.ghostwright;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

/** Ghost-session history and undoable restoration of nearby draft changes. */
public final class GhostOperationsScreen extends Screen {
    private static int lastRadius = 8;
    private final ClientLevel level;
    private final Vec3 center;
    private final ArrayList<String> rowLabels = new ArrayList<>();
    private List<GhostOperations.Recent> recent = List.of();
    private int radius = lastRadius;
    private int page, rows = 1, left, panelWidth, historyPosition, nearby;
    private Button discard;

    public GhostOperationsScreen() {
        super(tr("title"));
        Minecraft mc = Minecraft.getInstance();
        level = mc.level;
        center = mc.player == null ? Vec3.ZERO : mc.player.position();
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.operations." + key, args);
    }

    private boolean valid() {
        return GhostMode.active() && minecraft.level == level && minecraft.player != null;
    }

    @Override
    protected void init() {
        if (!valid()) return;
        recent = GhostOperations.recent();
        historyPosition = GhostOperations.position();
        rows = Math.max(1, Math.min(5, (height - 236) / 24));
        page = Math.clamp(page, 0, Math.max(0, (recent.size() - 1) / rows));
        panelWidth = Math.min(440, width - 24);
        left = (width - panelWidth) / 2;
        rowLabels.clear();
        int labelEnd = Math.min(recent.size(), (page + 1) * rows);
        for (int i = page * rows; i < labelEnd; i++) {
            GhostOperations.Recent operation = recent.get(i);
            rowLabels.add(font.plainSubstrByWidth((operation.index() + 1) + ". " + operation.description(),
                panelWidth - 198));
        }
        int topWidth = (panelWidth - 8) / 3;
        Button undo = button(tr("undo"), left, 34, topWidth, () -> {
            GhostOperations.undo();
            rebuildWidgets();
        });
        undo.active = GhostOperations.canUndo();
        Button redo = button(tr("redo"), left + topWidth + 4, 34, topWidth, () -> {
            GhostOperations.redo();
            rebuildWidgets();
        });
        redo.active = GhostOperations.canRedo();
        button(tr("editor"), left + 2 * (topWidth + 4), 34, topWidth, () -> {
            if (valid()) {
                minecraft.setScreenAndShow(null);
                GhostOperations.openEditor();
            }
        }).active = GhostOperations.AXIOM;

        Button convert = button(tr("convert"), left, 56, panelWidth, () -> {
            GhostOperations.convert();
            rebuildWidgets();
        });
        convert.active = GhostOperations.canConvert();
        convert.setTooltip(Tooltip.create(tr("convert.desc")));

        int end = Math.min(recent.size(), (page + 1) * rows);
        for (int i = page * rows; i < end; i++) {
            GhostOperations.Recent operation = recent.get(i);
            int y = 100 + (i - page * rows) * 24;
            boolean applied = operation.index() <= historyPosition;
            Button edit = button(tr("edit"), left + panelWidth - 190, y, 64, () -> {
                if (valid() && find(operation) != null) {
                    minecraft.setScreenAndShow(null);
                    GhostOperations.edit(operation);
                }
            });
            edit.active = applied && GhostOperations.canEdit(operation);
            edit.setTooltip(Tooltip.create(tr("edit.desc", operation.description())));
            Button undoFrom = button(tr("undo_from"), left + panelWidth - 122, y, 122,
                () -> confirm(tr("undo_from.confirm"), tr("undo_from.confirm.desc", operation.description()),
                    () -> {
                        GhostOperations.Recent current = find(operation);
                        if (current != null) {
                            GhostOperations.undoFrom(current.index());
                            rebuildWidgets();
                        }
                    }));
            undoFrom.active = applied;
        }
        int pageY = 100 + rows * 24 + 2;
        button(Component.literal("<"), left, pageY, 30, () -> { page--; rebuildWidgets(); }).active = page > 0;
        button(Component.literal(">"), left + panelWidth - 30, pageY, 30,
            () -> { page++; rebuildWidgets(); }).active = end < recent.size();

        addRenderableWidget(new RadiusSlider(left, height - 92, panelWidth));
        discard = button(tr("discard"), left, height - 66, panelWidth, () -> confirm(
            tr("discard.confirm"), tr("discard.confirm.desc", radius, nearby), () -> {
                int count = GhostLayer.discardNearby(level, center, radius);
                if (minecraft.player != null) minecraft.player.sendOverlayMessage(tr("discard.done", count));
                rebuildWidgets();
            }));
        updateNearby();
        button(tr("coop"), left, height - 28, Math.min(100, panelWidth / 2 - 80), () -> minecraft.setScreenAndShow(new CoopScreen(this)));
        button(Component.translatable("gui.done"), width / 2 - 75, height - 28, 150, this::onClose);
    }

    private Button button(Component label, int x, int y, int width, Runnable action) {
        return addRenderableWidget(Button.builder(label, ignored -> { if (valid()) action.run(); })
            .bounds(x, y, width, 20).build());
    }

    private void confirm(Component title, Component message, Runnable action) {
        minecraft.setScreenAndShow(new ConfirmScreen(accepted -> {
            if (accepted && valid()) action.run();
            minecraft.setScreenAndShow(valid() ? this : null);
        }, title, message));
    }

    private GhostOperations.Recent find(GhostOperations.Recent operation) {
        for (GhostOperations.Recent item : GhostOperations.recent())
            if (item.entry() == operation.entry()) return item;
        return null;
    }

    private void updateNearby() {
        nearby = GhostLayer.nearbyCount(center, radius);
        if (discard != null) discard.active = nearby > 0;
    }

    @Override
    public void tick() {
        if (!valid() && minecraft.gui.screen() == this) onClose();
        else if (valid() && GhostOperations.position() != historyPosition) rebuildWidgets();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        graphics.centeredText(font, title, width / 2, 14, 0xFFFFFFFF);
        graphics.text(font, tr("recent"), left, 82, 0xFFFFFFFF);
        int end = Math.min(recent.size(), (page + 1) * rows);
        for (int i = page * rows; i < end; i++) {
            String label = rowLabels.get(i - page * rows);
            graphics.text(font, label, left,
                106 + (i - page * rows) * 24, recent.get(i).index() <= historyPosition
                    ? 0xFFFFFFFF : 0xFF999999);
        }
        if (recent.isEmpty()) graphics.text(font, tr("empty"), left, 106, 0xFFAAAAAA);
        graphics.centeredText(font, tr("page", page + 1, Math.max(1, (recent.size() + rows - 1) / rows)),
            width / 2, 108 + rows * 24, 0xFFAAAAAA);
        graphics.centeredText(font, tr("nearby", nearby), width / 2, height - 108, 0xFFFFFFFF);
    }

    private final class RadiusSlider extends AbstractSliderButton {
        RadiusSlider(int x, int y, int width) {
            super(x, y, width, 20, Component.empty(), (radius - 1) / 63.0);
            updateMessage();
            setTooltip(Tooltip.create(tr("radius.desc")));
        }

        @Override protected void updateMessage() { setMessage(tr("radius", radius)); }
        @Override protected void applyValue() {
            radius = 1 + (int) Math.round(value * 63);
            lastRadius = radius;
            updateMessage();
            updateNearby();
        }
    }
}
