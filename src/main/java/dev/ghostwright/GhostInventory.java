package dev.ghostwright;

import dev.ghostwright.config.Config;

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
public final class GhostInventory {
    private static final Codec<List<ItemStack>> CODEC = ItemStack.OPTIONAL_CODEC.listOf();

    private static String key;
    private static ItemStack[] items; // null = empty
    private static int selected;
    /** Registry ops of the connection the inventory was loaded on; kept so a disconnect can still save. */
    private static RegistryOps<Tag> ops;

    /** Load lazily (first enter in this world), then put the ghost stacks into the live inventory. */
    static void applyTo(Minecraft mc, LocalPlayer player) {
        String worldKey = GhostLayer.serverKey(mc);
        if (mc.getConnection() != null) ops = mc.getConnection().registryAccess().createSerializationContext(NbtOps.INSTANCE);
        if (worldKey != null && !worldKey.equals(key)) {
            resetState(worldKey);
            if (Config.INSTANCE.keepGhostInventory) load();
        }
        Inventory inventory = player.getInventory();
        for (int slotIndex = 0; slotIndex < inventory.getContainerSize(); slotIndex++)
            inventory.setItem(slotIndex, items != null && slotIndex < items.length ? items[slotIndex].copy() : ItemStack.EMPTY);
        inventory.setSelectedSlot(Math.clamp(selected, 0, Inventory.getSelectionSize() - 1));
        player.containerMenu.setCarried(ItemStack.EMPTY);
    }

    /** Copy the live (ghost) inventory back into memory and to disk. */
    static void captureFrom(LocalPlayer player) {
        if (key == null) return;
        Inventory inventory = player.getInventory();
        items = new ItemStack[inventory.getContainerSize()];
        for (int slotIndex = 0; slotIndex < items.length; slotIndex++) items[slotIndex] = inventory.getItem(slotIndex).copy();
        selected = inventory.getSelectedSlot();
        if (Config.INSTANCE.keepGhostInventory) save();
    }

    /** Config button: forget this world's ghost inventory (and empty the live one if ghost mode is on). */
    public static void clearCurrentWorld(Minecraft mc) {
        String worldKey = GhostLayer.serverKey(mc);
        if (worldKey == null) return;
        resetState(worldKey);
        if (GhostMode.active() && mc.player != null) {
            mc.player.getInventory().clearContent();
            mc.player.containerMenu.setCarried(ItemStack.EMPTY);
        }
        try {
            Files.deleteIfExists(file(worldKey));
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not delete ghost inventory {}", file(worldKey), exception);
        }
    }

    /** Disconnect: next world starts from its own file. */
    static void unload() {
        ops = null;
        resetState(null);
    }

    private static void resetState(String worldKey) {
        key = worldKey;
        items = null;
        selected = 0;
    }

    private static Path file(String worldKey) {
        return GhostLayer.DIR.resolve(worldKey + ".inv.dat");
    }

    private static void load() {
        Path path = file(key);
        if (ops == null || !Files.exists(path)) return;
        try {
            CompoundTag tag = NbtIo.readCompressed(path, NbtAccounter.unlimitedHeap());
            Tag list = tag.get("items");
            if (list == null) return;
            CODEC.parse(ops, list)
                .resultOrPartial(error -> Ghostwright.LOG.warn("Ghost inventory {}: {}", path, error))
                .ifPresent(stacks -> items = stacks.toArray(ItemStack[]::new));
            selected = tag.getIntOr("selected", 0);
        } catch (IOException | RuntimeException exception) {
            Ghostwright.LOG.warn("Could not read ghost inventory {}", path, exception);
        }
    }

    private static void save() {
        Path path = file(key);
        if (ops == null) return;
        try {
            Files.createDirectories(GhostLayer.DIR);
            if (items == null || Arrays.stream(items).allMatch(ItemStack::isEmpty)) {
                Files.deleteIfExists(path);
                return;
            }
            CompoundTag tag = new CompoundTag();
            tag.put("items", CODEC.encodeStart(ops, Arrays.asList(items)).getOrThrow());
            tag.putInt("selected", selected);
            NbtIo.writeCompressed(tag, path);
        } catch (IOException | RuntimeException exception) {
            Ghostwright.LOG.warn("Could not write ghost inventory {}", path, exception);
        }
    }
}
