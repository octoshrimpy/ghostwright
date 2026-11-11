package dev.ghostwright;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import dev.isxander.yacl3.api.ButtonOption;
import dev.isxander.yacl3.api.ConfigCategory;
import dev.isxander.yacl3.api.LabelOption;
import dev.isxander.yacl3.api.Option;
import dev.isxander.yacl3.api.OptionDescription;
import dev.isxander.yacl3.api.YetAnotherConfigLib;
import dev.isxander.yacl3.api.controller.ColorControllerBuilder;
import dev.isxander.yacl3.api.controller.FloatSliderControllerBuilder;
import dev.isxander.yacl3.api.controller.IntegerSliderControllerBuilder;
import dev.isxander.yacl3.api.controller.StringControllerBuilder;
import dev.isxander.yacl3.api.controller.TickBoxControllerBuilder;
import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

/** JSON config (config/ghostwright.json) plus the YACL screen ModMenu opens. */
public final class Config implements ModMenuApi {
    // Writes config/ghostwright/diag.log (capped at 256 KB) when something overwrites a ghost block
    public boolean diagnostics = true;
    // Safety
    public boolean strictPayloadFirewall = true;
    // Auto-exit
    public boolean exitOnDamage = true;
    public boolean exitOnDeath = true;
    public boolean exitOnDimensionChange = true;
    public boolean exitOnTeleport = true;
    public boolean exitOnGameModeChange = true;
    // Fake creative
    public float flySpeedMultiplier = 1.0f;
    public boolean restorePosition = true;
    public boolean showParkedBody = true;
    public boolean keepGhostInventory = true;
    // Co-op (chat rendezvous): %s = player, %s = payload
    public String whisperCommand = "msg %s %s";
    // Buildprint
    public String blueprintName = "Ghostwright";
    // Ghost blocks in the real world
    public boolean showGhostBlocks = false;
    // Deletion outlines
    public boolean showDeletionOutlines = true;
    public int outlineColor = 0xFFFF2020; // ARGB
    public float lineThickness = 0.05f;   // blocks
    public int outlineDistance = 96;
    public int maxBoxes = 4096;
    public float bakeBudgetMs = 2.0f;
    public boolean outlinesOnlyOutsideGhost = true;

    public static Config INSTANCE = new Config();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("ghostwright.json");

    String blueprintName() {
        return blueprintName == null || blueprintName.isBlank() ? "Ghostwright" : blueprintName.strip();
    }

    /** Hand-edited files can hold anything; keep every value inside its slider range. */
    private void clamp() {
        flySpeedMultiplier = Math.clamp(flySpeedMultiplier, 0.25f, 5f);
        lineThickness = Math.clamp(lineThickness, 0.01f, 0.2f);
        outlineDistance = Math.clamp(outlineDistance, 16, 512);
        maxBoxes = Math.clamp(maxBoxes, 256, 32768);
        bakeBudgetMs = Math.clamp(bakeBudgetMs, 0.5f, 10f);
    }

    static void load() {
        try {
            if (Files.exists(FILE)) INSTANCE = GSON.fromJson(Files.readString(FILE), Config.class);
        } catch (Exception e) {
            Ghostwright.LOG.warn("Bad config, using defaults", e);
        }
        if (INSTANCE == null) INSTANCE = new Config();
        INSTANCE.clamp();
    }

    static void save() {
        INSTANCE.clamp();
        DeletionRenderer.configChanged();
        GhostLayer.refresh();
        try {
            Files.writeString(FILE, GSON.toJson(INSTANCE));
        } catch (Exception e) {
            Ghostwright.LOG.warn("Could not save config", e);
        }
    }

    private static Component tr(String key) {
        return Component.translatable("ghostwright.config." + key);
    }

    private static OptionDescription desc(String key) {
        return OptionDescription.of(tr(key + ".desc"));
    }

    private static Option<Boolean> tick(String key, boolean def, Supplier<Boolean> get, Consumer<Boolean> set) {
        return Option.<Boolean>createBuilder().name(tr(key)).description(desc(key))
            .binding(def, get, set).controller(TickBoxControllerBuilder::create).build();
    }

    /** Button (needs a world) that asks before running. */
    private static ButtonOption confirmButton(String key, Runnable run) {
        return ButtonOption.createBuilder().name(tr(key)).description(desc(key))
            .available(Minecraft.getInstance().level != null)
            .action(screen -> Minecraft.getInstance().setScreenAndShow(new ConfirmScreen(yes -> {
                if (yes) run.run();
                Minecraft.getInstance().setScreenAndShow(screen);
            }, tr(key + ".confirm"), tr(key + ".confirm.desc"))))
            .build();
    }

    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return parent -> {
            Config d = new Config();
            Config c = INSTANCE;
            return YetAnotherConfigLib.createBuilder()
                .title(tr("title"))
                .category(ConfigCategory.createBuilder().name(tr("safety")).tooltip(tr("safety.desc"))
                    .option(LabelOption.create(tr("keybind")))
                    .option(tick("strict", d.strictPayloadFirewall, () -> c.strictPayloadFirewall, v -> c.strictPayloadFirewall = v))
                    .option(Option.<Boolean>createBuilder().name(tr("history"))
                        .description(OptionDescription.of(tr(AxiomBridge.historyAvailable() ? "history.desc" : "history.unavailable")))
                        .binding(true, AxiomBridge::historyAvailable, v -> {})
                        .controller(TickBoxControllerBuilder::create)
                        .available(false)
                        .build())
                    .build())
                .category(ConfigCategory.createBuilder().name(tr("autoexit")).tooltip(tr("autoexit.desc"))
                    .option(tick("exit_damage", d.exitOnDamage, () -> c.exitOnDamage, v -> c.exitOnDamage = v))
                    .option(tick("exit_death", d.exitOnDeath, () -> c.exitOnDeath, v -> c.exitOnDeath = v))
                    .option(tick("exit_dimension", d.exitOnDimensionChange, () -> c.exitOnDimensionChange, v -> c.exitOnDimensionChange = v))
                    .option(tick("exit_teleport", d.exitOnTeleport, () -> c.exitOnTeleport, v -> c.exitOnTeleport = v))
                    .option(tick("exit_gamemode", d.exitOnGameModeChange, () -> c.exitOnGameModeChange, v -> c.exitOnGameModeChange = v))
                    .build())
                .category(ConfigCategory.createBuilder().name(tr("creative")).tooltip(tr("creative.desc"))
                    .option(Option.<Float>createBuilder().name(tr("fly_speed")).description(desc("fly_speed"))
                        .binding(d.flySpeedMultiplier, () -> c.flySpeedMultiplier, v -> c.flySpeedMultiplier = v)
                        .controller(o -> FloatSliderControllerBuilder.create(o).range(0.25f, 5f).step(0.25f))
                        .build())
                    .option(tick("restore_pos", d.restorePosition, () -> c.restorePosition, v -> c.restorePosition = v))
                    .option(tick("show_body", d.showParkedBody, () -> c.showParkedBody, v -> c.showParkedBody = v))
                    .option(tick("keep_ghost_inv", d.keepGhostInventory, () -> c.keepGhostInventory, v -> c.keepGhostInventory = v))
                    .option(confirmButton("clear_ghost_inv", () -> GhostInventory.clearCurrentWorld(Minecraft.getInstance())))
                    .build())
                .category(ConfigCategory.createBuilder().name(tr("buildprint")).tooltip(tr("buildprint.desc"))
                    .option(Option.<String>createBuilder().name(tr("blueprint_name")).description(desc("blueprint_name"))
                        .binding(d.blueprintName, () -> c.blueprintName, v -> c.blueprintName = v)
                        .controller(StringControllerBuilder::create)
                        .build())
                    .build())
                .category(ConfigCategory.createBuilder().name(tr("view")).tooltip(tr("view.desc"))
                    .option(tick("show_blocks", d.showGhostBlocks, () -> c.showGhostBlocks, v -> c.showGhostBlocks = v))
                    .build())
                .category(ConfigCategory.createBuilder().name(tr("outlines")).tooltip(tr("outlines.desc"))
                    .option(tick("outlines_show", d.showDeletionOutlines, () -> c.showDeletionOutlines, v -> c.showDeletionOutlines = v))
                    .option(Option.<Color>createBuilder().name(tr("color")).description(desc("color"))
                        .binding(new Color(d.outlineColor, true), () -> new Color(c.outlineColor, true), v -> c.outlineColor = v.getRGB())
                        .controller(o -> ColorControllerBuilder.create(o).allowAlpha(true))
                        .build())
                    .option(Option.<Float>createBuilder().name(tr("thickness")).description(desc("thickness"))
                        .binding(d.lineThickness, () -> c.lineThickness, v -> c.lineThickness = v)
                        .controller(o -> FloatSliderControllerBuilder.create(o).range(0.01f, 0.2f).step(0.01f))
                        .build())
                    .option(Option.<Integer>createBuilder().name(tr("distance")).description(desc("distance"))
                        .binding(d.outlineDistance, () -> c.outlineDistance, v -> c.outlineDistance = v)
                        .controller(o -> IntegerSliderControllerBuilder.create(o).range(16, 512).step(16))
                        .build())
                    .option(Option.<Integer>createBuilder().name(tr("max_boxes")).description(desc("max_boxes"))
                        .binding(d.maxBoxes, () -> c.maxBoxes, v -> c.maxBoxes = v)
                        .controller(o -> IntegerSliderControllerBuilder.create(o).range(256, 32768).step(256))
                        .build())
                    .option(Option.<Float>createBuilder().name(tr("budget")).description(desc("budget"))
                        .binding(d.bakeBudgetMs, () -> c.bakeBudgetMs, v -> c.bakeBudgetMs = v)
                        .controller(o -> FloatSliderControllerBuilder.create(o).range(0.5f, 10f).step(0.5f))
                        .build())
                    .option(tick("outlines_outside", d.outlinesOnlyOutsideGhost, () -> c.outlinesOnlyOutsideGhost, v -> c.outlinesOnlyOutsideGhost = v))
                    .build())
                .category(ConfigCategory.createBuilder().name(tr("data")).tooltip(tr("data.desc"))
                    .option(confirmButton("clear", () -> GhostLayer.clearCurrentWorld(Minecraft.getInstance())))
                    .build())
                .save(Config::save)
                .build()
                .generateScreen(parent);
        };
    }
}
