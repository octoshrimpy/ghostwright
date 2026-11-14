package dev.ghostwright;

import dev.ghostwright.axiom.AxiomOperations;

import java.util.List;

/** Operations menu backend: Axiom's isolated history when installed, {@link LocalHistory} otherwise. */
public final class GhostOperations {
    private GhostOperations() {}

    /** Axiom-typed code lives in {@link AxiomOperations}, which must only be touched behind this. */
    public static final boolean AXIOM = GhostOperations.class.getClassLoader()
        .getResource("com/moulberry/axiom/world_modification/Dispatcher.class") != null;

    public record Recent(int index, Object entry, String description) {}

    public static List<Recent> recent() { return AXIOM ? AxiomOperations.recent() : LocalHistory.recent(); }
    public static int position() { return AXIOM ? AxiomOperations.position() : LocalHistory.position(); }
    public static boolean canUndo() { return AXIOM ? AxiomOperations.canUndo() : LocalHistory.canUndo(); }
    public static boolean canRedo() { return AXIOM ? AxiomOperations.canRedo() : LocalHistory.canRedo(); }
    public static void undo() { if (AXIOM) AxiomOperations.undo(); else LocalHistory.undo(); }
    public static void redo() { if (AXIOM) AxiomOperations.redo(); else LocalHistory.redo(); }
    public static void undoFrom(int index) { if (AXIOM) AxiomOperations.undoFrom(index); else LocalHistory.undoFrom(index); }

    public static boolean canEdit(Recent recent) { return AXIOM && AxiomOperations.canEdit(recent); }
    public static void edit(Recent recent) { if (AXIOM) AxiomOperations.edit(recent); }
    public static boolean canConvert() { return AXIOM && AxiomOperations.canConvert(); }
    public static void convert() { if (AXIOM) AxiomOperations.convert(); }
    public static void openEditor() { if (AXIOM) AxiomOperations.openEditor(); }
}
