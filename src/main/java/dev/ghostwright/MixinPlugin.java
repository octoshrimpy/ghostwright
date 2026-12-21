package dev.ghostwright;

import dev.ghostwright.mixin.DispatcherMixin;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Mixins into Axiom/Buildprint apply only when their target class exists, and the Dispatcher hooks that keep
 * ghost edits out of the real world are verified after application: if any of them matched nothing, ghost mode
 * is refused rather than letting Axiom write to the world or its on-disk history.
 */
public final class MixinPlugin implements IMixinConfigPlugin {
    private static final String[] DISPATCHER_HOOKS = {
        "apply(Lcom/moulberry/axiom/world_modification/BlockOrBiomeBuffer;Z)V",
        "applyBlockBuffer(Lcom/moulberry/axiom/world_modification/BlockBuffer;Z)V",
        "applyBiomeBuffer(Lcom/moulberry/axiom/world_modification/BiomeBuffer;)V",
        "tryLoadHistory(Lcom/moulberry/axiom/world_modification/HistoryIdentifier;)V",
    };

    /** Every handler method in our mixins is named ghostwright$something. */
    private static final String HANDLER_NAME_MARKER = "ghostwright$";

    public static volatile boolean dispatcherHooked;

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!targetClassName.startsWith("com.moulberry.") && !targetClassName.startsWith("com.buildprint.")) return true;
        return MixinPlugin.class.getClassLoader().getResource(targetClassName.replace('.', '/') + ".class") != null;
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!mixinClassName.endsWith(".DispatcherMixin")) return;
        for (String hook : DISPATCHER_HOOKS) if (!calls(targetClass, hook)) return;
        dispatcherHooked = true;
    }

    /** Does the named method exist and call one of our handlers? */
    private static boolean calls(ClassNode targetClass, String nameAndDesc) {
        int parenthesis = nameAndDesc.indexOf('(');
        String name = nameAndDesc.substring(0, parenthesis), descriptor = nameAndDesc.substring(parenthesis);
        for (MethodNode method : targetClass.methods) {
            if (!method.name.equals(name) || !method.desc.equals(descriptor)) continue;
            for (AbstractInsnNode instruction : method.instructions)
                if (instruction instanceof MethodInsnNode call && call.name.contains(HANDLER_NAME_MARKER)) return true;
        }
        return false;
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
