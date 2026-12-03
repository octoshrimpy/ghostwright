package dev.ghostwright;

import dev.ghostwright.axiom.AxiomBridge;
import dev.ghostwright.config.Config;
import dev.ghostwright.coop.CoopScreen;
import dev.ghostwright.coop.Link;
import dev.ghostwright.coop.ParkedBody;
import dev.ghostwright.coop.PeerGhost;
import dev.ghostwright.coop.Session;
import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.ui.GhostOperationsScreen;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Runs with Axiom, Buildprint and ModMenu off the classpath: core classes must link and the local history must work. */
public final class SoftDepsSmoke {
    public static void main(String[] args) throws Exception {
        var setGameDir = FabricLoaderImpl.class.getDeclaredMethod("setGameDir", Path.class);
        setGameDir.setAccessible(true);
        setGameDir.invoke(FabricLoaderImpl.INSTANCE, Files.createTempDirectory("ghostwright-softdeps-check-"));
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        for (String name : List.of("Ghostwright", "config.Config", "axiom.AxiomBridge", "GhostMode", "GhostLayer", "GhostOperations",
                "ui.GhostOperationsScreen", "coop.CoopScreen", "render.DeletionRenderer", "GhostInventory", "coop.ParkedBody",
                "coop.PeerGhost", "coop.Link", "coop.Session", "Materials"))
            Class.forName("dev.ghostwright." + name, true, SoftDepsSmoke.class.getClassLoader());

        check(!GhostOperations.AXIOM, "Axiom absent");
        AxiomBridge.init();
        check(!AxiomBridge.stashHistory(), "no Axiom history");
        AxiomBridge.grant();
        AxiomBridge.closeEditor();
        AxiomBridge.restoreHistory();
        AxiomBridge.clearGhostHistory();
        AxiomBridge.revoke();
        check(!GhostOperations.canConvert() && !GhostOperations.canEdit(null), "Axiom-only actions off");
        check(!GhostMode.serverEvent(false, "teleport", new ClientboundSetHeldSlotPacket(0)),
            "server packets apply outside ghost mode");

        ArrayList<String> log = new ArrayList<>();
        for (String id : List.of("a", "b", "c")) LocalHistory.push(id, () -> log.add("-" + id), () -> log.add("+" + id));
        check(log.equals(List.of("+a", "+b", "+c")), "push applies");
        check(GhostOperations.position() == 2 && GhostOperations.recent().getFirst().description().equals("c"), "newest first");
        GhostOperations.undo();
        GhostOperations.redo();
        check(log.subList(3, 5).equals(List.of("-c", "+c")), "undo, redo");
        GhostOperations.undoFrom(1);
        check(log.subList(5, 7).equals(List.of("-c", "-b")) && GhostOperations.position() == 0, "undo from");
        check(GhostOperations.canRedo(), "redo available");
        LocalHistory.push("d", () -> {}, () -> {});
        check(!GhostOperations.canRedo() && GhostOperations.recent().size() == 2, "new edit drops redo");
        for (int pushed = 0; pushed < 1100; pushed++) LocalHistory.push("x", () -> {}, () -> {});
        check(GhostOperations.recent().size() == 1000 && GhostOperations.position() == 999, "capped");
        LocalHistory.clear();
        check(!GhostOperations.canUndo() && !GhostOperations.canRedo(), "cleared");
        var cells = new Long2ObjectOpenHashMap<BlockState>();
        var stone = Blocks.STONE.defaultBlockState();
        var dirt = Blocks.DIRT.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        cells.put(1, stone); cells.put(2, stone); cells.put(3, stone); cells.put(4, stone); cells.put(5, dirt); cells.put(6, air);
        var need = Materials.needed(List.of(cells), position -> position == 4 ? stone : air);
        check(need.size() == 2 && need.getInt(stone.getBlock().asItem()) == 3 && need.getInt(dirt.getBlock().asItem()) == 1, "materials count");
        var rows = Materials.rows(need, new ItemStack[0]);
        check(rows.getFirst().need() == 3 && rows.getFirst().item() == stone.getBlock().asItem() && rows.getLast().have() == 0, "materials rows"); // have-count untested: ItemStack needs bound components
        var twoBlockItems = new Long2ObjectOpenHashMap<BlockState>();
        var door = Blocks.SPRUCE_DOOR.defaultBlockState();
        var tallFlower = Blocks.SUNFLOWER.defaultBlockState();
        twoBlockItems.put(1, door.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER));
        twoBlockItems.put(2, door.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        twoBlockItems.put(3, tallFlower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER));
        twoBlockItems.put(4, tallFlower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        var halvesNeeded = Materials.needed(List.of(twoBlockItems), position -> air);
        check(halvesNeeded.getInt(door.getBlock().asItem()) == 1 && halvesNeeded.getInt(tallFlower.getBlock().asItem()) == 1, "two-block items count once");
        System.out.println("SoftDepsSmoke OK");
        System.exit(0); // Bootstrap leaves non-daemon threads
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
