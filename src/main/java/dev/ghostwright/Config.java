package dev.ghostwright;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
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
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** JSON config (config/ghostwright.json) plus the YACL screen ModMenu opens. */
public final class Config {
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
    // UDP port for links, 0 = random. Set it and forward it on your router when /ghostwright nat says punching can't work.
    public int linkPort = 0;
    // Buildprint
    public String blueprintName = "Ghostwright";
    // Ghost blocks in the real world
    public boolean showGhostBlocks = false;
    // Also draw the other slots' cells outside ghost mode; the active slot wins where they overlap
    public boolean showAllSlots = false;
    // Only while ghost view is showing and the active slot has cells
    public boolean easyPlace = false;
    public boolean easyBreak = false;
    // Deletion outlines
    public boolean showDeletionOutlines = true;
    public int outlineColor = 0xFFFF2020; // ARGB
    public int outlineDistance = 96;
    public int ghostOpacity = 0x90; // alpha of placed ghost blocks, 0-255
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
        outlineDistance = Math.clamp(outlineDistance, 16, 512);
        ghostOpacity = Math.clamp(ghostOpacity, 16, 255);
        maxBoxes = Math.clamp(maxBoxes, 256, 32768);
        bakeBudgetMs = Math.clamp(bakeBudgetMs, 0.5f, 10f);
    }

    static void load() {
        try {
            if (Files.exists(FILE)) INSTANCE = GSON.fromJson(Files.readString(FILE), Config.class);
        } catch (Exception exception) {
            Ghostwright.LOG.warn("Bad config, using defaults", exception);
        }
        if (INSTANCE == null) INSTANCE = new Config();
        INSTANCE.clamp();
    }

    static void save() {
        INSTANCE.clamp();
        DeletionRenderer.configChanged();
        GhostLayer.viewSettingChanged();
        try {
            Files.writeString(FILE, GSON.toJson(INSTANCE));
        } catch (Exception exception) {
            Ghostwright.LOG.warn("Could not save config", exception);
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

    static Screen screen(Screen parent) {
        Config defaults = new Config();
        Config current = INSTANCE;
        return YetAnotherConfigLib.createBuilder()
            .title(tr("title"))
            .category(ConfigCategory.createBuilder().name(tr("safety")).tooltip(tr("safety.desc"))
                .option(LabelOption.create(tr("keybind")))
                .option(tick("strict", defaults.strictPayloadFirewall, () -> current.strictPayloadFirewall, value -> current.strictPayloadFirewall = value))
                .option(Option.<Boolean>createBuilder().name(tr("history"))
                    .description(OptionDescription.of(tr(!GhostOperations.AXIOM ? "history.standalone" : AxiomBridge.historyAvailable() ? "history.desc" : "history.unavailable")))
                    .binding(true, AxiomBridge::historyAvailable, value -> {})
                    .controller(TickBoxControllerBuilder::create)
                    .available(false)
                    .build())
                .build())
            .category(ConfigCategory.createBuilder().name(tr("autoexit")).tooltip(tr("autoexit.desc"))
                .option(tick("exit_damage", defaults.exitOnDamage, () -> current.exitOnDamage, value -> current.exitOnDamage = value))
                .option(tick("exit_death", defaults.exitOnDeath, () -> current.exitOnDeath, value -> current.exitOnDeath = value))
                .option(tick("exit_dimension", defaults.exitOnDimensionChange, () -> current.exitOnDimensionChange, value -> current.exitOnDimensionChange = value))
                .option(tick("exit_teleport", defaults.exitOnTeleport, () -> current.exitOnTeleport, value -> current.exitOnTeleport = value))
                .option(tick("exit_gamemode", defaults.exitOnGameModeChange, () -> current.exitOnGameModeChange, value -> current.exitOnGameModeChange = value))
                .build())
            .category(ConfigCategory.createBuilder().name(tr("creative")).tooltip(tr("creative.desc"))
                .option(Option.<Float>createBuilder().name(tr("fly_speed")).description(desc("fly_speed"))
                    .binding(defaults.flySpeedMultiplier, () -> current.flySpeedMultiplier, value -> current.flySpeedMultiplier = value)
                    .controller(option -> FloatSliderControllerBuilder.create(option).range(0.25f, 5f).step(0.25f))
                    .build())
                .option(tick("restore_pos", defaults.restorePosition, () -> current.restorePosition, value -> current.restorePosition = value))
                .option(tick("show_body", defaults.showParkedBody, () -> current.showParkedBody, value -> current.showParkedBody = value))
                .option(tick("keep_ghost_inv", defaults.keepGhostInventory, () -> current.keepGhostInventory, value -> current.keepGhostInventory = value))
                .option(confirmButton("clear_ghost_inv", () -> GhostInventory.clearCurrentWorld(Minecraft.getInstance())))
                .build())
            .category(ConfigCategory.createBuilder().name(tr("buildprint")).tooltip(tr("buildprint.desc"))
                .option(Option.<String>createBuilder().name(tr("blueprint_name")).description(desc("blueprint_name"))
                    .binding(defaults.blueprintName, () -> current.blueprintName, value -> current.blueprintName = value)
                    .controller(StringControllerBuilder::create)
                    .build())
                .build())
            .category(ConfigCategory.createBuilder().name(tr("view")).tooltip(tr("view.desc"))
                .option(tick("show_blocks", defaults.showGhostBlocks, () -> current.showGhostBlocks, value -> current.showGhostBlocks = value))
                .option(tick("show_all_slots", defaults.showAllSlots, () -> current.showAllSlots, value -> current.showAllSlots = value))
                .option(tick("easy_place", defaults.easyPlace, () -> current.easyPlace, value -> current.easyPlace = value))
                .option(tick("easy_break", defaults.easyBreak, () -> current.easyBreak, value -> current.easyBreak = value))
                .build())
            .category(ConfigCategory.createBuilder().name(tr("outlines")).tooltip(tr("outlines.desc"))
                .option(tick("outlines_show", defaults.showDeletionOutlines, () -> current.showDeletionOutlines, value -> current.showDeletionOutlines = value))
                .option(Option.<Color>createBuilder().name(tr("color")).description(desc("color"))
                    .binding(new Color(defaults.outlineColor, true), () -> new Color(current.outlineColor, true), value -> current.outlineColor = value.getRGB())
                    .controller(option -> ColorControllerBuilder.create(option).allowAlpha(true))
                    .build())
                .option(Option.<Integer>createBuilder().name(tr("distance")).description(desc("distance"))
                    .binding(defaults.outlineDistance, () -> current.outlineDistance, value -> current.outlineDistance = value)
                    .controller(option -> IntegerSliderControllerBuilder.create(option).range(16, 512).step(16))
                    .build())
                .option(Option.<Integer>createBuilder().name(tr("max_boxes")).description(desc("max_boxes"))
                    .binding(defaults.maxBoxes, () -> current.maxBoxes, value -> current.maxBoxes = value)
                    .controller(option -> IntegerSliderControllerBuilder.create(option).range(256, 32768).step(256))
                    .build())
                .option(Option.<Float>createBuilder().name(tr("budget")).description(desc("budget"))
                    .binding(defaults.bakeBudgetMs, () -> current.bakeBudgetMs, value -> current.bakeBudgetMs = value)
                    .controller(option -> FloatSliderControllerBuilder.create(option).range(0.5f, 10f).step(0.5f))
                    .build())
                .option(tick("outlines_outside", defaults.outlinesOnlyOutsideGhost, () -> current.outlinesOnlyOutsideGhost, value -> current.outlinesOnlyOutsideGhost = value))
                .build())
            .category(ConfigCategory.createBuilder().name(tr("data")).tooltip(tr("data.desc"))
                .option(confirmButton("clear", () -> GhostLayer.clearCurrentWorld(Minecraft.getInstance())))
                .build())
            .save(Config::save)
            .build()
            .generateScreen(parent);
    }
}
