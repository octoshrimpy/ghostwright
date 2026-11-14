package dev.ghostwright;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

/** Positions and serialized states collected for one Buildprint blueprint write. */
public final class BlueprintBatch {
    private final IntArrayList coordinates = new IntArrayList();
    private final ArrayList<String> states = new ArrayList<>();

    void add(long packed, String serializedState) {
        coordinates.add(BlockPos.getX(packed));
        coordinates.add(BlockPos.getY(packed));
        coordinates.add(BlockPos.getZ(packed));
        states.add(serializedState);
    }

    void send(Minecraft mc) {
        GhostLayer.blueprint(mc, coordinates.toIntArray(), states.toArray(String[]::new));
    }
}
