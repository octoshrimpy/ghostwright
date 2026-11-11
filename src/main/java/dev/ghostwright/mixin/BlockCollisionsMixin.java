package dev.ghostwright.mixin;

import dev.ghostwright.GhostLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Editable ghost states are not physical terrain. Server-side collision stays untouched. */
@Mixin(BlockCollisions.class)
abstract class BlockCollisionsMixin {
    @Shadow @Final private CollisionGetter collisionGetter;

    @Redirect(method = "computeNext", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/BlockGetter;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState ghostwright$collision(BlockGetter chunk, BlockPos pos) {
        return GhostLayer.collisionState(collisionGetter, chunk, pos);
    }
}
