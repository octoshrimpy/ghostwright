package dev.ghostwright;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundEditBookPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

/** Slot <-> held book, in Latch & Label's format: header line, then base64(gzip(data)) cut into 1024-char pages. */
// ponytail: positions are absolute and a dimension is not recorded; import lands in the dimension you are in. Add a header field to pin it.
final class GhostBook {
    static final String HEADER = "Ghostwright 1\n";
    static final int MAX_PAGE_LENGTH = 1024, MAX_PAGES = 100, MAX_DECOMPRESSED = 4 * 1024 * 1024;
    // Vanilla kicks on rapid book edits.
    private static final long MIN_WRITE_INTERVAL_MS = 2000L;
    private static long lastWriteMs;

    private GhostBook() {}

    static List<String> encode(Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            GhostLayer.write(gzip, cells);
        }
        String payload = HEADER + Base64.getEncoder().encodeToString(bytes.toByteArray());
        List<String> pages = new ArrayList<>();
        for (int i = 0; i < payload.length(); i += MAX_PAGE_LENGTH)
            pages.add(payload.substring(i, Math.min(payload.length(), i + MAX_PAGE_LENGTH)));
        return pages;
    }

    static Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> decode(List<String> pages) throws IOException {
        String text = String.join("", pages);
        if (!text.startsWith(HEADER)) throw new IOException("not a Ghostwright book");
        byte[] compressed = Base64.getDecoder().decode(text.substring(HEADER.length()).strip());
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] data = gzip.readNBytes(MAX_DECOMPRESSED + 1);
            if (data.length > MAX_DECOMPRESSED) throw new IOException("book data exceeds 4 MiB");
            var cells = new Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>>();
            GhostLayer.read(new ByteArrayInputStream(data), cells, "book");
            return cells;
        }
    }

    private static List<String> pagesOf(ItemStack stack) {
        List<String> pages = new ArrayList<>();
        if (stack.is(Items.WRITTEN_BOOK)) {
            var content = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
            if (content == null) return null;
            content.pages().forEach(p -> pages.add(p.raw().getString()));
        } else if (stack.is(Items.WRITABLE_BOOK)) {
            var content = stack.get(DataComponents.WRITABLE_BOOK_CONTENT);
            if (content == null) return null;
            content.pages().forEach(p -> pages.add(p.raw()));
        } else return null;
        return pages;
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.book." + key, args);
    }

    /** Both directions need the real held item and an unfiltered connection, so neither works in ghost mode. */
    private static Component precheck(Minecraft mc, int n) {
        if (mc.player == null || mc.level == null) return tr("no_player");
        if (GhostMode.active()) return tr("ghost_mode");
        if (n < 1 || n > GhostLayer.MAX_SLOT) return tr("bad_slot", GhostLayer.MAX_SLOT);
        return null;
    }

    static Component export(Minecraft mc, int n) {
        Component bad = precheck(mc, n);
        if (bad != null) return bad;
        if (!mc.player.getMainHandItem().is(Items.WRITABLE_BOOK)) return tr("no_writable_book");
        List<String> pages;
        int count = 0;
        try {
            var cells = GhostLayer.slotCells(mc, n);
            for (var section : cells.values()) count += section.size();
            if (count == 0) return tr("empty_slot", n);
            pages = encode(cells);
        } catch (IOException e) {
            return tr("failed", e.getMessage());
        }
        if (pages.size() > MAX_PAGES) return tr("too_large", count, pages.size(), MAX_PAGES);
        long now = System.currentTimeMillis();
        if (now - lastWriteMs < MIN_WRITE_INTERVAL_MS) return tr("too_fast");
        lastWriteMs = now;
        // Empty title: the server keeps a writable draft instead of signing it.
        mc.getConnection().send(new ServerboundEditBookPacket(mc.player.getInventory().getSelectedSlot(), pages, Optional.empty()));
        return tr("exported", count, n, pages.size());
    }

    static Component importBook(Minecraft mc, int n) {
        Component bad = precheck(mc, n);
        if (bad != null) return bad;
        List<String> pages = pagesOf(mc.player.getMainHandItem());
        if (pages == null || pages.isEmpty()) return tr("no_book");
        Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells;
        try {
            cells = decode(pages);
        } catch (IOException | RuntimeException e) {
            Ghostwright.LOG.warn("Bad book", e);
            return tr("invalid", e.getMessage());
        }
        int count = 0;
        for (var section : cells.values()) count += section.size();
        if (!Session.ALL.isEmpty() && n == GhostLayer.slot()) return tr("linked");
        return GhostLayer.importCells(mc, n, cells) ? tr("imported", count, n) : tr("failed", "see log");
    }
}
