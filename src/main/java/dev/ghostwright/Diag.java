package dev.ghostwright;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** Bounded bug-report log: config/ghostwright/diag.log, rolled to diag.log.old at 128 KB (so 256 KB max), 100 entries per launch. */
final class Diag {
    private static final Path FILE = GhostLayer.DIR.resolve("diag.log");
    private static final long MAX_BYTES = 128 * 1024;
    private static final int MAX_ENTRIES = 100;
    private static int entries;

    static synchronized void log(String what, Throwable where) {
        if (!Config.INSTANCE.diagnostics || entries++ >= MAX_ENTRIES) return;
        StringBuilder sb = new StringBuilder(Instant.now().toString()).append(' ').append(what).append('\n');
        StackTraceElement[] st = where.getStackTrace();
        for (int i = 0; i < Math.min(st.length, 14); i++) sb.append("    at ").append(st[i]).append('\n');
        try {
            Files.createDirectories(GhostLayer.DIR);
            if (Files.exists(FILE) && Files.size(FILE) > MAX_BYTES)
                Files.move(FILE, FILE.resolveSibling("diag.log.old"), StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(FILE, sb, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            Ghostwright.LOG.debug("diag write failed", e);
        }
    }
}
