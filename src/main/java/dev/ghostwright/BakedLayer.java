package dev.ghostwright;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;

/** One quad vertex buffer on the GPU plus the cached draw call that reads it. */
final class BakedLayer {
    private GpuBuffer vertices;
    private int indexCount;
    private StagedVertexBuffer.ExecuteInfo drawInfo;
    private GpuBuffer drawInfoIndexBuffer;

    /** A pass drawing onto the main render target, color and depth, without clearing. */
    static RenderPass openMainTargetPass(Supplier<String> label) {
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(
            label, target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty());
    }

    boolean isEmpty() {
        return vertices == null;
    }

    int indexCount() {
        return indexCount;
    }

    void upload(MeshData mesh, Supplier<String> label) {
        indexCount = mesh.drawState().indexCount();
        vertices = RenderSystem.getDevice().createBuffer(label, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer());
    }

    void free() {
        if (vertices != null) vertices.close();
        vertices = null;
        drawInfo = null;
        indexCount = 0;
    }

    /** @param indexBuffer the shared sequential quad indices, at least {@link #indexCount()} long */
    void draw(PreparedRenderType renderType, RenderPass pass, GpuBuffer indexBuffer, RenderSystem.AutoStorageIndexBuffer sequentialIndices) {
        if (drawInfo == null || drawInfoIndexBuffer != indexBuffer) {
            drawInfo = new StagedVertexBuffer.ExecuteInfo(vertices, indexBuffer, sequentialIndices.type(), 0, 0, indexCount, PrimitiveTopology.QUADS);
            drawInfoIndexBuffer = indexBuffer;
        }
        renderType.drawFromBuffer(drawInfo, pass);
    }
}
