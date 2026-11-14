package dev.ghostwright;

import dev.ghostwright.config.Config;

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

/** Standalone check that duplicate server ability and game-mode packets do not end a ghost session. */
public final class GhostModeGuardSmoke {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("ghostwright-mode-guard-check-");
        SmokeSupport.bootstrap(directory);

        try {
            checkDuplicateServerStateGuards();
            System.out.println("PASS: duplicate server state packets");
        } catch (Exception | Error failure) {
            failure.printStackTrace(new PrintStream(new FileOutputStream(FileDescriptor.err)));
            throw failure;
        } finally {
            privateField("active").setBoolean(null, false);
            try (var files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static Field privateField(String name) throws Exception {
        Field field = GhostMode.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void checkDuplicateServerStateGuards() throws Exception {
        Field activeField = privateField("active");
        Field savedModeField = privateField("savedMode");
        Field savedAbilitiesField = privateField("savedAbilities");
        Field deferredField = privateField("deferred");

        Object originalActive = activeField.get(null);
        Object originalSavedMode = savedModeField.get(null);
        Object originalSavedAbilities = savedAbilitiesField.get(null);
        var originalDeferred = new LinkedHashMap<>((Map<?, ?>) deferredField.get(null));
        boolean originalExitOnGameModeChange = Config.INSTANCE.exitOnGameModeChange;
        var abilities = new Abilities();
        try {
            Config.INSTANCE.exitOnGameModeChange = true;
            savedModeField.set(null, GameType.SURVIVAL);
            savedAbilitiesField.set(null, GhostMode.SavedAbilities.capture(abilities));
            activeField.setBoolean(null, true);

            var abilitiesPacket = new ClientboundPlayerAbilitiesPacket(abilities);
            SmokeSupport.require(GhostMode.serverAbilities(abilitiesPacket) && activeField.getBoolean(null),
                "Duplicate abilities packet ended ghost session");
            var modePacket = new ClientboundGameEventPacket(
                ClientboundGameEventPacket.CHANGE_GAME_MODE,
                GameType.SURVIVAL.getId());
            SmokeSupport.require(GhostMode.serverGameMode(modePacket) && activeField.getBoolean(null),
                "Duplicate game-mode packet ended ghost session");
        } finally {
            Config.INSTANCE.exitOnGameModeChange = originalExitOnGameModeChange;
            activeField.set(null, originalActive);
            savedModeField.set(null, originalSavedMode);
            savedAbilitiesField.set(null, originalSavedAbilities);
            var currentDeferred = (Map) deferredField.get(null);
            currentDeferred.clear();
            currentDeferred.putAll(originalDeferred);
        }
    }
}
