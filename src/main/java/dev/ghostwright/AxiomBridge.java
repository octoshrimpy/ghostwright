package dev.ghostwright;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Axiom internals, looked up by name once at startup. Nothing here links against Axiom at compile time,
 * so a renamed class, field or method only turns the matching feature off (one warning) instead of crashing.
 */
public final class AxiomBridge {
    private static final String AX = "com.moulberry.axiom.";

    /** History isolation resolved; ghost mode refuses to start without it. */
    private static boolean history;
    private static boolean serverConfig, permissions, flags, editor;

    private static Field fHistory, fSelHistory, fSelStart, fHistoryId, fPending, fServerConfig, fPerms, fPermAll;
    private static Constructor<?> newBuffer;
    private static Method bSize, bGet, bPos, bSetPos, bClear, bPush, createDefault;
    /** ClientEvents gates: allowedOnServer, serverSupportsAxiom, processedServerSupportsAxiom, doHandshake. */
    private static Field[] fFlags;
    private static final boolean[] GRANTED = {true, true, true, false};
    private static Method editorEnabled, editorDisable, sendPending;

    static void init() {
        if (!GhostOperations.AXIOM) return; // every feature flag stays off
        List<String> missing = new ArrayList<>();
        Class<?> disp = cls("world_modification.Dispatcher", missing);
        Class<?> buf = cls("world_modification.HistoryBuffer", missing);
        Class<?> entry = cls("world_modification.HistoryEntry", missing);
        fHistory = field(disp, "history", buf, true, missing);
        fSelHistory = field(disp, "activeSelectionHistory", buf, false, missing);
        fSelStart = field(disp, "activeSelectionHistoryStart", int.class, true, missing);
        fHistoryId = field(disp, "historyIdentifier", String.class, true, missing);
        fPending = field(disp, "pendingHistoryIdentifier", String.class, true, missing);
        newBuffer = ctor(buf, missing);
        bSize = method(buf, "getSize", false, missing);
        bGet = method(buf, "getHistoryEntry", false, missing, int.class);
        bPos = method(buf, "getPosition", false, missing);
        bSetPos = method(buf, "unsafeSetPosition", false, missing, int.class);
        bClear = method(buf, "clear", false, missing);
        bPush = method(buf, "push", false, missing, entry);
        // Loading Dispatcher above applied DispatcherMixin; MixinPlugin verified the hooks landed.
        if (disp != null && !MixinPlugin.dispatcherHooked) missing.add("Dispatcher hooks (applyBlockBuffer/applyBiomeBuffer/tryLoadHistory)");
        history = missing.isEmpty();

        int before = missing.size();
        Class<?> client = cls("AxiomClient", missing);
        Class<?> sc = cls("ServerConfig", missing);
        fServerConfig = field(client, "serverConfig", sc, true, missing);
        createDefault = method(sc, "createDefault", true, missing);
        serverConfig = missing.size() == before;

        before = missing.size();
        Class<?> set = cls("restrictions.AxiomPermissionSet", missing);
        Class<?> restr = cls("restrictions.ClientRestrictions", missing);
        fPerms = field(restr, "permissions", set, true, missing);
        fPermAll = field(set, "ALL", set, false, missing);
        permissions = missing.size() == before;

        before = missing.size();
        Class<?> events = cls("ClientEvents", missing);
        fFlags = new Field[] {
            field(events, "allowedOnServer", boolean.class, true, missing),
            field(events, "serverSupportsAxiom", boolean.class, true, missing),
            field(events, "processedServerSupportsAxiom", boolean.class, true, missing),
            field(events, "doHandshake", boolean.class, true, missing)};
        flags = missing.size() == before;

        before = missing.size();
        Class<?> ui = cls("editor.EditorUI", missing);
        Class<?> integ = cls("integration.ServerIntegration", missing);
        editorEnabled = method(ui, "isEnabled", true, missing);
        editorDisable = method(ui, "disable", true, missing);
        sendPending = method(integ, "sendPendingUpdates", true, missing);
        editor = missing.size() == before;

        if (!missing.isEmpty()) {
            List<String> off = new ArrayList<>();
            if (!history) off.add("ghost mode (history isolation)");
            if (!serverConfig) off.add("server config injection");
            if (!permissions) off.add("permission override");
            if (!flags) off.add("server-support flags (editor UI, tools)");
            if (!editor) off.add("editor close on exit");
            Ghostwright.LOG.warn("Axiom internals changed; missing {}. Disabled: {}", missing, off);
        }
    }

    public static boolean historyAvailable() {
        return history && MixinPlugin.dispatcherHooked;
    }

    // --- History isolation -------------------------------------------------------------------------

    private static boolean stashed;
    private static Object sHistory;
    private static Object[] sSelEntries;
    private static int sSelPos, sSelStart;
    private static String sHistoryId, sPending;

    /**
     * Park Axiom's real undo history and null both identifiers. Every HistoryIO call in Dispatcher (push, undo,
     * redo, clear, applyPendingHistory) is skipped while historyIdentifier is null, and null == null pending means
     * nothing is loaded; tryLoadHistory is redirected here by DispatcherMixin. activeSelectionHistory is final, so
     * its entries are copied out and the live buffer cleared instead of swapped.
     *
     * @return false (nothing changed) when the internals are missing or anything fails
     */
    static boolean stashHistory() {
        if (!history || stashed) return history;
        try {
            Object sel = fSelHistory.get(null);
            int n = (int) bSize.invoke(sel);
            Object[] entries = new Object[n];
            for (int i = 0; i < n; i++) entries[i] = bGet.invoke(sel, i);
            sSelEntries = entries;
            sSelPos = (int) bPos.invoke(sel);
            sHistory = fHistory.get(null);
            sSelStart = fSelStart.getInt(null);
            sHistoryId = (String) fHistoryId.get(null);
            sPending = (String) fPending.get(null);
            Object fresh = newBuffer.newInstance();
            stashed = true;
            // Identifier first: from here on no disk path in Dispatcher is live.
            fHistoryId.set(null, null);
            fPending.set(null, null);
            fHistory.set(null, fresh);
            bClear.invoke(sel);
            fSelStart.setInt(null, 0);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Ghostwright.LOG.error("Could not isolate Axiom history; ghost mode refused", e);
            restoreHistory();
            return false;
        }
    }

    /** Put the real history back exactly as it was (buffers before identifiers, so no disk write sees the ghost one). */
    static void restoreHistory() {
        if (!stashed) return;
        stashed = false;
        try {
            fHistory.set(null, sHistory);
            Object sel = fSelHistory.get(null);
            bClear.invoke(sel);
            for (Object e : sSelEntries) bPush.invoke(sel, e);
            bSetPos.invoke(sel, Math.min(sSelPos, (int) bSize.invoke(sel)));
            fSelStart.setInt(null, sSelStart);
            fPending.set(null, sPending);
            fHistoryId.set(null, sHistoryId);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Ghostwright.LOG.error("Could not fully restore Axiom history", e);
        } finally {
            sHistory = null;
            sSelEntries = null;
        }
    }

    /** A history switch requested while active is parked and applied when the real history is restored. */
    public static void deferHistoryLoad(String identifier) {
        sPending = identifier;
    }

    /** Drop only the current ghost world's history when changing dimensions; the parked real history stays intact. */
    static void clearGhostHistory() {
        if (!stashed) return;
        try {
            bClear.invoke(fHistory.get(null));
            bClear.invoke(fSelHistory.get(null));
            fSelStart.setInt(null, 0);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            throw new IllegalStateException("Could not clear ghost history on world change", e);
        }
    }

    // --- Server config / permissions (optional) ----------------------------------------------------

    private static boolean injectedConfig, swappedPerms, swappedFlags;
    private static Object savedPerms;
    private static final boolean[] savedFlags = new boolean[4];

    static void grant() {
        if (serverConfig) {
            try {
                if (fServerConfig.get(null) == null) {
                    fServerConfig.set(null, createDefault.invoke(null));
                    injectedConfig = true;
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                serverConfig = false;
                Ghostwright.LOG.warn("Axiom server config injection failed; disabled", e);
            }
        }
        if (permissions) {
            try {
                Object all = fPermAll.get(null);
                savedPerms = fPerms.get(null);
                fPerms.set(null, all);
                swappedPerms = true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                permissions = false;
                Ghostwright.LOG.warn("Axiom permission override failed; disabled", e);
            }
        }
        // ClientEvents' tick returns early (consuming every Axiom keybind, incl. N and Alt) unless the server
        // supports Axiom. Mark it supported and already processed, and skip the Hello handshake (+ auth lookup).
        // remotelyDisabled is deliberately left alone.
        if (flags) {
            try {
                for (int i = 0; i < 4; i++) savedFlags[i] = fFlags[i].getBoolean(null);
                swappedFlags = true;
                for (int i = 0; i < 4; i++) fFlags[i].setBoolean(null, GRANTED[i]);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                flags = false;
                Ghostwright.LOG.warn("Axiom server-support flag override failed; disabled", e);
            }
        }
    }

    /**
     * Close the editor while ghost mode is still active, then flush Axiom's queued updates (game mode, fly speed,
     * creative slots) into the cancelled send / firewall so nothing is left to leak after exit.
     */
    static void closeEditor() {
        if (!editor) return;
        try {
            if ((boolean) editorEnabled.invoke(null)) editorDisable.invoke(null);
            sendPending.invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Ghostwright.LOG.warn("Could not close Axiom editor", e);
        }
    }

    static void revoke() {
        try {
            if (injectedConfig) fServerConfig.set(null, null);
            if (swappedPerms) fPerms.set(null, savedPerms);
            if (swappedFlags) for (int i = 0; i < 4; i++) fFlags[i].setBoolean(null, savedFlags[i]);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Ghostwright.LOG.warn("Could not restore Axiom config/permissions", e);
        }
        injectedConfig = swappedPerms = swappedFlags = false;
        savedPerms = null;
    }

    // --- Lookup helpers: each records a readable name on failure and returns null ----------------

    private static Class<?> cls(String name, List<String> missing) {
        try {
            return Class.forName(AX + name, false, AxiomBridge.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            missing.add(name);
            return null;
        }
    }

    private static Field field(Class<?> owner, String name, Class<?> type, boolean writable, List<String> missing) {
        try {
            if (owner != null && type != null) {
                Field f = owner.getDeclaredField(name);
                int mod = f.getModifiers();
                if (f.getType() == type && Modifier.isStatic(mod) && !(writable && Modifier.isFinal(mod))) {
                    f.setAccessible(true);
                    return f;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
        missing.add((owner == null ? "?" : owner.getSimpleName()) + "." + name);
        return null;
    }

    private static Method method(Class<?> owner, String name, boolean isStatic, List<String> missing, Class<?>... params) {
        try {
            if (owner != null) {
                for (Class<?> p : params) if (p == null) throw new NoSuchMethodException();
                Method m = owner.getDeclaredMethod(name, params);
                if (Modifier.isStatic(m.getModifiers()) == isStatic) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
        missing.add((owner == null ? "?" : owner.getSimpleName()) + "." + name + "()");
        return null;
    }

    private static Constructor<?> ctor(Class<?> owner, List<String> missing) {
        try {
            if (owner != null) {
                Constructor<?> c = owner.getDeclaredConstructor();
                c.setAccessible(true);
                return c;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
        }
        missing.add((owner == null ? "?" : owner.getSimpleName()) + ".<init>()");
        return null;
    }
}
