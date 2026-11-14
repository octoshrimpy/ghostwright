package dev.ghostwright;

import java.util.ArrayList;
import java.util.List;

/** Undo history for ghost edits when Axiom isn't installed. Lives for one ghost session, like Axiom's isolated one. */
public final class LocalHistory {
    private LocalHistory() {}

    private record Entry(String description, Runnable undo, Runnable redo) {}

    private static final int MAX_ENTRIES = 1000;
    private static final ArrayList<Entry> entries = new ArrayList<>();
    private static int position = -1; // last applied entry

    /** Runs {@code redo} to make the edit, dropping anything previously undone. */
    static void push(String description, Runnable undo, Runnable redo) {
        entries.subList(position + 1, entries.size()).clear();
        entries.add(new Entry(description, undo, redo));
        if (entries.size() > MAX_ENTRIES) entries.remove(0);
        position = entries.size() - 1;
        redo.run();
    }

    static List<GhostOperations.Recent> recent() {
        ArrayList<GhostOperations.Recent> result = new ArrayList<>();
        for (int index = entries.size() - 1; index >= 0; index--)
            result.add(new GhostOperations.Recent(index, entries.get(index), entries.get(index).description()));
        return List.copyOf(result);
    }

    static int position() { return position; }
    static boolean canUndo() { return position >= 0; }
    static boolean canRedo() { return position < entries.size() - 1; }
    static void undo() { if (canUndo()) entries.get(position--).undo().run(); }
    static void redo() { if (canRedo()) entries.get(++position).redo().run(); }
    static void undoFrom(int index) { while (index >= 0 && position >= index) undo(); }

    static void clear() {
        entries.clear();
        position = -1;
    }
}
