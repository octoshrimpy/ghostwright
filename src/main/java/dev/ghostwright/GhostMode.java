package dev.ghostwright;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WritableBookContent;
import java.util.LinkedHashMap;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.*;
import net.minecraft.network.protocol.configuration.ServerboundAcceptCodeOfConductPacket;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ServerboundSelectKnownPacks;
import net.minecraft.network.protocol.cookie.ServerboundCookieResponsePacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Client-local fake creative. Everything it changes is local and restored on exit. */
public final class GhostMode {
    private static volatile boolean active;

    // Serverbound packets that may pass while active; everything else is dropped.
    private static final Set<Class<?>> ALLOWED = Set.of(
        ServerboundKeepAlivePacket.class, ServerboundPongPacket.class, ServerboundClientInformationPacket.class,
        ServerboundResourcePackPacket.class, ServerboundCookieResponsePacket.class,
        ServerboundFinishConfigurationPacket.class, ServerboundSelectKnownPacks.class,
        ServerboundAcceptCodeOfConductPacket.class,
        ServerboundChatPacket.class, ServerboundChatCommandPacket.class, ServerboundChatCommandSignedPacket.class,
        ServerboundChatAckPacket.class, ServerboundChatSessionUpdatePacket.class, ServerboundCommandSuggestionPacket.class,
        ServerboundChunkBatchReceivedPacket.class, ServerboundConfigurationAcknowledgedPacket.class,
        ServerboundClientTickEndPacket.class, ServerboundPlayerLoadedPacket.class, ServerboundClientCommandPacket.class);

    private static GameType savedMode, savedPrevMode;
    private static boolean savedInvulnerable, savedFlying, savedMayfly, savedInstabuild, savedMayBuild;
    private static float savedFlySpeed, savedWalkSpeed;
    private static ItemStack[] savedInv;
    private static int savedSlot;
    private static ItemStack savedCarried = ItemStack.EMPTY;
    private static ParkedBody body;
    /** Real inventory packets held while active; replayed in order on exit so the server's latest state wins. */
    // ponytail: unbounded; fine for slot/content traffic, coalesce per container if long sessions ever bloat it
    private static final ArrayList<Packet<ClientGamePacketListener>> heldInventory = new ArrayList<>();
    private static Vec3 savedPos;
    private static float savedYRot, savedXRot;
    private static ResourceKey<Level> savedDim;
    /** Seat the server still has us on (the dismount packet is firewalled); remounted locally on exit. */
    private static Entity vehicle;
    /** Server packets held back while active (auto-exit off for them); replayed in order on exit, latest per type. */
    private static final LinkedHashMap<Class<?>, Packet<ClientGamePacketListener>> deferred = new LinkedHashMap<>();

    public static boolean active() {
        return active;
    }

    /** The real inventory: the copy saved on entry while ghost mode has swapped it out. */
    static ItemStack[] realInventory(LocalPlayer player) {
        if (active && savedInv != null) return savedInv;
        Inventory inventory = player.getInventory();
        ItemStack[] all = new ItemStack[inventory.getContainerSize()];
        for (int slotIndex = 0; slotIndex < all.length; slotIndex++) all[slotIndex] = inventory.getItem(slotIndex);
        return all;
    }

    /** Connection firewall. Only serverbound packets are filtered, so the integrated server is untouched. */
    public static boolean allowed(Packet<?> packet) {
        if (packet.type().flow() != PacketFlow.SERVERBOUND) return true;
        if (sendingBook && packet instanceof ServerboundEditBookPacket) return true;
        if (ALLOWED.contains(packet.getClass())) return true;
        if (packet instanceof ServerboundCustomPayloadPacket payloadPacket) {
            String namespace = payloadPacket.payload().type().id().getNamespace();
            return Config.INSTANCE.strictPayloadFirewall ? namespace.equals("minecraft") : !namespace.equals("axiom");
        }
        return false;
    }

    /** True only inside {@link #sendBook}, on the main thread, while the one book packet we built is in flight. */
    private static volatile boolean sendingBook;

    /** First writable-book slot of the real hotbar/offhand (the only slots the server accepts), held slot first; -1 if none. */
    static int realBookSlot(LocalPlayer player) {
        ItemStack[] stacks = realInventory(player);
        int held = active ? savedSlot : player.getInventory().getSelectedSlot();
        if (held < stacks.length && stacks[held].is(Items.WRITABLE_BOOK)) return held;
        for (int slotIndex : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 40})
            if (slotIndex < stacks.length && stacks[slotIndex].is(Items.WRITABLE_BOOK)) return slotIndex;
        return -1;
    }

    /** Send one book edit past the firewall: the bypass is limited to ServerboundEditBookPacket, only for the duration of this call. */
    static void sendBook(Minecraft mc, int slot, List<String> pages) {
        sendingBook = true;
        try {
            mc.getConnection().send(new ServerboundEditBookPacket(slot, pages, Optional.empty()));
        } finally {
            sendingBook = false;
        }
        if (active && savedInv != null && slot < savedInv.length) { // keep the saved real copy from showing a stale book on exit
            ItemStack book = savedInv[slot].copy();
            book.set(DataComponents.WRITABLE_BOOK_CONTENT, new WritableBookContent(pages.stream().map(Filterable::passThrough).toList()));
            savedInv[slot] = book; // ponytail: the server resyncs anyway; this only hides the flicker
        }
    }

    static void toggle(Minecraft mc) {
        if (active) exit(mc, "ghostwright.off");
        else enter(mc);
    }

    private static void enter(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.gameMode == null || mc.level == null || !player.isAlive()) return;
        if (GhostOperations.AXIOM && !AxiomBridge.historyAvailable()) {
            player.sendSystemMessage(Component.translatable("ghostwright.refused"));
            return;
        }
        active = true; // firewall up before anything else changes
        if (GhostOperations.AXIOM && !AxiomBridge.stashHistory()) {
            active = false;
            player.sendSystemMessage(Component.translatable("ghostwright.refused"));
            return;
        }
        Inventory inventory = player.getInventory();
        savedInv = new ItemStack[inventory.getContainerSize()];
        for (int slotIndex = 0; slotIndex < savedInv.length; slotIndex++) savedInv[slotIndex] = inventory.getItem(slotIndex).copy();
        savedSlot = inventory.getSelectedSlot();
        ItemStack held = player.getMainHandItem().copy();
        savedCarried = player.containerMenu.getCarried().copy();
        capture(mc, player);
        Entity seat = player.getVehicle();
        if (Config.INSTANCE.showParkedBody) body = ParkedBody.spawn(mc.level, player, player); // before the swap: real gear
        unseat(player);
        if (body != null && seat != null) body.startRiding(seat, true, false); // body keeps the seat
        GhostInventory.applyTo(mc, player);
        // ponytail: overwrites whatever the persisted ghost hotbar had in the selected slot; pick a free slot if that bites
        // A Ghostwright book comes along so its blocks preview while flying; a plain book and quill becomes the selection wand.
        if (GhostBook.valid(held)) inventory.setItem(inventory.getSelectedSlot(), held);
        else if (held.is(Items.WRITABLE_BOOK) && !player.getMainHandItem().is(Items.WRITABLE_BOOK)) inventory.setItem(inventory.getSelectedSlot(), new ItemStack(Items.WRITABLE_BOOK));
        applyCreative(mc, player);
        AxiomBridge.grant();
        GhostLayer.ensureLoaded(mc);
        GhostLayer.sync(mc.level, true);
        player.sendOverlayMessage(Component.translatable("ghostwright.on"));
    }

    /** The real (server-agreed) mode, abilities, position and dimension to come back to. */
    private static void capture(Minecraft mc, LocalPlayer player) {
        savedMode = mc.gameMode.getPlayerMode();
        savedPrevMode = mc.gameMode.getPreviousPlayerMode();
        Abilities abilities = player.getAbilities();
        savedInvulnerable = abilities.invulnerable; savedFlying = abilities.flying; savedMayfly = abilities.mayfly; savedInstabuild = abilities.instabuild; savedMayBuild = abilities.mayBuild;
        savedFlySpeed = abilities.getFlyingSpeed(); savedWalkSpeed = abilities.getWalkingSpeed();
        savedPos = player.position();
        savedYRot = player.getYRot(); savedXRot = player.getXRot();
        savedDim = mc.level.dimension();
    }

    private static void applyCreative(Minecraft mc, LocalPlayer player) {
        mc.gameMode.setLocalMode(GameType.CREATIVE, savedMode);
        Abilities abilities = player.getAbilities();
        abilities.mayfly = true; abilities.instabuild = true; abilities.invulnerable = true; abilities.mayBuild = true;
        abilities.setFlyingSpeed(0.05f * Config.INSTANCE.flySpeedMultiplier);
    }

    /** Leave ghost mode, restoring the real local state. */
    static void exit(Minecraft mc, String messageKey, Object... args) {
        if (!active) return;
        GhostSelection.clear();
        AxiomBridge.closeEditor(); // still firewalled: its game-mode/slot packets die here
        LocalPlayer player = mc.player;
        if (player != null) {
            GhostInventory.captureFrom(mc, player);
            Inventory inventory = player.getInventory();
            for (int slotIndex = 0; slotIndex < inventory.getContainerSize(); slotIndex++)
                inventory.setItem(slotIndex, slotIndex < savedInv.length ? savedInv[slotIndex] : ItemStack.EMPTY);
            inventory.setSelectedSlot(savedSlot);
            player.containerMenu.setCarried(savedCarried);
        }
        removeBody();
        if (mc.level != null && mc.level.dimension() == savedDim) GhostLayer.sync(mc.level, false);
        else GhostLayer.dropStash();
        if (player != null && mc.gameMode != null) {
            mc.gameMode.setLocalMode(savedMode, savedPrevMode);
            Abilities abilities = player.getAbilities();
            abilities.invulnerable = savedInvulnerable; abilities.flying = savedFlying; abilities.mayfly = savedMayfly; abilities.instabuild = savedInstabuild; abilities.mayBuild = savedMayBuild;
            abilities.setFlyingSpeed(savedFlySpeed); abilities.setWalkingSpeed(savedWalkSpeed);
            if (Config.INSTANCE.restorePosition) {
                player.snapTo(savedPos.x, savedPos.y, savedPos.z, savedYRot, savedXRot);
                player.setDeltaMovement(Vec3.ZERO);
                player.resetFallDistance();
                player.setOldPosAndRot();
            }
            // Server-side we never left the seat: sit back down whatever restorePosition says.
            // ponytail: a server-side dismount during ghost mode isn't tracked; only a removed seat is
            if (vehicle != null && !vehicle.isRemoved() && vehicle.level() == player.level()) player.startRiding(vehicle, true, false);
            player.sendOverlayMessage(Component.translatable(messageKey, args));
        }
        AxiomBridge.restoreHistory();
        AxiomBridge.revoke();
        LocalHistory.clear();
        vehicle = null;
        savedInv = null;
        savedCarried = ItemStack.EMPTY;
        active = false; // firewall down last
        replayDeferred(mc);
    }

    private static void replayDeferred(Minecraft mc) {
        var listener = mc.getConnection();
        if (listener != null) {
            for (Packet<ClientGamePacketListener> packet : deferred.values()) packet.handle(listener);
            for (Packet<ClientGamePacketListener> packet : heldInventory) packet.handle(listener);
        }
        deferred.clear();
        heldInventory.clear();
    }

    /** Inventory sync from the server while active: queue it for the real inventory (true = cancel). */
    public static boolean holdInventory(Packet<ClientGamePacketListener> packet) {
        if (!active) return false;
        heldInventory.add(packet);
        return true;
    }

    /** Local-only dismount: the shift/input packets that would ask the server are dropped by the firewall. */
    private static void unseat(LocalPlayer player) {
        if (!player.isPassenger()) return;
        vehicle = player.getVehicle();
        player.removeVehicle();
    }

    private static void removeBody() {
        if (body != null) body.remove();
        body = null;
    }

    /** Disconnect: nothing to restore on a dead connection, just drop state. */
    static void drop() {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        GhostSelection.clear();
        AxiomBridge.closeEditor();
        if (mc.player != null) GhostInventory.captureFrom(mc, mc.player);
        removeBody();
        GhostLayer.dropStash();
        AxiomBridge.restoreHistory();
        AxiomBridge.revoke();
        LocalHistory.clear();
        vehicle = null;
        savedInv = null;
        savedCarried = ItemStack.EMPTY;
        deferred.clear();
        heldInventory.clear();
        active = false;
    }

    /**
     * Server-driven event while active. Auto-exit on: leave ghost mode first so vanilla applies the packet on top of
     * the restored state (returns false). Off and deferrable: hold the packet until exit (returns true = cancel).
     */
    public static boolean serverEvent(boolean autoExit, String why, Packet<ClientGamePacketListener> deferrable) {
        if (!active) return false; // outside ghost mode every packet applies normally
        if (autoExit) {
            Ghostwright.LOG.info("Exiting ghost mode due to server event: {}", why);
            exit(Minecraft.getInstance(), "ghostwright.aborted", why);
            return false;
        }
        if (deferrable == null) return false;
        deferred.remove(deferrable.getClass());
        deferred.put(deferrable.getClass(), deferrable);
        return true;
    }

    /** Apply authoritative ability packets only after comparing them with the saved real state. */
    public static boolean serverAbilities(ClientboundPlayerAbilitiesPacket packet) {
        if (!active) return false;
        boolean changed = packet.isInvulnerable() != savedInvulnerable
            || packet.isFlying() != savedFlying
            || packet.canFly() != savedMayfly
            || packet.canInstabuild() != savedInstabuild
            || packet.getFlyingSpeed() != savedFlySpeed
            || packet.getWalkingSpeed() != savedWalkSpeed;
        return serverEvent(changed && Config.INSTANCE.exitOnGameModeChange,
            "server changed abilities", packet);
    }

    /** Ignore duplicate mode notifications; a real mode change still follows the configured exit policy. */
    public static boolean serverGameMode(ClientboundGameEventPacket packet) {
        if (!active) return false;
        GameType mode = GameType.byId((int) packet.getParam());
        return serverEvent(mode != savedMode && Config.INSTANCE.exitOnGameModeChange,
            "game mode changed", packet);
    }

    /** Respawn packet, before vanilla replaces the player: keep the ghost inventory it holds. */
    public static void respawning() {
        Minecraft mc = Minecraft.getInstance();
        if (active && mc.player != null) GhostInventory.captureFrom(mc, mc.player);
    }

    /**
     * Respawn kept in ghost mode (dimension auto-exit off): the new spawn is the new real state. The real inventory
     * arrives as (held) content packets, so savedInv stays and the replay on exit brings it up to date.
     */
    public static void respawned() {
        Minecraft mc = Minecraft.getInstance();
        if (!active || mc.player == null || mc.gameMode == null || mc.level == null) return;
        GhostLayer.dropStash();
        vehicle = null; // respawn dismounts
        capture(mc, mc.player);
        ParkedBody old = body;
        removeBody();
        if (Config.INSTANCE.showParkedBody) body = ParkedBody.spawn(mc.level, mc.player, old != null ? old : mc.player);
        GhostInventory.applyTo(mc, mc.player);
        applyCreative(mc, mc.player);
        GhostLayer.ensureLoaded(mc);
        GhostLayer.sync(mc.level, true);
    }

    static void tick(Minecraft mc) {
        if (!active) return;
        if (body != null && (body.isRemoved() || body.level() != mc.level)) body = null;
        if (mc.player == null || mc.level == null) drop();
        else if (Config.INSTANCE.exitOnDeath && !mc.player.isAlive()) exit(mc, "ghostwright.aborted", "death");
        else if (mc.level.dimension() != savedDim) exit(mc, "ghostwright.aborted", "dimension change");
        else unseat(mc.player); // a passengers packet from the server can seat us again
    }
}
