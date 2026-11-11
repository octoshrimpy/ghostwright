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

/** Alt-held HUD list of the items the current ghost layer still needs, against the real inventory. */
final class Materials {
    record Row(Item item, int need, int have) {}

    static KeyMapping key;
    private static List<Row> rows = List.of();
    private static int timer;

    /** Items for ghost states that differ from the real block; air and item-less blocks are skipped. */
    static Object2IntMap<Item> needed(Iterable<? extends Long2ObjectMap<BlockState>> sections, LongFunction<BlockState> real) {
        Object2IntMap<Item> need = new Object2IntLinkedOpenHashMap<>();
        for (Long2ObjectMap<BlockState> cells : sections)
            for (var e : cells.long2ObjectEntrySet()) {
                BlockState s = e.getValue();
                Item item = s.getBlock().asItem();
                if (s.isAir() || item == Items.AIR || real.apply(e.getLongKey()) == s) continue;
                need.mergeInt(item, 1, Integer::sum);
            }
        return need;
    }

    /** Rows sorted by need descending. */
    static List<Row> rows(Object2IntMap<Item> need, ItemStack[] inventory) {
        ArrayList<Row> out = new ArrayList<>();
        for (var e : need.object2IntEntrySet()) {
            int have = 0;
            for (ItemStack s : inventory) if (s.is(e.getKey())) have += s.getCount();
            out.add(new Row(e.getKey(), e.getIntValue(), have));
        }
        out.sort(Comparator.comparingInt(Row::need).reversed());
        return out;
    }

    static void init(KeyMapping k) {
        key = k;
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("ghostwright", "materials"), (g, tick) -> draw(g));
    }

    static void tick(Minecraft mc) {
        if (mc.level == null || mc.player == null || !key.isDown() || !(GhostMode.active() || Config.INSTANCE.showGhostBlocks)) {
            rows = List.of();
            timer = 0;
            return;
        }
        if (timer-- > 0) return;
        timer = 10;
        // ponytail: rescans the whole layer every 10 ticks while Alt is held; cache per layer change if huge layers stutter
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        rows = rows(needed(GhostLayer.bySection.values(), packed -> GhostLayer.realState(mc.level, cursor.set(packed), packed)),
            GhostMode.realInventory(mc.player));
    }

    private static void draw(GuiGraphicsExtractor g) {
        if (rows.isEmpty()) return;
        Font font = Minecraft.getInstance().font;
        int h = font.lineHeight + 9, max = Math.max(1, (g.guiHeight() - 40) / h - 1);
        int shown = rows.size() > max ? max - 1 : rows.size();
        int width = 0;
        for (int i = 0; i < shown; i++) width = Math.max(width, font.width(label(rows.get(i))));
        int x = 6, y = 20;
        g.fill(x - 3, y - 3, x + width + 26, y + (shown + (shown < rows.size() ? 1 : 0)) * h, 0xA0000000);
        for (int i = 0; i < shown; i++, y += h) {
            Row r = rows.get(i);
            g.item(r.item.getDefaultInstance(), x, y);
            g.text(font, label(r), x + 20, y + 4, r.have >= r.need ? 0xFF55FF55 : 0xFFFF5555);
        }
        if (shown < rows.size()) g.text(font, Component.translatable("ghostwright.materials.more", rows.size() - shown), x + 20, y + 4, 0xFFAAAAAA);
    }

    private static Component label(Row r) {
        return Component.translatable("ghostwright.materials.row", r.item.getName(r.item.getDefaultInstance()), r.have, r.need);
    }
}
