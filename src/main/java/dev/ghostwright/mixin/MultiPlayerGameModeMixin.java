package dev.ghostwright.mixin;

import dev.ghostwright.EasyBreak;
import dev.ghostwright.GhostEntities;
import dev.ghostwright.GhostMode;
import dev.ghostwright.GhostWand;
import dev.ghostwright.Ghostwright;
import dev.ghostwright.TreePlacer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Middle-click pick, client-only: vanilla asks the server (firewalled, and it would touch the real inventory). */
@Mixin(MultiPlayerGameMode.class)
abstract class MultiPlayerGameModeMixin {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "handlePickItemFromBlock", at = @At("HEAD"), cancellable = true)
    private void ghostwright$pickBlock(BlockPos pos, boolean includeData, CallbackInfo ci) {
        if (!GhostMode.active()) return;
        ci.cancel();
        if (GhostWand.click(Ghostwright.BUTTON_PICK)) return; // wand: extend the box instead of picking
        if (minecraft.level != null)
            ghostwright$give(minecraft.level.getBlockState(pos).getCloneItemStack(minecraft.level, pos, includeData));
    }

    /** A tree sapling grows its tree where the sapling would go; entity items place a ghost entity. The real use would reach the server. */
    @Inject(method = "useItemOn", at = @At("HEAD"), cancellable = true)
    private void ghostwright$placeEntity(LocalPlayer player, InteractionHand hand, BlockHitResult hit, CallbackInfoReturnable<InteractionResult> cir) {
        if (!GhostMode.active()) return;
        if (TreePlacer.useSapling(minecraft.level, player.getItemInHand(hand), hit) || GhostEntities.place(player, hand, hit)) cir.setReturnValue(InteractionResult.SUCCESS);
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
        Inventory inventory = minecraft.player.getInventory();
        int slot = inventory.findSlotMatchingItem(stack);
        if (slot != -1) {
            if (Inventory.isHotbarSlot(slot)) inventory.setSelectedSlot(slot);
            else inventory.pickSlot(slot);
        } else inventory.addAndPickItem(stack);
    }

    // Wand never breaks: held attack (continueDestroyBlock) and Axiom's own breaking all funnel through these.
    // Creative held-attack calls continueDestroyBlock without startDestroyBlock, so both are guarded.
    @Inject(method = {"startDestroyBlock", "continueDestroyBlock"}, at = @At("HEAD"), cancellable = true)
    private void ghostwright$blockBreakGuard(BlockPos pos, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (GhostWand.held() || !EasyBreak.allows(minecraft.level, pos)) cir.setReturnValue(false);
    }

    @Inject(method = "destroyBlock", at = @At("HEAD"), cancellable = true)
    private void ghostwright$wandNoDestroy(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (GhostWand.held()) cir.setReturnValue(false);
    }
}
