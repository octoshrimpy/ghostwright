package dev.ghostwright.coop;

import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;

/**
 * A player drawn only on this client. The negative id and random UUID keep it from colliding with a server entity;
 * it is silent and cannot be targeted, pushed or collided with. Skin and model come from {@code owner}'s tab-list entry.
 */
public abstract class ClientOnlyPlayer extends RemotePlayer {
    private final UUID owner;

    protected ClientOnlyPlayer(ClientLevel level, GameProfile profile, UUID owner, int clientEntityId) {
        super(level, profile);
        this.owner = owner;
        setId(clientEntityId);
        setUUID(UUID.randomUUID());
        setSilent(true);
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
