package dev.ghostwright.ui;

import dev.ghostwright.GhostBook;
import dev.ghostwright.GhostEntities;
import dev.ghostwright.GhostSelection;
import dev.ghostwright.coop.CoopScreen;

import dev.ghostwright.GhostLayer;
import dev.ghostwright.GhostMode;
import dev.ghostwright.GhostOperations;
import dev.ghostwright.coop.Session;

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
    private static final int COLOR_HEADER = 0xFFAAAAAA;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_UNDONE_TEXT = 0xFF999999;

    private static final int WIDGET_HEIGHT = 20;
    private static final int ROW_PITCH = 24;
    private static final int SECTION_PITCH = 26;
    private static final int GAP = 4;
    private static final int HEADER_TO_CONTENT = 12;
    private static final int TITLE_Y = 6;
    private static final int FIRST_HEADER_Y = 20;
    private static final int PANEL_MAX_WIDTH = 440;
    private static final int PANEL_SIDE_MARGIN = 24;
    private static final int ARROW_WIDTH = 20;
    private static final int PAGER_BUTTON_WIDTH = 30;
    private static final int EDIT_BUTTON_WIDTH = 64;
    private static final int UNDO_FROM_BUTTON_WIDTH = 122;
    /** Width the row's buttons take from the right edge, so the description text stops before them. */
    private static final int EDIT_BUTTON_FROM_RIGHT = EDIT_BUTTON_WIDTH + GAP + UNDO_FROM_BUTTON_WIDTH;
    private static final int ROW_LABEL_RESERVED_WIDTH = EDIT_BUTTON_FROM_RIGHT + 8;
    /** Selection, area and recent sections plus the footer, from the selection header down. */
    private static final int BOTTOM_STACK_HEIGHT = 160;
    private static final int BOTTOM_MARGIN = 28;
    private static final int HISTORY_GAP = 6;
    private static final int LABEL_TEXT_NUDGE = 6;
    private static final int EMPTY_TEXT_NUDGE = 2;

    private static final int MIN_RADIUS = 1, MAX_RADIUS = 64;
    private static final int[] MINUTES = {5, 10, 15, 30, 60};
    private static final long MILLIS_PER_MINUTE = 60_000L;

    private static final int PICKER_COLUMNS = 5;
    private static final int PICKER_BUTTON_WIDTH = 36;
    private static final int PICKER_CANCEL_WIDTH = 150;
    private static final int PICKER_TOP_OFFSET = -12;
    private static final int PICKER_TITLE_OFFSET = -28;
    private static final int PICKER_CANCEL_OFFSET = 40;

    private static int lastRadius = 8;
    private static int lastMinutes;
    private static boolean historyOpen;
    private final ClientLevel level;
    private final Vec3 center;
    private final ArrayList<String> rowLabels = new ArrayList<>();
    private List<GhostOperations.Recent> recent = List.of();
    private int cells;
    private int radius = lastRadius;
    private int page, rows, left, panelWidth, historyPosition, nearby, historyY, pagerY;
    private int halfWidth, thirdWidth, quarterWidth;
    private boolean showHistory, showPager, linked;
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
        linked = !Session.ALL.isEmpty();
        panelWidth = Math.min(PANEL_MAX_WIDTH, width - PANEL_SIDE_MARGIN);
        left = (width - panelWidth) / 2;
        halfWidth = (panelWidth - GAP) / 2;
        thirdWidth = (panelWidth - 2 * GAP) / 3;
        quarterWidth = (panelWidth - 3 * GAP) / 4;

        slotHeaderY = FIRST_HEADER_Y;
        int slotRowY = slotHeaderY + HEADER_TO_CONTENT;
        addSlotRow(slotRowY);

        historyHeaderY = slotRowY + SECTION_PITCH;
        int controlsEndY = addHistoryControls(historyHeaderY + HEADER_TO_CONTENT);

        // selection, area and recent sections stack below; with history open they pin to the bottom and history fills the gap
        int bottomSelHeaderY = height - BOTTOM_MARGIN - BOTTOM_STACK_HEIGHT;
        selHeaderY = historyOpen ? bottomSelHeaderY : Math.min(controlsEndY + 2, bottomSelHeaderY);
        int selectionRow1Y = selHeaderY + HEADER_TO_CONTENT, selectionRow2Y = selectionRow1Y + ROW_PITCH;
        areaHeaderY = selectionRow2Y + SECTION_PITCH;
        int sliderY = areaHeaderY + HEADER_TO_CONTENT, areaButtonsY = sliderY + ROW_PITCH;
        recentHeaderY = areaButtonsY + SECTION_PITCH;
        int recentY = recentHeaderY + HEADER_TO_CONTENT, footerY = recentY + ROW_PITCH;

        historyY = controlsEndY + 2;
        addHistoryList();
        addSelectionButtons(selectionRow1Y, selectionRow2Y);
        addAreaButtons(sliderY, areaButtonsY);
        addRecentButtons(recentY);
        addFooter(footerY);
    }

    /** Switch slots with the arrows, delete everything in the slot from the middle. */
    private void addSlotRow(int rowY) {
        int slot = GhostLayer.slot();
        for (int direction : new int[] {-1, 1}) {
            Button arrow = button(Component.literal(direction < 0 ? "<" : ">"),
                direction < 0 ? left : left + panelWidth - ARROW_WIDTH, rowY, ARROW_WIDTH, () -> {
                    QuickSettingsBar.stepSlot(minecraft, direction);
                    rebuildWidgets();
                });
            arrow.active = !linked;
            if (linked) arrow.setTooltip(Tooltip.create(tr("slot.linked")));
        }
        Button deleteSlot = button(tr("delete_slot", slot), left + ARROW_WIDTH + GAP, rowY, panelWidth - 2 * (ARROW_WIDTH + GAP), () -> confirm(
            tr("delete_slot.confirm", slot), tr("delete_slot.confirm.desc", cells),
            () -> done(tr("delete_slot.done", GhostLayer.discardSlot(level, minecraft.player.blockPosition()), slot))));
        deleteSlot.active = cells > 0;
    }

    /**
     * Undo/redo, the Axiom editor and the history toggle; the edit list starts folded because it is rarely needed.
     * @return the y below the controls
     */
    private int addHistoryControls(int controlsY) {
        int columnPitch = quarterWidth + GAP;
        button(tr("undo"), left, controlsY, quarterWidth, () -> { GhostOperations.undo(); rebuildWidgets(); }).active = GhostOperations.canUndo();
        button(tr("redo"), left + columnPitch, controlsY, quarterWidth, () -> { GhostOperations.redo(); rebuildWidgets(); }).active = GhostOperations.canRedo();
        button(tr("editor"), left + 2 * columnPitch, controlsY, quarterWidth, () -> {
            if (valid()) {
                minecraft.setScreenAndShow(null);
                GhostOperations.openEditor();
            }
        }).active = GhostOperations.AXIOM;
        button(tr(historyOpen ? "history.hide" : "history.show"), left + 3 * columnPitch, controlsY, panelWidth - 3 * columnPitch,
            () -> { historyOpen = !historyOpen; rebuildWidgets(); });
        controlsY += ROW_PITCH;
        if (GhostOperations.canConvert()) {
            button(tr("convert"), left, controlsY, panelWidth, () -> { GhostOperations.convert(); rebuildWidgets(); })
                .setTooltip(Tooltip.create(tr("convert.desc")));
            controlsY += ROW_PITCH;
        }
        return controlsY;
    }

    /** The paged edit list between the history controls and the pinned bottom sections. */
    private void addHistoryList() {
        int available = selHeaderY - HISTORY_GAP - historyY;
        rows = historyOpen ? available / ROW_PITCH : 0;
        showPager = historyOpen && recent.size() > rows;
        if (showPager) rows = (available - ROW_PITCH) / ROW_PITCH;
        showHistory = rows >= 1;
        if (!showHistory) return;
        page = Math.clamp(page, 0, (recent.size() - 1) / rows);
        int end = Math.min(recent.size(), (page + 1) * rows);
        rowLabels.clear();
        for (int index = page * rows; index < end; index++)
            addHistoryRow(recent.get(index), historyY + (index - page * rows) * ROW_PITCH);
        if (showPager) {
            pagerY = historyY + rows * ROW_PITCH;
            button(Component.literal("<"), left, pagerY, PAGER_BUTTON_WIDTH, () -> { page--; rebuildWidgets(); }).active = page > 0;
            button(Component.literal(">"), left + panelWidth - PAGER_BUTTON_WIDTH, pagerY, PAGER_BUTTON_WIDTH, () -> { page++; rebuildWidgets(); }).active = end < recent.size();
        }
    }

    private void addHistoryRow(GhostOperations.Recent operation, int rowY) {
        rowLabels.add(font.plainSubstrByWidth((operation.index() + 1) + ". " + operation.description(), panelWidth - ROW_LABEL_RESERVED_WIDTH));
        boolean applied = operation.index() <= historyPosition;
        Button edit = button(tr("edit"), left + panelWidth - EDIT_BUTTON_FROM_RIGHT, rowY, EDIT_BUTTON_WIDTH, () -> {
            if (valid() && find(operation) != null) {
                minecraft.setScreenAndShow(null);
                GhostOperations.edit(operation);
            }
        });
        edit.active = applied && GhostOperations.canEdit(operation);
        edit.setTooltip(Tooltip.create(tr("edit.desc", operation.description())));
        button(tr("undo_from"), left + panelWidth - UNDO_FROM_BUTTON_WIDTH, rowY, UNDO_FROM_BUTTON_WIDTH,
            () -> confirm(tr("undo_from.confirm"), tr("undo_from.confirm.desc", operation.description()),
                () -> {
                    GhostOperations.Recent current = find(operation);
                    if (current != null) {
                        GhostOperations.undoFrom(current.index());
                        rebuildWidgets();
                    }
                })).active = applied;
    }

    private void addSelectionButtons(int row1Y, int row2Y) {
        boolean box = GhostSelection.hasBox(), picked = GhostSelection.size() > 0;
        Button add = button(tr("select"), left, row1Y, halfWidth, () -> done(tr("selected", GhostSelection.box(true))));
        add.active = box;
        if (!box) add.setTooltip(Tooltip.create(tr("no_corners")));
        Button remove = button(tr("deselect"), left + halfWidth + GAP, row1Y, halfWidth, () -> done(tr("deselected", GhostSelection.box(false))));
        remove.active = box && picked;
        if (!remove.active) remove.setTooltip(Tooltip.create(tr(box ? "nothing_selected" : "no_corners")));
        button(tr("clear"), left, row2Y, thirdWidth, () -> { GhostSelection.clear(); rebuildWidgets(); }).active = GhostSelection.any();
        Button trim = button(tr("trim"), left + thirdWidth + GAP, row2Y, thirdWidth, () -> done(tr("trimmed", GhostSelection.trim(minecraft))));
        trim.active = picked;
        trim.setTooltip(Tooltip.create(tr("trim.desc")));
        boolean book = minecraft.player != null && GhostMode.realBookSlot(minecraft.player) >= 0;
        int writeX = left + 2 * (thirdWidth + GAP);
        Button write = button(tr("write"), writeX, row2Y, panelWidth - 2 * (thirdWidth + GAP), () -> done(GhostBook.exportSelection(minecraft)));
        write.active = book;
        write.setTooltip(Tooltip.create(book ? tr(picked ? "write.selected" : "write.all") : tr("no_book")));
    }

    private void addAreaButtons(int sliderY, int buttonsY) {
        addRenderableWidget(new RadiusSlider(left, sliderY, panelWidth));
        nearby = GhostLayer.nearbyCount(center, radius);
        Button discard = button(tr("discard"), left, buttonsY, halfWidth, () -> confirm(
            tr("discard.confirm"), tr("discard.confirm.desc", radius, nearby), () -> {
                int count = GhostLayer.discardNearby(level, center, radius);
                if (minecraft.player != null) minecraft.player.sendOverlayMessage(tr("discard.done", count));
                rebuildWidgets();
            }));
        discard.active = nearby > 0;
        if (nearby == 0) discard.setTooltip(Tooltip.create(tr("none.range")));
        Button moveRange = button(tr("move"), left + halfWidth + GAP, buttonsY, halfWidth, () -> chooseSlot(to -> {
            int moved = GhostLayer.moveToSlot(minecraft, to, GhostLayer.nearbyChanges(center, radius), GhostEntities.nearby(center, radius));
            minecraft.player.sendOverlayMessage(tr("move.done", moved, to));
        }));
        moveRange.active = nearby > 0 && !linked;
        moveRange.setTooltip(Tooltip.create(linked ? tr("linked") : nearby == 0 ? tr("none.range") : tr("move_range.desc")));
    }

    private void addRecentButtons(int rowY) {
        int minutes = MINUTES[lastMinutes];
        long since = System.currentTimeMillis() - minutes * MILLIS_PER_MINUTE;
        button(tr("minutes", minutes), left, rowY, halfWidth, () -> {
            lastMinutes = (lastMinutes + 1) % MINUTES.length;
            rebuildWidgets();
        });
        boolean any = !GhostLayer.changedSince(since).isEmpty() || !GhostEntities.since(since).isEmpty();
        Button moveRecent = button(tr("move"), left + halfWidth + GAP, rowY, halfWidth, () -> chooseSlot(to -> {
            int moved = GhostLayer.moveToSlot(minecraft, to, GhostLayer.changedSince(since), GhostEntities.since(since));
            GhostLayer.switchSlot(minecraft, to); // "...and going forward": new edits land in the target slot too
            minecraft.player.sendOverlayMessage(tr("move.done", moved, to));
        }));
        moveRecent.active = any && !linked;
        moveRecent.setTooltip(Tooltip.create(linked ? tr("linked") : !any ? tr("none.recent") : tr("move_recent.desc")));
    }

    private void addFooter(int footerY) {
        button(tr("coop"), left, footerY, thirdWidth, () -> minecraft.setScreenAndShow(new CoopScreen(this)));
        Button buildprint = button(tr("buildprint"), left + thirdWidth + GAP, footerY, thirdWidth, () -> chooseSlot(tr("buildprint.pick"), true, from -> {
            int sent = GhostLayer.sendSlotToBlueprint(minecraft, from);
            minecraft.player.sendOverlayMessage(sent < 0 ? tr("buildprint.failed", from) : tr("buildprint.done", sent, from));
        }));
        buildprint.active = GhostLayer.buildprintAvailable();
        buildprint.setTooltip(Tooltip.create(tr(buildprint.active ? "buildprint.desc" : "buildprint.missing")));
        button(Component.translatable("gui.done"), left + 2 * (thirdWidth + GAP), footerY, panelWidth - 2 * (thirdWidth + GAP), this::onClose);
    }

    private void done(Component message) {
        if (minecraft.player != null) minecraft.player.sendOverlayMessage(message);
        rebuildWidgets();
    }

    private static int pickerButtonX(int screenWidth, int slotNumber) {
        int firstColumnX = (screenWidth - PICKER_COLUMNS * (PICKER_BUTTON_WIDTH + GAP) + GAP) / 2;
        return firstColumnX + (slotNumber - 1) % PICKER_COLUMNS * (PICKER_BUTTON_WIDTH + GAP);
    }

    private static int pickerButtonY(int screenHeight, int slotNumber) {
        return screenHeight / 2 + PICKER_TOP_OFFSET + (slotNumber - 1) / PICKER_COLUMNS * ROW_PITCH;
    }

    /** Slot picker to move into; the current slot is disabled. Returns to this screen, then runs the action. */
    private void chooseSlot(IntConsumer action) {
        chooseSlot(tr("move.pick"), false, action);
    }

    private void chooseSlot(Component title, boolean allowCurrent, IntConsumer action) {
        Screen back = this;
        minecraft.setScreenAndShow(new Screen(title) {
            @Override protected void init() {
                for (int slotNumber = 1; slotNumber <= GhostLayer.MAX_SLOT; slotNumber++) {
                    int target = slotNumber;
                    addRenderableWidget(Button.builder(Component.literal(String.valueOf(slotNumber)), button -> {
                        minecraft.setScreenAndShow(back);
                        if (valid()) action.accept(target);
                        ((GhostOperationsScreen) back).rebuildWidgets();
                    }).bounds(pickerButtonX(width, slotNumber), pickerButtonY(height, slotNumber), PICKER_BUTTON_WIDTH, WIDGET_HEIGHT).build())
                        .active = allowCurrent || slotNumber != GhostLayer.slot();
                }
                addRenderableWidget(Button.builder(Component.translatable("gui.cancel"),
                    button -> minecraft.setScreenAndShow(back))
                    .bounds(width / 2 - PICKER_CANCEL_WIDTH / 2, height / 2 + PICKER_CANCEL_OFFSET, PICKER_CANCEL_WIDTH, WIDGET_HEIGHT).build());
            }
            @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
                super.extractRenderState(graphics, mouseX, mouseY, partialTick);
                graphics.centeredText(font, title, width / 2, height / 2 + PICKER_TITLE_OFFSET, COLOR_TEXT);
            }
            @Override public void onClose() { minecraft.setScreenAndShow(back); }
        });
    }

    private Button button(Component label, int buttonX, int buttonY, int buttonWidth, Runnable action) {
        return addRenderableWidget(Button.builder(label, ignored -> { if (valid()) action.run(); })
            .bounds(buttonX, buttonY, buttonWidth, WIDGET_HEIGHT).build());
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
        graphics.centeredText(font, title, width / 2, TITLE_Y, COLOR_TEXT);
        graphics.text(font, tr("slot", GhostLayer.slot(), cells), left, slotHeaderY, COLOR_HEADER);
        graphics.text(font, tr("history", recent.size()), left, historyHeaderY, COLOR_HEADER);
        graphics.text(font, tr("recent"), left, recentHeaderY, COLOR_HEADER);
        graphics.text(font, tr("area"), left, areaHeaderY, COLOR_HEADER);
        graphics.text(font, tr("selection", GhostSelection.size()), left, selHeaderY, COLOR_HEADER);
        if (!showHistory) return;
        if (recent.isEmpty()) graphics.text(font, tr("empty"), left, historyY + EMPTY_TEXT_NUDGE, COLOR_HEADER);
        int end = Math.min(recent.size(), (page + 1) * rows);
        for (int index = page * rows; index < end; index++)
            graphics.text(font, rowLabels.get(index - page * rows), left, historyY + (index - page * rows) * ROW_PITCH + LABEL_TEXT_NUDGE,
                recent.get(index).index() <= historyPosition ? COLOR_TEXT : COLOR_UNDONE_TEXT);
        if (showPager) graphics.centeredText(font, tr("page", page + 1, (recent.size() + rows - 1) / rows),
            width / 2, pagerY + LABEL_TEXT_NUDGE, COLOR_HEADER);
    }

    private final class RadiusSlider extends AbstractSliderButton {
        RadiusSlider(int sliderX, int sliderY, int sliderWidth) {
            super(sliderX, sliderY, sliderWidth, WIDGET_HEIGHT, Component.empty(), (radius - MIN_RADIUS) / (double) (MAX_RADIUS - MIN_RADIUS));
            updateMessage();
            setTooltip(Tooltip.create(tr("radius.desc")));
        }

        @Override protected void updateMessage() { setMessage(tr("radius", radius, GhostLayer.nearbyCount(center, radius))); }
        @Override protected void applyValue() {
            radius = MIN_RADIUS + (int) Math.round(value * (MAX_RADIUS - MIN_RADIUS));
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
