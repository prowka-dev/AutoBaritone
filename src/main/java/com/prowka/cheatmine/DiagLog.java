package com.prowka.cheatmine;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

/**
 * Diagnostic log written only for the developer: decision traces, click/open
 * attempts and full stack traces of tick exceptions. Not meant for players.
 * Lives next to AutoSkidLog.txt / MainLog.txt in the AutoBaritone folder.
 */
public final class DiagLog {
    private static final Object LOCK = new Object();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final long MAX_BYTES = 4L * 1024 * 1024;

    private static final Map<String, Integer> exceptionCounts = new HashMap<>();

    private DiagLog() {
    }

    public static Path file() {
        return FabricLoader.getInstance().getGameDir().resolve("AutoBaritone").resolve("DiagLog.txt");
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
                    Path old = file.resolveSibling("DiagLog.old.txt");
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

    /**
     * Full stack trace on the first occurrence of an exception; afterwards only
     * a summary line every 100 repeats, so a per-tick failure cannot flood the file.
     */
    public static void logThrowable(String context, Throwable t) {
        synchronized (LOCK) {
            String firstFrame = t.getStackTrace().length > 0 ? t.getStackTrace()[0].toString() : "?";
            String key = t.getClass().getName() + "|" + t.getMessage() + "|" + firstFrame;
            int count = exceptionCounts.merge(key, 1, Integer::sum);

            if (count == 1) {
                StringWriter sw = new StringWriter();
                t.printStackTrace(new PrintWriter(sw));
                log("[EXC] " + context + " (first occurrence):\n" + sw);
            } else if (count % 100 == 0) {
                log("[EXC] " + context + " repeated x" + count + ": " + t);
            }
        }
    }
}
