package dev.ghostwright;

import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;

/**
 * Client-only stand-in for the real body while ghost mode is on: same skin, real gear, frozen in place.
 * Negative id + random UUID so it never collides with a server entity; not pickable, so it can't be targeted.
 */
final class ParkedBody extends RemotePlayer {
    private static int nextId = -0x6757_0000; // ponytail: counts down from here, wraps after ~2^31 spawns
    private final UUID owner;

    private ParkedBody(ClientLevel level, LocalPlayer p, LivingEntity gear) {
        super(level, p.getGameProfile());
        owner = p.getUUID();
        setId(nextId--);
        setUUID(UUID.randomUUID());
        setSilent(true);
        snapTo(p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
        yHeadRot = yHeadRotO = p.getYHeadRot();
        yBodyRot = yBodyRotO = p.yBodyRot;
        setOldPosAndRot();
        setPose(p.getPose());
        setShiftKeyDown(p.isShiftKeyDown());
        for (EquipmentSlot s : EquipmentSlot.values())
            if (s.getType() == EquipmentSlot.Type.HAND || s.getType() == EquipmentSlot.Type.HUMANOID_ARMOR)
                setItemSlot(s, gear.getItemBySlot(s).copy());
        entityData.set(DATA_PLAYER_MODE_CUSTOMISATION, p.getEntityData().get(DATA_PLAYER_MODE_CUSTOMISATION));
        setMainArm(p.getMainArm());
    }

    /** Body at p's position and pose, wearing gear's equipment (p itself before the inventory swap). */
    static ParkedBody spawn(ClientLevel level, LocalPlayer p, LivingEntity gear) {
        ParkedBody b = new ParkedBody(level, p, gear);
        level.addEntity(b);
        return b;
    }

    void remove() {
        if (level() instanceof ClientLevel l && l.getEntity(getId()) == this) l.removeEntity(getId(), Entity.RemovalReason.DISCARDED);
    }

    @Override
    protected PlayerInfo getPlayerInfo() {
        var c = Minecraft.getInstance().getConnection();
        return c == null ? null : c.getPlayerInfo(owner);
    }

    @Override public void tick() {}
    @Override public void aiStep() {}
    @Override public boolean isPickable() { return false; }
    @Override public boolean isPushable() { return false; }
    @Override public boolean canBeCollidedWith(Entity other) { return false; }
    @Override public boolean isAttackable() { return false; }
}
