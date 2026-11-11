package dev.ghostwright;

import com.mojang.serialization.Codec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

/**
 * The ghost-mode inventory: separate from the real one, kept per world/server in memory and (optionally) in
 * config/ghostwright/&lt;server&gt;.inv.dat. Client-only; nothing here is ever sent.
 */
final class GhostInventory {
    private static final Codec<List<ItemStack>> CODEC = ItemStack.OPTIONAL_CODEC.listOf();

    private static String key;
    private static ItemStack[] items; // null = empty
    private static int selected;
    /** Registry ops of the connection the inventory was loaded on; kept so a disconnect can still save. */
    private static RegistryOps<Tag> ops;

    /** Load lazily (first enter in this world), then put the ghost stacks into the live inventory. */
    static void applyTo(Minecraft mc, LocalPlayer p) {
        String k = GhostLayer.serverKey(mc);
        if (mc.getConnection() != null) ops = mc.getConnection().registryAccess().createSerializationContext(NbtOps.INSTANCE);
        if (k != null && !k.equals(key)) {
            key = k;
            items = null;
            selected = 0;
            if (Config.INSTANCE.keepGhostInventory) load();
        }
        Inventory inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++)
            inv.setItem(i, items != null && i < items.length ? items[i].copy() : ItemStack.EMPTY);
        inv.setSelectedSlot(Math.clamp(selected, 0, Inventory.getSelectionSize() - 1));
        p.containerMenu.setCarried(ItemStack.EMPTY);
    }

    /** Copy the live (ghost) inventory back into memory and to disk. */
    static void captureFrom(Minecraft mc, LocalPlayer p) {
        if (key == null) return;
        Inventory inv = p.getInventory();
        items = new ItemStack[inv.getContainerSize()];
        for (int i = 0; i < items.length; i++) items[i] = inv.getItem(i).copy();
        selected = inv.getSelectedSlot();
        if (Config.INSTANCE.keepGhostInventory) save();
    }

    /** Config button: forget this world's ghost inventory (and empty the live one if ghost mode is on). */
    static void clearCurrentWorld(Minecraft mc) {
        String k = GhostLayer.serverKey(mc);
        if (k == null) return;
        key = k;
        items = null;
        selected = 0;
        if (GhostMode.active() && mc.player != null) {
            mc.player.getInventory().clearContent();
            mc.player.containerMenu.setCarried(ItemStack.EMPTY);
        }
        try {
            Files.deleteIfExists(file(k));
        } catch (IOException e) {
            Ghostwright.LOG.warn("Could not delete ghost inventory {}", file(k), e);
        }
    }

    /** Disconnect: next world starts from its own file. */
    static void unload() {
        ops = null;
        key = null;
        items = null;
        selected = 0;
    }

    private static Path file(String k) {
        return GhostLayer.DIR.resolve(k + ".inv.dat");
    }

    private static void load() {
        Path f = file(key);
        if (ops == null || !Files.exists(f)) return;
        try {
            CompoundTag tag = NbtIo.readCompressed(f, NbtAccounter.unlimitedHeap());
            Tag list = tag.get("items");
            if (list == null) return;
            CODEC.parse(ops, list)
                .resultOrPartial(err -> Ghostwright.LOG.warn("Ghost inventory {}: {}", f, err))
                .ifPresent(l -> items = l.toArray(ItemStack[]::new));
            selected = tag.getIntOr("selected", 0);
        } catch (IOException | RuntimeException e) {
            Ghostwright.LOG.warn("Could not read ghost inventory {}", f, e);
        }
    }

    private static void save() {
        Path f = file(key);
        if (ops == null) return;
        try {
            Files.createDirectories(GhostLayer.DIR);
            if (items == null || Arrays.stream(items).allMatch(ItemStack::isEmpty)) {
                Files.deleteIfExists(f);
                return;
            }
            CompoundTag tag = new CompoundTag();
            tag.put("items", CODEC.encodeStart(ops, Arrays.asList(items)).getOrThrow());
            tag.putInt("selected", selected);
            NbtIo.writeCompressed(tag, f);
        } catch (IOException | RuntimeException e) {
            Ghostwright.LOG.warn("Could not write ghost inventory {}", f, e);
        }
    }
}
