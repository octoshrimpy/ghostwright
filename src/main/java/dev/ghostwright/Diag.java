package dev.ghostwright;

import dev.ghostwright.config.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** Bounded bug-report log: config/ghostwright/diag.log, rolled to diag.log.old at 128 KB (so 256 KB max), 100 entries per launch. */
public final class Diag {
    private static final Path FILE = GhostLayer.DIR.resolve("diag.log");
    private static final long MAX_BYTES = 128 * 1024;
    private static final int MAX_ENTRIES = 100;
    private static final int MAX_STACK_FRAMES = 14;
    private static int entries;

    public static synchronized void log(String what, Throwable where) {
        if (!Config.INSTANCE.diagnostics || entries++ >= MAX_ENTRIES) return;
        StringBuilder report = new StringBuilder(Instant.now().toString()).append(' ').append(what).append('\n');
        StackTraceElement[] frames = where.getStackTrace();
        for (int index = 0; index < Math.min(frames.length, MAX_STACK_FRAMES); index++) report.append("    at ").append(frames[index]).append('\n');
        try {
            Files.createDirectories(GhostLayer.DIR);
            if (Files.exists(FILE) && Files.size(FILE) > MAX_BYTES)
                Files.move(FILE, FILE.resolveSibling("diag.log.old"), StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(FILE, report, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            Ghostwright.LOG.debug("diag write failed", exception);
        }
    }
}
