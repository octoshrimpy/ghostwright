package dev.ghostwright;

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
    private static KeyMapping operations;
    static KeyMapping quickSettings;

    /** Runs before Axiom sees the shared default N key. Text fields keep their normal keyboard input. */
    public static boolean openOperations(KeyEvent event) {
        if (operations == null || !operations.matches(event) || event.hasControlDown() || event.hasAltDown()) return false;
        return openOperations();
    }

    static boolean openOperations() {
        Minecraft mc = Minecraft.getInstance();
        if (!GhostMode.active() || mc.player == null || mc.level == null || mc.gui.screen() != null) return false;
        if (GhostOperations.AXIOM && AxiomOperations.typing()) return false;
        AxiomBridge.closeEditor();
        mc.setScreenAndShow(new GhostOperationsScreen());
        return true;
    }

    @Override
    public void onInitializeClient() {
        Config.load();
        AxiomBridge.init();
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("ghostwright", "main"));
        KeyMapping toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.toggle", InputConstants.KEY_G, category));
        KeyMapping showBlocks = KeyMappingHelper.registerKeyMapping(
            new KeyMapping("key.ghostwright.show_blocks", InputConstants.UNKNOWN.getValue(), category));
        operations = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.operations", InputConstants.KEY_N, category));

        quickSettings = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.quick_settings", InputConstants.KEY_LALT, category));
        Materials.init(KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ghostwright.materials", InputConstants.KEY_M, category)));

        // before handleKeybinds, so the wand's middle-click wins over pick-block (and Axiom's infinite-reach pick)
        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            if (!GhostSelection.wand(mc)) return;
            while (mc.options.keyAttack.consumeClick()) GhostWand.click(0);
            if (!GhostWand.ctrl()) while (mc.options.keyUse.consumeClick()) GhostWand.click(1);
            while (mc.options.keyPickItem.consumeClick()) GhostWand.click(2);
        });
        ScreenEvents.AFTER_INIT.register((mc, screen, width, height) -> GhostBook.offerImport(mc, screen, width, height));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (toggle.consumeClick()) GhostMode.toggle(mc);
            GhostBook.tickPreview(mc);
            while (showBlocks.consumeClick()) {
                Config.INSTANCE.showGhostBlocks = !Config.INSTANCE.showGhostBlocks;
                Config.save(); // also re-syncs the level
                if (mc.player != null) mc.player.sendOverlayMessage(Component.translatable(
                    Config.INSTANCE.showGhostBlocks ? "ghostwright.show_blocks.on" : "ghostwright.show_blocks.off", GhostLayer.slot()));
            }
            while (operations.consumeClick()) openOperations();
            if (quickSettings.isDown() && mc.player != null && mc.level != null && mc.gui.screen() == null) mc.setScreenAndShow(new QuickSettingsScreen());
            GhostMode.tick(mc);
            GhostLayer.tick(mc);
            Materials.tick(mc);
            EasyPlace.tick(mc);
            Session.sendState(mc);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, mc) -> {
            GhostMode.drop(); // saves the ghost inventory
            GhostInventory.unload();
            GhostLayer.unload();
            Link.reset();
        });
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
            GhostLayer.chunkLoaded(level, chunk.getPos().x(), chunk.getPos().z());
            DeletionRenderer.chunkLoaded(level, chunk.getPos().x(), chunk.getPos().z());
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> Link.register(dispatcher));
        ClientReceiveMessageEvents.ALLOW_CHAT.register((msg, signed, profile, bound, time) -> !Link.onChat(msg, profile == null ? null : profile.name()));
        ClientReceiveMessageEvents.ALLOW_GAME.register((msg, overlay) -> !Link.onChat(msg, null));
        LevelRenderEvents.END_MAIN.register(context -> { DeletionRenderer.render(context); GhostSelection.render(context); }); // BEFORE_GIZMOS runs at submit time, before the main pass clears the target
    }
}
