package dev.ghostwright.config;

import dev.ghostwright.GhostInventory;
import dev.ghostwright.GhostLayer;
import dev.ghostwright.GhostOperations;
import dev.ghostwright.axiom.AxiomBridge;
import dev.ghostwright.render.DeletionRenderer;

import dev.ghostwright.Ghostwright;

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
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** JSON config (config/ghostwright.json) plus the YACL screen ModMenu opens. */
public final class Config {
    private static final String DEFAULT_BLUEPRINT_NAME = "Ghostwright";

    private static final float MIN_FLY_SPEED = 0.25f, MAX_FLY_SPEED = 5f, FLY_SPEED_STEP = 0.25f;
    private static final int MIN_OUTLINE_DISTANCE = 16, MAX_OUTLINE_DISTANCE = 512, OUTLINE_DISTANCE_STEP = 16;
    public static final int MIN_GHOST_OPACITY = 16, MAX_GHOST_OPACITY = 255;
    private static final int MIN_MAX_BOXES = 256, MAX_MAX_BOXES = 32768, MAX_BOXES_STEP = 256;
    private static final float MIN_BAKE_BUDGET_MS = 0.5f, MAX_BAKE_BUDGET_MS = 10f, BAKE_BUDGET_STEP = 0.5f;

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
    public String blueprintName = DEFAULT_BLUEPRINT_NAME;
    // Ghost blocks in the real world
    public boolean showGhostBlocks = false;
    // Also draw the other slots' cells outside ghost mode; the active slot wins where they overlap
    public boolean showAllSlots = false;
    public boolean treesCollapsed = false;
    public boolean materialsCollapsed = false;
    // Only while ghost view is showing and the active slot has cells
    public boolean easyPlace = false;
    public boolean easyBreak = false;
    // Deletion outlines
    public boolean showDeletionOutlines = true;
    public int outlineColor = 0xFFFF2020; // ARGB
    // The right block in the wrong state (facing, half, ...)
    public int wrongStateColor = 0xFFFFE020; // ARGB; the box uses only the RGB, the frame the full ARGB
    public boolean wrongStateAsFrame = false; // shape cue, for when the colors are hard to tell apart
    public int outlineDistance = 96;
    public int ghostOpacity = 0x90; // alpha of placed ghost blocks, 0-255
    public int maxBoxes = 4096;
    public float bakeBudgetMs = 2.0f;
    public boolean outlinesOnlyOutsideGhost = true;

    public static Config INSTANCE = new Config();

    /** Untouched field initializers; the YACL screen's reset buttons go back to these. */
    private static final Config DEFAULTS = new Config();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("ghostwright.json");

    public String blueprintName() {
        return blueprintName == null || blueprintName.isBlank() ? DEFAULT_BLUEPRINT_NAME : blueprintName.strip();
    }

    /** Hand-edited files can hold anything; keep every value inside its slider range. */
    private void clamp() {
        flySpeedMultiplier = Math.clamp(flySpeedMultiplier, MIN_FLY_SPEED, MAX_FLY_SPEED);
        outlineDistance = Math.clamp(outlineDistance, MIN_OUTLINE_DISTANCE, MAX_OUTLINE_DISTANCE);
        ghostOpacity = Math.clamp(ghostOpacity, MIN_GHOST_OPACITY, MAX_GHOST_OPACITY);
        maxBoxes = Math.clamp(maxBoxes, MIN_MAX_BOXES, MAX_MAX_BOXES);
        bakeBudgetMs = Math.clamp(bakeBudgetMs, MIN_BAKE_BUDGET_MS, MAX_BAKE_BUDGET_MS);
    }

    public static void load() {
        try {
            if (Files.exists(FILE)) INSTANCE = GSON.fromJson(Files.readString(FILE), Config.class);
        } catch (Exception exception) {
            Ghostwright.LOG.warn("Bad config, using defaults", exception);
        }
        if (INSTANCE == null) INSTANCE = new Config();
        INSTANCE.clamp();
    }

    public static void save() {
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

    /** An option bound to one field of {@link #INSTANCE}, resetting to the same field of {@link #DEFAULTS}. */
    private static <T> Option.Builder<T> option(String key, Function<Config, T> read, BiConsumer<Config, T> write) {
        return Option.<T>createBuilder().name(tr(key)).description(desc(key))
            .binding(read.apply(DEFAULTS), () -> read.apply(INSTANCE), value -> write.accept(INSTANCE, value));
    }

    private static Option<Boolean> tick(String key, Function<Config, Boolean> read, BiConsumer<Config, Boolean> write) {
        return option(key, read, write).controller(TickBoxControllerBuilder::create).build();
    }

    private static Option<Integer> intSlider(String key, Function<Config, Integer> read, BiConsumer<Config, Integer> write,
                                             int min, int max, int step) {
        return option(key, read, write)
            .controller(option -> IntegerSliderControllerBuilder.create(option).range(min, max).step(step)).build();
    }

    private static Option<Float> floatSlider(String key, Function<Config, Float> read, BiConsumer<Config, Float> write,
                                             float min, float max, float step) {
        return option(key, read, write)
            .controller(option -> FloatSliderControllerBuilder.create(option).range(min, max).step(step)).build();
    }

    private static ConfigCategory.Builder category(String key) {
        return ConfigCategory.createBuilder().name(tr(key)).tooltip(tr(key + ".desc"));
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
        return YetAnotherConfigLib.createBuilder()
            .title(tr("title"))
            .category(safetyCategory())
            .category(autoExitCategory())
            .category(creativeCategory())
            .category(buildprintCategory())
            .category(viewCategory())
            .category(outlinesCategory())
            .category(dataCategory())
            .save(Config::save)
            .build()
            .generateScreen(parent);
    }

    private static ConfigCategory safetyCategory() {
        String historyStatusKey = !GhostOperations.AXIOM ? "history.standalone"
            : AxiomBridge.historyAvailable() ? "history.desc" : "history.unavailable";
        Component historyStatus = Component.empty().append(tr("history")).append(": ").append(tr(historyStatusKey));
        return category("safety")
            .option(LabelOption.create(tr("keybind")))
            .option(tick("strict", config -> config.strictPayloadFirewall, (config, value) -> config.strictPayloadFirewall = value))
            .option(LabelOption.create(historyStatus))
            .build();
    }

    private static ConfigCategory autoExitCategory() {
        return category("autoexit")
            .option(tick("exit_damage", config -> config.exitOnDamage, (config, value) -> config.exitOnDamage = value))
            .option(tick("exit_death", config -> config.exitOnDeath, (config, value) -> config.exitOnDeath = value))
            .option(tick("exit_dimension", config -> config.exitOnDimensionChange, (config, value) -> config.exitOnDimensionChange = value))
            .option(tick("exit_teleport", config -> config.exitOnTeleport, (config, value) -> config.exitOnTeleport = value))
            .option(tick("exit_gamemode", config -> config.exitOnGameModeChange, (config, value) -> config.exitOnGameModeChange = value))
            .build();
    }

    private static ConfigCategory creativeCategory() {
        return category("creative")
            .option(floatSlider("fly_speed", config -> config.flySpeedMultiplier, (config, value) -> config.flySpeedMultiplier = value,
                MIN_FLY_SPEED, MAX_FLY_SPEED, FLY_SPEED_STEP))
            .option(tick("restore_pos", config -> config.restorePosition, (config, value) -> config.restorePosition = value))
            .option(tick("show_body", config -> config.showParkedBody, (config, value) -> config.showParkedBody = value))
            .option(tick("keep_ghost_inv", config -> config.keepGhostInventory, (config, value) -> config.keepGhostInventory = value))
            .option(confirmButton("clear_ghost_inv", () -> GhostInventory.clearCurrentWorld(Minecraft.getInstance())))
            .build();
    }

    private static ConfigCategory buildprintCategory() {
        return category("buildprint")
            .option(option("blueprint_name", config -> config.blueprintName, (config, value) -> config.blueprintName = value)
                .controller(StringControllerBuilder::create).build())
            .build();
    }

    private static ConfigCategory viewCategory() {
        return category("view")
            .option(tick("show_blocks", config -> config.showGhostBlocks, (config, value) -> config.showGhostBlocks = value))
            .option(tick("show_all_slots", config -> config.showAllSlots, (config, value) -> config.showAllSlots = value))
            .option(tick("easy_place", config -> config.easyPlace, (config, value) -> config.easyPlace = value))
            .option(tick("easy_break", config -> config.easyBreak, (config, value) -> config.easyBreak = value))
            .build();
    }

    private static ConfigCategory outlinesCategory() {
        return category("outlines")
            .option(tick("outlines_show", config -> config.showDeletionOutlines, (config, value) -> config.showDeletionOutlines = value))
            .option(option("color", config -> new Color(config.outlineColor, true), (config, value) -> config.outlineColor = value.getRGB())
                .controller(option -> ColorControllerBuilder.create(option).allowAlpha(true)).build())
            .option(option("wrong_state_color", config -> new Color(config.wrongStateColor, true), (config, value) -> config.wrongStateColor = value.getRGB())
                .controller(option -> ColorControllerBuilder.create(option).allowAlpha(true)).build())
            .option(tick("wrong_state_frame", config -> config.wrongStateAsFrame, (config, value) -> config.wrongStateAsFrame = value))
            .option(intSlider("distance", config -> config.outlineDistance, (config, value) -> config.outlineDistance = value,
                MIN_OUTLINE_DISTANCE, MAX_OUTLINE_DISTANCE, OUTLINE_DISTANCE_STEP))
            .option(intSlider("max_boxes", config -> config.maxBoxes, (config, value) -> config.maxBoxes = value,
                MIN_MAX_BOXES, MAX_MAX_BOXES, MAX_BOXES_STEP))
            .option(floatSlider("budget", config -> config.bakeBudgetMs, (config, value) -> config.bakeBudgetMs = value,
                MIN_BAKE_BUDGET_MS, MAX_BAKE_BUDGET_MS, BAKE_BUDGET_STEP))
            .option(tick("outlines_outside", config -> config.outlinesOnlyOutsideGhost, (config, value) -> config.outlinesOnlyOutsideGhost = value))
            .build();
    }

    private static ConfigCategory dataCategory() {
        return category("data")
            .option(confirmButton("clear", () -> GhostLayer.clearCurrentWorld(Minecraft.getInstance())))
            .build();
    }
}
