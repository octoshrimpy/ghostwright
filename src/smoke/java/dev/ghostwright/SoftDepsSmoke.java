package dev.ghostwright;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/** Runs with Axiom, Buildprint and ModMenu off the classpath: core classes must link and the local history must work. */
public final class SoftDepsSmoke {
    public static void main(String[] args) throws Exception {
        var setGameDir = FabricLoaderImpl.class.getDeclaredMethod("setGameDir", Path.class);
        setGameDir.setAccessible(true);
        setGameDir.invoke(FabricLoaderImpl.INSTANCE, Files.createTempDirectory("ghostwright-softdeps-check-"));
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        for (String name : List.of("Ghostwright", "Config", "AxiomBridge", "GhostMode", "GhostLayer", "GhostOperations",
                "GhostOperationsScreen", "CoopScreen", "DeletionRenderer", "GhostInventory", "ParkedBody", "PeerGhost", "Link", "Session"))
            Class.forName("dev.ghostwright." + name, true, SoftDepsSmoke.class.getClassLoader());

        check(!GhostOperations.AXIOM, "Axiom absent");
        AxiomBridge.init();
        check(!AxiomBridge.stashHistory(), "no Axiom history");
        AxiomBridge.grant();
        AxiomBridge.closeEditor();
        AxiomBridge.restoreHistory();
        AxiomBridge.clearGhostHistory();
        AxiomBridge.revoke();
        GhostLayer.refresh(); // reaches the Buildprint preview
        check(!GhostOperations.canConvert() && !GhostOperations.canEdit(null), "Axiom-only actions off");
        check(!GhostMode.serverEvent(false, "teleport", new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(0)),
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
        for (int i = 0; i < 1100; i++) LocalHistory.push("x", () -> {}, () -> {});
        check(GhostOperations.recent().size() == 1000 && GhostOperations.position() == 999, "capped");
        LocalHistory.clear();
        check(!GhostOperations.canUndo() && !GhostOperations.canRedo(), "cleared");
        System.out.println("SoftDepsSmoke OK");
        System.exit(0); // Bootstrap leaves non-daemon threads
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
