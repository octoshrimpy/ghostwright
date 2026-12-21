package dev.ghostwright;

import dev.ghostwright.coop.Link;
import dev.ghostwright.coop.Session;

import dev.ghostwright.axiom.AxiomBridge;
import dev.ghostwright.axiom.AxiomOperations;
import dev.ghostwright.config.Config;
import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.render.TreePreview;
import dev.ghostwright.ui.GhostIndicator;
import dev.ghostwright.ui.GhostOperationsScreen;
import dev.ghostwright.ui.QuickSettingsBar;
import dev.ghostwright.ui.TreePanel;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Ghostwright implements ClientModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("ghostwright");

    /** Button numbers GhostWand.click takes, matching the mouse buttons they stand for. */
    public static final int BUTTON_ATTACK = 0;
    public static final int BUTTON_USE = 1;
    public static final int BUTTON_PICK = 2;

    private static KeyMapping operations;
    private static KeyMapping toggleKey;
    private static KeyMapping showBlocksKey;
    private static KeyMapping materialsKey;
    public static KeyMapping quickSettings;

    /** Runs before Axiom sees the shared default N key. Text fields keep their normal keyboard input. */
    public static boolean openOperationsOnKey(KeyEvent event) {
        if (operations == null || !operations.matches(event) || event.hasControlDown() || event.hasAltDown()) return false;
        return openOperationsScreen();
    }

    static boolean openOperationsScreen() {
        Minecraft minecraft = Minecraft.getInstance();
        if (!GhostMode.active() || minecraft.player == null || minecraft.level == null || minecraft.gui.screen() != null) return false;
        if (GhostOperations.AXIOM && AxiomOperations.typing()) return false;
        AxiomBridge.closeEditor();
        minecraft.setScreenAndShow(new GhostOperationsScreen());
        return true;
    }

    @Override
    public void onInitializeClient() {
        Config.load();
        AxiomBridge.init();
        registerKeys();
        QuickSettingsBar.init();
        GhostIndicator.init();
        TreePanel.init();
        TreePreview.init();
        Materials.init(materialsKey);
        registerTickHandlers();
        ScreenEvents.AFTER_INIT.register((minecraft, screen, width, height) -> GhostBook.offerImport(minecraft, screen, width, height));
        registerNetworkEvents();
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            GhostLayer.chunkLoaded(level, chunk.getPos().x(), chunk.getPos().z());
            DeletionRenderer.chunkLoaded(level, chunk.getPos().x(), chunk.getPos().z());
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(GhostEntities::render); // entities are drawn from submits, which END_MAIN is too late for
        LevelRenderEvents.END_MAIN.register(context -> { DeletionRenderer.render(context); GhostSelection.render(context); }); // BEFORE_GIZMOS runs at submit time, before the main pass clears the target
    }

    private static void registerKeys() {
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("ghostwright", "main"));
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.toggle", InputConstants.KEY_G, category));
        showBlocksKey = KeyMappingHelper.registerKeyMapping(
            new KeyMapping("key.ghostwright.show_blocks", InputConstants.UNKNOWN.getValue(), category));
        operations = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.operations", InputConstants.KEY_N, category));
        quickSettings = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.quick_settings", InputConstants.KEY_LALT, category));
        materialsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.materials", InputConstants.KEY_M, category));
    }

    private static void registerTickHandlers() {
        // before handleKeybinds, so the wand's middle-click wins over pick-block (and Axiom's infinite-reach pick)
        ClientTickEvents.START_CLIENT_TICK.register(minecraft -> {
            if (!GhostSelection.wand(minecraft)) return;
            while (minecraft.options.keyAttack.consumeClick()) GhostWand.click(BUTTON_ATTACK);
            if (!GhostWand.ctrl()) while (minecraft.options.keyUse.consumeClick()) GhostWand.click(BUTTON_USE);
            while (minecraft.options.keyPickItem.consumeClick()) GhostWand.click(BUTTON_PICK);
        });
        ClientTickEvents.END_CLIENT_TICK.register(minecraft -> {
            while (toggleKey.consumeClick()) GhostMode.toggle(minecraft);
            GhostBook.tickPreview(minecraft);
            while (showBlocksKey.consumeClick()) toggleShowGhostBlocks(minecraft);
            while (operations.consumeClick()) openOperationsScreen();
            QuickSettingsBar.tick(minecraft);
            TreePanel.tick(minecraft);
            GhostMode.tick(minecraft);
            TreePlacer.tick(minecraft);
            GhostLayer.tick(minecraft);
            Materials.tick(minecraft);
            EasyPlace.tick(minecraft);
            Session.sendState(minecraft);
        });
    }

    private static void toggleShowGhostBlocks(Minecraft minecraft) {
        Config.INSTANCE.showGhostBlocks = !Config.INSTANCE.showGhostBlocks;
        Config.save(); // also re-syncs the level
        if (minecraft.player != null) minecraft.player.sendOverlayMessage(Component.translatable(
            Config.INSTANCE.showGhostBlocks ? "ghostwright.show_blocks.on" : "ghostwright.show_blocks.off", GhostLayer.slot()));
    }

    private static void registerNetworkEvents() {
        ClientPlayConnectionEvents.DISCONNECT.register((handler, minecraft) -> {
            GhostMode.drop(); // saves the ghost inventory
            GhostInventory.unload();
            GhostLayer.unload();
            Link.reset();
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> Link.register(dispatcher));
        ClientReceiveMessageEvents.ALLOW_CHAT.register((message, signed, profile, bound, time) -> !Link.onChat(message, profile == null ? null : profile.name()));
        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> !Link.onChat(message, null));
    }
}
