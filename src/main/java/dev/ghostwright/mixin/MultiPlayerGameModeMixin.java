package dev.ghostwright.mixin;

import dev.ghostwright.GhostMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Middle-click pick, client-only: vanilla asks the server (firewalled, and it would touch the real inventory). */
@Mixin(MultiPlayerGameMode.class)
abstract class MultiPlayerGameModeMixin {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "handlePickItemFromBlock", at = @At("HEAD"), cancellable = true)
    private void ghostwright$pickBlock(BlockPos pos, boolean includeData, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        ci.cancel();
        if (minecraft.level != null)
            ghostwright$give(minecraft.level.getBlockState(pos).getCloneItemStack(minecraft.level, pos, includeData));
    }

    @Inject(method = "handlePickItemFromEntity", at = @At("HEAD"), cancellable = true)
    private void ghostwright$pickEntity(Entity entity, boolean includeData, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        ci.cancel();
        ghostwright$give(entity.getPickResult());
    }

    /** Same as the server: reuse a matching slot, else add to the hotbar (replaces the held slot if full). */
    private void ghostwright$give(ItemStack stack) {
        if (stack == null || stack.isEmpty() || minecraft.player == null) return;
        Inventory inv = minecraft.player.getInventory();
        int slot = inv.findSlotMatchingItem(stack);
        if (slot != -1) {
            if (Inventory.isHotbarSlot(slot)) inv.setSelectedSlot(slot);
            else inv.pickSlot(slot);
        } else inv.addAndPickItem(stack);
    }
}
