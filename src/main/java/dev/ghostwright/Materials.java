package dev.ghostwright;

import dev.ghostwright.config.Config;
import dev.ghostwright.render.LayerView;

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
                if (state.isAir() || item == Items.AIR || real.apply(entry.getLongKey()) == state) continue;
                need.mergeInt(item, 1, Integer::sum);
            }
        return need;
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
        int maxRows = Math.max(1, (graphics.guiHeight() - HUD_BOTTOM_MARGIN) / rowHeight - 1);
        int shown = rows.size() > maxRows ? maxRows - 1 : rows.size();
        int width = 0;
        for (int index = 0; index < shown; index++) width = Math.max(width, font.width(label(rows.get(index))));
        boolean hasMoreRow = shown < rows.size();
        int rowY = HUD_TOP;
        graphics.fill(HUD_LEFT - BACKGROUND_PADDING, HUD_TOP - BACKGROUND_PADDING, HUD_LEFT + width + BACKGROUND_RIGHT_EXTRA,
            HUD_TOP + (shown + (hasMoreRow ? 1 : 0)) * rowHeight, COLOR_BACKGROUND);
        for (int index = 0; index < shown; index++, rowY += rowHeight) {
            Row row = rows.get(index);
            graphics.item(row.item.getDefaultInstance(), HUD_LEFT, rowY);
            graphics.text(font, label(row), HUD_LEFT + ICON_COLUMN_WIDTH, rowY + TEXT_DROP, row.have >= row.need ? COLOR_ENOUGH : COLOR_MISSING);
        }
        if (hasMoreRow)
            graphics.text(font, Component.translatable("ghostwright.materials.more", rows.size() - shown),
                HUD_LEFT + ICON_COLUMN_WIDTH, rowY + TEXT_DROP, COLOR_MORE);
    }

    private static Component label(Row row) {
        return Component.translatable("ghostwright.materials.row", row.item.getName(row.item.getDefaultInstance()), row.have, row.need);
    }
}
