package com.prowka.cheatmine.modules;

import com.prowka.cheatmine.AutoBaritoneAddon;
import com.prowka.cheatmine.DiagLog;
import com.prowka.cheatmine.MainLog;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;

import java.util.*;

/**
 * AutoHeal:
 *  - when health falls to (or below) the configured hearts threshold, runs the
 *    heal command (by default /heal), retrying every 10 seconds while health
 *    stays low in case the command did not take effect;
 *  - independently, runs the feed command (by default /feed) every 5 minutes.
 */
public class AutoHealModule extends Module {
    private static final int MIN_SEND_INTERVAL_TICKS = 20;  // never send more often than 1/s
    private static final int HEAL_COOLDOWN_SECONDS = 10;    // fixed retry for a failed /heal
    private static final int HEAL_COOLDOWN_TICKS = HEAL_COOLDOWN_SECONDS * 20;
    private static final int FEED_INTERVAL_MINUTES = 5;     // fixed, no setting
    private static final int FEED_INTERVAL_TICKS = FEED_INTERVAL_MINUTES * 60 * 20;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<String> healCommand = sgGeneral.add(new StringSetting.Builder()
        .name("heal-command")
        .description("Команда при низком HP. Слэш необязателен: /heal и heal — одно и то же.")
        .defaultValue("/heal")
        .wide()
        .build()
    );

    private final Setting<Integer> hearts = sgGeneral.add(new IntSetting.Builder()
        .name("health-hearts")
        .description("Срабатывать, когда HP меньше или равно hearts x 2. Максимум 20. 0 = триггер выключен.")
        .defaultValue(10)
        .range(0, 20)
        .sliderRange(0, 20)
        .build()
    );

    private final Setting<Boolean> feedEnabled = sgGeneral.add(new BoolSetting.Builder()
        .name("feed")
        .description("Включён ли таймерный /feed по расписанию, независимо от HP. Интервал фиксированный — 5 минут.")
        .defaultValue(true)
        .build()
    );

    private final Setting<String> feedCommand = sgGeneral.add(new StringSetting.Builder()
        .name("feed-command")
        .description("Команда по таймеру (каждые 5 минут). Слэш необязателен.")
        .defaultValue("/feed")
        .wide()
        .visible(() -> feedEnabled.get())
        .build()
    );

    private int ticksSinceSend = Integer.MAX_VALUE / 2;
    private boolean healLatched;
    private int feedTicksLeft;
    private final Map<String, Long> warnThrottle = new HashMap<>();

    public AutoHealModule() {
        super(AutoBaritoneAddon.CATEGORY, "AutoHeal", "Runs /heal when your health is low, and /feed on a plain timer.");
    }

    @Override
    public void onActivate() {
        resetState();
        feedTicksLeft = feedIntervalTicks();
        MainLog.log("[heal] AutoHeal активирован: healCommand='" + resolveHealCommand() + "'"
            + " hearts=" + hearts.get()
            + " cooldown=" + HEAL_COOLDOWN_SECONDS + "s (fixed)"
            + " feed=" + feedEnabled.get()
            + (feedEnabled.get() ? " ('" + resolveFeedCommand() + "' каждые " + FEED_INTERVAL_MINUTES + " мин)" : "")
            + ".");
    }

    @Override
    public void onDeactivate() {
        resetState();
    }

    private void resetState() {
        ticksSinceSend = Integer.MAX_VALUE / 2;
        healLatched = false;
        feedTicksLeft = feedIntervalTicks();
    }

    private int feedIntervalTicks() {
        return FEED_INTERVAL_TICKS;
    }

    private int cooldownTicks() {
        return HEAL_COOLDOWN_TICKS;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        try {
            onTickInternal(event);
        } catch (Throwable t) {
            DiagLog.logThrowable("AutoHealModule.onTick", t);
        }
    }

    private void onTickInternal(TickEvent.Post event) {
        if (mc.player == null || mc.level == null || mc.getConnection() == null) return;

        if (ticksSinceSend < Integer.MAX_VALUE / 2) ticksSinceSend++;

        if (mc.player.isDeadOrDying() || mc.player.getHealth() <= 0.0f || mc.player.isSpectator()) {
            resetState();
            return;
        }

        if (checkLowHealth()) return;
        checkFeedTimer();
    }

    private boolean checkLowHealth() {
        int heartsSetting = hearts.get();
        boolean low = heartsSetting > 0
            && mc.player.getHealth() / 2.0f <= heartsSetting;

        if (!low) {
            healLatched = false;
            return false;
        }

        String cmd = resolveHealCommand();
        if (cmd.isEmpty()) {
            warnThrottled("heal-empty", "Heal-команда пуста — отправлять нечего.");
            return false;
        }
        if (healLatched && ticksSinceSend < cooldownTicks()) return false;

        float currentHearts = mc.player.getHealth() / 2.0f;
        if (fire(cmd, "[heal] Низкое HP: " + formatHearts(currentHearts) + " сердец (порог " + heartsSetting + ")")) {
            healLatched = true;
            return true;
        }
        return false;
    }

    private void checkFeedTimer() {
        if (!feedEnabled.get()) return;
        if (feedTicksLeft > 0) {
            feedTicksLeft--;
            return;
        }

        String cmd = resolveFeedCommand();
        if (cmd.isEmpty()) {
            warnThrottled("feed-empty", "Feed-команда пуста — отправлять нечего.");
            feedTicksLeft = feedIntervalTicks();
            return;
        }
        if (fire(cmd, "[feed] Таймер " + FEED_INTERVAL_MINUTES + " мин")) {
            feedTicksLeft = feedIntervalTicks();
        }
        // If fire() was blocked by the minimum interval, retry next tick.
    }

    private boolean fire(String cmd, String reason) {
        if (cmd == null || cmd.isEmpty() || mc.getConnection() == null) return false;
        if (ticksSinceSend < MIN_SEND_INTERVAL_TICKS) return false;

        info("[AutoHeal] " + reason + " -> " + cmd);
        MainLog.log(reason + " -> " + cmd);
        DiagLog.log(reason + " -> " + cmd);
        sendChatOrCommand(cmd);
        ticksSinceSend = 0;
        return true;
    }

    private String resolveHealCommand() {
        String value = healCommand.get();
        return value == null ? "" : value.trim();
    }

    private String resolveFeedCommand() {
        String value = feedCommand.get();
        return value == null ? "" : value.trim();
    }

    /** "/" is optional for server commands; a leading "#" goes to chat as-is (Baritone). */
    private void sendChatOrCommand(String raw) {
        String msg = raw == null ? "" : raw.trim();
        if (msg.isEmpty() || mc.getConnection() == null) return;

        if (msg.startsWith("#")) {
            mc.getConnection().sendChat(msg);
        } else {
            String cmd = msg.startsWith("/") ? msg.substring(1) : msg;
            mc.getConnection().sendCommand(cmd);
        }
    }

    private String formatHearts(float value) {
        return value == Math.floor(value)
            ? Integer.toString((int) value)
            : String.format(Locale.ROOT, "%.1f", (double) value);
    }

    private void warnThrottled(String key, String message) {
        long now = System.currentTimeMillis();
        Long last = warnThrottle.get(key);
        if (last != null && now - last < 30_000L) return;
        warnThrottle.put(key, now);
        warning(message);
    }
}
