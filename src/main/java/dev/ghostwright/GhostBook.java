package dev.ghostwright;

import dev.ghostwright.config.Config;
import dev.ghostwright.coop.Session;
import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.render.SectionedCells;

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

/** Slot <-> held book, in Latch & Label's format: header line, then base64(gzip(data)) cut into 1024-char pages. */
// ponytail: positions are absolute and a dimension is not recorded; import lands in the dimension you are in. Add a header field to pin it.
public final class GhostBook {
    static final String HEADER = "Ghostwright 1\n";
    private static final int BYTES_PER_MIB = 1024 * 1024;
    static final int MAX_PAGE_LENGTH = 1024, MAX_PAGES = 100, MAX_DECOMPRESSED = 4 * BYTES_PER_MIB;
    // Vanilla kicks on rapid book edits.
    private static final long MIN_WRITE_INTERVAL_MS = 2000L;
    private static long lastWriteMs;

    // Import button and opacity slider laid out under the vanilla book screen (its Done/Sign row sits at y 196).
    private static final int BUTTON_WIDTH = 200, BUTTON_HEIGHT = 20;
    private static final int BUTTON_MAX_Y = 220;
    private static final int BUTTON_BOTTOM_MARGIN = 48;
    private static final int SLIDER_OFFSET_Y = 24;
    private static final int MAX_OPACITY = 255, MIN_OPACITY = 16;
    private static final int OPACITY_RANGE = MAX_OPACITY - MIN_OPACITY;

    /** Held Ghostwright book (in ghost mode, or ghost blocks shown): the renderer draws its cells instead of the slot. */
    public static SectionedCells preview;
    private static Object previewOf; // book content component; immutable, so identity tells when it changed

    private GhostBook() {}

    static List<String> encode(SectionedCells cells) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        LayerStorage.write(data, cells);
        // Same limit decode() enforces, so a book that writes always reads back.
        if (data.size() > MAX_DECOMPRESSED) throw new IOException("book data exceeds " + MAX_DECOMPRESSED / BYTES_PER_MIB + " MiB");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            data.writeTo(gzip);
        }
        String payload = HEADER + Base64.getEncoder().encodeToString(bytes.toByteArray());
        List<String> pages = new ArrayList<>();
        for (int start = 0; start < payload.length(); start += MAX_PAGE_LENGTH)
            pages.add(payload.substring(start, Math.min(payload.length(), start + MAX_PAGE_LENGTH)));
        return pages;
    }

    static SectionedCells decode(List<String> pages) throws IOException {
        String text = String.join("", pages);
        if (!text.startsWith(HEADER)) throw new IOException("not a Ghostwright book");
        byte[] compressed = Base64.getDecoder().decode(text.substring(HEADER.length()).strip());
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] data = gzip.readNBytes(MAX_DECOMPRESSED + 1);
            if (data.length > MAX_DECOMPRESSED) throw new IOException("book data exceeds " + MAX_DECOMPRESSED / BYTES_PER_MIB + " MiB");
            SectionedCells cells = new SectionedCells();
            LayerStorage.read(new ByteArrayInputStream(data), cells, "book");
            return cells;
        }
    }

    /** The text of each page; empty when the stack is not a book or has no content to read. */
    private static List<String> pagesOf(ItemStack stack) {
        List<String> pages = new ArrayList<>();
        if (stack.is(Items.WRITTEN_BOOK)) {
            var content = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
            if (content == null) return pages;
            content.pages().forEach(page -> pages.add(page.raw().getString()));
        } else if (stack.is(Items.WRITABLE_BOOK)) {
            var content = stack.get(DataComponents.WRITABLE_BOOK_CONTENT);
            if (content == null) return pages;
            content.pages().forEach(page -> pages.add(page.raw()));
        }
        return pages;
    }

    /** Left ctrl while a Ghostwright book is open (in ghost mode, or with ghost blocks shown): offer to import it into the active slot. */
    static void offerImport(Minecraft mc, Screen screen, int width, int height) {
        if (!(screen instanceof BookViewScreen || screen instanceof BookEditScreen)) return;
        if (mc.player == null || !(GhostMode.active() || Config.INSTANCE.showGhostBlocks)) return;
        if (!GhostWand.ctrl()) return;
        if (!valid(mc.player.getMainHandItem())) return;
        int buttonY = Math.min(BUTTON_MAX_Y, height - BUTTON_BOTTOM_MARGIN);
        int slot = GhostLayer.slot();
        int buttonX = width / 2 - BUTTON_WIDTH / 2;
        Screens.getWidgets(screen).add(
            Button.builder(tr("import_button", slot), button -> {
                Component result = importBook(mc, slot);
                mc.setScreenAndShow(null);
                if (mc.player != null) mc.player.sendOverlayMessage(result);
            }).bounds(buttonX, buttonY, BUTTON_WIDTH, BUTTON_HEIGHT).build());
        Screens.getWidgets(screen).add(new OpacitySlider(buttonX, buttonY + SLIDER_OFFSET_Y));
    }

    private static final class OpacitySlider extends AbstractSliderButton {
        OpacitySlider(int left, int top) {
            super(left, top, BUTTON_WIDTH, BUTTON_HEIGHT, Component.empty(), (Config.INSTANCE.ghostOpacity - MIN_OPACITY) / (double) OPACITY_RANGE);
            updateMessage();
        }
        @Override protected void updateMessage() { setMessage(tr("opacity", Math.round(Config.INSTANCE.ghostOpacity * 100 / (float) MAX_OPACITY))); }
        @Override protected void applyValue() {
            Config.INSTANCE.ghostOpacity = MIN_OPACITY + (int) Math.round(value * OPACITY_RANGE);
            DeletionRenderer.configChanged(); // live re-bake while dragging
        }
        @Override public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            Config.save();
        }
    }

    static void tickPreview(Minecraft mc) {
        Object content = null;
        if (mc.player != null && (GhostMode.active() || Config.INSTANCE.showGhostBlocks)) {
            ItemStack held = mc.player.getMainHandItem();
            content = held.is(Items.WRITTEN_BOOK) ? held.get(DataComponents.WRITTEN_BOOK_CONTENT)
                : held.is(Items.WRITABLE_BOOK) ? held.get(DataComponents.WRITABLE_BOOK_CONTENT) : null;
        }
        if (content == previewOf) return;
        previewOf = content;
        SectionedCells cells = null;
        List<String> pages = content == null ? List.of() : pagesOf(mc.player.getMainHandItem());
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
        return !pages.isEmpty() && pages.get(0).startsWith(HEADER);
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ghostwright.book." + key, args);
    }

    /** An error message for a request that cannot proceed, or null when it is fine. */
    private static Component validateRequest(Minecraft mc, int slot) {
        if (mc.player == null || mc.level == null) return tr("no_player");
        if (!GhostLayer.isValidSlot(slot)) return tr("bad_slot", GhostLayer.MAX_SLOT);
        return null;
    }

    public static Component export(Minecraft mc, int slot) {
        Component bad = validateRequest(mc, slot);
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
    public static Component exportSelection(Minecraft mc) {
        if (mc.player == null || mc.level == null) return tr("no_player");
        int slot = GhostMode.realBookSlot(mc.player);
        if (slot < 0) return tr("no_real_book");
        SectionedCells cells = GhostSelection.size() == 0 ? GhostLayer.bySection : GhostSelection.subset(GhostLayer.bySection, GhostSelection.cells());
        return send(mc, cells, GhostLayer.slot(), slot);
    }

    private static Component send(Minecraft mc, SectionedCells cells, int ghostSlot, int bookSlot) {
        List<String> pages;
        int count = cells.cellCount();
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
        // The edit packet carries no title, so the server keeps a writable draft instead of signing it.
        GhostMode.sendBook(mc, bookSlot, pages);
        return tr("exported", count, ghostSlot, pages.size());
    }

    public static Component importBook(Minecraft mc, int slot) {
        Component bad = validateRequest(mc, slot);
        if (bad != null) return bad;
        List<String> pages = pagesOf(mc.player.getMainHandItem());
        if (pages.isEmpty()) return tr("no_book");
        SectionedCells cells;
        try {
            cells = decode(pages);
        } catch (IOException | RuntimeException exception) {
            Ghostwright.LOG.warn("Bad book", exception);
            return tr("invalid", exception.getMessage());
        }
        if (!Session.ALL.isEmpty() && slot == GhostLayer.slot()) return tr("linked");
        return GhostLayer.importCells(mc, slot, cells) ? tr("imported", cells.cellCount(), slot) : tr("failed", "see log");
    }
}
