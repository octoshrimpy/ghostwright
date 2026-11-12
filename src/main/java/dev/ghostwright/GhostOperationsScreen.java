package dev.ghostwright;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

/** Ghost-session history and undoable restoration of nearby draft changes. */
public final class GhostOperationsScreen extends Screen {
    private static int lastRadius = 8;
    private static final int GRAY = 0xFFAAAAAA;
    private static final int[] MINUTES = {5, 10, 15, 30, 60};
    private static int lastMinutes;
    private static boolean historyOpen;
    private final ClientLevel level;
    private final Vec3 center;
    private final ArrayList<String> rowLabels = new ArrayList<>();
    private List<GhostOperations.Recent> recent = List.of();
    private int cells;
    private int radius = lastRadius;
    private int page, rows, left, panelWidth, historyPosition, nearby, historyY, pagerY;
    private boolean showHistory, showPager;
    private int slotHeaderY, historyHeaderY, recentHeaderY, areaHeaderY, selHeaderY;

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
        cells = 0;
        for (var section : GhostLayer.bySection.values()) cells += section.size();
        historyPosition = GhostOperations.position();
        panelWidth = Math.min(440, width - 24);
        left = (width - panelWidth) / 2;
        int half = (panelWidth - 4) / 2, third = (panelWidth - 8) / 3, quarter = (panelWidth - 12) / 4;
        boolean linked = !Session.ALL.isEmpty();
        int slot = GhostLayer.slot();

        // slot: switch with the arrows, delete everything in it from the middle
        slotHeaderY = 20;
        int slotRowY = slotHeaderY + 12;
        for (int direction : new int[] {-1, 1}) {
            Button arrow = button(Component.literal(direction < 0 ? "<" : ">"), direction < 0 ? left : left + panelWidth - 20, slotRowY, 20, () -> {
                GhostLayer.switchSlot(minecraft, (slot - 1 + direction + GhostLayer.MAX_SLOT) % GhostLayer.MAX_SLOT + 1);
                rebuildWidgets();
            });
            arrow.active = !linked;
            if (linked) arrow.setTooltip(Tooltip.create(tr("slot.linked")));
        }
        Button deleteSlot = button(tr("delete_slot", slot), left + 24, slotRowY, panelWidth - 48, () -> confirm(
            tr("delete_slot.confirm", slot), tr("delete_slot.confirm.desc", cells),
            () -> done(tr("delete_slot.done", GhostLayer.discardSlot(level, minecraft.player.blockPosition()), slot))));
        deleteSlot.active = cells > 0;

        // history: undo/redo, the Axiom editor, and the edit list, which starts folded because it is rarely needed
        historyHeaderY = slotRowY + 26;
        int controlsY = historyHeaderY + 12;
        button(tr("undo"), left, controlsY, quarter, () -> { GhostOperations.undo(); rebuildWidgets(); }).active = GhostOperations.canUndo();
        button(tr("redo"), left + quarter + 4, controlsY, quarter, () -> { GhostOperations.redo(); rebuildWidgets(); }).active = GhostOperations.canRedo();
        button(tr("editor"), left + 2 * (quarter + 4), controlsY, quarter, () -> {
            if (valid()) {
                minecraft.setScreenAndShow(null);
                GhostOperations.openEditor();
            }
        }).active = GhostOperations.AXIOM;
        button(tr(historyOpen ? "history.hide" : "history.show"), left + 3 * (quarter + 4), controlsY, panelWidth - 3 * (quarter + 4),
            () -> { historyOpen = !historyOpen; rebuildWidgets(); });
        controlsY += 24;
        if (GhostOperations.canConvert()) {
            button(tr("convert"), left, controlsY, panelWidth, () -> { GhostOperations.convert(); rebuildWidgets(); })
                .setTooltip(Tooltip.create(tr("convert.desc")));
            controlsY += 24;
        }

        // selection, area and recent sections stack below; with history open they pin to the bottom and history fills the gap
        int stackHeight = 160, bottomSelHeaderY = height - 28 - stackHeight;
        selHeaderY = historyOpen ? bottomSelHeaderY : Math.min(controlsY + 2, bottomSelHeaderY);
        int selButtons1Y = selHeaderY + 12, selButtons2Y = selButtons1Y + 24;
        areaHeaderY = selButtons2Y + 26;
        int sliderY = areaHeaderY + 12, areaButtonsY = sliderY + 24;
        recentHeaderY = areaButtonsY + 26;
        int recentY = recentHeaderY + 12, footerY = recentY + 24;

        historyY = controlsY + 2;
        int avail = selHeaderY - 6 - historyY;
        rows = historyOpen ? avail / 24 : 0;
        showPager = historyOpen && recent.size() > rows;
        if (showPager) rows = (avail - 24) / 24;
        showHistory = rows >= 1;
        if (showHistory) {
            page = Math.clamp(page, 0, (recent.size() - 1) / rows);
            int end = Math.min(recent.size(), (page + 1) * rows);
            rowLabels.clear();
            for (int index = page * rows; index < end; index++) {
                GhostOperations.Recent operation = recent.get(index);
                rowLabels.add(font.plainSubstrByWidth((operation.index() + 1) + ". " + operation.description(), panelWidth - 198));
                int rowY = historyY + (index - page * rows) * 24;
                boolean applied = operation.index() <= historyPosition;
                Button edit = button(tr("edit"), left + panelWidth - 190, rowY, 64, () -> {
                    if (valid() && find(operation) != null) {
                        minecraft.setScreenAndShow(null);
                        GhostOperations.edit(operation);
                    }
                });
                edit.active = applied && GhostOperations.canEdit(operation);
                edit.setTooltip(Tooltip.create(tr("edit.desc", operation.description())));
                button(tr("undo_from"), left + panelWidth - 122, rowY, 122,
                    () -> confirm(tr("undo_from.confirm"), tr("undo_from.confirm.desc", operation.description()),
                        () -> {
                            GhostOperations.Recent current = find(operation);
                            if (current != null) {
                                GhostOperations.undoFrom(current.index());
                                rebuildWidgets();
                            }
                        })).active = applied;
            }
            if (showPager) {
                pagerY = historyY + rows * 24;
                button(Component.literal("<"), left, pagerY, 30, () -> { page--; rebuildWidgets(); }).active = page > 0;
                button(Component.literal(">"), left + panelWidth - 30, pagerY, 30, () -> { page++; rebuildWidgets(); }).active = end < recent.size();
            }
        }

        // selection
        boolean box = GhostSelection.hasBox(), picked = GhostSelection.size() > 0;
        Button add = button(tr("select"), left, selButtons1Y, half, () -> done(tr("selected", GhostSelection.box(true))));
        add.active = box;
        if (!box) add.setTooltip(Tooltip.create(tr("no_corners")));
        Button remove = button(tr("deselect"), left + half + 4, selButtons1Y, half, () -> done(tr("deselected", GhostSelection.box(false))));
        remove.active = box && picked;
        if (!remove.active) remove.setTooltip(Tooltip.create(tr(box ? "nothing_selected" : "no_corners")));
        button(tr("clear"), left, selButtons2Y, third, () -> { GhostSelection.clear(); rebuildWidgets(); }).active = GhostSelection.any();
        Button trim = button(tr("trim"), left + third + 4, selButtons2Y, third, () -> done(tr("trimmed", GhostSelection.trim(minecraft))));
        trim.active = picked;
        trim.setTooltip(Tooltip.create(tr("trim.desc")));
        boolean book = minecraft.player != null && GhostMode.realBookSlot(minecraft.player) >= 0;
        Button write = button(tr("write"), left + 2 * (third + 4), selButtons2Y, panelWidth - 2 * (third + 4), () -> done(GhostBook.exportSelection(minecraft)));
        write.active = book;
        write.setTooltip(Tooltip.create(book ? tr(picked ? "write.selected" : "write.all") : tr("no_book")));

        // area
        addRenderableWidget(new RadiusSlider(left, sliderY, panelWidth));
        nearby = GhostLayer.nearbyCount(center, radius);
        Button discard = button(tr("discard"), left, areaButtonsY, half, () -> confirm(
            tr("discard.confirm"), tr("discard.confirm.desc", radius, nearby), () -> {
                int count = GhostLayer.discardNearby(level, center, radius);
                if (minecraft.player != null) minecraft.player.sendOverlayMessage(tr("discard.done", count));
                rebuildWidgets();
            }));
        discard.active = nearby > 0;
        if (nearby == 0) discard.setTooltip(Tooltip.create(tr("none.range")));
        Button moveRange = button(tr("move"), left + half + 4, areaButtonsY, half, () -> chooseSlot(to -> {
            int moved = GhostLayer.moveToSlot(minecraft, to, GhostLayer.nearbyChanges(center, radius));
            minecraft.player.sendOverlayMessage(tr("move.done", moved, to));
        }));
        moveRange.active = nearby > 0 && !linked;
        moveRange.setTooltip(Tooltip.create(linked ? tr("linked") : nearby == 0 ? tr("none.range") : tr("move_range.desc")));

        // recent
        int minutes = MINUTES[lastMinutes];
        long since = System.currentTimeMillis() - minutes * 60_000L;
        button(tr("minutes", minutes), left, recentY, half, () -> {
            lastMinutes = (lastMinutes + 1) % MINUTES.length;
            rebuildWidgets();
        });
        boolean any = !GhostLayer.changedSince(since).isEmpty();
        Button moveRecent = button(tr("move"), left + half + 4, recentY, half, () -> chooseSlot(to -> {
            int moved = GhostLayer.moveToSlot(minecraft, to, GhostLayer.changedSince(since));
            GhostLayer.switchSlot(minecraft, to); // "...and going forward": new edits land in the target slot too
            minecraft.player.sendOverlayMessage(tr("move.done", moved, to));
        }));
        moveRecent.active = any && !linked;
        moveRecent.setTooltip(Tooltip.create(linked ? tr("linked") : !any ? tr("none.recent") : tr("move_recent.desc")));

        button(tr("coop"), left, footerY, half, () -> minecraft.setScreenAndShow(new CoopScreen(this)));
        button(Component.translatable("gui.done"), left + half + 4, footerY, half, this::onClose);
    }

    private void done(Component message) {
        if (minecraft.player != null) minecraft.player.sendOverlayMessage(message);
        rebuildWidgets();
    }

    /** Slot picker; the current slot is disabled. Returns to this screen, then runs the action. */
    private void chooseSlot(IntConsumer action) {
        Screen back = this;
        minecraft.setScreenAndShow(new Screen(tr("move.pick")) {
            @Override protected void init() {
                int cols = 5, buttonWidth = 36, firstColumnX = (width - cols * (buttonWidth + 4) + 4) / 2;
                for (int slotNumber = 1; slotNumber <= GhostLayer.MAX_SLOT; slotNumber++) {
                    int to = slotNumber;
                    addRenderableWidget(Button.builder(Component.literal("" + slotNumber), button -> {
                        minecraft.setScreenAndShow(back);
                        if (valid()) action.accept(to);
                        ((GhostOperationsScreen) back).rebuildWidgets();
                    }).bounds(firstColumnX + (slotNumber - 1) % cols * (buttonWidth + 4), height / 2 - 12 + (slotNumber - 1) / cols * 24, buttonWidth, 20).build())
                        .active = slotNumber != GhostLayer.slot();
                }
                addRenderableWidget(Button.builder(Component.translatable("gui.cancel"),
                    button -> minecraft.setScreenAndShow(back)).bounds(width / 2 - 75, height / 2 + 40, 150, 20).build());
            }
            @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
                super.extractRenderState(graphics, mouseX, mouseY, partialTick);
                graphics.centeredText(font, title, width / 2, height / 2 - 28, 0xFFFFFFFF);
            }
            @Override public void onClose() { minecraft.setScreenAndShow(back); }
        });
    }

    private Button button(Component label, int buttonX, int buttonY, int buttonWidth, Runnable action) {
        return addRenderableWidget(Button.builder(label, ignored -> { if (valid()) action.run(); })
            .bounds(buttonX, buttonY, buttonWidth, 20).build());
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
        graphics.centeredText(font, title, width / 2, 6, 0xFFFFFFFF);
        graphics.text(font, tr("slot", GhostLayer.slot(), cells), left, slotHeaderY, GRAY);
        graphics.text(font, tr("history", recent.size()), left, historyHeaderY, GRAY);
        graphics.text(font, tr("recent"), left, recentHeaderY, GRAY);
        graphics.text(font, tr("area"), left, areaHeaderY, GRAY);
        graphics.text(font, tr("selection", GhostSelection.size()), left, selHeaderY, GRAY);
        if (!showHistory) return;
        if (recent.isEmpty()) graphics.text(font, tr("empty"), left, historyY + 2, GRAY);
        int end = Math.min(recent.size(), (page + 1) * rows);
        for (int index = page * rows; index < end; index++)
            graphics.text(font, rowLabels.get(index - page * rows), left, historyY + (index - page * rows) * 24 + 6,
                recent.get(index).index() <= historyPosition ? 0xFFFFFFFF : 0xFF999999);
        if (showPager) graphics.centeredText(font, tr("page", page + 1, (recent.size() + rows - 1) / rows),
            width / 2, pagerY + 6, GRAY);
    }

    private final class RadiusSlider extends AbstractSliderButton {
        RadiusSlider(int sliderX, int sliderY, int sliderWidth) {
            super(sliderX, sliderY, sliderWidth, 20, Component.empty(), (radius - 1) / 63.0);
            updateMessage();
            setTooltip(Tooltip.create(tr("radius.desc")));
        }

        @Override protected void updateMessage() { setMessage(tr("radius", radius, GhostLayer.nearbyCount(center, radius))); }
        @Override protected void applyValue() {
            radius = 1 + (int) Math.round(value * 63);
            lastRadius = radius;
            updateMessage();
        }
        // ponytail: buttons/tooltips refresh on release, not per drag step
        @Override public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            rebuildWidgets();
        }
    }
}
