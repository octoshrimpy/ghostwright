package dev.ghostwright.render;

import dev.ghostwright.Ghostwright;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;

/**
 * Lets the vanilla entity renderers draw translucent without knowing it. Every submit passes through a proxy that
 * swaps the render type for its entityTranslucent twin (same texture) and scales the alpha of whatever colour the
 * renderer hands over: model tints, painting vertices and the quads of block models.
 * A proxy keeps this independent of which submit methods a renderer happens to call.
 */
public final class TranslucentSubmits implements InvocationHandler {
    private static final int ALPHA_SHIFT = 24;
    private static final int RGB_MASK = 0xFFFFFF;
    private static final int MODEL_TINT_ARGUMENT = 6;
    private static final int MODEL_SUBMIT_ARGUMENT_COUNT = 9;
    private static final int COLORED_VERTEX_ARGUMENT_COUNT = 11;
    private static final int COLORED_VERTEX_COLOR_ARGUMENT = 3;
    private static final Direction[] FACES_AND_UNCULLED = {null, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

    private static final Map<RenderType, RenderType> twins = new IdentityHashMap<>();
    private static Field stateField;
    private static Field texturesField;

    static {
        try {
            stateField = RenderType.class.getDeclaredField("state");
            stateField.setAccessible(true);
            texturesField = stateField.getType().getDeclaredField("textures");
            texturesField.setAccessible(true);
        } catch (ReflectiveOperationException exception) {
            Ghostwright.LOG.warn("Ghost entities will not be translucent: render type internals changed", exception);
        }
    }

    private final Object target;
    private final int opacity;

    private TranslucentSubmits(Object target, int opacity) {
        this.target = target;
        this.opacity = opacity;
    }

    public static SubmitNodeCollector wrap(SubmitNodeCollector collector, int opacity) {
        return proxy(SubmitNodeCollector.class, collector, opacity);
    }

    private static <T> T proxy(Class<T> type, T target, int opacity) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new TranslucentSubmits(target, opacity)));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
        String name = method.getName();
        if (arguments == null) arguments = new Object[0];
        if (name.equals("submitShadow") || name.equals("submitNameTag")) return null;
        if (name.equals("submitBlockModel")) {
            submitBlockModelAsGeometry((SubmitNodeCollector) proxy, arguments);
            return null;
        }
        for (int index = 0; index < arguments.length; index++) {
            if (arguments[index] instanceof RenderType type) arguments[index] = translucentTwin(type);
        }
        if (name.equals("submitCustomGeometry")) {
            SubmitNodeCollector.CustomGeometryRenderer original = (SubmitNodeCollector.CustomGeometryRenderer) arguments[2];
            arguments[2] = (SubmitNodeCollector.CustomGeometryRenderer) (pose, buffer) ->
                original.render(pose, proxy(VertexConsumer.class, buffer, opacity));
        } else if (name.equals("submitModel") && !method.isDefault() && arguments.length == MODEL_SUBMIT_ARGUMENT_COUNT) {
            arguments[MODEL_TINT_ARGUMENT] = scaleAlpha((int) arguments[MODEL_TINT_ARGUMENT]);
        } else if (name.equals("setColor") && arguments.length == 1 && arguments[0] instanceof Integer color) {
            arguments[0] = scaleAlpha(color);
        } else if (name.equals("setColor") && arguments.length == 4 && arguments[0] instanceof Integer) {
            arguments[3] = (int) arguments[3] * opacity / 255;
        } else if (name.equals("addVertex") && arguments.length == COLORED_VERTEX_ARGUMENT_COUNT) {
            arguments[COLORED_VERTEX_COLOR_ARGUMENT] = scaleAlpha((int) arguments[COLORED_VERTEX_COLOR_ARGUMENT]);
        }
        Object result = method.isDefault() ? InvocationHandler.invokeDefault(proxy, method, arguments) : callTarget(method, arguments);
        if (result == target) return proxy;
        if (result instanceof OrderedSubmitNodeCollector ordered) return proxy(OrderedSubmitNodeCollector.class, ordered, opacity);
        return result;
    }

    private Object callTarget(Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private int scaleAlpha(int argb) {
        return (argb & RGB_MASK) | ((argb >>> ALPHA_SHIFT) * opacity / 255) << ALPHA_SHIFT;
    }

    /**
     * Block models take no alpha, so they are re-emitted as custom geometry with the colour carrying it.
     * ponytail: ignores per-layer tints, which the entities here (item frames) do not use; read them from {@code tints} if one needs it.
     */
    private static void submitBlockModelAsGeometry(SubmitNodeCollector collector, Object[] arguments) {
        PoseStack pose = (PoseStack) arguments[0];
        RenderType type = (RenderType) arguments[1];
        @SuppressWarnings("unchecked") List<BlockStateModelPart> parts = (List<BlockStateModelPart>) arguments[2];
        int light = (int) arguments[4], overlay = (int) arguments[5];
        collector.submitCustomGeometry(pose, type, (entry, buffer) -> {
            QuadInstance quadInstance = new QuadInstance();
            quadInstance.setLightCoords(light);
            quadInstance.setOverlayCoords(overlay);
            quadInstance.setColor(-1);
            for (BlockStateModelPart part : parts)
                for (Direction face : FACES_AND_UNCULLED)
                    for (BakedQuad quad : part.getQuads(face)) buffer.putBakedQuad(entry, quad, quadInstance);
        });
    }

    private static RenderType translucentTwin(RenderType type) {
        return twins.computeIfAbsent(type, TranslucentSubmits::lookUpTwin);
    }

    /** The render type's first texture is the one the entity renderer chose; reuse it with a translucent pipeline. */
    private static RenderType lookUpTwin(RenderType type) {
        if (stateField == null || texturesField == null) return type;
        try {
            Map<?, ?> textures = (Map<?, ?>) texturesField.get(stateField.get(type));
            for (Object binding : textures.values()) {
                Method location = binding.getClass().getDeclaredMethod("location");
                location.setAccessible(true);
                return RenderTypes.entityTranslucent((Identifier) location.invoke(binding));
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            Ghostwright.LOG.warn("Could not make {} translucent", type, exception);
        }
        return type;
    }
}
