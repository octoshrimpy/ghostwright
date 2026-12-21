package dev.ghostwright;

import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

/** The glinting ghost-inventory sapling that places the armed tree. A plain sapling stays a plain block. */
public final class TreeSapling {
    private TreeSapling() {}

    private static final String FEATURE_TAG = "ghostwright_tree";

    static ItemStack create(String featureId) {
        ItemStack stack = itemFor(featureId).getDefaultInstance();
        CompoundTag tag = new CompoundTag();
        tag.putString(FEATURE_TAG, featureId);
        CustomData.set(DataComponents.CUSTOM_DATA, stack, tag);
        stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        stack.set(DataComponents.ITEM_NAME, Component.literal(TreePlacer.displayName(featureId)));
        return stack;
    }

    /** The feature this stack places, or null when it is not a tree sapling or names a feature we do not offer. */
    public static String featureOf(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        if (data == null) return null;
        String featureId = data.copyTag().getStringOr(FEATURE_TAG, "");
        return TreePlacer.FEATURE_IDS.contains(featureId) ? featureId : null;
    }

    /** Puts the sapling in the player's hand, over an earlier tree sapling if one is in the hotbar. */
    static void give(Inventory inventory, String featureId) {
        int earlier = -1;
        for (int slot = 0; slot < Inventory.getSelectionSize() && earlier < 0; slot++)
            if (featureOf(inventory.getItem(slot)) != null) earlier = slot;
        removeAll(inventory);
        if (earlier < 0) {
            inventory.addAndPickItem(create(featureId));
            return;
        }
        inventory.setItem(earlier, create(featureId));
        inventory.setSelectedSlot(earlier);
    }

    static void removeAll(Inventory inventory) {
        for (int slot = 0; slot < inventory.getContainerSize(); slot++)
            if (featureOf(inventory.getItem(slot)) != null) inventory.setItem(slot, ItemStack.EMPTY);
    }

    static Item itemFor(String featureId) {
        if (LabTrees.isLab(featureId)) return LabTrees.sapling(featureId);
        return switch (featureId) {
            case "oak", "fancy_oak", "swamp_oak" -> Items.OAK_SAPLING;
            case "birch", "super_birch_bees" -> Items.BIRCH_SAPLING;
            case "spruce", "pine", "mega_spruce", "mega_pine" -> Items.SPRUCE_SAPLING;
            case "jungle_tree", "mega_jungle_tree" -> Items.JUNGLE_SAPLING;
            case "acacia" -> Items.ACACIA_SAPLING;
            case "dark_oak" -> Items.DARK_OAK_SAPLING;
            case "cherry" -> Items.CHERRY_SAPLING;
            case "mangrove", "tall_mangrove" -> Items.MANGROVE_PROPAGULE;
            case "pale_oak" -> Items.PALE_OAK_SAPLING;
            case "azalea_tree" -> Items.AZALEA;
            case "red_poplar", "orange_poplar", "yellow_poplar" -> Items.POPLAR_SAPLING;
            case "huge_red_mushroom" -> Items.RED_MUSHROOM;
            case "huge_brown_mushroom" -> Items.BROWN_MUSHROOM;
            case "crimson_fungus_planted" -> Items.CRIMSON_FUNGUS;
            case "warped_fungus_planted" -> Items.WARPED_FUNGUS;
            default -> throw new IllegalArgumentException("No sapling for " + featureId);
        };
    }
}
