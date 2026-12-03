package dev.ghostwright;

import dev.ghostwright.config.Config;
import dev.ghostwright.render.LayerView;
import dev.ghostwright.ui.QuickSettingsBar;
import dev.ghostwright.ui.TreePanel;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongFunction;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Hold-to-show HUD list (the materials key, M by default) of the items the current ghost layer still needs, against the real inventory. */
public final class Materials {
    record Row(Item item, int need, int have) {}

    static KeyMapping key;
    private static List<Row> rows = List.of();
    private static int ticksUntilRescan;

    private static final int RESCAN_INTERVAL_TICKS = 10;
    private static final int HUD_LEFT = 6;
    private static final int HUD_TOP = 20;
    private static final int HUD_BOTTOM_MARGIN = 40;
    private static final int ROW_SPACING = 9;
    private static final int BACKGROUND_PADDING = 3;
    private static final int ICON_COLUMN_WIDTH = 20;
    /** Background extends this far past the widest label: the icon column minus the left padding, plus a margin. */
    private static final int BACKGROUND_RIGHT_EXTRA = 26;
    private static final int TEXT_DROP = 4;
    private static final int HEADER_HEIGHT = 14;
    private static final int HEADER_TEXT_DROP = 1;
    private static final int COLOR_HEADER_HOVER = 0xC0505070;
    private static final int COLOR_HEADER_TEXT = 0xFFFFFFFF;
    private static final int COLOR_BACKGROUND = 0xA0000000;
    private static final int COLOR_ENOUGH = 0xFF55FF55;
    private static final int COLOR_MISSING = 0xFFFF5555;
    private static final int COLOR_MORE = 0xFFAAAAAA;

    /** Items for ghost states that differ from the real block; air and item-less blocks are skipped. */
    static Object2IntMap<Item> needed(Iterable<? extends Long2ObjectMap<BlockState>> sections, LongFunction<BlockState> real) {
        Object2IntMap<Item> need = new Object2IntLinkedOpenHashMap<>();
        for (Long2ObjectMap<BlockState> cells : sections)
            for (var entry : cells.long2ObjectEntrySet()) {
                if (!LayerView.shows(entry.getLongKey())) continue;
                BlockState state = entry.getValue();
                Item item = state.getBlock().asItem();
                if (isSecondHalf(state)) continue;
                if (state.isAir() || item == Items.AIR || real.apply(entry.getLongKey()) == state) continue;
                need.mergeInt(item, 1, Integer::sum);
            }
        return need;
    }

    /** Doors, tall plants and beds are two blocks placed by one item; only the lower or foot block counts. */
    private static boolean isSecondHalf(BlockState state) {
        return state.getOptionalValue(BlockStateProperties.DOUBLE_BLOCK_HALF).orElse(DoubleBlockHalf.LOWER) == DoubleBlockHalf.UPPER
            || state.getOptionalValue(BlockStateProperties.BED_PART).orElse(BedPart.FOOT) == BedPart.HEAD;
    }

    /** Rows sorted by need descending. */
    static List<Row> rows(Object2IntMap<Item> need, ItemStack[] inventory) {
        ArrayList<Row> result = new ArrayList<>();
        for (var entry : need.object2IntEntrySet()) {
            int have = 0;
            for (ItemStack stack : inventory) if (stack.is(entry.getKey())) have += stack.getCount();
            result.add(new Row(entry.getKey(), entry.getIntValue(), have));
        }
        result.sort(Comparator.comparingInt(Row::need).reversed());
        return result;
    }

    static void init(KeyMapping materialsKey) {
        key = materialsKey;
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ghostwright", "materials"), (graphics, tickCounter) -> draw(graphics));
    }

    static void tick(Minecraft mc) {
        boolean ghostBlocksVisible = GhostMode.active() || Config.INSTANCE.showGhostBlocks;
        boolean shouldShow = mc.level != null && mc.player != null && key.isDown() && ghostBlocksVisible;
        if (!shouldShow) {
            rows = List.of();
            ticksUntilRescan = 0;
            return;
        }
        if (ticksUntilRescan-- > 0) return;
        ticksUntilRescan = RESCAN_INTERVAL_TICKS;
        // ponytail: rescans the whole layer every RESCAN_INTERVAL_TICKS ticks while the key is held; cache per layer change if huge layers stutter
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        rows = rows(needed(GhostLayer.bySection.values(), packed -> GhostLayer.realState(mc.level, cursor.set(packed), packed)),
            GhostMode.realInventory(mc.player));
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        if (rows.isEmpty()) return;
        Font font = Minecraft.getInstance().font;
        int rowHeight = font.lineHeight + ROW_SPACING;
        int rightEdge = rightEdge(font);
        graphics.fill(HUD_LEFT - BACKGROUND_PADDING, HUD_TOP - BACKGROUND_PADDING, rightEdge,
            HUD_TOP - BACKGROUND_PADDING + HEADER_HEIGHT, overHeader() ? COLOR_HEADER_HOVER : COLOR_BACKGROUND);
        graphics.text(font, header(), HUD_LEFT, HUD_TOP + HEADER_TEXT_DROP, COLOR_HEADER_TEXT);
        if (Config.INSTANCE.materialsCollapsed) return;
        int shown = shownRows(font);
        boolean hasMoreRow = shown < rows.size();
        int listTop = HUD_TOP + HEADER_HEIGHT;
        int rowY = listTop;
        graphics.fill(HUD_LEFT - BACKGROUND_PADDING, listTop - BACKGROUND_PADDING, rightEdge,
            listTop + (shown + (hasMoreRow ? 1 : 0)) * rowHeight, COLOR_BACKGROUND);
        for (int index = 0; index < shown; index++, rowY += rowHeight) {
            Row row = rows.get(index);
            graphics.item(row.item.getDefaultInstance(), HUD_LEFT, rowY);
            graphics.text(font, label(row), HUD_LEFT + ICON_COLUMN_WIDTH, rowY + TEXT_DROP, row.have >= row.need ? COLOR_ENOUGH : COLOR_MISSING);
        }
        if (hasMoreRow)
            graphics.text(font, Component.translatable("ghostwright.materials.more", rows.size() - shown),
                HUD_LEFT + ICON_COLUMN_WIDTH, rowY + TEXT_DROP, COLOR_MORE);
    }

    public static boolean showing() {
        return !rows.isEmpty();
    }

    /** Right edge of the list as drawn now, so other panels can sit beside it. */
    public static int rightEdge(Font font) {
        int width = font.width(header()) - ICON_COLUMN_WIDTH;
        if (!Config.INSTANCE.materialsCollapsed)
            for (int index = 0; index < shownRows(font); index++) width = Math.max(width, font.width(label(rows.get(index))));
        return HUD_LEFT + width + BACKGROUND_RIGHT_EXTRA;
    }

    /** Bottom edge of the list as drawn now. */
    public static int bottomEdge(Font font) {
        if (Config.INSTANCE.materialsCollapsed) return HUD_TOP - BACKGROUND_PADDING + HEADER_HEIGHT;
        int shown = shownRows(font);
        return HUD_TOP + HEADER_HEIGHT + (shown + (shown < rows.size() ? 1 : 0)) * (font.lineHeight + ROW_SPACING);
    }

    private static int shownRows(Font font) {
        int available = Minecraft.getInstance().getWindow().getGuiScaledHeight() - HUD_BOTTOM_MARGIN - HEADER_HEIGHT;
        int maxRows = Math.max(1, available / (font.lineHeight + ROW_SPACING) - 1);
        return rows.size() > maxRows ? maxRows - 1 : rows.size();
    }

    /** @return true when the click landed on the header and toggled the list. */
    public static boolean clickHeader() {
        if (!overHeader()) return false;
        Config.INSTANCE.materialsCollapsed = !Config.INSTANCE.materialsCollapsed;
        Config.save();
        return true;
    }

    /** Only while a panel has freed the cursor; a grabbed cursor is not pointing at anything. */
    private static boolean overHeader() {
        if (!showing() || !(QuickSettingsBar.active() || TreePanel.active())) return false;
        Minecraft mc = Minecraft.getInstance();
        double mouseX = mc.mouseHandler.getScaledXPos(mc.getWindow());
        double mouseY = mc.mouseHandler.getScaledYPos(mc.getWindow());
        int top = HUD_TOP - BACKGROUND_PADDING;
        return mouseX >= HUD_LEFT - BACKGROUND_PADDING && mouseX < rightEdge(mc.font) && mouseY >= top && mouseY < top + HEADER_HEIGHT;
    }

    private static Component header() {
        return Component.translatable(Config.INSTANCE.materialsCollapsed ? "ghostwright.panel.expand" : "ghostwright.panel.collapse",
            Component.translatable("ghostwright.materials.title", rows.size()));
    }

    private static Component label(Row row) {
        return Component.translatable("ghostwright.materials.row", row.item.getName(row.item.getDefaultInstance()), row.have, row.need);
    }
}
