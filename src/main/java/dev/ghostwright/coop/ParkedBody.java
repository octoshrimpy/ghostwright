package dev.ghostwright.coop;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;

/**
 * Client-only stand-in for the real body while ghost mode is on: same skin, real gear, frozen in place.
 * Negative id + random UUID so it never collides with a server entity; not pickable, so it can't be targeted.
 */
public final class ParkedBody extends ClientOnlyPlayer {
    private static int nextId = -0x6757_0000; // ponytail: counts down from here, wraps after ~2^31 spawns

    private ParkedBody(ClientLevel level, LocalPlayer player, LivingEntity gear) {
        super(level, player.getGameProfile(), player.getUUID(), nextId--);
        snapTo(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
        yHeadRot = yHeadRotO = player.getYHeadRot();
        yBodyRot = yBodyRotO = player.yBodyRot;
        setOldPosAndRot();
        setPose(player.getPose());
        setShiftKeyDown(player.isShiftKeyDown());
        for (EquipmentSlot slot : EquipmentSlot.values())
            if (slot.getType() == EquipmentSlot.Type.HAND || slot.getType() == EquipmentSlot.Type.HUMANOID_ARMOR)
                setItemSlot(slot, gear.getItemBySlot(slot).copy());
        entityData.set(DATA_PLAYER_MODE_CUSTOMISATION, player.getEntityData().get(DATA_PLAYER_MODE_CUSTOMISATION));
        setMainArm(player.getMainArm());
    }

    /** Body at the player's position and pose, wearing gear's equipment (the player itself before the inventory swap). */
    public static ParkedBody spawn(ClientLevel level, LocalPlayer player, LivingEntity gear) {
        ParkedBody body = new ParkedBody(level, player, gear);
        level.addEntity(body);
        return body;
    }

    public void remove() {
        if (level() instanceof ClientLevel clientLevel && clientLevel.getEntity(getId()) == this) clientLevel.removeEntity(getId(), Entity.RemovalReason.DISCARDED);
    }

    @Override public void tick() {}
    @Override public void aiStep() {}
}
