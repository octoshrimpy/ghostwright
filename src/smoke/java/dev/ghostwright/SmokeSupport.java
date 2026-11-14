package dev.ghostwright;

import java.nio.file.Path;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/** Shared setup and assertions for the standalone smoke checks. */
public final class SmokeSupport {
    private SmokeSupport() {}

    /** Points Fabric at a scratch game dir and boots the registries so vanilla classes can be built without a client. */
    public static void bootstrap(Path gameDirectory) throws Exception {
        var setGameDir = FabricLoaderImpl.class.getDeclaredMethod("setGameDir", Path.class);
        setGameDir.setAccessible(true);
        setGameDir.invoke(FabricLoaderImpl.INSTANCE, gameDirectory);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    public static void require(boolean condition, String failureMessage) {
        if (!condition) throw new AssertionError(failureMessage);
    }
}
