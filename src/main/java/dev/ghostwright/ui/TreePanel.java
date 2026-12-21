package dev.ghostwright.ui;

import dev.ghostwright.GhostMode;
import dev.ghostwright.Materials;
import dev.ghostwright.TreePlacer;
import dev.ghostwright.config.Config;
import dev.ghostwright.render.TreePreview;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Ghost-mode counterpart of {@link QuickSettingsBar}: while the quick-settings key is held it lists trees and mushrooms
 * at the bottom-left, with the armed one's parameters beside it. Like the bar it is a HUD element; the cursor is freed
 * once on press and grabbed once on release.
 */
public final class TreePanel {
    private TreePanel() {}

    private static final int ROW_HEIGHT = 14;
    private static final int ROW_GAP = 2;
    private static final int MARGIN = 4;
    private static final int COLUMN_GAP = 6;
    private static final int FEATURE_WIDTH = 120;
    private static final int PARAM_LABEL_WIDTH = 170;
    private static final int STEP_WIDTH = 16;
    private static final int FEATURE_ROWS = 13;
    private static final int PARAM_ROWS = 11;
    private static final int HEADER_ROWS = 1;
    private static final int PARAM_WIDTH = PARAM_LABEL_WIDTH + 2 * (STEP_WIDTH + ROW_GAP);
    private static final int PREVIEW_MAX_SIZE = 180;
    private static final int PREVIEW_MIN_SIZE = 60;
    private static final int COLOR_BUTTON = 0xA0000000;
    private static final int COLOR_HOVER = 0xC0505070;
    private static final int COLOR_ARMED = 0xA0407050;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_TEXT_DISABLED = 0xFF808080;
    /** Vanilla draws button text one pixel low of true centre. */
    private static final int TEXT_BASELINE_NUDGE = 1;
    private static final int TEXT_PADDING = 4;

    /** A label draws like a button but takes no clicks; a disabled button also has gray text. */
    private enum Kind { CLICKABLE, SELECTED, LABEL, DISABLED }

    private record Cell(String text, int x, int y, int width, Kind kind, Runnable action) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + ROW_HEIGHT;
        }
    }

    private static boolean active;
    private static int featureScroll;
    private static int paramScroll;
    /** Trackpads scroll in fractions of a row; the remainder waits here. */
    private static double scrollRemainder;

    public static boolean active() {
        return active;
    }

    public static void init() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ghostwright", "tree_panel"), (graphics, tickCounter) -> draw(graphics));
    }

    /** Wanted in ghost mode with the quick-settings key held, except on Axiom's builder-tool slot where its alt menu owns the key. */
    public static boolean wanted() {
        return GhostMode.active() && !QuickSettingsBar.onAxiomToolSlot() && QuickSettingsBar.keyHeld();
    }

    /** Frees the cursor on the press edge and grabs it on the release edge; never per tick, which would make the screen blink. */
    public static void tick(Minecraft mc) {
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
        Cell hovered = hoveredCell(mc, layout(mc));
        if (hovered != null && (hovered.kind == Kind.CLICKABLE || hovered.kind == Kind.SELECTED)) hovered.action.run();
    }

    /** @return true when the cursor is over one of the lists, whose rows this scrolls. */
    public static boolean scroll(double amount) {
        if (Config.INSTANCE.treesCollapsed) return false;
        Minecraft mc = Minecraft.getInstance();
        int bottom = mc.getWindow().getGuiScaledHeight() - MARGIN;
        double mouseX = mc.mouseHandler.getScaledXPos(mc.getWindow()) - left(mc);
        double mouseY = mc.mouseHandler.getScaledYPos(mc.getWindow());
        boolean overFeatures = mouseX >= 0 && mouseX < FEATURE_WIDTH && mouseY >= featureTop(mc) && mouseY < bottom;
        double paramX = mouseX - FEATURE_WIDTH - COLUMN_GAP;
        boolean overParams = TreePlacer.armed() && paramX >= 0 && paramX < PARAM_WIDTH && mouseY >= paramTop(mc) && mouseY < bottom;
        if (!overFeatures && !overParams) return false;
        scrollRemainder += amount;
        int scrolledRows = (int) scrollRemainder;
        scrollRemainder -= scrolledRows;
        if (overFeatures) featureScroll -= scrolledRows; // the columns clamp it
        else paramScroll -= scrolledRows;
        return true;
    }

    private static Cell hoveredCell(Minecraft mc, List<Cell> cells) {
        double mouseX = mc.mouseHandler.getScaledXPos(mc.getWindow());
        double mouseY = mc.mouseHandler.getScaledYPos(mc.getWindow());
        for (Cell cell : cells) if (cell.contains(mouseX, mouseY)) return cell;
        return null;
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        Minecraft mc = Minecraft.getInstance();
        Font font = mc.font;
        if (!active) {
            if (GhostMode.active() && mc.player != null && TreePlacer.holdingSapling(mc.player))
                graphics.text(font, Component.translatable("ghostwright.tree.placing", TreePlacer.displayName(TreePlacer.armedId())),
                    MARGIN, graphics.guiHeight() - MARGIN - font.lineHeight, COLOR_TEXT);
            return;
        }
        List<Cell> cells = layout(mc);
        Cell hovered = hoveredCell(mc, cells);
        if (TreePlacer.armed() && !Config.INSTANCE.treesCollapsed) drawPreview(graphics, mc);
        for (Cell cell : cells) {
            int color = cell.kind == Kind.SELECTED ? COLOR_ARMED : cell == hovered && cell.kind == Kind.CLICKABLE ? COLOR_HOVER : COLOR_BUTTON;
            graphics.fill(cell.x, cell.y, cell.x + cell.width, cell.y + ROW_HEIGHT, color);
            String text = font.plainSubstrByWidth(cell.text, cell.width - 2 * TEXT_PADDING, true);
            int textX = cell.x + (cell.width - font.width(text)) / 2;
            graphics.text(font, text, textX, cell.y + (ROW_HEIGHT - font.lineHeight) / 2 + TEXT_BASELINE_NUDGE,
                cell.kind == Kind.DISABLED ? COLOR_TEXT_DISABLED : COLOR_TEXT);
        }
    }

    /** Beside the parameters, or above them when the screen is too narrow; left out when neither fits. */
    private static void drawPreview(GuiGraphicsExtractor graphics, Minecraft mc) {
        int paramLeft = left(mc) + FEATURE_WIDTH + COLUMN_GAP;
        int besideLeft = paramLeft + PARAM_WIDTH + COLUMN_GAP;
        int besideSize = Math.min(PREVIEW_MAX_SIZE, graphics.guiWidth() - MARGIN - besideLeft);
        int aboveSize = Math.min(Math.min(PREVIEW_MAX_SIZE, PARAM_WIDTH), paramTop(mc) - COLUMN_GAP - MARGIN);
        boolean beside = besideSize >= aboveSize;
        int size = beside ? besideSize : aboveSize;
        if (size < PREVIEW_MIN_SIZE) return;
        int previewLeft = beside ? besideLeft : paramLeft;
        int previewTop = beside ? graphics.guiHeight() - MARGIN - size : paramTop(mc) - COLUMN_GAP - size;
        graphics.fill(previewLeft, previewTop, previewLeft + size, previewTop + size, COLOR_BUTTON);
        if (!TreePlacer.preview().isEmpty()) {
            TreePreview.draw(graphics, TreePlacer.preview(), previewLeft, previewTop, size);
            return;
        }
        String blocked = mc.font.plainSubstrByWidth(Component.translatable("ghostwright.tree.no_preview").getString(), size - 2 * TEXT_PADDING, true);
        graphics.text(mc.font, blocked, previewLeft + (size - mc.font.width(blocked)) / 2, previewTop + (size - mc.font.lineHeight) / 2, COLOR_TEXT);
    }

    private static int featureTop(Minecraft mc) {
        return columnTop(mc, FEATURE_ROWS + 1);
    }

    private static int paramTop(Minecraft mc) {
        return columnTop(mc, PARAM_ROWS + 2);
    }

    private static int columnTop(Minecraft mc, int columnRows) {
        return mc.getWindow().getGuiScaledHeight() - MARGIN - HEADER_ROWS * ROW_HEIGHT - columnRows * (ROW_HEIGHT + ROW_GAP);
    }

    /** The screen's left edge, or beside the materials list when the two would overlap. */
    private static int left(Minecraft mc) {
        int top = Config.INSTANCE.treesCollapsed ? columnTop(mc, 0) : featureTop(mc);
        boolean overlaps = Materials.showing() && Materials.bottomEdge(mc.font) > top;
        return overlaps ? Materials.rightEdge(mc.font) + COLUMN_GAP : MARGIN;
    }

    /** The one place the panel's cells and their positions are defined; drawing and clicking both read it. */
    private static List<Cell> layout(Minecraft mc) {
        List<Cell> cells = new ArrayList<>();
        int bottom = mc.getWindow().getGuiScaledHeight() - MARGIN;
        int left = left(mc);
        // The header stays at the bottom in both states, so clicking it again undoes the toggle.
        boolean collapsed = Config.INSTANCE.treesCollapsed;
        Component header = Component.translatable(collapsed ? "ghostwright.panel.expand" : "ghostwright.panel.collapse",
            Component.translatable("ghostwright.tree.title"));
        cells.add(new Cell(header.getString(), left, bottom - ROW_HEIGHT, FEATURE_WIDTH, Kind.CLICKABLE, TreePanel::toggleCollapsed));
        if (collapsed) return cells;
        addFeatureColumn(cells, left, featureTop(mc));
        if (TreePlacer.armed()) addParamColumn(cells, left + FEATURE_WIDTH + COLUMN_GAP, paramTop(mc));
        return cells;
    }

    private static void toggleCollapsed() {
        Config.INSTANCE.treesCollapsed = !Config.INSTANCE.treesCollapsed;
        Config.save();
    }

    private static void addFeatureColumn(List<Cell> cells, int left, int top) {
        List<String> ids = TreePlacer.FEATURE_IDS;
        featureScroll = Math.clamp(featureScroll, 0, lastScroll(ids.size(), FEATURE_ROWS));
        for (int row = 0; row < FEATURE_ROWS; row++) {
            int index = featureScroll + row;
            if (index >= ids.size()) break;
            String id = ids.get(index);
            Kind kind = id.equals(TreePlacer.armedId()) ? Kind.SELECTED : Kind.CLICKABLE;
            cells.add(new Cell(TreePlacer.displayName(id), left, rowY(top, row), FEATURE_WIDTH, kind, () -> TreePlacer.toggle(id)));
        }
        if (ids.size() > FEATURE_ROWS) addPager(cells, left, rowY(top, FEATURE_ROWS), FEATURE_WIDTH, featureScroll, lastScroll(ids.size(), FEATURE_ROWS),
            () -> featureScroll -= FEATURE_ROWS, () -> featureScroll += FEATURE_ROWS);
    }

    private static void addParamColumn(List<Cell> cells, int left, int top) {
        List<TreePlacer.Param> params = TreePlacer.params();
        int width = PARAM_WIDTH;
        paramScroll = Math.clamp(paramScroll, 0, lastScroll(params.size(), PARAM_ROWS));
        int buttonWidth = (width - 2 * ROW_GAP) / 3;
        int resetLeft = left + 2 * (buttonWidth + ROW_GAP);
        cells.add(new Cell(Component.translatable("ghostwright.tree.reroll").getString(), left, top, buttonWidth, Kind.CLICKABLE, TreePlacer::reroll));
        cells.add(new Cell(Component.translatable("ghostwright.tree.randomize").getString(), left + buttonWidth + ROW_GAP, top, buttonWidth, Kind.CLICKABLE, TreePlacer::randomize));
        cells.add(new Cell(Component.translatable("ghostwright.tree.reset").getString(), resetLeft, top, left + width - resetLeft, Kind.CLICKABLE, () -> {
            TreePlacer.reset();
            paramScroll = 0;
        }));
        for (int row = 0; row < PARAM_ROWS; row++) {
            int index = paramScroll + row;
            if (index >= params.size()) break;
            TreePlacer.Param param = params.get(index);
            int y = rowY(top, row + 1);
            if (param.isBoolean()) {
                cells.add(new Cell(paramText(param, width), left, y, width, Kind.CLICKABLE, () -> TreePlacer.step(param, 0)));
                continue;
            }
            cells.add(new Cell(paramText(param, PARAM_LABEL_WIDTH), left, y, PARAM_LABEL_WIDTH, Kind.LABEL, () -> {}));
            cells.add(new Cell("<", left + PARAM_LABEL_WIDTH + ROW_GAP, y, STEP_WIDTH, enabledIf(TreePlacer.canStep(param, -1)), () -> TreePlacer.step(param, -1)));
            cells.add(new Cell(">", left + PARAM_LABEL_WIDTH + STEP_WIDTH + 2 * ROW_GAP, y, STEP_WIDTH, enabledIf(TreePlacer.canStep(param, 1)), () -> TreePlacer.step(param, 1)));
        }
        if (params.size() > PARAM_ROWS) addPager(cells, left, rowY(top, PARAM_ROWS + 1), width, paramScroll, lastScroll(params.size(), PARAM_ROWS),
            () -> paramScroll -= PARAM_ROWS, () -> paramScroll += PARAM_ROWS);
    }

    /** Shortens the name, never the value, when the row is too narrow. */
    private static String paramText(TreePlacer.Param param, int cellWidth) {
        Font font = Minecraft.getInstance().font;
        String value = ": " + param.displayValue();
        String name = param.label();
        int room = cellWidth - 2 * TEXT_PADDING - font.width(value);
        if (font.width(name) > room) name = font.plainSubstrByWidth(name, room - font.width("…")) + "…";
        return name + value;
    }

    private static void addPager(List<Cell> cells, int left, int y, int width, int scroll, int lastScroll, Runnable previous, Runnable next) {
        int halfWidth = (width - ROW_GAP) / 2;
        cells.add(new Cell("^", left, y, halfWidth, enabledIf(scroll > 0), previous));
        cells.add(new Cell("v", left + halfWidth + ROW_GAP, y, halfWidth, enabledIf(scroll < lastScroll), next));
    }

    private static Kind enabledIf(boolean enabled) {
        return enabled ? Kind.CLICKABLE : Kind.DISABLED;
    }

    private static int rowY(int top, int row) {
        return top + row * (ROW_HEIGHT + ROW_GAP);
    }

    private static int lastScroll(int itemCount, int visibleRows) {
        return Math.max(0, itemCount - visibleRows);
    }
}
