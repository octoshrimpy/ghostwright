package dev.ghostwright;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.gui.screens.inventory.BookViewScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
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
        for (int start = 0; start < payload.length(); start += MAX_PAGE_LENGTH)
            pages.add(payload.substring(start, Math.min(payload.length(), start + MAX_PAGE_LENGTH)));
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
            content.pages().forEach(page -> pages.add(page.raw().getString()));
        } else if (stack.is(Items.WRITABLE_BOOK)) {
            var content = stack.get(DataComponents.WRITABLE_BOOK_CONTENT);
            if (content == null) return null;
            content.pages().forEach(page -> pages.add(page.raw()));
        } else return null;
        return pages;
    }

    /** Left ctrl while a Ghostwright book is open (in ghost mode, or with ghost blocks shown): offer to import it into the active slot. */
    static void offerImport(Minecraft mc, Screen screen, int width, int height) {
        if (!(screen instanceof BookViewScreen || screen instanceof BookEditScreen)) return;
        if (mc.player == null || !(GhostMode.active() || Config.INSTANCE.showGhostBlocks)) return;
        if (!GhostWand.ctrl()) return;
        if (!valid(mc.player.getMainHandItem())) return;
        int buttonY = Math.min(220, height - 48); // below the book's Done/Sign row (y 196)
        int slot = GhostLayer.slot();
        Screens.getWidgets(screen).add(
            Button.builder(tr("import_button", slot), button -> {
                Component result = importBook(mc, slot);
                mc.setScreenAndShow(null);
                if (mc.player != null) mc.player.sendOverlayMessage(result);
            }).bounds(width / 2 - 100, buttonY, 200, 20).build());
        Screens.getWidgets(screen).add(new OpacitySlider(width / 2 - 100, buttonY + 24));
    }

    private static final class OpacitySlider extends AbstractSliderButton {
        OpacitySlider(int left, int top) {
            super(left, top, 200, 20, Component.empty(), (Config.INSTANCE.ghostOpacity - 16) / 239.0);
            updateMessage();
        }
        @Override protected void updateMessage() { setMessage(tr("opacity", Math.round(Config.INSTANCE.ghostOpacity * 100 / 255f))); }
        @Override protected void applyValue() {
            Config.INSTANCE.ghostOpacity = 16 + (int) Math.round(value * 239);
            DeletionRenderer.configChanged(); // live re-bake while dragging
        }
        @Override public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            Config.save();
        }
    }

    /** Held Ghostwright book (in ghost mode, or ghost blocks shown): the renderer draws its cells instead of the slot. */
    static Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> preview;
    private static Object previewOf; // book content component; immutable, so identity tells when it changed

    static void tickPreview(Minecraft mc) {
        Object content = null;
        if (mc.player != null && (GhostMode.active() || Config.INSTANCE.showGhostBlocks)) {
            ItemStack held = mc.player.getMainHandItem();
            content = held.is(Items.WRITTEN_BOOK) ? held.get(DataComponents.WRITTEN_BOOK_CONTENT)
                : held.is(Items.WRITABLE_BOOK) ? held.get(DataComponents.WRITABLE_BOOK_CONTENT) : null;
        }
        if (content == previewOf) return;
        previewOf = content;
        Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells = null;
        List<String> pages = content == null ? null : pagesOf(mc.player.getMainHandItem());
        if (isGhostwrightBook(pages)) {
            try {
                cells = decode(pages);
            } catch (IOException | RuntimeException exception) {
                Ghostwright.LOG.debug("Unreadable book preview", exception);
            }
        }
        if (cells == null && preview == null) return;
        preview = cells;
        DeletionRenderer.clear();
        if (cells != null) {
            for (long section : cells.keySet()) DeletionRenderer.markDirty(section);
        } else {
            // clear() dropped every mesh, so rebuild what the view draws: this slot plus the other slots when shown.
            for (long section : GhostLayer.bySection.keySet()) DeletionRenderer.markDirty(section);
            for (long section : GhostLayer.inactiveSlotCells.keySet()) DeletionRenderer.markDirty(section);
        }
    }

    static boolean valid(ItemStack stack) {
        return isGhostwrightBook(pagesOf(stack));
    }

    private static boolean isGhostwrightBook(List<String> pages) {
        return pages != null && !pages.isEmpty() && pages.get(0).startsWith(HEADER);
    }

    private static int cellCount(Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells) {
        int count = 0;
        for (var section : cells.values()) count += section.size();
        return count;
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.book." + key, args);
    }

    private static Component precheck(Minecraft mc, int slot) {
        if (mc.player == null || mc.level == null) return tr("no_player");
        if (slot < 1 || slot > GhostLayer.MAX_SLOT) return tr("bad_slot", GhostLayer.MAX_SLOT);
        return null;
    }

    static Component export(Minecraft mc, int slot) {
        Component bad = precheck(mc, slot);
        if (bad != null) return bad;
        if (GhostMode.active()) return tr("ghost_mode"); // needs the real held book; ghost mode has exportSelection
        if (!mc.player.getMainHandItem().is(Items.WRITABLE_BOOK)) return tr("no_writable_book");
        try {
            return send(mc, GhostLayer.slotCells(mc, slot), slot, mc.player.getInventory().getSelectedSlot());
        } catch (IOException exception) {
            return tr("failed", exception.getMessage());
        }
    }

    /** From ghost mode: the selection (or the whole active slot if nothing is selected) into a real-inventory book. */
    static Component exportSelection(Minecraft mc) {
        if (mc.player == null || mc.level == null) return tr("no_player");
        int slot = GhostMode.realBookSlot(mc.player);
        if (slot < 0) return tr("no_real_book");
        var cells = GhostSelection.size() == 0 ? GhostLayer.bySection : GhostSelection.subset(GhostLayer.bySection, GhostSelection.cells());
        return send(mc, cells, GhostLayer.slot(), slot);
    }

    private static Component send(Minecraft mc, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells, int ghostSlot, int bookSlot) {
        List<String> pages;
        int count = cellCount(cells);
        if (count == 0) return tr("empty_slot", ghostSlot);
        try {
            pages = encode(cells);
        } catch (IOException exception) {
            return tr("failed", exception.getMessage());
        }
        if (pages.size() > MAX_PAGES) return tr("too_large", count, pages.size(), MAX_PAGES);
        long now = System.currentTimeMillis();
        if (now - lastWriteMs < MIN_WRITE_INTERVAL_MS) return tr("too_fast");
        lastWriteMs = now;
        // Empty title: the server keeps a writable draft instead of signing it.
        GhostMode.sendBook(mc, bookSlot, pages);
        return tr("exported", count, ghostSlot, pages.size());
    }

    static Component importBook(Minecraft mc, int slot) {
        Component bad = precheck(mc, slot);
        if (bad != null) return bad;
        List<String> pages = pagesOf(mc.player.getMainHandItem());
        if (pages == null || pages.isEmpty()) return tr("no_book");
        Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells;
        try {
            cells = decode(pages);
        } catch (IOException | RuntimeException exception) {
            Ghostwright.LOG.warn("Bad book", exception);
            return tr("invalid", exception.getMessage());
        }
        if (!Session.ALL.isEmpty() && slot == GhostLayer.slot()) return tr("linked");
        return GhostLayer.importCells(mc, slot, cells) ? tr("imported", cellCount(cells), slot) : tr("failed", "see log");
    }
}
