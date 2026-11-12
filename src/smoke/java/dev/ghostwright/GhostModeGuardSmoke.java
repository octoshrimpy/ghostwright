package dev.ghostwright;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.level.GameType;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/** Standalone check that duplicate server ability and game-mode packets do not end a ghost session. */
public final class GhostModeGuardSmoke {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("ghostwright-mode-guard-check-");
        var setGameDir = FabricLoaderImpl.class.getDeclaredMethod("setGameDir", Path.class);
        setGameDir.setAccessible(true);
        setGameDir.invoke(FabricLoaderImpl.INSTANCE, directory);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        var active = GhostMode.class.getDeclaredField("active");
        active.setAccessible(true);
        try {
            checkDuplicateServerStateGuards();
            System.out.println("PASS: duplicate server state packets");
        } catch (Exception | Error failure) {
            failure.printStackTrace(new PrintStream(new FileOutputStream(FileDescriptor.err)));
            throw failure;
        } finally {
            active.setBoolean(null, false);
            try (var files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void checkDuplicateServerStateGuards() throws Exception {
        var active = GhostMode.class.getDeclaredField("active");
        var mode = GhostMode.class.getDeclaredField("savedMode");
        var invulnerable = GhostMode.class.getDeclaredField("savedInvulnerable");
        var flying = GhostMode.class.getDeclaredField("savedFlying");
        var mayfly = GhostMode.class.getDeclaredField("savedMayfly");
        var instabuild = GhostMode.class.getDeclaredField("savedInstabuild");
        var flySpeed = GhostMode.class.getDeclaredField("savedFlySpeed");
        var walkSpeed = GhostMode.class.getDeclaredField("savedWalkSpeed");
        var deferred = GhostMode.class.getDeclaredField("deferred");
        for (var field : new Field[]{active, mode, invulnerable, flying, mayfly, instabuild, flySpeed, walkSpeed, deferred})
            field.setAccessible(true);
        Object[] old = {active.get(null), mode.get(null), invulnerable.get(null), flying.get(null), mayfly.get(null),
            instabuild.get(null), flySpeed.get(null), walkSpeed.get(null)};
        var oldDeferred = new LinkedHashMap<>((Map<?, ?>) deferred.get(null));
        boolean oldExit = Config.INSTANCE.exitOnGameModeChange;
        var abilities = new Abilities();
        try {
            Config.INSTANCE.exitOnGameModeChange = true;
            mode.set(null, GameType.SURVIVAL);
            invulnerable.setBoolean(null, abilities.invulnerable);
            flying.setBoolean(null, abilities.flying);
            mayfly.setBoolean(null, abilities.mayfly);
            instabuild.setBoolean(null, abilities.instabuild);
            flySpeed.setFloat(null, abilities.getFlyingSpeed());
            walkSpeed.setFloat(null, abilities.getWalkingSpeed());
            active.setBoolean(null, true);
            var abilitiesPacket = new ClientboundPlayerAbilitiesPacket(abilities);
            if (!GhostMode.serverAbilities(abilitiesPacket) || !active.getBoolean(null))
                throw new AssertionError("Duplicate abilities packet ended ghost session");
            var modePacket = new ClientboundGameEventPacket(
                ClientboundGameEventPacket.CHANGE_GAME_MODE,
                GameType.SURVIVAL.getId());
            if (!GhostMode.serverGameMode(modePacket) || !active.getBoolean(null))
                throw new AssertionError("Duplicate game-mode packet ended ghost session");
        } finally {
            Config.INSTANCE.exitOnGameModeChange = oldExit;
            active.set(null, old[0]); mode.set(null, old[1]); invulnerable.set(null, old[2]);
            flying.set(null, old[3]); mayfly.set(null, old[4]); instabuild.set(null, old[5]);
            flySpeed.set(null, old[6]); walkSpeed.set(null, old[7]);
            var currentDeferred = (Map) deferred.get(null);
            currentDeferred.clear();
            currentDeferred.putAll(oldDeferred);
        }
    }
}
