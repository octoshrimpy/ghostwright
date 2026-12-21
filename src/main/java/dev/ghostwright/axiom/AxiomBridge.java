package dev.ghostwright.axiom;

import dev.ghostwright.Ghostwright;
import dev.ghostwright.MixinPlugin;

import dev.ghostwright.GhostOperations;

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
    private static final String AXIOM_PACKAGE = "com.moulberry.axiom.";

    /** A ClientEvents gate and the value ghost mode forces it to. */
    private record ClientFlag(Field field, boolean grantedValue) {}

    private record SavedFlag(ClientFlag flag, boolean originalValue) {}

    /** The real history state parked while ghost mode runs on a fresh buffer. */
    private record ParkedHistory(Object history, Object[] selectionEntries, int selectionPosition, int selectionStart, Object historyIdentifier,
        Object historyPath, Object historyPathName) {}

    /** History isolation resolved; ghost mode refuses to start without it. */
    private static boolean historyIsolation;
    private static boolean serverConfigInjection, permissionOverride, clientFlagOverride, editorClose;

    private static Field historyField, selectionHistoryField, selectionHistoryStartField, historyIdentifierField, pendingHistoryIdentifierField;
    private static Field historyPathField, historyPathNameField;
    private static Field serverConfigField, permissionsField, allPermissionsField;
    private static Constructor<?> newHistoryBuffer;
    private static Method historyBufferSize, historyBufferGetEntry, historyBufferPosition, historyBufferSetPosition, historyBufferClear, historyBufferPush;
    private static Method createDefaultServerConfig;
    /** ClientEvents gates: allowedOnServer, serverSupportsAxiom, processedServerSupportsAxiom, doHandshake. */
    private static List<ClientFlag> clientFlags = List.of();
    private static Method editorIsEnabled, editorDisable, sendPendingUpdates;

    public static void init() {
        if (!GhostOperations.AXIOM) return; // every feature flag stays off
        List<String> missing = new ArrayList<>();
        historyIsolation = resolveHistory(missing);
        serverConfigInjection = resolveServerConfig(missing);
        permissionOverride = resolvePermissions(missing);
        clientFlagOverride = resolveClientFlags(missing);
        editorClose = resolveEditor(missing);

        if (!missing.isEmpty()) {
            List<String> disabled = new ArrayList<>();
            if (!historyIsolation) disabled.add("ghost mode (history isolation)");
            if (!serverConfigInjection) disabled.add("server config injection");
            if (!permissionOverride) disabled.add("permission override");
            if (!clientFlagOverride) disabled.add("server-support flags (editor UI, tools)");
            if (!editorClose) disabled.add("editor close on exit");
            Ghostwright.LOG.warn("Axiom internals changed; missing {}. Disabled: {}", missing, disabled);
        }
    }

    private static boolean resolveHistory(List<String> allMissing) {
        List<String> missing = new ArrayList<>();
        Class<?> dispatcher = findClass("world_modification.Dispatcher", missing);
        Class<?> historyBuffer = findClass("world_modification.HistoryBuffer", missing);
        Class<?> historyEntry = findClass("world_modification.HistoryEntry", missing);
        historyField = findField(dispatcher, "history", historyBuffer, true, missing);
        selectionHistoryField = findField(dispatcher, "activeSelectionHistory", historyBuffer, false, missing);
        selectionHistoryStartField = findField(dispatcher, "activeSelectionHistoryStart", int.class, true, missing);
        Class<?> identifier = findClass("world_modification.HistoryIdentifier", missing);
        historyIdentifierField = findField(dispatcher, "historyIdentifier", identifier, true, missing);
        pendingHistoryIdentifierField = findField(dispatcher, "pendingHistoryIdentifier", identifier, true, missing);
        historyPathField = findField(dispatcher, "activeHistoryPath", java.nio.file.Path.class, true, missing);
        historyPathNameField = findField(dispatcher, "activeHistoryPathName", String.class, true, missing);
        newHistoryBuffer = findConstructor(historyBuffer, missing);
        historyBufferSize = findMethod(historyBuffer, "getSize", false, missing);
        historyBufferGetEntry = findMethod(historyBuffer, "getHistoryEntry", false, missing, int.class);
        historyBufferPosition = findMethod(historyBuffer, "getPosition", false, missing);
        historyBufferSetPosition = findMethod(historyBuffer, "unsafeSetPosition", false, missing, int.class);
        historyBufferClear = findMethod(historyBuffer, "clear", false, missing);
        historyBufferPush = findMethod(historyBuffer, "push", false, missing, historyEntry);
        // Loading Dispatcher above applied DispatcherMixin; MixinPlugin verified the hooks landed.
        if (dispatcher != null && !MixinPlugin.dispatcherHooked) missing.add("Dispatcher hooks (applyBlockBuffer/applyBiomeBuffer/tryLoadHistory)");
        allMissing.addAll(missing);
        return missing.isEmpty();
    }

    private static boolean resolveServerConfig(List<String> allMissing) {
        List<String> missing = new ArrayList<>();
        Class<?> client = findClass("AxiomClient", missing);
        Class<?> serverConfigClass = findClass("ServerConfig", missing);
        serverConfigField = findField(client, "serverConfig", serverConfigClass, true, missing);
        createDefaultServerConfig = findMethod(serverConfigClass, "createDefault", true, missing);
        allMissing.addAll(missing);
        return missing.isEmpty();
    }

    private static boolean resolvePermissions(List<String> allMissing) {
        List<String> missing = new ArrayList<>();
        Class<?> permissionSet = findClass("restrictions.AxiomPermissionSet", missing);
        Class<?> restrictions = findClass("restrictions.ClientRestrictions", missing);
        permissionsField = findField(restrictions, "permissions", permissionSet, true, missing);
        allPermissionsField = findField(permissionSet, "ALL", permissionSet, false, missing);
        allMissing.addAll(missing);
        return missing.isEmpty();
    }

    private static boolean resolveClientFlags(List<String> allMissing) {
        List<String> missing = new ArrayList<>();
        Class<?> events = findClass("ClientEvents", missing);
        Field allowedOnServer = findField(events, "allowedOnServer", boolean.class, true, missing);
        Field serverSupportsAxiom = findField(events, "serverSupportsAxiom", boolean.class, true, missing);
        Field processedServerSupportsAxiom = findField(events, "processedServerSupportsAxiom", boolean.class, true, missing);
        Field doHandshake = findField(events, "doHandshake", boolean.class, true, missing);
        allMissing.addAll(missing);
        if (!missing.isEmpty()) return false;
        clientFlags = List.of(
            new ClientFlag(allowedOnServer, true),
            new ClientFlag(serverSupportsAxiom, true),
            new ClientFlag(processedServerSupportsAxiom, true),
            new ClientFlag(doHandshake, false));
        return true;
    }

    private static boolean resolveEditor(List<String> allMissing) {
        List<String> missing = new ArrayList<>();
        Class<?> editorUi = findClass("editor.EditorUI", missing);
        Class<?> integration = findClass("integration.ServerIntegration", missing);
        editorIsEnabled = findMethod(editorUi, "isEnabled", true, missing);
        editorDisable = findMethod(editorUi, "disable", true, missing);
        sendPendingUpdates = findMethod(integration, "sendPendingUpdates", true, missing);
        allMissing.addAll(missing);
        return missing.isEmpty();
    }

    public static boolean historyAvailable() {
        return historyIsolation && MixinPlugin.dispatcherHooked;
    }

    // --- History isolation -------------------------------------------------------------------------

    private static ParkedHistory parkedHistory;
    private static Object pendingIdentifierToRestore;

    /**
     * Park Axiom's real undo history and null both identifiers. Every HistoryIO call in Dispatcher (push, undo,
     * redo, clear, applyPendingHistory) is skipped while historyIdentifier is null, and null == null pending means
     * nothing is loaded; tryLoadHistory is redirected here by DispatcherMixin. activeSelectionHistory is final, so
     * its entries are copied out and the live buffer cleared instead of swapped.
     *
     * @return false (nothing changed) when the internals are missing or anything fails
     */
    public static boolean stashHistory() {
        if (!historyIsolation || parkedHistory != null) return historyIsolation;
        try {
            Object selectionHistory = selectionHistoryField.get(null);
            int entryCount = (int) historyBufferSize.invoke(selectionHistory);
            Object[] selectionEntries = new Object[entryCount];
            for (int index = 0; index < entryCount; index++) selectionEntries[index] = historyBufferGetEntry.invoke(selectionHistory, index);
            ParkedHistory parked = new ParkedHistory(historyField.get(null), selectionEntries,
                (int) historyBufferPosition.invoke(selectionHistory), selectionHistoryStartField.getInt(null),
                historyIdentifierField.get(null),
                historyPathField.get(null),
                historyPathNameField.get(null));
            pendingIdentifierToRestore = pendingHistoryIdentifierField.get(null);
            Object freshHistory = newHistoryBuffer.newInstance();
            parkedHistory = parked;
            // Identifier first: from here on no disk path in Dispatcher is live.
            historyIdentifierField.set(null, null);
            pendingHistoryIdentifierField.set(null, null);
            historyField.set(null, freshHistory);
            historyBufferClear.invoke(selectionHistory);
            selectionHistoryStartField.setInt(null, 0);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.error("Could not isolate Axiom history; ghost mode refused", exception);
            restoreHistory();
            return false;
        }
    }

    /** Put the real history back exactly as it was (buffers before identifiers, so no disk write sees the ghost one). */
    public static void restoreHistory() {
        ParkedHistory parked = parkedHistory;
        if (parked == null) return;
        parkedHistory = null;
        try {
            historyField.set(null, parked.history);
            Object selectionHistory = selectionHistoryField.get(null);
            historyBufferClear.invoke(selectionHistory);
            for (Object entry : parked.selectionEntries) historyBufferPush.invoke(selectionHistory, entry);
            historyBufferSetPosition.invoke(selectionHistory, Math.min(parked.selectionPosition, (int) historyBufferSize.invoke(selectionHistory)));
            selectionHistoryStartField.setInt(null, parked.selectionStart);
            // A disconnect during ghost mode resets the cached path; push/undo need the parked one back.
            historyPathField.set(null, parked.historyPath);
            historyPathNameField.set(null, parked.historyPathName);
            pendingHistoryIdentifierField.set(null, pendingIdentifierToRestore);
            historyIdentifierField.set(null, parked.historyIdentifier);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.error("Could not fully restore Axiom history", exception);
        }
    }

    /** A history switch requested while active is parked and applied when the real history is restored. */
    public static void deferHistoryLoad(Object identifier) {
        if (parkedHistory != null) pendingIdentifierToRestore = identifier;
    }

    /** Drop only the current ghost world's history when changing dimensions; the parked real history stays intact. */
    public static void clearGhostHistory() {
        if (parkedHistory == null) return;
        try {
            historyBufferClear.invoke(historyField.get(null));
            historyBufferClear.invoke(selectionHistoryField.get(null));
            selectionHistoryStartField.setInt(null, 0);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            throw new IllegalStateException("Could not clear ghost history on world change", exception);
        }
    }

    // --- Server config / permissions (optional) ----------------------------------------------------

    private static boolean injectedConfig, swappedPermissions;
    private static Object savedPermissions;
    private static List<SavedFlag> savedFlags = List.of();

    public static void grant() {
        if (serverConfigInjection) {
            try {
                if (serverConfigField.get(null) == null) {
                    serverConfigField.set(null, createDefaultServerConfig.invoke(null));
                    injectedConfig = true;
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                serverConfigInjection = false;
                Ghostwright.LOG.warn("Axiom server config injection failed; disabled", exception);
            }
        }
        // A repeated grant must not save the already-granted values as the originals to restore.
        if (permissionOverride && !swappedPermissions) {
            try {
                savedPermissions = permissionsField.get(null);
                permissionsField.set(null, allPermissionsField.get(null));
                swappedPermissions = true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                permissionOverride = false;
                Ghostwright.LOG.warn("Axiom permission override failed; disabled", exception);
            }
        }
        // ClientEvents' tick returns early (consuming every Axiom keybind, incl. N and Alt) unless the server
        // supports Axiom. Mark it supported and already processed, and skip the Hello handshake (+ auth lookup).
        // remotelyDisabled is deliberately left alone.
        if (clientFlagOverride && savedFlags.isEmpty()) {
            try {
                List<SavedFlag> originals = new ArrayList<>();
                for (ClientFlag flag : clientFlags) originals.add(new SavedFlag(flag, flag.field.getBoolean(null)));
                savedFlags = originals;
                for (ClientFlag flag : clientFlags) flag.field.setBoolean(null, flag.grantedValue);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
                clientFlagOverride = false;
                Ghostwright.LOG.warn("Axiom server-support flag override failed; disabled", exception);
            }
        }
    }

    /**
     * Close the editor while ghost mode is still active, then flush Axiom's queued updates (game mode, fly speed,
     * creative slots) into the cancelled send / firewall so nothing is left to leak after exit.
     */
    public static void closeEditor() {
        if (!editorClose) return;
        try {
            if ((boolean) editorIsEnabled.invoke(null)) editorDisable.invoke(null);
            sendPendingUpdates.invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.warn("Could not close Axiom editor", exception);
        }
    }

    public static void revoke() {
        try {
            if (injectedConfig) serverConfigField.set(null, null);
            if (swappedPermissions) permissionsField.set(null, savedPermissions);
            for (SavedFlag saved : savedFlags) saved.flag.field.setBoolean(null, saved.originalValue);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.warn("Could not restore Axiom config/permissions", exception);
        }
        injectedConfig = swappedPermissions = false;
        savedPermissions = null;
        savedFlags = List.of();
    }

    // --- Lookup helpers: each records a readable name on failure and returns null ----------------

    private static Class<?> findClass(String name, List<String> missing) {
        try {
            return Class.forName(AXIOM_PACKAGE + name, false, AxiomBridge.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError exception) {
            Ghostwright.LOG.debug("Axiom class {} not found", name, exception);
            missing.add(name);
            return null;
        }
    }

    private static Field findField(Class<?> owner, String name, Class<?> type, boolean writable, List<String> missing) {
        try {
            if (owner != null && type != null) {
                Field candidate = owner.getDeclaredField(name);
                int modifiers = candidate.getModifiers();
                if (candidate.getType() == type && Modifier.isStatic(modifiers) && !(writable && Modifier.isFinal(modifiers))) {
                    candidate.setAccessible(true);
                    return candidate;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.debug("Axiom field {} could not be resolved", name, exception);
        }
        missing.add(ownerName(owner) + "." + name);
        return null;
    }

    private static Method findMethod(Class<?> owner, String name, boolean isStatic, List<String> missing, Class<?>... parameterTypes) {
        try {
            if (owner != null) {
                for (Class<?> parameterType : parameterTypes) if (parameterType == null) throw new NoSuchMethodException();
                Method candidate = owner.getDeclaredMethod(name, parameterTypes);
                if (Modifier.isStatic(candidate.getModifiers()) == isStatic) {
                    candidate.setAccessible(true);
                    return candidate;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.debug("Axiom method {} could not be resolved", name, exception);
        }
        missing.add(ownerName(owner) + "." + name + "()");
        return null;
    }

    private static Constructor<?> findConstructor(Class<?> owner, List<String> missing) {
        try {
            if (owner != null) {
                Constructor<?> constructor = owner.getDeclaredConstructor();
                constructor.setAccessible(true);
                return constructor;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Ghostwright.LOG.debug("Axiom constructor of {} could not be resolved", ownerName(owner), exception);
        }
        missing.add(ownerName(owner) + ".<init>()");
        return null;
    }

    private static String ownerName(Class<?> owner) {
        return owner == null ? "?" : owner.getSimpleName();
    }
}
