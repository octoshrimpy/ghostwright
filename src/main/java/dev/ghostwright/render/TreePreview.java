package dev.ghostwright.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import java.util.Map;
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/** Draws a block map as a slowly turning model inside a square of the HUD. */
public final class TreePreview extends PictureInPictureRenderer<TreePreview.State> {
    private static final long MILLIS_PER_TURN = 12_000;
    private static final float DEGREES_PER_TURN = 360f;
    private static final float TILT_DEGREES = -20f;
    /** Share of the square the model may fill, so corners stay inside while it turns. */
    private static final float FILL = 0.92f;
    private static final int FULL_BRIGHT = 0xF000F0;

    /** Centre and size of a block map; {@code diameter} is of the upright cylinder around it that fits every turn angle. */
    private record Bounds(float centerX, float centerY, float centerZ, float diameter, float height) {
        static Bounds of(Iterable<BlockPos> positions) {
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            for (BlockPos pos : positions) {
                minX = Math.min(minX, pos.getX()); maxX = Math.max(maxX, pos.getX() + 1);
                minY = Math.min(minY, pos.getY()); maxY = Math.max(maxY, pos.getY() + 1);
                minZ = Math.min(minZ, pos.getZ()); maxZ = Math.max(maxZ, pos.getZ() + 1);
            }
            return new Bounds((minX + maxX) / 2f, (minY + maxY) / 2f, (minZ + maxZ) / 2f,
                (float) Math.hypot(maxX - minX, maxZ - minZ), maxY - minY);
        }

        /** GUI pixels per block that fit the tilted cylinder into a square of this size. */
        float scaleFor(int size) {
            double tilt = Math.toRadians(Math.abs(TILT_DEGREES));
            double projectedHeight = height * Math.cos(tilt) + diameter * Math.sin(tilt);
            return (float) (size * FILL / Math.max(diameter, projectedHeight));
        }
    }

    public record State(PreviewBlocks blocks, Bounds modelBounds, float turnDegrees, int x0, int y0, int x1, int y1, float scale,
                        ScreenRectangle scissorArea, ScreenRectangle bounds) implements PictureInPictureRenderState {}

    /** The tree standing alone in empty air, tinted like the biome at the player. */
    private record PreviewBlocks(Map<BlockPos, BlockState> blocks, ClientLevel level, BlockPos tintPos) implements BlockAndTintGetter {
        @Override public BlockState getBlockState(BlockPos pos) { return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState()); }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) { return level.getBlockTint(tintPos, resolver); }
        @Override public CardinalLighting cardinalLighting() { return CardinalLighting.DEFAULT; }
        @Override public LevelLightEngine getLightEngine() { return LevelLightEngine.EMPTY; }
        @Override public int getMinY() { return level.getMinY(); }
        @Override public int getHeight() { return level.getHeight(); }
    }

    private ModelBlockRenderer blockRenderer;

    public static void init() {
        PictureInPictureRendererRegistry.register(context -> new TreePreview());
    }

    /** Queues the model for this frame; {@code blocks} must not be empty or change afterwards. */
    public static void draw(GuiGraphicsExtractor graphics, Map<BlockPos, BlockState> blocks, int left, int top, int size) {
        Minecraft mc = Minecraft.getInstance();
        Bounds modelBounds = Bounds.of(blocks.keySet());
        float turnDegrees = Util.getMillis() % MILLIS_PER_TURN * DEGREES_PER_TURN / MILLIS_PER_TURN;
        ScreenRectangle area = new ScreenRectangle(left, top, size, size);
        graphics.guiRenderState.addPicturesInPictureState(new State(new PreviewBlocks(blocks, mc.level, mc.player.blockPosition()),
            modelBounds, turnDegrees, left, top, left + size, top + size, modelBounds.scaleFor(size), null, area));
    }

    @Override
    public Class<State> getRenderStateClass() {
        return State.class;
    }

    @Override
    protected String getTextureLabel() {
        return "ghostwright tree preview";
    }

    /** Puts the model's origin in the middle of the square instead of at its bottom edge. */
    @Override
    protected float getTranslateY(int height, int guiScale) {
        return height / 2f;
    }

    @Override
    protected void renderToTexture(State state, PoseStack pose, SubmitNodeCollector collector) {
        pose.rotate(Axis.ZP.rotationDegrees(180)); // GUI y points down
        pose.rotate(Axis.XP.rotationDegrees(TILT_DEGREES));
        pose.rotate(Axis.YP.rotationDegrees(state.turnDegrees));
        pose.translate(-state.modelBounds.centerX, -state.modelBounds.centerY, -state.modelBounds.centerZ);
        // ponytail: re-tesselates every frame while the panel is open; keep the quads per tree if huge ones cost frames
        collector.submitCustomGeometry(pose, RenderTypes.cutoutMovingBlock(), (entry, buffer) -> {
            Minecraft mc = Minecraft.getInstance();
            if (blockRenderer == null) blockRenderer = new ModelBlockRenderer(false, true, mc.getBlockColors());
            var models = mc.getModelManager().getBlockStateModelSet();
            PoseStack blockPose = new PoseStack();
            blockPose.last().set(entry);
            for (Map.Entry<BlockPos, BlockState> block : state.blocks.blocks.entrySet()) {
                BlockPos pos = block.getKey();
                BlockState blockState = block.getValue();
                blockRenderer.tesselateBlock((x, y, z, quad, instance) -> {
                    instance.setLightCoords(FULL_BRIGHT);
                    blockPose.pushPose();
                    blockPose.translate(x, y, z);
                    buffer.putBakedQuad(blockPose.last(), quad, instance);
                    blockPose.popPose();
                }, pos.getX(), pos.getY(), pos.getZ(), state.blocks, pos, blockState, models.get(blockState), blockState.getSeed(pos));
            }
        });
    }
}
