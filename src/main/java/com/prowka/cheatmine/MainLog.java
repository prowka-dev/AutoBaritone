package com.prowka.cheatmine;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/** Main addon log: AutoRTP / AutoFix / AutoHeal / AutoDrop diagnostics. */
public final class MainLog {
    private static final Object LOCK = new Object();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final long MAX_BYTES = 2L * 1024 * 1024; // AFK safety: keep the file small

    private MainLog() {
    }

    public static Path file() {
        return FabricLoader.getInstance().getGameDir().resolve("AutoBaritone").resolve("MainLog.txt");
    }

    public static void ensureCreated() {
        synchronized (LOCK) {
            try {
                Path file = file();
                Files.createDirectories(file.getParent());
                if (!Files.exists(file)) {
                    Files.createFile(file);
                }
            } catch (IOException ignored) {
            }
        }
    }

    public static void log(String message) {
        synchronized (LOCK) {
            try {
                Path file = file();
                Files.createDirectories(file.getParent());

                if (Files.exists(file) && Files.size(file) > MAX_BYTES) {
                    // Rotate instead of growing forever during long AFK sessions.
                    Path old = file.resolveSibling("MainLog.old.txt");
                    Files.deleteIfExists(old);
                    Files.move(file, old);
                }

                String line = "[" + LocalTime.now().format(TIME) + "] " + message + "\n";
                Files.write(file, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
        }
    }
}
