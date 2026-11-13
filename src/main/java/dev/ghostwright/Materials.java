package dev.ghostwright;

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
final class Materials {
    record Row(Item item, int need, int have) {}

    static KeyMapping key;
    private static List<Row> rows = List.of();
    private static int timer;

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
        if (mc.level == null || mc.player == null || !key.isDown() || !(GhostMode.active() || Config.INSTANCE.showGhostBlocks)) {
            rows = List.of();
            timer = 0;
            return;
        }
        if (timer-- > 0) return;
        timer = 10;
        // ponytail: rescans the whole layer every 10 ticks while the key is held; cache per layer change if huge layers stutter
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        rows = rows(needed(GhostLayer.bySection.values(), packed -> GhostLayer.realState(mc.level, cursor.set(packed), packed)),
            GhostMode.realInventory(mc.player));
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        if (rows.isEmpty()) return;
        Font font = Minecraft.getInstance().font;
        int rowHeight = font.lineHeight + 9, maxRows = Math.max(1, (graphics.guiHeight() - 40) / rowHeight - 1);
        int shown = rows.size() > maxRows ? maxRows - 1 : rows.size();
        int width = 0;
        for (int index = 0; index < shown; index++) width = Math.max(width, font.width(label(rows.get(index))));
        int hudX = 6, hudY = 20;
        graphics.fill(hudX - 3, hudY - 3, hudX + width + 26, hudY + (shown + (shown < rows.size() ? 1 : 0)) * rowHeight, 0xA0000000);
        for (int index = 0; index < shown; index++, hudY += rowHeight) {
            Row row = rows.get(index);
            graphics.item(row.item.getDefaultInstance(), hudX, hudY);
            graphics.text(font, label(row), hudX + 20, hudY + 4, row.have >= row.need ? 0xFF55FF55 : 0xFFFF5555);
        }
        if (shown < rows.size()) graphics.text(font, Component.translatable("ghostwright.materials.more", rows.size() - shown), hudX + 20, hudY + 4, 0xFFAAAAAA);
    }

    private static Component label(Row row) {
        return Component.translatable("ghostwright.materials.row", row.item.getName(row.item.getDefaultInstance()), row.have, row.need);
    }
}
