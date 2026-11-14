package dev.ghostwright.config;

import static dev.ghostwright.SmokeSupport.require;

import dev.ghostwright.SmokeSupport;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

/** Config file loading: out-of-range values are clamped, bad files fall back to defaults, saves round-trip. */
public final class ConfigSmoke {
    public static void main(String[] args) throws Exception {
        try {
            run();
        } catch (Exception | Error failure) {
            failure.printStackTrace(new PrintStream(new FileOutputStream(FileDescriptor.err)));
            throw failure;
        }
    }

    private static void run() throws Exception {
        SmokeSupport.bootstrap(Files.createTempDirectory("ghostwright-config-check-"));
        Path configFile = FabricLoader.getInstance().getConfigDir().resolve("ghostwright.json");
        Files.createDirectories(configFile.getParent());

        Files.writeString(configFile, "{\"flySpeedMultiplier\": 99, \"ghostOpacity\": 0, \"outlineDistance\": 100000,"
            + " \"maxBoxes\": -5, \"bakeBudgetMs\": 50, \"blueprintName\": \"  \"}");
        Config.load();
        require(Config.INSTANCE.flySpeedMultiplier == 5f, "fly speed clamped to max");
        require(Config.INSTANCE.ghostOpacity == Config.MIN_GHOST_OPACITY, "opacity clamped to min");
        require(Config.INSTANCE.outlineDistance == 512, "outline distance clamped to max");
        require(Config.INSTANCE.maxBoxes == 256, "max boxes clamped to min");
        require(Config.INSTANCE.bakeBudgetMs == 10f, "bake budget clamped to max");
        require(Config.INSTANCE.blueprintName().equals("Ghostwright"), "blank blueprint name falls back to the default");
        require(Config.INSTANCE.exitOnDamage, "fields missing from the file keep their defaults");

        Files.writeString(configFile, "{not json");
        Config.INSTANCE = new Config();
        Config.load();
        require(Config.INSTANCE.flySpeedMultiplier == 1.0f, "unparseable file leaves the defaults in place");

        Config.INSTANCE.blueprintName = "  Castle ";
        Config.INSTANCE.easyPlace = true;
        Config.save();
        Config.INSTANCE = new Config();
        Config.load();
        require(Config.INSTANCE.easyPlace && Config.INSTANCE.blueprintName().equals("Castle"), "saved values survive a reload");
        System.out.println("PASS: config");
    }
}
