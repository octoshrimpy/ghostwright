package dev.ghostwright;

import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * A linked peer's ghost, drawn where they are flying in ghost mode (the server only knows their parked body).
 * Client-only like ParkedBody: negative id, random UUID, not pickable. Moves by the usual remote-player interpolation.
 */
final class PeerGhost extends RemotePlayer {
    private static int nextId = -0x6758_0000; // ponytail: own range below ParkedBody's, wraps after ~2^31 spawns
    private final UUID owner;
    private Pose wanted = Pose.STANDING;

    private PeerGhost(ClientLevel level, GameProfile profile, Vec3 at) {
        super(level, profile);
        owner = profile.id();
        setId(nextId--);
        setUUID(UUID.randomUUID());
        setSilent(true);
        snapTo(at.x, at.y, at.z, 0, 0);
        setOldPosAndRot();
    }

    /** Spawns or updates {@code ghost}; returns the live ghost, or null when there is no profile to draw it with. */
    static PeerGhost update(PeerGhost ghost, String name, Vec3 at, float yRot, float xRot, float yHead, Pose pose,
                            boolean shift, ItemStack main, ItemStack off) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.getConnection() == null) return remove(ghost);
        if (ghost != null && (ghost.isRemoved() || ghost.level() != mc.level)) ghost = null;
        if (ghost == null) {
            PlayerInfo info = mc.getConnection().getPlayerInfo(name);
            if (info == null) return null;
            ghost = new PeerGhost(mc.level, info.getProfile(), at);
            mc.level.addEntity(ghost);
        }
        ghost.moveOrInterpolateTo(at, yRot, xRot);
        ghost.lerpHeadTo(yHead, 3);
        ghost.wanted = pose;
        ghost.updatePlayerPose(); // also applied here: not every tick path re-derives the pose
        ghost.setShiftKeyDown(shift);
        ghost.setItemSlot(EquipmentSlot.MAINHAND, main);
        ghost.setItemSlot(EquipmentSlot.OFFHAND, off);
        return ghost;
    }

    static PeerGhost remove(PeerGhost ghost) {
        if (ghost != null && ghost.level() instanceof ClientLevel clientLevel && clientLevel.getEntity(ghost.getId()) == ghost)
            clientLevel.removeEntity(ghost.getId(), Entity.RemovalReason.DISCARDED);
        return null;
    }

    /** The peer's pose wins over the one vanilla would derive from our (flagless) copy. */
    @Override
    protected void updatePlayerPose() {
        setPose(wanted);
        setSharedFlag(7, wanted == Pose.FALL_FLYING); // elytra tilt reads the flag, not the pose
    }

    @Override
    protected PlayerInfo getPlayerInfo() {
        var connection = Minecraft.getInstance().getConnection();
        return connection == null ? null : connection.getPlayerInfo(owner);
    }

    @Override public boolean isPickable() { return false; }
    @Override public boolean isPushable() { return false; }
    @Override public boolean canBeCollidedWith(Entity other) { return false; }
    @Override public boolean isAttackable() { return false; }
}
